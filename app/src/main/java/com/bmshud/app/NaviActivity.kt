package com.bmshud.app

import android.app.Activity
import com.amap.api.navi.model.NaviLatLng
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.SimpleAdapter
import android.widget.Toast

/**
 * NaviActivity —— 自建导航控制页: 搜目的地 -> 选 -> 开始/停止导航。
 * 纯 android.app.Activity + SimpleAdapter, 与全工程风格一致。
 *
 * 数据流: 搜索关键字 -> 高德 POI -> 列表选一项 -> NaviController.startRideRoute()
 * -> 算路成功 SDK 自动 startNavi -> 每秒回调 -> HudService 发 #n/#d/#v 给板子。
 */
class NaviActivity : Activity() {

    private lateinit var kwEdit: EditText
    private lateinit var searchBtn: Button
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var listView: ListView
    private var pois: List<Pair<String, NaviLatLng>> = emptyList()   // (标题, 坐标)
    private var selected: NaviLatLng? = null
    private var selectedTitle: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 纯代码布局(与项目零 XML 依赖风格一致, 简单页面不值得一个 XML)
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

        startBtn = Button(this).apply { text = "开始导航(骑行)" }
        stopBtn = Button(this).apply { text = "停止导航" }
        listView = ListView(this)
        root.addView(startBtn)
        root.addView(stopBtn)
        root.addView(listView, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        setContentView(root)

        searchBtn.setOnClickListener {
            val kw = kwEdit.text.toString().trim()
            if (kw.isEmpty()) return@setOnClickListener
            searchPoi(kw)
        }
        listView.setOnItemClickListener { _, _, pos, _ ->
            if (pos < pois.size) {
                selected = pois[pos].second
                selectedTitle = pois[pos].first
                Toast.makeText(this, "已选: $selectedTitle", Toast.LENGTH_SHORT).show()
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

    /** 高德 POI 关键字搜索(异步回调) */
    private fun searchPoi(keyword: String) {
        try {
            com.amap.api.services.core.ServiceSettings.updatePrivacyShow(this, true, true)
            com.amap.api.services.core.ServiceSettings.updatePrivacyAgree(this, true)
        } catch (e: Exception) {
            Log.w(TAG, "搜索隐私接口: ${e.message}")
        }
        val query = com.amap.api.services.poisearch.PoiSearch.Query(keyword, "", "")
        query.pageSize = 10
        query.pageNum = 1
        val search = try {
            com.amap.api.services.poisearch.PoiSearch(this, query)
        } catch (e: Exception) {
            Toast.makeText(this, "搜索初始化失败: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        search.setOnPoiSearchListener(object :
            com.amap.api.services.poisearch.PoiSearch.OnPoiSearchListener {
            override fun onPoiSearched(
                result: com.amap.api.services.poisearch.PoiResult?,
                rcode: Int
            ) {
                if (rcode != 1000 || result == null) {
                    runOnUiThread {
                        Toast.makeText(this@NaviActivity, "搜索失败 code=$rcode", Toast.LENGTH_SHORT).show()
                    }
                    return
                }
                val items = result.pois ?: emptyList()
                pois = items.mapNotNull { p ->
                    val ll = p.latLonPoint ?: return@mapNotNull null
                    Pair(p.title ?: "?", NaviLatLng(ll.latitude, ll.longitude))
                }
                runOnUiThread { renderList() }
            }

            override fun onPoiItemSearched(
                item: com.amap.api.services.core.PoiItem?,
                rcode: Int
            ) { /* 不用 */ }
        })
        search.searchPOIAsyn()
    }

    private fun renderList() {
        val data = pois.map { mapOf("t" to it.first) }
        if (data.isEmpty()) {
            data.toMutableList().add(mapOf("t" to "无结果"))
        }
        listView.adapter = SimpleAdapter(
            this, data, android.R.layout.simple_list_item_1,
            arrayOf("t"), intArrayOf(android.R.id.text1)
        )
    }

    companion object {
        private const val TAG = "NaviActivity"
    }
}
