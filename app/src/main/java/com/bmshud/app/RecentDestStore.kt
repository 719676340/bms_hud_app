package com.bmshud.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * RecentDestStore —— 历史目的地本地存储(v0.9, 工单 T7-B)。
 *
 * 持久化: SharedPreferences("navi_recent", MODE_PRIVATE) 存一条 JSON 数组字符串
 * (org.json 为 platform 自带, 零新依赖), 记录结构 {name, lat, lon, ts}。
 * 容量 8 条 LRU; 去重键 = name + "%.4f|%.4f" 坐标圆整(约 11m 网格), 命中即
 * 刷新 ts 并置顶。全文件纯静态方法(object + 静态语义, 无实例状态)。
 *
 * 读写点约定:
 *   写点 —— NaviActivity.adoptDest() 成功落 marker 后 save()(选点即记, 不等算路结果);
 *   读点 —— NaviActivity HOME 态 renderRecentList()(输入框为空且有历史时显示);
 *   清除 —— 历史列表尾"清除历史"项 clear()。
 *
 * 隐私口径: 仅本机 SharedPreferences 存储, 无云端同步、无任何网络上报。
 */
object RecentDestStore {

    private const val PREFS_NAME = "navi_recent"
    private const val KEY_LIST = "recent_list"   // 单 key 存整个 JSON 数组
    private const val MAX_SIZE = 8               // 容量 8 条 LRU

    /** 一条历史目的地记录 */
    data class RecentDest(
        val name: String,
        val lat: Double,
        val lon: Double,
        val ts: Long   // 最近选择时间戳(ms), 排序/展示用
    )

    /** 去重键: 名称 + 坐标按 %.4f 圆整(≈11m 网格), 同名同点位视为同一条。
     *  显式 Locale.US: %f 在部分区域默认 Locale 下会输出逗号小数点, 会污染键比较 */
    private fun dedupKey(name: String, lat: Double, lon: Double): String =
        name + "|" + String.format(java.util.Locale.US, "%.4f|%.4f", lat, lon)

    /** 取 prefs(全静态, 每次按名取, 不持有 context) */
    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 记录一次目的地选择: 命中去重键则刷新 ts 并置顶, 否则插入头部;
     * 超 8 条淘汰最旧(尾部)。任何解析异常都当空列表处理, 绝不向上抛。
     */
    fun save(context: Context, name: String, lat: Double, lon: Double) {
        val list = load(context).toMutableList()
        val key = dedupKey(name, lat, lon)
        val now = System.currentTimeMillis()
        list.removeAll { dedupKey(it.name, it.lat, it.lon) == key }   // 命中即去旧
        list.add(0, RecentDest(name, lat, lon, now))                  // 置顶
        if (list.size > MAX_SIZE) {
            list.subList(MAX_SIZE, list.size).clear()                 // 淘汰最旧
        }
        prefs(context).edit().putString(KEY_LIST, toJson(list)).apply()
    }

    /** 读全部历史(按置顶序); JSON 解析异常返回空列表(坏数据当没有, 不崩) */
    fun load(context: Context): List<RecentDest> {
        val raw = prefs(context).getString(KEY_LIST, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RecentDest(
                    name = o.optString("name", "?"),
                    lat = o.getDouble("lat"),
                    lon = o.getDouble("lon"),
                    ts = o.optLong("ts", 0L)
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 清空历史("清除历史"项调用; prefs 整个删掉, 不留空数组) */
    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    /** 序列化为 JSON 数组字符串(字段顺序固定, 便于人肉排查) */
    private fun toJson(list: List<RecentDest>): String {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(JSONObject().apply {
                put("name", d.name)
                put("lat", d.lat)
                put("lon", d.lon)
                put("ts", d.ts)
            })
        }
        return arr.toString()
    }
}
