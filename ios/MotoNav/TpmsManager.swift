import Foundation
import CoreBluetooth
import SwiftUI

/// 胎压接收与转发（MotoNav iOS 定制版 v1.0）
///
/// 职责：
/// 1. 作为 BLE Central 连接胎压接收盒（Service FFE0 / Notify FFE4）
/// 2. 解析胎压帧（XOR 校验）→ 前轮 / 后轮的压力、温度、电量
/// 3. 通过 BleLink 已有的 NUS 通道转发 "#TP,1|2,压力x100,温度,电量" 给圆屏
/// 4. 支持模拟数据模式，便于在没有接收盒时验证整条显示链路
///
/// 协议来源：新大洲本田 App 逆向（见 TPMS 分析文档）
///   data[3] 轮位 1=左前 2=右前 3=左后 4=右后
///   data[5] 压力原始值（BAR = 原始值/10）
///   data[6] 温度原始值
///   data[7] 电池原始值 0-255
///   data[8] 单位 0=BAR 1=PSI
///   data[0..n-1] 逐字节 XOR = 校验值
/// 摩托只有前后两轮：轮位 1/2 → 前轮，轮位 3/4 → 后轮
final class TpmsManager: NSObject, ObservableObject {

    static let shared = TpmsManager()

    // MARK: - 开关（UserDefaults，无需改设置页即可用）
    /// true = 用模拟数据；false = 连接真实接收盒
    @Published var simulated: Bool = UserDefaults.standard.bool(forKey: "tpms_simulated") {
        didSet {
            UserDefaults.standard.set(simulated, forKey: "tpms_simulated")
            applyMode()
        }
    }
    /// 温度offset：部分接收盒报 raw-40，默认 0（直接摄氏度），需实机抓帧校准
    var tempOffset: Int { UserDefaults.standard.integer(forKey: "tpms_temp_offset") }
    /// 严格校验：默认关（宽松），避免校验字节位置不确定导致真实帧被全部丢弃；
    /// 若收到明显错误的数值，可打开此开关试整帧 XOR==0
    var strictChecksum: Bool { UserDefaults.standard.bool(forKey: "tpms_strict_checksum") }

    // MARK: - 状态
    @Published private(set) var connected = false
    @Published private(set) var lastFront = "--"
    @Published private(set) var lastRear = "--"
    @Published private(set) var status = "未启用"
    /// 最近收到的原始帧（hex），便于实机抓帧校准协议
    @Published private(set) var lastRawFrame = ""

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var notifyChar: CBCharacteristic?
    private var scanTimer: Timer?          // 周期性重扫（接收盒没上电时）
    private var simTimer: Timer?           // 模拟数据定时器
    private var simTick = 0
    private var wantConnect = false
    private let serviceUUID = CBUUID(string: "FFE0")
    private let notifyUUID = CBUUID(string: "FFE4")

