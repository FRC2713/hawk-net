# hawk-net-relay-node

ESP32-S3 battery-powered BLE Relay Peer for `FRC2713/hawk-net` v1.

## Repo rules

- **Stay wire-compatible with `FRC2713/hawk-net` `PROTOCOL.md` v1.** Any framing, digest, bucket hash, or Sync Session change must match `../hawk-net/PROTOCOL.md`.
- **Keep `components/hawknet_core/` platform-neutral C++17.** Never include ESP-IDF or NimBLE headers inside `components/hawknet_core/` so `make test` always compiles and runs natively on macOS/Linux.
- **Keep Wi-Fi completely disabled.** Never enable Wi-Fi or softAP in `sdkconfig.defaults` or firmware; FRC competition venues prohibit rogue Wi-Fi radios in the stands.
- **Use canonical HawkNet vocabulary** (`Mesh`, `Peer`, `Relay Peer`, `Peer ID`, `Channel`, `Relay Buffer`, `Envelope`, `Record`, `State Digest`, `Manifest`, `Sync Session`).
- **Verify with `make test`** after any change to `components/hawknet_core/`.
