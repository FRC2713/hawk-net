#include "status_screen.hpp"

#include <cstdarg>
#include <cstdio>

namespace hawknet_hw {

namespace {

StatusLine line(uint16_t color, const char* fmt, ...) {
    char buf[STATUS_COLS + 1];
    va_list args;
    va_start(args, fmt);
    std::vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    return StatusLine{buf, color};
}

const char* willingness_name(hawknet::RelayWillingness w) {
    switch (w) {
        case hawknet::RelayWillingness::BACKBONE: return "BACKBONE";
        case hawknet::RelayWillingness::PREFERRED: return "PREFERRED";
        case hawknet::RelayWillingness::NORMAL: return "NORMAL";
        case hawknet::RelayWillingness::MINIMAL: return "MINIMAL";
    }
    return "?";
}

const char* radio_mode_name(hawknet::RadioMode m) {
    switch (m) {
        case hawknet::RadioMode::ACTIVE: return "ACTIVE";
        case hawknet::RadioMode::QUIET: return "QUIET";
        case hawknet::RadioMode::IDLE: return "IDLE";
    }
    return "?";
}

// Formats a byte count in at most 6 characters: "512B", "12.3K", "4.0M".
std::string bytes_short(size_t bytes) {
    char buf[16];
    if (bytes < 1024) {
        std::snprintf(buf, sizeof(buf), "%uB", static_cast<unsigned>(bytes));
    } else if (bytes < 1024 * 1024) {
        std::snprintf(buf, sizeof(buf), "%.1fK", static_cast<double>(bytes) / 1024.0);
    } else {
        std::snprintf(buf, sizeof(buf), "%.1fM", static_cast<double>(bytes) / (1024.0 * 1024.0));
    }
    return buf;
}

// Formats a duration as "45s", "12m", "3h", or "2d".
std::string ago_short(int64_t ms) {
    char buf[16];
    int64_t s = ms / 1000;
    if (s < 60) {
        std::snprintf(buf, sizeof(buf), "%llds", static_cast<long long>(s));
    } else if (s < 3600) {
        std::snprintf(buf, sizeof(buf), "%lldm", static_cast<long long>(s / 60));
    } else if (s < 86400) {
        std::snprintf(buf, sizeof(buf), "%lldh", static_cast<long long>(s / 3600));
    } else {
        std::snprintf(buf, sizeof(buf), "%lldd", static_cast<long long>(s / 86400));
    }
    return buf;
}

}  // namespace

StatusLines format_status(const StatusInputs& in) {
    StatusLines out;
    const auto& b = in.ble;

    int64_t up_s = in.now_ms / 1000;
    out[0] = line(COLOR_CYAN, "HawkNet Relay  %3lld:%02lld:%02lld",
                  static_cast<long long>(up_s / 3600),
                  static_cast<long long>((up_s / 60) % 60),
                  static_cast<long long>(up_s % 60));

    out[1] = line(COLOR_GREY, "Peer ID %02x%02x%02x%02x",
                  in.peer_id[0], in.peer_id[1], in.peer_id[2], in.peer_id[3]);

    if (in.battery_mv <= 0) {
        out[2] = line(COLOR_GREY, "BAT  n/a   %s", willingness_name(in.willingness));
    } else {
        uint16_t color = COLOR_GREEN;
        if (in.willingness == hawknet::RelayWillingness::MINIMAL) {
            color = COLOR_RED;
        } else if (in.willingness != hawknet::RelayWillingness::BACKBONE) {
            color = COLOR_YELLOW;
        }
        out[2] = line(color, "BAT  %d.%02dV %s", in.battery_mv / 1000, (in.battery_mv % 1000) / 10,
                      willingness_name(in.willingness));
    }

    if (!b.ble_ready) {
        out[3] = line(COLOR_RED, "BLE  starting");
    } else {
        out[3] = line(COLOR_WHITE, "BLE  %-6s  Peers %u", radio_mode_name(b.radio_mode),
                      static_cast<unsigned>(b.peer_count));
    }

    out[4] = line(COLOR_WHITE, "Recs %-5u  Chans %u", static_cast<unsigned>(b.store.record_count),
                  static_cast<unsigned>(b.store.channel_count));

    out[5] = line(COLOR_WHITE, "Buf  %s / %s", bytes_short(b.store.total_bytes).c_str(),
                  bytes_short(b.buffer_capacity_bytes).c_str());

    if (b.syncing) {
        out[6] = line(COLOR_YELLOW, "Sync %-4s ok %u err %u", b.sync_is_initiator ? "OUT" : "IN",
                      static_cast<unsigned>(b.syncs_ok), static_cast<unsigned>(b.syncs_failed));
    } else {
        out[6] = line(COLOR_WHITE, "Sync idle ok %u err %u", static_cast<unsigned>(b.syncs_ok),
                      static_cast<unsigned>(b.syncs_failed));
    }

    if (b.last_sync_ms <= 0) {
        out[7] = line(COLOR_GREY, "Last none");
    } else {
        out[7] = line(b.last_sync_ok ? COLOR_WHITE : COLOR_RED, "Last %-4s %3s rx%u tx%u",
                      b.last_sync_ok ? "ok" : "FAIL", ago_short(in.now_ms - b.last_sync_ms).c_str(),
                      static_cast<unsigned>(b.last_sync_rx), static_cast<unsigned>(b.last_sync_tx));
    }

    out[8] = line(COLOR_GREY, "Heap %s  PSRAM %s", bytes_short(in.free_internal_bytes).c_str(),
                  bytes_short(in.free_psram_bytes).c_str());

    return out;
}

}  // namespace hawknet_hw