    private override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: .main,
                                   options: [CBCentralManagerOptionRestoreIdentifierKey: "motonav.tpms"])
        applyMode()
        // 回前台时重启（后台被系统挂起后扫描会停）
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification,
                                               object: nil, queue: .main) { [weak self] _ in
            self?.applyMode()
        }
    }

    /// 由 MotoNavApp.init() 调用，确保单例尽早创建
    func start() { applyMode() }

    // MARK: - 模式切换
    private func applyMode() {
        stopAll()
        if simulated {
            status = "模拟模式"
            simTick = 0
            simTimer = Timer.scheduledTimer(withTimeInterval: 3.0, repeats: true) { [weak self] _ in
                self?.emitSimulated()
            }
            emitSimulated()
        } else {
            status = central.state == .poweredOn ? "搜索胎压接收盒…" : "等待蓝牙开启"
            if central.state == .poweredOn { startScan() }
        }
    }

    private func stopAll() {
        scanTimer?.invalidate(); scanTimer = nil
        simTimer?.invalidate(); simTimer = nil
        wantConnect = false
        if let p = peripheral { central.cancelPeripheralConnection(p) }
        peripheral = nil; notifyChar = nil; connected = false
    }

    // MARK: - 扫描 / 连接
    private func startScan() {
        guard central.state == .poweredOn else { return }
        guard peripheral == nil || peripheral?.state != .connected else { return }
        wantConnect = true
        central.scanForPeripherals(withServices: [serviceUUID], options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
        status = "搜索胎压接收盒…"
        // 每 10 秒重扫一次，避免系统缓存的扫描结果过期
        scanTimer?.invalidate()
        scanTimer = Timer.scheduledTimer(withTimeInterval: 10.0, repeats: true) { [weak self] _ in
            guard let self, self.wantConnect, self.peripheral == nil, self.central.state == .poweredOn else { return }
            self.central.scanForPeripherals(withServices: [self.serviceUUID], options: nil)
        }
    }

    // MARK: - 模拟数据
    private func emitSimulated() {
        simTick += 1
        // 两个轮子缓慢变化，便于肉眼确认刷新
        // 协议里压力原始值 /10 = Bar，所以 22~23 对应 2.2~2.3 Bar
        let frontP = UInt8(22 + (simTick % 2))    // 2.2 / 2.3 Bar
        let rearP  = UInt8(23 + (simTick % 2))    // 2.3 / 2.4 Bar
        let temp = UInt8(18 + (simTick % 6))
        forward(wheel: 1, pressureRaw: frontP, tempRaw: temp, batteryRaw: 220)
        forward(wheel: 2, pressureRaw: rearP,  tempRaw: temp + 1, batteryRaw: 195)
    }

    // MARK: - 帧解析与转发
    /// 处理接收盒 FFE4 通知
    private func handleFrame(_ data: Data) {
        let b = [UInt8](data)
        // 记录原始帧，便于实机抓帧校准
        lastRawFrame = b.map { String(format: "%02X", $0) }.joined(separator: " ")
        guard b.count >= 9 else { return }
        if strictChecksum {
            // 严格模式：整帧逐字节 XOR 应为 0（假设校验字节在帧末尾）
            var xor: UInt8 = 0
            for v in b { xor ^= v }
            guard xor == 0 else { return }
        }
        let wheel = b[3]
        guard wheel >= 1 && wheel <= 4 else { return }
        // 宽松模式的合理性过滤：压力原始值不能离谱（>60 即 >6Bar）
        if !strictChecksum && b[5] > 60 { return }
        let pos = (wheel == 1 || wheel == 2) ? 1 : 2      // 前轮 / 后轮
        forward(wheel: pos, pressureRaw: b[5], tempRaw: b[6], batteryRaw: b[7], unit: b[8])
    }

    /// 把物理量格式化为 #TP 指令并交给 BleLink 发送
    private func forward(wheel: Int, pressureRaw: UInt8, tempRaw: UInt8, batteryRaw: UInt8, unit: UInt8 = 0) {
        // 压力：BAR = 原始值/10 → 固件要 x100，所以 = 原始值*10；PSI → BAR 换算
        let bar: Double = unit == 0 ? Double(pressureRaw) / 10.0 : Double(pressureRaw) / 14.5038
        let pressure100 = max(0, min(999, Int(round(bar * 100))))
        let temp = max(-40, min(125, Int(tempRaw) + tempOffset))
        let battery = batteryLevel(batteryRaw)
        let msg = "#TP,\(wheel),\(pressure100),\(temp),\(battery)"
        BleLink.shared.sendOnce(msg)

        let text = String(format: "%.2fBar/%d℃/%d格", bar, temp, battery)
        if wheel == 1 { lastFront = text } else { lastRear = text }
    }

    /// 电池原始值 0-255 → 0-5 格
    private func batteryLevel(_ raw: UInt8) -> Int {
        switch raw {
        case 200...255: return 5
        case 160..<200: return 4
        case 120..<160: return 3
        case 80..<120:  return 2
        case 40..<80:   return 1
        default:        return 0
        }
    }

    /// 清空圆屏胎压显示（切到真实模式但还没收到数据时调用）
    func clearScreen() { BleLink.shared.sendOnce("#TP,0") }
}

// MARK: - CoreBluetooth 回调
extension TpmsManager: CBCentralManagerDelegate, CBPeripheralDelegate {

    func centralManagerDidUpdateState(_ c: CBCentralManager) {
        if !simulated {
            status = c.state == .poweredOn ? "搜索胎压接收盒…" : "等待蓝牙开启"
            if c.state == .poweredOn { startScan() }
        }
    }

    func centralManager(_ c: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let ps = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral], let p = ps.first {
            peripheral = p
            p.delegate = self
            wantConnect = true
        }
    }

    func centralManager(_ c: CBCentralManager, didDiscover p: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard wantConnect, !simulated else { return }
        c.stopScan()
        scanTimer?.invalidate(); scanTimer = nil
        peripheral = p
        p.delegate = self
        status = "连接胎压接收盒…"
        c.connect(p)
    }

    func centralManager(_ c: CBCentralManager, didConnect p: CBPeripheral) {
        connected = true
        status = "胎压接收盒已连接"
        p.discoverServices([serviceUUID])
    }

    func centralManager(_ c: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        connected = false
        status = "接收盒连接失败，重试中…"
        peripheral = nil
        if !simulated { startScan() }
    }

    func centralManager(_ c: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        connected = false
        status = "接收盒断开，重连中…"
        lastFront = "--"; lastRear = "--"
        clearScreen()
        if !simulated { startScan() }
    }

    func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard let s = p.services?.first(where: { $0.uuid == serviceUUID }) else {
            status = "接收盒没有 FFE0 服务"
            return
        }
        p.discoverCharacteristics([notifyUUID], for: s)
    }

    func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor s: CBService, error: Error?) {
        guard let ch = s.characteristics?.first(where: { $0.uuid == notifyUUID }) else {
            status = "接收盒没有 FFE4 通知"
            return
        }
        notifyChar = ch
        p.setNotifyValue(true, for: ch)
        status = "等待胎压数据…"
    }

    func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor ch: CBCharacteristic, error: Error?) {
        if error != nil || !ch.isNotifying { status = "订阅胎压通知失败" }
    }

    func peripheral(_ p: CBPeripheral, didUpdateValueFor ch: CBCharacteristic, error: Error?) {
        guard error == nil, let d = ch.value else { return }
        handleFrame(d)
    }
}
