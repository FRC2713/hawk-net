#pragma once

#include "hawknet/types.hpp"

#include <cstdint>

namespace hawknet_hw {

// XIAO ESP32S3 defaults:
// - GPIO21: onboard user LED (active-low)
// - GPIO1 (ADC1_CH0): optional 1:1 battery voltage divider
constexpr int STATUS_LED_GPIO = 21;
constexpr bool STATUS_LED_ACTIVE_LOW = true;
constexpr bool BATTERY_ADC_ENABLED = false;  // Set true once 1:1 divider is wired to GPIO1

void hw_status_init();
void hw_led_set(bool on);

// Returns measured cell millivolts, or 0 if battery ADC is disabled.
int hw_read_battery_mv();

// Maps cell voltage to HawkNet 2-bit RelayWillingness.
hawknet::RelayWillingness hw_willingness_for_battery_mv(int mv);

}  // namespace hawknet_hw
