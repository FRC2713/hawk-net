# HawkNet (`FRC2713/hawk-net`)

Offline, BLE-only peer-to-peer encrypted gossip Mesh library for Android (`minSdk 31`), built by Red Hawk Robotics (FRC Team 2713).

## Repo rules

- **Never create ADRs in this repo.** Do not add `docs/adr/` files or ADR references. Document protocol decisions in `PROTOCOL.md` and domain vocabulary in `GLOSSARY.md`.
- **Monorepo layout.** The spec (`PROTOCOL.md`, `GLOSSARY.md`) and `conformance/` vectors sit at the root; each platform implementation lives in its own top-level folder (`android/` today). Run Gradle from `android/`.
- **Keep core `:hawk-net` strictly offline and UI-free.** Never add `INTERNET`, `CAMERA`, or Compose/UI dependencies or permissions to `:hawk-net`. UI components live in `:hawk-net-ui`; HTTP/TBA bridge helpers live in `:hawk-net-bridge`.
- **Use canonical vocabulary from `GLOSSARY.md`** (`Mesh`, `Peer`, `Peer ID`, `Channel`, `Channel Invite`, `Relay Buffer`, `Envelope`, `Record`, `Record Type`, `State Digest`, `Manifest`, `Sync Session`).
- **Keep `PROTOCOL.md`, `conformance/`, and `llms.txt` in sync** whenever wire formats or public APIs change. Regenerate vectors with `python3 conformance/tools/generate_vectors.py`.
- **Test through the pure-JVM `MeshEngine` seam** (`cd android && ./gradlew testDebugUnitTest` with JDK 21; this also runs the conformance vectors) before hardware testing on tablets.
- **Validate protocol changes in the Mesh simulator before hardware.** The small-N scenarios run in `testDebugUnitTest`; for scale, radio density and faults run `./gradlew :hawk-net:simRun -Pscenario=<name> -Pseeds=1..20 [-Pradio=dense] [-Pfaults=true]` and compare against the baselines. See `docs/simulation.md`.
- **Keep secrets untouched.** Never read, print, copy, or commit `.env*`, `local.properties`, or key files.
