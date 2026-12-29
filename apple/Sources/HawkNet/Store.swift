import CWire
import CryptoKit
import Foundation
import SQLite3

public struct Channel {
  let key: Bytes, id: Bytes
  public var channelID: String { id.hex }
  public init(key: Data) throws {
    try require(key.count == 32)
    self.key = Array(key)
    id = Array(hash(Array("hawknet-v1-channel-id:".utf8) + key).prefix(8))
  }
  public init(invite: URL) throws {
    guard invite.scheme == "hawknet", invite.host == "v1", invite.path == "/channel",
      let s = URLComponents(url: invite, resolvingAgainstBaseURL: false)?.queryItems?.first(where: {
        $0.name == "k"
      })?.value,
      let key = Data(
        base64Encoded: s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(
          of: "_", with: "/") + (s.count == 43 ? "=" : ""))
    else { throw HawkError.invalid }
    try self.init(key: key)
  }
  public init(passphrase: String) throws {
    let trimmed = passphrase.trimmingCharacters(in: .whitespacesAndNewlines)
    try require(trimmed.utf16.count >= 12 && Set(trimmed.filter { !$0.isWhitespace }).count >= 4)
    var k = Bytes(repeating: 0, count: 32)
    try require(hn_derive(Array(passphrase.utf8), passphrase.utf8.count, &k) == 0)
    try self.init(key: Data(k))
  }
}
public struct Record {
  public let uuid: String, type: String, origin: String, json: String
}
struct Envelope {
  let channel: Bytes, uuid: String, created: Int64, ttl: Int32, maxHops: UInt8, aad: Bytes,
    payload: Bytes
  var hops: UInt8
  let received: Int64
  var bytes: Bytes { aad + [hops] + be(Int32(payload.count)) + payload }
  var key: String { channel.hex + uuid }
  var wireSize: Int { aad.count + 5 + payload.count }
  init(_ b: Bytes, now: Int64) throws {
    var r = Reader(b)
    try require(try r.byte() == 1)
    _ = try r.byte()
    channel = try r.take(8)
    uuid = try r.text()
    created = try r.number(Int64.self)
    ttl = try r.number(Int32.self)
    maxHops = try r.byte()
    aad = Array(b.prefix(r.pos))
    hops = try r.byte()
    payload = try r.take(Int(r.number(Int32.self)))
    try require(r.end && ttl >= 0 && (28...33792).contains(payload.count))
    received = now
  }
  init(channel: Channel, peer: Bytes, type: String, json: String, now: Int64) throws {
    try require(
      !type.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && type.utf8.count <= 64
        && !type.contains("\n") && json.utf8.count <= 32768)
    let raw = sized(type) + sized(peer.hex) + json.utf8
    let zip = try raw.codec(gzip: false, encode: true, limit: 33792)
    let compressed = zip.count < raw.count
    var header: Bytes = [1, compressed ? 1 : 0]
    header += channel.id
    header += sized(UUID().uuidString.lowercased())
    header += be(now)
    header += be(Int32(7200))
    header += [8]
    let sealed = try AES.GCM.seal(
      Data(compressed ? zip : raw), using: SymmetricKey(data: channel.key),
      authenticating: Data(header))
    guard let data = sealed.combined else { throw HawkError.invalid }
    try self.init(header + [0] + be(Int32(data.count)) + data, now: now)
  }
  func open(_ ch: Channel) throws -> Record {
    let decrypted = try AES.GCM.open(
      AES.GCM.SealedBox(combined: Data(payload)), using: SymmetricKey(data: ch.key),
      authenticating: Data(aad))
    var raw = Array(decrypted)
    if aad[1] & 1 != 0 { raw = try raw.codec(gzip: false, encode: false, limit: 32866) }
    var r = Reader(raw)
    let type = try r.text()
    let origin = try r.text(max: 32)
    guard !type.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, raw.count - r.pos <= 32768,
      let json = String(bytes: raw.dropFirst(r.pos), encoding: .utf8)
    else { throw HawkError.invalid }
    return Record(uuid: uuid, type: type, origin: origin, json: json)
  }
  func expired(_ now: Int64) -> Bool {
    created > now + 300000 || created <= now - Int64(min(ttl, 7200)) * 1000
      || received <= now - 7_200_000
  }
}

