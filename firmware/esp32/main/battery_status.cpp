#include "battery_status.hpp"

#include "driver/gpio.h"
#include "esp_adc/adc_cali.h"
#include "esp_adc/adc_cali_scheme.h"
#include "esp_adc/adc_oneshot.h"
#include "esp_log.h"

namespace hawknet_hw {

namespace {
constexpr const char* TAG = "hawknet_hw";
// GPIO10 is ADC1 channel 9 on the ESP32-S3.
constexpr adc_channel_t BATTERY_ADC_CHANNEL = ADC_CHANNEL_9;
// The board's divider is high-impedance (about 330k), so average several reads.
constexpr int BATTERY_ADC_SAMPLES = 16;
adc_oneshot_unit_handle_t s_adc_handle = nullptr;
adc_cali_handle_t s_cali_handle = nullptr;
}  // namespace

void hw_status_init() {
    gpio_config_t io{};
    io.pin_bit_mask = (1ULL << STATUS_LED_GPIO) | (1ULL << LCD_BACKLIGHT_GPIO);
    io.mode = GPIO_MODE_OUTPUT;
    io.pull_up_en = GPIO_PULLUP_DISABLE;
    io.pull_down_en = GPIO_PULLDOWN_DISABLE;
    io.intr_type = GPIO_INTR_DISABLE;
    gpio_config(&io);
    hw_led_set(false);
    gpio_set_level(static_cast<gpio_num_t>(LCD_BACKLIGHT_GPIO), 0);

    if (!BATTERY_ADC_ENABLED) {
        return;
    }

    adc_oneshot_unit_init_cfg_t unit_cfg{};
    unit_cfg.unit_id = ADC_UNIT_1;
    if (adc_oneshot_new_unit(&unit_cfg, &s_adc_handle) != ESP_OK) {
        ESP_LOGW(TAG, "Failed to init ADC1; defaulting to BACKBONE willingness");
        return;
    }

    adc_oneshot_chan_cfg_t chan_cfg{};
    chan_cfg.bitwidth = ADC_BITWIDTH_DEFAULT;
    chan_cfg.atten = ADC_ATTEN_DB_12;
    adc_oneshot_config_channel(s_adc_handle, BATTERY_ADC_CHANNEL, &chan_cfg);

#if ADC_CALI_SCHEME_CURVE_FITTING_SUPPORTED
    adc_cali_curve_fitting_config_t cali_cfg{};
    cali_cfg.unit_id = ADC_UNIT_1;
    cali_cfg.atten = ADC_ATTEN_DB_12;
    cali_cfg.bitwidth = ADC_BITWIDTH_DEFAULT;
    if (adc_cali_create_scheme_curve_fitting(&cali_cfg, &s_cali_handle) != ESP_OK) {
        s_cali_handle = nullptr;
    }
#endif
}

void hw_led_set(bool on) {
    int level = STATUS_LED_ACTIVE_LOW ? (on ? 0 : 1) : (on ? 1 : 0);
    gpio_set_level(static_cast<gpio_num_t>(STATUS_LED_GPIO), level);
}

int hw_read_battery_mv() {
    if (!BATTERY_ADC_ENABLED || !s_adc_handle) {
        return 0;
    }
    int sum = 0;
    for (int i = 0; i < BATTERY_ADC_SAMPLES; ++i) {
        int sample = 0;
        if (adc_oneshot_read(s_adc_handle, BATTERY_ADC_CHANNEL, &sample) != ESP_OK) {
            return 0;
        }
        sum += sample;
    }
    int raw = sum / BATTERY_ADC_SAMPLES;
    int pin_mv = 0;
    if (s_cali_handle) {
        adc_cali_raw_to_voltage(s_cali_handle, raw, &pin_mv);
    } else {
        pin_mv = (raw * 3100) / 4095;
    }
    return (pin_mv * BATTERY_DIVIDER_NUM) / BATTERY_DIVIDER_DEN;
}

hawknet::RelayWillingness hw_willingness_for_battery_mv(int mv) {
    if (mv <= 0) return hawknet::RelayWillingness::BACKBONE;
    if (mv >= 3700) return hawknet::RelayWillingness::BACKBONE;
    if (mv >= 3550) return hawknet::RelayWillingness::PREFERRED;
    if (mv >= 3450) return hawknet::RelayWillingness::NORMAL;
    return hawknet::RelayWillingness::MINIMAL;
}

}  // namespace hawknet_hw
