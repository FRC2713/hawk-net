# HawkNet relay node (`firmware/esp32`)

ESP32-S3 battery-powered BLE Relay Peer for HawkNet v1. These rules add to the repo-wide [AGENTS.md](../../AGENTS.md) and apply only to this folder.

## Repo rules

- **Stay wire-compatible with [PROTOCOL.md](../../PROTOCOL.md) v1.** Any framing, digest, bucket hash, or Sync Session change must match it.
- **Keep `components/hawknet_core/` platform-neutral C++17.** Never include ESP-IDF or NimBLE headers inside `components/hawknet_core/` so `make test` always compiles and runs natively on macOS/Linux.
- **Keep Wi-Fi completely disabled.** Never call `esp_wifi_*` or enable Wi-Fi or softAP in `sdkconfig.defaults`, and keep the CI check that no Wi-Fi driver is linked; FRC competition venues prohibit rogue Wi-Fi radios in the stands.
- **Use canonical HawkNet vocabulary** (`Mesh`, `Peer`, `Relay Peer`, `Peer ID`, `Channel`, `Relay Buffer`, `Envelope`, `Record`, `State Digest`, `Manifest`, `Sync Session`).
- **Verify with `make test`** after any change to `components/hawknet_core/`; it also runs the shared conformance vectors. For changes under `main/`, also run `pio run -e xiao_esp32s3`.
