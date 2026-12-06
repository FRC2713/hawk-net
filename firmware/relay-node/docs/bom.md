# Bill of materials

Parts for one Relay Peer unit. Prices are rough USD per unit at small quantities; check current pricing before ordering. An orderable copy of this table lives in [bom.csv](bom.csv).

Estimated cost: **about $25 to $30 per unit**, plus filament for the enclosure.

## Electronics

| # | Qty | Part | Spec to match | Approx. | Notes |
| --- | --- | --- | --- | --- | --- |
| 1 | 1 | Seeed Studio XIAO ESP32S3 | ESP32-S3R8, 8 MB OPI PSRAM, 8 MB flash, u.FL antenna connector | $7.50 | The plain XIAO ESP32S3, not the Sense. The Sense also works but adds a camera you don't need. Ships with a small FPC antenna and header pins. |
| 2 | 1 | 2.4 GHz whip antenna | 2.4 GHz, 2 to 3 dBi, **RP-SMA male** | $3 | Most "Wi-Fi antennas" are RP-SMA. Whatever you buy, item 3 must be the mating gender. |
| 3 | 1 | u.FL to RP-SMA bulkhead pigtail | u.FL / IPEX-1 plug to **RP-SMA female** bulkhead, 1.13 mm cable, 10 to 15 cm | $2 | Must be IPEX-1 (u.FL), not IPEX-4 / MHF4. Comes with a nut and lock washer. |
| 4 | 1 | 18650 Li-ion cell | 3000 to 3500 mAh, name-brand (Samsung 35E, LG MJ1, Molicel M35A, or similar), flat-top or button-top | $6 | Buy from a battery specialist, not marketplace listings claiming 5000+ mAh. |
| 5 | 1 | Single 18650 holder with wire leads | Fits a 65 to 70 mm cell | $1.50 | Check that a button-top or protected cell fits if you buy one. |
| 6 | 1 | TP4056 USB-C charger module **with protection** | TP4056 + DW01A + FS8205A, six pads: IN+, IN-, B+, B-, OUT+, OUT-; 1 A charge (1.2k R_PROG) | $1 | The version with only four pads (no OUT+/OUT-) has no protection. Do not use it. |
| 7 | 1 | Mini toggle switch | SPDT or SPST, MTS-102 style, 1/4 in (6 mm) threaded bushing, rated 2 A or more | $1 | Mounts in a drilled 6.5 mm hole. |
| 8 | 2 | Resistor | 100k ohm, 1%, 1/4 W through-hole | $0.10 | Battery voltage divider. 200k ohm also works and draws less. |
| 9 | 1 | Capacitor | 0.1 uF (100 nF) ceramic, through-hole, 16 V or higher | $0.10 | Filters the ADC input. |

Items 8 and 9 are optional. Without them the firmware leaves battery sensing off and always advertises `BACKBONE`. With them, the unit backs off relay duty as the cell runs down (see [hardware.md](hardware.md#relay-willingness-voltage-thresholds)).

## Mechanical

| # | Qty | Part | Spec | Approx. | Notes |
| --- | --- | --- | --- | --- | --- |
| 10 | 1 | Enclosure | 3D-printed PETG or ABS box, about 100 x 50 x 30 mm inside; or Hammond 1591BSBK (112 x 62 x 31 mm ABS) | $2 to $6 | PETG/ABS over PLA: PLA softens in a hot car. See the cutout list in [build-guide.md](build-guide.md#5-prepare-the-enclosure). |
| 11 | 4 | Screws for lid | M3 x 8 mm, or what the enclosure takes | $0.20 | |
| 12 | 1 | Double-sided foam tape | 1 to 2 mm thick | $0.20 | Holds the XIAO, charger, and cell holder in place. |
| 13 | 1 | Label | Unit number and Peer ID | — | Any label maker or a paint pen. |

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
| USB-C cable | USB-A to USB-C, data-capable | Flashing and charging. Some TP4056 modules will not charge from a C-to-C cable. |

## Tools

- Temperature-controlled soldering iron with a fine conical or small chisel tip
- Digital multimeter (DC volts, continuity)
- Wire strippers and flush cutters
- Heat gun or lighter for heat-shrink
- Drill with 3 mm and 6.5 mm (or 1/4 in) bits, and a small file for the USB-C slots (skip if 3D printing the cutouts)
- Helping hands or a small vise
- Safety glasses
- A computer with PlatformIO or ESP-IDF v5.x installed (see the [README](../README.md#building-and-flashing-firmware))
