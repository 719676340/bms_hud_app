package com.bmshud.app

import android.content.Context
import android.util.Log
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.navi.AMapNavi
import com.amap.api.navi.AMapNaviListener
import com.amap.api.navi.NaviSetting
import com.amap.api.navi.model.NaviLatLng

/**
 * NaviController —— 自建导航核心(高德导航 SDK 9.5.0, 纯数据模式无地图 UI)。
 *
 * API 全部按官方 javadoc 逐字核对(a.amap.com Android_Navi_Doc), 关键点:
 *   - 隐私合规在 NaviSetting(非 AMapNavi), 必须最先调;
 *   - calculateRideRoute(from, to) 简洁重载(骑行);
 *   - startNavi(1) 参数是 int(1=实时 2=模拟), 不是枚举;
 *   - 监听回调: onNaviInfoUpdate(NaviInfo) 参数类是 NaviInfo(不是 AMapNaviInfo);
 *   - SDK 没有 AMapNaviAdapter 适配类(那是官方 demo 自建的), 所以这里完整
 *     实现 AMapNaviListener 全部方法(大多数为空实现)。
 */
object NaviController {

    private const val TAG = "NaviController"

    /** 一帧导航状态(HudService 读取) */
    data class NaviState(
        val active: Boolean,
        val turnCode: String,       // "L"/"R"/"F"/"N"
        val distM: Int?,            // 距下一转向(米), null=未知
        val speedKmh: Float,
        val iconRaw: Int            // 原始 iconType(校准日志用)
    )

    @Volatile var latest: NaviState = NaviState(false, "N", null, 0f, -1)
        private set

    private var navi: AMapNavi? = null
    private var locClient: AMapLocationClient? = null
    private var lastLoc: NaviLatLng? = null
    private var initialized = false
    private var startPending: NaviLatLng? = null   // 等定位后自动开始的目的地

    /** 初始化(幂等): 隐私合规 + 实例 + 定位。成功返回 true */
    fun init(context: Context): Boolean {
        if (initialized) return true
        return try {
            // 高德 8.1.0+ 强制隐私接口(NaviSetting), 不调则 SDK 静默不工作
            NaviSetting.updatePrivacyShow(context, true, true)
            NaviSetting.updatePrivacyAgree(context, true)
            navi = AMapNavi.getInstance(context)   // 可能抛 AMapException
            navi?.addAMapNaviListener(naviListener)
            startLocation(context.applicationContext)
            initialized = true
            Log.i(TAG, "导航 SDK 初始化完成")
            true
        } catch (e: Exception) {
            Log.e(TAG, "导航 SDK 初始化失败: ${e.message}")
            false
        }
    }

    /** 搜索并选定终点后调: 先算路(骑行), 成功自动 startNavi */
    fun startRideRoute(dest: NaviLatLng) {
        val n = navi ?: return
        val from = lastLoc
        if (from == null) {
            startPending = dest
            Log.w(TAG, "等待定位后自动算路...")
            return
        }
        latest = latest.copy(active = false, turnCode = "N", distM = null, iconRaw = -1)
        val ok = try {
            n.calculateRideRoute(from, dest)
        } catch (e: Exception) {
            Log.e(TAG, "算路调用异常: ${e.message}")
            false
        }
        Log.i(TAG, "算路请求: from=$from to=$dest -> $ok")
    }

    /** 停止导航并复位状态 */
    fun stop() {
        try {
            navi?.stopNavi()
        } catch (e: Exception) {
            Log.w(TAG, "stopNavi: ${e.message}")
        }
        latest = NaviState(false, "N", null, latest.speedKmh, -1)
        Log.i(TAG, "导航已停止")
    }

    fun isNavigating(): Boolean = latest.active

    /** 释放资源(不再使用时调; 平时保持实例复用) */
    fun destroy() {
        try {
            navi?.stopNavi()
            navi?.removeAMapNaviListener(naviListener)
            AMapNavi.destroy()
        } catch (_: Exception) {
        }
        navi = null
        initialized = false
    }

    // ---------------- 定位(拿当前坐标做起点 + 备用速度) ----------------

    private fun startLocation(context: Context) {
        locClient = AMapLocationClient(context).also { c ->
            val opt = AMapLocationClientOption().apply {
                locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
                interval = 1000L
                isNeedAddress = false
            }
            c.setLocationOption(opt)
            c.setLocationListener { loc ->
                if (loc.errorCode == 0) {
                    lastLoc = NaviLatLng(loc.latitude, loc.longitude)
                    if (!latest.active) {
                        val kmh = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
                        latest = latest.copy(speedKmh = kmh)
                    }
                    startPending?.let { dest ->
                        startPending = null
                        startRideRoute(dest)
                    }
                }
            }
            c.startLocation()
        }
    }

    // ---------------- 导航回调(完整实现 AMapNaviListener 全部方法) ----------------

