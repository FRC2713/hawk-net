import Foundation

private struct Entry {
  let channel: Bytes, member: Bool, gradient: Bool, state: Bytes, hashes: [Bytes]
  var ids: [String]
  init(channel: Bytes, member: Bool, ids: [String]) {
    self.channel = channel
    self.member = member
    gradient = member
    self.ids = ids
    state = digest(ids, 8)
    hashes = ids.count > 32 ? buckets(ids) : []
  }
  init(_ r: inout Reader) throws {
    channel = try r.take(8)
    let flags = try r.byte()
    let hops = try r.byte()
    let score = try r.byte()
    member = flags & 1 != 0
    gradient = member || score > 0 || hops < 8
    state = try r.take(8)
    if flags & 2 != 0 {
      hashes = try (0..<16).map { _ in try r.take(4) }
      ids = []
    } else {
      hashes = []
      ids = try r.ids()
    }
  }
  var bytes: Bytes {
    var b = channel
    let flags: UInt8 = (member ? 1 : 0) | (hashes.isEmpty ? 0 : 2)
    b += [flags, member ? 0 : 255, member ? 255 : 0]
    b += state
    b += hashes.isEmpty ? encodeIDs(ids) : hashes.flatMap { $0 }
    return b
  }
  func mask(comparedTo local: Entry?) -> UInt16 {
    guard !hashes.isEmpty, state != local?.state else { return 0 }
    guard let local, !local.ids.isEmpty else { return .max }
    let other = local.hashes.isEmpty ? buckets(local.ids) : local.hashes
    var mask: UInt16 = 0
    for i in 0..<16 where other[i] != hashes[i] { mask |= 1 << i }
    return mask == 0 ? .max : mask
  }
}
extension Reader {
  fileprivate mutating func ids() throws -> [String] {
    let n = Int(try number(UInt32.self))
    try require(n <= (bytes.count - pos) / 2)
    return try (0..<n).map { _ in try text() }
  }
}
private func encodeIDs(_ ids: [String]) -> Bytes { be(UInt32(ids.count)) + ids.flatMap(sized) }

