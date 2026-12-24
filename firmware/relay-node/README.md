# HawkNet relay node

Battery-powered ESP32-S3 BLE Relay Peer for [HawkNet](../../README.md) v1.

> **Not yet compatible with current Peers.** This firmware implements the `v1.0.0-alpha.1` wire format, which gzips `RECORD` bodies. Since `v1.0.0-alpha.2`, `RECORD` bodies are raw (see [PROTOCOL.md](../../PROTOCOL.md)), so it can't exchange Records with current Android Peers.

It joins the shared FRC venue BLE Mesh as a pure Relay Peer (zero subscribed Channels), holds opaque encrypted scouting Records in PSRAM, and advertises `BACKBONE` / `PREFERRED` Relay Willingness so nearby Android tablets steer foreign traffic through its external 2.4 GHz antenna. Wi-Fi is compiled out in firmware for FRC venue compliance.

## Hardware target

- **Board:** Seeed Studio XIAO ESP32S3 (8 MB OPI PSRAM, 8 MB flash, u.FL connector)
- **Antenna:** u.FL to RP-SMA bulkhead pigtail + 2.4 GHz 2 to 3 dBi whip antenna
- **Power:** protected 18650 (3000 to 3500 mAh) + bq24074 power-path USB-C charger (1 A); runs from USB while charging, from the cell otherwise
- **Battery sense (optional):** 1:1 resistor divider (2x 100k + 0.1 uF cap) from the switched supply to `GPIO1` (`ADC1_CH0`)

See [docs/bom.md](docs/bom.md) for the parts list, [docs/build-guide.md](docs/build-guide.md) for assembly, and [docs/hardware.md](docs/hardware.md) for wiring, runtime, and battery thresholds.

## Repository layout

```text
firmware/relay-node/
├── components/
│   └── hawknet_core/       # Portable C++17 v1 wire protocol, framing, PSRAM Relay Buffer, sync engine
├── main/                   # ESP-IDF NimBLE BLE transport, battery ADC, LED status, app_main
├── test_host/              # Host C++ unit tests (macOS / Linux, no ESP-IDF required)
├── docs/
│   ├── bom.md / bom.csv    # Parts, tools, and consumables per unit
│   ├── build-guide.md      # Step-by-step assembly, flashing, and checkout
│   └── hardware.md         # Wiring, battery scaling, and venue compliance notes
├── CMakeLists.txt          # ESP-IDF top-level project file
├── platformio.ini          # PlatformIO (framework = espidf) build config
└── sdkconfig.defaults      # ESP32-S3 + NimBLE + PSRAM + Wi-Fi disabled defaults
```

## Running host unit tests

The protocol core compiles natively on macOS or Linux with `clang++` (or `g++`) and system `zlib`:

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

### Option B: ESP-IDF v5.x

```bash
idf.py set-target esp32s3
idf.py build
idf.py -p /dev/cu.usbmodem* flash monitor
```

## Protocol compliance

Implements the HawkNet v1 wire format as of `v1.0.0-alpha.1`:

- Canonical 128-bit Service UUID (`27130001-7268-7220-7363-6f7574696e67`), `RX` (`...0002`, Write No-Response), and `TX` (`...0003`, Notify + CCCD).
- Legacy connectable advertising + 12-byte Service Data Scan Response (`versionAndFlags`, 4-byte `Peer ID`, 7-byte `State Digest`).
- Pairwise-Hash deterministic initiator tie-breaking and RSSI-weighted candidate selection.
- 8-byte chunked framing (`MTU 517`), IEEE `CRC32` + `gzip` (`inflate` for inbound, uncompressed stored-block `gzip` for outbound ciphertext Records).
- Bucketed Merkle `MANIFEST`, `BUCKET_REQ`, `BUCKET_UUIDS`, `WANT`, `RECORD` (`hopCount + 1`), and `SYNC_DONE`.
- Bounded `Relay Buffer` (6 MB PSRAM cap, 1 MB per foreign Channel, 2-hour uptime TTL, `maxHops = 8`, 128-entry PRoPHET encounter table with 15-minute half-life).