    private val naviListener = object : AMapNaviListener {

        /** 算路成功: 自动进入实时 GPS 导航(startNavi 参数 1=实时) */
        /** 9.5.0 里两个重载都是抽象方法, 必须同时实现(旧 IntArray 版 deprecated) */
        override fun onCalculateRouteSuccess(
            result: com.amap.api.navi.model.AMapCalcRouteResult?
        ) {
            Log.i(TAG, "算路成功, startNavi GPS")
            try {
                navi?.startNavi(1)
            } catch (e: Exception) {
                Log.e(TAG, "startNavi 异常: ${e.message}")
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCalculateRouteSuccess(routeIds: IntArray?) {
            // 旧签名: 新签名回调会走上面那个, 这里只兜底
        }

        override fun onCalculateRouteFailure(
            result: com.amap.api.navi.model.AMapCalcRouteResult?
        ) {
            Log.w(TAG, "算路失败 code=${result?.errorCode}")
        }

        @Deprecated("Deprecated in Java")
        override fun onCalculateRouteFailure(errorInfo: Int) {
            // 旧签名兜底(9.5.0 里同为抽象方法)
        }

        /** 每秒导航状态: 转向图标 + 距下一路段剩余距离 —— HUD 的数据源 */
        override fun onNaviInfoUpdate(naviInfo: com.amap.api.navi.model.NaviInfo?) {
            if (naviInfo == null) return
            val icon = naviInfo.iconType
            val dist = naviInfo.curStepRetainDistance
            latest = NaviState(
                active = true,
                turnCode = iconToTurnCode(icon),
                distM = if (dist >= 0) dist else null,
                speedKmh = latest.speedKmh,
                iconRaw = icon
            )
        }

        /** 逐点定位(导航中): 速度从这里取(多普勒 m/s) */
        override fun onLocationChange(location: com.amap.api.navi.model.AMapNaviLocation?) {
            if (location == null) return
            val kmh = location.speed * 3.6f
            if (latest.active) {
                latest = latest.copy(speedKmh = kmh)
            }
        }

        // ---- 以下为接口的空实现(本工程用不到的回调) ----

        override fun onInitNaviFailure() {
            Log.w(TAG, "导航引擎初始化失败")
        }

        override fun onInitNaviSuccess() {}

        override fun onStartNavi(type: Int) {
            Log.i(TAG, "startNavi type=$type")
        }

        override fun onGetNavigationText(type: Int, text: String?) {}

        override fun onArrivedWayPoint(wayID: Int) {}

        override fun onArriveDestination() {}

        override fun onReCalculateRouteForYaw() {
            Log.i(TAG, "偏航, 重新算路...")
        }

        override fun onReCalculateRouteForTrafficJam() {}

        override fun onEndEmulatorNavi() {}

        override fun onPlayRing(type: Int) {}

        override fun onGpsOpenStatus(enabled: Boolean) {}

        override fun onGpsSignalWeak(isWeak: Boolean) {}

        override fun onTrafficStatusUpdate() {}

        override fun onServiceAreaUpdate(
            infoArray: Array<out com.amap.api.navi.model.AMapServiceAreaInfo>?
        ) {}

        override fun onNaviRouteNotify(
            notifyData: com.amap.api.navi.model.AMapNaviRouteNotifyData?
        ) {}

        override fun showCross(cross: com.amap.api.navi.model.AMapNaviCross?) {}

        override fun hideCross() {}

        override fun showModeCross(cross: com.amap.api.navi.model.AMapModelCross?) {}

        override fun hideModeCross() {}

        override fun showLaneInfo(laneInfo: com.amap.api.navi.model.AMapLaneInfo?) {}

        override fun hideLaneInfo() {}

        override fun updateCameraInfo(
            infoArray: Array<out com.amap.api.navi.model.AMapNaviCameraInfo>?
        ) {}

        override fun updateIntervalCameraInfo(
            startCameraInfo: com.amap.api.navi.model.AMapNaviCameraInfo?,
            endCameraInfo: com.amap.api.navi.model.AMapNaviCameraInfo?,
            status: Int
        ) {}

        @Deprecated("Deprecated in Java")
        override fun OnUpdateTrafficFacility(
            trafficFacilityInfo: com.amap.api.navi.model.AMapNaviTrafficFacilityInfo?
        ) {}

        @Deprecated("Deprecated in Java")
        override fun OnUpdateTrafficFacility(
            infos: Array<out com.amap.api.navi.model.AMapNaviTrafficFacilityInfo>?
        ) {}

        @Deprecated("Deprecated in Java")
        override fun showLaneInfo(
            laneInfos: Array<out com.amap.api.navi.model.AMapLaneInfo>?,
            laneBackgroundInfo: ByteArray?,
            laneRecommendedInfo: ByteArray?
        ) {}

        @Deprecated("Deprecated in Java")
        override fun notifyParallelRoad(parallelRoadType: Int) {}

        @Deprecated("Deprecated in Java")
        override fun updateAimlessModeStatistics(
            aimLessModeStat: com.amap.api.navi.model.AimLessModeStat?
        ) {}

        @Deprecated("Deprecated in Java")
        override fun updateAimlessModeCongestionInfo(
            aimLessModeCongestionInfo: com.amap.api.navi.model.AimLessModeCongestionInfo?
        ) {}

        @Deprecated("Deprecated in Java")
        override fun onGetNavigationText(text: String?) {}
    }

    /** 高德 iconType -> 板子转向码。数值映射待真机校准(日志打原始值)。
     *  常见表: 1左转 2右转 3左前 4右前 5左后 6右后 7掉头 8直行 */
    private fun iconToTurnCode(icon: Int): String = when (icon) {
        1, 3, 5, 7 -> "L"     // 左系(含掉头, 箭头视觉近似)
        2, 4, 6 -> "R"        // 右系
        8 -> "F"              // 直行
        else -> "N"
    }
}
