# Simulator runner, invariants and metrics

The Layer 1 Mesh simulator (`android/hawk-net/src/test/java/org/frc2713/hawknet/sim/`) runs real `MeshEngine` code for many Peers on one virtual clock. This page covers how to run a named scenario, which invariants fail a run, and the JSON metrics each run writes. [simulation.md](simulation.md) covers when to use the simulator and the baseline numbers.

## Running a scenario

Run from `android/` with JDK 21 (and `ANDROID_HOME` set if there is no `local.properties`):

```sh
# One run
./gradlew :hawk-net:simRun -Pscenario=fully-connected -Ppeers=100 -Pseed=1

# Seed sweep (inclusive range)
./gradlew :hawk-net:simRun -Pscenario=fully-connected -Pseeds=1..100

# Same scenario on the dense radio, with its default seeded faults
./gradlew :hawk-net:simRun -Pscenario=static-stand -Pseed=1 -Pradio=dense -Pfaults=true
```

| Property | Meaning |
|---|---|
| `scenario` | Registered scenario name (required). An unknown name prints the registered ones. |
| `peers` | Peer count. Defaults to the scenario's default. |
| `seed` / `seeds` | Run seed, or an inclusive range `A..B` for a sweep. One of them is required. |
| `durationMs` | Virtual duration in ms. Defaults to the scenario's default. |
| `radio` | `ideal` (default: lossless, zero latency) or `dense` (`DenseRadioModel` with the uncalibrated `DenseRadioParams` defaults). |
| `faults` | `true` runs the scenario's default seeded fault schedule. Default `false`. |
| `out` | Directory for metrics JSON. Default `android/hawk-net/build/sim`. |

`simRun` is a separate `JavaExec` task, so `testDebugUnitTest` never runs it. The process exits with 0 when every run passed, 1 when any run failed, and 2 on bad arguments.

A single run prints one `PASS` or `FAIL` line, plus a `scenario:` line with the scenario's own scalar results, and writes `<scenario>-p<peers>-s<seed>-<radio>[-faults].json`. A failing run also prints each violation, the seed, the commit and the exact replay command:

```
FAIL scenario=... peers=4 seed=99 durationMs=60000 radio=ideal faults=false wallMs=88 trace=...
  [bounded-convergence] at 60000ms: not converged by end of run at 60000ms (quiet from 10000ms, bound 30000ms)
  seed: 99
  commit: <sha>
  replay: cd android && ./gradlew :hawk-net:simRun -Pscenario=... -Ppeers=4 -Pseed=99 -PdurationMs=60000 -Pradio=ideal -Pfaults=false
```

The same seed at the same commit replays the same event trace, so the replay reproduces the failure. A sweep prints a line per seed, writes JSON only for failing seeds, and ends with `SWEEP PASS|FAIL: n/m seeds passed` plus a replay command for each failing seed.

## Scenarios

Scenarios are registered by name in `SimScenarios` (`SimScenarios.kt`). A `SimScenarioSpec` has a name, a description of what it stresses and checks, a default Peer count and virtual duration, a default seeded fault schedule, and a `build` function. `build` takes `SimRunParams` (seed, Peers, duration, radio, faults on or off) and the fault schedule, and returns a `RunnableSimScenario`: the scenario plus the invariants its runs must hold. All randomness must come from the seed.

| Name | What it does |
|---|---|
| `fully-connected` | Full mesh. Every Peer joins one Channel, and 10% of Peers (at least 1, at most 20) each publish 2 Records in the first 10 s. Checks every standard invariant. Default: 50 Peers, 3 virtual minutes. Default faults: 5% frame loss, 5% reordering and mid-session disconnects for the first 30 s. |
| `static-stand`, `many-publishers`, `relay-buffer-pressure`, `late-joiner`, `sparse-bridge`, `dense-crowd-routing` | The venue scenarios in `VenueScenarios.kt`. `SimScenarios.init` registers one per `VenueScenario` entry, so a new entry registers itself. Each checks the invariants from `VenueScenario.invariants`: the standard set, with bounded convergence measured from the later of its last publish and the end of its faults. `dense-crowd-routing` leaves out bounded convergence, because whether focus routing converges there is what it measures; its `focusRouting` result says `converged` or `not converged` with the delivery count. Default sizes are the small-N unit-test sizes, so pass `-Ppeers` for large-N runs. Each entry's KDoc lists its default faults, for example `sparse-bridge` partitions cluster A from the corridor from 35 s to 75 s. |

