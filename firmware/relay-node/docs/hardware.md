# Hardware guide

## Bill of materials

| Part | Recommendation | Approx. cost | Notes |
| --- | --- | --- | --- |
| MCU | Seeed Studio XIAO ESP32S3 | ~$7.50 | 8 MB OPI PSRAM, 8 MB flash, u.FL connector |
| Antenna | 2.4 GHz 3 dBi SMA whip + u.FL to SMA bulkhead pigtail | ~$5 | Mount upright on top of enclosure |
| Battery | Protected 18650 (3000 to 3500 mAh) or 3000 mAh LiPo pouch | ~$8 | ~40 to 55 h runtime at 50 to 70 mA |
| Charger | External 500 mA to 1 A USB-C LiPo charger (TP4056 + protection) | ~$2 | Avoids the XIAO's 100 mA onboard charge limit |
| Battery divider | 2x 100k ohm 1% resistors + 0.1 uF ceramic cap | <$1 | Connects `BAT+` to `GPIO1` (`ADC1_CH0`) |
| Power switch | SPDT slide switch in series with `BAT+` | <$1 | Prevents storage drain between events |

## Wiring

```text
BAT+ ---> [Power Switch] ---> XIAO 5V/BAT+ (via charger OUT+)
                          +-> [100k] --+-- [100k] ---> GND
                                       |
                                       +-- [0.1 uF] -> GND
                                       |
                                       +-> GPIO1 (ADC1_CH0, battery voltage sense)

XIAO u.FL ---> SMA bulkhead pigtail ---> 2.4 GHz 3 dBi whip antenna
```

If you omit the voltage divider, leave `CONFIG_HAWKNET_BATTERY_ADC_ENABLED=0` (or pull `GPIO1` low) and the firmware advertises `BACKBONE` (`0x13`) continuously.

## Relay Willingness voltage thresholds

When battery ADC sensing is enabled, the firmware scales the 2-bit `RelayWillingness` field in the Scan Response `versionAndFlags` byte:

| Cell voltage | Level | `versionAndFlags` | Behavior |
| --- | --- | --- | --- |
| `>= 3.70 V` | `BACKBONE` | `0x13` | Steers nearby tablets to relay foreign traffic through this unit |
| `3.55 V .. 3.69 V` | `PREFERRED` | `0x12` | Preferred relay |
| `3.45 V .. 3.54 V` | `NORMAL` | `0x11` | Standard peer |
| `< 3.45 V` | `MINIMAL` | `0x10` | Sheds foreign traffic load to protect remaining charge |

## Status LED (`GPIO21`, active-low on XIAO ESP32S3)

- **Slow pulse (1 blink every 3 s):** Idle, advertising and scanning.
- **Fast blink (5 Hz):** Active GATT `Sync Session` in progress.
- **Double blink:** New foreign Record stored in the `Relay Buffer`.

## FRC venue compliance

Wi-Fi is compiled out (`CONFIG_ESP_WIFI_ENABLED=n` in `sdkconfig.defaults`). The unit only transmits BLE advertising and GATT traffic on 2.4 GHz BLE channels.
