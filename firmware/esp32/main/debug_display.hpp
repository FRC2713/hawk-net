#pragma once

#include "status_screen.hpp"

namespace hawknet_hw {

// Set to false to leave the display and its backlight off, which saves battery.
constexpr bool DEBUG_DISPLAY_ENABLED = true;

// Seeed XIAO 1.47" IPS Touch Display carrier: JD9853A panel, 172 x 320, on SPI.
// XIAO pin -> ESP32-S3 GPIO, per Seeed's wiki and Seeed_GFX2 board config.
constexpr int LCD_SCLK_GPIO = 7;  // D8, shared with the microSD slot
constexpr int LCD_MOSI_GPIO = 9;  // D10, shared with the microSD slot
constexpr int LCD_CS_GPIO = 3;    // D2
constexpr int LCD_DC_GPIO = 4;    // D3
constexpr int LCD_RST_GPIO = 13;  // D17
// The backlight is LCD_BACKLIGHT_GPIO (GPIO12, D18) in battery_status.hpp.

constexpr int LCD_SPI_CLOCK_HZ = 40 * 1000 * 1000;

// Starts the panel and turns the backlight on. Returns false (and leaves the backlight off) on failure.
bool display_init();

// Redraws the rows that changed since the last call. No-op if display_init failed.
void display_show(const StatusLines& lines);

}  // namespace hawknet_hw
