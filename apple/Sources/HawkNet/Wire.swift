import CWire
import CryptoKit
import Foundation

public enum HawkError: Error { case invalid, storage, limit }
typealias Bytes = [UInt8]
func require(_ ok: Bool) throws { if !ok { throw HawkError.invalid } }
func be<T: FixedWidthInteger>(_ n: T) -> Bytes { withUnsafeBytes(of: n.bigEndian) { Array($0) } }
func hash(_ input: Bytes) -> Bytes { Array(SHA256.hash(data: Data(input))) }
func digest(_ ids: [String], _ size: Int = 7) -> Bytes {
  let ordered = Set(ids).sorted { $0.utf8.lexicographicallyPrecedes($1.utf8) }
  return Array(hash(Array(ordered.joined(separator: "\n").utf8)).prefix(size))
}
func bucket(_ id: String) -> Int { Int(hash(Array(id.utf8))[0] >> 4) }
func buckets(_ ids: [String]) -> [Bytes] {
  let groups = Dictionary(grouping: ids, by: bucket)
  return (0..<16).map { digest(groups[$0] ?? [], 4) }
}
func sized(_ s: String) -> Bytes { [UInt8(s.utf8.count)] + s.utf8 }
extension Array where Element == UInt8 {
  var hex: String { map { String(format: "%02x", $0) }.joined() }
  func codec(gzip: Bool, encode: Bool, limit: Int) throws -> Bytes {
    var out = Bytes(repeating: 0, count: limit + 1)
    let n = hn_codec(self, count, &out, limit + 1, gzip ? 1 : 0, encode ? 1 : 0)
    try require(n >= 0 && n <= limit)
    return Array(out.prefix(Int(n)))
  }
}
struct Reader {
  let bytes: Bytes
  var pos = 0
  init(_ b: Bytes) { bytes = b }
  var end: Bool { pos == bytes.count }
  mutating func take(_ n: Int) throws -> Bytes {
    try require(n >= 0 && n <= bytes.count - pos)
    defer { pos += n }
    return Array(bytes[pos..<pos + n])
  }
  mutating func number<T: FixedWidthInteger>(_ type: T.Type) throws -> T {
    try take(MemoryLayout<T>.size).reduce(0) { ($0 << 8) | T(truncatingIfNeeded: $1) }
  }
  mutating func byte() throws -> UInt8 { try number(UInt8.self) }
  mutating func text(max: Int = 64) throws -> String {
    let n = Int(try byte())
    try require((1...max).contains(n))
    guard let s = String(bytes: try take(n), encoding: .utf8), !s.contains("\n") else {
      throw HawkError.invalid
    }
    return s
  }
}
struct Beacon: Equatable {
  let id: Bytes, state: Bytes
  let flags: UInt8
  init(id: Bytes, state: Bytes, flags: UInt8 = 5) {
    self.id = id
    self.state = state
    self.flags = flags
  }
  init?(_ b: Bytes) {
    guard b.count >= 12, b[0] >> 4 == 1 else { return nil }
    self.init(id: Array(b[1..<5]), state: Array(b[5..<12]), flags: b[0] & 15)
  }
  var bytes: Bytes { [16 | flags] + id + state }
  func initiates(_ other: Beacon) -> Bool {
    guard id != other.id else { return false }
    if (flags ^ other.flags) & 4 != 0 { return flags & 4 != 0 }
    let lower = id.lexicographicallyPrecedes(other.id)
    return (hash(lower ? id + other.id : other.id + id)[0] & 1 == 0) == lower
  }
}
enum Kind: UInt8 {
  case manifest = 1
  case want, record, done, request, reply
}
struct Message {
  let kind: Kind, raw: Bytes
  func frames(_ transfer: UInt16, capacity: Int) throws -> [Bytes] {
    let chunk = min(512, capacity) - 8
    try require(chunk >= 12 && raw.count <= 135168)
    var body = Bytes()
    if kind != .done {
      body = be(hn_crc(raw, raw.count))
      body += kind == .record ? raw : try raw.codec(gzip: true, encode: true, limit: 136188)
    }
    let n = max(1, (body.count + chunk - 1) / chunk)
    try require(n <= 11350)
    return (0..<n).map { i in
      var f: Bytes = [1, kind.rawValue]
      f += be(transfer)
      f += be(UInt16(i))
      f += be(UInt16(n))
      f += body[i * chunk..<min((i + 1) * chunk, body.count)]
      return f
    }
  }
}
struct Reassembler {
  private struct Partial {
    let count: Int
    var size = 0
    var pieces: [Int: Bytes] = [:]
  }
  private var parts: [Int: Partial] = [:], order: [Int] = []
  private mutating func drop(_ key: Int) {
    parts[key] = nil
    order.removeAll { $0 == key }
  }
  mutating func accept(_ f: Bytes) -> Message? {
    guard (8...512).contains(f.count), f[0] == 1, let kind = Kind(rawValue: f[1]) else {
      return nil
    }
    func pair(_ i: Int) -> Int { Int(f[i]) * 256 + Int(f[i + 1]) }
    let key = Int(f[1]) * 65536 + pair(2)
    let i = pair(4)
    let n = pair(6)
    guard n > 0, n <= 11350, i < n else { return nil }
    if kind == .done { return n == 1 && f.count == 8 ? Message(kind: .done, raw: []) : nil }
    if parts[key] == nil {
      if order.count == 8 { drop(order[0]) }
      order.append(key)
      parts[key] = Partial(count: n)
    }
    guard parts[key]?.count == n else {
      drop(key)
      return nil
    }
    guard parts[key]?.pieces[i] == nil else { return nil }
    parts[key]!.size += f.count - 8
    guard parts[key]!.size <= 136192 else {
      drop(key)
      return nil
    }
    parts[key]!.pieces[i] = Array(f.dropFirst(8))
    guard parts[key]!.pieces.count == n else { return nil }
    let p = parts[key]!
    drop(key)
    var r = Reader((0..<n).flatMap { p.pieces[$0]! })
    guard let crc = try? r.number(UInt32.self) else { return nil }
    let payload = Array(r.bytes.dropFirst(4))
    guard
      let raw = kind == .record
        ? payload : try? payload.codec(gzip: true, encode: false, limit: 135168),
      hn_crc(raw, raw.count) == crc
    else { return nil }
    return Message(kind: kind, raw: raw)
  }
}