// Only encrypted Envelopes and a random Peer ID reach disk. The host supplies subscriptions on open.
final class Database {
  private var db: OpaquePointer?
  init(_ url: URL?) throws {
    guard sqlite3_open(url?.path ?? ":memory:", &db) == SQLITE_OK else { throw HawkError.storage }
    try run(
      "CREATE TABLE IF NOT EXISTS mesh (id TEXT PRIMARY KEY, body BLOB, received INTEGER, member INTEGER)"
    )
  }
  deinit { sqlite3_close(db) }
  func run(
    _ sql: String, id: String? = nil, bytes: Bytes = [], time: Int64 = 0, member: Bool = false,
    read: ((Bytes, Int64, Bool) throws -> Void)? = nil
  ) throws {
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else { throw HawkError.storage }
    defer { sqlite3_finalize(stmt) }
    let copy = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    if let id {
      sqlite3_bind_text(stmt, 1, id, -1, copy)
      if !bytes.isEmpty {
        _ = bytes.withUnsafeBytes {
          sqlite3_bind_blob(stmt, 2, $0.baseAddress, Int32(bytes.count), copy)
        }
        sqlite3_bind_int64(stmt, 3, time)
        sqlite3_bind_int(stmt, 4, member ? 1 : 0)
      }
    }
    while true {
      switch sqlite3_step(stmt) {
      case SQLITE_DONE: return
      case SQLITE_ROW:
        let n = Int(sqlite3_column_bytes(stmt, 0))
        guard let p = sqlite3_column_blob(stmt, 0) else { throw HawkError.storage }
        try read?(
          Array(UnsafeRawBufferPointer(start: p, count: n)), sqlite3_column_int64(stmt, 1),
          sqlite3_column_int(stmt, 2) != 0)
      default: throw HawkError.storage
      }
    }
  }
}
final class Store {
  let db: Database
  private(set) var id = Bytes(), items: [String: Envelope] = [:], channels: [Bytes: Channel] = [:]
  private var cached: Beacon?
  var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
  var beacon: Beacon {
    if let cached { return cached }
    let b = Beacon(id: id, state: digest(items.values.map(\.uuid)))
    cached = b
    return b
  }
  init(url: URL? = nil, channels: [Channel] = []) throws {
    db = try Database(url)
    for c in channels { self.channels[c.id] = c }
    var promote = [Envelope]()
    var invalid = [String]()
    try db.run("SELECT body,received,member FROM mesh") { b, t, member in
      if b.count == 4 {
        self.id = b
        return
      }
      let e = try Envelope(b, now: t)
      if let c = self.channels[e.channel] {
        if (try? e.open(c)) == nil {
          invalid.append(e.key)
          return
        }
        if !member { promote.append(e) }
      } else if member {
        return
      }  // Never demote a persisted subscription when a key is unavailable.
      self.items[e.key] = e
    }
    if id.isEmpty {
      id = be(UInt32.random(in: 0...UInt32.max))
      try db.run("INSERT INTO mesh VALUES(?,?,?,?)", id: "peer", bytes: id)
    }
    for k in invalid { try remove(k) }
    for e in promote { try save(e) }
    try purge()
  }
  func purge() throws {
    let t = now
    for e in items.values where channels[e.channel] == nil && e.expired(t) { try remove(e.key) }
  }
  private func remove(_ key: String) throws {
    try db.run("DELETE FROM mesh WHERE id=? AND member=0", id: key)
    items[key] = nil
    cached = nil
  }
  private func save(_ e: Envelope) throws {
    let member = channels[e.channel] != nil
    try db.run(
      "INSERT INTO mesh VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE SET body=excluded.body,received=excluded.received,member=excluded.member WHERE mesh.member=0",
      id: e.key, bytes: e.bytes, time: e.received, member: member)
    items[e.key] = e
    cached = nil
  }
  func publish(_ c: Channel, type: String, json: String) throws {
    try require(channels[c.id] != nil)
    try save(Envelope(channel: c, peer: id, type: type, json: json, now: now))
  }
  func receive(_ incoming: Envelope) throws {
    var e = incoming
    guard items[e.key] == nil, e.hops < min(8, e.maxHops) else { return }
    if let c = channels[e.channel] {
      guard (try? e.open(c)) != nil else { return }
    } else {
      guard e.hops <= 2, !e.expired(now) else { return }
      let foreign = items.values.filter { channels[$0.channel] == nil }.sorted {
        ($0.received, $0.created, $0.uuid) < ($1.received, $1.created, $1.uuid)
      }
      for cap in [524288, 4_194_304] {
        let group = foreign.filter {
          items[$0.key] != nil && (cap == 4_194_304 || $0.channel == e.channel)
        }
        var size = group.reduce(e.wireSize) { $0 + $1.wireSize }
        for old in group where size > cap {
          try remove(old.key)
          size -= old.wireSize
        }
      }
    }
    e.hops += 1
    try save(e)
  }
}
