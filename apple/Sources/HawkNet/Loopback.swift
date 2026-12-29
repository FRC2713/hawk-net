#if targetEnvironment(simulator) || os(macOS)
  import Foundation
  import CryptoKit

  /// Drive the real codecs, storage and session endpoints without starting CoreBluetooth.
  @_spi(Diagnostics) public func runRelayCheck() throws -> Int {
    let key = SymmetricKey(size: .bits256)
    let channel = try Channel(key: key.withUnsafeBytes { Data($0) })
    let scout = try Store(channels: [channel])
    let relay = try Store()
    let pit = try Store(channels: [channel])
    func exchange(_ peer: Store) throws {
      let client = try Session(store: peer, client: true, capacity: 182)
      let server = try Session(store: relay, client: false, capacity: 20)
      for _ in 0..<10000 {
        if let frame = try client.next() { try server.receive(frame) }
        if let frame = try server.next() { try client.receive(frame) }
        if client.complete && server.complete { return }
      }
      throw HawkError.limit
    }
    for i in 1...35 { try scout.publish(channel, type: "match_report", json: "{\"match\":\(i)}") }
    try exchange(scout)
    try exchange(pit)
    let reports = try pit.items.values.map { try $0.open(channel).json }
    try require(Set(reports) == Set((1...35).map { "{\"match\":\($0)}" }))
    return reports.count
  }
#endif
