# HawkNet (`FRC2713/hawk-net`)

Monorepo for HawkNet, the offline, BLE-only peer-to-peer encrypted gossip Mesh: Android library (`minSdk 31`, Android 12+), Relay Peer app, and ESP32 relay firmware, built by Red Hawk Robotics (FRC Team 2713).

## Repo layout

- `PROTOCOL.md`, `GLOSSARY.md`, `conformance/`: platform-neutral v1 wire spec, canonical vocabulary, and JSON test vectors.
- `android/`: Gradle project with `:hawk-net` (core BLE Mesh + pure-JVM `MeshEngine`), `:hawk-net-ui` (Compose UI), `:hawk-net-bridge` (HTTP/TBA bridge), `:app` (demo and tablet test harness), and `:relay` (HawkNet Relay, the Relay Peer app on Google Play; read `android/relay/AGENTS.md` before changing it). Unit tests live under each module's `src/test/`.
- `firmware/esp32/`: ESP32-S3 Relay Peer firmware, C++17 with ESP-IDF / PlatformIO; read `firmware/esp32/AGENTS.md` before changing it.
- `site/`: GitHub Pages site. The launch page is `site/src/pages/index.astro`, with all its wording in `site/src/data/launch-copy.ts`. The simulator page is `site/src/pages/simulator.astro` (wording in `simulator-copy.ts`) and plays back runs recorded by `./gradlew :hawk-net:venueReplays`. The Astro Starlight documentation is in `site/src/content/docs/`.
- `docs/`: plain-language explainer (`docs/explainer.md`) and research notes (`docs/research/`).
- `llms.txt`: self-contained integration guide for AI coding assistants.

## Repo rules

- **Never create ADRs in this repo.** Do not add `docs/adr/` files or ADR references. Document protocol decisions in `PROTOCOL.md` and domain vocabulary in `GLOSSARY.md`.
- **Run Gradle from `android/`.** Keep platform implementations in their own top-level folder (`android/`, `firmware/`). Each keeps its native build tool; the root `Makefile` only calls them.
- **Tag by product.** `v*` is the library on JitPack, `relay-v*` the Relay app, `node-v*` the firmware. Never rename this repo: its name is part of the JitPack coordinates.
- **Keep core `:hawk-net` strictly offline and UI-free.** Never add `INTERNET`, `CAMERA`, or Compose/UI dependencies or permissions to `:hawk-net`. UI components live in `:hawk-net-ui`; HTTP/TBA bridge helpers live in `:hawk-net-bridge`.
- **Share logic through `:hawk-net`.** It is the one module every app can depend on (`:relay` cannot use `:hawk-net-ui`, which adds `CAMERA`). Put logic that two modules need there, as with `HawkNetBattery` and `HawkNetFormat`, instead of copying it.
- **Use canonical vocabulary from `GLOSSARY.md`** (every term, including `Mesh`, `Peer`, `Relay Peer`, `Peer ID`, `Relay Willingness`, `Channel`, `Subscribed Channel`, `Foreign Channel`, `Channel ID`, `Channel Invite`, `Relay Buffer`, `Envelope`, `Record`, `Record Type`, `State Digest`, `Manifest`, `Pairwise-Hash tie-breaking`, `Sync Session`, `Member Sync`, `Foreign Carriage`, `Foreign Hop Count`, `Anchor`, `Routing Gradient`, `Spray`, `Focus`, and `Copy Ticket`).
- **Keep docs and vectors in sync.** Whenever wire formats, public APIs, or conformance vectors change, update `PROTOCOL.md`, `conformance/`, `llms.txt`, `README.md`, and the matching pages under `site/src/content/docs/` (including `android-api.mdx` errors table and guardrails) together. Regenerate vectors with `python3 conformance/tools/generate_vectors.py`.
- **Test through the pure-JVM `MeshEngine` seam** (`cd android && ./gradlew testDebugUnitTest` with JDK 21; this also runs the conformance vectors) before hardware testing on tablets. `make test` from the repo root runs every part's tests.
- **Validate protocol changes in the Mesh simulator before hardware.** The small-N scenarios run in `testDebugUnitTest`; for scale, radio density and faults run `./gradlew :hawk-net:simRun -Pscenario=<name> -Pseeds=1..20 [-Pradio=dense] [-Pfaults=true]` and compare against the baselines. To lay out a venue and watch Records spread, run `./gradlew :hawk-net:simStudio`. See `docs/simulation.md`.
- **Keep secrets untouched.** Never read, print, copy, or commit `.env*`, `local.properties`, or key files.
