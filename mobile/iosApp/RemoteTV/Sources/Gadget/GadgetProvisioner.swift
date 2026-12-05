import CoreBluetooth
import Foundation
import Observation
import RemoteTVCore

/// Phone side of gadget setup over Bluetooth LE (addendum 01 section 4; protocol in
/// RemoteTVCore/Gadget/GadgetBLEProtocol.swift): find a gadget in its button window, read its
/// identity and key pin, send Wi-Fi credentials, wait until it joins, then hand address + pin to
/// the brain. AccessorySetupKit (plan 7.1, iOS 18) is the later, nicer picker; plain CoreBluetooth
/// works today with only the Bluetooth permission.
@MainActor
@Observable
final class GadgetProvisioner: NSObject {
    enum Phase: Equatable {
        case idle
        case bluetoothOff(String)
        case scanning
        case connecting(String)
        case readingInfo
        case ready(GadgetInfo)              // owner compares the short pin, enters Wi-Fi
        case sendingWiFi
        case joining(String)
        case joined(host: String, port: Int, info: GadgetInfo)
        case failed(String)
    }

    struct Found: Identifiable, Equatable {
        let id: UUID
        let name: String
        let rssi: Int
    }

    private(set) var phase: Phase = .idle
    private(set) var found: [Found] = []
    /// This phone's key for the gadget, written over BLE; handed to the brain with the address.
    private(set) var clientKey: GadgetClientKey?

    private var central: CBCentralManager?
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var target: CBPeripheral?
    private var chars: [CBUUID: CBCharacteristic] = [:]
    private var info: GadgetInfo?
    private var timeout: Task<Void, Never>?

    private let service = CBUUID(string: GadgetBLE.serviceUUID)
    private let infoUUID = CBUUID(string: GadgetBLE.infoCharacteristicUUID)
    private let wifiUUID = CBUUID(string: GadgetBLE.wifiCharacteristicUUID)
    private let statusUUID = CBUUID(string: GadgetBLE.statusCharacteristicUUID)
    private let keyUUID = CBUUID(string: GadgetBLE.keyCharacteristicUUID)

    func startScan() {
        found = []
        peripherals = [:]
        if central == nil {
            central = CBCentralManager(delegate: self, queue: .main)   // first use shows the Bluetooth prompt
        } else {
            beginScanIfPoweredOn()
        }
    }

    private func beginScanIfPoweredOn() {
        guard let central else { return }
        switch central.state {
        case .poweredOn:
            phase = .scanning
            central.scanForPeripherals(withServices: [service], options: nil)
        case .unauthorized: phase = .bluetoothOff("Allow Bluetooth for RemoteTV in Settings to set up the gadget.")
        case .poweredOff: phase = .bluetoothOff("Turn on Bluetooth to set up the gadget.")
        case .unsupported: phase = .bluetoothOff("This device has no Bluetooth LE.")
        default: break
        }
    }

    func connect(_ item: Found) {
        guard let central, let p = peripherals[item.id] else { return }
        central.stopScan()
        target = p
        p.delegate = self
        phase = .connecting(item.name)
        central.connect(p, options: nil)
        arm(seconds: 15, "The gadget did not answer. Hold its button again and retry.")
    }

    /// Sends the Wi-Fi details; the gadget reports progress on `status`.
    func sendWiFi(ssid: String, password: String) {
        guard let p = target, let c = chars[wifiUUID] else { phase = .failed("Not connected to the gadget."); return }
        do {
            let data = try GadgetWiFiCredentials(ssid: ssid, psk: password).encoded()
            phase = .sendingWiFi
            p.writeValue(data, for: c, type: .withResponse)
            arm(seconds: 40, "The gadget did not join Wi-Fi. Check the password and that the network is 2.4 GHz.")
        } catch GadgetWiFiCredentials.ValidationError.ssidLength {
            phase = .failed("The network name must be 1 to 32 bytes.")
        } catch GadgetWiFiCredentials.ValidationError.pskLength {
            phase = .failed("The Wi-Fi password must be 8 to 64 characters (or empty for an open network).")
        } catch {
            phase = .failed("Could not encode the Wi-Fi details.")
        }
    }

    func reset() {
        timeout?.cancel()
        if let p = target { central?.cancelPeripheralConnection(p) }
        central?.stopScan()
        target = nil
        chars = [:]
        info = nil
        clientKey = nil
        phase = .idle
    }

