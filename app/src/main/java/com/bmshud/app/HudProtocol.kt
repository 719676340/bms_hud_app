package com.bmshud.app

import java.util.Calendar
import java.util.Locale

/**
 * HudProtocol —— HUD 指令集 v1 组装与 #b 行解析。
 * 协议出处:bms_hud/docs/PHASE3_WORKORDER.md 第 1 节。
 *
 * 行协议:每行一条 "#<key>,<value>";发送端负责追加 '\n'(NusBleClient.sendLine 统一做),
 * 这里只负责拼出"不带换行符"的行内容,并对齐板子侧格式约定:
 *   #v,<0~999.9>  车速 km/h(一位小数,板子按 ×10 整数存)
 *   #n,<L/R/F/N>  转向:左/右/直行/无
 *   #d,<整数米>   距下一转向
 *   #t,<0~999.9>  行程 km(一位小数)
 *   #c,<hhmm>     4 位数字时钟
 *   #b,<soc>,<volt>,<cur>  板子 TX 每 2s 回传(0.01V / 0.01A)
 */
object HudProtocol {

    /** 转向枚举:与板子 #n,<L/R/F/N> 一一对应 */
    enum class TurnDir(val code: String) {
        LEFT("L"),      // 左转
        RIGHT("R"),     // 右转
        FORWARD("F"),   // 直行
        NONE("N")       // 无转向
    }

    /** #v:车速 km/h,一位小数,夹到 0~999.9 */
    fun toSpeedLine(kmh: Float): String =
        String.format(Locale.US, "#v,%.1f", kmh.coerceIn(0f, 999.9f))

    /** #n:转向意图 */
    fun toTurnLine(dir: TurnDir): String = "#n,${dir.code}"

    /** #d:距下一转向(整数米,非负) */
    fun toDistLine(meters: Int): String = "#d,${meters.coerceAtLeast(0)}"

    /** #t:行程 km,一位小数 */
    fun toTripLine(km: Float): String =
        String.format(Locale.US, "#t,%.1f", km.coerceIn(0f, 999.9f))

    /** #c:4 位数字时钟,如 14:35 → "1435" */
    fun toClockLine(now: Calendar): String =
        String.format(
            Locale.US, "#c,%02d%02d",
            now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE)
        )

    /** 便捷重载:用当前系统时间 */
    fun toClockLine(): String = toClockLine(Calendar.getInstance())

    /** 板子回传 "#b,<soc>,<volt>,<cur>" 的解析结果 */
    data class Battery(val socPercent: Int, val voltV: Float, val curA: Float)

    /** 解析 #b 行(电池摘要);非 #b 行或字段非法返回 null */
    fun parseBatteryLine(line: String): Battery? {
        if (!line.startsWith("#b,")) return null
        val parts = line.trim().split(",")
        if (parts.size < 4) return null
        val soc = parts[1].toFloatOrNull()?.toInt() ?: return null
        val volt = parts[2].toFloatOrNull() ?: return null
        val cur = parts[3].toFloatOrNull() ?: return null
        return Battery(soc.coerceIn(0, 100), volt, cur)
    }
}

/** 两路导航数据源(自建导航 SDK / 通知监听)的统一轻量载体(顶层类, 避免
 * companion 嵌套在不同编译单元间的解析问题)。HudService 节拍只认这个形状。 */
data class NavInfoLite(val turn: HudProtocol.TurnDir?, val distM: Int?)
