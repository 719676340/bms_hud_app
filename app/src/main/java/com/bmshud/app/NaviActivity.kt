package com.bmshud.app

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SimpleAdapter
import android.widget.TextView
import android.widget.Toast
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapView
import com.amap.api.maps.MapsInitializer
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.LatLngBounds
import com.amap.api.maps.model.Marker
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.MyLocationStyle
import com.amap.api.maps.model.Polyline
import com.amap.api.maps.model.PolylineOptions
import com.amap.api.navi.model.NaviLatLng
import com.amap.api.services.help.Inputtips
import com.amap.api.services.help.InputtipsQuery
import com.amap.api.services.help.Tip

/**
 * NaviActivity —— 自建导航控制页: 地图 + 搜索提词 + 算路预览 + 选路导航。
 * 纯 android.app.Activity + 纯代码布局(零 XML), 与全工程风格一致。
 * v0.7.1 UI 重排: FrameLayout 分层 —— 地图铺满底层, 顶部悬浮搜索框+候选下拉
 * 浮层(输入时出现, 点选/清空即消失), 底部半透明容器悬浮路线卡片+导航按钮;
 * 只改布局与浮层呈现, 搜索/算路/卡片等业务逻辑零改动(真机反馈旧版
 * "搜索框/列表/地图各占一块把屏幕切成两半"观感差)。
 *
 * v0.7 数据流: 输入框防抖提词(Inputtips) -> 点选候选 -> Tip 带坐标直接用,
 * 无坐标则按 adcode+名称二次 POI 查询兜底 -> 地图落 marker 记目的地
 * -> NaviController.previewRoute() 算路(不再自动导航) -> 预览态:
 * 本页 500ms 轮询 routePreviewSeq, 画策略卡片(点卡片切换选中, seq++ 触发
 * T4 全量重发)与路线折线(未选灰/选中蓝, 逐引用 remove 重画)
 * -> 点[开始导航] -> NaviController.beginNavigation() -> startNavi(1)
 * -> 每秒回调 -> HudService 发 #n/#d/#v 给板子。
 *
 * 地图侧: navi-3dmap 内嵌 3D 地图, MapView 纯代码创建, 五个生命周期回调全转发
 * (9.5.0 的 MapView 没有 onLowMemory, 无从转发); 蓝点用 SDK 默认定位源,
 * 不建第二套定位客户端, 导航定位仍走 NaviController 独立那套。
 * 坐标系: 高德全链路 GCJ-02, SDK 内部自洽, 不做偏移换算。
 *
 * API 均按官方 javadoc 逐字核对(a.amap.com Android_Map_Doc 与 Android_Navi_Doc):
 *   - Inputtips(context, query) + setInputtipsListener + requestInputtipsAsyn()
 *     (没有 getInputtipsAsyn, 同步版是 requestInputtips: List<Tip>);
 *   - Tip.getPoint() 返回 LatLonPoint(services 包), 落地图要转 maps 包 LatLng;
 *   - MapsInitializer.updatePrivacyShow(context, isContains, isShow) 在 MapView 创建前调;
 *   - AMap.setMyLocationEnabled(boolean) 无对应 getter, Kotlin 里只能显式方法调用;
 *   - AMap.addPolyline(PolylineOptions): Polyline(final 方法);
 *   - PolylineOptions.addAll(Iterable<LatLng>)/width(float)/color(int)/zIndex(float);
 *   - Polyline.remove()/Marker.remove()(2.0 起) —— 覆盖物一律逐引用 remove,
 *     禁用 AMap.clear(boolean)(会连 marker/预览折线一起清掉);
 *   - CameraUpdateFactory.newLatLngBounds(LatLngBounds, int padding);
 *   - LatLngBounds.builder() 静态工厂(2.0.1 起) + Builder.include(LatLng)/build()。
 *
 * v0.8 路线卡片改横滑带(T5-C): cardBox 内放 HorizontalScrollView(MATCH_PARENT×
 * wrap, 滚动条隐藏), 内含横排卡片容器; 卡宽=屏宽×0.8(相邻卡露边提示可滑)。
 * 双向联动: 横滑静止按 scrollX/cardStep 四舍五入吸附选中; 点卡/横滑共用
 * selectRoute 统一入口(写 selectedRouteIndex + seq++ + 描边切换 + 折线逐引用
 * remove 重建, 禁 aMap.clear)。路线集变化才重建卡片, 仅切换选中只换描边(保滚动位置)。
 * [开始导航]/[停止导航] 按钮行原样保留在卡片下方。
 *
 * v0.9 导航页产品化重做(对标小牛投屏导航, T7): 单页三态状态机, 500ms 轮询 +
 * 事件驱动统一走 setState(s) 收口全部浮层显隐(禁止散落 if):
 *   HOME       —— 无预览且未导航: 搜索卡 + 历史目的地列表 + "长按地图选目的地"提示行;
 *   PREVIEW    —— 算路已发布: 横滑卡片带 + 开始/停止按钮行, 顶部搜索卡折叠为
 *                 "改目的地"chip(点击 NaviController.stop() 清预览回 HOME,
 *                 形成"选错重选"闭环);
 *   NAVIGATING —— latest.active: 底部指引面板(只读 NaviController.latest)
 *                 替换卡片带, 停止按钮保留。
 * 数据层零改动; UI 只读 latest/routeOptions, 仅按既有约定写
 * selectedRouteIndex/routePreviewSeq(selectRoute)。
 *
 * v0.10.1 室内可用性(T10):
 *   - T10-A/C: 选点后数据层可能因室内无定位挂起(previewRoute 受理但等起点),
 *     本页记录请求时刻, 轮询里"HOME 态 + awaitingLocation + 超过 3s"时把
 *     HOME 提示行文案换为"正在定位起点…室内请用【模拟骑行】"; 算路成功
 *     (进 PREVIEW, 提示行由 setState 收起)/失败/超时(awaitingLocation 复位,
 *     文本回"长按地图选目的地")各路径均自动清提示。
 *   - 卡片带上方新增"起点=当前定位/最近位置"标注行(读 NaviController.startSource)。
 *   - T10-B: PREVIEW 按钮行新增第三颗「模拟骑行」(稍小字号) ->
 *     beginNavigation(simulate=true) -> startNavi(NaviType.EMULATOR), 室内
 *     无 GPS 也能全链路演示; 指引面板模拟态加一行"模拟演示中"小字
 *     (guideSimTv, 读 NaviController.isSimulating)。
 */
class NaviActivity : Activity() {

    private lateinit var kwEdit: EditText
    private lateinit var searchBtn: Button
    private lateinit var startBtn: Button
    private lateinit var simBtn: Button          // v0.10.1 模拟骑行(PREVIEW 按钮行第三颗)
    private lateinit var stopBtn: Button
    private lateinit var startSourceTv: TextView // v0.10.1 "起点=当前定位/最近位置"标注行
    private lateinit var listView: ListView
    private lateinit var recentList: ListView                   // v0.9 历史目的地列表(HOME 态)
    private lateinit var searchRow: android.widget.LinearLayout // 搜索卡(HOME 态显示)
    private lateinit var changeDestChip: TextView               // "改目的地"chip(PREVIEW 态)
    private lateinit var hintRow: TextView                      // "长按地图选目的地"提示行(HOME 态)
    private lateinit var bottomOverlay: android.widget.LinearLayout // 底部卡片带+按钮容器
    private lateinit var guidePanel: android.widget.LinearLayout    // 导航态指引面板(NAVIGATING)
    private lateinit var guideTurnTv: TextView                      // 面板左: 转向字形
    private lateinit var guideDistTv: TextView                      // 面板中上: 距离大字
    private lateinit var guideRemainTv: TextView                    // 面板中下: 剩余距离/时间
    private lateinit var guideSimTv: TextView                       // 面板中下: "模拟演示中"(v0.10.1)
    private lateinit var guideStopBtn: Button                       // 面板右: 停止导航按钮
    private lateinit var mapView: MapView
    private lateinit var cardBox: android.widget.LinearLayout   // 卡片区竖排容器
    private lateinit var routeStrip: HorizontalScrollView       // v0.8 横滑卡片带
    private var aMap: AMap? = null

