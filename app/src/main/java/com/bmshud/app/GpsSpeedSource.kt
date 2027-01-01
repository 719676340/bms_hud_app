package com.bmshud.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.util.Log

/**
 * GpsSpeedSource —— 系统定位取 GPS 车速。
 * location.speed 单位是 m/s,×3.6 = km/h。
 * 有意不引 Google Play Services:保持零依赖、真机即跑。
 */
class GpsSpeedSource(private val context: Context) {

    interface Callback {
        /** GPS 速度回调(km/h,主线程) */
        fun onSpeedKmh(kmh: Float)
    }

    private var lm: LocationManager? = null
    private var listener: LocationListener? = null

    /** 启动 GPS 速度回调(1s 周期)。定位权限未授予或 GPS 未开时返回 false */
    fun start(cb: Callback): Boolean {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "缺少定位权限,GPS 车速不可用")
            return false
        }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            Log.w(TAG, "GPS 未开启,车速不可用(系统设置里打开定位)")
            return false
        }
        val l = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                // m/s → km/h;隧道/冷启动时 speed 可能异常,夹一下
                val kmh = location.speed * 3.6f
                cb.onSpeedKmh(if (kmh.isFinite() && kmh > 0f) kmh else 0f)
            }
        }
        // 1s 周期、距离阈值 0:HUD 车速只求顺滑,不求省电
        manager.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, 1000L, 0f, l, Looper.getMainLooper()
        )
        lm = manager
        listener = l
        return true
    }

    fun stop() {
        val l = listener ?: return
        try {
            lm?.removeUpdates(l)
        } catch (_: SecurityException) {
            // 权限被中途撤销:忽略,反正 stop 了
        }
        lm = null
        listener = null
    }

    companion object {
        private const val TAG = "GpsSpeedSource"
    }
}
