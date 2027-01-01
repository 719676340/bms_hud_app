package com.bmshud.app

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

/**
 * NusBleClient —— 连接板子(ESP-HUD)的 BLE 客户端,纯 Android SDK 实现。
 *
 * 对齐板子侧约定(bms_hud/docs/PHASE3_WORKORDER.md 第 1 节):
 * - 广播名 ESP-HUD(按"名字包含"匹配,容忍 ESP-HUD-xx 变体);
 * - Nordic UART Service(NUS):
 *     RX 特征 6e400002 = 手机→板,写一行指令,末尾带 '\n',WRITE_TYPE_NO_RESPONSE;
 *     TX 特征 6e400003 = 板→手机,每 2s 通知一行 "#b,<soc>,<volt>,<cur>"。
 *
 * 断线自动重连:断开后延时 3s 重新扫描;单次扫描 15s 超时;循环直到连上或 stop()。
 */
class NusBleClient(private val context: Context) {

    companion object {
        private const val TAG = "NusBleClient"

        /** 目标设备名:广播名"包含"即命中 */
        const val TARGET_NAME = "ESP-HUD"

        /** Nordic UART Service */
        val NUS_SERVICE_UUID: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")

        /** RX:手机→板,写指令行 */
        val NUS_RX_UUID: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

        /** TX:板→手机,通知回传 */
        val NUS_TX_UUID: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")

        /** 通知订阅 CCCD 描述符 */
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val RECONNECT_DELAY_MS = 3000L
        private const val SCAN_TIMEOUT_MS = 15000L
    }

    enum class State { IDLE, SCANNING, CONNECTED }

    interface Listener {
        /** 连接状态变化(主线程回调) */
        fun onStateChanged(state: State)

        /** 收到板子 #b 行:电量 % / 电压 V / 电流 A(主线程回调) */
        fun onBattery(socPercent: Int, voltV: Float, curA: Float)

        /** 系统定位服务关闭导致无法扫描(主线程回调; 用户需手动打开) */
        fun onLocationServiceOff() {}
    }

