import Foundation
import XCTest

@testable import HawkNet

private func unhex(_ s: String) -> Bytes {
  let b = Array(s)
  return stride(from: 0, to: b.count, by: 2).map { UInt8(String(b[$0..<$0 + 2]), radix: 16)! }
}
final class PeerTests: XCTestCase {
  func testDiscoveryBudget() throws {
    var d = Discovery()
    let local = Beacon(id: [0, 0, 0, 1], state: digest([]))
    let android = Beacon(id: [0, 0, 0, 2], state: digest(["report"]), flags: 1)
    let peers = (0..<20).map { _ in UUID() }
    for id in peers { d.observe(id, beacon: nil, rssi: -42, now: 0, jitter: 2) }
    XCTAssertNil(d.select(local, now: 1))
    let tablet = UUID()
    d.observe(tablet, beacon: android, rssi: -70, now: 2, jitter: 0)
    XCTAssertEqual(d.select(local, now: 2), tablet)
    d.finish(tablet, success: true, local: local.state, remote: android.state, now: 2)
    var read = Set<UUID>()
    for _ in 0..<6 {
      let id = try XCTUnwrap(d.select(local, now: 2))
      XCTAssertTrue(read.insert(id).inserted)
      d.finish(id, success: true, local: local.state, remote: nil, now: 2)
    }
    XCTAssertNil(d.select(local, now: 10))
    for id in peers { d.observe(id, beacon: nil, rssi: -42, now: 61, jitter: 2) }
    XCTAssertNil(d.select(local, now: 61))
    XCTAssertFalse(read.contains(try XCTUnwrap(d.select(local, now: 62))))
  }
  func testVectors() throws {
    func cases(_ name: String) throws -> [[String: Any]] {
      let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent()
      let data = try Data(
        contentsOf: root.appendingPathComponent("conformance/vectors/\(name).json"))
      return (try JSONSerialization.jsonObject(with: data) as! [String: Any])["cases"]
        as! [[String: Any]]
    }
    for c in try cases("service-data") {
      let b = try XCTUnwrap(Beacon(unhex(c["serviceData"] as! String)))
      XCTAssertEqual(b.id.hex, c["peerId"] as! String)
      XCTAssertEqual(b.state.hex, c["stateDigest"] as! String)
      XCTAssertEqual(Int(b.flags), c["flags"] as! Int)
      XCTAssertEqual(b.bytes.hex, c["serviceData"] as! String)
    }
    for name in ["initiator", "tiebreak"] {
      for c in try cases(name) {
        let a = Beacon(
          id: unhex(c["peerA"] as! String), state: [], flags: UInt8(c["flagsA"] as? Int ?? 1))
        let b = Beacon(
          id: unhex(c["peerB"] as! String), state: [], flags: UInt8(c["flagsB"] as? Int ?? 1))
        XCTAssertEqual(a.initiates(b), c["initiator"] as? String == a.id.hex)
        XCTAssertEqual(b.initiates(a), c["initiator"] as? String == b.id.hex)
      }
    }
    for c in try cases("bucket-index") {
      XCTAssertEqual(bucket(c["uuid"] as! String), c["bucket"] as! Int)
    }
    for c in try cases("channel-digest") {
      let ids = c["uuids"] as! [String]
      XCTAssertEqual(digest(ids, 8).hex, c["channelDigest"] as! String)
      XCTAssertEqual(buckets(ids).map(\.hex), c["bucketHashes"] as! [String])
    }
    for c in try cases("state-digest") {
      XCTAssertEqual(digest(c["uuids"] as! [String]).hex, c["stateDigest"] as! String)
    }
    for c in try cases("passphrase-kdf") {
      let channel = try Channel(passphrase: c["passphrase"] as! String)
      XCTAssertEqual(channel.key.hex, c["keyHex"] as! String)
      XCTAssertEqual(channel.channelID, c["channelIdHex"] as! String)
    }
    for c in try cases("record-message") {
      let raw = unhex(c["envelope"] as! String)
      XCTAssertEqual(try Envelope(raw, now: 0).bytes, raw)
      let frames = try Message(kind: .record, raw: raw).frames(
        UInt16(c["transferId"] as! Int), capacity: (c["mtu"] as! Int) - 3)
      XCTAssertEqual(frames.map(\.hex), c["frames"] as! [String])
      var a = Reassembler()
      XCTAssertEqual(frames.reversed().compactMap { a.accept($0) }.first?.raw, raw)
    }
  }
  private func sync(_ a: Store, _ b: Store) throws {
    let c = try Session(store: a, client: true, capacity: 20)
    let s = try Session(store: b, client: false, capacity: 182)
    for _ in 0..<50000 {
      if let f = try c.next() { try s.receive(f) }
      if let f = try s.next() { try c.receive(f) }
      if c.complete && s.complete { return }
    }
    XCTFail("stalled")
  }
  func testRelayAndPersistence() throws {
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: url) }
    let ch = try Channel(key: Data(repeating: 1, count: 32))
    let a = try Store(channels: [ch])
    let b = try Store(channels: [ch])
    for i in 0..<40 { try a.publish(ch, type: "match_report", json: "{\"match\":\(i)}") }
    do {
      let relay = try Store(url: url)
      try sync(a, relay)
      XCTAssertEqual(relay.items.count, 40)
    }
    let relay = try Store(url: url)
    try sync(b, relay)
    XCTAssertEqual(b.items.count, 40)
    try b.publish(ch, type: "match_report", json: String(repeating: "a", count: 32000))
    try a.publish(ch, type: "match_report", json: "{}")
    try sync(a, b)
    XCTAssertEqual(a.items.count, 42)
    XCTAssertEqual(a.beacon.state, b.beacon.state)
    XCTAssertEqual(try Store(url: url, channels: [ch]).items.count, 40)
  }
  func testRejectInvalid() throws {
    let ch = try Channel(key: Data(repeating: 2, count: 32))
    let s = try Store(channels: [ch])
    let e = try Envelope(channel: ch, peer: s.id, type: "a", json: "{}", now: s.now)
    var b = e.bytes
    b[b.count - 1] ^= 1
    try s.receive(Envelope(b, now: s.now))
    var exhausted = e
    exhausted.hops = 8
    try s.receive(exhausted)
    XCTAssertTrue(s.items.isEmpty)
    var a = Reassembler()
    let zip = try Bytes(repeating: 0, count: 135169).codec(gzip: true, encode: true, limit: 1000)
    XCTAssertThrowsError(try zip.codec(gzip: true, encode: false, limit: 135168))
    XCTAssertNil(a.accept([1, 3, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1]))
    XCTAssertNil(Beacon([1]))
  }
  #if os(macOS)
    // The JVM test launches this single test with a pipe in each direction in place of BLE.
    func testAndroidPipe() throws {
      guard ProcessInfo.processInfo.environment["HAWKNET_PIPE"] == "1" else {
        throw XCTSkip("Run make apple-interop")
      }
      let ch = try Channel(key: Data(repeating: 0, count: 32))
      let store = try Store(channels: [ch])
      for i in 0..<35 { try store.publish(ch, type: "match_report", json: "{\"swift\":\(i)}") }
      let client = try Session(store: store, client: true, capacity: 182)
      while !client.complete {
        while let frame = try client.next() {
          FileHandle.standardOutput.write(Data(("FRAME " + frame.hex + "\n").utf8))
        }
        if client.complete { break }
        guard let line = readLine() else { throw HawkError.invalid }
        try client.receive(unhex(line))
      }
      XCTAssertEqual(store.items.count, 70)
      XCTAssertTrue(
        try store.items.values.map { try $0.open(ch).json }.contains("{\"android\":34}"))
    }
  #endif
}
