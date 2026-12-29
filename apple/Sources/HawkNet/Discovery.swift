import Foundation

// All timestamps use system uptime. A missed scan response is indistinguishable from a UUID-only Peer.
struct Discovery {
  struct Candidate {
    var seen: Double, eligible: Double, rssi: Int, beacon: Beacon?
    var lastLocal: Bytes?, lastRemote: Bytes?, failures = 0
  }
  private(set) var peers: [UUID: Candidate] = [:]
  private var probes = [Double]()
  mutating func observe(_ id: UUID, beacon: Beacon?, rssi: Int, now: Double, jitter: Double) {
    if var p = peers[id] {
      p.seen = now
      p.rssi = rssi
      if let beacon {
        if p.beacon == nil && p.failures == 0 { p.eligible = now }
        p.beacon = beacon
      }
      peers[id] = p
    } else {
      if peers.count >= 512, let oldest = peers.min(by: { $0.value.seen < $1.value.seen }) {
        peers[oldest.key] = nil
      }
      peers[id] = Candidate(
        seen: now, eligible: beacon == nil ? now + jitter : now, rssi: rssi, beacon: beacon)
    }
  }
  mutating func prune(_ now: Double) {
    peers = peers.filter { now - $0.value.seen < 120 }
    probes.removeAll { now - $0 >= 60 }
  }
  mutating func select(_ local: Beacon, now: Double) -> UUID? {
    prune(now)
    let ready = peers.filter { _, p in
      guard p.eligible <= now, now - p.seen < 30 else { return false }
      guard let b = p.beacon else { return probes.count < 6 }
      return local.initiates(b) && b.state != local.state
        && (p.lastRemote != b.state || p.lastLocal != local.state)
    }
    let best = ready.max { a, b in
      if (a.value.beacon == nil) != (b.value.beacon == nil) { return a.value.beacon == nil }
      if a.value.beacon == nil && a.value.eligible != b.value.eligible {
        return a.value.eligible > b.value.eligible
      }
      return a.value.rssi < b.value.rssi
    }?.key
    if let id = best, peers[id]?.beacon == nil { probes.append(now) }
    return best
  }
  mutating func finish(_ id: UUID, success: Bool, local: Bytes, remote: Bytes?, now: Double) {
    guard var p = peers[id] else { return }
    if success {
      p.failures = 0
      p.lastLocal = local
      p.lastRemote = remote
      p.eligible = now + (p.beacon == nil ? 60 : 4)
    } else {
      p.failures = min(5, p.failures + 1)
      p.eligible = now + min(120, 10 * Double(1 << (p.failures - 1)))
    }
    peers[id] = p
  }
}
