package com.bmshud.app

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * NotificationListenerImpl —— 系统通知监听服务。
 *
 * 用户在「通知使用权」页授权后,系统把所有通知回调到这里;
 * 只关心高德/百度的导航通知:喂给 NavNotificationParser,解析结果缓存到
 * companion 的 latestNav,HudService 的 1s 节拍统一读取,互不加锁。
 */
class NotificationListenerImpl : NotificationListenerService() {

    companion object {
        private const val TAG = "NotifListener"

        /** 最新一次解析结果(null = 无活跃导航通知),HudService/MainActivity 随时可读 */
        @Volatile
        var latestNav: NavNotificationParser.NavInfo? = null
            private set
    }

    override fun onListenerConnected() {
        Log.i(TAG, "通知监听已连接")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()
        val text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
        val nav = NavNotificationParser.parse(
            sbn.packageName, title, text, System.currentTimeMillis()
        )
        if (nav != null) {
            latestNav = nav
            Log.d(TAG, "导航通知: $nav")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // 导航结束(通知被移除):清掉缓存,避免 HUD 卡在旧箭头/旧距离上
        val nav = latestNav ?: return
        if (nav.sourcePackage == sbn.packageName) {
            latestNav = null
            Log.d(TAG, "导航通知移除,清空导航状态")
        }
    }
}
