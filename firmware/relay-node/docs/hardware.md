# Hardware guide

## Bill of materials and assembly

- [bom.md](bom.md) (and [bom.csv](bom.csv) for ordering): parts, tools, and consumables for one unit.
- [build-guide.md](build-guide.md): step-by-step wiring, enclosure, flashing, and checkout.

## Wiring

![Wiring overview](images/wiring-overview.svg)

A protected 18650 feeds a bq24074 power-path charger (Adafruit #4755). The charger's `OUT` runs from USB when the CHARGE port is plugged in and from the cell otherwise, so the unit keeps running through plugging and unplugging. The switch sits between `OUT` and the XIAO's `BAT+` pad, so the cell charges with the unit off, and the optional divider draws nothing when the switch is off.

The bq24074 has no battery undervoltage cutoff. The cell's built-in protection circuit provides it, which is why the BOM calls for a protected cell.

## Power and runtime

- **Charging:** 1 A from any USB charger or power bank, about 4 hours for a 3500 mAh cell. USB-PD isn't used; every PD source also supplies the plain 5 V this charger takes.
- **Usable capacity:** about 85% of the cell's rating, roughly 3000 mAh for a 3500 mAh cell.
- **Draw:** estimated 50 to 70 mA. **Not yet measured**; see [Measure the real draw](build-guide.md#measure-the-real-draw).

| Average draw | Runtime on one charge | Event days at about 12 h/day |
| --- | --- | --- |
| 60 mA | about 50 h | about 4 |
| 100 mA | about 30 h | about 2.5 |

If the measured draw comes in well above 100 mA, a 21700 cell (4000 to 5000 mAh) drops into the same design with a longer holder.

## Relay Willingness

Battery sensing is off by default. After wiring the divider, set `BATTERY_ADC_ENABLED = true` in `main/battery_status.hpp` and reflash. With it off, the firmware advertises `BACKBONE` (`0x13`) continuously.

With sensing on, the firmware scales the 2-bit `RelayWillingness` field in the Scan Response `versionAndFlags` byte by the voltage on the charger's `OUT` rail. That's the cell voltage on battery, and about 4.4 V on USB, so a plugged-in unit always advertises `BACKBONE`.

| `OUT` voltage | Level | `versionAndFlags` | Behavior |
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