    // ---------------- v0.9 三态状态机(T7-A) ----------------

    /** 页面当前态(HOME/PREVIEW/NAVIGATING), 只在 setState 里变更 */
    private var state = STATE_HOME

    /** 由 NaviController 数据推导当前态: 导航优先, 其次预览, 兜底 HOME */
    private fun deriveState(): Int = when {
        NaviController.isNavigating() -> STATE_NAVIGATING
        NaviController.routeOptions.isNotEmpty() -> STATE_PREVIEW
        else -> STATE_HOME
    }

    // ---------------- v0.8 横滑卡片状态(T5-C) ----------------

    /** 卡片视图引用(restyle 逐卡换描边用) */
    private val cardViews = mutableListOf<LinearLayout>()

    /** 吸附步长 = 卡宽 + 边距(px); 0=未初始化 */
    private var cardStepPx = 0

    /** 当前卡片数(横滑吸附越界钳位用) */
    private var cardCount = 0

    /** 上次构建卡片的路线集引用(引用不变=仅切换选中, 只换描边不重建, 保滚动位置) */
    private var renderedCardsRef: List<NaviController.RouteOption>? = null

    /**
     * 横滑吸附: OnScrollChangeListener(API 23+, minSdk 28 恒可用)只给位移不给
     * 滚动状态, "滚动静止"用 120ms 事件去抖判定 —— 每次滚动事件都把结算任务
     * 推迟 120ms, 事件停 120ms 视为静止, 按 scrollX/cardStep 四舍五入取卡号,
     * 与选中不符则走 selectRoute 统一入口(点卡后的 smoothScrollTo 停稳时
     * 算出的就是目标卡号, 与已选中相等, 不构成反馈环)。
     */
    private val scrollSettle = Runnable {
        if (cardStepPx <= 0 || cardCount == 0) return@Runnable
        val idx = Math.round(routeStrip.scrollX / cardStepPx.toDouble())
            .toInt().coerceIn(0, cardCount - 1)
        if (idx != NaviController.selectedRouteIndex) selectRoute(idx)
    }

    // 列表数据: 提词候选与关键字 POI 共用一个 ListView, 用 mode 区分点击行为
    private var tips: List<Tip> = emptyList()
    private var pois: List<Pair<String, NaviLatLng>> = emptyList()   // (标题, 坐标)
    private var mode = MODE_TIPS

    // 当前目的地(供开始导航按钮), 提词与关键字 POI 两条链路都汇到这里
    private var selected: NaviLatLng? = null

    // ---------------- 预览态地图对象管理(逐引用 remove, 禁 aMap.clear) ----------------

    /** 目的地 marker(换目的地时旧引用 remove 再加新的; clear 会连蓝点依赖的内部 overlay 一起动) */
    private var destMarker: Marker? = null

    /** 预览折线引用(换选中/新预览时逐条 remove 再重画, 不用 aMap.clear) */
    private val previewLines = mutableListOf<Polyline>()

    /** 上次渲染过的路线集引用(引用不变=仅切换选中, 不重置相机, 避免镜头跳动) */
    private var renderedRef: List<NaviController.RouteOption>? = null

    // ---------------- 预览轮询(纯代码实现, 500ms 按态分发: 状态机推导/预览刷新/指引面板) ----------------

    private var seenPreviewSeq = -1L   // 轮询已处理的 routePreviewSeq

    /** 本次算路请求时刻(SystemClock.elapsedRealtime), T10-C 定位等待提示的 3s 计时起点 */
    private var previewReqAtMs = 0L

    private val previewPoll = object : Runnable {
        override fun run() {
            val seq = NaviController.routePreviewSeq
            val s = deriveState()
            if (s != state) {
                setState(s)   // 三态显隐统一收口(唯一入口, 禁止散落 if)
            }
            if (s == STATE_NAVIGATING) {
                // 导航态: 指引面板只读 latest, 轮询周期 500ms, 数据本身 1Hz 更新
                updateGuidePanel()
            } else if (seq != seenPreviewSeq) {
                // 非导航态: seq 变化(算路发布/停止清空)才重算预览 UI
                seenPreviewSeq = seq
                syncPreviewUi(true)
            }
            // v0.10.1 定位等待提示(T10-C): 室内选点后等起点超 3s 时换提示文案,
            // 算路成功/失败/超时(awaitingLocation 复位)后文本自动回"长按地图选目的地"
            updateLocatingHint(s)
            uiHandler.postDelayed(this, POLL_MS)
        }
    }

    // 提词防抖: 300ms 停顿才发请求; generation 计数丢弃过期响应
    // (主线程写/SDK 回调线程读, @Volatile 保证可见性)
    private val uiHandler = Handler(Looper.getMainLooper())
    @Volatile private var tipGen = 0
    @Volatile private var poiGen = 0
    private val tipRunnable = Runnable {
        requestInputtips(kwEdit.text.toString().trim())
    }

    /** 蓝点回调记录的最近位置(用于候选行显示距我距离), 拿不到就不显示距离 */
    private var myLoc: Location? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 地图隐私合规(3D地图 SDK 9.x 强制): 必须在创建任何 MapView/地图对象之前调用
        try {
            MapsInitializer.updatePrivacyShow(this, true, true)
            MapsInitializer.updatePrivacyAgree(this, true)
        } catch (e: Exception) {
            Log.w(TAG, "地图隐私接口: ${e.message}")
        }

        // 纯代码布局(与项目零 XML 依赖风格一致)。
        // v0.7.1 重排: 旧版"搜索行/地图/候选列表/按钮"四块竖排把屏幕切成两半,
        // 改为 FrameLayout 分层 —— MapView 铺满底层, 顶部悬浮搜索框+候选下拉浮层,
        // 底部悬浮半透明卡片+按钮容器; 候选列表从"常驻一块"改为"输入时浮层,
        // 点选/清空即消失"。只动布局结构与浮层呈现, 不动业务逻辑。
        // 浮层取舍: 候选用页内 ListView 叠加在地图上层, 不用 PopupWindow ——
        // PopupWindow 是独立窗口, 要额外处理 dismiss 时机/点外部收起/返回键/锚点定位,
        // 生命周期还与 Activity 脱钩; 页内浮层随 Activity 走, 既有
        // OnItemClickListener 点击链路原样复用, 回归面最小。
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val root = android.widget.FrameLayout(this)

