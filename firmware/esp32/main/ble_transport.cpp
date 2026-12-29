#include "ble_transport.hpp"

#include "hawknet/crypto_util.hpp"
#include "hawknet/protocol.hpp"

#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

#include <cstring>
#include <memory>

namespace hawknet_ble {

namespace {

constexpr const char* TAG = "hawknet_ble";
constexpr int64_t SYNC_SESSION_TIMEOUT_MS = 90000;

const ble_uuid128_t s_svc_uuid = BLE_UUID128_INIT(
    0x67, 0x6e, 0x69, 0x74, 0x75, 0x6f, 0x63, 0x73,
    0x20, 0x72, 0x68, 0x72, 0x01, 0x00, 0x13, 0x27);

const ble_uuid128_t s_rx_uuid = BLE_UUID128_INIT(
    0x67, 0x6e, 0x69, 0x74, 0x75, 0x6f, 0x63, 0x73,
    0x20, 0x72, 0x68, 0x72, 0x02, 0x00, 0x13, 0x27);

const ble_uuid128_t s_tx_uuid = BLE_UUID128_INIT(
    0x67, 0x6e, 0x69, 0x74, 0x75, 0x6f, 0x63, 0x73,
    0x20, 0x72, 0x68, 0x72, 0x03, 0x00, 0x13, 0x27);

const ble_uuid128_t s_beacon_uuid = BLE_UUID128_INIT(
    0x67, 0x6e, 0x69, 0x74, 0x75, 0x6f, 0x63, 0x73,
    0x20, 0x72, 0x68, 0x72, 0x04, 0x00, 0x13, 0x27);

const ble_uuid16_t s_cccd_uuid = BLE_UUID16_INIT(0x2902);

SemaphoreHandle_t s_mutex = nullptr;
hawknet::PeerId s_local_peer_id{};
hawknet::RelayStore* s_store = nullptr;
hawknet::PeerScheduler* s_scheduler = nullptr;
hawknet::RelayWillingness s_willingness = hawknet::RelayWillingness::BACKBONE;
hawknet::RadioMode s_active_radio_mode = hawknet::RadioMode::ACTIVE;

uint8_t s_own_addr_type = BLE_OWN_ADDR_PUBLIC;
uint16_t s_tx_val_handle = 0;
bool s_ble_ready = false;

// Active Sync Session state (one initiator or one server session at a time)
struct ActiveSession {
    bool active = false;
    bool is_initiator = false;
    uint16_t conn_handle = BLE_HS_CONN_HANDLE_NONE;
    uint16_t mtu = hawknet::DEFAULT_MTU;
    int64_t started_at_ms = 0;

    // Client discovery handles
    uint16_t svc_start_handle = 0;
    uint16_t svc_end_handle = 0;
    uint16_t remote_rx_handle = 0;
    uint16_t remote_tx_handle = 0;
    uint16_t remote_tx_cccd_handle = 0;

    // Initiator peer tracking
    hawknet::PeerId remote_peer_id{};
    hawknet::StateDigest remote_digest_at_start{};

