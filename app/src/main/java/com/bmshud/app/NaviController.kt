package com.bmshud.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.maps.model.LatLng
import com.amap.api.navi.AMapNavi
import com.amap.api.navi.AMapNaviListener
import com.amap.api.navi.NaviSetting
import com.amap.api.navi.enums.NaviType
import com.amap.api.navi.enums.TravelStrategy
import com.amap.api.navi.model.NaviLatLng
import com.amap.api.navi.model.NaviPoi

/**
 * NaviController —— 自建导航核心(高德导航 SDK 9.5.0, 纯数据模式无地图 UI)。
 *
 * API 全部按官方 javadoc 逐字核对(a.amap.com Android_Navi_Doc), 关键点:
 *   - 隐私合规在 NaviSetting(非 AMapNavi), 必须最先调;
 *   - startNavi(1) 参数是 int(1=实时 2=模拟), 不是枚举;
 *   - 监听回调: onNaviInfoUpdate(NaviInfo) 参数类是 NaviInfo(不是 AMapNaviInfo);
 *   - SDK 没有 AMapNaviAdapter 适配类(那是官方 demo 自建的), 所以这里完整
 *     实现 AMapNaviListener 全部方法(大多数为空实现)。
 *
 * v0.7 算路预览态(javadoc 核对结论, T4 关键输入, 依据
 * https://a.amap.com/lbs/static/unzip/Android_Navi_Doc/ 各类页面):
 *   - 骑行策略常量: AMapNavi 类内没有骑行 int 策略常量(仅 SLOPE_TYPE_UP/DOWN,
 *     与骑行无关); 骑行策略经 com.amap.api.navi.enums.TravelStrategy 枚举传入
 *     (7.5.0 起), 只有两档: SINGLE=单路径(推荐主结果) / MULTIPLE=多路径(备选集)。
 *   - calculateRideRoute 可用重载(4 个):
 *       calculateRideRoute(NaviLatLng to)
 *       calculateRideRoute(NaviLatLng from, NaviLatLng to)          ← v0.6 所用
 *       calculateRideRoute(NaviPoi fromPoi, NaviPoi toPoi,
 *                          TravelStrategy strategy)                 ← 本单采用
 *       calculateRideRoute(NaviPoi fromPoi, List<NaviPoi> wayPoints,
 *                          NaviPoi toPoi, TravelStrategy strategy)  ← 9.3.5 起, 收费
 *     其中 NaviPoi 构造为 NaviPoi(String name, LatLng latlng, String poiId),
 *     LatLng 是 maps 包类型(与导航包 NaviLatLng 不同); poiId 传空串
 *     (setDirection 注释明确"PoiId 为空, 经纬度非空才有效", 空串合法)。
 *   - AMapNaviPath 取长度/时间的方法名(骑行返回值有效性 v0.6 遗留待验):
 *       getAllLength() -> Int, 路线总长度(米), 失败返回 -1;
 *       getAllTime()   -> Int, 路线所需时间(秒), 失败返回 -1;
 *       getCoordList() -> List<NaviLatLng>, 全部坐标点。
 *   - 多路径获取: AMapNavi.getNaviPath() 单条("驾车、骑行与步行共用");
 *     AMapNavi.getNaviPaths() -> HashMap<Integer, AMapNaviPath> 多条。
 *     selectRouteId(int) 标注"仅驾车模式有效", 骑行导航前无法选主路线,
 *     故本类 beginNavigation() 用 startNavi(1) 对当前路径导航。
 *   - NaviInfo 剩余距离/时间(Kotlin 属性语法访问 getter):
 *       curStepRetainDistance 当前路段剩余距离(javadoc 标"仅驾车有效", 骑行待验);
 *       pathRetainDistance 路线剩余距离(同上, 仅驾车标注, 骑行待验);
 *       pathRetainTime 路线剩余时间秒(未标注驾车限制); 负值一律当未知。
 *   - AMapNaviLocation.getCoord() -> NaviLatLng(无 getLat/getLon),
 *     再经 NaviLatLng.getLatitude()/getLongitude() 取经纬度;
 *     getSpeed() 返回值就是 km/h(javadoc 标注"公里/小时", 用户 2027-01-01
 *     真机确认; v0.6 误按 m/s ×3.6 导致车速虚高, 已修复)。注意与定位 SDK 的
 *     AMapLocation(Android Location 契约, m/s, AmapSpeedSource 里 ×3.6
 *     才正确)不是同一个类。
 *
 * v0.7 数据流: 选点 -> previewRoute(串行 SINGLE/MULTIPLE 两轮算路, 每轮
 * onSuccess 先深拷贝路径快照再发起下一轮, AMapNavi 单实例只保留当前路径)
 * -> 去重 -> 发布 routeOptions 并 routePreviewSeq++(页面画卡片/折线,
 * T4 编码器读 routeOptions/selectedRouteIndex 全量重发)
 * -> 用户点[开始导航] beginNavigation() -> startNavi(1) 才进入导航态。
 *
 * v0.10.1 室内可用性(javadoc 核对结论, 依据 Android_Navi_Doc 与
 * Android_Location_Doc 各类页面):
 *   - 模拟导航常量: AMapNavi 类内没有 GPS/EMULATOR 常量(field summary 仅
 *     SLOPE_TYPE_UP/DOWN), 导航类型常量在 com.amap.api.navi.enums.NaviType
 *     常量接口(public static final int): NONE=-1 / GPS=1(实时) /
 *     EMULATOR=2(模拟) / CRUISE=3, 与 startNavi(int) 参数注释
 *     "导航类型, 1:实时导航 2:模拟导航"吻合 —— 本类用
 *     startNavi(NaviType.EMULATOR) 做模拟骑行(室内无 GPS 也能全链路演示)。
 *   - 起点兜底: AMapLocationClient.getLastKnownLocation() -> AMapLocation
 *     ("获取最后位置", 2.0.0 起), 室内通常有最近缓存; 隐私接口
 *     updatePrivacyShow/Agree 已在 init 先行, 满足调用前提;
 *     拿不到/坐标无效时返回 null 或 (0,0), 跳过该级继续等实时定位。
 */
