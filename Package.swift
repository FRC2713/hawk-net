// swift-tools-version: 5.9
import PackageDescription

let package = Package(
  name: "HawkNet", platforms: [.macOS(.v13), .iOS(.v16)],
  products: [.library(name: "HawkNet", targets: ["HawkNet"])],
  targets: [
    .target(name: "CWire", path: "apple/Sources/CWire", linkerSettings: [.linkedLibrary("z")]),
    .target(name: "HawkNet", dependencies: ["CWire"], path: "apple/Sources/HawkNet"),
    .testTarget(name: "HawkNetTests", dependencies: ["HawkNet"], path: "apple/Tests"),
  ])
