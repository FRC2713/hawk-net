# Testing the Mesh at venue scale

Research report, December 2026. The spec built from this research is [#64](https://github.com/FRC2713/hawk-net/issues/64).

## The question

How do we test HawkNet with 1,000 to 3,000 Peers sharing one Mesh in packed arena stands, when we own a few dozen tablets at most?

That is the target environment for v1. Every team's tablets join one venue-wide Mesh and relay each other's encrypted Records. Stands are dense, and the 2.4 GHz band is crowded. Some failures only show up under that density:

- Sync Session storms.
- State Digest flapping.
- Relay Buffer churn.
- Gradient routing that never converges.

If any of these exist, we want to find them in a test, not in front of 500 scouters at an event.

## Short answer

No existing tool covers this. Packet-level BLE simulators can't reach thousands of Peers or can't run our Kotlin code. Real hardware can't reach thousands of Peers on our budget. So the plan is layered, and each layer proves something the others can't.

| Layer | What runs | Scale | Proves | Can't prove |
|---|---|---|---|---|
| 1. Deterministic simulation | Real `MeshEngine` code against a simulated radio, on virtual time, in one JVM | Thousands of Peers | Convergence, anti-loop termination, Relay Buffer caps, TTL and hop limits, routing behaviour, latency and overhead | Anything about real RF. Results are only as good as the channel parameters |
| 2. Android Emulator and netsim | The real APK and Android BLE stack on a shared virtual radio | Tens of Peers per host | Android BLE and GATT integration bugs | Collisions, contention, interference, scale |
| 3. Physical bench | 10 to 30 tablets or nRF boards | Tens of Peers | Real Android stack limits and real RF numbers, which Layer 1 needs | Scale |
| 4. Field tests | Every HawkNet tablet at an event, with logging | Whatever shows up | Whether Layer 1's predictions hold at a real venue | Repeatability |

Layer 1 is the only layer that reaches venue scale, so most of the work goes there. Layer 3 measurements come next, because they replace Layer 1's placeholder radio numbers.

## What the research found

Each finding below survived three-vote adversarial verification. A claim needed two of three verifiers to refute it before it was dropped. Confidence reflects source quality and how directly the source supports the claim.

### 1. Build Layer 1 the way TigerBeetle and FoundationDB test their systems

**Confidence: high. Vote 3-0 across five merged claims.**

Deterministic simulation testing puts every source of non-determinism behind an interface: radio, clock, randomness, and thread scheduling. Then it runs the whole system in one process, driven by one seed.

- TigerBeetle's VOPR stubs out the clock, network and disk. One seed plus a Git commit replays a run exactly, and the seed also picks the fault mix of drops, reordering, partitions and corruption.
- FoundationDB simulates a whole cluster inside one single-threaded process. A small piece of code decides when each packet gets delivered.

For HawkNet, that piece of code is a simulated transport. It decides whether each advertisement, scan response and GATT write or notify gets through, and when.

The verifiers judged this mapping to HawkNet sound, but it is our inference, not a claim the sources make. Deterministic simulation also says nothing about RF accuracy on its own.

Sources: [TigerBeetle VOPR docs](https://github.com/tigerbeetle/tigerbeetle/blob/main/docs/internals/vopr.md), [FoundationDB testing](https://apple.github.io/foundationdb/testing.html).

### 2. kotlinx-coroutines-test already provides the virtual clock

**Confidence: high. Vote 3-0 across three merged claims.**

`runTest` skips `delay()` calls but keeps tasks in order. The test dispatcher runs on one thread and always runs the task with the earliest due time next. Several `StandardTestDispatcher` instances can share one `TestCoroutineScheduler`, so each simulated Peer gets its own dispatcher on one global virtual clock. The 2-hour Relay Buffer TTL, scan cycles and retry backoff can then run in seconds.

Limits to plan around:

- Virtual time only covers code running on the test scheduler. `Dispatchers.IO`, `Dispatchers.Default` and direct wall-clock reads escape it. Every clock read has to go through an injected clock.
- Tasks due at the same instant run in a fixed order, not a seeded one. Seeded interleaving has to be built on top.
- Virtual time skips waiting, not CPU work. Thousands of Peers doing real SHA-256 and AES-GCM over an event day still take real minutes, all on one thread.
- The default `runTest` timeout needs raising for long scenarios.
- Parts of the API are marked experimental.

Source: [kotlinx-coroutines-test API docs](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/).

### 3. Calibrate the radio model with measured dense-advertising data

**Confidence: medium. Votes 3-0 and 2-1.**

An ideal channel hides the problems we care about, so the simulated radio needs loss that grows with density. The best measured data found comes from one study. About 210 BLE advertisers sat in roughly 21 square metres, advertising 30-byte payloads every 250 ms at 0 dBm. A passive BlueZ scanner received:

- about 64% of one tag's packets with 2 tags present;
- about 43% with all tags present;
- about 26 to 29% when it was recording 52 tags at once.

The authors inferred an advertising collision probability of about 0.22 to 0.33, depending on interval. That roughly matches analytical estimates for about 200 nodes, which were about 0.51, 0.4, 0.22 and 0.15 at 200, 300, 700 and 1000 ms intervals. So a closed-form collision model is a reasonable starting point for setting drop probability from density and interval.

Why this is only medium confidence:

- It is one study.
- The authors blame much of the loss on their underpowered Raspberry Pi scanner, so the numbers mix channel collisions with host-stack limits.
- The nodes were beacons that only advertised. They did not also scan and open GATT connections the way Peers do.
- About 210 nodes is roughly a tenth of a full FRC stand.
- The study does not report scan window or scan interval.

Treat these as placeholder defaults until Layer 3 produces our own numbers.

Source: [Nikodem and Bawiec, Sensors 2019](https://www.ncbi.nlm.nih.gov/pmc/articles/PMC6983080/).

### 4. Packet-level BLE simulators don't fit

**Confidence: medium. Vote 3-0 across three merged claims.**

- Official ns-3 had no BLE support as of early 2021. BLE in ns-3 comes from third-party modules, such as the BLE 4.1 module that SimBle builds on. The verifiers did not recheck current ns-3 releases but found no sign of an official module.
- One fast collision-simulation method for periodic protocols skips transmissions that can't collide, for about a 10x speedup. It targets BLE connected mode, was tested with only 2 to 5 coexisting networks, and treats any time overlap as a collision, with no power, distance or capture effects. It doesn't validate advertising contention among thousands of devices. Android randomizes advertising timing, which would also shrink the speedup. The idea of skipping events that can't collide might still help speed up our own collision model.

Sources: [SimBle](https://ar5iv.labs.arxiv.org/html/2101.11728), [fast cyclic-protocol collision simulation](https://arxiv.org/pdf/1807.01645).

### 5. BabbleSim is accurate but runs the wrong code

**Confidence: high. Vote 3-0 across two merged claims.**

Zephyr's BabbleSim was the most accurate open BLE radio simulator found. Each simulated device is a Linux executable containing a Zephyr application, the Zephyr OS and models of Nordic chips, all connected to a shared simulated radio. It can't run Android or Kotlin. To use it, we would have to port the protocol to Zephyr C, and then we would be testing the port, not the code teams ship. The sources gave no data on how BabbleSim performs with thousands of devices.

Source: [Zephyr BabbleSim docs](https://docs.zephyrproject.org/latest/develop/test/bsim.html).

### 6. Layer 2 is the Android Emulator plus netsim, for integration only

**Confidence: high. Votes 3-0 and 2-1 across four merged claims.**

netsim is the Android Emulator's built-in radio simulator for Bluetooth Classic and BLE. One netsim process gives each client its own virtual controller. A client can be an emulator or a Bumble Python stack. All clients share one virtual link layer. netsim captures packets per radio and can pin RSSI per radio type, for example `--rssi=ble:-65` on Emulator 36.5 and later. Its source also contains a basic free-space distance-to-RSSI model.

It does not model advertising collisions, channel contention, interference or body attenuation. Google's reference test only covers a two-device GATT client and server. Each emulator is a full Android VM, so expect tens of devices per host. That ceiling is the verifiers' estimate, not a measured figure.

One cheap option is to run a few emulators with the real APK next to many lightweight Bumble Peers on the same netsim. That would require a Python port of the protocol for the Bumble side.

Sources: [Android Emulator advanced networking](https://developer.android.com/studio/run/emulator-networking-advanced), [Bumble on Android](https://google.github.io/bumble/platforms/android.html), [netsim Mobly tests](https://android.googlesource.com/platform/tools/netsim/+/8ca34b8a/testing/mobly/).

### 7. The ONE simulator is a poor fit, and its results raise a question for us

**Confidence: medium. Vote 3-0 across three merged claims.**

A 2024 study simulated a static concert audience in The ONE with Spray-and-Focus and PRoPHETv2 at 101 to 1001 nodes. It used a generic classic-Bluetooth interface: 10 m range, 250 kB/s, 1 Kb messages, a 1 Mb buffer, a 10-minute TTL and 10 m grid spacing. It modelled no advertising, collisions or interference. A 10,000-node run was too slow to finish.

The results were bad. PRoPHETv2 delivered nothing above 100 audience nodes. Spray-and-Focus only reached nodes in direct range of the source. The authors could not say whether the protocols failed or the simulator was misconfigured, and all-zero results do suggest a setup problem. Other papers back up that The ONE tops out around 1,000 nodes and is the slowest of the simulators they compared.

Even so, HawkNet uses PRoPHET Spray-and-Focus gradient routing, and a venue crowd is mostly static during matches. Our simulator should test routing convergence in a static dense crowd directly.

Sources: [static concert-crowd DTN study](https://arxiv.org/pdf/2406.02694), [DSNS](https://arxiv.org/pdf/2508.04317), [opportunistic network simulator survey](https://arxiv.org/pdf/1712.01905).

### 8. Small physical testbeds measure real radio but not scale

**Confidence: medium. Vote 3-0.**

A representative Bluetooth Mesh evaluation used 20 nRF52840 boards across about 600 square metres and two floors. It had at most 4 hops, people walking through and Wi-Fi interference. Those results say little directly about thousands of devices, and that study used Bluetooth SIG Mesh advertising floods, not GATT Sync Sessions. Layers 3 and 4 should calibrate and check Layer 1, not replace it.

Source: [Toshiba BRIL Bluetooth Mesh testbed, 2021](https://arxiv.org/pdf/2106.04230).

## Claims that were refuted

Verification rejected these, so don't rely on them:

- "Existing BLE simulators model only link-level throughput, latency and SNR, and SimBle doesn't model GATT, scanning or advertising collisions." Refuted 0-3 against the SimBle paper.
- "The literature splits on BLE mesh scalability along method lines, with simulations calling scalability the main limit and testbeds disagreeing." Refuted 0-3. Don't draw a general simulation-versus-testbed conclusion from that source.

## Gaps in the evidence

No source survived verification for these, so parts of the plan rest on unverified assumptions:

- Android BLE stack limits on current hardware: concurrent GATT connections per device, the scan-start throttle, advertising set limits, and scan duty cycles.
- Whether Firebase Test Lab or AWS Device Farm support BLE between their devices.
- Running BlueZ with many virtual controllers or many USB dongles per host.
- Body attenuation, and measured stadium or contact-tracing data at 1,000 or more devices.
- How Bridgefy, Briar, Berty, BitChat, Find My and Exposure Notification validated scale.
- Methods for measuring latency distributions, delivery ratio, airtime and battery in a mesh.

Other limits:

- The only dense-advertising dataset has about 210 beacons and a weak scanner.
- The ONE evidence comes from one student-level preprint.
- The ns-3 status dates from early 2021.
- netsim features are tied to Emulator 36.5 and later, and may change.

## Open questions

1. What are the real per-device Android limits on the tablets teams bring to FRC events? That means concurrent GATT connections, scan-start throttling, scan behaviour in balanced and low-latency modes, and how many scan results get dropped with 1,000 or more advertisers nearby. The Layer 3 bench should measure these first.
2. How much worse do advertising and scan-response delivery get between about 200 and 1,000 to 3,000 phones, once Wi-Fi interference and bodies in the stands are added? Exposure Notification calibration studies might have usable data.
3. Does PRoPHET Spray-and-Focus routing converge or collapse in a nearly static dense crowd? How do digest-triggered Sync Sessions and Merkle Manifests interact with it under contention?
4. Could device farms, or a rack of USB BLE dongles running BlueZ or Bumble, give us an affordable middle layer of 50 to 200 real radios? What proximity limits would those setups impose?

## How this applies to the codebase

As of `main` at v1.0.0-alpha.2, the research overestimated the Layer 1 refactor. Most of the seams already exist:

- `MeshTransport`, `MeshConnection` and `MeshLocalStore` are interfaces, and all Android BLE code lives behind them.
- `MeshEngine` already takes `clock` and `dispatcher` as constructor parameters, and it takes a `PeerIdentity` from outside.
- The test source set already has `SimulatedMeshBus`, which tracks wire telemetry per frame type, and `InMemoryMeshLocalStore`.

The gaps:

- Record UUIDs, Channel keys and AES-GCM IVs still read randomness directly.
- The simulated bus runs on real threads, and tests wait on wall-clock time with `runBlocking`.
- A single test runs at most a handful of Peers.
- Links are either up or down. Nothing models density-dependent loss.

[#64](https://github.com/FRC2713/hawk-net/issues/64) turns this into a spec, with slices [#65](https://github.com/FRC2713/hawk-net/issues/65) to [#69](https://github.com/FRC2713/hawk-net/issues/69).

## Method

The research ran as a multi-agent pipeline:

1. Five search angles: BLE simulators, deterministic simulation of gossip code, emulation and hardware in the loop, dense-crowd channel behaviour and Android limits, and how other BLE mesh projects tested scale.
2. 23 sources fetched, and 109 claims extracted from them.
3. The strongest 25 claims went through three-vote adversarial verification. 23 survived and 2 were refuted.
4. Duplicate claims were merged into the 8 findings above.

The other 84 extracted claims were never verified, including six dropped for budget. That is why several research angles appear under gaps rather than findings.

## Sources

Primary:

- Zephyr BabbleSim: https://docs.zephyrproject.org/latest/develop/test/bsim.html
- SimBle: https://ar5iv.labs.arxiv.org/html/2101.11728
- Fast collision simulation for cyclic protocols: https://arxiv.org/pdf/1807.01645
- Nikodem and Bawiec, dense BLE advertising: https://www.ncbi.nlm.nih.gov/pmc/articles/PMC6983080/
- Bluetooth Mesh testbed, Toshiba BRIL: https://arxiv.org/pdf/2106.04230
- TigerBeetle VOPR: https://github.com/tigerbeetle/tigerbeetle/blob/main/docs/internals/vopr.md
- FoundationDB simulation testing: https://apple.github.io/foundationdb/testing.html
- kotlinx-coroutines-test: https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/
- Static concert-crowd DTN study: https://arxiv.org/pdf/2406.02694
- DSNS simulator: https://arxiv.org/pdf/2508.04317
- Opportunistic network simulator survey: https://arxiv.org/pdf/1712.01905
- Android Emulator advanced networking: https://developer.android.com/studio/run/emulator-networking-advanced
- netsim Mobly tests: https://android.googlesource.com/platform/tools/netsim/+/8ca34b8a/testing/mobly/
- Bumble: https://google.github.io/bumble and https://google.github.io/bumble/platforms/android.html

Fetched and used for claim extraction, but none of their claims reached the verified findings:

- https://par.nsf.gov/servlets/purl/10275622
- https://zaguan.unizar.es/record/61539/files/texto_completo.pdf
- https://arxiv.org/abs/2011.04322
- https://punchthrough.com/android-ble-scan-errors/
- https://arxiv.org/pdf/2207.04145
- https://arxiv.org/pdf/2512.23653
- https://arxiv.org/pdf/1910.03345
- https://martinfowler.com/articles/deterministic-simulation-testing.html
- https://tigerbeetle.com/blog/2026-08-20-protocol-aware-dst