object NaviController {

    private const val TAG = "NaviController"

    /** 一帧导航状态(HudService 读取) */
    data class NaviState(
        val active: Boolean,
        val turnCode: String,       // "L"/"R"/"F"/"N"
        val distM: Int?,            // 距下一转向(米), null=未知
        val speedKmh: Float,
        val iconRaw: Int,           // 原始 iconType(校准日志用)
        val pathRemainM: Int? = null,   // 整条路线剩余距离(米), null=未知(骑行待验)
        val pathRemainSec: Int? = null, // 整条路线剩余时间(秒), null=未知
        val curLat: Double? = null,     // 导航中逐点纬度(供 T4 发 #p)
        val curLon: Double? = null      // 导航中逐点经度
    )

    @Volatile var latest: NaviState = NaviState(false, "N", null, 0f, -1)
        private set

    /**
     * 路线预览快照: 深拷贝自 AMapNaviPath(坐标转 (lat,lon) Pair 列表,
     * 不再持有 SDK 对象, 后续算路会覆盖 SDK 内部路径)。
     * strategy 记录来源策略档位: 0=TravelStrategy.SINGLE, 1=MULTIPLE(ordinal)。
     */
    data class RouteOption(
        val points: List<Pair<Double, Double>>,   // (lat,lon) 深拷贝坐标列
        val lengthM: Int,                         // 路线长度(米), getAllLength()
        val timeSec: Int,                         // 路线时间(秒), getAllTime()
        val strategy: Int,                        // 0=单路径(推荐) 1=多路径(备选)
        val label: String                         // "推荐"/"备选A"/"备选B"
    )

    /** 当前预览路线集(T4 编码器读取; 非预览期为空) */
    @Volatile var routeOptions: List<RouteOption> = emptyList()
        private set

    /** 预览数据版本号: 每次算路成功集齐发布后 +1, 点卡片切换也 +1(触发 T4 全量重发) */
    @Volatile var routePreviewSeq: Long = 0

    /** 选中策略下标(卡片切换写入, T4 重发对应路线用) */
    @Volatile var selectedRouteIndex: Int = 0

    /** 上次预览发布失败原因(null=正常), 供页面 Toast */
    @Volatile var previewError: String? = null
        private set

    /** 本次算路起点来源("当前定位"/"最近位置"/""未定), 卡片与日志标注用(v0.10.1) */
    @Volatile var startSource: String = ""
        private set

    /** 正在等待定位起点(室内无定位时算路挂起), 页面显示"正在定位…"提示用(v0.10.1) */
    @Volatile var awaitingLocation: Boolean = false
        private set

    /** 当前导航是否模拟骑行(beginNavigation(simulate=true) 置位, stop 复位), 面板标注用 */
    @Volatile var isSimulating: Boolean = false
        private set

