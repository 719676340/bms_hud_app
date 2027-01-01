package com.bmshud.app

/**
 * NavNotificationParser —— 把高德/百度地图的"导航通知"文本解析成板子指令所需字段。
 * 纯 Kotlin、无 Android 依赖,便于日后抽成单元测试。
 *
 * 输入:通知 title + text;输出:转向 / 距下一转向 / 路名(车速一般来自 GPS,通知里只是兜底)。
 *
 * ⚠ TODO(Phase 4 实测,README 已列):以下全部为"基于常见文案的启发式假设",
 *   必须真机抓到高德/百度真实通知后逐条校准:
 *   1) TURN_KEYWORDS 转向关键词表与优先级;
 *   2) DIST_RE 距离正则(全半角、"米后/公里后"词序、区间写法如"200米后");
 *   3) ROAD_RE 路名正则(高德常见"沿XX(向XX)行驶N米"格式);
 *   4) looksLikeNavigation 导航通知识别(误报率/漏报率);
 *   5) 通知 extras 里是否有大字视图 EXTRA_BIG_TEXT、进度条等更稳的字段可取。
 */
object NavNotificationParser {

    /** 一次导航通知的解析结果 */
    data class NavInfo(
        val turn: HudProtocol.TurnDir?,   // null = 通知里没提转向
        val distM: Int?,                  // null = 没解析到距离
        val roadName: String?,            // null = 没解析到路名
        val sourcePackage: String,        // 来源包名(高德/百度)
        val rawTitle: String,             // 原始 title(调试用)
        val rawText: String,              // 原始 text(调试用)
        val timeMs: Long                  // 解析时刻
    )

    /** 已知导航 App 包名(命中即信任为导航通知)。public: 监听器也用它过滤白名单 */
    val NAV_PACKAGES_PUB = setOf(
        "com.autonavi.minimap",   // 高德地图
        "com.baidu.BaiduMap",     // 百度地图
        "com.tencent.map"         // 腾讯地图(顺手支持)
    )

    /**
     * 转向关键词表:顺序即优先级,复合词(掉头/左后方)必须排在单关键词(左转)前面。
     * 注意:板子指令集只有 L/R/F/N,没有"掉头"图标,暂映射为左转(视觉最接近)。
     */
    private val TURN_KEYWORDS: List<Pair<String, HudProtocol.TurnDir>> = listOf(
        "掉头" to HudProtocol.TurnDir.LEFT,        // TODO 实测:确认高德文案("向左后方行驶"/"掉头")
        "左后方" to HudProtocol.TurnDir.LEFT,
        "右后方" to HudProtocol.TurnDir.RIGHT,
        "左前方" to HudProtocol.TurnDir.LEFT,
        "右前方" to HudProtocol.TurnDir.RIGHT,
        "左转" to HudProtocol.TurnDir.LEFT,
        "右转" to HudProtocol.TurnDir.RIGHT,
        "向左" to HudProtocol.TurnDir.LEFT,
        "向右" to HudProtocol.TurnDir.RIGHT,
        "直行" to HudProtocol.TurnDir.FORWARD,
        "向前" to HudProtocol.TurnDir.FORWARD,
        "继续沿" to HudProtocol.TurnDir.FORWARD,
        "沿当前道路" to HudProtocol.TurnDir.FORWARD
    )

    /** 距离正则:"300米" "1.2公里" "80m" "2km" */
    private val DIST_RE = Regex("""(\d+(?:\.\d+)?)\s*(千米|公里|km|米|m)""", RegexOption.IGNORE_CASE)

    /** 路名正则:"沿 京沪高速 行驶/直行/继续" → 捕获路名(1~24 字,不含标点空白) */
    private val ROAD_RE = Regex("""沿\s*([^,，。;；!?\s]{1,24}?)(?:行驶|直行|继续)""")

    /** 车速正则:少数导航通知会带"车速 xx 公里/小时"(待实测,通常取不到,GPS 兜底) */
    private val SPEED_RE = Regex("""(?:车速|时速)\s*(\d+(?:\.\d+)?)""")

    /**
     * 解析一条通知。
     * @return NavInfo 或 null(不像导航通知 / 没解析到任何有效字段)
     */
    fun parse(packageName: String?, title: String?, text: String?, nowMs: Long): NavInfo? {
        if (title.isNullOrBlank() && text.isNullOrBlank()) return null
        val combined = "${title.orEmpty().trim()} ${text.orEmpty().trim()}"
        if (!looksLikeNavigation(packageName, combined)) return null

        // 转向:按关键词表优先级取第一个命中
        var turn: HudProtocol.TurnDir? = null
        for ((kw, dir) in TURN_KEYWORDS) {
            if (kw in combined) {
                turn = dir
                break
            }
        }

        // 距离:取第一个匹配;"公里/km/千米"换算成米
        val dist = DIST_RE.find(combined)?.let { m ->
            val v = m.groupValues[1].toFloatOrNull() ?: return@let null
            val unit = m.groupValues[2].lowercase()
            (if (unit == "米" || unit == "m") v else v * 1000f).toInt()
        }

        val road = ROAD_RE.find(combined)?.groupValues?.get(1)?.trim()
        val speedKmh = SPEED_RE.find(combined)?.groupValues?.get(1)?.toFloatOrNull()

        // 什么有效字段都没有,不打扰下游
        if (turn == null && dist == null && speedKmh == null) return null

        return NavInfo(
            turn = turn,
            distM = dist,
            roadName = road,
            sourcePackage = packageName.orEmpty(),
            rawTitle = title.orEmpty(),
            rawText = text.orEmpty(),
            timeMs = nowMs
        )
    }

    /** 是否像导航通知:包名白名单直通;否则要求"转向词+距离"同时出现或含"导航"字样 */
    private fun looksLikeNavigation(packageName: String?, combined: String): Boolean {
        if (packageName in NAV_PACKAGES_PUB) return true
        return combined.contains("导航") ||
            (TURN_KEYWORDS.any { it.first in combined } && DIST_RE.containsMatchIn(combined))
    }
}