        // 第 1 层(底): 地图吃满全部剩余空间, 不再与列表平分
        mapView = MapView(this)
        root.addView(mapView, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT))

        // 第 2 层(顶): 搜索框(白底圆角悬浮卡片, 内边距放大便于点按) + 候选浮层
        // v0.9: PREVIEW 态搜索卡折叠为"改目的地"chip, HOME 态多一张历史目的地列表
        val topOverlay = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }

        // "改目的地"chip(PREVIEW 态): 白底圆角悬浮小卡, 点击 stop() 清预览回 HOME
        changeDestChip = TextView(this).apply {
            text = "改目的地"
            textSize = 16f
            setTextColor(COLOR_CARD_FG)
            gravity = android.view.Gravity.CENTER
            minHeight = (48 * density).toInt()   // 触摸目标 ≥48dp(T7-E)
            setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
            background = GradientDrawable().apply {
                cornerRadius = 12 * density
                setColor(0xFFFFFFFF.toInt())
            }
            visibility = View.GONE
        }
        topOverlay.addView(changeDestChip, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))

        searchRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = 12 * density          // 圆角"悬浮卡片"观感
                setColor(0xFFFFFFFF.toInt())
            }
            setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
        }
        kwEdit = EditText(this).apply { hint = "输入目的地关键字, 如: 公司" }
        searchBtn = Button(this).apply { text = "搜索" }
        searchRow.addView(kwEdit, android.widget.LinearLayout.LayoutParams(0,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(searchBtn)
        topOverlay.addView(searchRow, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))

        // 候选下拉浮层: 高度随内容自适应(父容器给 AT_MOST 约束, 过长时列表内部滚动),
        // 白底圆角与搜索框连成一张下拉卡片; 默认隐藏, renderList 有内容才显示
        listView = ListView(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = 12 * density
                setColor(0xFFFFFFFF.toInt())
            }
        }
        topOverlay.addView(listView, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (4 * density).toInt()   // 与搜索框留一道缝, 观感为两张卡片
        })

        // v0.9 历史目的地列表(HOME 态, 输入框为空且有历史时显示): 白底圆角卡,
        // 与候选浮层同一张 ListView 观感; 显隐由 renderRecentList 按态+输入框状态决定
        recentList = ListView(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = 12 * density
                setColor(0xFFFFFFFF.toInt())
            }
        }
        topOverlay.addView(recentList, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (4 * density).toInt()
        })

        // "长按地图选目的地"提示行(HOME 态): 半透明深色小 chip 悬浮在屏幕底部
        hintRow = TextView(this).apply {
            text = "长按地图选目的地"
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            gravity = android.view.Gravity.CENTER
            minHeight = (48 * density).toInt()
            setPadding((16 * density).toInt(), 0, (16 * density).toInt(), 0)
            background = GradientDrawable().apply {
                cornerRadius = 12 * density
                setColor(0xB3222222.toInt())
            }
            visibility = View.GONE
        }
        root.addView(hintRow, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply {
            setMargins(0, 0, 0, (16 * density).toInt())   // 屏缘留 16dp(T7-E)
        })

        root.addView(topOverlay, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP))

        // 第 3 层(底): 半透明深色底容器悬浮在地图下部, 装路线卡片 + 导航按钮
        // (PREVIEW 态显示; NAVIGATING 态由指引面板替换)
        bottomOverlay = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 12 * density
                setColor(0xB3222222.toInt())   // 半透明深色, 衬托卡片且不挡地图太多
            }
            val p = (12 * density).toInt()
            setPadding(p, p, p, p)
        }

        // 卡片区容器(预览态可见, 导航中/无预览时 GONE)。v0.8 内放横滑卡片带:
        // HorizontalScrollView(MATCH_PARENT×wrap, 滚动条隐藏), 卡片由
        // buildRouteCards 按路线集重建(见 renderCards)
        cardBox = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            visibility = View.GONE
        }
        // v0.10.1 起点来源标注行: "起点=当前定位/最近位置", 位于卡片带上方
        // (数据层 NaviController.startSource, syncPreviewUi 里刷新)
        startSourceTv = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_GUIDE_SUB)
            visibility = View.GONE
        }
        cardBox.addView(startSourceTv, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        routeStrip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false   // 滚动条隐藏(工单 T5-C)
            setOnScrollChangeListener { _, _, _, _, _ ->
                // 滚动事件去抖 120ms 判"静止"再吸附选中(机制见 scrollSettle 注释)
                uiHandler.removeCallbacks(scrollSettle)
                uiHandler.postDelayed(scrollSettle, SCROLL_SETTLE_MS)
            }
        }
        cardBox.addView(routeStrip, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        bottomOverlay.addView(cardBox, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))

        startBtn = Button(this).apply {
            text = "开始导航"
            isEnabled = false   // 仅预览路线就绪后可点(轮询里维护)
        }
        // v0.10.1 模拟骑行(T10-B): PREVIEW 按钮行第三颗, 稍小字号区分主次;
        // 室内无 GPS 时 startNavi(NaviType.EMULATOR) 沿路线虚拟行进, 全链路可演示
        simBtn = Button(this).apply {
            text = "模拟骑行"
            textSize = 12f
            isEnabled = false   // 与开始导航同批维护(syncPreviewUi/setState)
        }
        stopBtn = Button(this).apply { text = "停止导航" }
        // 按钮行: 开始/模拟骑行/停止三颗均分, 中间留缝
        val btnRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        btnRow.addView(startBtn, android.widget.LinearLayout.LayoutParams(0,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        btnRow.addView(simBtn, android.widget.LinearLayout.LayoutParams(0,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = (8 * density).toInt()
        })
        btnRow.addView(stopBtn, android.widget.LinearLayout.LayoutParams(0,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = (8 * density).toInt()
        })
        bottomOverlay.addView(btnRow, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (8 * density).toInt()
        })
        root.addView(bottomOverlay, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM).apply {
            setMargins(pad, 0, pad, (8 * density).toInt())   // 四周留缝, 悬浮卡片观感
        })

        // v0.9 导航态指引面板(T7-D, NAVIGATING 态替换卡片带): 半透明深色 120dp 高,
        // 布局 = 左:48sp 转向字形 | 中:距离大字(上)+剩余(下) | 右:停止导航按钮。
        // 数据只读 NaviController.latest(1Hz 轮询刷新), 零数据层改动。
        // 注: 手机端展示要素仅转向/距离/剩余(数据层无路名/车道/红绿灯字段),
        // 出行方式等属于未来数据层工单范围。
        guidePanel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 12 * density
                setColor(0xB3222222.toInt())   // 深色半透明, 与底部容器同一色值体系
            }
            val p = (12 * density).toInt()
            setPadding(p, p, p, p)
            // 左: 大号转向字形(turnCode L/R/F 映射, N 显示空心"◇")
            guideTurnTv = TextView(this@NaviActivity).apply {
                textSize = 48f
                setTextColor(COLOR_GUIDE_FG)
                typeface = Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER
                minWidth = (56 * density).toInt()
            }
            addView(guideTurnTv, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
            // 中: 距离大字(上) + 剩余(下), 占满中间
            val midBox = android.widget.LinearLayout(this@NaviActivity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
            }
            guideDistTv = TextView(this@NaviActivity).apply {
                textSize = 28f
                setTextColor(COLOR_GUIDE_FG)
                typeface = Typeface.DEFAULT_BOLD
            }
            guideRemainTv = TextView(this@NaviActivity).apply {
                textSize = 14f
                setTextColor(COLOR_GUIDE_SUB)
            }
            // v0.10.1 模拟演示标注(T10-B): beginNavigation(simulate=true) 时显示
            guideSimTv = TextView(this@NaviActivity).apply {
                text = "模拟演示中"
                textSize = 11f
                setTextColor(COLOR_GUIDE_SUB)
                visibility = View.GONE
            }
            midBox.addView(guideDistTv)
            midBox.addView(guideRemainTv)
            midBox.addView(guideSimTv)
            addView(midBox, android.widget.LinearLayout.LayoutParams(0,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = (16 * density).toInt()
            })
            // 右: 停止导航按钮(与预览态停止按钮同一动作; 单实例 View 无法同时挂两个
            // 父容器, 故面板内为独立按钮, 行为与 NaviController.stop() 链路一致)
            guideStopBtn = Button(this@NaviActivity).apply {
                text = "停止导航"
                minHeight = (48 * density).toInt()   // 触摸目标 ≥48dp(T7-E)
            }
            guideStopBtn.setOnClickListener {
                NaviController.stop()
                Toast.makeText(this@NaviActivity, "已停止", Toast.LENGTH_SHORT).show()
            }
            addView(guideStopBtn, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
            visibility = View.GONE
        }
        root.addView(guidePanel, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            (120 * density).toInt(),   // 高约 120dp(工单 T7-D)
            android.view.Gravity.BOTTOM).apply {
            setMargins(pad, 0, pad, (8 * density).toInt())
        })

        setContentView(root)

        // MapView 生命周期回调(转发全套, onCreate 必须带 savedInstanceState)
        mapView.onCreate(savedInstanceState)
        initMap()

        // 关键字 POI 搜索按钮: 提词的后备入口(有些老 POI 只有完整搜索能命中)
        searchBtn.setOnClickListener {
            val kw = kwEdit.text.toString().trim()
            if (kw.isEmpty()) return@setOnClickListener
            searchPoi(kw, "", direct = false)
        }

        // 输入提词: 300ms 防抖, 空文本直接清空候选不发请求
        kwEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                uiHandler.removeCallbacks(tipRunnable)
                val kw = s?.toString()?.trim().orEmpty()
                if (kw.isEmpty()) {
                    tips = emptyList()
                    mode = MODE_TIPS
                    renderList(emptyList())
                    renderRecentList()   // 清空输入 -> 历史列表回归显示(HOME 态)
                    return
                }
                uiHandler.postDelayed(tipRunnable, DEBOUNCE_MS)
            }
        })

        // 点选候选: 提词走坐标解析链路, POI 列表项直接带坐标
        listView.setOnItemClickListener { _, _, pos, _ ->
            if (mode == MODE_TIPS && pos < tips.size) {
                resolveTip(tips[pos])
            } else if (mode == MODE_POI && pos < pois.size) {
                adoptDest(pois[pos].second, pois[pos].first)
            }
        }
        // [开始导航]: 仅预览路线就绪后可点 -> beginNavigation(false) -> startNavi(GPS=1)
        startBtn.setOnClickListener {
            if (NaviController.routeOptions.isEmpty()) {
                Toast.makeText(this, "还没有可用的路线预览", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!NaviController.beginNavigation()) {
                Toast.makeText(this, "开始导航失败", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Toast.makeText(this, "导航开始", Toast.LENGTH_SHORT).show()
        }
        // [模拟骑行](v0.10.1 T10-B): beginNavigation(true) -> startNavi(EMULATOR=2),
        // 室内无 GPS 也能走完整导航数据流; 与真实导航互斥(startNavi 单实例语义)
        simBtn.setOnClickListener {
            if (NaviController.routeOptions.isEmpty()) {
                Toast.makeText(this, "还没有可用的路线预览", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!NaviController.beginNavigation(simulate = true)) {
                Toast.makeText(this, "模拟骑行启动失败", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Toast.makeText(this, "模拟骑行开始", Toast.LENGTH_SHORT).show()
        }
        stopBtn.setOnClickListener {
            NaviController.stop()
            Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show()
        }

        // "改目的地"chip(PREVIEW 态): stop() 会清预览数据并 seq++(回 HOME 的数据面),
        // UI 面由轮询推导状态后 setState(HOME) 收口 —— 形成"选错重选"闭环(T7-A)
        changeDestChip.setOnClickListener {
            NaviController.stop()
            Toast.makeText(this, "已清除预览, 请重新选目的地", Toast.LENGTH_SHORT).show()
        }

        // 启动预览轮询: 状态机推导/预览刷新/指引面板都靠它驱动(见 previewPoll)
        seenPreviewSeq = NaviController.routePreviewSeq
        state = deriveState()   // 冷启动即处于导航中(后台恢复)也能落到正确态
        setState(state)
        uiHandler.post(previewPoll)
    }

    // ---------------- 三态状态机(T7-A): 显隐统一收口 ----------------

    /**
     * 三态显隐唯一收口: 各浮层 visibility 与可用性全部在这里切, 禁止散落 if。
     *   HOME       搜索卡 + (输入框空且有历史的)历史列表 + 长按提示行;
     *              底部卡片带/指引面板全收。
     *   PREVIEW    顶部折叠为"改目的地"chip; 底部卡片带+开始/停止按钮行;
     *              卡片/折线内容由 syncPreviewUi 按 seq 刷新(本函数只管显隐)。
     *   NAVIGATING 顶部全收; 指引面板显示, 卡片带收起; 预览折线清场(只留蓝点)。
     */
    private fun setState(s: Int) {
        state = s
        // 顶部: HOME=搜索卡, PREVIEW=改目的地 chip, NAVIGATING=无
        searchRow.visibility = if (s == STATE_HOME) View.VISIBLE else View.GONE
        changeDestChip.visibility = if (s == STATE_PREVIEW) View.VISIBLE else View.GONE
        // 历史目的地列表: 仅 HOME 态参与显隐(具体由 renderRecentList 按输入框/历史决定)
        if (s == STATE_HOME) {
            renderRecentList()
        } else {
            recentList.visibility = View.GONE
        }
        // 提示行: 仅 HOME 态
        hintRow.visibility = if (s == STATE_HOME) View.VISIBLE else View.GONE
        // 底部: PREVIEW=卡片带+按钮行, NAVIGATING=指引面板, HOME=全收
        bottomOverlay.visibility = if (s == STATE_PREVIEW) View.VISIBLE else View.GONE
        guidePanel.visibility = if (s == STATE_NAVIGATING) View.VISIBLE else View.GONE
        // 进 NAVIGATING/HOME 时清预览残场(折线逐引用 remove, 禁 aMap.clear)
        if (s != STATE_PREVIEW) {
            clearPreviewLines()
            renderedRef = null
            renderedCardsRef = null
        }
        if (s != STATE_PREVIEW) {
            startBtn.isEnabled = false
            simBtn.isEnabled = false   // v0.10.1 模拟骑行与开始导航同批显隐维护
        }
        if (s == STATE_NAVIGATING) {
            updateGuidePanel()   // 面板立即可见即刷新一次, 不等下个轮询拍
        }
    }

    /**
     * 定位等待提示(T10-C): HOME 态且数据层仍在等起点(awaitingLocation)、且距
     * 选点超过 3s 时, 把 HOME 提示行文案换为定位指引; 其余情况复位文案并交还
     * setState 管显隐 —— 算路成功(转 PREVIEW)/失败/超时(awaitingLocation 被
     * 数据层复位)后提示自动消失。
     */
    private fun updateLocatingHint(s: Int) {
        val waiting = NaviController.awaitingLocation &&
            SystemClock.elapsedRealtime() - previewReqAtMs >= LOC_HINT_DELAY_MS
        if (s == STATE_HOME && waiting) {
            hintRow.text = "正在定位起点…室内请用【模拟骑行】"
        } else {
            hintRow.text = "长按地图选目的地"
        }
    }

    // ---------------- 导航态指引面板(T7-D): 只读 latest, 1Hz 轮询驱动刷新 ----------------

    /**
     * 指引面板刷新: 数据只读 NaviController.latest(500ms 轮询调用, 数据本身
     * 1Hz 来自 onNaviInfoUpdate), 零数据层改动:
     *   左  转向字形: L->◀ / R->▶ / F->▲ / 其他(含 N)->◇(空心);
     *   中上 距离大字: distM<1000 显示"350m", 否则"1.2km"; <100m 变红, 否则白;
     *        null(未知)显示"--";
     *   中下 剩余: "剩余 x.x km · xx min", pathRemainM/pathRemainSec 任一为 null
     *        时整行省略(隐藏);
     *   右  停止按钮为常驻视图, 无需刷新。
     */
    private fun updateGuidePanel() {
        val s = NaviController.latest
        guideTurnTv.text = when (s.turnCode) {
            "L" -> "◀"
            "R" -> "▶"
            "F" -> "▲"
            else -> "◇"
        }
        val d = s.distM
        if (d == null) {
            guideDistTv.text = "--"
            guideDistTv.setTextColor(COLOR_GUIDE_FG)
        } else {
            guideDistTv.text = if (d < 1000) "${d}m"
            else String.format(java.util.Locale.US, "%.1fkm", d / 1000.0)
            // 临近转向(<100m)红色警示, 其余白色(T7-D)
            guideDistTv.setTextColor(if (d < 100) COLOR_GUIDE_WARN else COLOR_GUIDE_FG)
        }
        val rm = s.pathRemainM
        val rs = s.pathRemainSec
        if (rm == null || rs == null) {
            // 剩余字段未知(骑行模式字段有效性待验, 负值已由数据层归 null): 整行省略
            guideRemainTv.visibility = View.INVISIBLE
        } else {
            guideRemainTv.text = "剩余 %.1f km · %d min".format(
                java.util.Locale.US, rm / 1000.0, rs / 60
            )
            guideRemainTv.visibility = View.VISIBLE
        }
        // v0.10.1 模拟演示标注(T10-B): 模拟骑行时多一行小字, 真实导航不显示
        guideSimTv.visibility = if (NaviController.isSimulating) View.VISIBLE else View.GONE
    }

    // ---------------- 地图 ----------------

    /** 初始化地图控制器: 蓝点 + 位置回调。地图对象只在这里取一次 */
    private fun initMap() {
        val map = mapView.map
        // 我的位置蓝点: SDK 默认定位源(MyLocationStyle 内部定位), 不另建定位客户端;
        // 默认样式即 LOCATION_TYPE_LOCATION_ROTATE(移动+随设备向旋转), 显式写出便于读
        val style = MyLocationStyle().myLocationType(MyLocationStyle.LOCATION_TYPE_LOCATION_ROTATE)
        map.setMyLocationStyle(style)
        try {
            map.setMyLocationEnabled(true)   // 需定位权限; 未授予时 SDK 不显示蓝点
        } catch (e: Exception) {
            Log.w(TAG, "开启蓝点失败(缺定位权限?): ${e.message}")
        }
        // 记录蓝点位置, 仅供候选列表算"距我 x.xkm", 与导航定位互不相干
        map.setOnMyLocationChangeListener { loc ->
            if (loc != null) myLoc = loc
        }
        // v0.9 地图长按选点(T7-C): HOME 态任意处长按 -> 反地理编码取名 -> adoptDest
        // 进预览。长按与提词浮层互不干扰: 浮层只在输入非空时出现, 长按选点走地图层
        map.setOnMapLongClickListener { point ->
            startRegeocode(point)
        }
        aMap = map
    }

    // ---------------- 地图长按选点(T7-C): 反地理编码取名 ----------------

    /** 反查代际计数: 超时兜底与 SDK 回调只允许一个 adoptDest(后来者按代际丢弃) */
    @Volatile private var regeoGen = 0

    /**
     * 长按选点入口: toast"识别中…" + 异步反地理编码(services 库已内嵌, 零新依赖)。
     * RegeocodeQuery(LatLonPoint, 50f, GeocodeSearch.AMAP) 按官方签名:
     * 50f = 搜索半径(米); 回调 rCode==1000 取 formatAddress, 失败/3s 超时
     * 取兜底名"地图选点", 均走 adoptDest 落 marker 进 PREVIEW。
     */
    private fun startRegeocode(point: LatLng) {
        Toast.makeText(this, "识别中…", Toast.LENGTH_SHORT).show()
        val gen = ++regeoGen
        // 3s 超时兜底: SDK 无请求超时回调, 用主线程定时器兜底, 命中即代际+1 封死回调
        uiHandler.postDelayed({
            if (gen == regeoGen) {
                regeoGen++
                adoptDest(NaviLatLng(point.latitude, point.longitude), "地图选点")
            }
        }, REGEO_TIMEOUT_MS)
        try {
            com.amap.api.services.core.ServiceSettings.updatePrivacyShow(this, true, true)
            com.amap.api.services.core.ServiceSettings.updatePrivacyAgree(this, true)
        } catch (e: Exception) {
            Log.w(TAG, "反查隐私接口: ${e.message}")
        }
        val search = try {
            com.amap.api.services.geocoder.GeocodeSearch(this)
        } catch (e: Exception) {
            Log.w(TAG, "反查初始化失败: ${e.message}")
            return   // 超时兜底会接管, 此处不再重复 adoptDest
        }
        search.setOnGeocodeSearchListener(object :
            com.amap.api.services.geocoder.GeocodeSearch.OnGeocodeSearchListener {
            override fun onRegeocodeSearched(
                result: com.amap.api.services.geocoder.RegeocodeResult?,
                rCode: Int
            ) {
                runOnUiThread {
                    if (gen != regeoGen) return@runOnUiThread   // 已被超时兜底接管, 丢弃
                    regeoGen++
                    val name: String? = if (rCode == 1000 && result != null)
                        result.regeocodeAddress?.formatAddress?.takeIf { it.isNotBlank() }
                    else null
                    if (name != null) {
                        adoptDest(NaviLatLng(point.latitude, point.longitude), name)
                    } else {
                        // 失败(rCode!=1000/空结果)不崩, 取兜底名继续进预览
                        adoptDest(NaviLatLng(point.latitude, point.longitude), "地图选点")
                    }
                }
            }

            override fun onGeocodeSearched(
                result: com.amap.api.services.geocoder.GeocodeResult?,
                rCode: Int
            ) { /* 正向地理编码不用 */ }
        })
        val query = com.amap.api.services.geocoder.RegeocodeQuery(
            com.amap.api.services.core.LatLonPoint(point.latitude, point.longitude),
            50f,   // 搜索半径(米), 官方 demo 同值
            com.amap.api.services.geocoder.GeocodeSearch.AMAP
        )
        search.getFromLocationAsyn(query)
    }

    // ---------------- 提词(Inputtips) ----------------

    /** 高德输入提示: 全国范围(city 空串), 异步回调 */
    private fun requestInputtips(keyword: String) {
        if (keyword.isEmpty()) return   // 空输入不发请求(防抖入口已拦, 双保险)
        try {
            com.amap.api.services.core.ServiceSettings.updatePrivacyShow(this, true, true)
            com.amap.api.services.core.ServiceSettings.updatePrivacyAgree(this, true)
        } catch (e: Exception) {
            Log.w(TAG, "搜索隐私接口: ${e.message}")
        }
        val inputtips = try {
            Inputtips(this, InputtipsQuery(keyword, ""))   // city 空串 = 全国
        } catch (e: Exception) {
            Toast.makeText(this, "提词初始化失败: ${e.message}", Toast.LENGTH_SHORT).show()
            return
        }
        val gen = ++tipGen   // 每发一次请求代际 +1; SDK 未必能取消旧请求, 回调比对兜底
        inputtips.setInputtipsListener(object : Inputtips.InputtipsListener {
            override fun onGetInputtips(tipList: MutableList<Tip>?, rCode: Int) {
                runOnUiThread {
                    if (gen != tipGen) return@runOnUiThread   // 过期响应直接丢弃
                    if (rCode != 1000) {
                        renderList(listOf("未找到相关地点(code=$rCode)"))
                        return@runOnUiThread
                    }
                    tips = (tipList ?: emptyList()).filter { it.name != null }
                    mode = MODE_TIPS
                    if (tips.isEmpty()) {
                        renderList(listOf("未找到相关地点"))
                    } else {
                        renderList(tips.map { tipRow(it) })
                    }
                }
            }
        })
        inputtips.requestInputtipsAsyn()
    }

    /** 候选行文本: 名称 · 区划 · 距我x.xkm(距离需同时有蓝点位置与 tip 坐标) */
    private fun tipRow(tip: Tip): String {
        val sb = StringBuilder(tip.name ?: "?")
        tip.district?.takeIf { it.isNotBlank() }?.let { sb.append(" · ").append(it) }
        val p = tip.point
        val me = myLoc
        if (p != null && me != null) {
            val d = FloatArray(1)
            Location.distanceBetween(me.latitude, me.longitude, p.latitude, p.longitude, d)
            sb.append(" · %.1fkm".format(d[0] / 1000f))
        }
        return sb.toString()
    }

    /** 点选提词候选: 带坐标直接用; 无坐标按 adcode/区划 + 名称二次 POI 兜底 */
    private fun resolveTip(tip: Tip) {
        val name = tip.name ?: "?"
        val p = tip.point
        if (p != null) {
            adoptDest(NaviLatLng(p.latitude, p.longitude), name)
            return
        }
        val city = tip.adcode ?: tip.district ?: ""
        searchPoi(name, city, direct = true)
    }

    // ---------------- POI 搜索(关键字入口 + 提词无坐标兜底) ----------------

    /** 高德 POI 关键字搜索(异步回调)。direct=true 时只取首个带坐标结果当目的地 */
    private fun searchPoi(keyword: String, city: String, direct: Boolean) {
        try {
            com.amap.api.services.core.ServiceSettings.updatePrivacyShow(this, true, true)
            com.amap.api.services.core.ServiceSettings.updatePrivacyAgree(this, true)
        } catch (e: Exception) {
            Log.w(TAG, "搜索隐私接口: ${e.message}")
        }
        val query = com.amap.api.services.poisearch.PoiSearch.Query(keyword, "", city)
        query.pageSize = 10
        query.pageNum = 1
        val search = try {
            com.amap.api.services.poisearch.PoiSearch(this, query)
        } catch (e: Exception) {
            Toast.makeText(this, "搜索初始化失败: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        val gen = ++poiGen
        search.setOnPoiSearchListener(object :
            com.amap.api.services.poisearch.PoiSearch.OnPoiSearchListener {
            override fun onPoiSearched(
                result: com.amap.api.services.poisearch.PoiResult?,
                rcode: Int
            ) {
                if (gen != poiGen) return   // 过期响应直接丢弃
                if (rcode != 1000 || result == null) {
                    if (direct) runOnUiThread {
                        Toast.makeText(this@NaviActivity, "该地点无法定位", Toast.LENGTH_SHORT).show()
                    } else {
                        runOnUiThread {
                            pois = emptyList()
                            renderList(listOf("搜索失败 code=$rcode"))
                        }
                    }
                    return
                }
                val items = result.pois ?: emptyList()
                runOnUiThread {
                    if (direct) {
                        // 兜底模式: 提词候选无坐标, 取第一个带坐标的 POI 直接定为目的
                        val hit = items.firstOrNull { it.latLonPoint != null }
                        if (hit == null) {
                            Toast.makeText(this@NaviActivity, "该地点无法定位", Toast.LENGTH_SHORT).show()
                        } else {
                            val ll = hit.latLonPoint!!
                            adoptDest(NaviLatLng(ll.latitude, ll.longitude), hit.title ?: "?")
                        }
                    } else {
                        // 列表模式: 关键字搜索结果进浮层供挑选
                        pois = items.mapNotNull { p ->
                            val ll = p.latLonPoint ?: return@mapNotNull null
                            Pair(p.title ?: "?", NaviLatLng(ll.latitude, ll.longitude))
                        }
                        mode = MODE_POI
                        // 空结果也给浮层提示行(rCode=1000 但无带坐标 POI 时不至于无声无息;
                        // 浮层方案下 renderList 空=收起, 所以这里要显式给错误行)
                        renderList(if (pois.isEmpty()) listOf("未找到相关地点") else pois.map { it.first })
                    }
                }
            }

            override fun onPoiItemSearched(
                item: com.amap.api.services.core.PoiItem?,
                rcode: Int
            ) { /* 不用 */ }
        })
        search.searchPOIAsyn()
    }

    // ---------------- 选点与渲染 ----------------

    /** 确定目的地: 落 marker + 镜头对准 + 记坐标, 并发起算路预览(不再自动导航) */
    private fun adoptDest(ll: NaviLatLng, title: String) {
        selected = ll
        // "点选即消失": 目的地已定, 收起候选浮层与历史列表(各选点链路都汇到这)
        listView.visibility = View.GONE
        recentList.visibility = View.GONE
        val map = aMap ?: return
        // 旧 marker 逐引用 remove(禁 aMap.clear: 会连预览折线一起清掉)后加新的
        destMarker?.remove()
        val pos = LatLng(ll.latitude, ll.longitude)
        destMarker = map.addMarker(MarkerOptions().position(pos).title(title))
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(pos, 15f))
        // v0.9 历史目的地写点(T7-B): 选点即记, 不等算路结果; 仅本机存储无云端同步
        RecentDestStore.save(this, title, ll.latitude, ll.longitude)
        Toast.makeText(this, "已选: $title", Toast.LENGTH_SHORT).show()
        // v0.10.1 记录算路请求时刻: T10-C 定位等待提示的 3s 计时起点
        previewReqAtMs = SystemClock.elapsedRealtime()
        // 旧预览 UI 先撤下(折线逐引用 remove, 卡片收起), 等新预览发布再画。
        // 注意只能清 routeStrip 内部: 旧版 cardBox.removeAllViews() 会把 routeStrip
        // 连同 v0.10.1 的起点标注行一起摘出视图树且从不挂回, 预览卡片带再也
        // 画不出来(顺带修复的既有清场 bug)
        clearPreviewLines()
        renderedRef = null
        routeStrip.removeAllViews()
        cardViews.clear()
        renderedCardsRef = null
        startSourceTv.visibility = View.GONE
        cardBox.visibility = View.GONE
        startBtn.isEnabled = false
        simBtn.isEnabled = false
        // 确认导航 SDK 初始化后发起算路(串行两策略, 成功后发布 routeOptions)
        if (!NaviController.init(this)) {
            Toast.makeText(this, "导航 SDK 初始化失败", Toast.LENGTH_LONG).show()
            return
        }
        if (!NaviController.previewRoute(ll)) {
            Toast.makeText(this, "算路发起失败", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "算路中…", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- 预览态渲染(卡片 + 折线, 由 previewPoll 驱动) ----------------

    /**
     * 同步预览 UI 与 NaviController 数据:
     * 导航中 -> 收起卡片/折线(地图只留蓝点+marker); 无预览 -> 收起并提示错误;
     * 有预览 -> 重画卡片与折线。seqChanged=true 时才弹错误 Toast(防轮询重复弹)。
     */
    private fun syncPreviewUi(seqChanged: Boolean) {
        val opts = NaviController.routeOptions
        if (NaviController.isNavigating()) {
            cardBox.visibility = View.GONE
            clearPreviewLines()
            renderedRef = null
            renderedCardsRef = null
            startBtn.isEnabled = false
            simBtn.isEnabled = false
            return
        }
        startBtn.isEnabled = opts.isNotEmpty()
        simBtn.isEnabled = opts.isNotEmpty()   // v0.10.1 模拟骑行与开始导航同批维护
        if (opts.isEmpty()) {
            cardBox.visibility = View.GONE
            startSourceTv.visibility = View.GONE
            clearPreviewLines()
            renderedRef = null
            renderedCardsRef = null
            if (seqChanged) {
                NaviController.previewError?.let {
                    Toast.makeText(this, it, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        // v0.10.1 起点来源标注(T10-A): "起点=当前定位/最近位置", 数据层留空则隐藏
        val src = NaviController.startSource
        if (src.isEmpty()) {
            startSourceTv.visibility = View.GONE
        } else {
            startSourceTv.text = "起点=$src"
            startSourceTv.visibility = View.VISIBLE
        }
        renderCards(opts)
        renderPreviewLines(opts)
    }

    /**
     * 同步卡片带(v0.8 横滑): 路线集引用变化(新预览)→ 重建 buildRouteCards;
     * 仅选中切换(selectRoute 本地重画路径)→ 逐卡换描边, 保滚动位置不闪跳。
     */
    private fun renderCards(opts: List<NaviController.RouteOption>) {
        cardBox.visibility = View.VISIBLE
        if (renderedCardsRef !== opts) {
            buildRouteCards(opts)
        } else {
            applyCardStyle(NaviController.selectedRouteIndex)
        }
    }

    /**
     * 重建横滑卡片带: 每条 RouteOption 一张白底圆角卡(GradientDrawable 12dp),
     * 两行: "[标签]"(推荐/备选A/重算) + "25min · 12.3km"; 推荐第一张(NaviController
     * 发布顺序保证)。卡宽 = 屏宽×0.8(相邻卡露边提示可滑), 相邻卡间 8dp 边距
     * → cardStep = 卡宽+边距 是横滑吸附与点卡定位的统一步长。
     */
    private fun buildRouteCards(opts: List<NaviController.RouteOption>) {
        renderedCardsRef = opts
        val density = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val cardWpx = (screenW * 0.8f).toInt()
        val gapPx = (8 * density).toInt()
        cardStepPx = cardWpx + gapPx
        cardCount = opts.size
        cardViews.clear()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        opts.forEachIndexed { i, o ->
            val card = makeRouteCard(o, i, density)
            cardViews.add(card)
            row.addView(card, LinearLayout.LayoutParams(
                cardWpx, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = gapPx   // 卡间边距, 步长数学的前提(scrollX = idx*cardStep)
            })
        }
        routeStrip.removeAllViews()
        routeStrip.addView(row)
        applyCardStyle(NaviController.selectedRouteIndex)
        // 重建后把选中卡滚到可视位(瞬移不动画)。必须 post 到布局之后: 子视图未
        // 测量时 scrollX 会被钳到 0。停稳去抖回调算出的卡号与选中相等,
        // 不构成"吸附→选中→重建→吸附"反馈环
        routeStrip.post {
            routeStrip.scrollTo(NaviController.selectedRouteIndex * cardStepPx, 0)
        }
    }

    /** 单张路线卡片: 白底圆角, 两行文本; 点卡 = selectRoute 统一入口 + 平滑滚到该卡 */
    private fun makeRouteCard(
        o: NaviController.RouteOption,
        i: Int,
        density: Float
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (12 * density).toInt(), (8 * density).toInt(),
                (12 * density).toInt(), (8 * density).toInt()
            )
        }
        val tvLabel = TextView(this).apply {
            text = "[${o.label}]"
            setTextColor(COLOR_CARD_FG)
            typeface = Typeface.DEFAULT_BOLD
        }
        val tvMeta = TextView(this).apply {
            text = formatCardMeta(o)
            setTextColor(COLOR_CARD_FG)
        }
        card.addView(tvLabel)
        card.addView(tvMeta)
        card.setOnClickListener {
            selectRoute(i)
            // 点卡后平滑滚到该卡; 滚动停稳的去抖吸附算出同一卡号, 与已选中相等(无环)
            routeStrip.smoothScrollTo(i * cardStepPx, 0)
        }
        return card
    }

    /** 逐卡换描边: 选中 = 白底 + 2dp 青色描边; 未选 = 灰底(不重建视图, 保滚动位置) */
    private fun applyCardStyle(sel: Int) {
        val density = resources.displayMetrics.density
        cardViews.forEachIndexed { i, card ->
            card.background = GradientDrawable().apply {
                cornerRadius = 12 * density
                if (i == sel) {
                    setColor(COLOR_CARD_SEL_BG)
                    setStroke((2 * density).toInt(), COLOR_CARD_STROKE)
                } else {
                    setColor(COLOR_CARD_NORM_BG)
                }
            }
        }
    }

    /**
     * 选路统一入口(点卡/横滑吸附共用): selectedRouteIndex 写入 + seq++
     * (页面/T4/固件全量重发都靠 seq 感知)+ 本地立即描边切换与折线重画
     * (逐引用 remove 重建, 禁 aMap.clear; 500ms 轮询兜底)。
     */
    private fun selectRoute(idx: Int) {
        val opts = NaviController.routeOptions
        if (idx < 0 || idx >= opts.size) return
        if (idx == NaviController.selectedRouteIndex) return   // 同卡重复选中不空转 seq
        NaviController.selectedRouteIndex = idx
        NaviController.routePreviewSeq++
        seenPreviewSeq = NaviController.routePreviewSeq
        syncPreviewUi(false)
    }

    /** 卡片第二行: "25min · 12.3km"; SDK 失败(-1)的字段显示 "?" */
    private fun formatCardMeta(o: NaviController.RouteOption): String {
        val t = if (o.timeSec >= 0) "${o.timeSec / 60}min" else "min?"
        val d = if (o.lengthM >= 0) "%.1fkm".format(o.lengthM / 1000.0) else "km?"
        return "$t · $d"
    }

    /**
     * 重画预览折线: 先画未选(灰), 最后画选中(蓝) —— 后画者在上, 选中线永远最顶层;
     * 换路线/换选中都是旧引用 remove 再重画, 不用 aMap.clear(会清 T2 的 marker/蓝点)。
     */
    private fun renderPreviewLines(opts: List<NaviController.RouteOption>) {
        val map = aMap ?: return
        clearPreviewLines()
        val sel = NaviController.selectedRouteIndex
        opts.forEachIndexed { i, o ->
            if (i != sel) drawRouteLine(map, o, COLOR_LINE_GRAY, 1f)
        }
        opts.forEachIndexed { i, o ->
            if (i == sel) drawRouteLine(map, o, COLOR_LINE_BLUE, 2f)
        }
        // 相机只在路线集真正更换时 fitBounds; 点卡片切换(引用不变)不动相机, 避免镜头跳动
        if (renderedRef !== opts) {
            renderedRef = opts
            fitRouteBounds(map, opts)
        }
    }

    /** 画一条路线折线(10px 宽, zIndex 控制叠放) */
    private fun drawRouteLine(map: AMap, o: NaviController.RouteOption, color: Int, z: Float) {
        val line = map.addPolyline(
            PolylineOptions()
                .addAll(o.points.map { LatLng(it.first, it.second) })
                .width(10f)
                .color(color)
                .zIndex(z)
        )
        previewLines.add(line)
    }

    /** 预览折线逐条 remove(禁 aMap.clear, 保住 marker 与定位蓝点) */
    private fun clearPreviewLines() {
        previewLines.forEach { it.remove() }
        previewLines.clear()
    }

    /** 镜头 fit 所有路线点(LatLngBounds.builder() 静态工厂 + include/build, 2.0.1 起) */
    private fun fitRouteBounds(map: AMap, opts: List<NaviController.RouteOption>) {
        val builder = LatLngBounds.builder()
        opts.forEach { o -> o.points.forEach { builder.include(LatLng(it.first, it.second)) } }
        try {
            map.moveCamera(CameraUpdateFactory.newLatLngBounds(builder.build(), 80))
        } catch (e: Exception) {
            Log.w(TAG, "fitBounds: ${e.message}")
        }
    }

    // ---------------- 历史目的地(T7-B): HOME 态读点 + 列表渲染 ----------------

    /**
     * 历史目的地列表(HOME 态): 输入框为空且有历史时显示, 覆盖在地图上层;
     * 列表项两行(名称 / 坐标+时间), 尾部固定一项"清除历史"。
     * 点击数据项 -> adoptDest(NaviLatLng, name) 直接进预览 —— "冷启动到开始导航
     * = 2 次点击"的主链路; 点击清除项 -> 清 SharedPreferences 并刷新。
     */
    private fun renderRecentList() {
        // 只在 HOME 态且输入框为空时出现(输入中让位给候选浮层, 天然互不干扰)
        if (state != STATE_HOME || kwEdit.text.toString().trim().isNotEmpty()) {
            recentList.visibility = View.GONE
            return
        }
        val history = RecentDestStore.load(this)
        if (history.isEmpty()) {
            recentList.visibility = View.GONE
            return
        }
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
        // 行数据: 数据项两行文本 + 尾部"清除历史"项(用 t1=t2="" 的空坐标行区分)
        val rows = history.map { d ->
            mapOf(
                "t1" to d.name,
                "t2" to String.format(
                    java.util.Locale.US, "%.4f, %.4f · %s",
                    d.lat, d.lon, if (d.ts > 0) fmt.format(java.util.Date(d.ts)) else ""
                )
            )
        } + mapOf("t1" to "清除历史", "t2" to "")
        recentList.adapter = SimpleAdapter(
            this, rows, android.R.layout.simple_list_item_2,
            arrayOf("t1", "t2"), intArrayOf(android.R.id.text1, android.R.id.text2)
        )
        recentList.setOnItemClickListener { _, _, pos, _ ->
            if (pos >= history.size) {
                // 尾部"清除历史"项: 清 SharedPreferences 并刷新(收起)
                RecentDestStore.clear(this)
                renderRecentList()
                Toast.makeText(this, "已清除历史目的地", Toast.LENGTH_SHORT).show()
            } else if (pos < history.size) {
                val d = history[pos]
                adoptDest(NaviLatLng(d.lat, d.lon), d.name)
            }
        }
        recentList.visibility = View.VISIBLE
    }

    /**
     * 统一渲染候选浮层(v0.7.1 起不再常驻占屏): 有内容 -> 挂 adapter 显示;
     * 空内容 -> 直接收起(旧版这里会塞一行"无结果"占位, 浮层方案下改为整层隐藏,
     * "清空即消失"由 TextWatcher 的空文本分支走到这实现)。
     * "未找到相关地点(code=…)"等错误提示行由各回调显式传入, 仍会以浮层展示。
     */
    private fun renderList(rows: List<String>) {
        if (rows.isEmpty()) {
            listView.visibility = View.GONE
            return
        }
        listView.adapter = SimpleAdapter(
            this, rows.map { mapOf("t" to it) }, android.R.layout.simple_list_item_1,
            arrayOf("t"), intArrayOf(android.R.id.text1)
        )
        listView.visibility = View.VISIBLE
    }

    // ---------------- MapView 生命周期转发(全套五个, 9.5.0 无 onLowMemory) ----------------

    override fun onResume() {
        super.onResume()
        mapView.onResume()
    }

    override fun onPause() {
        mapView.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)   // 防抖残留回调一并清掉
        mapView.onDestroy()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "NaviActivity"
        private const val DEBOUNCE_MS = 300L   // 提词防抖
        private const val MODE_TIPS = 0        // ListView 当前显示提词候选
        private const val MODE_POI = 1         // ListView 当前显示关键字 POI 结果
        private const val POLL_MS = 500L       // 预览态轮询周期(routePreviewSeq/导航态)
        private const val SCROLL_SETTLE_MS = 120L   // 横滑"静止"去抖窗(事件停 120ms 结算吸附)
        private const val REGEO_TIMEOUT_MS = 3000L  // 长按反地理编码超时兜底窗(T7-C)
        private const val LOC_HINT_DELAY_MS = 3000L // 选点后无结果多久换"正在定位起点"提示(T10-C)

        // v0.9 三态状态机(T7-A): 与 deriveState() 的推导规则一一对应
        private const val STATE_HOME = 0        // 无预览且未导航
        private const val STATE_PREVIEW = 1     // 算路已发布且未导航
        private const val STATE_NAVIGATING = 2  // latest.active

        // 预览配色(ARGB; toInt() 不能进 const val, 用普通 val)
        private val COLOR_LINE_BLUE = 0xFF0091FF.toInt()   // 选中路线(高德蓝)
        private val COLOR_LINE_GRAY = 0xFF9E9E9E.toInt()   // 未选路线
        private val COLOR_CARD_SEL_BG = 0xFFFFFFFF.toInt()   // 卡片选中: 白底
        private val COLOR_CARD_NORM_BG = 0xFFEFEFEF.toInt()  // 卡片未选: 灰底
        private val COLOR_CARD_STROKE = 0xFF00BCD4.toInt()   // 卡片选中描边: 青色(2dp)
        private val COLOR_CARD_FG = 0xFF222222.toInt()       // 卡片文字(两态同色, 靠底色/描边区分)

        // 指引面板配色(T7-D): 深色底上白字为主, <100m 警示红, 副行灰(同一色值体系内)
        private val COLOR_GUIDE_FG = 0xFFFFFFFF.toInt()      // 转向字形/距离大字: 白
        private val COLOR_GUIDE_SUB = 0xFFAAAAAA.toInt()     // 剩余副行: 灰
        private val COLOR_GUIDE_WARN = 0xFFFF4444.toInt()    // 距离<100m 临近转向警示红(工单指定)
    }
}