    std::unique_ptr<hawknet::SyncSession> session;
};

ActiveSession s_sess;

// Sync Session counters for the debug screen.
uint32_t s_syncs_ok = 0;
uint32_t s_syncs_failed = 0;
int64_t s_last_sync_ms = 0;
bool s_last_sync_ok = false;
size_t s_last_sync_rx = 0;
size_t s_last_sync_tx = 0;

int64_t uptime_ms() {
    return esp_timer_get_time() / 1000LL;
}

void lock() {
    if (s_mutex) xSemaphoreTakeRecursive(s_mutex, portMAX_DELAY);
}

void unlock() {
    if (s_mutex) xSemaphoreGiveRecursive(s_mutex);
}

void start_advertising(hawknet::RadioMode mode);
void start_scanning(hawknet::RadioMode mode);

auto beacon_locked(int64_t now_ms) {
    hawknet::ScanResponseData sr;
    sr.protocol_version = hawknet::PROTOCOL_VERSION;
    sr.willingness = s_willingness;
    sr.peer_id = s_local_peer_id;
    sr.state_digest = s_store->state_digest(now_ms);
    return hawknet::encode_scan_response(sr);
}

void update_scan_response_locked(int64_t now_ms) {
    if (!s_ble_ready || !s_store) return;
    auto payload = beacon_locked(now_ms);

    // 16-byte LE Service UUID + 12-byte HawkNet Scan Response = 28 bytes (AD type 0x21 -> 30 bytes total)
    uint8_t svc_data[16 + hawknet::SCAN_RESP_PAYLOAD_BYTES];
    std::memcpy(svc_data, hawknet::SERVICE_UUID_LE.data(), 16);
    std::memcpy(svc_data + 16, payload.data(), hawknet::SCAN_RESP_PAYLOAD_BYTES);

    struct ble_hs_adv_fields rsp_fields{};
    rsp_fields.svc_data_uuid128 = svc_data;
    rsp_fields.svc_data_uuid128_len = sizeof(svc_data);
    int rc = ble_gap_adv_rsp_set_fields(&rsp_fields);
    if (rc != 0) {
        ESP_LOGW(TAG, "ble_gap_adv_rsp_set_fields rc=%d", rc);
    }
}

void send_frame_ble(bool is_initiator, uint16_t conn_handle, uint16_t remote_rx_handle, const std::vector<uint8_t>& frame) {
    if (is_initiator) {
        int rc = ble_gattc_write_no_rsp_flat(conn_handle, remote_rx_handle, frame.data(), static_cast<uint16_t>(frame.size()));
        if (rc != 0) {
            ESP_LOGW(TAG, "gattc write_no_rsp rc=%d", rc);
        }
    } else {
        struct os_mbuf* om = ble_hs_mbuf_from_flat(frame.data(), static_cast<uint16_t>(frame.size()));
        if (!om) return;
        int rc = ble_gatts_notify_custom(conn_handle, s_tx_val_handle, om);
        if (rc != 0) {
            ESP_LOGW(TAG, "gatts notify rc=%d", rc);
        }
    }
}

void clear_session_locked(bool success, int64_t now_ms) {
    if (!s_sess.active) return;

    bool stored_new = s_sess.session && s_sess.session->stored_new_records();
    bool was_initiator = s_sess.is_initiator;
    hawknet::PeerId peer_id = s_sess.remote_peer_id;
    hawknet::StateDigest digest_at_start = s_sess.remote_digest_at_start;

    if (success) {
        s_syncs_ok++;
    } else {
        s_syncs_failed++;
    }
    s_last_sync_ms = now_ms;
    s_last_sync_ok = success;
    s_last_sync_rx = s_sess.session ? s_sess.session->records_received() : 0;
    s_last_sync_tx = s_sess.session ? s_sess.session->records_sent() : 0;

    if (s_sess.session) {
        ESP_LOGI(TAG, "Sync finished (%s, ok=%d, rx=%u, tx=%u)",
                 was_initiator ? "init" : "srv",
                 success ? 1 : 0,
                 static_cast<unsigned>(s_sess.session->records_received()),
                 static_cast<unsigned>(s_sess.session->records_sent()));
    }

    s_sess = ActiveSession{};

    if (was_initiator && s_scheduler) {
        s_scheduler->on_sync_finished(peer_id, digest_at_start, success, now_ms);
    }
    if (stored_new && s_scheduler) {
        s_scheduler->on_local_state_changed(now_ms);
        update_scan_response_locked(now_ms);
    }
}

// --- GATT Server callback ---

int gatt_svr_chr_access(
    uint16_t conn_handle,
    uint16_t attr_handle,
    struct ble_gatt_access_ctxt* ctxt,
    void* arg) {
    (void)attr_handle;
    (void)arg;

    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR && ble_uuid_cmp(ctxt->chr->uuid, &s_beacon_uuid.u) == 0) {
        lock();
        auto payload = beacon_locked(uptime_ms());
        unlock();
        return os_mbuf_append(ctxt->om, payload.data(), payload.size()) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    if (ctxt->op != BLE_GATT_ACCESS_OP_WRITE_CHR) {
        return BLE_ATT_ERR_UNLIKELY;
    }

    uint16_t len = OS_MBUF_PKTLEN(ctxt->om);
    if (len == 0 || len > 512) return 0;

    uint8_t buf[512];
    uint16_t copied = 0;
    ble_hs_mbuf_to_flat(ctxt->om, buf, len, &copied);

    lock();
    int64_t now = uptime_ms();
    if (s_sess.active && !s_sess.is_initiator && s_sess.conn_handle == conn_handle && s_sess.session) {
        bool ok = s_sess.session->on_frame(buf, copied, now);
        if (!ok) {
            ble_gap_terminate(conn_handle, BLE_ERR_REM_USER_CONN_TERM);
        }
    }
    unlock();
    return 0;
}

const struct ble_gatt_svc_def s_gatt_svcs[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &s_svc_uuid.u,
        .includes = nullptr,
        .characteristics = (struct ble_gatt_chr_def[]){
            {
                .uuid = &s_rx_uuid.u,
                .access_cb = gatt_svr_chr_access,
                .arg = nullptr,
                .descriptors = nullptr,
                .flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_NO_RSP,
                .min_key_size = 0,
                .val_handle = nullptr,
                .cpfd = nullptr,
            },
            {
                .uuid = &s_tx_uuid.u,
                .access_cb = gatt_svr_chr_access,
                .arg = nullptr,
                .descriptors = nullptr,
                .flags = BLE_GATT_CHR_F_NOTIFY,
                .min_key_size = 0,
                .val_handle = &s_tx_val_handle,
                .cpfd = nullptr,
            },
            {
                .uuid = &s_beacon_uuid.u,
                .access_cb = gatt_svr_chr_access,
                .arg = nullptr,
                .descriptors = nullptr,
                .flags = BLE_GATT_CHR_F_READ,
                .min_key_size = 0,
                .val_handle = nullptr,
                .cpfd = nullptr,
            },
            {},
        },
    },
    {},
};

// --- GATT Client discovery chain ---

int on_cccd_written(uint16_t conn_handle, const struct ble_gatt_error* error, struct ble_gatt_attr* attr, void* arg) {
    (void)attr;
    (void)arg;
    lock();
    if (!s_sess.active || s_sess.conn_handle != conn_handle) {
        unlock();
        return 0;
    }
    if (error->status != 0) {
        ESP_LOGW(TAG, "CCCD write failed status=%d", error->status);
        ble_gap_terminate(conn_handle, BLE_ERR_REM_USER_CONN_TERM);
        unlock();
        return 0;
    }
    uint16_t rx_h = s_sess.remote_rx_handle;
    s_sess.session = std::make_unique<hawknet::SyncSession>(
        true,
        s_sess.mtu,
        *s_store,
        [conn_handle, rx_h](const std::vector<uint8_t>& frame) {
            send_frame_ble(true, conn_handle, rx_h, frame);
        });
    s_sess.session->start(uptime_ms());
    unlock();
    return 0;
}

int on_dsc_discovered(
    uint16_t conn_handle,
    const struct ble_gatt_error* error,
    uint16_t chr_val_handle,
    const struct ble_gatt_dsc* dsc,
    void* arg) {
    (void)chr_val_handle;
    (void)arg;
    lock();
    if (!s_sess.active || s_sess.conn_handle != conn_handle) {
        unlock();
        return 0;
    }
    if (error->status == 0 && dsc != nullptr) {
        if (ble_uuid_cmp(&dsc->uuid.u, &s_cccd_uuid.u) == 0) {
            s_sess.remote_tx_cccd_handle = dsc->handle;
        }
    } else if (error->status == BLE_HS_EDONE) {
        if (s_sess.remote_tx_cccd_handle == 0) {
            ble_gap_terminate(conn_handle, BLE_ERR_REM_USER_CONN_TERM);
        } else {
            uint8_t val[2] = {0x01, 0x00};
            ble_gattc_write_flat(conn_handle, s_sess.remote_tx_cccd_handle, val, sizeof(val), on_cccd_written, nullptr);
        }
    } else {
        ble_gap_terminate(conn_handle, BLE_ERR_REM_USER_CONN_TERM);
    }
    unlock();
    return 0;
}

int on_chr_discovered(
    uint16_t conn_handle,
    const struct ble_gatt_error* error,
    const struct ble_gatt_chr* chr,
    void* arg) {
    (void)arg;
    lock();
    if (!s_sess.active || s_sess.conn_handle != conn_handle) {
        unlock();
        return 0;
    }
    if (error->status == 0 && chr != nullptr) {
        if (ble_uuid_cmp(&chr->uuid.u, &s_rx_uuid.u) == 0) {
            s_sess.remote_rx_handle = chr->val_handle;
        } else if (ble_uuid_cmp(&chr->uuid.u, &s_tx_uuid.u) == 0) {
            s_sess.remote_tx_handle = chr->val_handle;
        }
    } else if (error->status == BLE_HS_EDONE) {
        if (s_sess.remote_rx_handle == 0 || s_sess.remote_tx_handle == 0) {
            ble_gap_terminate(conn_handle, BLE_ERR_REM_USER_CONN_TERM);
        } else {
            ble_gattc_disc_all_dscs(
                conn_handle,
                s_sess.remote_tx_handle,
                s_sess.svc_end_handle,
                on_dsc_discovered,
                nullptr);
        }
    } else {
        ble_gap_terminate(conn_handle, BLE_ERR_REM_USER_CONN_TERM);
    }
    unlock();
    return 0;
}

int on_svc_discovered(
    uint16_t conn_handle,
    const struct ble_gatt_error* error,
    const struct ble_gatt_svc* svc,
    void* arg) {
    (void)arg;
    lock();
    if (!s_sess.active || s_sess.conn_handle != conn_handle) {
        unlock();
        return 0;
    }
    if (error->status == 0 && svc != nullptr) {
        s_sess.svc_start_handle = svc->start_handle;
        s_sess.svc_end_handle = svc->end_handle;
    } else if (error->status == BLE_HS_EDONE) {
        if (s_sess.svc_start_handle == 0) {
            ble_gap_terminate(conn_handle, BLE_ERR_REM_USER_CONN_TERM);
        } else {
            ble_gattc_disc_all_chrs(
                conn_handle,
                s_sess.svc_start_handle,
                s_sess.svc_end_handle,
                on_chr_discovered,
                nullptr);
        }
    } else {
        ble_gap_terminate(conn_handle, BLE_ERR_REM_USER_CONN_TERM);
    }
    unlock();
    return 0;
}

int on_mtu_exchanged(uint16_t conn_handle, const struct ble_gatt_error* error, uint16_t mtu, void* arg) {
    (void)arg;
    lock();
    if (!s_sess.active || s_sess.conn_handle != conn_handle) {
        unlock();
        return 0;
    }
    if (error->status == 0 && mtu >= hawknet::DEFAULT_MTU) {
        s_sess.mtu = mtu;
    }
    ble_gattc_disc_svc_by_uuid(conn_handle, &s_svc_uuid.u, on_svc_discovered, nullptr);
    unlock();
    return 0;
}

// --- GAP event handler ---

int gap_event_cb(struct ble_gap_event* event, void* arg) {
    (void)arg;
    switch (event->type) {
        case BLE_GAP_EVENT_DISC: {
            struct ble_hs_adv_fields fields{};
            if (ble_hs_adv_parse_fields(&fields, event->disc.data, event->disc.length_data) != 0) {
                return 0;
            }
            if (fields.svc_data_uuid128_len >= 16 + hawknet::SCAN_RESP_PAYLOAD_BYTES &&
                std::memcmp(fields.svc_data_uuid128, hawknet::SERVICE_UUID_LE.data(), 16) == 0) {
                auto scan_opt = hawknet::decode_scan_response(
                    fields.svc_data_uuid128 + 16,
                    fields.svc_data_uuid128_len - 16);
                if (scan_opt.has_value()) {
                    std::array<uint8_t, 6> addr{};
                    std::memcpy(addr.data(), event->disc.addr.val, 6);
                    lock();
                    int64_t now = uptime_ms();
                    auto local_digest = s_store->state_digest(now);
                    s_scheduler->on_peer_seen(
                        *scan_opt, addr, event->disc.addr.type, event->disc.rssi, now, local_digest);
                    unlock();
                }
            }
            return 0;
        }

        case BLE_GAP_EVENT_CONNECT: {
            lock();
            int64_t now = uptime_ms();
            if (event->connect.status != 0) {
                if (s_sess.active && s_sess.is_initiator) {
                    clear_session_locked(false, now);
                }
                start_advertising(s_active_radio_mode);
                start_scanning(s_active_radio_mode);
                unlock();
                return 0;
            }

            uint16_t ch = event->connect.conn_handle;
            if (s_sess.active && s_sess.is_initiator && s_sess.conn_handle == BLE_HS_CONN_HANDLE_NONE) {
                // Outbound connection established.
                s_sess.conn_handle = ch;
                s_sess.started_at_ms = now;
                ble_gattc_exchange_mtu(ch, on_mtu_exchanged, nullptr);
            } else if (!s_sess.active) {
                // Inbound connection from a remote Initiator.
                s_sess = ActiveSession{};
                s_sess.active = true;
                s_sess.is_initiator = false;
                s_sess.conn_handle = ch;
                s_sess.mtu = hawknet::DEFAULT_MTU;
                s_sess.started_at_ms = now;
            } else {
                // Already busy with another session.
                ble_gap_terminate(ch, BLE_ERR_REM_USER_CONN_TERM);
            }
            unlock();
            return 0;
        }

        case BLE_GAP_EVENT_MTU: {
            lock();
            if (s_sess.active && s_sess.conn_handle == event->mtu.conn_handle) {
                s_sess.mtu = event->mtu.value;
                if (s_sess.session) {
                    s_sess.session->set_mtu(s_sess.mtu);
                }
            }
            unlock();
            return 0;
        }

        case BLE_GAP_EVENT_SUBSCRIBE: {
            lock();
            if (s_sess.active && !s_sess.is_initiator &&
                s_sess.conn_handle == event->subscribe.conn_handle &&
                event->subscribe.attr_handle == s_tx_val_handle &&
                event->subscribe.cur_notify) {
                uint16_t ch = event->subscribe.conn_handle;
                s_sess.session = std::make_unique<hawknet::SyncSession>(
                    false,
                    s_sess.mtu,
                    *s_store,
                    [ch](const std::vector<uint8_t>& frame) {
                        send_frame_ble(false, ch, 0, frame);
                    });
                s_sess.session->start(uptime_ms());
            }
            unlock();
            return 0;
        }

        case BLE_GAP_EVENT_NOTIFY_RX: {
            uint16_t len = OS_MBUF_PKTLEN(event->notify_rx.om);
            if (len == 0 || len > 512) return 0;
            uint8_t buf[512];
            uint16_t copied = 0;
            ble_hs_mbuf_to_flat(event->notify_rx.om, buf, len, &copied);

            lock();
            int64_t now = uptime_ms();
            if (s_sess.active && s_sess.is_initiator &&
                s_sess.conn_handle == event->notify_rx.conn_handle &&
                s_sess.session) {
                bool ok = s_sess.session->on_frame(buf, copied, now);
                if (!ok || s_sess.session->is_complete()) {
                    ble_gap_terminate(s_sess.conn_handle, BLE_ERR_REM_USER_CONN_TERM);
                }
            }
            unlock();
            return 0;
        }

        case BLE_GAP_EVENT_DISCONNECT: {
            lock();
            int64_t now = uptime_ms();
            if (s_sess.active && s_sess.conn_handle == event->disconnect.conn.conn_handle) {
                bool ok = s_sess.session && s_sess.session->is_complete();
                clear_session_locked(ok, now);
            }
            start_advertising(s_active_radio_mode);
            start_scanning(s_active_radio_mode);
            unlock();
            return 0;
        }

        default:
            return 0;
    }
}

void start_advertising(hawknet::RadioMode mode) {
    if (!s_ble_ready) return;
    if (ble_gap_adv_active()) {
        ble_gap_adv_stop();
    }

    struct ble_hs_adv_fields fields{};
    fields.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    fields.uuids128 = &s_svc_uuid;
    fields.num_uuids128 = 1;
    fields.uuids128_is_complete = 1;
    ble_gap_adv_set_fields(&fields);

    update_scan_response_locked(uptime_ms());

    struct ble_gap_adv_params adv_params{};
    adv_params.conn_mode = BLE_GAP_CONN_MODE_UND;
    adv_params.disc_mode = BLE_GAP_DISC_MODE_GEN;

    // Adaptive Trickle intervals (units of 0.625 ms): ACTIVE ~100ms, QUIET ~250ms, IDLE ~1000ms
    uint16_t interval = (mode == hawknet::RadioMode::ACTIVE) ? 160 :
                        (mode == hawknet::RadioMode::QUIET) ? 400 : 1600;
    adv_params.itvl_min = interval;
    adv_params.itvl_max = static_cast<uint16_t>(interval + 32);

    int rc = ble_gap_adv_start(s_own_addr_type, nullptr, BLE_HS_FOREVER, &adv_params, gap_event_cb, nullptr);
    if (rc != 0 && rc != BLE_HS_EALREADY) {
        ESP_LOGW(TAG, "ble_gap_adv_start rc=%d", rc);
    }
}

void start_scanning(hawknet::RadioMode mode) {
    if (!s_ble_ready) return;
    if (ble_gap_disc_active()) {
        ble_gap_disc_cancel();
    }

    struct ble_gap_disc_params disc_params{};
    disc_params.passive = 0;  // Active scan required to receive 12-byte Scan Response
    disc_params.filter_duplicates = 0;
    disc_params.itvl = (mode == hawknet::RadioMode::IDLE) ? 160 : 80;
    disc_params.window = (mode == hawknet::RadioMode::IDLE) ? 48 : 48;

    int rc = ble_gap_disc(s_own_addr_type, BLE_HS_FOREVER, &disc_params, gap_event_cb, nullptr);
    if (rc != 0 && rc != BLE_HS_EALREADY) {
        ESP_LOGW(TAG, "ble_gap_disc rc=%d", rc);
    }
}

void on_ble_sync() {
    ble_hs_util_ensure_addr(0);
    ble_hs_id_infer_auto(0, &s_own_addr_type);
    ble_att_set_preferred_mtu(hawknet::REQUESTED_MTU);

    lock();
    s_ble_ready = true;
    start_advertising(s_active_radio_mode);
    start_scanning(s_active_radio_mode);
    unlock();
    ESP_LOGI(TAG, "NimBLE ready, Peer ID=%s",
             hawknet::to_hex(s_local_peer_id.data(), s_local_peer_id.size()).c_str());
}

void on_ble_reset(int reason) {
    ESP_LOGW(TAG, "NimBLE reset reason=%d", reason);
}

void nimble_host_task(void* param) {
    (void)param;
    nimble_port_run();
    nimble_port_freertos_deinit();
}

}  // namespace

