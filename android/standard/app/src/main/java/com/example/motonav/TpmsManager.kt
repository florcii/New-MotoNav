package com.example.motonav

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * 胎压接收与转发（MotoNav 安卓定制版 v1.0）
 *
 * 职责：
 * 1. 作为 BLE Central 连接胎压接收盒（Service FFE0 / Notify FFE4）
 * 2. 解析胎压帧（XOR 校验）→ 前轮 / 后轮的压力、温度、电量
 * 3. 通过 BleLink 已有的 NUS 通道转发 "#TP,1|2,压力x100,温度,电量" 给圆屏
 * 4. 支持模拟数据模式，便于在没有接收盒时验证整条显示链路
 *
 * 协议来源：新大洲本田 App 逆向
 *   data[3] 轮位 1=左前 2=右前 3=左后 4=右后
 *   data[5] 压力原始值（BAR = 原始值/10）
 *   data[6] 温度原始值
 *   data[7] 电池原始值 0-255
 *   data[8] 单位 0=BAR 1=PSI
 * 摩托只有前后两轮：轮位 1/2 → 前轮，轮位 3/4 → 后轮
 */
object TpmsManager {
    private const val TAG = "MotoNavTpms"
    private val SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    private val NOTIFY_UUID: UUID = UUID.fromString("0000ffe4-0000-1000-8000-00805f9b34fb")
    private const val PREF = "motonav"
    private const val K_SIM = "tpms_simulated"
    private const val K_OFFSET = "tpms_temp_offset"
    private const val K_STRICT = "tpms_strict_checksum"

    private val handler = Handler(Looper.getMainLooper())
    private var context: Context? = null
    private var adapter: BluetoothAdapter? = null
    private var gatt: BluetoothGatt? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var scanning = false
    private var wantConnect = false
    private var simTick = 0

