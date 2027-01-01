package com.bmshud.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.ListView
import android.widget.SimpleAdapter
import android.widget.TextView
import android.widget.Toast

/**
 * MainActivity —— 极简控制台:状态轮询 + 授权跳转 + 服务开关 + **电池选择**。
 * 刻意不用 AppCompat/任何第三方库:纯 android.app.Activity + SimpleAdapter。
 *
 * 电池选择流程(Phase 3.5):
 *   点"扫描周围电池" -> BmsScanner 扫 12s 列出所有 BMS 广播(按品牌分类, 信号排序)
 *   -> 点一项 -> 通过 NusBleClient 发 "#m,<mac>" 给板子 -> 板子存 NVS 并只连这块
 *   发送前提: 推送服务已启动且 BLE 已连上 ESP-HUD(否则提示先启动服务)。
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var bindStatusView: TextView
    private lateinit var scanBtn: Button
    private lateinit var unbindBtn: Button
    private lateinit var listView: ListView
    private lateinit var navDebugView: TextView
    private val uiHandler = Handler(Looper.getMainLooper())
    private lateinit var scanner: BmsScanner

    /** 当前列表数据(点击时按 position 取) */
    private var candidates: List<BmsScanner.Candidate> = emptyList()

    /** 本地记住绑定(仅用于显示; 真值在板子 NVS) */
    private var boundAddr: String? = null
    private var boundName: String? = null

    private val prefs by lazy { getSharedPreferences("bms_hud_app", MODE_PRIVATE) }

    /** 1s 轮询 HudService companion 状态,刷 UI */
    private val refreshUi = object : Runnable {
        override fun run() {
            statusView.text = buildString {
                append("BLE: ${HudService.bleStateText}")
                if (HudService.gpsText.isNotEmpty()) {
                    append("\n${HudService.gpsText}")
                }
                if (HudService.batteryText.isNotEmpty()) {
                    append("\n${HudService.batteryText}")
                }
            }
            toggleBtn.setText(
                if (HudService.isRunning) R.string.btn_toggle_stop else R.string.btn_toggle_start
            )
            scanBtn.setText(
                if (scanner.isScanning()) R.string.btn_scan_stop else R.string.btn_scan_battery
            )
            renderNavDebug()
            uiHandler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusView = findViewById(R.id.tvStatus)
        toggleBtn = findViewById(R.id.btnToggle)
        bindStatusView = findViewById(R.id.tvBindStatus)
        scanBtn = findViewById(R.id.btnScanBattery)
        val testNavBtn = findViewById<Button>(R.id.btnTestNav)
        val testClearBtn = findViewById<Button>(R.id.btnTestClear)
        unbindBtn = findViewById(R.id.btnUnbind)
        listView = findViewById(R.id.listBattery)
        navDebugView = findViewById(R.id.tvNavDebug)
        scanner = BmsScanner(this)

        // 跳系统「通知使用权」授权页,需用户手动勾选本应用
        findViewById<Button>(R.id.btnListener).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        // 服务开关
        toggleBtn.setOnClickListener {
            if (HudService.isRunning) {
                stopService(Intent(this, HudService::class.java))
            } else {
                requestRuntimePermissions()
                startForegroundService(Intent(this, HudService::class.java))
            }
        }

        // 自建导航入口(高德导航 SDK)
        findViewById<Button>(R.id.btnNavi).setOnClickListener {
            startActivity(android.content.Intent(this, NaviActivity::class.java))
        }

        // 电池扫描
        scanner.listener = object : BmsScanner.Listener {
            override fun onListChanged(list: List<BmsScanner.Candidate>) {
                candidates = list
                renderList()
            }
            override fun onScanStopped() {
                renderList()
            }
        }
        scanBtn.setOnClickListener {
            if (scanner.isScanning()) {
                scanner.stop()
            } else {
                // 先确认权限, 不足直接指引(比扫描静默失败友好)
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ||
                    (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)) {
                    Toast.makeText(this, R.string.err_no_permission, Toast.LENGTH_LONG).show()
                    requestRuntimePermissions()
                    return@setOnClickListener
                }
                scanner.start()
            }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            val c = candidates.getOrNull(position) ?: return@setOnItemClickListener
            bindTo(c)
        }
        unbindBtn.setOnClickListener { unbind() }

        // 板子显示端测试: 直接发转向/距离指令(不依赖高德, 验证 HUD 页渲染链路)
        testNavBtn.setOnClickListener {
            if (!HudService.isRunning || !HudService.sendCommand("#n,R") ||
                !HudService.sendCommand("#d,120")) {
                Toast.makeText(this, R.string.err_ble_not_connected, Toast.LENGTH_LONG).show()
            }
        }
        testClearBtn.setOnClickListener {
            HudService.sendCommand("#n,N")
            HudService.sendCommand("#d,0")
        }

        // 恢复本地显示的绑定(真值在板子)
        boundAddr = prefs.getString("bind_addr", null)
        boundName = prefs.getString("bind_name", null)
        renderBindStatus()
        renderList()

        requestRuntimePermissions()
        uiHandler.post(refreshUi)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        scanner.stop()
        super.onDestroy()
    }

    /** 把选定电池的 MAC 发给板子("#m,<mac>"),板子存 NVS 后只连这块 */
    private fun bindTo(c: BmsScanner.Candidate) {
        if (!HudService.isRunning) {
            Toast.makeText(this, R.string.err_service_not_running, Toast.LENGTH_LONG).show()
            return
        }
        // 板子解析接受 aa:bb:cc:dd:ee:ff(Android 地址即此格式,大小写不敏感)
        val ok = HudService.sendCommand("#m,${c.address}")
        if (ok) {
            boundAddr = c.address
            boundName = c.name
            prefs.edit().putString("bind_addr", c.address).putString("bind_name", c.name).apply()
            renderBindStatus()
            scanner.stop()
            Toast.makeText(this, R.string.bind_sent, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, R.string.err_ble_not_connected, Toast.LENGTH_LONG).show()
        }
    }

    /** 解绑: 发 "#m,0" */
    private fun unbind() {
        if (!HudService.isRunning) {
            Toast.makeText(this, R.string.err_service_not_running, Toast.LENGTH_LONG).show()
            return
        }
        if (HudService.sendCommand("#m,0")) {
            boundAddr = null
            boundName = null
            prefs.edit().remove("bind_addr").remove("bind_name").apply()
            renderBindStatus()
            Toast.makeText(this, R.string.unbind_sent, Toast.LENGTH_SHORT).show()
        }
    }

    /** 校准面板: 监听状态 + 当前解析 + 最近 8 条通知原文 */
    private fun renderNavDebug() {
        val sb = StringBuilder()
        sb.append(getString(
            if (NotificationListenerImpl.listenerConnected) R.string.nav_listener_on
            else R.string.nav_listener_off
        ))
        val nav = NotificationListenerImpl.latestNav
        sb.append('\n').append(
            if (nav == null) getString(R.string.nav_current_none)
            else getString(R.string.nav_current_fmt, nav.turn?.name ?: "-", nav.distM ?: 0)
        )
        val raw = NotificationListenerImpl.recentRaw
        if (raw.isEmpty()) {
            sb.append('\n').append(getString(R.string.nav_debug_empty))
        } else {
            for (line in raw) sb.append('\n').append(line)
        }
        navDebugView.text = sb
    }

    private fun renderBindStatus() {
        bindStatusView.text = if (boundAddr != null) {
            getString(R.string.bind_status_fmt, boundName ?: "?", boundAddr)
        } else {
            getString(R.string.bind_status_none)
        }
    }

    /** 用 SimpleAdapter 渲染候选列表(每项: 名字 [品牌] RSSI / MAC) */
    private fun renderList() {
        // 注意必须是可变列表: 旧代码 data.toMutableList().add(...) 返回的新列表
        // 被直接丢弃, 空态提示行从未真正进过 adapter(列表一直空白无声)
        val data = candidates.map { c ->
            mapOf(
                "line1" to "${c.name}  [${c.brand.label}]  ${c.rssi}dBm",
                "line2" to c.address
            )
        }.toMutableList()
        if (data.isEmpty()) {
            // 空列表提示(扫描中/扫描完 0 条共用): 原理是板子 BLE Central 连上电池后
            // 电池即停止广播, 手机必然扫不到 —— 单电池场景根本无需扫描, 板子会自动连;
            // 多电池场景要先断开板子电源让电池恢复广播。文案见 R.string.list_empty,
            // 扫描 12s 超时回调 onScanStopped -> renderList() 也走这里, 同样提示。
            data.add(mapOf(
                "line1" to getString(if (scanner.isScanning()) R.string.list_scanning else R.string.list_empty),
                "line2" to ""
            ))
        }
        val adapter = SimpleAdapter(
            this, data, android.R.layout.simple_list_item_2,
            arrayOf("line1", "line2"),
            intArrayOf(android.R.id.text1, android.R.id.text2)
        )
        listView.adapter = adapter
    }

    /** 按系统版本请求运行时权限(重复请求无害,已授权的被过滤) */
    private fun requestRuntimePermissions() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            wanted += Manifest.permission.BLUETOOTH_CONNECT
            wanted += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        wanted += Manifest.permission.ACCESS_FINE_LOCATION
        // Android 10+: 后台持续定位要单独授权(前台服务 type=location 时可先不给, 但给了更稳)
        if (Build.VERSION.SDK_INT >= 29) wanted += Manifest.permission.ACCESS_BACKGROUND_LOCATION
        val missing = wanted.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }
}
