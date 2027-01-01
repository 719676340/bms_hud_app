package com.bmshud.app

import android.content.Context
import android.util.Log
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.navi.AMapNavi
import com.amap.api.navi.AMapNaviAdapter
import com.amap.api.navi.AMapNaviListener
import com.amap.api.navi.enums.NaviType
import com.amap.api.navi.model.AMapLaneInfo
import com.amap.api.navi.model.AMapNaviLocation
import com.amap.api.navi.model.AMapNaviTrafficFacilityInfo
import com.amap.api.navi.model.AMapTrafficStatus
import com.amap.api.navi.model.NaviLatLng

/**
 * NaviController —— 自建导航核心(高德导航 SDK 纯数据模式, 无地图 UI)。
 *
 * 替代"通知监听"方案(用户决定: 通知方案延迟高且文案不可靠)。流程:
 *   1) 用户在 NaviActivity 搜索目的地(PoiSearch) -> 选定终点;
 *   2) startRideRoute(): 用当前位置算骑行路线(电动车走非机动车道);
 *   3) 算路成功 -> startNavi(GPS 真实导航);
 *   4) SDK 每秒回调 onNaviInfoUpdate: 转向图标类型 + 距下一路口距离;
 *      onLocationChange: GPS 速度;
 *   5) HudService 的 1s 节拍读 latest 发 #n/#d/#v —— 板子协议不变。
 *
 * 偏航重算/到达判断都是 SDK 内置, 不用我们管。
 * 板子映射: iconType 左系(L)/右系(R)/直行(F) 的映射在 iconToTurnCode(),
 * 真机跑一次确认数值后微调(日志会打原始值)。
 */
object NaviController {

    private const val TAG = "NaviController"

    /** 一帧导航状态(HudService 读取) */
    data class NaviState(
        val active: Boolean,        // 正在导航中
        val turnCode: String,       // "L"/"R"/"F"/"N"
        val distM: Int?,            // 距下一转向(米), null=未知
        val speedKmh: Float,        // GPS 速度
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
            // 高德 6.x+ 强制隐私接口, 不调则 SDK 静默不工作
            AMapNavi.updatePrivacyShow(context, true, true)
            AMapNavi.updatePrivacyAgree(context, true)
            navi = AMapNavi.getInstance(context)
            navi?.addNaviListener(naviListener)
            startLocation(context)
            initialized = true
            Log.i(TAG, "导航 SDK 初始化完成")
            true
        } catch (e: Exception) {
            Log.e(TAG, "导航 SDK 初始化失败: ${e.message}")
            false
        }
    }

    /** 搜索并选定终点后调: 先算路, 成功自动 startNavi */
    fun startRideRoute(dest: NaviLatLng) {
        val n = navi ?: return
        val from = lastLoc
        if (from == null) {
            // 还没有定位: 记住目的地, 定位一到位自动开始
            startPending = dest
            Log.w(TAG, "等待定位后自动算路...")
            return
        }
        latest = latest.copy(active = false, turnCode = "N", distM = null, iconRaw = -1)
        val ok = try {
            n.calculateRideRoute(from, dest, listOf(from))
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

    /** 释放资源(App 完全退出时调; 平时不调, 保持实例复用) */
    fun destroy() {
        try {
            navi?.stopNavi()
            navi?.removeNaviListener(naviListener)
            AMapNavi.destroy()
        } catch (_: Exception) {
        }
        navi = null
        initialized = false
    }

    // ---------------- 定位(拿当前坐标做起点 + 速度) ----------------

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
                    // 速度: 有导航时由导航回调提供, 无导航时也更新(主界面显示用)
                    if (!latest.active) {
                        val kmh = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
                        latest = latest.copy(speedKmh = kmh)
                    }
                    // 定位到位后, 处理"等定位自动开始"的目的地
                    startPending?.let { dest ->
                        startPending = null
                        startRideRoute(dest)
                    }
                }
            }
            c.startLocation()
        }
    }

    // ---------------- 导航回调 ----------------

    private val naviListener = object : AMapNaviAdapter() {
        /** 算路成功(SDK 回调): 自动进入 GPS 导航 */
        override fun onCalculateRouteSuccess(var1: IntArray?) {
            Log.i(TAG, "算路成功, startNavi GPS")
            try {
                navi?.startNavi(NaviType.GPS)
            } catch (e: Exception) {
                Log.e(TAG, "startNavi 异常: ${e.message}")
            }
        }

        override fun onCalculateRouteFailure(
            result: com.amap.api.navi.model.AMapCalcRouteResult?
        ) {
            Log.w(TAG, "算路失败 code=${result?.errorCode}")
        }

        /** 每秒导航状态: 转向图标 + 距下一路口 —— HUD 的数据源 */
        override fun onNaviInfoUpdate(naviInfo: com.amap.api.navi.model.AMapNaviInfo?) {
            if (naviInfo == null) return
            val icon = naviInfo.iconType
            val dist = naviInfo.curStepRetainDistance
            latest = NaviState(
                active = true,
                turnCode = iconToTurnCode(icon),
                distM = if (dist >= 0) dist else null,
                speedKmh = if (naviInfo.speed > 0) naviInfo.speed * 3.6f else latest.speedKmh,
                iconRaw = icon
            )
        }

        /** 逐点定位(导航中): 速度从这里取更准 */
        override fun onLocationChange(location: AMapNaviLocation?) {
            if (location == null) return
            val kmh = location.speed * 3.6f
            if (latest.active) {
                latest = latest.copy(speedKmh = kmh)
            }
        }
    }

    /** 高德 iconType -> 板子转向码。数值映射待真机校准(NaviActivity 会打原始值日志)。
     *  常见表: 1左转 2右转 3左前 4右前 5左后 6右后 7掉头 8直行 */
    private fun iconToTurnCode(icon: Int): String = when (icon) {
        1, 3, 5, 7 -> "L"     // 左系(含掉头, 箭头视觉近似)
        2, 4, 6 -> "R"        // 右系
        8 -> "F"              // 直行
        else -> "N"
    }
}