    private var navi: AMapNavi? = null
    private var locClient: AMapLocationClient? = null
    private var lastLoc: NaviLatLng? = null
    private var initialized = false
    private var startPending: NaviLatLng? = null   // 等定位后自动开始的目的地

    // ---------------- 定位等待(v0.10.1): 挂起提示 + 30s 超时取消 ----------------

    /** 起点等待超时窗: 超时取消挂起的算路并通知页面清提示(T10-C"超时清提示") */
    private const val LOC_TIMEOUT_MS = 30_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val locTimeoutRunnable = Runnable {
        if (!awaitingLocation) return@Runnable   // 已拿到定位/已被 stop 清场, 不动
        awaitingLocation = false
        startPending = null
        synchronized(previewLock) {
            previewActive = false
            pendingDest = null
        }
        previewError = "定位超时, 请到窗边或空旷处后重新选点"
        routePreviewSeq++   // 页面感知: 清等待提示 + Toast 错误
        Log.w(TAG, "等待定位起点超时(${LOC_TIMEOUT_MS}ms), 已取消挂起的算路")
    }

    // ---------------- 预览算路流程状态(主线程发起, SDK 回调线程收尾, previewLock 同步) ----------------

    private val previewLock = Any()
    private var previewActive = false       // 预览算路流程进行中(收到回调才处理)
    private var curStrategyIdx = 0          // 当前在途策略下标(RIDE_STRATEGIES 索引)
    private var pendingDest: NaviLatLng? = null   // 串行流程中要反复用的终点
    private val collected = mutableListOf<RouteOption>()   // 各策略路径快照暂存(锁内读写)

    /**
     * 骑行策略 = TravelStrategy 枚举(9.5.0 无骑行 int 常量, 见类头核对结论):
     * 串行两轮 —— 先 SINGLE 收"推荐", 后 MULTIPLE 收"备选A/B/C…"。
     * AMapNavi 单实例只保留当前路径, 每轮 onCalculateRouteSuccess 必须
     * 先深拷贝快照再发起下一轮, 不拷贝必被覆盖。
     */
    private val RIDE_STRATEGIES = arrayOf(TravelStrategy.SINGLE, TravelStrategy.MULTIPLE)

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

    /**
     * 搜索并选定终点后调: 发起骑行算路, 成功后进入【预览态】(出卡片+折线),
     * 不再自动 startNavi —— 由用户点[开始导航]时经 beginNavigation() 进入导航。
     * 返回 false 表示请求未受理(SDK 未初始化)。
     *
     * v0.10.1 起点三级解析: 当前定位 -> 最近位置缓存(getLastKnownLocation) ->
     * 都没有则挂起等定位(awaitingLocation 置位供页面提示; startPending 语义
     * 保留: 定位到手且用户仍在预览意图时自动继续算路; 30s 超时自动取消)。
     */
    fun previewRoute(dest: NaviLatLng): Boolean {
        if (navi == null) {
            Log.w(TAG, "导航 SDK 未初始化, 忽略算路请求")
            return false
        }
        synchronized(previewLock) {
            previewActive = true
            curStrategyIdx = 0
            pendingDest = dest
            collected.clear()
            routeOptions = emptyList()
            selectedRouteIndex = 0
            previewError = null
        }
        // 复位转向字段(active 语义不变: 仍只在 startNavi 后为 true)
        latest = latest.copy(active = false, turnCode = "N", distM = null, iconRaw = -1)
        val from = resolveStart()
        if (from == null) {
            // 室内无 GPS 且无缓存: 挂起等实时定位, 页面显示"正在定位起点…"提示
            startPending = dest
            awaitingLocation = true
            mainHandler.removeCallbacks(locTimeoutRunnable)
            mainHandler.postDelayed(locTimeoutRunnable, LOC_TIMEOUT_MS)
            Log.w(TAG, "无当前定位且无最近位置缓存, 等待定位后自动算路(室内常见)...")
            return true   // 请求已受理, 定位回调里补发
        }
        awaitingLocation = false
        mainHandler.removeCallbacks(locTimeoutRunnable)
        startPending = null
        issueStrategy(from, dest, 0)
        return true
    }

