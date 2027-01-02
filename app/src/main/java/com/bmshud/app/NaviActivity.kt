package com.bmshud.app

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
 */
class NaviActivity : Activity() {

    private lateinit var kwEdit: EditText
    private lateinit var searchBtn: Button
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var listView: ListView
    private lateinit var mapView: MapView
    private lateinit var cardBox: android.widget.LinearLayout   // 卡片区竖排容器
    private lateinit var routeStrip: HorizontalScrollView       // v0.8 横滑卡片带
    private var aMap: AMap? = null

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

    // ---------------- 预览轮询(纯代码实现, 500ms 看 routePreviewSeq/导航态) ----------------

    private var seenPreviewSeq = -1L   // 轮询已处理的 routePreviewSeq
    private var lastNavUi = false      // 轮询上次看到的导航态(开始/停止导航也要刷 UI)

    private val previewPoll = object : Runnable {
        override fun run() {
            val seq = NaviController.routePreviewSeq
            val navigating = NaviController.isNavigating()
            val seqChanged = seq != seenPreviewSeq
            if (seqChanged || navigating != lastNavUi) {
                seenPreviewSeq = seq
                lastNavUi = navigating
                syncPreviewUi(seqChanged)
            }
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
        val topOverlay = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val searchRow = android.widget.LinearLayout(this).apply {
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
        root.addView(topOverlay, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.TOP))

        // 第 3 层(底): 半透明深色底容器悬浮在地图下部, 装路线卡片 + 导航按钮
        val bottomOverlay = android.widget.LinearLayout(this).apply {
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
        stopBtn = Button(this).apply { text = "停止导航" }
        // 按钮行: 开始/停止各占一半, 中间留缝
        val btnRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        btnRow.addView(startBtn, android.widget.LinearLayout.LayoutParams(0,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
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
        // [开始导航]: 仅预览路线就绪后可点 -> beginNavigation -> startNavi(1)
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
        stopBtn.setOnClickListener {
            NaviController.stop()
            Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show()
        }

        // 启动预览轮询: 算路发布/卡片切换/导航态变化都靠它驱动 UI(见 previewPoll)
        seenPreviewSeq = NaviController.routePreviewSeq
        lastNavUi = NaviController.isNavigating()
        uiHandler.post(previewPoll)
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
        aMap = map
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
        // "点选即消失": 目的地已定, 收起候选浮层(直接点提词/兜底 POI 两条链路都汇到这)
        listView.visibility = View.GONE
        val map = aMap ?: return
        // 旧 marker 逐引用 remove(禁 aMap.clear: 会连预览折线一起清掉)后加新的
        destMarker?.remove()
        val pos = LatLng(ll.latitude, ll.longitude)
        destMarker = map.addMarker(MarkerOptions().position(pos).title(title))
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(pos, 15f))
        Toast.makeText(this, "已选: $title", Toast.LENGTH_SHORT).show()
        // 旧预览 UI 先撤下(折线逐引用 remove, 卡片收起), 等新预览发布再画
        clearPreviewLines()
        renderedRef = null
        cardBox.removeAllViews()
        cardViews.clear()
        renderedCardsRef = null
        cardBox.visibility = View.GONE
        startBtn.isEnabled = false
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
            return
        }
        startBtn.isEnabled = opts.isNotEmpty()
        if (opts.isEmpty()) {
            cardBox.visibility = View.GONE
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

        // 预览配色(ARGB; toInt() 不能进 const val, 用普通 val)
        private val COLOR_LINE_BLUE = 0xFF0091FF.toInt()   // 选中路线(高德蓝)
        private val COLOR_LINE_GRAY = 0xFF9E9E9E.toInt()   // 未选路线
        private val COLOR_CARD_SEL_BG = 0xFFFFFFFF.toInt()   // 卡片选中: 白底
        private val COLOR_CARD_NORM_BG = 0xFFEFEFEF.toInt()  // 卡片未选: 灰底
        private val COLOR_CARD_STROKE = 0xFF00BCD4.toInt()   // 卡片选中描边: 青色(2dp)
        private val COLOR_CARD_FG = 0xFF222222.toInt()       // 卡片文字(两态同色, 靠底色/描边区分)
    }
}
