# Build guide

Step-by-step assembly for one Relay Peer. Plan on about an hour per unit for a first build, less once you have a batch going. Parts are listed in [bom.md](bom.md).

## Before you start

**Lithium cell safety.** An 18650 can deliver enough current to melt wire and start a fire if shorted.

- Insert the cell into its holder **last**, after all wiring is done and checked.
- Never let the red and black leads of the holder touch while a cell is in it.
- Do not solder directly to the cell. Use the holder.
- Throw out (recycle) any cell with a dented can, torn wrap, or a voltage below 2.5 V.
- Charge on a hard, non-flammable surface where someone can see it. Not in a backpack.

**What you are building:**

![Wiring overview: 18650 cell to TP4056 B+/B-, OUT+ through toggle switch to XIAO BAT+, OUT- to XIAO BAT-, optional 100k/100k divider with 0.1 uF cap to D0/GPIO1, u.FL pigtail to whip antenna](images/wiring-overview.svg)

Three rules hold the whole design together:

1. **Only the cell connects to `B+` / `B-`.** Everything else connects to `OUT+` / `OUT-`. Wiring a load to `B-` bypasses the over-discharge and short-circuit protection.
2. **The switch sits between `OUT+` and the XIAO**, not between the cell and the charger. That way the cell still charges with the switch off.
3. **Power goes into the XIAO's `BAT+` / `BAT-` pads**, not the `5V` pin. The `5V` pin is tied to USB VBUS.

## 1. Test the parts

Catch dead parts before you solder them in.

1. Measure the cell with a multimeter. It should read 3.0 V to 4.2 V.
2. Plug the XIAO into your computer with a data USB-C cable. A new board usually runs a factory blink sketch; at minimum a serial port should appear (`ls /dev/cu.usbmodem*` on macOS, a COM port on Windows).
3. Put the cell in its holder, touch the holder leads to the TP4056 `B+` / `B-` pads (red to `B+`), and plug USB into the charger. The charge LED (usually red) should light. Remove the cell from the holder when done.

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

![TP4056 module pads: OUT+ to switch, B+ to cell red lead, B- to cell black lead only, OUT- to XIAO BAT-](images/tp4056-module.svg)

Cut wires long enough to reach across the enclosure with some slack (about 8 to 10 cm). Tin every wire end and pad before joining them.

1. **Cell holder to charger.** Solder the holder's red lead to `B+` and black lead to `B-` on the TP4056 module. Leave the cell out.
2. **Charger to switch.** Solder a red wire from `OUT+` to the toggle switch's **center** lug. Slide heat-shrink onto the wire first and shrink it over the lug afterward.
3. **Switch to XIAO.** Solder a red wire from **one outer** lug to the **`BAT+`** pad on the underside of the XIAO. Leave the other outer lug empty.

   ![Toggle switch side view: center lug from TP4056 OUT+, one outer lug to XIAO BAT+, the other outer lug left empty](images/switch-wiring.svg)

4. **Ground.** Solder a black wire from `OUT-` to the **`BAT-`** pad on the underside of the XIAO.
5. Add a dab of hot glue or a strip of Kapton over the two battery-pad joints. These pads tear off easily if the wires get yanked.

Check with the multimeter (cell still out):

- Continuity from `OUT+` to XIAO `BAT+` with the switch on, open with it off.
- **No** continuity between XIAO `BAT+` and `BAT-` (a reading near 0 ohms means a short; find it before going further).

## 4. Add the battery-sense divider (optional)

Skip this step if you're not using items 8 and 9 from the BOM. Without it the unit always advertises `BACKBONE`.

![Divider as built: R1 from BAT+ to the sense node, R2 and the capacitor from the sense node to GND, sense node wired to D0](images/divider-assembly.svg)

1. Twist one lead of each 100k resistor together with one leg of the 0.1 uF capacitor and solder them. This junction is the sense node.
2. Solder a thin (28 to 30 AWG) wire from the sense node to the XIAO's **`D0`** pin (GPIO1, top-left pin next to the USB connector, also labeled `A0`).
3. Solder the free end of the first resistor to the XIAO `BAT+` pad wire (the switched side, so the divider draws nothing when the unit is off).
4. Solder the free end of the second resistor and the free leg of the capacitor together to the XIAO **`GND`** pin.
5. Cover the whole divider in heat-shrink so no leads can touch anything else.

Then turn sensing on in firmware. In `main/battery_status.hpp`, change:

```cpp
constexpr bool BATTERY_ADC_ENABLED = false;
```

to `true`, and reflash (step 2). The status log line every 30 seconds will now show a real `batt_mv` value.

## 5. Prepare the enclosure

Cutouts, all on the walls unless noted:

