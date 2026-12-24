# Build guide

Step-by-step assembly for one Relay Peer. Plan on about an hour per unit for a first build, less once you have a batch going. Parts are listed in [bom.md](bom.md).

## Before you start

**Lithium cell safety.** An 18650 can deliver enough current to melt wire and start a fire if shorted.

- Use a **protected** cell. The charger has no low-voltage cutoff; the protection circuit inside the cell stops it from being drained to a damaging voltage.
- Insert the cell into its holder **last**, after all wiring is done and checked.
- Never let the red and black leads of the holder touch while a cell is in it.
- Do not solder directly to the cell. Use the holder.
- Throw out (recycle) any cell with a dented can, torn wrap, or a voltage below 2.5 V.
- Charge on a hard, non-flammable surface. Not in a backpack.

**What you are building:**

![Wiring overview: protected 18650 cell to the bq24074 charger's LIPO and GND, charger OUT through the toggle switch to XIAO BAT+, charger GND to XIAO BAT-, optional 100k/100k divider with 0.1 uF cap to D0/GPIO1, u.FL pigtail to whip antenna](images/wiring-overview.svg)

How the power works:

1. **The charger's power path does the switching.** With USB plugged into the CHARGE port, the charger's `OUT` runs from USB (at most 4.4 V) and charges the cell at the same time. Unplugged, `OUT` runs from the cell. The unit doesn't reboot when you plug in or unplug.
2. **The switch sits between `OUT` and the XIAO.** The cell charges whether the switch is on or off.
3. **Power goes into the XIAO's `BAT+` / `BAT-` pads**, not the `5V` pin. The `5V` pin is tied to the XIAO's own USB port.

## 1. Test the parts

Catch dead parts before you solder them in.

1. Measure the cell with a multimeter. It should read 3.0 V to 4.2 V.
2. Plug the XIAO into your computer with a data USB-C cable. A new board usually runs a factory blink sketch; at minimum a serial port should appear (`ls /dev/cu.usbmodem*` on macOS, a COM port on Windows).
3. Plug a USB charger into the charger board. The green PGOOD LED should light.

## 2. Flash the firmware (bench test)

Flash before assembly so a bad board is easy to swap. Run from the repo root:

```bash
pio run -e xiao_esp32s3 -t upload
pio device monitor
```

(Or with ESP-IDF: `idf.py set-target esp32s3 && idf.py -p /dev/cu.usbmodem* flash monitor`.)

You should see a line like:

```text
Starting HawkNet v1 Relay Peer (Peer ID=1a2b3c4d)
```

and the orange user LED should blink briefly every 3 seconds. **Write down the Peer ID**; you'll put it on the unit's label. It's generated on first boot and stored in flash, so it survives reflashing unless you erase flash.

![Status LED timing: idle shows a half-second pulse every 3 seconds; syncing blinks on and off every half second](images/led-patterns.svg)

If the upload fails to connect, hold the **B** (BOOT) button, tap **R** (RESET), release BOOT, and try again.

## 3. Wire the power path

Keep these two diagrams open while you solder:

![XIAO ESP32S3 front and back: D0/GPIO1 and GND pins on the front, BAT+ and BAT- pads on the back, u.FL jack, BOOT and RESET buttons, user and charge LEDs](images/xiao-pinout.svg)

![Charger pads: OUT to the switch, GND to XIAO BAT-, LIPO to the cell holder red lead, GND to the cell holder black lead; other pads left alone](images/charger-board.svg)

Cut wires long enough to reach across the enclosure with some slack (about 8 to 10 cm). Tin every wire end and pad before joining them.

1. **Cell holder to charger.** Solder the holder's red lead to `LIPO` and black lead to a `GND` pad on the charger. Leave the cell out. (The charger also has a JST-PH "Lipo Batt" socket on the same net. Solder to the pads instead: JST battery leads come in both polarities.)
2. **Charger to switch.** Solder a red wire from the charger's `OUT` pad to the toggle switch's **center** lug. Slide heat-shrink onto the wire first and shrink it over the lug afterward.
3. **Switch to XIAO.** Solder a red wire from **one outer** lug to the **`BAT+`** pad on the underside of the XIAO. Leave the other outer lug empty.

   ![Toggle switch side view: center lug from charger OUT, one outer lug to XIAO BAT+, the other outer lug left empty](images/switch-wiring.svg)

4. **Ground.** Solder a black wire from another charger `GND` pad to the **`BAT-`** pad on the underside of the XIAO.
5. Add a dab of hot glue or a strip of Kapton over the two battery-pad joints on the XIAO. These pads tear off easily if the wires get yanked.

Leave the charger's other pads (`VBUS`, `CE`, `ISET`, `THERM`, `EN1`, `EN2`) and solder jumpers alone. The defaults (1 A charge) are what you want.

Check with the multimeter (cell still out):

- Continuity from charger `OUT` to XIAO `BAT+` with the switch on, open with it off.
- **No** continuity between XIAO `BAT+` and `BAT-` (a reading near 0 ohms means a short; find it before going further).

## 4. Add the battery-sense divider (optional)

Skip this step if you're not using items 8 and 9 from the BOM. Without it the unit always advertises `BACKBONE`.

![Divider as built: R1 from BAT+ to the sense node, R2 and the capacitor from the sense node to GND, sense node wired to D0](images/divider-assembly.svg)

1. Twist one lead of each 100k resistor together with one leg of the 0.1 uF capacitor and solder them. This junction is the sense node.
2. Solder a thin (28 to 30 AWG) wire from the sense node to the XIAO's **`D0`** pin (GPIO1, top-left pin next to the USB connector, also labeled `A0`).
3. Solder the free end of the first resistor to the XIAO `BAT+` pad wire (the switched side, so the divider draws nothing when the unit is off).
4. Solder the free end of the second resistor and the free leg of the capacitor together to the XIAO **`GND`** pin.
5. Cover the whole divider in heat-shrink so no leads can touch anything else.

The divider measures the charger's `OUT` rail. On battery that's the cell voltage. Plugged in, it's about 4.4 V, so the unit advertises `BACKBONE` whenever it's on external power.

Then turn sensing on in firmware. In `main/battery_status.hpp`, change:

```cpp
constexpr bool BATTERY_ADC_ENABLED = false;
```

to `true`, and reflash (step 2). The status log line every 30 seconds will now show a real `batt_mv` value.

## 5. Prepare the enclosure

![Cutout positions on the lid, front wall, left wall, and right wall for a 100 x 55 x 30 mm interior](images/enclosure-cutouts.svg)

| Cutout | Size | Placement |
| --- | --- | --- |
| RP-SMA bulkhead | 6.5 mm round | **Lid**, so the antenna stands upright |
| Toggle switch | 6.5 mm round | Front wall, centered |
| Charger USB-C | 9.5 x 4 mm if the receptacle reaches the wall, 12 x 7 mm if it sits back | Left wall, lined up with the charger's USB-C port |
| XIAO USB-C | Same rule | Right wall, lined up with the XIAO's USB-C port; used for reflashing |
| LED window | 3 mm round, or print the lid in clear/translucent filament | Over the XIAO's orange user LED |

Add a printed **backstop** rib behind each board's far edge so plugging in a cable pushes against the box, not the board's solder joints.

Label the two USB-C openings **CHARGE** and **DATA** on the outside. Plugging into DATA powers the XIAO directly for flashing, but it won't charge the cell at a useful rate.

If 3D printing, model the cutouts in rather than drilling. Leave at least 2 mm of wall around each hole, except at a 9.5 x 4 mm USB opening, where the wall should thin to 1.5 mm or less so the plug seats fully.

## 6. Mount everything

![Top view inside the enclosure: cell holder along the back wall, charger front-left with USB-C to the left wall, switch front-center, XIAO front-right with USB-C to the right wall, backstops behind each board](images/enclosure-layout.svg)

1. Stick the charger to the enclosure floor with foam tape so its USB-C port lines up with the CHARGE opening on the left wall and its far edge touches the backstop.
2. Stick the XIAO down the same way with its USB-C port in the DATA opening on the right wall. Keep the XIAO's antenna end away from the cell holder; the metal cell can shield the antenna.
3. Stick the cell holder down along the back wall.
4. Mount the toggle switch through the front-wall hole and tighten the nut.
5. Mount the RP-SMA bulkhead through the lid hole with the lock washer inside and tighten the nut.
6. **Snap the pigtail's u.FL plug onto the XIAO's antenna connector.** Line it up squarely and press straight down until it clicks. The connector is rated for only about 30 mating cycles, so do this once and don't use it as a disconnect. Put a small piece of Kapton over it to keep it seated.
7. Route the pigtail cable so it isn't sharply bent near the u.FL end.

## 7. First power-up

1. Turn the switch **off**.
2. Insert the cell into the holder, minding polarity.
3. Turn the switch **on**. The orange LED should blink every 3 seconds.
4. **Power-path check.** With the unit running on the cell, plug a USB charger into CHARGE. The green PGOOD LED lights, the orange CHG LED lights while the cell charges, and the XIAO's LED keeps pulsing with no pause. Unplug: the LED keeps pulsing. A pause or restart means the unit rebooted; check the `OUT` and `GND` joints.
5. If you added the divider: plug a laptop into DATA, run `pio device monitor`, and compare the logged `batt_mv` to your multimeter reading across the cell. They should be within about 50 mV. (The DATA port also powers the XIAO, so unplug CHARGE for this reading.)
6. Leave the unit on the charger until the CHG LED goes out. That's a full cell.

## 8. Over-the-air check

1. Screw the whip antenna onto the bulkhead.
2. On a phone, install a BLE scanner app (for example, nRF Connect).
3. Scan. The unit should appear advertising service UUID `27130001-7268-7220-7363-6f7574696e67`, with service data in the scan response.
4. Walk away from it and confirm it's still visible past 20 m in an open room.
5. With a scouting tablet on the Mesh nearby, the LED should switch to blinking once per second during a `Sync Session`.

## 9. Close up and label

1. Screw the lid on.
2. Label the unit with its number and Peer ID from step 2.
3. Record the unit number, Peer ID, cell brand, and build date in the team's inventory.

## Measure the real draw

The 50 to 70 mA draw used in the runtime estimates hasn't been measured yet. On the first unit you build:

1. Charge the cell until the CHG LED goes out.
2. Switch the unit on and plug an inline USB power meter between the charger and the CHARGE port.
3. With the cell full, the charger isn't charging, so the meter reads only what the unit draws. Note the average over a few minutes, including some time with a tablet syncing.

Record the number in [hardware.md](hardware.md#power-and-runtime).

## Troubleshooting

| Symptom | Likely cause |
| --- | --- |
| No serial port when plugged in | Charge-only USB cable. Use a data cable. |
| Upload can't connect | Hold BOOT, tap RESET, release BOOT, retry. |
| Monitor shows nothing after boot | Logs go out the USB Serial/JTAG port. ESP-IDF versions before 5.1 don't mirror the console there by default; update ESP-IDF or set `CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG=y`. |
| Works on USB, dead on battery | Switch wired to the wrong lugs, a cold joint on `LIPO` or the XIAO `BAT+` / `BAT-` pads, or cell reversed. Measure voltage at the XIAO pads with the switch on. |
| Dead on battery even with good wiring | The cell's protection circuit tripped after a deep discharge. Plug in USB for a few minutes to reset it. |
| Reboots when USB is plugged in or pulled | Loose `OUT` or `GND` joint on the charger, or the wire to the XIAO is too thin. Reflow the joints. |
| PGOOD LED off with USB plugged in | Bad cable or charger. Try another. |
| CHG LED never lights | Cell missing or reversed, or the `ISET` jumper was cut. |
| XIAO red LED flickers with only DATA plugged in and switch off | Normal. The XIAO's onboard charger sees no battery. |
| `batt_mv` reads about double what you expect, or 0 | Divider wired to the wrong pin or the wrong side of the switch. It must go to `D0` / GPIO1. With the switch off and only DATA connected, `batt_mv` near 0 is expected. |
| Short range | Pigtail not seated on the u.FL connector, SMA/RP-SMA gender mismatch (the center pin is missing on one side), or the antenna lying flat. |
