import ActivityKit

struct Competition: ActivityAttributes {
  struct ContentState: Codable, Hashable {
    var records: Int
    var nearby: Int
    var syncs: Int
  }
}
