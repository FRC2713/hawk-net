# Build guide

Step-by-step assembly for one ESP32 Relay Peer. No soldering is required; plan on about 20 minutes per unit plus 3D-print time. Parts are listed in [bom.md](bom.md).

## Before you start

**LiPo safety.** A LiPo pouch can catch fire if punctured, crushed, shorted, or charged backwards.

- Use a LiPo with a **built-in protection circuit**. Neither board has one.
- **Check the plug polarity** before plugging it in (step 1). JST PH plugs come wired both ways, and a reversed cell can destroy the charger.
- Don't bend, puncture, or squeeze the pouch. Leave clearance around it in the enclosure.
- Recycle any pouch that is puffy, dented, or below 3.0 V.
- Charge on a hard, non-flammable surface — never inside a backpack.

**What you're building:**

![Power and wiring: LiPo into the board's JST socket through the power slide switch to the XIAO's charger, USB-C for charging and flashing, u.FL pigtail to an RP-SMA bulkhead and whip antenna](images/wiring-overview.svg)

## 1. Check the battery

1. Measure the LiPo with a multimeter at its plug. It should read between 3.0 V and 4.2 V.
2. Locate the `+` and `−` marks next to the board's JST battery socket (shown in the photos on Seeed's [wiki](https://wiki.seeedstudio.com/getting_started_1.47_inch_touch_display_esp32s3/)).
3. Hold the plug up to the socket the way it will insert. The **red** wire must line up with `+`. If it lines up with `−`, **do not plug it in** — either use a cell with the right polarity or carefully swap the two crimped pins in the plug housing.

## 2. Flash the firmware (bench test)

Flash the board before connecting the battery. Set the power slide switch **off**, plug the board into your computer with a data-capable USB-C cable, and run from `firmware/esp32`:

```bash
pio run -e xiao_esp32s3 -t upload
pio device monitor
```

(Or with ESP-IDF: `idf.py set-target esp32s3 && idf.py -p /dev/cu.usbmodem* flash monitor`.)

You should see a startup line like:

```text
Starting HawkNet v1 Relay Peer (Peer ID=1a2b3c4d)
```

**Write down the Peer ID** for the unit's label. It is generated on first boot and saved in flash, so it survives reflashing unless you erase flash.

A brand-new board boots into Seeed's factory demo on the display. Once flashed, the display switches to the [debug screen](hardware.md#debug-screen) with the Peer ID on the second line.

If the upload can't connect, put the ESP32-S3 into download mode: hold the module's BOOT button while plugging in USB, then try again.

## 3. Prepare the enclosure

| Cutout | Size | Placement |
| --- | --- | --- |
| RP-SMA bulkhead | 6.5 mm round | **Lid**, so the antenna stands upright |
| USB-C | 9.5 x 4 mm if the receptacle reaches the wall, 12 x 7 mm if it sits back | Lined up with the board's USB-C port |
| Power switch | Slot over the slide switch, wide enough for a fingertip or pen tip | Lined up with the board's slide switch |

Add a printed **backstop** behind the board's far edge so plugging in a USB-C cable pushes against the enclosure instead of flexing the board. Leave 1 to 2 mm of clearance on every side of the LiPo pocket.

Seeed's wiki links a [community enclosure](https://www.printables.com/model/1843008-enclosure-for-xiao-147-ips-touch-display-esp32nrf5) for this board. It's a useful starting point, though it has no antenna hole or battery pocket sized for item 2.

## 4. Mount everything

1. **Snap the pigtail's u.FL plug onto the module's antenna jack.** Line it up squarely and press straight down until it clicks. The jack is rated for only about 30 mating cycles, so seat it once and place a small strip of Kapton tape over it to hold it in place.
2. Mount the RP-SMA bulkhead through the lid hole with the lock washer inside and tighten the nut. Route the pigtail smoothly without a sharp bend near the u.FL plug.
3. Secure the board with foam tape, with the USB-C port in its cutout and the far edge resting against the backstop.
4. Secure the LiPo in its pocket with foam tape, away from the antenna end of the module.
5. With the power switch **off**, plug the LiPo into the JST socket (using the polarity you verified in step 1).

## 5. First power-up

1. Slide the power switch **on**. The unit should boot on battery.
2. **Charging check.** Plug a USB charger into the USB-C port. The unit should stay running without rebooting while the cell charges. Unplug USB — it should keep running. Watch the serial log (`pio device monitor`) to confirm uptime never resets.
3. Compare `batt_mv` in the status log (printed every 30 seconds) against your multimeter reading across the cell. They should agree within about 50 mV; if not, adjust `BATTERY_DIVIDER_NUM` / `BATTERY_DIVIDER_DEN` in `main/battery_status.hpp`.
4. Charge until full — about 10 to 12 hours for a 1000 mAh cell, reading about 4.2 V when done.

## 6. Over-the-air check

1. Screw the whip antenna onto the RP-SMA bulkhead.
2. Install a BLE scanner app on a phone (such as nRF Connect).
3. Scan and confirm the unit appears advertising service UUID `27130001-7268-7220-7363-6f7574696e67`, with service data in the scan response.
4. Walk away and check that it stays visible past 20 m in an open room.
5. Bring a nearby HawkNet Peer (such as an Android device running HawkNet) into range and confirm the serial log shows a `Sync Session`.

## 7. Close up and label

1. Screw on the lid.
2. Label the enclosure with the unit number and the Peer ID from step 2.
3. Log the unit number, Peer ID, battery size, and build date in your team's inventory.

## Measure charge current and draw

Neither the charge current (about 110 mA calculated) nor the operating draw (60 to 100 mA estimated, excluding the debug screen backlight) has been measured on this board yet. On the first unit you assemble, put an inline USB power meter between the charger and the board:

1. **Draw.** With the cell full (no charging), the meter shows only what the unit draws. Average it over a few minutes, including a stretch with a nearby Peer syncing.
2. **Charge current.** Run the cell down to about 3.7 V, plug in, read the meter, and subtract the draw from step 1.

Record both measurements in [hardware.md](hardware.md#battery-size).

## Troubleshooting

| Symptom | Likely cause |
| --- | --- |
| No serial port when plugged in | Charge-only USB cable. Switch to a data-capable cable. |
| Upload can't connect | Hold BOOT while plugging in USB, then retry. |
| Monitor shows nothing after boot | Logs go to the USB Serial/JTAG port. ESP-IDF versions before 5.1 don't mirror the console there by default; update ESP-IDF or set `CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG=y`. |
| Runs on USB, dead on battery | Power switch is off, cell is flat, or the cell's protection circuit tripped after deep discharge. Plug in USB with the switch on for a few minutes. |
| Cell never charges | Power switch is off. The switch sits between the cell and the charger. |
| `batt_mv` is far off the multimeter | Divider resistor values differ on your board revision. Adjust `BATTERY_DIVIDER_NUM` / `BATTERY_DIVIDER_DEN`. |
| Display still shows Seeed's demo after flashing | Old firmware is still running. Reflash. |
| Display is dark after flashing | `DEBUG_DISPLAY_ENABLED` is `false` in `main/debug_display.hpp`, or the panel failed to initialize — check the serial log for `hawknet_lcd` errors. |
| Short range | Pigtail isn't seated on the u.FL jack, SMA/RP-SMA gender mismatch (missing center pin on one side), or the antenna is lying flat. |
