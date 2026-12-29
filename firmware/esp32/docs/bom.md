# Bill of materials

Parts for one ESP32 Relay Peer unit. Prices are rough USD per unit in small quantities — double-check current pricing before ordering. A spreadsheet-ready copy lives in [bom.csv](bom.csv).

Estimated cost: **about $38 per unit**, plus filament for the enclosure.

All of the electronics come on a single Seeed board: the XIAO 1.47" IPS Touch Display, which mounts a XIAO ESP32-S3 Plus on a carrier with a display, microSD slot, JST battery socket, power switch, and battery-voltage divider. Its USB-C port both charges the LiPo and flashes the firmware, so **no soldering is needed**. See [hardware.md](hardware.md#power) for how charging works.

## Electronics

| # | Qty | Part | Spec to match | Approx. | Notes |
| --- | --- | --- | --- | --- | --- |
| 1 | 1 | Seeed Studio XIAO 1.47" IPS Touch Display (ESP32-S3) | SKU 100069905. ESP32-S3R8, 8 MB OPI PSRAM, 16 MB flash, u.FL antenna jack | $19.90 | **Seeed.** Sold as "1.47 Inch Touch Display Powered by XIAO ESP32-S3 Plus". Ships with a small FPC antenna. Don't get the 1.14" or 0.96" versions; this guide only covers the 1.47". |
| 2 | 1 | 1S LiPo battery | 3.7 V, **1000 to 1200 mAh**, built-in protection circuit, **JST PH 2.0 mm** 2-pin plug, about 50 x 34 x 6 mm or smaller (503450 / 603450 size) | $8 | **Must have a protection circuit.** Neither board has one. **Check plug polarity** against the `+` / `−` marks by the board's battery socket before plugging in; vendors wire these plugs both ways. Bigger cells take longer to charge than one night; see [hardware.md](hardware.md#battery-size). |
| 3 | 1 | 2.4 GHz whip antenna | 2.4 GHz, 2 to 3 dBi, **RP-SMA male** | $3 | Most "Wi-Fi antennas" are RP-SMA. Whatever you buy, item 4 must be the mating gender. |
| 4 | 1 | u.FL to RP-SMA bulkhead pigtail | u.FL / IPEX-1 plug to **RP-SMA female** bulkhead, 1.13 mm cable, 10 to 15 cm | $2 | Must be IPEX-1 (u.FL), not IPEX-4 / MHF4. Comes with a nut and lock washer. |

**Want to order everything from Seeed?** You can skip items 3 and 4 and use the FPC antenna that ships in the box. It fits inside the enclosure with no lid hole, though it gives less range than an upright external whip — and because a Relay Peer lives or dies on range, the whip is the default.

The microSD slot, touchscreen, buttons, microphone, and IMU aren't used by the current firmware, so no microSD card is needed.

## Mechanical

| # | Qty | Part | Spec | Approx. | Notes |
| --- | --- | --- | --- | --- | --- |
| 5 | 1 | Enclosure | 3D-printed PETG or ABS box, about 60 x 40 x 25 mm inside, with a backstop behind the board | $4 | Use PETG or ABS rather than PLA: PLA softens in a hot car. See [build-guide.md](build-guide.md#3-prepare-the-enclosure). |
| 6 | 4 | Screws for lid | M3 x 8 mm, or whatever your enclosure takes | $0.20 | |
| 7 | 1 | Double-sided foam tape | 1 to 2 mm thick | $0.20 | Holds the board and battery in place. |
| 8 | 1 | Label | Unit number and Peer ID | — | Any label maker or a paint pen. |

## Charging

Plug any USB charger or power bank into the board's USB-C port with the power switch **on**. The board charges at about 100 mA, so a 1000 mAh LiPo takes about 10 to 12 hours from empty — start charging as soon as you leave the venue. You can also run a unit on a USB power bank all day so the LiPo only covers gaps. See [hardware.md](hardware.md#power) for details.

## Consumables

| Part | Spec | Notes |
| --- | --- | --- |
| USB-C cable | Data-capable | Used for both charging and flashing through the same port. |
| Kapton tape | | Keeps the u.FL plug seated. |

## Tools

- Digital multimeter (DC volts), for checking battery polarity and voltage
- Inline USB power meter (optional, about $10), for measuring the unit's real current draw
- Drill with a 6.5 mm (or 1/4 in) bit and a small file, if your enclosure doesn't print the cutouts
- A computer with PlatformIO or ESP-IDF v6.1 installed (see [Building and flashing firmware](../README.md#building-and-flashing-firmware))
