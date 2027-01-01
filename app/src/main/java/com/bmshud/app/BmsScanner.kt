package com.bmshud.app

import android.Manifest
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * BmsScanner —— 扫描周围所有 BMS 电池保护板的 BLE 广播, 按**品牌规则**分类,
 * 供用户在列表里选定自己的电池(解决"路上很多电池保护板蓝牙, 随意连不对")。
 *
 * 品牌规则与板子固件 ble_bms.cpp 的 s_brands 表逐字一致(来源 aiobmsble):
 *   JBD  : 名含 "JBD"  或 服务 UUID 含 "ff00"
 *   JK   : 服务 UUID 含 "ffe0"
 *   Daly : 名含 "DL-" 或 "JHB-"
 *   ANT  : 名含 "ANT"
 *
 * 只做"扫描+分类+列表", 不连接; 连接由板子自己做(板子收到 #m 后只连该 MAC)。
 */
class BmsScanner(private val context: Context) {

    companion object {
        private const val TAG = "BmsScanner"
        private const val SCAN_TIMEOUT_MS = 12000L

        /** 品牌枚举: 顺序与板子 BLE_BMS_BRAND_* 一致 */
        enum class Brand(val label: String) {
            JBD("JBD"), JK("JK"), DALY("Daly"), ANT("ANT"), UNKNOWN("?")
        }

        /** 与板子固件过滤表一致的品牌判定(名字 + 服务 UUID) */
        fun classify(name: String?, serviceUuids: List<String>?): Brand {
            val n = name?.uppercase() ?: ""
            val svcs = serviceUuids?.map { it.lowercase() } ?: emptyList()
            fun svcHas(sub: String) = svcs.any { it.contains(sub) }
            return when {
                n.contains("JBD") || svcHas("ff00") -> Brand.JBD
                svcHas("ffe0") -> Brand.JK
                n.contains("DL-") || n.contains("JHB-") -> Brand.DALY
                n.contains("ANT") -> Brand.ANT
                else -> Brand.UNKNOWN
            }
        }
    }

    /** 一个候选电池 */
    data class Candidate(
        val address: String,       // "AA:BB:CC:DD:EE:FF"(Android 给的是大写冒号格式)
        val name: String,
        val brand: Brand,
        val rssi: Int,
        val lastSeenMs: Long
    )

    interface Listener {
        /** 列表有更新(主线程回调), 按信号强度降序 */
        fun onListChanged(list: List<Candidate>)
        fun onScanStopped()
    }

    var listener: Listener? = null
    private val handler = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, Candidate>()   // key = address
    @Volatile private var scanning = false

    /** 是否正在扫描 */
    fun isScanning(): Boolean = scanning

    /** 开始扫描(持续到 stop() 或 12s 超时); 权限不足直接回调 onScanStopped */
    fun start() {
        if (scanning) return
        if (!canScan()) {
            Log.w(TAG, "缺少扫描权限")
            handler.post { listener?.onScanStopped() }
            return
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            Log.w(TAG, "蓝牙未开启")
            handler.post { listener?.onScanStopped() }
            return
        }
        found.clear()
        scanning = true
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, callback)
        } catch (e: SecurityException) {
            Log.w(TAG, "扫描失败: ${e.message}")
            scanning = false
            handler.post { listener?.onScanStopped() }
            return
        }
        handler.postDelayed({
            if (scanning) stop()
        }, SCAN_TIMEOUT_MS)
    }

    /** 停止扫描 */
    fun stop() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacksAndMessages(null)
        try {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager)
                .adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: SecurityException) {
        }
        handler.post { listener?.onScanStopped() }
    }

    private fun canScan(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val rec = result.scanRecord ?: return
            val name = rec.deviceName ?: (try { result.device.name } catch (_: SecurityException) { null })
            val uuids = rec.serviceUuids?.map { it.uuid.toString() }
            val brand = classify(name, uuids)
            if (brand == Brand.UNKNOWN) return   // 不是 BMS 广播, 忽略
            val addr = result.device.address
            val rssi = result.rssi
            // 更新或新增(保留首次发现时刻, 刷新 RSSI)
            val prev = found[addr]
            found[addr] = Candidate(
                address = addr,
                name = name ?: "(无名)",
                brand = brand,
                rssi = rssi,
                lastSeenMs = prev?.lastSeenMs ?: System.currentTimeMillis()
            )
            publish()
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "扫描失败 code=$errorCode")
            scanning = false
            handler.post { listener?.onScanStopped() }
        }
    }

    /** 按信号强度降序发布列表 */
    private fun publish() {
        val list = found.values.sortedByDescending { it.rssi }
        handler.post { listener?.onListChanged(list) }
    }
}
