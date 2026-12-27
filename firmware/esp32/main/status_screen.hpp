#pragma once

#include "ble_transport.hpp"

#include "hawknet/types.hpp"

#include <array>
#include <cstdint>
#include <string>

namespace hawknet_hw {

// Text grid of the debug screen: 320 x 172 landscape, 5x7 glyphs drawn at 2x in 12 x 18 px cells.
constexpr int STATUS_COLS = 26;
constexpr int STATUS_ROWS = 9;

// RGB565 colors.
constexpr uint16_t COLOR_WHITE = 0xFFFF;
constexpr uint16_t COLOR_GREY = 0x8410;
constexpr uint16_t COLOR_GREEN = 0x07E0;
constexpr uint16_t COLOR_YELLOW = 0xFFE0;
constexpr uint16_t COLOR_RED = 0xF800;
constexpr uint16_t COLOR_CYAN = 0x07FF;

struct StatusLine {
    std::string text;  // At most STATUS_COLS characters.
    uint16_t color = COLOR_WHITE;

    bool operator==(const StatusLine& other) const { return text == other.text && color == other.color; }
    bool operator!=(const StatusLine& other) const { return !(*this == other); }
};

using StatusLines = std::array<StatusLine, STATUS_ROWS>;

struct StatusInputs {
    hawknet::PeerId peer_id{};
    int64_t now_ms = 0;
    int battery_mv = 0;  // 0 when the battery ADC is off.
    hawknet::RelayWillingness willingness = hawknet::RelayWillingness::BACKBONE;
    hawknet_ble::DebugSnapshot ble{};
    size_t free_internal_bytes = 0;
    size_t free_psram_bytes = 0;
};

// Lays out the debug screen. Platform-neutral so it can be checked off the device.
StatusLines format_status(const StatusInputs& in);

}  // namespace hawknet_hw
