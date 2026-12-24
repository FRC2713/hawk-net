# Bill of materials

Parts for one Relay Peer unit. Prices are rough USD per unit at small quantities; check current pricing before ordering. An orderable copy of this table lives in [bom.csv](bom.csv).

Estimated cost: **about $45 to $50 per unit**, plus filament for the enclosure.

The unit runs on an internal 18650 cell and charges from any USB charger or power bank. Its power-path charger runs the unit from USB whenever a cable is plugged in and switches back to the cell when it's unplugged, so you can charge it at any time without turning it off.

## Electronics

| # | Qty | Part | Spec to match | Approx. | Notes |
| --- | --- | --- | --- | --- | --- |
| 1 | 1 | Seeed Studio XIAO ESP32S3 | ESP32-S3R8, 8 MB OPI PSRAM, 8 MB flash, u.FL antenna connector | $7.50 | The plain XIAO ESP32S3, not the Sense. The Sense also works but adds a camera you don't need. |
| 2 | 1 | 2.4 GHz whip antenna | 2.4 GHz, 2 to 3 dBi, **RP-SMA male** | $3 | Most "Wi-Fi antennas" are RP-SMA. Whatever you buy, item 3 must be the mating gender. |
| 3 | 1 | u.FL to RP-SMA bulkhead pigtail | u.FL / IPEX-1 plug to **RP-SMA female** bulkhead, 1.13 mm cable, 10 to 15 cm | $2 | Must be IPEX-1 (u.FL), not IPEX-4 / MHF4. Comes with a nut and lock washer. |
| 4 | 1 | **Protected** 18650 Li-ion cell | 3000 to 3500 mAh, button-top with a built-in protection circuit (Nitecore NL1835, Fenix ARB-L18-3500, or similar) | $13 | **Must be protected.** The charger has no low-voltage cutoff, so the cell's own protection is what stops over-discharge. Protected cells are about 69 to 70 mm long. Buy from a battery or flashlight specialist. |
| 5 | 1 | Single 18650 holder with wire leads | Fits a 70 mm protected button-top cell | $2 | Many cheap holders are too short for protected cells. Check the listing or test-fit. |
| 6 | 1 | Power-path charger | Adafruit bq24074 Universal USB/DC/Solar charger (#4755), or another bq24074 board with USB-C input and separate battery and load outputs | $15 | Defaults are right: 1 A charge, output runs from USB when present. No jumpers to change. |
| 7 | 1 | Mini toggle switch | SPDT or SPST, MTS-102 style, 1/4 in (6 mm) threaded bushing, rated 2 A or more | $1 | Mounts in a drilled 6.5 mm hole. |
| 8 | 2 | Resistor | 100k ohm, 1%, 1/4 W through-hole | $0.10 | Battery voltage divider. 200k ohm also works and draws less. |
| 9 | 1 | Capacitor | 0.1 uF (100 nF) ceramic, through-hole, 16 V or higher | $0.10 | Filters the ADC input. |

Items 8 and 9 are optional. Without them the firmware leaves battery sensing off and always advertises `BACKBONE`. With them, the unit backs off relay duty as the cell runs down, and goes back to `BACKBONE` whenever it's plugged in (see [hardware.md](hardware.md#relay-willingness)).

## Mechanical

| # | Qty | Part | Spec | Approx. | Notes |
| --- | --- | --- | --- | --- | --- |
| 10 | 1 | Enclosure | 3D-printed PETG or ABS box, 100 x 55 x 30 mm inside, with backstops behind the charger and XIAO | $4 | PETG/ABS over PLA: PLA softens in a hot car. See [build-guide.md](build-guide.md#5-prepare-the-enclosure). |
| 11 | 4 | Screws for lid | M3 x 8 mm, or what the enclosure takes | $0.20 | |
| 12 | 1 | Double-sided foam tape | 1 to 2 mm thick | $0.20 | Holds the cell holder, charger, and XIAO in place. |
| 13 | 1 | Label | Unit number and Peer ID | — | Any label maker or a paint pen. |

## Charging

Any USB charger or power bank works. A 1 A charge fills a 3500 mAh cell in about 4 hours. USB-PD isn't needed: every PD charger also supplies the plain 5 V this charger uses.

## Wire and consumables

Buy these once for the whole build batch.

| Part | Spec | Notes |
| --- | --- | --- |
| Hook-up wire, power | 24 or 26 AWG silicone stranded, red and black | Cell, charger, switch, and XIAO power. |
| Hook-up wire, signal | 28 or 30 AWG stranded | Divider to GPIO1. |
| Heat-shrink tubing | 1.5 mm, 3 mm, assorted | Cover every splice and resistor lead. |
| Solder | 63/37 or 60/40 rosin core, 0.5 to 0.8 mm | Leaded solder is much easier on the small XIAO pads. Wash hands after use. |
| Flux pen | No-clean rosin flux | Makes the XIAO battery pads easy to tin. |
| Hot glue or Kapton tape | | Strain relief on the battery pads and u.FL connector. |
| USB-C cable | Data-capable | Flashing (DATA port) and charging (CHARGE port). |

## Tools

- Temperature-controlled soldering iron with a fine conical or small chisel tip
- Digital multimeter (DC volts, continuity)
- Inline USB power meter (optional, about $10): measures the unit's real current draw
- Wire strippers and flush cutters
- Heat gun or lighter for heat-shrink
- Drill with 3 mm and 6.5 mm (or 1/4 in) bits, and a small file for the USB-C openings (skip if 3D printing the cutouts)
- Helping hands or a small vise
- Safety glasses
- A computer with PlatformIO or ESP-IDF v5.x installed (see the [README](../README.md#building-and-flashing-firmware))
