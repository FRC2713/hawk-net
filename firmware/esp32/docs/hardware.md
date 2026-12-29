# Hardware guide

## Bill of materials and assembly

- [bom.md](bom.md) (and [bom.csv](bom.csv) for ordering): parts for one unit.
- [build-guide.md](build-guide.md): enclosure, flashing, and checkout.

## Board

The unit uses Seeed's [XIAO 1.47" IPS Touch Display (ESP32-S3)](https://wiki.seeedstudio.com/getting_started_1.47_inch_touch_display_esp32s3/): a XIAO ESP32-S3 Plus (ESP32-S3R8, 8 MB OPI PSRAM, 16 MB flash, u.FL jack) mounted on a carrier board with a 172 x 320 display, capacitive touch, microSD slot, two buttons, a microphone, an IMU, a JST battery socket, and a power slide switch.

![Power and wiring](images/wiring-overview.svg)

All you add are a LiPo in the JST socket and an antenna pigtail on the u.FL jack.

## Power

From Seeed's KiCad files for the XIAO ESP32-S3 Plus (V1.0) and the display carrier (v1.0, 2026-06-10):

- **Charger:** An SGM40567 linear charger on the XIAO ESP32-S3 Plus, fed from the USB-C port's 5 V rail, charging to 4.2 V.
- **Charge current:** Set by a 220k resistor on `IREF`. Using the formula from SGMicro's sister parts (24000 / R in kΩ), that works out to about **110 mA**. Seeed doesn't publish the figure; the [measurement step](build-guide.md#measure-charge-current-and-draw) confirms it on hardware.
- **Load sharing:** With USB plugged in, a diode feeds the 3.3 V regulator from USB and a PMOS disconnects the battery from the load so the full charge current goes into the cell. When unplugged, the PMOS reconnects the cell. Plugging or unplugging USB does not reboot the unit.
- **Power switch:** The carrier's slide switch sits between the JST socket and the XIAO's battery input, acting as the unit's on/off switch. **The cell only charges when the switch is on.** With the switch off, USB still powers the board.
- **No battery protection** on either board. Always use a LiPo with a built-in protection circuit.
- **Charge LED:** Red LED on the XIAO module lights while charging (it may be tucked behind the carrier).
- **Battery voltage:** The carrier divides the switched battery voltage by roughly 3 into `GPIO10` (`ADC1_CH9`). The KiCad files show 1M over 499k while the wiki lists 316k over 160k — the ratio matches within 1%. Firmware reads it by default.
- **Display backlight:** Driven by a MOSFET on `GPIO12` with a 1M pull-down, so it stays dark unless driven. Firmware holds it low at boot and turns it on once the [debug screen](#debug-screen) is ready.

## Battery size

The ~100 mA charge rate sets the practical cap on cell capacity. A battery larger than one overnight charge will start the next day partly empty.

| Cell | Charge from empty | Usable (about 85%) | Runtime at 60 mA | Runtime at 100 mA |
| --- | --- | --- | --- | --- |
| 1000 mAh | about 10 to 11 h | about 850 mAh | about 14 h | about 8.5 h |
| 1200 mAh | about 12 to 13 h | about 1000 mAh | about 17 h | about 10 h |
| 2000 mAh | about 20 h | about 1700 mAh | about 28 h | about 17 h |

The 60 to 100 mA operating draw is an estimate that leaves out the debug screen's backlight; **it has not been measured on this board yet.** Turn the display off (see [Debug screen](#debug-screen)) for the longest runtime. See [Measure charge current and draw](build-guide.md#measure-charge-current-and-draw).

Ways to run longer than a single day:

- **USB power bank in the stands.** Plug a power bank into the USB-C port. The unit runs off the bank and keeps the LiPo topped up, so the LiPo only bridges swaps and gaps.
- **Spare LiPos.** Because the battery unplugs from the JST socket, you can charge spares on a separate 1S LiPo charger and swap them at lunch. Always turn the power switch off before swapping.
- **Larger cell with longer charging.** A 2000 mAh cell runs roughly two days, but needs about 20 hours to recharge through the board.

Raising the charge current would require replacing the 0402 `IREF` resistor on the XIAO module. Don't do it: it's fine-pitch rework on a module already soldered to the carrier.

## Relay Willingness

Firmware scales the 2-bit `RelayWillingness` field in the Scan Response `versionAndFlags` byte based on cell voltage on the switched side of the power switch. While charging over USB, the cell sits near 4.2 V, so a plugged-in unit advertises `BACKBONE`. Set `BATTERY_ADC_ENABLED = false` in `main/battery_status.hpp` if you want it to always advertise `BACKBONE`.

| Cell voltage | Level | `versionAndFlags` | Behavior |
| --- | --- | --- | --- |
| `>= 3.70 V` | `BACKBONE` | `0x13` | Steers nearby tablets to relay foreign traffic through this unit |
| `3.55 V .. 3.69 V` | `PREFERRED` | `0x12` | Preferred relay |
| `3.45 V .. 3.54 V` | `NORMAL` | `0x11` | Standard Peer |
| `< 3.45 V` | `MINIMAL` | `0x10` | Sheds foreign traffic load to protect remaining charge |

Because the divider is high-impedance (about 330k), the firmware averages 16 ADC samples. Verify the logged `batt_mv` against a multimeter on your first unit.

## Pins used

| Function | GPIO | Notes |
| --- | --- | --- |
| Status LED | `GPIO21` | Yellow user LED on the XIAO module, active-low |
| Battery sense | `GPIO10` / `ADC1_CH9` | Carrier divider, about ÷3 |
| LCD backlight | `GPIO12` | On while the debug screen runs |
| LCD SPI clock | `GPIO7` (D8) | Shared with the microSD slot |
| LCD SPI data | `GPIO9` (D10) | Shared with the microSD slot |
| LCD chip select | `GPIO3` (D2) | |
| LCD data/command | `GPIO4` (D3) | |
| LCD reset | `GPIO13` (D17) | |

All other peripherals on the carrier (microSD, touch and IMU on I2C, buttons, microphone) stay idle. Seeed's [wiki](https://wiki.seeedstudio.com/getting_started_1.47_inch_touch_display_esp32s3/) has the full pin map.

## Status LED

![Status LED patterns](images/led-patterns.svg)

- **Short pulse every 3 s:** Idle, advertising and scanning.
- **Blinking once per second:** Active GATT `Sync Session` in progress.

The LED sits on the XIAO module behind the carrier. Whether you can see it from outside depends on your enclosure; the serial log prints the same state.

## Debug screen

The display shows live status in landscape, refreshed once a second:

| Line | Shows |
| --- | --- |
| `HawkNet Relay  h:mm:ss` | Uptime since boot |
| `Peer ID` | This unit's Peer ID |
| `BAT` | Cell voltage and the Relay Willingness it maps to: green `BACKBONE`, yellow `PREFERRED` or `NORMAL`, red `MINIMAL` |
| `BLE` | Radio mode (`ACTIVE`, `QUIET`, `IDLE`) and Peers in range |
| `Recs` / `Chans` | Records and Channels in the Relay Buffer |
| `Buf` | Relay Buffer bytes used and capacity |
| `Sync` | `idle`, or `IN` / `OUT` (yellow) during a Sync Session, with counts of finished and failed Sync Sessions |
| `Last` | Result of the last Sync Session, how long ago, and Records received and sent |
| `Heap` / `PSRAM` | Free internal RAM and PSRAM |

The panel is a JD9853A driven with ESP-IDF's ST7789 driver (it accepts the ST7789 init sequence). Orientation, the 34-pixel offset, and BGR color order come from Seeed_GFX2's driver for this board. If the image appears mirrored or shifted on your unit, adjust `esp_lcd_panel_mirror` or `LCD_Y_GAP` in `main/debug_display.cpp`.

The backlight uses battery. Set `DEBUG_DISPLAY_ENABLED = false` in `main/debug_display.hpp` to keep the display and backlight off.

## FRC venue compliance

FRC venue rules restrict Wi-Fi networks, not Bluetooth. Wi-Fi is completely compiled out (`CONFIG_ESP_WIFI_ENABLED=n` in `sdkconfig.defaults`), so the unit transmits only BLE advertising and GATT traffic on 2.4 GHz BLE channels.