bool init(
    hawknet::PeerId local_peer_id,
    hawknet::RelayStore* store,
    hawknet::PeerScheduler* scheduler) {
    s_local_peer_id = local_peer_id;
    s_store = store;
    s_scheduler = scheduler;
    s_mutex = xSemaphoreCreateRecursiveMutex();

    if (nimble_port_init() != ESP_OK) {
        ESP_LOGE(TAG, "nimble_port_init failed");
        return false;
    }

    ble_hs_cfg.reset_cb = on_ble_reset;
    ble_hs_cfg.sync_cb = on_ble_sync;

    ble_svc_gap_init();
    ble_svc_gatt_init();
    ble_gatts_count_cfg(s_gatt_svcs);
    ble_gatts_add_svcs(s_gatt_svcs);

    nimble_port_freertos_init(nimble_host_task);
    return true;
}

void tick(int64_t now_ms, hawknet::RelayWillingness willingness) {
    lock();
    if (!s_ble_ready) {
        unlock();
        return;
    }

    bool willingness_changed = (willingness != s_willingness);
    s_willingness = willingness;

    bool pruned = s_store->prune_expired(now_ms);
    if (pruned || willingness_changed) {
        update_scan_response_locked(now_ms);
    }

    s_scheduler->expire_stale_peers(now_ms);

    // Guard against stuck Sync Sessions.
    if (s_sess.active && (now_ms - s_sess.started_at_ms > SYNC_SESSION_TIMEOUT_MS)) {
        ESP_LOGW(TAG, "Sync Session timed out; terminating");
        if (s_sess.conn_handle != BLE_HS_CONN_HANDLE_NONE) {
            ble_gap_terminate(s_sess.conn_handle, BLE_ERR_REM_USER_CONN_TERM);
        } else {
            ble_gap_conn_cancel();
            clear_session_locked(false, now_ms);
        }
        unlock();
        return;
    }

    // Update Adaptive Trickle mode when idle.
    auto desired_mode = s_scheduler->radio_mode(now_ms);
    if (!s_sess.active && desired_mode != s_active_radio_mode) {
        s_active_radio_mode = desired_mode;
        start_advertising(s_active_radio_mode);
        start_scanning(s_active_radio_mode);
    }

    // Initiate outbound Sync Session if idle and an eligible Peer needs sync.
    if (!s_sess.active) {
        auto local_digest = s_store->state_digest(now_ms);
        auto target_opt = s_scheduler->select_next_sync_target(local_digest, now_ms);
        if (target_opt.has_value()) {
            const auto& target = *target_opt;
            ble_addr_t peer_addr{};
            peer_addr.type = target.ble_addr_type;
            std::memcpy(peer_addr.val, target.ble_addr.data(), 6);

            if (ble_gap_disc_active()) {
                ble_gap_disc_cancel();
            }

            s_sess = ActiveSession{};
            s_sess.active = true;
            s_sess.is_initiator = true;
            s_sess.conn_handle = BLE_HS_CONN_HANDLE_NONE;
            s_sess.started_at_ms = now_ms;
            s_sess.remote_peer_id = target.peer_id;
            s_sess.remote_digest_at_start = target.digest;

            struct ble_gap_conn_params conn_params{};
            conn_params.scan_itvl = 0x0010;
            conn_params.scan_window = 0x0010;
            conn_params.itvl_min = 6;   // 7.5 ms (CONNECTION_PRIORITY_HIGH)
            conn_params.itvl_max = 12;  // 15 ms
            conn_params.latency = 0;
            conn_params.supervision_timeout = 400;  // 4 s
            conn_params.min_ce_len = 0;
            conn_params.max_ce_len = 0;

            int rc = ble_gap_connect(s_own_addr_type, &peer_addr, 4000, &conn_params, gap_event_cb, nullptr);
            if (rc != 0) {
                ESP_LOGW(TAG, "ble_gap_connect rc=%d", rc);
                clear_session_locked(false, now_ms);
                start_scanning(s_active_radio_mode);
            }
        }
    }

    unlock();
}

void refresh_advertisement(int64_t now_ms, hawknet::RelayWillingness willingness) {
    lock();
    s_willingness = willingness;
    update_scan_response_locked(now_ms);
    unlock();
}

bool is_syncing() {
    lock();
    bool active = s_sess.active;
    unlock();
    return active;
}

DebugSnapshot debug_snapshot() {
    DebugSnapshot snap;
    lock();
    snap.ble_ready = s_ble_ready;
    snap.radio_mode = s_active_radio_mode;
    if (s_scheduler) snap.peer_count = s_scheduler->peer_count();
    if (s_store) {
        snap.store = s_store->stats();
        snap.buffer_capacity_bytes = s_store->config().max_total_bytes;
    }
    snap.syncing = s_sess.active;
    snap.sync_is_initiator = s_sess.is_initiator;
    snap.syncs_ok = s_syncs_ok;
    snap.syncs_failed = s_syncs_failed;
    snap.last_sync_ms = s_last_sync_ms;
    snap.last_sync_ok = s_last_sync_ok;
    snap.last_sync_rx = s_last_sync_rx;
    snap.last_sync_tx = s_last_sync_tx;
    unlock();
    return snap;
}

}  // namespace hawknet_ble