final class Session {
  private let store: Store, client: Bool, capacity: Int
  private let local: [Entry]
  private var remote: [Entry]?
  private var requestMasks: [Bytes: UInt16] = [:], wanted: [String: Bytes] = [:]
  private var gotRequest = false, sentWant = false, gotWant = false, gotDone = false
  private var transfer: UInt16 = 0
  private var assembler = Reassembler()
  private var output = [Bytes](), cursor = 0
  private var pending = ArraySlice<String>()
  private var sentDone = false
  var complete: Bool { gotDone && sentDone && cursor == output.count }
  init(store: Store, client: Bool, capacity: Int) throws {
    self.store = store
    self.client = client
    self.capacity = capacity
    try store.purge()
    let grouped = Dictionary(
      grouping: store.items.values.filter {
        store.channels[$0.channel] != nil || $0.hops < min(8, $0.maxHops)
      }, by: { $0.channel })
    let members = store.channels.keys.sorted { $0.lexicographicallyPrecedes($1) }
    let others = grouped.keys.filter { store.channels[$0] == nil }.sorted {
      $0.lexicographicallyPrecedes($1)
    }
    local = (members + others).map { ch in
      let sorted = (grouped[ch] ?? []).sorted { a, b in
        if a.created != b.created { return a.created > b.created }
        return a.received == b.received ? a.uuid < b.uuid : a.received > b.received
      }
      return Entry(channel: ch, member: store.channels[ch] != nil, ids: sorted.map(\.uuid))
    }
    if client { try manifest() }
  }
  private func send(_ kind: Kind, _ raw: Bytes) throws {
    transfer &+= 1
    output += try Message(kind: kind, raw: raw).frames(transfer, capacity: capacity)
  }
  private func manifest() throws {
    try require(local.count <= 65535)
    try send(.manifest, be(UInt16(local.count)) + local.flatMap(\.bytes))
  }
  // Frame one Record at a time so a large WANT cannot queue the entire database.
  func next() throws -> Bytes? {
    if cursor == output.count {
      output = []
      cursor = 0
      while let id = pending.popFirst() {
        guard let entry = local.first(where: { $0.ids.contains(id) }),
          let e = store.items[entry.channel.hex + id],
          e.hops < min(e.maxHops, 8), entry.member || !e.expired(store.now),
          e.hops <= 2
            || remote?.contains(where: { $0.channel == entry.channel && $0.gradient }) == true
        else { continue }
        try send(.record, e.bytes)
        break
      }
      if output.isEmpty && gotWant && !sentDone {
        try send(.done, [])
        sentDone = true
      }
    }
    guard cursor < output.count else { return nil }
    defer { cursor += 1 }
    return output[cursor]
  }
  private func want() throws {
    var ids = [String]()
    func add(_ e: Entry, _ id: String) {
      guard store.items[e.channel.hex + id] == nil, wanted[id] == nil else { return }
      wanted[id] = e.channel
      ids.append(id)
    }
    let entries = remote ?? []
    for member in [true, false] {
      for e in entries where store.channels[e.channel] != nil && e.member == member {
        for id in e.ids { add(e, id) }
      }
    }
    let foreign = entries.filter { store.channels[$0.channel] == nil }
    let cap = ids.count + 64
    for i in 0..<(foreign.map { $0.ids.count }.max() ?? 0) {
      if ids.count >= cap { break }
      for e in foreign where i < e.ids.count && ids.count < cap { add(e, e.ids[i]) }
    }
    try send(.want, Array(ids.joined(separator: "\n").utf8))
    sentWant = true
  }
  func receive(_ frame: Bytes) throws {
    guard let m = assembler.accept(frame) else { return }
    var r = Reader(m.raw)
    if m.kind != .manifest { try require(remote != nil) }
    switch m.kind {
    case .manifest:
      try require(remote == nil)
      let count = Int(try r.number(UInt16.self))
      let entries = try (0..<count).map { _ in try Entry(&r) }
      try require(r.end && Set(entries.map(\.channel)).count == count)
      remote = entries
      if !client { try manifest() }
      var req = Bytes()
      for e in entries {
        let mask = e.mask(comparedTo: local.first { $0.channel == e.channel })
        if mask != 0 {
          requestMasks[e.channel] = mask
          req += e.channel + be(mask)
        }
      }
      if req.isEmpty {
        try want()
      } else {
        try send(.request, be(UInt16(requestMasks.count)) + req)
      }
    case .request:
      try require(!gotRequest && !gotWant)
      gotRequest = true
      let n = try r.number(UInt16.self)
      var reply = be(n)
      var seen = Set<Bytes>()
      for _ in 0..<n {
        let ch = try r.take(8)
        let mask = try r.number(UInt16.self)
        guard seen.insert(ch).inserted,
          let e = local.first(where: { $0.channel == ch && !$0.hashes.isEmpty })
        else { throw HawkError.invalid }
        reply += ch + encodeIDs(e.ids.filter { mask & (1 << bucket($0)) != 0 })
      }
      try require(r.end)
      try send(.reply, reply)
    case .reply:
      try require(!requestMasks.isEmpty)
      let n = try r.number(UInt16.self)
      for _ in 0..<n {
        let ch = try r.take(8)
        guard let mask = requestMasks.removeValue(forKey: ch),
          let i = remote?.firstIndex(where: { $0.channel == ch })
        else { throw HawkError.invalid }
        let ids = try r.ids()
        try require(ids.allSatisfy { mask & (1 << bucket($0)) != 0 })
        remote?[i].ids = ids
      }
      try require(r.end && requestMasks.isEmpty)
      try want()
    case .want:
      try require(!gotWant)
      gotWant = true
      guard let text = String(bytes: m.raw, encoding: .utf8) else { throw HawkError.invalid }
      var seen = Set<String>()
      pending = ArraySlice(
        text.split(separator: "\n").map(String.init).filter { seen.insert($0).inserted }.prefix(
          4096))
    case .record:
      try require(sentWant && !gotDone)
      guard let e = try? Envelope(m.raw, now: store.now), wanted[e.uuid] == e.channel else {
        return
      }
      wanted[e.uuid] = nil
      try store.receive(e)
    case .done:
      try require(sentWant && !gotDone)
      gotDone = true
    }
  }
}
