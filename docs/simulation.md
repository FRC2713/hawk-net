# Mesh simulator

HawkNet ships two deterministic simulators on the same virtual-clock design:

- **Fast propagation simulator** (`android/hawk-net/src/test/java/org/frc2713/hawknet/sim/fast/`, task `:hawk-net:fastSimRun`): separates propagation from payload crypto, compression, wire framing, and coroutines. It directly executes the real production propagation classes (`PeerTracker`, `ManifestReconciler`, `EncounterTable`, `SyncCandidateScorer`, `TrickleController`, `RelayWillingnessResolver`, and exact Relay Buffer eviction rules) on a single-threaded discrete-event queue with O(degree) neighbor topologies. Use it for rapid iteration on routing, candidate scoring, tie-breaking, and venue-scale parameter sweeps.
- **Full-stack Layer 1 Mesh simulator** (`android/hawk-net/src/test/java/org/frc2713/hawknet/sim/`, task `:hawk-net:simRun`): runs full `MeshEngine` code (including DEFLATE, AES-256-GCM, GZIP/CRC32 framing, MTU chunking, coroutines, and fault injection) for hundreds or thousands of Peers on one virtual clock, in one JVM. Every run is deterministic: the same scenario, Peer count, seed, duration, radio, fault flag and commit replay the same event trace. [simulation-metrics.md](simulation-metrics.md) is the reference for the runner flags, the invariants and the metrics JSON. [research/venue-scale-simulation.md](research/venue-scale-simulation.md) explains why the simulator exists.

## Rapid iteration with the fast propagation simulator

```sh
cd android
./gradlew :hawk-net:fastSimRun -Pscenario=fully-connected -Ppeers=1000 -Pseed=1 -PdurationMs=60000
./gradlew :hawk-net:fastSimRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..20 -Pradio=dense
./gradlew :hawk-net:fastSimRun -Pscenario=static-stand -Ppeers=500 -Pseeds=1..10 -Pradio=dense
```

Available scenarios: `fully-connected`, `static-stand`, `many-publishers`, `relay-buffer-pressure`, `late-joiner`, `sparse-bridge`, `dense-crowd-routing`. Metrics JSON is written to `android/hawk-net/build/sim-fast/` (override with `-Pout=dir`). Once an algorithm change looks good in `fastSimRun`, validate the full stack (wire framing, crypto, faults, and invariants) with `testDebugUnitTest` and `simRun` below.

## Validating a protocol change

Run the simulator before testing a protocol change on tablets:

1. `cd android && ./gradlew :hawk-net:testDebugUnitTest`. This runs the small-N version of every scenario, with all invariants, on every build.
2. Sweep the scenarios the change touches, on both radios, with and without faults:

   ```sh
   ./gradlew :hawk-net:simRun -Pscenario=static-stand -Pseeds=1..20
   ./gradlew :hawk-net:simRun -Pscenario=static-stand -Pseeds=1..20 -Pradio=dense -Pfaults=true
   ```

3. For scale, pass `-Ppeers` (for example 500 or 1,000) and compare the metrics JSON with the baselines below.

A failing seed prints its replay command. The replay reproduces the failure exactly at the same commit.

The large-N unit tests (`MeshSimLargeTest`, `VenueScenariosLargeTest`) are skipped by default. Run them with `-Phawknet.sim.large=true`, which also raises the test heap to 4 GB.

## Radios

| `-Pradio` | Model | Use it to |
|---|---|---|
| `ideal` (default) | `IdealRadioModel`: every advertisement arrives, connects and frames take 0 ms | separate protocol bugs from radio effects |
| `dense` | `DenseRadioModel` with `DenseRadioParams()`: advertising collisions that grow with density, connect failures and latency, a per-Peer connection cap, finite link throughput, mid-session disconnects, and the Android scan-start limit | see how the protocol behaves in a crowded venue |

The dense parameters are uncalibrated placeholders until the device bench measures them. `DenseRadioParams.SOURCES` lists the source of each one. Treat dense-radio results as relative (compare before and after a change), not as predictions.

## Faults

`-Pfaults=true` runs the scenario's default seeded fault schedule. The schedules are listed on each scenario (`SimScenarios.fullyConnected`, the `VenueScenario` entries). All faults come from the run seed, so a faulty run replays like any other. Every default schedule stops before the run ends. Bounded convergence is measured from the later of the last publish and `SimFaultSchedule.endMs`.

## Baselines

### `fully-connected` on the ideal radio (#69)

Full mesh at -55 dBm. Every Peer joins one Channel, and 10% of Peers (at most 20) each publish 2 Records in the first 10 virtual seconds. Production `MeshEngineConfig()` defaults, seed 1, no faults. Measured at commit `df2a49b` on a MacBook with JDK 21 and a 6 GB heap.

```sh
./gradlew :hawk-net:simRun -Pscenario=fully-connected -Ppeers=100  -Pseed=1 -PdurationMs=180000
./gradlew :hawk-net:simRun -Pscenario=fully-connected -Ppeers=500  -Pseed=1 -PdurationMs=120000
./gradlew :hawk-net:simRun -Pscenario=fully-connected -Ppeers=1000 -Pseed=1 -PdurationMs=60000
```