    /**
     * 算路起点三级解析(v0.10.1 室内可用性):
     *   1) lastLoc —— 连续定位最近一次有效坐标(户外正常路径, 行为不变);
     *   2) 兜底 AMapLocationClient.getLastKnownLocation()(javadoc "获取最后位置",
     *      2.0.0 起; 室内通常有缓存; 隐私接口已在 init 先行满足调用前提) ——
     *      返回 null/错误码非 0/坐标 (0,0) 均视为无效跳下一级;
     *   3) 两级皆空 -> null, 由调用方挂起等定位并置 awaitingLocation。
     * 命中前两级会写 startSource("当前定位"/"最近位置")供卡片与日志标注。
     */
    private fun resolveStart(): NaviLatLng? {
        lastLoc?.let {
            startSource = "当前定位"
            return it
        }
        try {
            val last = locClient?.getLastKnownLocation()
            if (last != null && last.errorCode == 0 &&
                (last.latitude != 0.0 || last.longitude != 0.0)
            ) {
                val ll = NaviLatLng(last.latitude, last.longitude)
                lastLoc = ll   // 顺手喂给连续定位缓存: 串行两轮算路起点一致
                startSource = "最近位置"
                Log.i(TAG, "起点兜底: getLastKnownLocation -> $ll")
                return ll
            }
            Log.w(TAG, "getLastKnownLocation 无效缓存: $last")
        } catch (e: Exception) {
            Log.w(TAG, "getLastKnownLocation 异常: ${e.message}")
        }
        startSource = ""
        return null
    }

    /** 旧入口(空壳转调): v0.6 的"算路即导航"语义已废弃, 现在只进预览态 */
    @Deprecated("算路后进预览态, 由用户点击开始导航", ReplaceWith("previewRoute(dest)"))
    fun startRideRoute(dest: NaviLatLng) {
        previewRoute(dest)
    }

    /** 发起第 idx 个策略的算路; 同步失败(参数错等)无异步回调, 直接按失败推进 */
    private fun issueStrategy(from: NaviLatLng, dest: NaviLatLng, idx: Int) {
        synchronized(previewLock) {
            if (!previewActive) return
            curStrategyIdx = idx
        }
        val strategy = RIDE_STRATEGIES[idx]
        val ok = try {
            val fromPoi = NaviPoi("", LatLng(from.latitude, from.longitude), "")
            val toPoi = NaviPoi("", LatLng(dest.latitude, dest.longitude), "")
            navi?.calculateRideRoute(fromPoi, toPoi, strategy) ?: false
        } catch (e: Exception) {
            Log.e(TAG, "算路调用异常(strategy=$strategy): ${e.message}")
            false
        }
        Log.i(TAG, "算路请求[$idx/${RIDE_STRATEGIES.size}] strategy=$strategy -> $ok")
        if (!ok) advancePreview(idx)
    }

    /** 一个策略收尾(成功/失败), 推进下一个或发布预览 */
    private fun advancePreview(finishedIdx: Int) {
        val next = finishedIdx + 1
        val dest = synchronized(previewLock) { pendingDest }
        if (dest != null && next < RIDE_STRATEGIES.size) {
            val from = lastLoc
            if (from == null) {
                finishPreview()
                return
            }
            // 串行推进: 上一策略快照此刻已深拷贝, 覆盖 AMapNavi 内部路径是安全的
            issueStrategy(from, dest, next)
        } else {
            finishPreview()
        }
    }

    /** 算路成功回调(SDK 线程): 按在途策略收路径快照, 再推进下一策略 */
    private fun handleCalcSuccess() {
        val idx = synchronized(previewLock) {
            if (!previewActive) {
                // 非预览流程的算路回调 = 导航中偏航/拥堵重算成功(latest.active 时):
                // SDK 内部路径已被更新, 深拷贝单条发布(label="重算"), finishPreview
                // 内去重+seq++ —— 触发 HudService 全量重发并刷新 #p 投影基准
                // (否则偏航后位图不更新, 位置点被钳在旧路线边缘); 非导航态维持忽略
                if (latest.active) {
                    navi?.naviPath?.let { collectPath(it, 0, "重算") }
                    finishPreview()
                }
                return
            }
            curStrategyIdx
        }
        val n = navi ?: return
        if (idx == 0) {
            // 第 1 轮 SINGLE: 单条"推荐"主结果
            n.naviPath?.let { collectPath(it, idx, "推荐") }
        } else {
            // 第 2 轮 MULTIPLE: getNaviPaths() 全部备选, 按 routeId 升序保证顺序稳定;
            // 兜底: 极端情况下多路径只回当前单条, 退化用 getNaviPath()
            val paths = n.naviPaths
            if (!paths.isNullOrEmpty()) {
                paths.entries.sortedBy { it.key }.forEachIndexed { i, e ->
                    collectPath(e.value, idx, altLabel(i))
                }
            } else {
                n.naviPath?.let { collectPath(it, idx, altLabel(0)) }
            }
        }
        advancePreview(idx)
    }

