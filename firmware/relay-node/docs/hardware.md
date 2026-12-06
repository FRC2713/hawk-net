# Hardware guide

## Bill of materials and assembly

- [bom.md](bom.md) (and [bom.csv](bom.csv) for ordering): parts, tools, and consumables for one unit.
- [build-guide.md](build-guide.md): step-by-step wiring, enclosure, flashing, and checkout.

## Wiring

![Wiring overview](images/wiring-overview.svg)

The switch sits on the charger's output, so the cell charges with the unit off, and the divider draws no current when the switch is off. Only the cell connects to `B+` / `B-`; a load on `B-` bypasses the charger's protection.

Battery sensing is off by default. After wiring the divider, set `BATTERY_ADC_ENABLED = true` in `main/battery_status.hpp` and reflash. With it off, the firmware advertises `BACKBONE` (`0x13`) continuously.

## Relay Willingness voltage thresholds

When battery ADC sensing is enabled, the firmware scales the 2-bit `RelayWillingness` field in the Scan Response `versionAndFlags` byte:

| Cell voltage | Level | `versionAndFlags` | Behavior |
| --- | --- | --- | --- |
| `>= 3.70 V` | `BACKBONE` | `0x13` | Steers nearby tablets to relay foreign traffic through this unit |
| `3.55 V .. 3.69 V` | `PREFERRED` | `0x12` | Preferred relay |
| `3.45 V .. 3.54 V` | `NORMAL` | `0x11` | Standard peer |
| `< 3.45 V` | `MINIMAL` | `0x10` | Sheds foreign traffic load to protect remaining charge |

## Status LED (`GPIO21`, active-low on XIAO ESP32S3)

![Status LED patterns](images/led-patterns.svg)

- **Short pulse every 3 s:** Idle, advertising and scanning.
- **Blinking once per second:** Active GATT `Sync Session` in progress.

## FRC venue compliance

Wi-Fi is compiled out (`CONFIG_ESP_WIFI_ENABLED=n` in `sdkconfig.defaults`). The unit only transmits BLE advertising and GATT traffic on 2.4 GHz BLE channels.