To add a scenario that is not a venue scenario, add a `register(...)` line in `SimScenarios.init`. `RunnableSimScenario` accepts a `MeshSimScenario`, a `VenueScenario` with its `VenueScenarioParams`, or any `runWith(probes)` function that runs the scenario with those probes attached and returns a `SimScenarioOutcome` (trace hash and scenario metrics). A default fault schedule must stop: `SimFaultSchedule.endMs` is when its last fault can still be active, and bounded convergence counts from there.

## Invariants

Invariants live in `StandardInvariants` (`StandardInvariants.kt`). Each one is a reusable `SimInvariant` object that you can attach to any scenario through `MeshSimScenario.probes` or `RunnableSimScenario.invariants`. Any violation fails the run. Invariants hold state for one run, so create new instances for each run. `StandardInvariants.all(relayConfig, faults)` returns one of each, with bounded convergence measured from `faults.endMs`. If a fault never stops (an open-ended window), there is no point to measure from, so `all` leaves bounded convergence out and `BoundedConvergence.after(faults)` throws.

| Name | Fails when | Observed through |
|---|---|---|
| `bounded-convergence` | The workload's convergence check (`SimWorkloadPlan.isConverged`, sampled every sample interval) does not hold within `boundMs` (default 120 s) after the later of `faultsEndMs` (the fault schedule's `endMs`, 0 without faults) and the workload's last publish (`SimWorkloadPlan.quietAfterMs`), or the run ends first. | Sampled `MeshEngine.localDigestHex` via the workload plan |
| `no-subscribed-eviction` | A subscribed (non-Relay-Buffer) Record leaves a store for any reason other than leaving or clearing its Channel (`deleteByChannel`) or a full wipe (`deleteAll`). | Store tap |
| `hop-and-ttl-limits` | A Record is sent with `hopCount >= min(Envelope maxHops, relay maxHops)`, or a Peer that is not a Channel member sends a foreign Record after `min(ttlSec, foreignTtlSec)` from creation. The Relay Buffer `receivedAt` hold limit is not visible on the wire, so this check does not cover it. | Wire frames (`SimEvent.FrameSent`), reassembled |
| `no-reconnect-loop` | The same pair of Peers opens `maxSessions` (default 8) Sync Sessions within `windowMs` (default 60 s) while neither State Digest changes between them. Production backoff allows at most 5 attempts in 60 s on a failing link, so this check catches sessions that bypass the backoff or the "already synced this digest" latch, not ordinary retries. | `SimEvent.Connected` and `MeshEngine.localDigestHex` |
| `record-integrity` | At the end of the run, for any Peer and any joined Channel: a UUID appears twice in `observeRawEnvelopes` or `observeRecords`, or a stored Envelope does not decrypt (it is in the raw list but missing from the decrypted list). | `MeshEngine` observe APIs |

`StandardInvariantsTest` shows that each check fires when the invariant is broken on purpose and stays quiet on a healthy run.

## Metrics JSON (schema version 1)

`SimMetrics` collects the metrics from outside the engine. It uses three sources:

- **Simulator events:** connections, frames and advertisements.
- **Store tap:** a decorator around each Peer's injected store that reports every Record stored or removed.
- **Per-sample engine reads:** `MeshEngine.stats`, `joinedChannels` and the workload's convergence check.

All times are virtual ms since the run started, unless a field says otherwise. Percentile objects have the shape `{p50, p90, p99, max, mean}` and use nearest-rank percentiles. Every value in them is `null` when there are no samples. Doubles are rounded to 6 significant digits.

