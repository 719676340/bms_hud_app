package com.bmshud.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import android.util.Log
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.location.AMapLocationListener

/**
 * AmapSpeedSource —— 高德定位 SDK 取车速(替代 GpsSpeedSource 的纯 GPS 方案)。
 *
 * 为什么用高德定位 SDK(用户决定, 自用体验账号):
 *   纯 GPS 在低速(<10km/h)多普勒噪声大、隧道/高楼间丢星、冷启动慢 30s。
 *   高德定位做了 GPS+基站+WiFi+传感器融合, 隧道里靠惯性维持, 冷启动用网络定位
 *   先给粗值, 速度平滑得多。接口与 GpsSpeedSource 完全一致, HudService 只换类名。
 *
 * 用法前提:
 *   1) Manifest 已声明 com.amap.api.v2.apikey(高德控制台申请, 绑定包名+SHA1);
 *   2) 定位权限已授予(ACCESS_FINE_LOCATION); 后台持续定位需 ACCESS_BACKGROUND_LOCATION;
 *   3) 隐私合规: 高德 SDK 要求在用户同意隐私政策后再调 updatePrivacyShow/Agree。
 *      本 App 自用, 在 start() 里直接声明已同意(真实发布需弹窗)。
 */
class AmapSpeedSource(private val context: Context) {

    interface Callback {
        /** 速度回调(km/h,主线程); accuracyM 为水平精度(米,越小越好) */
        fun onSpeedKmh(kmh: Float, accuracyM: Float)
    }

    private var client: AMapLocationClient? = null
    private var listener: AMapLocationListener? = null

    /** 启动连续定位(1s 周期)。权限未授予返回 false */
    fun start(cb: Callback): Boolean {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "缺少定位权限, 高德定位不可用")
            return false
        }
        // 隐私合规接口(高德 SDK 6.x 强制): 必须在创建客户端前调用, 否则定位静默失败
        try {
            AMapLocationClient.updatePrivacyShow(context, true, true)
            AMapLocationClient.updatePrivacyAgree(context, true)
        } catch (e: Exception) {
            Log.w(TAG, "隐私接口调用异常(旧版 SDK 无此方法): ${e.message}")
        }
        val c = try {
            AMapLocationClient(context)
        } catch (e: Exception) {
            Log.e(TAG, "创建定位客户端失败: ${e.message}")
            return false
        }
        val opt = AMapLocationClientOption().apply {   // 公开构造器只有无参版; (context) 重载是 protected
            // 车载 HUD 场景: 高精度 + 连续定位 + 1s 周期, 不省电
            locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy   // 高德官方拼写(Hight), 非 High
            interval = 1000L                     // 1s 一次
            isOnceLocation = false               // 持续定位
            isNeedAddress = false                // 不要地址反解析(省流量省时间)
            isLocationCacheEnable = true         // 允许缓存加速冷启动
            isMockEnable = false                 // 禁止模拟位置(防作弊, 也防开发者选项干扰)
            setSensorEnable(true)                 // 用传感器辅助(隧道/高架下惯性推算)
            isGpsFirst = true                    // GPS 优先(车速以多普勒为准, 比网络定位准)
            gpsFirstTimeout = 8000L              // 8s 内等 GPS, 超时用网络定位
            httpTimeOut = 15000L
        }
        c.setLocationOption(opt)
        val l = AMapLocationListener { loc ->
            if (loc.errorCode != 0) {
                // 定位失败: 不回调速度, HudService 的 5s 停更保护会自动归零
                Log.w(TAG, "定位失败 code=${loc.errorCode} info=${loc.locationDetail}")
                return@AMapLocationListener
            }
            // loc.speed 单位 m/s; 有速度且精度可接受才用, 否则 0
            val kmh = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
            val acc = if (loc.hasAccuracy()) loc.accuracy else 999f
            cb.onSpeedKmh(if (kmh.isFinite() && kmh >= 0f) kmh else 0f, acc)
        }
        c.setLocationListener(l)
        c.startLocation()
        client = c
        listener = l
        Log.i(TAG, "高德定位已启动(1s, 传感器辅助, GPS 优先)")
        return true
    }

    fun stop() {
        client?.stopLocation()
        client?.onDestroy()
        client = null
        listener = null
    }

    companion object {
        private const val TAG = "AmapSpeedSource"
    }
}