    /** AMapNaviPath -> RouteOption 深拷贝(坐标转 Pair 列表, 不再持有 SDK 对象) */
    private fun collectPath(
        path: com.amap.api.navi.model.AMapNaviPath,
        strategyIdx: Int,
        label: String
    ) {
        // getAllLength()(米)/getAllTime()(秒)/getCoordList(), 失败返回 -1(见类头核对)
        val pts = path.coordList?.map { Pair(it.latitude, it.longitude) }.orEmpty()
        if (pts.isEmpty()) return   // 无坐标的空路径不收录
        synchronized(previewLock) {
            collected.add(RouteOption(pts, path.allLength, path.allTime, strategyIdx, label))
        }
    }

    /** 备选序号 -> label: 0..25 为"备选A/备选B/…", 之后退化为"备选27"式数字 */
    private fun altLabel(i: Int): String =
        if (i < 26) "备选${('A' + i)}" else "备选${i + 1}"

    /** 算路流程收尾: 去重后发布 routeOptions 并 seq++(通知页面与 T4 编码器) */
    private fun finishPreview() {
        synchronized(previewLock) {
            previewActive = false
            pendingDest = null
            val deduped = dedupRoutes(collected)
            routeOptions = deduped
            selectedRouteIndex = 0
            previewError = if (deduped.isEmpty()) "算路失败或无可用路线" else null
            collected.clear()
        }
        routePreviewSeq++
        Log.i(TAG, "预览发布: ${routeOptions.size} 条, seq=$routePreviewSeq")
    }

    /**
     * 去重: 两条路线首末点相同且长度差 <50m 视为同一路线, 保留 label 靠前者
     * (collected 顺序即 label 顺序: "推荐"最先, 先到先留)。
     */
    private fun dedupRoutes(list: List<RouteOption>): List<RouteOption> {
        val out = mutableListOf<RouteOption>()
        for (r in list) {
            val dup = out.any { o ->
                o.points.first() == r.points.first() &&
                    o.points.last() == r.points.last() &&
                    kotlin.math.abs(o.lengthM - r.lengthM) < 50
            }
            if (!dup) out.add(r)
        }
        return out
    }

    /**
     * 预览态下用户点[开始导航/模拟骑行]: 对当前路径进入导航。
     * simulate=false 实时 GPS 导航(NaviType.GPS=1); =true 模拟骑行
     * (NaviType.EMULATOR=2, 见类头核对结论): SDK 沿路线虚拟行进,
     * onNaviInfoUpdate/onLocationChange 照常回调, HUD 全链路真实数据流。
     * 两者互斥: startNavi 单实例语义保证同一时刻只有一个导航在跑,
     * latest.active 防连点。
     */
    fun beginNavigation(simulate: Boolean = false): Boolean {
        if (routeOptions.isEmpty()) {
            Log.w(TAG, "无预览路线, 忽略开始导航(仅预览态有效)")
            return false
        }
        if (latest.active) return true   // 已在导航中, 防连点
        isSimulating = simulate
        val ok = try {
            // 骑行导航前无 selectRouteId(仅驾车), 导航当前路径
            navi?.startNavi(if (simulate) NaviType.EMULATOR else NaviType.GPS) ?: false
        } catch (e: Exception) {
            Log.e(TAG, "startNavi 异常: ${e.message}")
            false
        }
        Log.i(TAG, "开始导航: $ok (simulate=$simulate)")
        return ok
    }