```jsonc
{
  "schemaVersion": 1,
  "run": {
    "scenario": "fully-connected", "peers": 100, "seed": 1, "durationMs": 180000,
    "radio": "ideal", "faults": false,
    "commit": "<git sha or null>", "wallMs": 4200, "passed": true,
    "violations": { "<invariant name>": 0 },      // violation count per attached invariant
    "replay": "cd android && ./gradlew :hawk-net:simRun ...",
    "virtualMs": 180000, "eventCount": 123456, "traceHash": "<sha-256 of the ordered event trace>"
  },
  "delivery": {
    "deliveryRatio": 1.0,                          // all Channels; null if nothing was expected
    "channels": [{
      "channelIdHex": "...", "records": 20,        // Records published in this Channel
      "members": 100,                              // Peers that are members at the end of the run
      "expectedDeliveries": 1980,                  // sum over Records of (members excluding the origin)
      "deliveries": 1980,                          // (member, Record) pairs held as subscribed at the end
      "deliveryRatio": 1.0
    }]
  },
  "latency": {
    "arrivals": 1980,                              // subscribed Record arrivals (not origins)
    "propagationMs": { "p50": 0, ... },            // receivedAt - createdAt (both on the virtual clock)
    "hops": { "p50": 1, ... },                     // stored hop count at arrival (1 = direct from origin)
    "hopHistogram": { "1": 900, "2": 1080 }
  },
  "convergence": {
    "convergedAtMs": 12000,                        // first sample where the workload counts as converged; null if never
    "convergedAtEnd": true
  },
  "syncSessions": {
    "connectAttempts": 0, "connectFailures": 0,    // GATT connects started by clients / connects that failed (any reason)
    "sessions": 0,                                 // connections that opened
    "completed": 0,                                // closed after both sides sent SYNC_DONE
    "incomplete": 0,                               // closed without both SYNC_DONE frames
    "openAtEnd": 0,
    "durationMs": { ... },                         // open to first close, per closed session
    "sessionsPerPeer": { ... },                    // initiated + accepted, across Peers
    "failuresPerPeer": { ... },                    // connect failures (as client) + incomplete sessions
    "perPeer": {                                   // arrays indexed by Peer index
      "initiated": [], "accepted": [], "completed": [], "connectFailures": [], "incomplete": []
    }
  },
  "wire": {
    "totalBytes": 0,                               // sum of HawkNet frame bytes (8-byte header included)
    "byFrameType": { "MANIFEST": { "frames": 0, "bytes": 0 }, "WANT": {}, "RECORD": {}, "SYNC_DONE": {},
                     "BUCKET_REQ": {}, "BUCKET_UUIDS": {} },
    "bytesPerDeliveredRecord": 0,                  // totalBytes / delivery.deliveries; null if no deliveries
    "estimatedGattAirtimeMs": 0,                   // see below
    "advertisementsDelivered": 0, "advertisementsLost": 0
  },
  "radioLimits": {                                // refusals by the radio model's limits (0 on the ideal radio)
    "connectCapDenials": 0,                        // connects refused because client or server was at the connection cap
                                                   //   (also counted in syncSessions.connectFailures)
    "scanStartDenials": 0                          // scan starts (scan-mode switches) refused by the scan-start rate limit
  },
  "relayBuffer": {
    "stored": 0,                                   // Records stored into any Relay Buffer
    "evictions": 0,                                // Relay Buffer rows deleted before TTL expiry (quota eviction)
    "expirations": 0,                              // Relay Buffer rows deleted after TTL expiry
    "maxTotalRecords": 0, "maxTotalBytes": 0,      // peak sum across Peers (from MeshEngine.stats samples)
    "maxPeerRecords": 0,                           // peak on any single Peer
    "timeline": { "atMs": [], "records": [], "bytes": [], "maxPeerRecords": [] }  // up to 60 samples
  },
  "scenarioMetrics": {                             // the scenario's own results; {} for fully-connected
    "peerCount": 24, "deliveryRatio": 1.0, "convergedAtMs": 60000, "subscribedRecordRemovals": 0,
    "...": "the metrics keys listed on the VenueScenario entry",
    "faultTimeline": ["35000 partition [0, 1, 2]", "75000 heal [0, 1, 2]"]
  }
}
```

The schema covers only the frame types that appear in a run. Unknown types are keyed `0xNN`.

**Estimated airtime** is a comparison figure, not an absolute one. Each HawkNet frame is treated as one ATT write or notification on the LE 1M PHY with Data Length Extension. The frame plus 7 bytes of L2CAP/ATT header is split into LL PDUs of at most 251 bytes. Each PDU costs 10 bytes of LL overhead at 8 µs per byte, plus 380 µs of inter-frame spacing and empty acknowledgement. The estimate ignores retransmissions, connection-event scheduling and advertising airtime.

Bump `schemaVersion` when a field changes meaning or is removed. Adding fields does not need a bump.
