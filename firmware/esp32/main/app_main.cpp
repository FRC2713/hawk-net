#include "battery_status.hpp"
#include "ble_transport.hpp"

#include "hawknet/crypto_util.hpp"
#include "hawknet/relay_store.hpp"
#include "hawknet/sync_session.hpp"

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

        // Periodic status log every 30 s.
        if ((tick_count % 60) == 0) {
            auto st = store.stats();
            ESP_LOGI(TAG, "peers=%u records=%u bytes=%u channels=%u batt_mv=%d",
                     static_cast<unsigned>(scheduler.peer_count()),
                     static_cast<unsigned>(st.record_count),
                     static_cast<unsigned>(st.total_bytes),
                     static_cast<unsigned>(st.channel_count),
                     batt_mv);
        }

        tick_count++;
        vTaskDelay(pdMS_TO_TICKS(500));
    }
}
