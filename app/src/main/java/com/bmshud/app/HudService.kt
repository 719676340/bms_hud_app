package com.bmshud.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import kotlin.math.abs

/**
 * HudService —— 前台服务,Phase 4 的"发送调度中枢"。
 *
 * 职责:
 * 1. 持有 NusBleClient(扫描/连接/发送)与 GpsSpeedSource(GPS 车速);
 * 2. 读 NotificationListenerImpl.latestNav(通知解析缓存);
 * 3. 1s 节拍 + 节流:速度变化 >1 km/h 才发 #v;转向变化才发 #n;
 *    距离变化才发 #d;行程累计变化 >0.1 km 才发 #t;时钟每逢整分钟发 #c;
 * 4. 板子每 2s 回传 #b 行 → 缓存到 companion,MainActivity 轮询展示。
 */
class HudService : Service() {

    companion object {
        private const val TAG = "HudService"
        private const val CHANNEL_ID = "hud_foreground"
        private const val NOTIF_ID = 1

        // ---- MainActivity 轮询展示用的共享状态 ----
        @Volatile var bleStateText: String = "未启动"
        @Volatile var batteryText: String = ""
        @Volatile var isRunning: Boolean = false

        /** 服务实例(运行期间非空), 供 Activity 直接发指令(电池绑定 #m) */
        @Volatile private var instance: HudService? = null

        /** 从 Activity 向板子发一条原始指令行(如 "#m,aa:bb:cc:dd:ee:ff")。
         *  @return false = 服务未启动或 BLE 未连上 */
        fun sendCommand(line: String): Boolean = instance?.ble?.sendLine(line) ?: false
    }

    private val ble = NusBleClient(this)
    private var gps: GpsSpeedSource? = null
    private val handler = Handler(Looper.getMainLooper())

    // ---- 节流状态 ----
    private var lastSpeedSent = Float.NaN
    private var lastSpeedSentMs = 0L
    private var lastTurnSent: HudProtocol.TurnDir? = null
    private var lastDistSent = -1
    private var lastClockMin = -1
    private var gpsKmh = 0f
    private var lastGpsMs = 0L          // 最后一次拿到 GPS 速度的时刻(停更 5s 判停车)

    /** 1s 节拍:节流判定后经 NusBleClient 发指令。
     *  屏幕只显示 时间/车速/电量/导航 四项(用户需求 v2), 不再发行程 #t。 */
    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()

            // GPS 停更 5s 视为停车(隧道/室内 GPS 丢失时不至于卡在 25km/h)
            if (lastGpsMs != 0L && now - lastGpsMs > 5000L) gpsKmh = 0f

            val nav = NotificationListenerImpl.latestNav

            // 速度:变化 >0.5 km/h 才发, 且至少每 3s 强制刷一次(防小幅波动卡旧值)
            val speedChanged = lastSpeedSent.isNaN() || abs(gpsKmh - lastSpeedSent) > 0.5f
            val speedStale = now - lastSpeedSentMs > 3000L
            if (speedChanged || speedStale) {
                ble.sendLine(HudProtocol.toSpeedLine(gpsKmh))
                lastSpeedSent = gpsKmh
                lastSpeedSentMs = now
            }
            // 转向/距离:有活跃导航且变化才发; 导航通知消失(用户退出导航)则发 N 清屏
            if (nav != null) {
                if (nav.turn != null && nav.turn != lastTurnSent) {
                    ble.sendLine(HudProtocol.toTurnLine(nav.turn))
                    lastTurnSent = nav.turn
                }
                if (nav.distM != null && nav.distM != lastDistSent) {
                    ble.sendLine(HudProtocol.toDistLine(nav.distM))
                    lastDistSent = nav.distM
                }
            } else if (lastTurnSent != null) {
                ble.sendLine(HudProtocol.toTurnLine(HudProtocol.TurnDir.NONE))
                lastTurnSent = null
                lastDistSent = -1
            }
            // 时钟:每分钟一次
            val minuteOfDay = (now / 60000L).toInt()
            if (minuteOfDay != lastClockMin) {
                ble.sendLine(HudProtocol.toClockLine())
                lastClockMin = minuteOfDay
            }

            handler.postDelayed(this, 1000L)
        }
    }


    override fun onCreate() {
        super.onCreate()
        // targetSdk 34:必须先 startForeground 再谈别的
        startForeground(NOTIF_ID, buildForegroundNotification())
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true

        // 1) BLE 客户端:连接状态与 #b 回传
        ble.listener = object : NusBleClient.Listener {
            override fun onStateChanged(state: NusBleClient.State) {
                bleStateText = when (state) {
                    NusBleClient.State.IDLE -> "空闲/重连中"
                    NusBleClient.State.SCANNING -> "扫描 ESP-HUD…"
                    NusBleClient.State.CONNECTED -> "已连接"
                }
            }

            override fun onBattery(socPercent: Int, voltV: Float, curA: Float) {
                batteryText = "BMS $socPercent%%  %.2fV  %.2fA".format(voltV, curA)
            }
        }
        ble.start()

        // 2) GPS 车速源
        gps = GpsSpeedSource(this)
        val ok = gps?.start(object : GpsSpeedSource.Callback {
            override fun onSpeedKmh(kmh: Float) {
                gpsKmh = kmh
                lastGpsMs = System.currentTimeMillis()
            }
        }) ?: false
        if (!ok) {
            gps = null
            Log.w(TAG, "GPS 车速源未启动(缺定位权限或 GPS 未开)")
        }

        // 3) 启动 1s 节拍
        handler.post(tick)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        gps?.stop()
        gps = null
        ble.stop()
        ble.listener = null
        isRunning = false
        bleStateText = "未启动"
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 前台服务通知(IMPORTANCE_LOW,不吵人) */
    private fun buildForegroundNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.hud_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.hud_notif_title))
            .setContentText(getString(R.string.hud_notif_text))
            .setOngoing(true)
            .build()
    }
}