    /** 回调给 UI：状态、前轮、后轮、原始帧 */
    var onState: ((String, String, String, String) -> Unit)? = null
    @Volatile var connected = false; private set
    @Volatile var enabled = false; private set
    @Volatile var simulated = false; private set
    @Volatile var status = "未启用"; private set
    @Volatile var lastFront = "--"; private set
    @Volatile var lastRear = "--"; private set
    @Volatile var lastRawFrame = ""; private set

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!wantConnect || simulated) return
            val device = result.device ?: return
            stopScan()
            status = "连接胎压接收盒…"
            publish()
            connect(device)
        }

        override fun onScanFailed(errorCode: Int) {
            status = "蓝牙扫描失败($errorCode)"
            publish()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, st: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true
                status = "胎压接收盒已连接"
                publish()
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false
                status = "接收盒断开，重连中…"
                lastFront = "--"; lastRear = "--"
                publish()
                BleLink.sendOnce("#TP,0")
                g.close()
                gatt = null
                notifyChar = null
                if (!simulated) scheduleReconnect()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, st: Int) {
            if (st != BluetoothGatt.GATT_SUCCESS) return
            val svc = g.getService(SERVICE_UUID)
            val ch = svc?.getCharacteristic(NOTIFY_UUID)
            if (ch == null) {
                status = "接收盒没有 FFE4 通知"
                publish()
                return
            }
            notifyChar = ch
            g.setCharacteristicNotification(ch, true)
            // FFE4 的 CCCD 通常在 FFE4 里，描述符 UUID 00002902
            val cccd = ch.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.setDescriptorValue(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            }
            status = "等待胎压数据…"
            publish()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val data = ch.value ?: return
            handleFrame(data)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray
        ) {
            handleFrame(value)
        }
    }

    private val reconnect = Runnable {
        if (!simulated && wantConnect && gatt == null && hasBlePermission()) startScan()
    }
    private val rescan = object : Runnable {
        override fun run() {
            if (!simulated && wantConnect && gatt == null && hasBlePermission()) {
                startScan()
            }
            handler.postDelayed(this, 10_000)
        }
    }
    private val simulateTick = object : Runnable {
        override fun run() {
            if (!simulated) return
            emitSimulated()
            handler.postDelayed(this, 3_000)
        }
    }

    fun init(c: Context) {
        if (context != null) return
        context = c.applicationContext
        val mgr = c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        adapter = mgr?.adapter
        val p = c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        simulated = p.getBoolean(K_SIM, false)
    }

    fun start() {
        val c = context ?: return
        enabled = true
        applyMode()
        handler.removeCallbacks(rescan); handler.postDelayed(rescan, 10_000)
        // 回到前台时重新应用模式
        publish()
    }

    fun stop() {
        enabled = false
        wantConnect = false
        stopScan()
        handler.removeCallbacks(reconnect); handler.removeCallbacks(rescan); handler.removeCallbacks(simulateTick)
        gatt?.close(); gatt = null
        connected = false
        BleLink.sendOnce("#TP,0")
        status = "已停止"; publish()
    }

    fun setSimulated(c: Context, value: Boolean) {
        simulated = value
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(K_SIM, value).apply()
        applyMode()
    }

    fun setTempOffset(c: Context, value: Int) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(K_OFFSET, value).apply()
    }

    fun tempOffset(c: Context): Int =
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_OFFSET, 0)

    fun setStrict(c: Context, value: Boolean) {
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(K_STRICT, value).apply()
    }

    fun strict(c: Context): Boolean =
        c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(K_STRICT, false)

    private fun applyMode() {
        stopScan()
        handler.removeCallbacks(reconnect); handler.removeCallbacks(simulateTick)
        gatt?.close(); gatt = null; notifyChar = null; connected = false
        wantConnect = enabled && !simulated
        if (!enabled) {
            status = "已关闭"
        } else if (simulated) {
            status = "模拟模式"
            simTick = 0
            handler.removeCallbacks(simulateTick)
            handler.post(simulateTick)
        } else {
            if (!hasBlePermission()) {
                status = "缺少蓝牙权限，请在设置里授权"
            } else if (adapter?.isEnabled == true) {
                status = "搜索胎压接收盒…"
                startScan()
            } else {
                status = "等待蓝牙开启"
            }
        }
        lastFront = "--"; lastRear = "--"
        BleLink.sendOnce("#TP,0")
        publish()
    }

    private fun hasBlePermission(): Boolean {
        val c = context ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(c, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
               ContextCompat.checkSelfPermission(c, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun startScan() {
        val a = adapter ?: return
        if (!hasBlePermission() || !a.isEnabled || scanning) return
        scanning = true
        status = "搜索胎压接收盒…"
        publish()
        try {
            val filter = ScanFilter.Builder().setServiceUuid(android.os.ParcelUuid(SERVICE_UUID)).build()
            a.bluetoothLeScanner?.startScan(listOf(filter), ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
        } catch (e: SecurityException) {
            scanning = false
            status = "蓝牙权限被拒绝"
            publish()
        } catch (e: Exception) {
            scanning = false
            status = "扫描启动失败：${e.message}"
            publish()
        }
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            if (hasBlePermission()) adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
    }

    private fun connect(device: BluetoothDevice) {
        if (!hasBlePermission()) return
        try {
            gatt = device.connectGatt(context, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            status = "连接被拒绝（蓝牙权限）"
            publish()
            scheduleReconnect()
        } catch (e: Exception) {
            status = "连接失败：${e.message}"
            publish()
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        handler.removeCallbacks(reconnect)
        handler.postDelayed(reconnect, 5_000)
    }

    /** 模拟数据：压力原始值/10 = Bar，22~23 对应 2.2~2.3 Bar */
    private fun emitSimulated() {
        simTick++
        val frontP = (22 + (simTick % 2)).toByte()
        val rearP = (23 + (simTick % 2)).toByte()
        val temp = (18 + (simTick % 6)).toByte()
        forward(1, frontP, temp, 220.toByte(), 0)
        // 用 Int 计算后再转 Byte，避免 UInt8 溢出
        val rearTemp = (18 + (simTick % 6) + 1).coerceAtMost(255).toByte()
        forward(2, rearP, rearTemp, 195.toByte(), 0)
    }

    /** 处理 FFE4 通知帧 */
    private fun handleFrame(data: ByteArray) {
        lastRawFrame = data.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        if (data.size < 9) { publish(); return }
        val strict = context?.let { strict(it) } ?: false
        if (strict) {
            var xor = 0
            for (b in data) xor = xor xor (b.toInt() and 0xFF)
            if (xor != 0) { publish(); return }
        }
        val wheel = data[3].toInt() and 0xFF
        if (wheel !in 1..4) { publish(); return }
        val pressureRaw = data[5].toInt() and 0xFF
        if (!strict && pressureRaw > 60) { publish(); return } // 宽松模式合理性过滤：>6Bar 丢弃
        val pos = if (wheel == 1 || wheel == 2) 1 else 2
        forward(pos, data[5], data[6], data[7], data[8])
    }

    /** 把物理量格式化为 #TP 指令并交给 BleLink 发送 */
    private fun forward(wheel: Int, pressureRaw: Byte, tempRaw: Byte, batteryRaw: Byte, unit: Byte) {
        val raw = pressureRaw.toInt() and 0xFF
        val bar = if (unit.toInt() == 0) raw / 10.0 else raw / 14.5038
        val pressure100 = (bar * 100).toInt().coerceIn(0, 999)
        val offset = context?.let { tempOffset(it) } ?: 0
        val temp = ((tempRaw.toInt() and 0xFF) + offset).coerceIn(-40, 125)
        val battery = batteryLevel(batteryRaw.toInt() and 0xFF)
        val msg = "#TP,$wheel,$pressure100,$temp,$battery"
        BleLink.sendOnce(msg)

        val text = "%.2fBar/%d℃/%d格".format(bar, temp, battery)
        if (wheel == 1) lastFront = text else lastRear = text
        status = "实时数据 · ${lastRawFrame.take(40)}"
        publish()
    }

    private fun batteryLevel(raw: Int): Int = when (raw) {
        in 200..255 -> 5
        in 160..199 -> 4
        in 120..159 -> 3
        in 80..119 -> 2
        in 40..79 -> 1
        else -> 0
    }

    private fun publish() {
        onState?.invoke(status, lastFront, lastRear, lastRawFrame)
    }
}
