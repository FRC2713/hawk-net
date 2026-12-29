import CoreBluetooth
import Foundation

private let service = CBUUID(string: "27130001-7268-7220-7363-6f7574696e67")
private let rx = CBUUID(string: "27130002-7268-7220-7363-6f7574696e67")
private let tx = CBUUID(string: "27130003-7268-7220-7363-6f7574696e67")
private let beaconID = CBUUID(string: "27130004-7268-7220-7363-6f7574696e67")
private var uptime: Double { ProcessInfo.processInfo.systemUptime }

private final class Outgoing {
  let device: CBPeripheral
  var beacon: Beacon?, write: CBCharacteristic?, notify: CBCharacteristic?, session: Session?
  var writing = false, deadline = uptime + 10
  var originalState: Bytes
  init(_ p: CBPeripheral, _ b: Beacon?, _ state: Bytes) {
    device = p
    beacon = b
    originalState = state
  }
}
private final class Incoming {
  let central: CBCentral, session: Session, deadline = uptime + 90
  var blocked: Data?
  init(_ c: CBCentral, _ s: Session) {
    central = c
    session = s
  }
}

public struct PeerStatus: Equatable {
  public let nearby: Int, records: Int, syncs: Int
  public let bluetooth: CBManagerState
}

/// One serial queue owns both CoreBluetooth roles, storage and all session state.
/// Status callbacks and public completions are delivered on the main queue.
public final class Peer: NSObject, CBCentralManagerDelegate, CBPeripheralManagerDelegate,
  CBPeripheralDelegate
{
  private let queue = DispatchQueue(label: "org.frc2713.hawknet")
  private let store: Store
  private let restorationID: String?
  private var restoredConnections = [CBPeripheral]()
  private var restoringServices = false
  private let status: (PeerStatus) -> Void
  private var central: CBCentralManager?, server: CBPeripheralManager?,
    target: CBMutableCharacteristic?
  private var timer: DispatchSourceTimer?, out: Outgoing?, incoming: [UUID: Incoming] = [:]
  private var devices: [UUID: CBPeripheral] = [:], discovery = Discovery()
  private var syncs = 0, last: PeerStatus?, lastPurge = 0.0
  public init(
    database: URL, channels: [Channel] = [], restorationID: String? = nil,
    onStatus: @escaping (PeerStatus) -> Void = { _ in }
  ) throws {
    store = try Store(url: database, channels: channels)
    self.restorationID = restorationID
    status = onStatus
    super.init()
  }
  public func publish(
    channel: Channel, type: String, json: String,
    completion: @escaping (Result<Void, Error>) -> Void
  ) {
    queue.async {
      let result = Result { try self.store.publish(channel, type: type, json: json) }
      self.tick()
      DispatchQueue.main.async { completion(result) }
    }
  }
  public func records(channel: Channel, completion: @escaping ([Record]) -> Void) {
    queue.async {
      let values = self.store.items.values.filter { $0.channel == channel.id }.compactMap {
        try? $0.open(channel)
      }
      DispatchQueue.main.async { completion(values) }
    }
  }
  public func start() {
    queue.async { [self] in
      guard self.timer == nil else { return }
      var centralOptions = [String: Any]()
      var peripheralOptions = [String: Any]()
      #if os(iOS)
        if let id = restorationID {
          centralOptions[CBCentralManagerOptionRestoreIdentifierKey] = id + ".central"
          peripheralOptions[CBPeripheralManagerOptionRestoreIdentifierKey] = id + ".peripheral"
        }
      #endif
      self.central = CBCentralManager(delegate: self, queue: self.queue, options: centralOptions)
      self.server = CBPeripheralManager(
        delegate: self, queue: self.queue, options: peripheralOptions)
      let t = DispatchSource.makeTimerSource(queue: self.queue)
      t.schedule(deadline: .now(), repeating: .milliseconds(500))
      t.setEventHandler { [weak self] in self?.tick() }
      self.timer = t
      t.resume()
    }
  }
  public func stop() {
    queue.async {
      self.timer?.cancel()
      self.timer = nil
      if self.central?.state == .poweredOn {
        self.central?.stopScan()
        if let p = self.out?.device { self.central?.cancelPeripheralConnection(p) }
      }
      if self.server?.state == .poweredOn {
        self.server?.stopAdvertising()
        self.server?.removeAllServices()
      }
      self.central?.delegate = nil
      self.server?.delegate = nil
      self.out?.device.delegate = nil
      self.central = nil
      self.server = nil
      self.out = nil
      self.target = nil
      self.devices = [:]
      self.incoming = [:]
      self.discovery = Discovery()
      self.last = nil
    }
  }
  private func tick() {
    guard let central else { return }
    let now = uptime
    if now - lastPurge >= 15 {
      try? store.purge()
      lastPurge = now
    }
    incoming = incoming.filter { $0.value.deadline > now }
    if let o = out, o.deadline <= now { finish(false) }
    discovery.prune(now)
    devices = devices.filter { discovery.peers[$0.key] != nil }
    let value = PeerStatus(
      nearby: discovery.peers.values.filter { now - $0.seen < 30 }.count,
      records: store.items.count, syncs: syncs, bluetooth: central.state)
    if last != value {
      last = value
      DispatchQueue.main.async { self.status(value) }
    }
    guard out == nil, central.state == .poweredOn,
      let id = discovery.select(store.beacon, now: now), let p = devices[id]
    else { return }
    out = Outgoing(p, discovery.peers[id]?.beacon, store.beacon.state)
    p.delegate = self
    central.connect(p)
  }
  // A restored connection has no matching in-memory frame or subscription state.
  // Restart discovery and let the next Manifest resume from durable Records.
  public func centralManager(_ c: CBCentralManager, willRestoreState state: [String: Any]) {
    restoredConnections =
      state[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] ?? []
  }
  public func peripheralManager(
    _ manager: CBPeripheralManager, willRestoreState state: [String: Any]
  ) {
    restoringServices = true
  }
  public func centralManagerDidUpdateState(_ c: CBCentralManager) {
    guard c === central else { return }
    if c.state == .poweredOn {
      for p in restoredConnections { c.cancelPeripheralConnection(p) }
      restoredConnections.removeAll()
      if c.isScanning { c.stopScan() }
      c.scanForPeripherals(
        withServices: [service], options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
    } else {
      out = nil
      devices = [:]
      discovery = Discovery()
    }
    tick()
  }
  public func centralManager(
    _ c: CBCentralManager, didDiscover p: CBPeripheral, advertisementData ad: [String: Any],
    rssi: NSNumber
  ) {
    guard c === central else { return }
    let data = (ad[CBAdvertisementDataServiceDataKey] as? [CBUUID: Data])?[service]
    let b = data.flatMap { Beacon(Array($0)) }
    if data != nil && (b == nil || b?.id == store.id) { return }
    discovery.observe(
      p.identifier, beacon: b, rssi: rssi.intValue, now: uptime, jitter: Double.random(in: 0...5))
    devices[p.identifier] = p
    if devices.count > 512 { devices = devices.filter { discovery.peers[$0.key] != nil } }
    if out == nil, let b, b.state != store.beacon.state,
      discovery.peers[p.identifier]?.lastRemote != b.state
    {
      tick()
    }
  }
  public func centralManager(_ c: CBCentralManager, didConnect p: CBPeripheral) {
    guard p === out?.device else {
      c.cancelPeripheralConnection(p)
      return
    }
    p.discoverServices([service])
  }
  public func centralManager(_ c: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?)
  { if p === out?.device { finish(false) } }
  public func centralManager(
    _ c: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?
  ) { if p === out?.device { finish(false) } }
  public func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
    guard p === out?.device else { return }
    guard error == nil, let s = p.services?.first(where: { $0.uuid == service }) else {
      return finish(false)
    }
    p.discoverCharacteristics([rx, tx, beaconID], for: s)
  }
  public func peripheral(
    _ p: CBPeripheral, didDiscoverCharacteristicsFor s: CBService, error: Error?
  ) {
    guard let o = out, p === o.device else { return }
    guard error == nil, let chars = s.characteristics,
      let w = chars.first(where: { $0.uuid == rx }), let n = chars.first(where: { $0.uuid == tx })
    else { return finish(false) }
    o.write = w
    o.notify = n
    if o.beacon != nil {
      p.setNotifyValue(true, for: n)
    } else if let b = chars.first(where: { $0.uuid == beaconID }) {
      p.readValue(for: b)
    } else {
      finish(false)
    }
  }
  public func peripheral(
    _ p: CBPeripheral, didUpdateNotificationStateFor ch: CBCharacteristic, error: Error?
  ) {
    guard let o = out, p === o.device, ch === o.notify else { return }
    guard error == nil, ch.isNotifying else { return finish(false) }
    do {
      o.originalState = store.beacon.state
      o.session = try Session(
        store: store, client: true, capacity: p.maximumWriteValueLength(for: .withResponse))
      o.deadline = uptime + 90
      try pump(o)
    } catch { finish(false) }
  }
  public func peripheral(_ p: CBPeripheral, didUpdateValueFor ch: CBCharacteristic, error: Error?) {
    guard let o = out, p === o.device else { return }
    guard error == nil, let data = ch.value else { return finish(false) }
    if ch.uuid == beaconID {
      guard let b = Beacon(Array(data)), let n = o.notify, b.id != store.id else {
        return finish(false)
      }
      o.beacon = b
      guard store.beacon.initiates(b), store.beacon.state != b.state else { return finish(true) }
      p.setNotifyValue(true, for: n)
    } else if ch === o.notify, let session = o.session {
      do {
        try session.receive(Array(data))
        try pump(o)
      } catch { finish(false) }
    }
  }
  private func pump(_ o: Outgoing) throws {
    guard !o.writing, let session = o.session, let w = o.write else { return }
    if let frame = try session.next() {
      o.writing = true
      o.device.writeValue(Data(frame), for: w, type: .withResponse)
    } else if session.complete {
      finish(true)
    }
  }
  public func peripheral(_ p: CBPeripheral, didWriteValueFor ch: CBCharacteristic, error: Error?) {
    guard let o = out, p === o.device, ch === o.write else { return }
    guard error == nil else { return finish(false) }
    o.writing = false
    do { try pump(o) } catch { finish(false) }
  }
  private func finish(_ success: Bool) {
    guard let o = out else { return }
    if success && o.session != nil { syncs += 1 }
    discovery.finish(
      o.device.identifier, success: success, local: o.originalState, remote: o.beacon?.state,
      now: uptime)
    out = nil
    o.device.delegate = nil
    if o.device.state != .disconnected { central?.cancelPeripheralConnection(o.device) }
  }
  public func peripheralManagerDidUpdateState(_ manager: CBPeripheralManager) {
    guard manager === server else { return }
    incoming = [:]
    target = nil
    guard manager.state == .poweredOn else { return }
    if restoringServices {
      manager.stopAdvertising()
      manager.removeAllServices()
      restoringServices = false
    }
    let s = CBMutableService(type: service, primary: true)
    let notify = CBMutableCharacteristic(type: tx, properties: .notify, value: nil, permissions: [])
    target = notify
    s.characteristics = [
      notify,
      CBMutableCharacteristic(
        type: rx, properties: [.write, .writeWithoutResponse], value: nil, permissions: .writeable),
      CBMutableCharacteristic(
        type: beaconID, properties: .read, value: nil, permissions: .readable),
    ]
    manager.add(s)
  }
  public func peripheralManager(_ manager: CBPeripheralManager, didAdd s: CBService, error: Error?)
  {
    if manager === server && error == nil {
      manager.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [service]])
    }
  }
  public func peripheralManager(_ manager: CBPeripheralManager, didReceiveRead r: CBATTRequest) {
    guard r.characteristic.uuid == beaconID else {
      return manager.respond(to: r, withResult: .readNotPermitted)
    }
    let value = store.beacon.bytes
    guard r.offset <= value.count else { return manager.respond(to: r, withResult: .invalidOffset) }
    r.value = Data(value.dropFirst(r.offset))
    manager.respond(to: r, withResult: .success)
  }
  public func peripheralManager(
    _ manager: CBPeripheralManager, central c: CBCentral, didSubscribeTo ch: CBCharacteristic
  ) {
    guard ch.uuid == tx, incoming.count < 4,
      let s = try? Session(store: store, client: false, capacity: c.maximumUpdateValueLength)
    else { return }
    incoming[c.identifier] = Incoming(c, s)
  }
  public func peripheralManager(
    _ manager: CBPeripheralManager, central c: CBCentral, didUnsubscribeFrom ch: CBCharacteristic
  ) { incoming[c.identifier] = nil }
  public func peripheralManager(
    _ manager: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]
  ) {
    guard let first = requests.first else { return }
    let id = first.central.identifier
    guard let link = incoming[id],
      requests.allSatisfy({
        $0.central.identifier == id && $0.offset == 0 && $0.characteristic.uuid == rx
          && $0.value != nil
      })
    else { return manager.respond(to: first, withResult: .writeNotPermitted) }
    do {
      for r in requests { try link.session.receive(Array(r.value!)) }
      manager.respond(to: first, withResult: .success)
      flush(link)
    } catch {
      incoming[id] = nil
      manager.respond(to: first, withResult: .unlikelyError)
    }
  }
  private func flush(_ link: Incoming) {
    guard let server, let target else { return }
    do {
      while true {
        if link.blocked == nil { link.blocked = try link.session.next().map { Data($0) } }
        guard let data = link.blocked else { break }
        guard server.updateValue(data, for: target, onSubscribedCentrals: [link.central]) else {
          return
        }
        link.blocked = nil
      }
      if link.session.complete {
        syncs += 1
        incoming[link.central.identifier] = nil
      }
    } catch { incoming[link.central.identifier] = nil }
  }
  public func peripheralManagerIsReady(toUpdateSubscribers manager: CBPeripheralManager) {
    for link in Array(incoming.values) { flush(link) }
  }
}