| | 100 Peers | 500 Peers | 1,000 Peers |
|---|---|---|---|
| Virtual duration | 180 s | 120 s | 60 s |
| Wall time | 1.9 s | 82.9 s | 272.9 s |
| Simulator events | 0.57 M | 11.6 M | 32.7 M |
| Invariant violations (all five) | 0 | 0 | 0 |
| Records published | 20 | 40 | 40 |
| Delivery ratio | 1.0 (1,980/1,980) | 1.0 (19,960/19,960) | 1.0 (39,960/39,960) |
| Propagation latency p50 / p90 / p99 / max (ms) | 953 / 1,444 / 1,964 / 1,964 | 1,181 / 1,694 / 1,912 / 2,409 | 1,194 / 1,735 / 2,203 / 2,674 |
| Hops p50 / p90 / max (mean) | 2 / 3 / 4 (2.11) | 3 / 4 / 5 (2.67) | 3 / 4 / 5 (2.77) |
| Converged at (virtual) | 12 s | 13 s | 12 s |
| Sync Sessions (all completed, 0 connect failures) | 2,084 | 11,859 | 22,722 |
| Sessions per Peer p50 / p90 / p99 / max | 22 / 70 / 285 / 438 | 24 / 24 / 647 / 4,053 | 23 / 23 / 582 / 6,546 |
| Wire bytes total | 1.91 MB | 13.7 MB | 27.8 MB |
| MANIFEST / WANT / RECORD / SYNC_DONE bytes | 1.26 M / 227 k / 395 k / 33 k | 7.56 M / 1.43 M / 3.30 M / 190 k | 14.9 M / 2.88 M / 7.21 M / 364 k |
| BUCKET_REQ / BUCKET_UUIDS bytes | 0 / 0 | 268 k / 967 k | 440 k / 2.06 M |
| Bytes per delivered Record | 966 | 687 | 696 |
| Estimated GATT airtime (sum over links) | 24.5 s | 175 s | 351 s |
| Relay Buffer stored / evictions / expiries | 0 / 0 / 0 | 0 / 0 / 0 | 0 / 0 / 0 |

- **Session load is uneven.** Most Peers have about 23 Sync Sessions, but a few have thousands. A likely cause, not yet confirmed, is the deterministic initiator rule (`shouldInitiate` by Peer ID order) in a full mesh. That is a hotspot to watch under the dense radio's connection cap.
- **Bucketed Manifest sync appears at 500 and 1,000 Peers but not at 100.** MANIFEST frames are 53% to 66% of wire bytes at every size.
- **Wall time grows about N².** Most of the cost is advertisement handling in `PeerTracker` above its 256-Peer cap.

### `dense-crowd-routing` on the dense and ideal radios

A seating grid where each Peer hears only its 8 neighbours, one publisher at the left edge posting 5 Records between 30 s and 150 s, and subscribers at every hop distance 1 to 7. Subscribers beyond hop distance 4 can only be reached by focus (gradient) routing. 15 virtual minutes, no faults, default `DenseRadioParams`. Measured at commit `2e762cb`.

```sh
./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=200  -Pseeds=1..5 -Pradio=dense
./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseed=1 -Pradio=dense
```

| | 200 Peers, dense, seeds 1-5 | 200 Peers, ideal, seed 1 | 1,000 Peers, dense, seed 1 | 1,000 Peers, ideal, seed 1 |
|---|---|---|---|---|
| Grid | 20 x 10 | 20 x 10 | 46 x 22 (1,012 seats) | 46 x 22 |
| Focus routing | converged on 4 of 5 seeds; seed 3 not converged (14/15) | converged (15/15) | **not converged (41/45)** | not converged (44/45) |
| Delivery at hop distance 7 | 1.0, except 0.8 on seed 3 | 1.0 | 0.73 | 0.93 |
| Delivery at hop distances 1-6 | 1.0 | 1.0 | 1.0 | 1.0 |
| First delivery beyond spray reach | 40 s | 35 s | 45 s | 35 s |
| Converged at (all subscribers) | 160 s to 165 s (seed 3: never) | 155 s | never | never |
| Max stored hop count at distance 7 | 8 | 8 | 8 | 8 |
| Sync Sessions / connect failures | 875 / 105 (seed 1) | 836 / 0 | 1,586 / 210 | 1,565 / 0 |
| Advertisements lost | 13 (seed 1) | 0 | 65 of 1.39 M | 0 |
| Connection-cap / scan-start denials | 0 / 0 | 0 / 0 | 0 / 0 | 0 / 0 |
| Invariant violations | 0 | 0 | 0 | 0 |
| Wall time | 1.0 s to 1.6 s | 1.2 s | 8.6 s | 4.7 s |

- **Focus routing reaches past spray range, but not reliably at the hop limit.** Every miss is at hop distance 7. A Record arriving there has already used 8 hops (the default hop limit), so any detour on the way drops it. Path stretch shows in the stored hop counts: subscribers at distance 4 already hold Records at hop count 8 in the 1,000-Peer dense run (4 on the ideal radio).
- **The dense radio makes this worse, not different.** At 1,000 Peers delivery at distance 7 falls from 0.93 to 0.73. The dense radio's limits did not trigger (no cap or scan-start denials); the difference comes from connect failures and latency.
- **This contrasts with research finding 7**, where PRoPHET delivered nothing above 100 nodes. HawkNet's focus routing delivers to every subscriber within 6 hops at both sizes.

The `sparse-bridge` default fault schedule records a related limit: a partition that starts before the first Record has crossed the corridor leaves the far cluster without Records after the heal, because Relay Peers only spray 2 hops and no gradient towards the far cluster has formed. The default schedule partitions later (35 s to 75 s), which the protocol recovers from.
