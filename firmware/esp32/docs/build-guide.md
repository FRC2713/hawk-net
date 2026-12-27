# Build guide

Assembly for one Relay Peer. There's no soldering; plan on about 20 minutes per unit plus print time. Parts are listed in [bom.md](bom.md).

## Before you start

**LiPo safety.** A LiPo pouch can catch fire if punctured, crushed, shorted, or charged backwards.

- Use a LiPo with a **built-in protection circuit**. Neither board has one.
- **Check the plug polarity** before plugging in (step 1). JST PH plugs come wired both ways, and a reversed cell can destroy the charger.
- Don't bend, puncture, or squeeze the pouch. Leave room around it in the enclosure.
- Throw out (recycle) any pouch that's puffy, dented, or below 3.0 V.
- Charge on a hard, non-flammable surface. Not in a backpack.

**What you're building:**

![Power and wiring: LiPo into the board's JST socket through the power slide switch to the XIAO's charger, USB-C for charging and flashing, u.FL pigtail to an RP-SMA bulkhead and whip antenna](images/wiring-overview.svg)

## 1. Check the battery

1. Measure the LiPo with a multimeter at its plug. It should read 3.0 V to 4.2 V.
2. Find the `+` and `−` marks next to the board's JST battery socket (see the board photos on Seeed's [wiki](https://wiki.seeedstudio.com/getting_started_1.47_inch_touch_display_esp32s3/)).
3. Line the plug up with the socket the way it will go in. The **red** wire must land on `+`. If it lands on `−`, don't plug it in: get a cell with the other polarity, or carefully swap the two crimped pins in the plug housing.

## 2. Flash the firmware (bench test)

Do this before the battery goes in. Set the power slide switch **off** and plug the board into your computer with a data USB-C cable. Run from the repo root:

```bash
pio run -e xiao_esp32s3 -t upload
pio device monitor
```

(Or with ESP-IDF: `idf.py set-target esp32s3 && idf.py -p /dev/cu.usbmodem* flash monitor`.)

You should see a line like:

```text
Starting HawkNet v1 Relay Peer (Peer ID=1a2b3c4d)
```

**Write down the Peer ID**; you'll put it on the unit's label. It's generated on first boot and stored in flash, so it survives reflashing unless you erase flash.

A new board runs Seeed's factory demo on the display. After flashing, the display shows the [debug screen](hardware.md#debug-screen) and the Peer ID is on its second line.

If the upload can't connect, put the ESP32-S3 in download mode: hold the module's BOOT button while you plug in USB, then retry.

## 3. Prepare the enclosure

| Cutout | Size | Placement |
| --- | --- | --- |
| RP-SMA bulkhead | 6.5 mm round | **Lid**, so the antenna stands upright |
| USB-C | 9.5 x 4 mm if the receptacle reaches the wall, 12 x 7 mm if it sits back | Lined up with the board's USB-C port |
| Power switch | Slot over the slide switch, wide enough for a fingertip or a pen tip | Lined up with the board's slide switch |

Add a printed **backstop** behind the board's far edge so plugging in a cable pushes against the box, not the board. Leave a pocket for the LiPo with 1 to 2 mm of clearance on every side.

Seeed's wiki links a [community enclosure](https://www.printables.com/model/1843008-enclosure-for-xiao-147-ips-touch-display-esp32nrf5) for this board. It's a starting point; it has no antenna hole or battery pocket sized for item 2.

## 4. Mount everything

1. **Snap the pigtail's u.FL plug onto the module's antenna jack.** Line it up squarely and press straight down until it clicks. The jack is rated for only about 30 mating cycles, so do this once. Put a small piece of Kapton over it to keep it seated.
2. Mount the RP-SMA bulkhead through the lid hole with the lock washer inside and tighten the nut. Route the pigtail without a sharp bend near the u.FL end.
3. Stick the board down with foam tape, USB-C in its opening and the far edge against the backstop.
4. Stick the LiPo in its pocket with foam tape, away from the antenna end of the module.
5. With the switch **off**, plug the LiPo into the JST socket (polarity checked in step 1).

## 5. First power-up

1. Slide the switch **on**. The unit boots on battery.
2. **Charging check.** Plug a USB charger into the USB-C port. The unit keeps running without a reboot and the cell starts charging. Unplug: it keeps running. Watch the serial log (`pio device monitor`) to confirm uptime doesn't reset.
3. Compare the `batt_mv` value in the status log (every 30 seconds) to your multimeter across the cell. They should be within about 50 mV. If they aren't, adjust `BATTERY_DIVIDER_NUM` / `BATTERY_DIVIDER_DEN` in `main/battery_status.hpp`.
4. Charge until full: about 10 to 12 hours for a 1000 mAh cell. The cell reads about 4.2 V when done.

## 6. Over-the-air check

1. Screw the whip antenna onto the bulkhead.
2. On a phone, install a BLE scanner app (for example, nRF Connect).
3. Scan. The unit should appear advertising service UUID `27130001-7268-7220-7363-6f7574696e67`, with service data in the scan response.
4. Walk away from it and confirm it's still visible past 20 m in an open room.
5. With a scouting tablet on the Mesh nearby, the serial log should show a `Sync Session`.

## 7. Close up and label

1. Screw the lid on.
2. Label the unit with its number and Peer ID from step 2.
3. Record the unit number, Peer ID, battery size, and build date in the team's inventory.

## Measure charge current and draw

Neither the charge current (about 110 mA by calculation) nor the draw (60 to 100 mA estimated, before the debug screen's backlight) has been measured on this board. On the first unit you build, with an inline USB power meter between the charger and the board:

1. **Draw.** With the cell full (no charging), the meter reads only what the unit uses. Note the average over a few minutes, including some time with a tablet syncing.
2. **Charge current.** Run the cell down to about 3.7 V, plug in, and read the meter. Subtract the draw from step 1.

Record both numbers in [hardware.md](hardware.md#battery-size).

## Troubleshooting

| Symptom | Likely cause |
| --- | --- |
| No serial port when plugged in | Charge-only USB cable. Use a data cable. |
| Upload can't connect | Hold BOOT while plugging in USB, then retry. |
| Monitor shows nothing after boot | Logs go out the USB Serial/JTAG port. ESP-IDF versions before 5.1 don't mirror the console there by default; update ESP-IDF or set `CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG=y`. |
| Runs on USB, dead on battery | Power switch off, cell flat, or the cell's protection circuit tripped after a deep discharge. Plug in USB with the switch on for a few minutes. |
| Cell never charges | Power switch off. The switch sits between the cell and the charger. |
| `batt_mv` reads well off the multimeter | Divider values differ on your board revision. Adjust `BATTERY_DIVIDER_NUM` / `BATTERY_DIVIDER_DEN`. |
| Display shows Seeed's demo after flashing | Old firmware still running. Reflash. |
| Display dark after flashing | `DEBUG_DISPLAY_ENABLED` is `false` in `main/debug_display.hpp`, or the panel failed to start: look for `hawknet_lcd` errors in the serial log. |
| Short range | Pigtail not seated on the u.FL jack, SMA/RP-SMA gender mismatch (the center pin is missing on one side), or the antenna lying flat. |
