package com.bmshud.app

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * NotificationListenerImpl —— 系统通知监听服务。
 *
 * 用户在「通知使用权」页授权后,系统把所有通知回调到这里;
 * 只关心高德/百度的导航通知:喂给 NavNotificationParser,解析结果缓存到
 * companion 的 latestNav,HudService 的 1s 节拍统一读取,互不加锁。
 *
 * 校准期调试(v0.4): 不管解析成功与否,只要来自导航 App 就把原文记到
 * lastRawText(最多 8 条环形), MainActivity 显示出来 —— 这样能区分
 * "没收到通知" / "收到了但正则没匹配上" 两种失败, 是校准正则的唯一依据。
 */
class NotificationListenerImpl : NotificationListenerService() {

    companion object {
        private const val TAG = "NotifListener"

        /** 两路导航数据源(自建导航 SDK / 通知监听)的统一轻量载体:
         *  HudService 的节拍只认这个形状, 不关心数据从哪来 */
        data class NavInfoLite(val turn: HudProtocol.TurnDir?, val distM: Int?)

        /** 最新一次解析结果(null = 无活跃导航通知),HudService/MainActivity 随时可读 */
        @Volatile
        var latestNav: NavNotificationParser.NavInfo? = null
            private set

        /** 校准调试: 最近收到的导航 App 通知原文(环形 8 条, 最新在[0])。
         *  每条格式 "[hh:mm:ss] pkg缩写 | T:title | S:subText | X:text | B:bigText | => 解析结果 */
        @Volatile
        var recentRaw: List<String> = emptyList()
            private set

        /** 通知监听是否已被系统连接(授权成功的标志, MainActivity 据此提示) */
        @Volatile
        var listenerConnected: Boolean = false
            private set
    }

    override fun onListenerConnected() {
        listenerConnected = true
        Log.i(TAG, "通知监听已连接")
    }

    override fun onListenerDisconnected() {
        listenerConnected = false
        Log.i(TAG, "通知监听已断开")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        val title = cs(extras.getCharSequence(Notification.EXTRA_TITLE))
        val text = cs(extras.getCharSequence(Notification.EXTRA_TEXT))
        // 高德的转向/距离常在 bigText(展开视图)或 subText(副标题)里, 校准期全部读出来
        val bigText = cs(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        val subText = cs(extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        val infoText = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()
        val summary = cs(extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))

        val pkg = sbn.packageName ?: ""
        val isNavApp = pkg in NavNotificationParser.NAV_PACKAGES_PUB
        if (!isNavApp) return   // 非导航 App 的通知不碰(隐私: 只处理白名单包名)

        val nav = NavNotificationParser.parse(pkg, title, text, System.currentTimeMillis())
        // 若 text 里没解到, 用 bigText 再试一次(很多 App 把正文放 bigText, text 只是摘要)
        val nav2 = if (nav == null && bigText != null)
            NavNotificationParser.parse(pkg, title, bigText, System.currentTimeMillis()) else nav
        val finalNav = nav ?: nav2
        if (finalNav != null) {
            latestNav = finalNav
            Log.d(TAG, "导航通知: $finalNav")
        }

        // 校准记录: 原文 + 各字段 + 解析结果, 一行一条
        recordRaw(
            "[${timeStr()}] ${pkg.substringAfterLast('.')} | " +
            "T:${title.orEmpty()} | S:${subText.orEmpty()} | " +
            "X:${text.orEmpty()} | B:${bigText.orEmpty()} | " +
            "I:${infoText.orEmpty()} | " +
            "=> ${finalNav?.let { "${it.turn?.name ?: "-"} / ${it.distM ?: "-"}m" } ?: "未解析"}"
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // 导航结束(通知被移除):清掉缓存,避免 HUD 卡在旧箭头/旧距离上
        val nav = latestNav ?: return
        if (nav.sourcePackage == sbn.packageName) {
            latestNav = null
            Log.d(TAG, "导航通知移除,清空导航状态")
        }
    }

    private fun cs(c: CharSequence?): String? = c?.toString()?.takeIf { it.isNotBlank() }

    private fun timeStr(): String {
        val c = java.util.Calendar.getInstance()
        return "%02d:%02d:%02d".format(c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE), c.get(java.util.Calendar.SECOND))
    }

    private fun recordRaw(line: String) {
        recentRaw = (listOf(line) + recentRaw).take(8)
        Log.d(TAG, "RAW: $line")
    }
}
