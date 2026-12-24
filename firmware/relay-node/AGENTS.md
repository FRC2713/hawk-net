# HawkNet relay node (`firmware/relay-node`)

ESP32-S3 battery-powered BLE Relay Peer for HawkNet v1. These rules add to the repo-wide [AGENTS.md](../../AGENTS.md) and apply only to this folder.

## Repo rules

- **Stay wire-compatible with [PROTOCOL.md](../../PROTOCOL.md) v1.** Any framing, digest, bucket hash, or Sync Session change must match it.
- **Keep `components/hawknet_core/` platform-neutral C++17.** Never include ESP-IDF or NimBLE headers inside `components/hawknet_core/` so `make test` always compiles and runs natively on macOS/Linux.
- **Keep Wi-Fi completely disabled.** Never enable Wi-Fi or softAP in `sdkconfig.defaults` or firmware; FRC competition venues prohibit rogue Wi-Fi radios in the stands.
- **Use canonical HawkNet vocabulary** (`Mesh`, `Peer`, `Relay Peer`, `Peer ID`, `Channel`, `Relay Buffer`, `Envelope`, `Record`, `State Digest`, `Manifest`, `Sync Session`).
- **Verify with `make test`** after any change to `components/hawknet_core/`.