    private func arm(seconds: Double, _ message: String) {
        timeout?.cancel()
        timeout = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
            guard !Task.isCancelled, let self else { return }
            switch self.phase {
            case .joined, .ready, .failed, .idle: break
            default: self.phase = .failed(message)
            }
        }
    }

    private func handle(status data: Data) {
        guard let st = try? GadgetCodec.decodeStatus(data) else { return }
        if let k = st.key, k != "ok", clientKey != nil {
            clientKey = nil
            phase = .failed(k == "keys_full" ? "The gadget already holds 4 phones. Remove one in its settings first."
                                             : "The gadget refused this phone's key (\(k)).")
            return
        }
        switch st.state {
        case .connected:
            timeout?.cancel()
            if let ip = st.ip, let info {
                phase = .joined(host: ip, port: st.port ?? info.port, info: info)
                if let p = target { central?.cancelPeripheralConnection(p) }
            }
        case .failed:
            timeout?.cancel()
            phase = .failed(st.userMessage)
        case .connecting:
            phase = .joining(st.userMessage)
        case .idle:
            break
        }
    }
}

extension GadgetProvisioner: CBCentralManagerDelegate, CBPeripheralDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        MainActor.assumeIsolated { beginScanIfPoweredOn() }   // delegate queue is .main
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                                    advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name ?? "RemoteTV gadget"
        let id = peripheral.identifier
        let rssi = RSSI.intValue
        nonisolated(unsafe) let p = peripheral
        MainActor.assumeIsolated {
            peripherals[id] = p
            if let i = found.firstIndex(where: { $0.id == id }) { found[i] = Found(id: id, name: name, rssi: rssi) }
            else { found.append(Found(id: id, name: name, rssi: rssi)) }
            found.sort { $0.rssi > $1.rssi }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        nonisolated(unsafe) let p = peripheral
        MainActor.assumeIsolated {
            phase = .readingInfo
            p.discoverServices([service])
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        let msg = error?.localizedDescription ?? "unknown error"
        MainActor.assumeIsolated { phase = .failed("Could not connect to the gadget: \(msg)") }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral,
                                    error: Error?) {
        MainActor.assumeIsolated {
            if case .joined = phase { return }
            if case .failed = phase { return }
            if case .idle = phase { return }
            phase = .failed("The gadget disconnected. Hold its button and try again.")
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        nonisolated(unsafe) let p = peripheral
        MainActor.assumeIsolated {
            guard let s = p.services?.first(where: { $0.uuid == service }) else {
                phase = .failed("This is not a RemoteTV gadget.")
                return
            }
            p.discoverCharacteristics([infoUUID, wifiUUID, statusUUID, keyUUID], for: s)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        nonisolated(unsafe) let p = peripheral
        nonisolated(unsafe) let s = service
        MainActor.assumeIsolated {
            for c in s.characteristics ?? [] { chars[c.uuid] = c }
            guard let infoChar = chars[infoUUID], chars[wifiUUID] != nil, let statusChar = chars[statusUUID] else {
                phase = .failed("The gadget's firmware does not match this app.")
                return
            }
            p.setNotifyValue(true, for: statusChar)
            p.readValue(for: infoChar)
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        let uuid = characteristic.uuid
        let value = characteristic.value ?? Data()
        let err = error?.localizedDescription
        MainActor.assumeIsolated {
            if let err { phase = .failed("Bluetooth read failed: \(err)"); return }
            if uuid == infoUUID {
                do {
                    let i = try GadgetCodec.decodeInfo(value)
                    info = i
                    if let keyChar = chars[keyUUID], let p = target {
                        // Register this phone's own client key (each phone is its own brain, addendum 01 §4).
                        let k = GadgetClientKey.generate()
                        clientKey = k
                        if let data = try? k.encoded() { p.writeValue(data, for: keyChar, type: .withResponse) }
                    } else {
                        timeout?.cancel()
                        phase = .ready(i)        // firmware without client keys
                    }
                } catch {
                    phase = .failed("The gadget sent an unreadable identity.")
                }
            } else if uuid == statusUUID {
                handle(status: value)
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        let err = error?.localizedDescription
        let uuid = characteristic.uuid
        MainActor.assumeIsolated {
            if uuid == keyUUID {
                if let err { clientKey = nil; phase = .failed("The gadget refused this phone's key (\(err)). It holds at most 4 phones.") }
                else if let info { timeout?.cancel(); phase = .ready(info) }
                return
            }
            if let err { phase = .failed("The gadget refused the Wi-Fi details (\(err)). Is its setup window still open?") }
            else if case .sendingWiFi = phase { phase = .joining("Gadget is joining Wi-Fi…") }
        }
    }
}