| Cutout | Size | Placement |
| --- | --- | --- |
| RP-SMA bulkhead | 6.5 mm round | **Lid**, so the antenna stands upright |
| Toggle switch | 6.5 mm round | Front wall, centered |
| Charger USB-C | about 10 x 4.5 mm slot | Left wall, lined up with the TP4056 USB-C port |
| XIAO USB-C | about 10 x 4.5 mm slot | Right wall, lined up with the XIAO USB-C port; used for reflashing |
| LED window | 3 mm round, or print the lid in clear/translucent filament | Over the XIAO's orange user LED |

![Cutout positions on the lid, front wall, left wall, and right wall for a 100 x 50 x 30 mm interior](images/enclosure-cutouts.svg)

Label the two USB-C slots **CHARGE** and **DATA** on the outside. Charging through the DATA port only gives 100 mA, which takes more than a day to fill a 3000 mAh cell.

If 3D printing, model the cutouts in rather than drilling. Leave at least 2 mm of wall around each hole.

## 6. Mount everything

![Top view inside the enclosure: cell holder along the back wall, TP4056 front-left with USB-C to the left wall, switch front-center, XIAO front-right with USB-C to the right wall](images/enclosure-layout.svg)

1. Stick the TP4056 module to the enclosure floor with foam tape so its USB-C port sits flush in the CHARGE slot on the left wall.
2. Stick the XIAO down the same way with its USB-C port in the DATA slot on the right wall. Keep the XIAO's antenna end away from the cell holder; the metal cell can shield the antenna.
3. Stick the cell holder down.
4. Mount the toggle switch through the front-wall hole and tighten the nut.
5. Mount the RP-SMA bulkhead through the lid hole with the lock washer inside and tighten the nut.
6. **Snap the pigtail's u.FL plug onto the XIAO's antenna connector.** Line it up squarely and press straight down until it clicks. The connector is rated for only about 30 mating cycles, so do this once and don't use it as a disconnect. Put a small piece of Kapton over it to keep it seated.
7. Route the pigtail cable so it isn't sharply bent near the u.FL end.

## 7. First power-up on battery

1. Turn the switch **off**.
2. Insert the cell into the holder, minding polarity.
3. Turn the switch **on**. The orange LED should blink every 3 seconds.
4. If you added the divider: plug in the DATA port, run `pio device monitor`, and compare the logged `batt_mv` to your multimeter reading across the cell. They should be within about 50 mV.
5. Turn the switch off, plug a USB charger into the CHARGE port, and confirm the charge LED lights. It switches to the "done" LED (usually blue or green) when the cell is full.

Charge with the switch **off**. With the XIAO running, the charger sometimes can't tell when the cell is full and keeps topping it up.

## 8. Over-the-air check

1. Screw the whip antenna onto the bulkhead.
2. On a phone, install a BLE scanner app (for example, nRF Connect).
3. Scan. The unit should appear advertising service UUID `27130001-7268-7220-7363-6f7574696e67`, with service data in the scan response.
4. Walk away from it and confirm it's still visible past 20 m in an open room.
5. With a scouting tablet on the Mesh nearby, the LED should switch to blinking once per second (on half a second, off half a second) during a `Sync Session`.

## 9. Close up and label

1. Screw the lid on.
2. Label the unit with its number and Peer ID from step 2.
3. Record the unit number, Peer ID, cell brand, and build date in the team's inventory.

## Runtime check

Before trusting a new unit at an event, charge it fully, switch it on, and note when the LED stops. Expect roughly 40 hours from a 3000 mAh cell at the estimated 50 to 70 mA draw. If your number is much lower, check the cell capacity first.

## Troubleshooting

| Symptom | Likely cause |
| --- | --- |
| No serial port when plugged in | Charge-only USB cable. Use a data cable. |
| Upload can't connect | Hold BOOT, tap RESET, release BOOT, retry. |
| Monitor shows nothing after boot | Logs go out the USB Serial/JTAG port. Older ESP-IDF versions (before 5.1) don't mirror the console there by default; update ESP-IDF or set `CONFIG_ESP_CONSOLE_USB_SERIAL_JTAG=y`. |
| Works on USB, dead on battery | Switch wired to the wrong terminals, a cold joint on the `BAT+` / `BAT-` pads, or cell reversed. Measure voltage at the XIAO pads with the switch on. |
| Charger LED doesn't light | Some modules ignore USB-C-to-C cables. Try a USB-A-to-C cable. |
| Charger LED flickers rapidly | No cell in the holder, or the cell is over-discharged. Check cell voltage. |
| XIAO red LED flickers with only DATA plugged in and switch off | Normal. The XIAO's onboard charger sees no battery. |
| `batt_mv` reads about double what you expect, or 0 | Divider wired to the wrong pin or the wrong side of the switch. It must go to `D0` / GPIO1. With the switch off and only USB connected, `batt_mv` near 0 is expected. |
| Short range | Pigtail not seated on the u.FL connector, SMA/RP-SMA gender mismatch (the center pin is missing on one side), or the antenna lying flat. |
