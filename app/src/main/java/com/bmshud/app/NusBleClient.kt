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
 *
 * v0.7 MTU 协商(docs/PROTOCOL_V2.md §3, Android GATT 同一时刻仅允许一个操作, 时序死规定):
 *   onServicesDiscovered 成功 → 只记 rx/tx 特征 + requestMtu(185) 即 return(不订阅);
 *   onMtuChanged → 记 effectiveMtu(status 失败也记实际值, 非法值保底 23)
 *                → 再订阅 CCCD + setState(CONNECTED);
 *   兜底: requestMtu 后挂 2s 定时器, 届时仍未 CONNECTED(个别机型不回调)按 23 走订阅
 *   路径 —— mtuFlowDone 标志保证"回调/兜底"双路幂等, 只执行一次订阅+CONNECTED。
 *   CONNECTED 延后到 MTU 流程完成 → 位图分片等大行发送时 MTU 必已就绪;
 *   CONNECTED 前 sendLine 一律 false(老行为不变)。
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

        /** MTU 协商请求值:185 → 位图 27B/片时空中载荷 58B,余量充足;协商失败按 23 兜底 */
        private const val MTU_REQUEST = 185

        /** requestMtu 后等待 onMtuChanged 的兜底时限(个别机型受理后不回调) */
        private const val MTU_FALLBACK_MS = 2000L

        /** 发送队列容量(v0.7 16→128):全量位图一个 tick 连续入队 #G + 19~64 条 #g + #p
         *  (MTU23 时 66 条),16 必丢;满丢最旧策略不变。 */
        private const val SEND_QUEUE_CAPACITY = 128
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

    /** TX 特征(v0.7):onServicesDiscovered 时记下,MTU 流程收尾时用它订阅通知 */
    private var txChar: BluetoothGattCharacteristic? = null
    private var scanning = false

    // ---- v0.7 MTU 协商状态 ----
    /**
     * 协商完成的实际 MTU(单次 write 空中载荷上限 = effectiveMtu - 3 字节)。
     * 默认 23:未协商完成前不允许按更大 MTU 发送(PROTOCOL_V2 §3 铁律)。
     * 断开/stop 后复位为 23,新连接必须重新协商。
     */
    @Volatile
    var effectiveMtu: Int = 23
        private set

    /** MTU 流程收尾幂等标志:onMtuChanged 与 2s 兜底双路只走一次订阅+CONNECTED */
    private val mtuLock = Any()
    private var mtuFlowDone = false

    /** requestMtu 后 2s 仍未收到 onMtuChanged 时的兜底任务(断开/收尾时取消) */
    private var mtuFallbackTask: Runnable? = null

    // ---- 发送队列:Android BLE 同一时刻只能挂一个 write, 上一条没回调就发
    //      下一条会静默丢失(HudService 1s 内可能发 #v/#n/#d 三条)。
    //      所有指令先入队, onCharacteristicWrite 回调后再发下一条。
    //      v0.7 容量 16→128:全量位图(#G+19~64 条 #g+#p, MTU23 时 66 条)须与
    //      常规指令共存于队列, 16 必丢; 满丢最旧策略不变。----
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
        txChar = null
        // MTU 协商状态复位(兜底定时器已被上面的 removeCallbacksAndMessages 清掉, 这里清引用)
        cancelMtuFallback()
        synchronized(mtuLock) { mtuFlowDone = false }
        effectiveMtu = 23
        setState(State.IDLE)
    }

    /**
     * 发送一条指令行:入队,由队列逐条写出到 RX 特征(自动追加 '\n',
     * WRITE_TYPE_NO_RESPONSE)。队列满(≥[SEND_QUEUE_CAPACITY] 条,说明链路堵了)丢最旧的。
     * v0.7 容量 16→128:全量位图一个 tick 要连续入队 #G + 19~64 条 #g + #p
     * (MTU23 时 66 条),16 必丢;满丢最旧策略不变。
     * @return true = 已入队;未 CONNECTED / MTU 流程未完成一律 false(调用方自查)
     */
    fun sendLine(line: String): Boolean {
        if (state != State.CONNECTED || gatt == null || rxChar == null) return false
        synchronized(sendQueue) {
            if (sendQueue.size >= SEND_QUEUE_CAPACITY) sendQueue.removeFirst()
            sendQueue.addLast(line + "\n")
        }
        handler.post { pumpQueue() }
        return true
    }

    /** 当前发送队列长度(v0.10: 协议 v3 彩色位图跨拍发送按"容量-队列-4"算配额) */
    fun queuedCount(): Int = synchronized(sendQueue) { sendQueue.size }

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
                    txChar = null
                    // MTU 协商状态复位: 新连接必须重新协商, 复位前按 23 兜底
                    cancelMtuFallback()
                    synchronized(mtuLock) { mtuFlowDone = false }
                    effectiveMtu = 23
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
            txChar = tx
            // v0.7 MTU 协商(PROTOCOL_V2 §3):服务发现成功后【只】发起 requestMtu 即返回,
            // 不在这里订阅 —— Android GATT 同一时刻仅允许一个操作, MTU 请求在途时写
            // CCCD 会被栈丢弃或行为未定义。订阅+CONNECTED 延后到 onMtuChanged(或 2s 兜底)。
            synchronized(mtuLock) { mtuFlowDone = false }
            val requested = try {
                g.requestMtu(MTU_REQUEST)
            } catch (e: SecurityException) {
                Log.w(TAG, "requestMtu 异常: ${e.message}")
                false
            }
            if (!requested) {
                // 同步受理失败(不会回调 onMtuChanged): 按当前 effectiveMtu(=23)直接走订阅路径
                Log.w(TAG, "requestMtu 未受理, 按 MTU=$effectiveMtu 继续(订阅+CONNECTED)")
                finishMtuFlow(g)
                return
            }
            // 兜底: 个别机型 requestMtu 受理后不回调 onMtuChanged, 2s 后仍未 CONNECTED
            // 就按当前 effectiveMtu(默认 23)走订阅路径。幂等由 mtuFlowDone 标志保证,
            // 回调与兜底双路只会执行一次 finishMtuFlow。
            val fallback = Runnable {
                if (g === gatt && state != State.CONNECTED && !isMtuFlowDone()) {
                    Log.w(TAG, "onMtuChanged ${MTU_FALLBACK_MS / 1000}s 未回调(个别机型), 按 MTU=$effectiveMtu 继续订阅")
                    finishMtuFlow(g)
                }
            }
            mtuFallbackTask = fallback
            handler.postDelayed(fallback, MTU_FALLBACK_MS)
        }

        /** MTU 协商回调: 记录实际 MTU(status 失败也记实际值, 非法值保底 23), 再走订阅+CONNECTED */
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== gatt) return   // 旧连接的迟到回调, 忽略
            effectiveMtu = if (mtu < 23) 23 else mtu
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "MTU 协商失败 status=$status, 按实际值 mtu=$effectiveMtu 继续")
            }
            Log.i(TAG, "MTU 协商完成: effectiveMtu=$effectiveMtu")
            finishMtuFlow(g)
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

    // ---------------- MTU 流程收尾(订阅 + CONNECTED, 幂等) ----------------

    /** 流程是否已完成(线程安全读) */
    private fun isMtuFlowDone(): Boolean = synchronized(mtuLock) { mtuFlowDone }

    /** 抢占收尾权(线程安全 check-and-set): 返回 false 表示另一路已收尾, 本路直接放弃 */
    private fun tryEnterMtuFinish(): Boolean = synchronized(mtuLock) {
        if (mtuFlowDone) false else {
            mtuFlowDone = true
            true
        }
    }

    /** 取消 2s 兜底任务(收尾成功/断开/stop 时) */
    private fun cancelMtuFallback() {
        mtuFallbackTask?.let { handler.removeCallbacks(it) }
        mtuFallbackTask = null
    }

    /**
     * MTU 流程收尾: 订阅 TX 通知(写 CCCD)→ 置 CONNECTED。
     * onMtuChanged 正常路径与 2s 兜底路径都会进这里, mtuFlowDone 保证只执行一次。
     */
    private fun finishMtuFlow(g: BluetoothGatt) {
        if (!tryEnterMtuFinish()) return
        cancelMtuFallback()
        val tx = txChar
        if (tx == null) {
            // 理论不可达(只有 onServicesDiscovered 找到特征后才会发起 MTU 流程);
            // 若断开清理竞态到这里, 放弃订阅, 等重连流程重来
            Log.w(TAG, "MTU 收尾时 TX 特征已缺失(连接可能已被清理), 放弃订阅")
            return
        }
        try {
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "订阅 TX 失败: ${e.message}")
        }
        // 沿 v0.6 极简处理: 订阅发出后即视为可用; 队列里若有积压立即放行
        setState(State.CONNECTED)
        Log.i(TAG, "NUS 就绪, effectiveMtu=$effectiveMtu")
        handler.post { pumpQueue() }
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
