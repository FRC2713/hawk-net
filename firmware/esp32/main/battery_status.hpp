#pragma once

#include "hawknet/types.hpp"

#include <cstdint>

namespace hawknet_hw {

// Seeed XIAO 1.47" IPS Touch Display (XIAO ESP32-S3 Plus), per Seeed's KiCad files:
// - GPIO21: XIAO user LED (active-low)
// - GPIO10 (ADC1_CH9): battery sense. The display board divides the switched
//   battery (after its power slide switch) by about 3 (1M over 499k on the v1.0
//   KiCad files; the wiki lists 316k over 160k, the same ratio).
// - GPIO12: LCD backlight MOSFET gate, 1M pull-down on the board. Held low at boot;
//   debug_display.cpp turns it on once the panel is cleared.
constexpr int STATUS_LED_GPIO = 21;
constexpr bool STATUS_LED_ACTIVE_LOW = true;
constexpr int LCD_BACKLIGHT_GPIO = 12;
constexpr bool BATTERY_ADC_ENABLED = true;
// Battery millivolts = pin millivolts * NUM / DEN.
constexpr int BATTERY_DIVIDER_NUM = 1499;
constexpr int BATTERY_DIVIDER_DEN = 499;

void hw_status_init();
void hw_led_set(bool on);

// Returns measured cell millivolts, or 0 if battery ADC is disabled.
int hw_read_battery_mv();

// Maps cell voltage to HawkNet 2-bit RelayWillingness.
hawknet::RelayWillingness hw_willingness_for_battery_mv(int mv);

}  // namespace hawknet_hw
