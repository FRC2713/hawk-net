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

Available scenarios: `fully-connected`, `static-stand`, `many-publishers`, `relay-buffer-pressure`, `late-joiner`, `sparse-bridge`, `dense-crowd-routing`, `stands-to-pit`, `stands-to-pit-staggered`. Metrics JSON is written to `android/hawk-net/build/sim-fast/` (override with `-Pout=dir`). Once an algorithm change looks good in `fastSimRun`, validate the full stack (wire framing, crypto, faults, and invariants) with `testDebugUnitTest` and `simRun` below.

### Fast stands-to-pit sweeps (#92)

From `android/`, run the same 20 virtual minutes and the same seeds as the [full-stack baseline](#stands-to-pit-on-the-dense-radio-20-seeds-78). Use `-Pradio=ideal` for a lossless radio with the same moving links.

```sh
./gradlew :hawk-net:fastSimRun -Pscenario=stands-to-pit -Ppeers=300 -Pseeds=1..20 -Pradio=dense
./gradlew :hawk-net:fastSimRun -Pscenario=stands-to-pit -Ppeers=1000 -Pseed=1 -Pradio=dense
jq -s 'map(.scenarioMetrics.far.deliveryRatio) | add / length' hawk-net/build/sim-fast/fast-stands-to-pit-p300-s*-dense.json
```

Both simulators use the same seeded layout, walker routes, link shadowing and team publication schedule. Every two virtual seconds the fast simulator updates links to walkers, keeping stationary links indexed. Each seed writes JSON even when the run passes. A pass allows missed pit deliveries. Check `scenarioMetrics.far.deliveryRatio` and `deliveredWithinDeadlineRatio` (five minutes). The `near` group excludes publishers. The two groups together supply the denominator for `bytesPerDeliveredRecord`. The `relayBufferPeerBytes.p95` sample covers all Peers every five seconds.

Dense radio, 300 Peers, seeds 1 through 20. The fast sweep on `8deebf8` plus #92 averaged 14.3 seconds per seed. The 1,000-Peer run (seed 1) took 71.6 seconds and delivered all 238 pit pairs. These are simulator wall times with other simulations running concurrently, excluding Gradle startup.

| Mean across seeds | Full baseline (#78) | Fast (#92) |
|---|---:|---:|
| In-group delivery | 100% | 100% |
| Pit delivery (worst seed) | 96.8% (87.1%) | 96.9% (86.2%) |
| Pit delivery within five minutes | 87.6% | 87.1% |
| Bytes per delivered Record | 568 KB | 513 KB |
| p95 Relay Buffer bytes per Peer | 211 KB | 203 KB |

**Agreement criterion for #92.** At 300 Peers on the dense radio, the absolute difference between the fast and full simulators’ mean pit delivery ratios across seeds 1 through 20 must be at most **2 percentage points** (0.02). Each seed has equal weight.

Across the same 20 seeds, mean pit delivery was 96.888% in the fast simulator and 96.806% in the full simulator. The gap of 0.082 percentage points meets the agreed tolerance. Seed 5 had the largest absolute gap at 1.724 percentage points. The fast model underestimated bytes per delivery by 9.5% (513,420 versus 567,559). On a fresh full-stack run of seed 1 at 300 Peers, both simulators delivered all 350 in-group and 120 pit pairs within five minutes.

The fast simulator estimates bytes and airtime for each completed Sync Session and delivers Records in a batch. The full simulator transfers individual frames and counts bytes even for interrupted transfers. These differences can change which Records a walker carries when it leaves radio range. Confirm routing choices and cost limits with `simRun`.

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

## Routing options

`-Prouting=<a,b>` turns on experimental routing changes from the subscriber-aware routing redesign (#76), for both `simRun` and `fastSimRun`. Every option is off by default, so a run without the flag is v1 routing and replays the baselines below. Options are internal engine settings (`MeshEngineConfig.routing`), not part of `PROTOCOL.md` until #86 adopts the winners. The run's `routing` field, the JSON file name and the replay command record which options were on.

| `-Prouting` | Ticket | Change |
|---|---|---|
| `member-sync` | #79 | Member Sync ignores the hop limit: a Record moves between two Peers subscribed to its Channel at any hop count. Foreign Carriage keeps every guardrail. |
| `hop-reset` | #80 | Subscribers reset the Foreign Hop Count: a subscriber sends its Channel's Records with a hop count of at most 3, so they go out in Focus and the hop limit counts only hops since the last subscriber. A publisher's own Records (hop count 0) still Spray. |
| `hop-reset-0` | #80 | As `hop-reset`, but resets to 0, so Records Spray again from every subscriber. |
| `shared-anchors` | #83 | Nearby subscribers advertise one Anchor per Channel. Requires `anchors`. |
| `compact-want` | Experiment | Request inline Records by position in the opening Manifest. Enable on all Peers together. |
| `coalesce-sync` | Experiment | Wait 30 seconds between successful initiation and the next attempt with the same Peer unless the Peers share a subscription. |
| `compact-manifest` | Experiment | Pack canonical UUIDs and choose the smaller of raw and gzip per Manifest. Enable on all Peers together. |
| `copy-tickets` | #84 | Replace the hop-based Spray decision with four Copy Tickets per publish. All Peers in a run must agree on this option. |
| `anchors` | #82 | Exchange up to four Anchor gradients per Foreign Channel. Combine with `focus-ranked` or `focus-strict` for progress toward any Anchor. |
| `focus-ranked` | #81 | Prefer progress and cap non-progress Focus at three recipients per holder and Record. |
| `focus-adaptive` | Experiment | Use strict Focus in a stable neighbourhood and temporarily rank fallback transfers after discovering new Peers. |
| `focus-reserved` | Experiment | Adaptive Focus, with a relay's last fallback slot kept for a Peer first seen after the Record arrived. |
| `contact-reset` | Experiment | Send a Record with a hop count of at most 3 to a Peer first seen after that Record arrived. |
| `skip-last-hop` | Experiment | Do not send a Record to a non-subscriber that would store it at the hop limit and so discard it. |
| `focus-strict` | #81 | Reference variant that drops all non-progress Focus transfers to non-subscribers. |
| `hop-limit-<n>` | #80 | Replaces the hop limit (`RelayBufferConfig.maxHops`, default 8) with `n`, and this Peer's publishes carry `n` as their Envelope `maxHops`. For sweeping the limit. |

Compare a routing option against v1 at the same seed with `simReport -Pbaseline=...`, as in [Propagation reports](#propagation-reports-88).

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

### `dense-crowd-routing` path traces, 20 seeds, 1,000 Peers, dense radio (#87)

The routing baseline that later routing changes are compared against. Same scenario as above, with the path tracer on (`routingTrace`, see [simulation-metrics.md](simulation-metrics.md#routing-trace)). Measured at commit `8d67073`. The tracer is passive, so later tracer-only commits leave the runs and trace hashes unchanged; seed 1 at `1e1e046` replays the same trace hash, `cfdce8c5`.

```sh
./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..20 -Pradio=dense -Pjson=all -Pout=build/baselines/dense-crowd-routing
cd hawk-net && python3 tools/sim_sweep_summary.py build/baselines/dense-crowd-routing
```

| Hop distance | 1 | 2 | 3 | 4 | 5 | 6 | 7 |
|---|---|---|---|---|---|---|---|
| Delivered / expected (20 seeds) | 300/300 | 300/300 | 300/300 | 300/300 | 299/300 | 296/300 | 265/300 |
| Delivery ratio | 1.0 | 1.0 | 1.0 | 1.0 | 0.997 | 0.987 | 0.883 |
| Path stretch mean / p95 / max (extra hops) | 0.33 / 2 / 4 | 0.35 / 2 / 3 | 0.47 / 2 / 3 | 0.70 / 3 / 4 | 0.73 / 3 / 3 | 0.58 / 2 / 2 | 0.59 / 1 / 1 |

| | 20 seeds |
|---|---|
| Seeds where every subscriber got every Record | 6 of 20 |
| Bytes per delivered Record, mean (min to max) | 7,787 (7,216 to 8,242) |
| p95 Relay Buffer bytes per Peer, mean (min to max) | 696 (568 to 710) |
| Wall time per seed | 7.3 s |

What the traces show:

- **Every miss is the hop budget running out on a detour.** Of the 40 missed (subscriber, Record) pairs, the nearest copy to the missed subscriber was 2 seats away at hop count 7 in 29 cases, and 1 seat away at hop count 8 (the limit) in 8. Delivered copies at distance 7 never have more than 1 extra hop, because a copy with 2 extra hops is over the limit.
- **Half the Focus hops make no progress.** 1,523 of 2,991 Focus hops went to a Peer whose advertised `minHopsToSubscriber` was not lower than the sender's.
- **No Peer ever received a second copy of a Record.** A shorter copy can't replace a longer one, because `WANT` never asks for a stored UUID.
- **The largest advertised `minHopsToSubscriber` was 4,** well under the 7-hop cap on transitive gradient updates.


### `stands-to-pit` on the dense radio, 20 seeds (#78)

How teams use HawkNet at an event. Each team (Channel) has 6 to 10 subscribers. Most sit together in a block of seats in the stands, and 1 to 3 are in the team's pit stall, 100 m behind the stands and out of radio range. Unsubscribed spectators fill the stands between team blocks. A few unsubscribed walkers (2% of Peers, at least 2) dwell in the stands or the pit for 3 to 8 minutes, then walk across at 1.4 m/s. They are the only link between the stands and the pit. Each team's first in-group subscriber publishes a 2 to 4 KB Record every 7 minutes from a seeded start. A Record delivered within 5 minutes counts as on time. The scenario has `teams = Peers / 9`, between 2 and 60, so 270 to 540 Peers give 30 to 60 Channels. Layout code: `StandsToPitLayout.kt`.

The scenario reports in-group subscribers (`near`) and pit subscribers (`far`) separately. Today's single per-Channel gradient points to the nearest subscriber, which near a team's block is the block itself, so `far` is the number to watch.

```sh
./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=300 -Pseeds=1..20 -Pradio=dense -Pjson=all -Pout=build/baselines/stands-to-pit
cd hawk-net && python3 tools/sim_sweep_summary.py build/baselines/stands-to-pit
```

Measured at commit `1e1e046`: 300 Peers (33 teams, 6 walkers, 26 spectators, 66 Records per run), 20 virtual minutes, seeds 1 to 20.

| | In-group (`near`) | Pit (`far`) |
|---|---|---|
| Delivery at end of run, mean (worst seed) | 1.0 (1.0) | 0.968 (0.871) |
| Delivered within 5 minutes, mean | 1.0 | 0.876 |
| Latency p50 / p95 (median over seeds) | 3.3 s / 5.5 s | 141 s / 305 s |

| | 20 seeds |
|---|---|
| Bytes per delivered Record, mean (min to max) | 568 KB (520 KB to 615 KB) |
| p95 Relay Buffer bytes per Peer, mean (min to max) | 211 KB (199 KB to 221 KB) |
| Wall time per seed | 60 s |

- **Pit delivery depends on walkers, and the hop limit caps it.** All pit copies travel through a walker. The walker picks up a spray or Focus copy in the stands. In the pit it hands the copy on by Focus. Delivered pit copies took 2 to 8 hops, and 679 of 2,513 (27%) arrived at exactly the 8-hop limit, so any longer detour loses the Record.
- **Most of the cost is Records nobody subscribed to.** Spray and Focus copy every team's Records into almost every Peer's Relay Buffer in the stands. The bytes per delivered Record are about 70 times the `dense-crowd-routing` figure, and most of it is MANIFEST traffic listing those Relay Buffer entries.
- **Half of Focus hops make no progress here too:** 4,351 of 8,361. The largest advertised `minHopsToSubscriber` was 6.

At 1,000 Peers (60 teams, 20 walkers, seed 1, 9.3 minutes of wall time) pit delivery is 0.983 by the end of the run but only 0.761 within 5 minutes. A delivered Record costs 11.3 MB, and p95 Relay Buffer bytes per Peer is 359 KB.

### Member Sync ignores the hop limit (`-Prouting=member-sync`, #79)

Same sweeps as the two baselines above, at commit `59c02b3` plus the #79 change, with and without the option. Without it the runs reproduce the #87 and #78 numbers exactly. (Seed 1's `dense-crowd-routing` trace hash at `59c02b3` is `54c04765`, not the `cfdce8c5` recorded above: a change merged between `1e1e046` and `59c02b3` reordered trace events without changing any result.)

```sh
./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..20 -Pradio=dense -Pjson=all -Prouting=member-sync -Pout=build/i79/dcr-ms
./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=300 -Pseeds=1..20 -Pradio=dense -Pjson=all -Prouting=member-sync -Pout=build/i79/stp-ms
```

`dense-crowd-routing`, 1,000 Peers, dense radio, 20 seeds:

| | v1 | `member-sync` |
|---|---|---|
| Delivery at hop distance 5 / 6 / 7 | 0.997 / 0.987 / 0.883 | 1.0 / 0.997 / 0.917 |
| Seeds where every subscriber got every Record | 6 of 20 | 10 of 20 |
| Bytes per delivered Record, mean | 7,787 | 7,748 |
| p95 Relay Buffer bytes per Peer, mean | 696 | 696 |
| Invariant violations | 0 | 0 |

`stands-to-pit`, 300 Peers, dense radio, 20 seeds:

| | v1 | `member-sync` |
|---|---|---|
| Pit (`far`) delivery, mean (worst seed) | 0.968 (0.871) | 0.968 (0.871) |
| Pit delivered within 5 minutes, mean | 0.876 | 0.873 |
| Bytes per delivered Record, mean | 568 KB | 564 KB |
| p95 Relay Buffer bytes per Peer, mean | 211 KB | 211 KB |
| Invariant violations | 0 | 0 |

- **It helps only where subscribers sit next to each other.** In `dense-crowd-routing` a subscriber holding a Record at the hop limit can now pass it to a neighbouring subscriber, which recovers 10 of the 35 distance-7 misses at no measurable cost.
- **The remaining misses are Foreign Carriage running out of hops.** In 23 of the 26 misses, the nearest copy is 2 seats away at hop count 7, held by a non-member. Resetting the hop count at subscribers (#80) targets these.
- **`stands-to-pit` doesn't change.** Pit copies cross the gap through walkers, which are non-members, so the hop limit there is Foreign Carriage and #79 leaves it alone.

Compare reports for seed 1 at 1,000 Peers, v1 baseline vs `member-sync`: [`dense-crowd-routing-p1000-s1-dense-member-sync-vs-main.html`](simulation-reports/dense-crowd-routing-p1000-s1-dense-member-sync-vs-main.html) (2 more subscribers reached, 1.5% fewer bytes per delivered Record) and [`stands-to-pit-p1000-s1-dense-member-sync-vs-main.html`](simulation-reports/stands-to-pit-p1000-s1-dense-member-sync-vs-main.html) (pit delivery 0.979 vs 0.983 on v1, one Record pair apart on a single seed; the baseline is the run embedded in the checked-in `main` report).

### Subscribers reset the Foreign Hop Count (`-Prouting=hop-reset`, #80)

Same sweeps at commit `5aed01e` plus the #80 change. `hop-reset` caps the hop count a subscriber sends its Channel's Records with at 3 (straight into Focus); `hop-reset-0` caps it at 0 (Spray again). `hop-limit-<n>` sweeps the hop limit.

```sh
./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..20 -Pradio=dense -Pjson=all -Prouting=hop-reset -Pout=build/i80/dcr-r3
./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=300 -Pseeds=1..20 -Pradio=dense -Pjson=all -Prouting=member-sync,hop-reset -Pout=build/i80/stp-ms-r3
```

`dense-crowd-routing`, 1,000 Peers, dense radio, 20 seeds:

| Routing | Delivery at distance 7 | Seeds where every subscriber got every Record | Bytes per delivered Record | p95 Relay Buffer bytes |
|---|---|---|---|---|
| v1 | 0.883 | 6 | 7,787 | 696 |
| `member-sync` | 0.917 | 10 | 7,748 | 696 |
| `hop-reset` | **1.0** | **20** | 14,000 | 710 |
| `member-sync,hop-reset` | 1.0 | 20 | 14,000 | 710 |
| `member-sync,hop-reset-0` | 1.0 | 20 | 16,224 | 710 |
| `member-sync,hop-reset,hop-limit-6` | 0.977 | 16 | 10,277 | 710 |
| `member-sync,hop-reset,hop-limit-10` | 1.0 | 20 | 16,020 | 710 |

`stands-to-pit`, 300 Peers, dense radio, 20 seeds:

| Routing | Pit delivery, mean (worst seed) | Pit within 5 minutes | Bytes per delivered Record | p95 Relay Buffer bytes |
|---|---|---|---|---|
| v1 | 0.968 (0.871) | 0.876 | 568 KB | 211 KB |
| `member-sync,hop-reset` | 0.970 (0.871) | 0.876 | 517 KB | 211 KB |
| `member-sync,hop-reset,hop-limit-6` | 0.963 (0.853) | 0.857 | 737 KB | 211 KB |
| `member-sync,hop-reset,hop-limit-10` | 0.970 (0.871) | 0.877 | 493 KB | 211 KB |

`member-sync,hop-reset-0` finished only seeds 1 to 12 (the sweep stalled overnight; seed 13 alone passes in 82 s). On those 12 seeds pit delivery is 0.988 for both reset values and 0.985 for v1.

- **Resetting at subscribers closes the `dense-crowd-routing` gap.** Every subscriber gets every Record on all 20 seeds. Member Sync adds nothing once the reset is on, because subscribers no longer hold Records anywhere near the limit.
- **It costs bytes in the dense crowd.** Bytes per delivered Record rise 80%, well past the +10% margin in #85. Each subscriber puts its Records back into Focus, and Focus copies to every Peer with a positive gradient, half of which make no progress. Progress-ranked Focus with a forward cap (#81) targets this, so judge the margin on the combination.
- **In `stands-to-pit` it is neutral to cheaper:** pit delivery 0.970 vs 0.968 and 9% fewer bytes. At 1,000 Peers (seed 1) pit delivery reaches 1.0 (0.983 on v1), on-time pit delivery rises from 0.761 to 0.828, and bytes fall 6%.
- **Reset to 3, not 0.** Resetting to 0 delivers the same and costs more in the dense crowd.
- **Keep the limit at 8.** A limit of 6 loses deliveries in both scenarios. A limit of 10 delivers the same as 8, costs 14% more in the dense crowd and 5% less in `stands-to-pit`.

Compare reports for seed 1 at 1,000 Peers, v1 baseline vs `hop-reset`: [`dense-crowd-routing-p1000-s1-dense-hop-reset-vs-main.html`](simulation-reports/dense-crowd-routing-p1000-s1-dense-hop-reset-vs-main.html) and [`stands-to-pit-p1000-s1-dense-hop-reset-vs-main.html`](simulation-reports/stands-to-pit-p1000-s1-dense-hop-reset-vs-main.html).

### Progress-ranked Focus (#81)

The receiver ranks foreign Channels by whether its advertised distance to a subscriber is lower than the holder's. This happens before the foreign pull quota, with encounter score and round-robin order breaking ties. The sender prioritizes subscribers, then transfers that make progress, then other transfers in request order. Both use the exchanged Manifests, before learning from each other.

The Manifest does not include per-Record hop counts. The sender enforces the cap or strict filter after applying any subscriber hop reset. Spray, direct delivery to subscribers and progress are exempt. Each holder tracks up to three distinct fallback recipients per Channel and UUID in memory. Concurrent sends reserve a slot, failed sends release it, and retries to an existing recipient reuse it. A Peer ID identifies the recipient when known, with the connection address as a fallback. History is pruned against stored Records and resets on process restart.

Full simulator on `ec2b34e` with the #81 changes, dense radio, 1,000 requested Peers (1,012 seats), seeds 1 through 20. Run from `android/`:

```sh
for routing in none focus-ranked focus-strict member-sync,hop-reset,focus-ranked; do
  ./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..20 -Pradio=dense -Pjson=all -Prouting="$routing" -Pout="build/i81/$routing"
  python3 hawk-net/tools/sim_sweep_summary.py "hawk-net/build/i81/$routing"
done
```

Delivery counts out of 300 subscriber–Record pairs at each shortest hop distance. The combined run enables Member Sync, hop reset to 3 and ranked Focus.

| Routing | 1 | 2 | 3 | 4 | 5 | 6 | 7 | Perfect seeds | Bytes per delivery | p95 Relay Buffer bytes |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| v1 | 300 | 300 | 300 | 300 | 299 | 296 | 265 | 6/20 | 7,787 | 696 |
| Ranked | 300 | 300 | 300 | 300 | 300 | 298 | 256 | 4/20 | 7,731 | 689 |
| Strict | 300 | 300 | 300 | 282 | 217 | 154 | 59 | 0/20 | 3,248 | 0 |
| Combined | 300 | 300 | 300 | 300 | 300 | 300 | 300 | 20/20 | 13,652 | 710 |

Mean extra hops above the shortest path for delivered copies only. Both cost columns above are means over seeds. All 80 runs passed the invariants.

| Routing | 1 | 2 | 3 | 4 | 5 | 6 | 7 |
|---|---:|---:|---:|---:|---:|---:|---:|
| v1 | 0.33 | 0.35 | 0.47 | 0.70 | 0.73 | 0.58 | 0.59 |
| Ranked | 0.33 | 0.39 | 0.50 | 0.72 | 0.74 | 0.62 | 0.59 |
| Strict | 0.31 | 0.36 | 0.43 | 0.34 | 0.51 | 0.47 | 0.37 |
| Combined | 0.37 | 0.40 | 0.50 | 0.72 | 0.70 | 0.75 | 1.23 |

- Ranked Focus alone reduced bytes per delivery by 0.7% and lost nine deliveries at distance 7 versus v1. This workload has a single Channel, so ranking cannot reorder competing Channels. The cap is the part exercised here.
- Strict Focus eliminated all non-progress Focus hops in the traced paths but reached only 59 of 300 pairs at distance 7. A subscriber advertises distance zero, so a transfer from that subscriber to a relay can never qualify as progress toward the nearest subscriber. The strict run's zero p95 reflects empty buffers on at least 95% of sampled Peers.
- Combined routing delivered all 2,100 pairs. It saved 2.5% versus the 14,000 bytes per delivery with Member Sync and hop reset alone. It still costs 75.3% more than v1, above the 10% limit in #85. Of 3,239 traced Focus hops, 1,691 made no progress. Keep these options experimental and test per-Anchor gradients (#82) to distinguish different destinations on the same Channel.

The seed 1 reports compare the checked-in `main` baseline at the same size and radio with [ranked Focus](simulation-reports/dense-crowd-routing-p1000-s1-dense-focus-ranked-vs-main.html) and [combined routing](simulation-reports/dense-crowd-routing-p1000-s1-dense-focus-combo-vs-main.html).

### Per-Anchor Routing Gradients (#82)

Enable `anchors` on all Peers in the experiment. A subscriber advertises its own Anchor at distance zero. A relay keeps up to four per Foreign Channel and advertises their distances and scores. The existing Channel summary uses the shortest distance and strongest score for admission. Each Anchor updates independently using the existing encounter gains, seven-hop limit and 15-minute half-life. The lowest score is evicted first, breaking ties by oldest encounter and then lowest tag.

With `focus-ranked` or `focus-strict`, a receiver makes progress if its distance to **any** advertised Anchor is lower than the holder's. An unknown distance counts as infinity. For example, going from one to three hops from the stands can still be progress if the pit distance drops from five to four.

The experimental Manifest sets Channel flag `0x04` and inserts a count byte after the encounter score, followed by four bytes per Anchor (big-endian 16-bit tag, hop count, score). A zero count advertises no known Anchor. Subscribers advertise one entry. The tag uses the first two bytes of SHA-256 over the binary Peer ID followed by the binary Channel ID. Relays can distinguish subscribers within a Channel, subject to tag collisions. Deriving a fresh tag for each Channel avoids a shared subscriber identifier across Channels. This changes neither the default v1 encoding nor the published conformance vectors. Mixed-mode sessions are outside this experiment.

Run the full comparison from `android/`:

```sh
./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=300 -Pseeds=1..20 -Pradio=dense -Pjson=all -Prouting=member-sync,hop-reset,focus-ranked,anchors -Pout=build/i82/300
./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=1000 -Pseed=1 -Pradio=dense -Prouting=member-sync,hop-reset,focus-ranked,anchors -Pout=build/i82/1000
```

Full simulator at `7e6bfc5` plus #82, 300 Peers, dense radio, 20 virtual minutes, seeds 1 through 20. The combined run uses Member Sync, hop reset to 3, ranked Focus and Anchors. Each seed has equal weight for delivery and cost. The pair counts pool all seeds.

| Full simulator | Pit pairs | Mean pit delivery | Within five minutes | Bytes per delivery | p95 Relay Buffer bytes |
|---|---:|---:|---:|---:|---:|
| v1 (#78) | 2,513/2,596 | 96.806% | 87.562% | 567,559 | 210,648 |
| Member Sync and hop reset (#80) | 2,517/2,596 | 96.990% | 87.635% | 517,413 | 210,645 |
| Combined (#82) | 2,512/2,596 | 96.768% | 87.417% | 638,656 | 210,641 |

The combined run passed all 20 invariant checks and all traced paths were complete. Every in-group pair arrived. Pit delivery **did not improve** over #78. Seed 6 gained one pit pair, seed 7 lost two and the other 18 seeds matched v1. Mean bytes per delivery rose 12.5%, above #85's 10% limit. Per seed, Manifest traffic rose from 158.3 to 205.5 MB while Record traffic fell from 99.3 to 85.3 MB.

For a separate comparison isolating the Anchor flag, the fast simulator with #96 (`1d4d988`) ran the same 20 seeds, size and radio. With `member-sync,hop-reset,focus-ranked` it delivered 96.561% to the pit at 510,705 modeled bytes per delivery. Adding `anchors` raised delivery to 96.947% at 618,522 bytes. The fast model estimates an improvement of 0.386 percentage points, smaller than the two-point agreement tolerance. The full comparison above changes multiple options relative to v1 and cannot isolate that effect. Keep Anchors experimental. Test sharing an Anchor among nearby subscribers (#83) before selecting defaults.

The [1,000-Peer comparison, seed 1](simulation-reports/stands-to-pit-p1000-s1-dense-anchors-vs-main.html) uses the same dense venue as the checked-in main report. Pit delivery improved from 234 to 236 of 238 pairs. Delivery within five minutes rose from 76.1% to 83.2%. Bytes per delivery fell from 11.31 MB to 9.93 MB, and p95 Relay Buffer occupancy rose from 359,179 to 363,520 bytes. This single seed does not establish a general improvement.

The path tracer now releases Manifest frames after both ends of a connection close or the link is severed. It saves the two advertised Channel summaries for pending Focus deliveries. Replaying 300-Peer seed 5 produced the same event hash, metrics and routing trace. The 1,000-Peer comparison completed in 544 seconds with a 5 GB JVM heap. Report gradients still show the Channel summary, so comparing those distances alone cannot establish progress toward an individual Anchor.

### One-hop Anchor sharing (#83)

Each subscriber chooses the lowest Peer ID among itself and nearby Peers whose latest Manifest shows a subscription to the same Channel. It uses that owner's Channel-specific tag in the existing #82 entry. The election uses only locally tracked Peers and adds no wire bytes or messages. It ignores tags advertised on behalf of another Peer, so the election cannot spread across multiple hops.

A one-hop group agrees once its members have seen one another's advertisements and subscription Manifests. A new lower ID can win at the next Manifest exchange. When the current owner leaves, the remaining group elects again after its subscription changes or the tracker prunes its stale advertisement. Peers with different one-hop neighbourhoods can choose different owners. Peers without a recent Sync Session may still lack subscription information.

Run both modes from `android/`:

```sh
for routing in member-sync,hop-reset,focus-ranked,anchors member-sync,hop-reset,focus-ranked,anchors,shared-anchors; do
  ./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=300 -Pseeds=1..20 -Pradio=dense -Pjson=all -Prouting="$routing" -Pout="build/i83/$routing"
  ./gradlew :hawk-net:fastSimRun -Pscenario=stands-to-pit -Ppeers=300 -Pseeds=1..20 -Pradio=dense -Prouting="$routing" -Pout="build/i83/fast-$routing"
done
```

The `scenarioMetrics.anchorsPerRelay` distribution samples every spectator and walker every five virtual seconds. Each sample counts all stored Anchor entries across Foreign Channels on one relay, including zero. Reading the count does not trigger decay. The comparison gives each seed equal weight.

### Shared Anchor results

Dense stands-to-pit, 300 Peers, seeds 1–20. Pit percentages are means of per-seed ratios. The p95 column averages the per-seed 95th percentiles.

| Simulator and mode | Mean entries per relay | p95 entries (full) | Pit pairs delivered | Mean pit delivery | Mean on time | Bytes per delivered Record |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Full #82 | 119.605 | 132 | 2,512 | 96.768% | 87.417% | 638,656 |
| Full #83 | 119.102 | 132 | 2,517 | 96.985% | 87.774% | 639,917 |
| Fast #82 | 119.656 | — | 2,516 | 96.947% | 87.143% | 618,522 |
| Fast #83 | 118.976 | — | 2,517 | 96.977% | 87.055% | 615,844 |

All 20 full control runs reproduced the #82 trace hashes. Shared Anchors gained five pit pairs on seed 5 and two on seed 7, and lost one each on seeds 6 and 10. The other 16 seeds tied. Near delivery stayed at 100%. The mean table shrank only 0.42% and p95 stayed flat. Election changes the tag a subscriber advertises, but relays can retain and recirculate old tags. An experimental 30-second expiry reduced mean entries to 44.90 but delivered only 2,508 pit pairs, so it was discarded. Shared Anchors remain off by default.

In the [1,000-Peer dense comparison against the main baseline](simulation-reports/stands-to-pit-p1000-s1-dense-shared-anchors-vs-main.html), seed 1 reached 238/238 pit pairs with #83, compared with 234/238 on the baseline and 236/238 in the separate #82 run. On-time delivery stayed at 83.19% between #82 and #83. Bytes per delivered Record fell from 9,930,610 to 9,828,100. This single seed does not establish a general improvement at that size.

## Copy-Ticket Spray (#84)

Only the publisher starts with four tickets. A send to a subscriber or a Peer advertising a positive Routing Gradient carries zero tickets. Otherwise a holder with a known gradient waits for Focus. A holder without a gradient and with at least two tickets gives the receiver half, rounded down, and keeps the rest. The publisher's own subscription does not count as a route to another subscriber. The sender and receiver use pre-exchange gradients. A hop reset never creates tickets.

The experiment adds one byte after the Foreign Hop Count, outside the authenticated prefix. Keep it off for v1. The engine tracks balances in memory by Channel and UUID. It debits before sending so concurrent sessions cannot spend the same tickets. An interrupted transfer may lose its share. Restarting loses unspent tickets and leaves existing Records eligible for directed delivery only.

### Reproduce the comparison

Run from `android/`. The combined configuration uses #79–82 without shared Anchors.

```sh
combo=member-sync,hop-reset,focus-ranked,anchors
for mode in none copy-tickets "$combo" "$combo,copy-tickets"; do
  ./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..5 -Pradio=dense -Pjson=all -Prouting="$mode" -Pout="build/i84/paired/$mode"
done
./gradlew :hawk-net:simReport -Pin=build/i84/paired/copy-tickets/dense-crowd-routing-p1000-s1-dense-copy-tickets.json -Pbaseline=build/i84/paired/none/dense-crowd-routing-p1000-s1-dense.json -Pout=build/i84/comparison.html
```

[Seed 1 comparison with main](simulation-reports/dense-crowd-routing-p1000-s1-dense-copy-tickets-vs-main.html). The baseline trace hash matches the checked-in report. A blind copy is a successful Relay Buffer insertion where the receiving Peer advertised no positive gradient. Counting every v1 Spray hop would also count directed deliveries. The bytes column averages each seed's wire bytes per delivered Record.

| Full simulator, five dense seeds | Blind relay copies | Subscriber pairs delivered | Mean bytes per delivery |
| --- | ---: | ---: | ---: |
| Main | 67 | 505/525 | 7,900 |
| Copy Tickets | 6 | 504/525 | 8,054 |
| Combined #79–82 | 69 | 525/525 | 16,098 |
| Combined with Copy Tickets | 7 | 525/525 | 15,996 |

All 20 runs passed the simulator invariants with zero incomplete paths. Copy Tickets alone lost one pair overall. The combined configuration preserved delivery and cut blind relay copies by 90%, yet saved only 0.63% of bytes per delivery. It still costs 102.5% more than main, well above the +10% target. MANIFEST traffic averaged 871,723 bytes per run in the combined ticket mode versus 373,929 on main. These five seeds are a screening comparison, not the 20-seed validation required for #85.

In the cold-start test a publisher and an empty relay meet before the destination is reachable. After 30 seconds the publisher goes out of range and the relay meets the subscriber. Both modes delivered in 20/20 ideal-radio seeds, with one blind relay copy each. This checks one disconnected hand-off, not arbitrary partitions.

## Compact Manifests

The v1 Manifest encodes each inline UUID as length-prefixed UTF-8 and always uses gzip. With `compact-manifest`, a zero length marks a 16-byte binary UUID. Only exact lowercase canonical UUIDs qualify. All other IDs retain their original bytes, order and spelling. Bucket hashes, Channel digests, Anchor entries and other message types are unchanged. A one-byte marker before the CRC selects raw (0) or gzip (1), whichever is smaller. CRC verification covers the decoded Manifest in both cases. This internal experiment requires matching settings on both endpoints. It is off by default.

The fast simulator estimates compact sizes before compression with one frame header. Use the full simulator for wire cost, especially with multi-frame Manifests. Smaller frames can change timing and the subsequent set of Sync Sessions.

From `android/`, reproduce the five paired full runs per mode with:

```sh
combo=member-sync,hop-reset,focus-ranked,anchors,copy-tickets
strict=member-sync,hop-reset,focus-strict,anchors,copy-tickets,compact-manifest
for mode in none "$combo" "$combo,compact-manifest" "$combo,compact-manifest,hop-limit-7" "$strict" "$strict,hop-limit-7"; do
  ./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..5 -Pradio=dense -Pjson=all -Pout="build/compact/$mode" -Prouting="$mode"
done
```

[Compare seed 1 with and without compact Manifests](simulation-reports/dense-crowd-routing-p1000-s1-dense-compact-vs-tickets.html). Delivery totals count subscriber–Record pairs. The other columns are means over seeds 1–5. The main and combined control rows reuse the #84 measurements. All runs used the dense radio.

| 1,000-Peer configuration | Delivered | Manifest frames | Manifest bytes | Bytes per delivery |
| --- | ---: | ---: | ---: | ---: |
| Main | 505/525 | 2,995 | 373,929 | 7,900 |
| Combined with Copy Tickets | 525/525 | 5,983 | 871,723 | 15,996 |
| Combined + compact | 525/525 | 5,923 | 531,298 | 12,732 |
| Combined + compact, hop limit 7 | 525/525 | 5,101 | 460,456 | 11,422 |
| Compact with strict Focus | 525/525 | 5,209 | 470,012 | 9,564 |
| Compact with strict Focus, hop limit 7 | 516/525 | 4,435 | 392,686 | 8,405 |

With routing fixed, the encoding reduced Manifest bytes by 39.1% and overall bytes per delivery by 20.4%. Frame count fell just 1%. Strict Focus at the original hop limit was the least expensive configuration here to deliver every pair, still 21.1% over main. Reducing the limit to seven brought it under the five-seed +10% ceiling but lost six pairs on seed 1 and three on seed 2. Keep the default unchanged pending #85.

A separate full `stands-to-pit` check used 300 Peers, dense radio, seed 5 and the same combined ranked options with and without `compact-manifest`. Manifest bytes fell from 209,743,796 to 177,518,050 (15.4%). Bytes per delivery fell from 685,127 to 604,665. Pit delivery rose from 111/116 to 116/116, while on-time delivery stayed at 74.14%. Mean pit latency rose from 171 to 182 seconds. One seed cannot establish the effect across venues.

## WANT traffic and repeat Sync Sessions

Both switches default to off. With `compact-want`, the sender numbers the inline UUIDs in the received opening Manifest in Channel order, starting at zero. The receiver uses its unchanged local snapshot, even if its store changed during the session. A WANT with marker 2 carries a CRC and a sequence of unsigned 16-bit big-endian positions in request order. An empty request needs no positions. If any requested ID is absent from that snapshot (for example after bucket resolution), or the snapshot exceeds 65,536 inline entries, the entire list uses the compact Manifest UUID format with raw or gzip framing. The receiver checks the CRC, length and index bounds. The fast simulator estimates two bytes per position and assumes full packed IDs for nonempty requests to a Peer with bucketed Channels.

With `coalesce-sync`, a successful outgoing session starts a 30-second window for that Peer. Changes to either State Digest during the window can accumulate before the next outgoing session. Known shared subscriptions bypass this delay. Incoming sessions, initial contacts and failure backoff are unaffected. A short repeat encounter may end before a deferred transfer can start.

The full simulator counts a session in `syncSessions.completedWithoutRecords` when both ends sent SYNC_DONE and neither sent a RECORD frame. Such sessions can still convey routing information. The count estimates opportunities to reduce traffic.

Run from `android/`:

```sh
base=member-sync,hop-reset,focus-strict,anchors,copy-tickets,compact-manifest
for extra in none compact-want coalesce-sync compact-want,coalesce-sync; do
  ./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..5 -Pradio=dense -Pjson=all -Pout="build/want/$extra" -Prouting="$base,$extra"
done
for extra in none compact-want,coalesce-sync; do
  ./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=300 -Pseed=5 -Pradio=dense -Pjson=all -Pout="build/pit/$extra" -Prouting="$base,$extra"
done
```

[Compare seed 1 with the strict Focus control](simulation-reports/dense-crowd-routing-p1000-s1-dense-want-vs-compact.html). The control uses compact Manifests, Copy Tickets, Anchors, Member Sync and hop reset. Each row totals the subscriber–Record pairs delivered over five seeds. The other columns are per-seed means, rounded to the nearest unit.

| Added options | Delivered | WANT bytes | Sessions | Completed without Records | Bytes per delivery |
| --- | ---: | ---: | ---: | ---: | ---: |
| Neither | 525/525 | 269,570 | 2,605 | 1,442 | 9,564 |
| Indexed WANT | 525/525 | 77,454 | 2,710 | 1,497 | 8,063 |
| Relay batching | 525/525 | 261,951 | 2,505 | 1,345 | 9,308 |
| Both | 525/525 | 70,816 | 2,480 | 1,340 | 7,355 |

With both options enabled, WANT traffic fell 73.7%, completed sessions without Records fell 7.0%, and bytes per delivery fell 23.1%. Indexed WANT alone increased the session count. Wire size changes timing, which can change subsequent Peer selection. Two earlier designs missed deliveries. A ten-second wait after empty sessions with packed UUIDs reached 524/525, and an eight-second relay window with indexed WANT reached 523/525.

Extending the combined run to `-Pseeds=1..20` delivered 2,100/2,100 pairs, with full delivery at each distance from one to seven hops. All traces were complete. Against the 20-seed #87 baseline, mean bytes per delivered Record fell from 7,787 to 7,004 (−10.1%), and mean p95 Relay Buffer occupancy rose from 696 to 710 bytes (+2.0%). Both costs meet the dense-crowd targets.

On the 300-Peer moving-relay check (seed 5), adding both switches to strict Focus increased pit deliveries from 96/116 to 104/116 and on-time deliveries from 71 to 73. WANT traffic fell from 18,010,617 to 3,787,066 bytes. Total sessions fell from 135,242 to 125,439, but sessions without Records barely changed (105,747 to 105,029). Bytes per delivery fell from 1,434,740 to 1,217,640. Pit p95 latency rose from 438 to 519 seconds. This single seed still missed 12 deliveries. Keep both switches experimental while evaluating mobile routing separately.

## Adaptive Focus for moving relays

The engine starts with strict Focus. After a 25-second discovery period measured from the first observed Peer, each newly tracked Peer opens a five-minute window of ranked Focus. A Peer rediscovered after stale expiry also counts. The window applies to the whole local neighbourhood. During it, healthy candidates with a shared subscription still come first, followed by healthy Peers with no completed outgoing session, then other eligible candidates. The existing per-Record fallback limit, Copy Tickets and hop limits still apply. The mode uses local advertisements only. Delayed discovery or scan losses can trigger a window even without physical movement.

The two time intervals are experimental choices. On seed 5 a 60-second window without first-contact priority reached 109/116 pit pairs at 831,268 bytes per delivery. The longer window and priority change were tested together, so this comparison cannot separate their effects.

From `android/`:

```sh
for mode in focus-strict focus-ranked focus-adaptive; do
  routing="member-sync,hop-reset,$mode,anchors,copy-tickets,compact-manifest,compact-want,coalesce-sync"
  for seed in 5 7; do
    ./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=300 -Pseed="$seed" -Pradio=dense -Pjson=all -Pout="build/pit/$mode" -Prouting="$routing"
  done
done
./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..5 -Pradio=dense -Pjson=all -Pout=build/static -Prouting=member-sync,hop-reset,focus-adaptive,anchors,copy-tickets,compact-manifest,compact-want,coalesce-sync
```

Full simulator, dense radio, 300 Peers. The strict seed 5 control reuses the WANT experiment. All six runs retained 100% in-group delivery and had zero incomplete paths.

| Seed | Focus | Pit pairs | Within five minutes | Pit p95 latency | Bytes per delivery |
| --- | --- | ---: | ---: | ---: | ---: |
| 5 | Strict | 104/116 | 73 | 519 s | 1,217,640 |
| 5 | Ranked | 113/116 | 86 | 427 s | 585,406 |
| 5 | Adaptive | 115/116 | 83 | 427 s | 620,747 |
| 7 | Strict | 106/130 | 104 | 255 s | 1,283,610 |
| 7 | Ranked | 120/130 | 120 | 212 s | 545,256 |
| 7 | Adaptive | 120/130 | 120 | 213 s | 632,099 |

On seed 7 ranked and adaptive missed the same ten pairs across six Records published between 826 and 899 seconds. All six reached walkers 294, 295, 296 and 299, none of whom completed another trip to the pit before the 1,200-second cutoff. The traces show a late contact gap. They do not establish that no other handoff was possible. These two difficult seeds are diagnostic, not a representative sweep. Adaptive remains off by default.

[Seed 5 comparison against strict Focus](simulation-reports/stands-to-pit-p300-s5-dense-adaptive-vs-strict.html). In the adaptive run the last Record was published at 888.194 seconds. It reached a walker at 896.916 seconds, but the first pit-side Peer stored it at 1,183.933 seconds. Subscriber 287 received it with 2.317 seconds left. Subscriber 286 missed it. All six walkers eventually carried that Record, so the remaining miss occurred despite successful pickup.

The five 1,000-Peer static runs reproduced the strict Focus trace hashes exactly, delivering 525/525 pairs at a mean 7,355 bytes per delivery. This is a regression check on seeds 1–5. The 20-seed strict result above does not establish adaptive performance on the other seeds.

### Walker coverage and contact timing

The original `stands-to-pit` scenario still uses random walker schedules. In
`stands-to-pit-staggered`, each walker leaves the stands once every 14 minutes
and starts the return trip seven minutes later. Six walkers give one outbound
departure every 140 seconds. The cycle is already running at time zero. Travel
at 1.4 m/s between random points in the two zones leaves the remaining time
for dwell. This changes starting phases, destinations and dwell together.

Judge routing changes on random `stands-to-pit`. Real attendees do not leave on
a timetable, so the staggered schedule is only a tool for isolating what happens
after a contact. Its delivery figures do not predict an event. Some Records in
the random runs have no radio path to the pit before the run ends, and routing
cannot fix that. At an event those Records need more people walking, or enough
Peers near the stands to relay across the gap. Change walker counts, Peer
positions or the gap only to match what we observe at events, never to make a
routing option pass.

Run from `android/`. Both scenario names also work with `fastSimRun`.

```sh
./gradlew -q :hawk-net:walkerCoverage
routing=member-sync,hop-reset,focus-adaptive,anchors,copy-tickets,compact-manifest,compact-want,coalesce-sync
for scenario in stands-to-pit stands-to-pit-staggered; do
  ./gradlew :hawk-net:simRun -Pscenario="$scenario" -Ppeers=300 -Pseeds=5..7 -Pradio=dense -Pjson=all -Pout="build/pit/$scenario" -Prouting="$routing"
done
```

**Radio reachability.** At each two-second position update the coverage task
shares every available Record instantly across each connected component and
retains copies between updates. It ignores scan loss, airtime, session limits,
routing decisions and eviction. The three-walker variant disables every other
walker while keeping all stationary Peers and publications fixed. Counts pool
Record–pit subscriber pairs across [seeds 1–20](simulation-reports/walker-coverage-p300.csv)
at 300 Peers with a 100 m gap. These are optimistic contact opportunities.

| Schedule | Active walkers | Within 5 min | By 20 min run end |
|---|---:|---:|---:|
| Random | 3 | 1,859 / 2,596 | 2,481 / 2,596 |
| Staggered | 3 | 2,568 / 2,596 | 2,596 / 2,596 |
| Random | 6 | 2,394 / 2,596 | 2,527 / 2,596 |
| Staggered | 6 | 2,596 / 2,596 | 2,596 / 2,596 |

**Full simulation.** Six walkers, dense radio, Adaptive Focus, no injected
faults. Seeds 5 and 7 had known delivery gaps. Seed 6 serves as a control.
For each seed the two runs matched on stationary coordinates, roles, Record
UUIDs, Channels, origins and publication times. Latency p95 covers delivered
pit pairs only. Bytes per delivered Record includes both zones.

| Seed | Schedule | Within 5 min | Delivered | Pit p95 | Bytes per delivery |
|---|---|---:|---:|---:|---:|
| 5 | Random | 83 | 115 / 116 | 427 s | 620,747 |
| 5 | Staggered | 116 | 116 / 116 | 174 s | 583,905 |
| 6 | Random | 128 | 128 / 128 | 269 s | 567,983 |
| 6 | Staggered | 128 | 128 / 128 | 188 s | 565,648 |
| 7 | Random | 120 | 120 / 130 | 213 s | 632,099 |
| 7 | Staggered | 127 | 130 / 130 | 199 s | 555,174 |

With random departures on seed 7 even instant forwarding reached only 122/130.
In the [staggered seed 7 trace](simulation-reports/stands-to-pit-staggered-p300-s7-dense.html),
all three late pairs came from Peer 111's Record published at 301.309 s.
Walkers 297 and 298 received it within five seconds. Walker 297 sent other
Records to pit Peers 246, 242 and 259 around 493–497 s, before the 601.309 s
deadline. The first pit copy of Peer 111's Record arrived 461.675 s after
publication via walker 299. The next section examines those contacts.
The three paired runs are too
small to estimate reliability across all seeds or under real walking delays.

### Record selection at a new contact

In the staggered seed 7 Adaptive Focus run, walker 297 accepted Peer 111's
Record at 304.430 s. Temporary logging in the sender's Focus history showed
that Peers 158, 156 and 103 consumed all three fallback slots by 305.982 s.
Pit Peers 246, 242 and 259 requested that Record about three minutes later.
All three requests reached the same full recipient list. Raising the Record's
priority in the send queue alone would still leave those requests ineligible.

The experimental `focus-reserved` mode uses Adaptive Focus's discovery window
and candidate ordering. During a ranked window a Peer without subscriptions
can use its first two non-progress slots for any eligible neighbour. For the
third distinct recipient it requires a first local advertisement later than
the local receipt time of that Record. An unknown discovery time cannot
qualify. Stale eviction followed by rediscovery can qualify a familiar Peer.
Both timestamps come from the holder's clock. No position, walker identity,
remote clock or additional wire data is needed.

Subscriber delivery, progress toward an Anchor, Spray, Copy Tickets and hop
limits keep their existing rules. A failed send releases its reservation.
The cap stays at three distinct fallback recipients per holder and Record.
The default routing mode is unchanged.

Reproduce the full runs from `android/` with 300 Peers, dense radio, no injected
faults and identical layouts and publications for each paired seed.

```sh
for scenario in stands-to-pit stands-to-pit-staggered; do
  for mode in focus-adaptive focus-reserved; do
    routing="member-sync,hop-reset,$mode,anchors,copy-tickets,compact-manifest,compact-want,coalesce-sync"
    ./gradlew :hawk-net:simRun -Pscenario="$scenario" -Ppeers=300 -Pseeds=5..7 -Pradio=dense -Pjson=all -Pout="build/selection/$scenario/$mode" -Prouting="$routing"
  done
done
```

Counts are pit subscriber–Record pairs within five minutes and by run end.
Cost is wire bytes per delivered Record across both zones.

| Schedule | Seed | Pairs | On time, adaptive → reserved | Delivered, adaptive → reserved | Pit p95 (s), adaptive → reserved | Cost, adaptive → reserved |
|---|---:|---:|---:|---:|---:|---:|
| Random | 5 | 116 | 83 → 85 | 115 → 116 | 427 → 419 | 620,747 → 628,227 |
| Random | 6 | 128 | 128 → 128 | 128 → 128 | 269 → 258 | 567,983 → 567,521 |
| Random | 7 | 130 | 120 → 120 | 120 → 120 | 213 → 213 | 632,099 → 631,238 |
| Staggered | 5 | 116 | 116 → 114 | 116 → 116 | 174 → 177 | 583,905 → 592,832 |
| Staggered | 6 | 128 | 128 → 128 | 128 → 128 | 188 → 188 | 565,648 → 560,897 |
| Staggered | 7 | 130 | 127 → 128 | 130 → 130 | 199 → 205 | 555,174 → 567,642 |

In the [seed 7 comparison](simulation-reports/stands-to-pit-staggered-p300-s7-dense-reserved-vs-adaptive.html),
walker 297 forwarded Peer 111's Record to Peer 243 at 488.841 s. All three
subscribers received it within 209 s of publication. A different Record from
Peer 64 arrived 28–30 s late at two subscribers. On staggered seed 5, Peer
168's Record reached the pit after 153 s but its two subscribers waited over
304 s. This leaves a distribution delay inside the pit.

Across these six selected runs, reserving on Relay Peers gained one on-time
pair (703 vs 702 of 748) and one eventual delivery (738 vs 737). The mean
of the six bytes-per-delivery values increased 0.65%. A preliminary variant
that reserved on every holder reached 701 pairs on time and 738 by run end,
with 2.69% higher mean cost than Adaptive Focus. Keep the reservation
experimental. The gain is small and the staggered runs together lost one
on-time pair. Test more seeds before adopting it.

### Distribution within the pit

Some Records crossed the gap promptly and then stalled among pit Peers. In the
six staggered runs above (Adaptive and reserved Focus, seeds 5 to 7), nine
Records took more than 15 s to go from their first pit copy to their last pit
subscriber. All nine entered the pit with five to seven hops already used in
the stands, and seven of them entered at hop 7. A relay holding a hop 7 copy can
only pass it straight to a subscriber. Any other Peer would store it at hop 8,
so it discards the Record on arrival. It then asks again at the next session.

Two experimental options address this. Neither changes the wire format.

- `contact-reset`: a relay sends a Record with a hop count of at most 3 to a
  Peer whose first local advertisement is later than the relay's receipt of that
  Record. This is the test `focus-reserved` uses, and both timestamps come from
  the sender's clock. TTL, Copy Tickets and the fallback limit still apply.
- `skip-last-hop`: a sender withholds a Record from a non-subscriber that would
  store it at the Envelope's `maxHops`. That Peer must reject it, so the only
  thing lost is the transfer.

`hop-limit-10`, `hop-limit-12` and `hop-limit-16` test the simpler alternative.
Reproduce from `android/`:

```sh
base=member-sync,hop-reset,focus-adaptive,anchors,copy-tickets,compact-manifest,compact-want,coalesce-sync
for extra in none contact-reset skip-last-hop contact-reset,skip-last-hop hop-limit-12; do
  for scenario in stands-to-pit-staggered stands-to-pit; do
    ./gradlew :hawk-net:simRun -Pscenario="$scenario" -Ppeers=300 -Pseeds=1..20 -Pradio=dense -Pjson=all -Pout="build/pit/$scenario/$extra" -Prouting="$base,$extra"
  done
  ./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseeds=1..20 -Pradio=dense -Pjson=all -Pout="build/crowd/$extra" -Prouting="$base,$extra"
done
```

**Random walkers.** This is the result that counts. In `stands-to-pit`, 300
Peers, dense radio, seeds 1 to 20, the pair reduced bytes per delivery by 4.5%
but did not improve timeliness. 2,248 of 2,596 pairs were on time against 2,250,
and 2,510 were delivered against 2,509. Six seeds got worse and seven got
better. Walker timing is the limit. Even instant forwarding reaches 2,394 on
time and 2,527 by run end.

**Staggered walkers, diagnostic only.** This schedule removes most of the wait
for a walker, which exposes the delay inside the pit.
`stands-to-pit-staggered`, 300 Peers, dense radio, seeds 1 to 20. "Slow
crossings" are Records that took more than 15 s from first pit copy to last pit
subscriber, out of 1,320. Every configuration delivered all 2,596 pit pairs by
run end. Bytes per delivery is the mean over seeds.

| Added to Adaptive Focus | On time | Slow crossings | Longest crossing | Bytes per delivery |
|---|---:|---:|---:|---:|
| Nothing | 2,588 | 55 | 152 s | 568,159 |
| `contact-reset` | 2,595 | 5 | 17 s | 552,050 (−2.8%) |
| `skip-last-hop` | 2,594 | 44 | 149 s | 550,701 (−3.1%) |
| Both | 2,596 | 12 | 19 s | 542,663 (−4.5%) |
| `hop-limit-10` | 2,594 | 6 | 24 s | 540,915 (−4.8%) |
| `hop-limit-12` | 2,596 | 0 | 15 s | 536,792 (−5.5%) |
| `hop-limit-16` | 2,596 | 4 | 16 s | 535,552 (−5.7%) |

**Static crowd.** A higher limit looks best above, but it costs too much here.
`dense-crowd-routing`, 1,000 Peers, dense radio. Every run delivered all pairs.

| Added to Adaptive Focus | Seeds | Bytes per delivery | Change on the same seeds |
|---|---|---:|---:|
| `hop-limit-10` | 1 to 5 | 9,032 | +22.8% |
| `hop-limit-12` | 1 to 5 | 9,837 | +33.7% |
| `contact-reset` | 1 to 5 | 7,355 | none, trace hashes identical |
| Both new options | 1 to 20 | 6,153 | −12.2% |

`contact-reset` does nothing in these crowds because no Peer appears after a
Record does. The saving there comes from `skip-last-hop`.

Against v1, the pair's bytes per delivery are 21% lower in the dense crowd
(6,153 vs 7,787) and 3% higher in random `stands-to-pit` (587 KB vs 568 KB). p95
Relay Buffer use is 2% higher (710 vs 696 bytes) and unchanged (211 KB). Both
scenarios are inside the +10% cost margins in #85.

In the [seed 7 comparison](simulation-reports/stands-to-pit-staggered-p300-s7-dense-contact-vs-adaptive.html),
Peer 111's Record reaches its three pit subscribers within 200 s of publication
instead of 470 s. Walker 297 now hands it into the pit at hop 3.

Prefer the pair to a higher limit. Known gaps: `contact-reset` treats a Peer that
expired and came back as new, so a lossy radio could trigger it without
movement. A Record can also travel more than eight hops in total. Relays keep one
copy per Record and drop it at TTL, which bounds the spread. The pair has not been
run with injected faults, or in `stands-to-pit` at 1,000 Peers.

## Propagation reports (#88)

`simReport` builds an offline HTML page from a run's metrics JSON. It has a propagation playback, a path view against a shortest path, and charts by hop distance and over time. It also has a compare mode for two runs of the same scenario, seed and Peer count. [simulation-metrics.md](simulation-metrics.md#propagation-report) describes the page.

Baseline reports for `main` routing are checked in under [`simulation-reports/`](simulation-reports/). Both were built at commit `1e1e046`. Later routing changes should be compared against these same runs:

| Report | Commands (from `android/`) |
|---|---|
| [`dense-crowd-routing-p1000-s1-dense.html`](simulation-reports/dense-crowd-routing-p1000-s1-dense.html) | `./gradlew :hawk-net:simRun -Pscenario=dense-crowd-routing -Ppeers=1000 -Pseed=1 -Pradio=dense -Pout=build/baselines/dense-crowd-routing-1000`<br>`./gradlew :hawk-net:simReport -Pin=build/baselines/dense-crowd-routing-1000/dense-crowd-routing-p1000-s1-dense.json` |
| [`stands-to-pit-p1000-s1-dense.html`](simulation-reports/stands-to-pit-p1000-s1-dense.html) | `./gradlew :hawk-net:simRun -Pscenario=stands-to-pit -Ppeers=1000 -Pseed=1 -Pradio=dense -Pout=build/baselines/stands-to-pit-1000`<br>`./gradlew :hawk-net:simReport -Pin=build/baselines/stands-to-pit-1000/stands-to-pit-p1000-s1-dense.json` |

To compare a routing change, run the same command on the branch, then pass the baseline JSON:

```sh
./gradlew :hawk-net:simReport -Pin=build/sim/<branch run>.json -Pbaseline=build/baselines/dense-crowd-routing-1000/dense-crowd-routing-p1000-s1-dense.json -Pout=build/sim/compare.html
```

The baseline JSON is in each checked-in report: the page embeds it as `<script id="run-a">`. You can also regenerate the JSON at commit `1e1e046` with the command above.
