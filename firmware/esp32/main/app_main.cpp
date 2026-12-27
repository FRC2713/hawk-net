#include "battery_status.hpp"
#include "ble_transport.hpp"
#include "debug_display.hpp"
#include "status_screen.hpp"

#include "hawknet/crypto_util.hpp"
#include "hawknet/relay_store.hpp"
#include "hawknet/sync_session.hpp"

#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "nvs.h"
#include "nvs_flash.h"

namespace {

constexpr const char* TAG = "hawknet_relay";

hawknet::PeerId load_or_create_peer_id() {
    hawknet::PeerId id{};
    nvs_handle_t handle{};
    if (nvs_open("hawknet", NVS_READWRITE, &handle) == ESP_OK) {
        size_t len = id.size();
        if (nvs_get_blob(handle, "peer_id", id.data(), &len) == ESP_OK && len == id.size()) {
            nvs_close(handle);
            return id;
        }
        esp_fill_random(id.data(), id.size());
        nvs_set_blob(handle, "peer_id", id.data(), id.size());
        nvs_commit(handle);
        nvs_close(handle);
        return id;
    }
    esp_fill_random(id.data(), id.size());
    return id;
}

}  // namespace

extern "C" void app_main() {
    esp_err_t ret = nvs_flash_init();
    if (ret == ESP_ERR_NVS_NO_FREE_PAGES || ret == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        ESP_ERROR_CHECK(nvs_flash_init());
    }

    hawknet_hw::hw_status_init();
    hawknet_hw::display_init();

    auto peer_id = load_or_create_peer_id();
    ESP_LOGI(TAG, "Starting HawkNet v1 Relay Peer (Peer ID=%s)",
             hawknet::to_hex(peer_id.data(), peer_id.size()).c_str());

    static hawknet::RelayStore store;
    static hawknet::PeerScheduler scheduler(peer_id);

    if (!hawknet_ble::init(peer_id, &store, &scheduler)) {
        ESP_LOGE(TAG, "BLE init failed");
        return;
    }

    uint32_t tick_count = 0;
    while (true) {
        int64_t now_ms = esp_timer_get_time() / 1000LL;
        int batt_mv = hawknet_hw::hw_read_battery_mv();
        auto willingness = hawknet_hw::hw_willingness_for_battery_mv(batt_mv);

        hawknet_ble::tick(now_ms, willingness);

        // Status LED: fast blink while syncing, brief pulse every 3 s while idle.
        if (hawknet_ble::is_syncing()) {
            hawknet_hw::hw_led_set((tick_count % 2) == 0);
        } else {
            hawknet_hw::hw_led_set((tick_count % 6) == 0);
        }

        bool log_now = (tick_count % 60) == 0;     // every 30 s
        bool draw_now = (tick_count % 2) == 0;     // every 1 s
        if (log_now || draw_now) {
            auto snap = hawknet_ble::debug_snapshot();
            if (log_now) {
                ESP_LOGI(TAG, "peers=%u records=%u bytes=%u channels=%u batt_mv=%d syncs_ok=%u syncs_failed=%u",
                         static_cast<unsigned>(snap.peer_count),
                         static_cast<unsigned>(snap.store.record_count),
                         static_cast<unsigned>(snap.store.total_bytes),
                         static_cast<unsigned>(snap.store.channel_count),
                         batt_mv,
                         static_cast<unsigned>(snap.syncs_ok),
                         static_cast<unsigned>(snap.syncs_failed));
            }
            if (draw_now && hawknet_hw::DEBUG_DISPLAY_ENABLED) {
                hawknet_hw::StatusInputs in;
                in.peer_id = peer_id;
                in.now_ms = now_ms;
                in.battery_mv = batt_mv;
                in.willingness = willingness;
                in.ble = snap;
                in.free_internal_bytes = heap_caps_get_free_size(MALLOC_CAP_INTERNAL);
                in.free_psram_bytes = heap_caps_get_free_size(MALLOC_CAP_SPIRAM);
                hawknet_hw::display_show(hawknet_hw::format_status(in));
            }
        }

        tick_count++;
        vTaskDelay(pdMS_TO_TICKS(500));
    }
}