    /** 停止导航并复位状态(预览数据一并清空, 页面与 T4 靠 seq++ 感知) */
    fun stop() {
        try {
            navi?.stopNavi()
        } catch (e: Exception) {
            Log.w(TAG, "stopNavi: ${e.message}")
        }
        synchronized(previewLock) {
            previewActive = false
            pendingDest = null
            collected.clear()
        }
        startPending = null
        awaitingLocation = false
        isSimulating = false
        startSource = ""
        mainHandler.removeCallbacks(locTimeoutRunnable)   // 定位等待超时一并撤下
        routeOptions = emptyList()
        selectedRouteIndex = 0
        previewError = null
        routePreviewSeq++
        // latest 全量复位: 新增字段默认 null, pathRemain/cur 坐标一并清空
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
        synchronized(previewLock) {
            previewActive = false
            pendingDest = null
            collected.clear()
        }
        startPending = null
        awaitingLocation = false
        isSimulating = false
        startSource = ""
        mainHandler.removeCallbacks(locTimeoutRunnable)
        routeOptions = emptyList()
        selectedRouteIndex = 0
        previewError = null
        routePreviewSeq++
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
                        previewRoute(dest)
                    }
                }
            }
            c.startLocation()
        }
    }

    // ---------------- 导航回调(完整实现 AMapNaviListener 全部方法) ----------------

    private val naviListener = object : AMapNaviListener {

        /** 算路成功(9.5.0 新签名, 两个重载都是抽象方法必须同时实现): 预览流程收快照并推进下一策略, 不再自动 startNavi */
        override fun onCalculateRouteSuccess(
            result: com.amap.api.navi.model.AMapCalcRouteResult?
        ) {
            Log.i(TAG, "算路成功(预览流程收快照)")
            handleCalcSuccess()
        }

        @Deprecated("Deprecated in Java")
        override fun onCalculateRouteSuccess(routeIds: IntArray?) {
            // 旧签名: 新签名回调会走上面那个, 这里只兜底
        }

        override fun onCalculateRouteFailure(
            result: com.amap.api.navi.model.AMapCalcRouteResult?
        ) {
            Log.w(TAG, "算路失败 code=${result?.errorCode}")
            // 预览流程: 该策略按 0 条收尾, 推进下一策略或发布已有快照(单路线底线)
            val idx = synchronized(previewLock) {
                if (!previewActive) -1 else curStrategyIdx
            }
            if (idx >= 0) advancePreview(idx)
        }

        @Deprecated("Deprecated in Java")
        override fun onCalculateRouteFailure(errorInfo: Int) {
            // 旧签名兜底(9.5.0 里同为抽象方法)
        }

        /** 每秒导航状态: 转向图标 + 距下一路段剩余距离 + 整条路线剩余 —— HUD 的数据源 */
        override fun onNaviInfoUpdate(naviInfo: com.amap.api.navi.model.NaviInfo?) {
            if (naviInfo == null) return
            val icon = naviInfo.iconType
            val dist = naviInfo.curStepRetainDistance
            // 路径级剩余距离/时间: javadoc 标 getCurStepRetainDistance/getPathRetainDistance
            // "仅驾车模式有效", getPathRetainTime 未标注 —— 骑行模式下字段是否有效
            // 是 v0.6 遗留待验项, 负值一律当未知(null), 真机校准后如需换字段再改这里
            val pathDist = naviInfo.pathRetainDistance
            val pathTime = naviInfo.pathRetainTime
            latest = NaviState(
                active = true,
                turnCode = iconToTurnCode(icon),
                distM = if (dist >= 0) dist else null,
                speedKmh = latest.speedKmh,
                iconRaw = icon,
                pathRemainM = if (pathDist >= 0) pathDist else null,
                pathRemainSec = if (pathTime >= 0) pathTime else null,
                curLat = latest.curLat,
                curLon = latest.curLon
            )
        }

        /** 逐点定位(导航中): 速度 + 逐点坐标(供 T4 发 #p) */
        override fun onLocationChange(location: com.amap.api.navi.model.AMapNaviLocation?) {
            if (location == null) return
            if (latest.active) {
                // getSpeed() 返回值就是 km/h(官方 javadoc 标注"公里/小时";
                // 用户 2027-01-01 真机确认)——v0.6 曾误按 m/s 再乘 3.6 导致车速
                // 虚高 3.6 倍, 已去除换算, 停更/节流语义保持不变。
                // 注意区分: 这是导航 SDK 的 AMapNaviLocation, 与定位 SDK 的
                // AMapLocation(继承 Android Location 契约, m/s, AmapSpeedSource
                // 里 ×3.6 才正确)不是同一个类, 不要互相"修正"。
                latest = latest.copy(
                    speedKmh = location.speed,
                    curLat = location.coord?.latitude,
                    curLon = location.coord?.longitude
                )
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

        override fun onArriveDestination() {
            Log.i(TAG, "到达目的地")
            stop()   // 收尾: 清 active(板子发 #R 收缩略图)/卡片折线数据/pathRemain/cur
        }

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
