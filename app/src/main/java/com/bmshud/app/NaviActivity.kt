package com.bmshud.app

import android.app.Activity
import android.location.Location
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.SimpleAdapter
import android.widget.Toast
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.MapView
import com.amap.api.maps.MapsInitializer
import com.amap.api.maps.model.LatLng
import com.amap.api.maps.model.MarkerOptions
import com.amap.api.maps.model.MyLocationStyle
import com.amap.api.navi.model.NaviLatLng
import com.amap.api.services.help.Inputtips
import com.amap.api.services.help.InputtipsQuery
import com.amap.api.services.help.Tip

/**
 * NaviActivity —— 自建导航控制页: 地图 + 搜索提词 + 选点导航。
 * 纯 android.app.Activity + 纯代码布局(零 XML), 与全工程风格一致。
 *
 * 数据流: 输入框防抖提词(Inputtips) -> 点选候选 -> Tip 带坐标直接用,
 * 无坐标则按 adcode+名称二次 POI 查询兜底 -> 地图落 marker 记目的地
 * -> NaviController.startRideRoute() -> 算路成功 SDK 自动 startNavi
 * -> 每秒回调 -> HudService 发 #n/#d/#v 给板子。
 *
 * 地图侧: navi-3dmap 内嵌 3D 地图, MapView 纯代码创建, 五个生命周期回调全转发
 * (9.5.0 的 MapView 没有 onLowMemory, 无从转发); 蓝点用 SDK 默认定位源,
 * 不建第二套定位客户端, 导航定位仍走 NaviController 独立那套。
 * 坐标系: 高德全链路 GCJ-02, SDK 内部自洽, 不做偏移换算。
 *
 * API 均按官方 javadoc 逐字核对(a.amap.com Android_Map_Doc):
 *   - Inputtips(context, query) + setInputtipsListener + requestInputtipsAsyn()
 *     (没有 getInputtipsAsyn, 同步版是 requestInputtips: List<Tip>);
 *   - Tip.getPoint() 返回 LatLonPoint(services 包), 落地图要转 maps 包 LatLng;
 *   - MapsInitializer.updatePrivacyShow(context, isContains, isShow) 在 MapView 创建前调;
 *   - AMap.setMyLocationEnabled(boolean) 无对应 getter, Kotlin 里只能显式方法调用。
 */
class NaviActivity : Activity() {

    private lateinit var kwEdit: EditText
    private lateinit var searchBtn: Button
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var listView: ListView
    private lateinit var mapView: MapView
    private var aMap: AMap? = null

    // 列表数据: 提词候选与关键字 POI 共用一个 ListView, 用 mode 区分点击行为
    private var tips: List<Tip> = emptyList()
    private var pois: List<Pair<String, NaviLatLng>> = emptyList()   // (标题, 坐标)
    private var mode = MODE_TIPS

    // 当前目的地(供开始导航按钮), 提词与关键字 POI 两条链路都汇到这里
    private var selected: NaviLatLng? = null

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

        // 纯代码布局(与项目零 XML 依赖风格一致): 搜索行 / 地图 / 候选列表 / 控制按钮
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
        }
        kwEdit = EditText(this).apply { hint = "输入目的地关键字, 如: 公司" }
        searchBtn = Button(this).apply { text = "搜索" }
        row.addView(kwEdit, android.widget.LinearLayout.LayoutParams(0,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(searchBtn)
        root.addView(row)

        mapView = MapView(this)
        root.addView(mapView, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        listView = ListView(this)
        root.addView(listView, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        startBtn = Button(this).apply { text = "开始导航(骑行)" }
        stopBtn = Button(this).apply { text = "停止导航" }
        root.addView(startBtn)
        root.addView(stopBtn)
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
        startBtn.setOnClickListener {
            val dest = selected
            if (dest == null) {
                Toast.makeText(this, "先从列表选一个目的地", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!NaviController.init(this)) {
                Toast.makeText(this, "导航 SDK 初始化失败", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            NaviController.startRideRoute(dest)
            Toast.makeText(this, "算路中…(GPS 定位后自动开始)", Toast.LENGTH_SHORT).show()
        }
        stopBtn.setOnClickListener {
            NaviController.stop()
            Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show()
        }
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
                        // 列表模式: 关键字搜索结果进 ListView 供挑选
                        pois = items.mapNotNull { p ->
                            val ll = p.latLonPoint ?: return@mapNotNull null
                            Pair(p.title ?: "?", NaviLatLng(ll.latitude, ll.longitude))
                        }
                        mode = MODE_POI
                        renderList(pois.map { it.first })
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

    /** 确定目的地: 落 marker + 镜头对准 + 记坐标(开始导航按钮即用这个) */
    private fun adoptDest(ll: NaviLatLng, title: String) {
        selected = ll
        val map = aMap ?: return
        map.clear(true)   // 清旧 marker, 参数 true 保留定位蓝点
        val pos = LatLng(ll.latitude, ll.longitude)
        map.addMarker(MarkerOptions().position(pos).title(title))
        map.moveCamera(CameraUpdateFactory.newLatLngZoom(pos, 15f))
        Toast.makeText(this, "已选: $title", Toast.LENGTH_SHORT).show()
    }

    /** 统一渲染 ListView(空列表给占位行, 不给空白页) */
    private fun renderList(rows: List<String>) {
        val data = if (rows.isEmpty()) listOf(mapOf("t" to "无结果")) else rows.map { mapOf("t" to it) }
        listView.adapter = SimpleAdapter(
            this, data, android.R.layout.simple_list_item_1,
            arrayOf("t"), intArrayOf(android.R.id.text1)
        )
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
    }
}
