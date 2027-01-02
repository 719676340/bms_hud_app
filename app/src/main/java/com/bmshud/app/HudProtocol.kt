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

    // ==================== v2 地图指令组装(docs/PROTOCOL_V2.md §1) ====================
    // 纯追加, 上方 v1 组装函数与节流参数零改动。key 大小写敏感:
    // #G/#R/#D 大写, #g/#p/#e 小写; hex 小写(固件兼容大小写)。
    // 发送端仍由 NusBleClient.sendLine 统一追加 '\n', 这里只拼"不带换行符"的行。

    /** 位图宽(像素), 本版固定 64 */
    const val MAP_W = 64

    /** 位图高(像素), 本版固定 64 */
    const val MAP_H = 64

    /** 位图总字节数 64*64/8 = 512 */
    const val MAP_BYTES = 512

    /**
     * #G,<w>,<h>:缩略图头,宣告 w×h 单色位图即将发送。
     * 本版固定 64×64,其他尺寸固件整行忽略(w/h 为未来扩展预留)。
     */
    fun toMapHeaderLine(w: Int, h: Int) = "#G,$w,$h"

    /**
     * #g,<hex>:位图数据行,一片数据 hex 编码(小写)。
     * 行长断言:片 ≤27B → 行 = "#g,"(3B) + 54 hex = 57B,恰满足固件
     * RX 单行 ≤57B 的铁律(PROTOCOL_V2 §3)。
     */
    fun toMapChunkLine(chunk: ByteArray) = "#g," + chunk.joinToString("") { "%02x".format(it) }

    /** #p,<x>,<y>:当前位置点(位图坐标系 0~63),仅在位图有效时有意义 */
    fun toPosLine(x: Int, y: Int) = "#p,$x,$y"

    /** #R:清除缩略图与位置点。全指令集唯一【无值】指令,不能带逗号(PROTOCOL_V2 §1.2) */
    fun toMapClearLine() = "#R"

    /**
     * #D,<km>:剩余总里程,km 恰 1 位小数(Locale.US 保证小数点是 '.'),
     * 封顶 999.9,越界不判非法沿 #v 风格(PROTOCOL_V2 §7)。
     */
    fun toRemainKmLine(km: Float) = String.format(Locale.US, "#D,%.1f", km.coerceIn(0f, 999.9f))

    /** #e,<min>:剩余时间整数分钟,封顶 9999 */
    fun toRemainMinLine(min: Int) = "#e,${min.coerceIn(0, 9999)}"

    /**
     * 分片大小(字节/片): min(27, (mtu-7)/2), 下限钳到 8。
     * 推导(PROTOCOL_V2 §3):
     *   - 单条 #g 行 ≤57B → 每片 ≤27B(54 hex);
     *   - 单次 write 空中载荷 = "#g,"(3) + 2*chunk hex + "\n"(1) = 4+2*chunk ≤ MTU-3
     *     ⇔ chunk ≤ (mtu-7)/2 —— 与公式严格一致,任意 mtu≥23 都不越 ATT 写上限;
     *   - mtu=23 → (23-7)/2=8 → 空中载荷 4+16=20B,恰安全 → 512/8=64 片;
     *   - mtu=185 → min(27, 89)=27 → 空中载荷 58B ≤ 182 → 512/27=19 片(18×27+1×26)。
     *   - 下限 8 仅为防御(mtu<23 时载荷约束已不可能满足,但行 ≤57B 保固件解析器
     *     不溢出;BLE ATT_MTU 下限即 23,该分支实际不可达)。
     */
    fun mapChunkSize(mtu: Int): Int = minOf(27, (mtu - 7) / 2).coerceAtLeast(8)

    // ==================== v3 彩色位图指令(docs/PROTOCOL_V3.md §V3-1/V3-2) ====================
    // 纯追加, 上方 v1/v2 函数与常量零改动。key 大小写敏感: #C 大写、#c 小写
    // (与 #G/#g 的成对约定一致); hex 小写(固件兼容大小写)。
    // 发送端仍由 NusBleClient.sendLine 统一追加 '\n', 这里只拼"不带换行符"的行。

    /** 彩色位图总字节数: 64×64 ÷ 2(4bit/像素) = 2048, 即 4096 个 hex 字符 */
    const val COLOR_MAP_BYTES = 2048

    /** 调色板版本(契约 V3-2 两端固化 pal=1; 改任何表项 → 两端同批升版) */
    const val PALETTE_VER = 1

    /**
     * #C,<w>,<h>,<pal>:彩色位图头,宣告 w×h 4bit 索引位图与调色板版本。
     * 本版固件只接受 w==64 && h==64 && pal==1,其余整行忽略(V3-1 与 v2 同款防御)。
     */
    fun toColorHeaderLine(w: Int, h: Int, pal: Int) = "#C,$w,$h,$pal"

    /**
     * #c,<hex>:彩色数据行,4bit/像素索引 hex 编码(小写),按 #C 之后顺序流式拼接。
     * 半字节序(V3-1 写死):每字节高半字节 = 行内较左像素,低半字节 = 右侧像素;
     * 行序上→下。像素索引 → 颜色查固件端固化调色板(V3-2),线上只传索引。
     * 行长断言:片 ≤27B → 行 = "#c,"(3B) + 54 hex = 57B,恰满足固件单行 ≤57B 铁律;
     * 分片大小复用 [mapChunkSize](#c 与 #g 前缀同 3B、57B 上限与空中载荷公式完全一致)。
     */
    fun toColorChunkLine(chunk: ByteArray) = "#c," + chunk.joinToString("") { "%02x".format(it) }
}

/** 两路导航数据源(自建导航 SDK / 通知监听)的统一轻量载体(顶层类, 避免
 * companion 嵌套在不同编译单元间的解析问题)。HudService 节拍只认这个形状。 */
data class NavInfoLite(val turn: HudProtocol.TurnDir?, val distM: Int?)