    /** 系统"位置服务"总开关是否打开(与权限是两回事) */
    private fun isLocationServiceEnabled(): Boolean {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
        } catch (e: Exception) {
            true   // 检测失败不阻塞扫描
        }
    }

    var listener: Listener? = null

    @Volatile
    var state: State = State.IDLE
        private set

    private val handler = Handler(Looper.getMainLooper())
    private val btManager: BluetoothManager
        get() = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var scanning = false

    // ---- 发送队列:Android BLE 同一时刻只能挂一个 write, 上一条没回调就发
    //      下一条会静默丢失(HudService 1s 内可能发 #v/#n/#d 三条)。
    //      所有指令先入队, onCharacteristicWrite 回调后再发下一条。----
    private val sendQueue = kotlin.collections.ArrayDeque<String>()
    private var writeInFlight = false

    // ---------------- 对外接口 ----------------

    /** 开始扫描并连接(幂等:已连接时忽略) */
    fun start() {
        if (state == State.CONNECTED) return
        startScan()
    }

    /** 停止一切并断开 */
    fun stop() {
        handler.removeCallbacksAndMessages(null)
        stopScanInternal()
        gatt?.let { g ->
            try {
                g.disconnect()
                g.close()
            } catch (_: SecurityException) {
            }
        }
        gatt = null
        rxChar = null
        setState(State.IDLE)
    }

    /**
     * 发送一条指令行:入队,由队列逐条写出到 RX 特征(自动追加 '
',
     * WRITE_TYPE_NO_RESPONSE)。队列满(>16 条,说明链路堵了)丢最旧的。
     * @return true = 已入队
     */
    fun sendLine(line: String): Boolean {
        if (state != State.CONNECTED || gatt == null || rxChar == null) return false
        synchronized(sendQueue) {
            if (sendQueue.size >= 16) sendQueue.removeFirst()
            sendQueue.addLast(line + "\n")
        }
        handler.post { pumpQueue() }
        return true
    }

    /** 把队首写出;同一时刻只允许一个 write 在飞,回调里再 pump */
    private fun pumpQueue() {
        if (writeInFlight || state != State.CONNECTED) return
        val g = gatt ?: return
        val rx = rxChar ?: return
        val line = synchronized(sendQueue) { sendQueue.removeFirstOrNull() } ?: return
        if (!hasConnectPermission()) {
            Log.w(TAG, "缺少 BLUETOOTH_CONNECT 权限,无法写")
            return
        }
        try {
            @Suppress("DEPRECATION")
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            rx.value = line.toByteArray(Charsets.US_ASCII)
            writeInFlight = true
            @Suppress("DEPRECATION")
            if (!g.writeCharacteristic(rx)) {
                writeInFlight = false
                Log.w(TAG, "writeCharacteristic 返回 false, 丢弃: $line")
                handler.post { pumpQueue() }
            }
        } catch (e: SecurityException) {
            writeInFlight = false
            Log.w(TAG, "写 RX 失败: ${e.message}")
        }
    }

    // ---------------- 权限助手 ----------------

    private fun hasConnectPermission(): Boolean =
        (Build.VERSION.SDK_INT < 31) ||
            (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)

    private fun canScan(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            (context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED)
        } else {
            // API 30 及以下:扫描结果依赖定位权限
            (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
        }

    // ---------------- 扫描与连接 ----------------

    private fun startScan() {
        if (state == State.CONNECTED) return
        if (!canScan()) {
            Log.w(TAG, "缺少扫描权限,等待授权后重试")
            scheduleReconnect()
            return
        }
        // Android 12+: 即使有 BLUETOOTH_SCAN 权限, 系统"位置服务"总开关关闭时
        // BLE 扫描静默返回空(小米尤其严格)。这里显式检测并提示, 不再静默超时。
        if (!isLocationServiceEnabled()) {
            Log.w(TAG, "系统定位服务已关闭, BLE 扫描不可用(请下拉通知栏打开定位)")
            handler.post { listener?.onLocationServiceOff() }
            scheduleReconnect()
            return
        }
        val adapter = btManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "蓝牙未开启,稍后重试")
            scheduleReconnect()
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            scheduleReconnect()
            return
        }
        setState(State.SCANNING)
        scanning = true
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setLegacy(false)   // 同时收 legacy 和扩展广播
            .build()
        try {
            // 不加扫描过滤,回调里手动匹配"名字含 ESP-HUD":各家广播名写法不一,手动更稳
            scanner.startScan(null, settings, scanCallback)
        } catch (e: SecurityException) {
            Log.w(TAG, "扫描失败: ${e.message}")
            scanning = false
            setState(State.IDLE)
            scheduleReconnect()
            return
        }
        handler.postDelayed({
            if (state == State.SCANNING) {
                Log.i(TAG, "扫描超时,稍后重试")
                stopScanInternal()
                scheduleReconnect()
            }
        }, SCAN_TIMEOUT_MS)
    }

    private fun stopScanInternal() {
        if (!scanning) return
        scanning = false
        try {
            btManager.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: SecurityException) {
        }
        if (state == State.SCANNING) setState(State.IDLE)
    }

    private fun scheduleReconnect() {
        handler.postDelayed({
            if (state != State.CONNECTED) startScan()
        }, RECONNECT_DELAY_MS)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name
            if (!name.isNullOrEmpty() && name.contains(TARGET_NAME, ignoreCase = true)) {
                Log.i(TAG, "发现目标: $name (${result.device.address})")
                stopScanInternal()
                connectTo(result.device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "扫描失败 code=$errorCode")
            scanning = false
            if (state == State.SCANNING) setState(State.IDLE)
            scheduleReconnect()
        }
    }

    private fun connectTo(device: BluetoothDevice) {
        try {
            // autoConnect=false + TRANSPORT_LE:HUD 场景自己管理重连节奏
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            Log.w(TAG, "连接失败: ${e.message}")
            scheduleReconnect()
        }
    }

    // ---------------- GATT 回调 ----------------

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.i(TAG, "GATT 已连接,发现服务…")
                    g.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.i(TAG, "GATT 断开(status=$status),准备重连")
                    try {
                        g.close()
                    } catch (_: SecurityException) {
                    }
                    gatt = null
                    rxChar = null
                    synchronized(sendQueue) { sendQueue.clear() }
                    writeInFlight = false
                    setState(State.IDLE)
                    scheduleReconnect()
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "服务发现失败 status=$status")
                g.disconnect()
                return
            }
            val svc = g.getService(NUS_SERVICE_UUID)
            val rx = svc?.getCharacteristic(NUS_RX_UUID)
            val tx = svc?.getCharacteristic(NUS_TX_UUID)
            if (svc == null || rx == null || tx == null) {
                Log.w(TAG, "NUS 特征缺失(服务/特征为空)")
                g.disconnect()
                return
            }
            rxChar = rx
            // 订阅 TX 通知(写 CCCD)
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                try {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                } catch (e: SecurityException) {
                    Log.w(TAG, "写 CCCD 失败: ${e.message}")
                }
            }
            // 极简处理:订阅发出后即视为可用; 队列里若有积压立即放行
            setState(State.CONNECTED)
            Log.i(TAG, "NUS 就绪,可以发送指令")
            handler.post { pumpQueue() }
        }

        /** 写完成回调(NO_RESPONSE 也会回调本地栈已发出):放行下一条 */
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeInFlight = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "写入失败 status=$status")
            }
            handler.post { pumpQueue() }
        }

        // 通知回调: 用旧签名(API 33+ 框架仍会转发到旧签名, 除非同时覆写了新签名;
        // 本工程只需旧签名, 避免 compileSdk 差异导致"overrides nothing")
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            handleNotify(characteristic.uuid, characteristic.value ?: return)
        }
    }

    // ---------------- TX 通知处理 ----------------

    private fun handleNotify(uuid: UUID, value: ByteArray) {
        if (uuid != NUS_TX_UUID) return
        val line = String(value, Charsets.US_ASCII).trim()
        if (line.isEmpty()) return
        val battery = HudProtocol.parseBatteryLine(line) ?: return
        handler.post { listener?.onBattery(battery.socPercent, battery.voltV, battery.curA) }
    }

    private fun setState(s: State) {
        state = s
        handler.post { listener?.onStateChanged(s) }
    }
}
