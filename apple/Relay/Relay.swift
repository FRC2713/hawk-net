import CoreBluetooth
@_spi(Diagnostics) import HawkNet
import SwiftUI

#if os(iOS)
  import ActivityKit
#endif

@main struct RelayApp: App {
  @StateObject private var model = RelayModel()
  var body: some Scene {
    WindowGroup { RelayView(model: model) }
  }
}
@MainActor final class RelayModel: ObservableObject {
  @Published var status: PeerStatus?
  @Published var running = false
  @Published var error: String?
  private var peer: Peer?
  init() {
    #if os(iOS) && !targetEnvironment(simulator)
      if UserDefaults.standard.bool(forKey: "relayEnabled") { toggle() }
    #endif
  }
  #if targetEnvironment(simulator) || os(macOS)
    @Published var result: String?
    func check() {
      do {
        let count = try runRelayCheck()
        result =
          "The pit received and decrypted all \(count) reports through a relay without the Channel key."
      } catch { result = "The local exchange failed." }
    }
  #endif
  #if os(iOS)
    @Published var activity = Activity<Competition>.activities.first
    private var update: Task<Void, Never>?
    private var content: ActivityContent<Competition.ContentState> {
      ActivityContent(
        state: .init(
          records: status?.records ?? 0, nearby: status?.nearby ?? 0, syncs: status?.syncs ?? 0),
        staleDate: Date().addingTimeInterval(120))
    }
    func toggleCompetition() {
      if let activity {
        update?.cancel()
        update = nil
        self.activity = nil
        Task { await activity.end(nil, dismissalPolicy: .immediate) }
      } else {
        do {
          activity = try Activity.request(
            attributes: Competition(), content: content, pushType: nil)
        } catch { self.error = "Could not start a Live Activity. Check Settings and try again." }
      }
    }
  #endif
  func toggle() {
    if running {
      #if os(iOS)
        if activity != nil { toggleCompetition() }
      #endif
      UserDefaults.standard.set(false, forKey: "relayEnabled")
      running = false
      peer?.stop()
      status = nil
      return
    }
    do {
      error = nil
      if peer == nil {
        let dir = try FileManager.default.url(
          for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true
        ).appendingPathComponent("HawkNet", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        peer = try Peer(
          database: dir.appendingPathComponent("relay.sqlite"),
          restorationID: "org.frc2713.hawknet.relay"
        ) { [weak self] value in
          guard let self, self.running else { return }
          self.status = value
          #if os(iOS)
            if let activity = self.activity, self.update == nil {
              self.update = Task {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                if !Task.isCancelled {
                  await activity.update(self.content)
                  self.update = nil
                }
              }
            }
          #endif
        }
      }
      UserDefaults.standard.set(true, forKey: "relayEnabled")
      running = true
      peer?.start()
    } catch { self.error = "Could not open the local Relay Buffer." }
  }
  var label: String {
    guard running else { return "Relay stopped" }
    switch status?.bluetooth {
    case .poweredOn: return "Listening for nearby Peers"
    case .poweredOff: return "Turn on Bluetooth to relay"
    case .unauthorized: return "Allow Bluetooth access in Settings"
    case .unsupported: return "Bluetooth unavailable on this device"
    default: return "Starting Bluetooth…"
    }
  }
}
struct RelayView: View {
  @ObservedObject var model: RelayModel
  var body: some View {
    ScrollView {
      VStack(alignment: .leading, spacing: 20) {
        Text("HAWKNET RELAY").font(.custom("Barlow-BoldItalic", size: 34))
        #if !targetEnvironment(simulator)
          Label(
            model.label,
            systemImage: model.status?.bluetooth == .poweredOn
              ? "antenna.radiowaves.left.and.right" : "antenna.radiowaves.left.and.right.slash")
          Divider()
          row("Nearby Peers", model.status?.nearby)
          row("Encrypted Records", model.status?.records)
          row("Completed syncs", model.status?.syncs)
          Divider()
          Text(
            "Carry scouting reports between the stands and the pits. This device forwards encrypted reports without reading them."
          ).foregroundStyle(Color(white: 0.2))
          Button(model.running ? "Stop relay" : "Start relay") { model.toggle() }.buttonStyle(
            .borderedProminent
          ).controlSize(.large)
          #if os(iOS)
            if model.status?.bluetooth == .poweredOn {
              Button(model.activity == nil ? "Start competition mode" : "End competition mode") {
                model.toggleCompetition()
              }
              Text("Show relay counts on the Lock Screen. Background delivery may vary.")
                .foregroundStyle(Color(white: 0.2))
            }
          #endif
          if let error = model.error { Text(error) }
        #endif
        #if targetEnvironment(simulator) || os(macOS)
          Divider()
          Label("Local relay test", systemImage: "arrow.triangle.2.circlepath")
          Text(
            "Send 35 encrypted reports from a scout to the pit through a third Peer. All three run on this device without Bluetooth."
          )
          Button(model.result == nil ? "Run local test" : "Run again") { model.check() }
            .buttonStyle(.borderedProminent).controlSize(.large)
          if let result = model.result { Text(result) }
          #if targetEnvironment(simulator)
            Text("To test Bluetooth, run HawkNet Relay on a Mac or a physical iPhone or iPad.")
              .onAppear {
                if ProcessInfo.processInfo.arguments.contains("--check-relay") { model.check() }
              }
          #endif
        #endif
      }.font(.custom("OpenSans-Regular", size: 16)).padding(24).frame(maxWidth: 520)
    }.tint(Color(red: 186 / 255, green: 12 / 255, blue: 47 / 255)).preferredColorScheme(.light)
      #if os(macOS)
        .frame(minWidth: 410, minHeight: 450)
      #endif
  }
  private func row(_ title: String, _ value: Int?) -> some View {
    HStack {
      Text(title)
      Spacer()
      Text(String(value ?? 0)).font(.custom("RobotoMono-Regular", size: 19))
    }
  }
}
