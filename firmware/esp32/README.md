# HawkNet ESP32 relay node

> **In progress.** This firmware compiles and passes its host unit tests and shared conformance vectors, but it has **not** been tested on a physical board or over the air with real Android tablets yet. Don't rely on it at a competition yet.

A battery-powered ESP32-S3 BLE **Relay Peer** for [HawkNet](../../README.md) v1, costing roughly **$38** in parts with no soldering required. HawkNet is an open BLE mesh protocol that any BLE-capable device can join — this firmware is our first non-Android implementation, showing how dedicated low-cost hardware can participate in the same venue Mesh.

The unit joins the shared FRC venue BLE Mesh as a pure Relay Peer (subscribed to zero Channels), holds opaque encrypted scouting Records in PSRAM, and advertises `BACKBONE` / `PREFERRED` Relay Willingness so nearby HawkNet Peers route foreign traffic through its external 2.4 GHz antenna. FRC venue rules restrict Wi-Fi networks, not Bluetooth — so Wi-Fi is completely compiled out of this firmware.

## Hardware target

- **Board:** Seeed Studio XIAO 1.47" IPS Touch Display (ESP32-S3) — a XIAO ESP32-S3 Plus (8 MB OPI PSRAM, 16 MB flash, u.FL jack) mounted on a carrier with a JST battery socket, power slide switch, battery-voltage divider, display, and microSD slot. The display runs a live [debug screen](docs/hardware.md#debug-screen); the microSD slot isn't used.
- **Antenna:** u.FL to RP-SMA bulkhead pigtail + 2.4 GHz 2 to 3 dBi whip antenna.
- **Power:** 1S LiPo (1000 to 1200 mAh, with built-in protection circuit, JST PH 2.0 plug), charged at about 100 mA through the board's USB-C port (which also flashes the firmware).
- **Battery sense:** Built in on `GPIO10` (`ADC1_CH9`).

See [docs/bom.md](docs/bom.md) for the parts list, [docs/build-guide.md](docs/build-guide.md) for assembly and checkout, and [docs/hardware.md](docs/hardware.md) for wiring, power, runtime estimates, and battery thresholds.

## Repository layout

```text
firmware/esp32/
├── components/
│   └── hawknet_core/       # Portable C++17 v1 wire protocol, framing, PSRAM Relay Buffer, sync engine
├── main/                   # ESP-IDF NimBLE BLE transport, battery ADC, LED status, debug screen, app_main
├── test_host/              # Host C++ unit tests (macOS / Linux, no ESP-IDF required)
├── docs/
│   ├── bom.md / bom.csv    # Parts, tools, and consumables per unit
│   ├── build-guide.md      # Enclosure, flashing, and checkout
│   └── hardware.md         # Charging, battery sizing, pins, and venue compliance
├── CMakeLists.txt          # ESP-IDF top-level project file
├── platformio.ini          # PlatformIO (framework = espidf) build config
└── sdkconfig.defaults      # ESP32-S3 + NimBLE + PSRAM + Wi-Fi disabled defaults
```

## Running host unit tests

The protocol core builds and runs natively on macOS or Linux using `clang++` (or `g++`) and system `zlib` — no board or ESP-IDF install needed:

```bash
make test
```

## Building and flashing firmware

### Option A: PlatformIO (easiest on macOS)

```bash
brew install platformio
pio run -e xiao_esp32s3
pio run -e xiao_esp32s3 -t upload
pio device monitor
```

### Option B: ESP-IDF v6.1

```bash
idf.py set-target esp32s3
idf.py build
idf.py -p /dev/cu.usbmodem* flash monitor
```

## Protocol compliance

Implements the v1 wire format in [PROTOCOL.md](../../PROTOCOL.md) and is verified against the shared [conformance vectors](../../conformance/README.md). Not wire-compatible with `v1.0.0-alpha.1` Peers:

- Canonical 128-bit Service UUID (`27130001-7268-7220-7363-6f7574696e67`), `RX` (`...0002`, Write No-Response), and `TX` (`...0003`, Notify + CCCD).
- Legacy connectable advertising + 12-byte Service Data Scan Response (`versionAndFlags`, 4-byte `Peer ID`, 7-byte `State Digest`).
- Pairwise-Hash deterministic initiator tie-breaking and RSSI-weighted candidate selection.
- 8-byte chunked framing (`MTU 517`) and IEEE `CRC32`. `RECORD` bodies are raw; every other body is `gzip`.
- Bucketed Merkle `MANIFEST`, `BUCKET_REQ`, `BUCKET_UUIDS`, `WANT`, `RECORD` (`hopCount + 1`), and `SYNC_DONE`.
- Bounded `Relay Buffer` (6 MB PSRAM cap, 1 MB per foreign Channel, 2-hour uptime TTL, `maxHops = 8`, 128-entry PRoPHET encounter table with 15-minute half-life).
