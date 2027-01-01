package com.bmshud.app

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * MinimapEncoder —— 骑行路线点列 → 64×64 单色位图(512B) + 当前位置像素坐标。
 * 纯 Kotlin 计算(禁 android.* 依赖, 便于脱离 Android 环境评审/复算),
 * 供 HudService 全量重发与逐秒 #p 共用同一投影。
 *
 * 协议出处: docs/PROTOCOL_V2.md §2(位图内存布局)/§3(分片)。
 * 位图布局: 行序上→下; 每字节 8 像素 MSB-first(字节最高位=该行最左像素);
 *   bytes[y*8 + (x ushr 3)] 的第 (7-(x and 7)) 位 = 源像素 (x,y), 1=亮点。
 *
 * 投影(等比, 包围盒四周留 2px 边距, 路线各点共用同一仿射参数):
 *   scale = 60.0 / max(dLat, dLon)                    // 60 = 64 - 2*2 边距, 大维度跨度→60px
 *   xf = 2.0 + (lon - minLon) * scale                 // x 向右增
 *   yf = 63.0 - (2.0 + (lat - minLat) * scale)        // 图像 y 轴向下 → 北在上
 *   x = xf 四舍五入后 clamp 0..63; y = yf 四舍五入后 clamp 0..63
 *   退化: dLat=dLon=0(单点路线) scale=0 → 一律输出居中 (32,32)
 * 取整规则说明: x/y 均按【整体表达式】四舍五入(roundToInt 恰逢 .5 向 +∞ 取整);
 *   本投影 xf∈[2,62] / yf∈[1,61] 恒在界内且非负, clamp 仅为防御, .5 边界与
 *   "先对 2+(lat-minLat)*scale 取整再相减"的差别不会在这套参数下出现歧义值。
 *
 * ── 4×4 手算样例(4 点开折线, 字节级断言, 供评审复核投影公式) ──
 * 输入 4 点(lat,lon): P0(30.000,120.000) P1(30.004,120.000)
 *                     P2(30.004,120.004) P3(30.000,120.004)
 * 包围盒: minLat=30.000, minLon=120.000, dLat=dLon=0.004 → scale=60.0/0.004=15000.0
 *   P0: x=round(2+0*15000)=2,      y=round(63-(2+0*15000))=61  → (2,61)
 *   P1: x=2,                       y=round(63-(2+0.004*15000))=round(1)=1 → (2,1)
 *   P2: x=round(2+0.004*15000)=62, y=1                          → (62,1)
 *   P3: x=62,                      y=61                         → (62,61)
 * 相邻点连线(P0→P1→P2→P3 三段【开】折线, 不闭合回 P0 —— 路线是 A→B 路径不是环形),
 * 像素坐标 (x,y) → 字节断言(bytes[y*8+(x ushr 3)] 置 0x80>>(x and 7)):
 *   左列 x=2(P0→P1 竖线):  每行 y∈1..61 的 bytes[y*8+0] 置 0x20 位
 *   顶行 y=1(P1→P2 横线):  bytes[8]=0x3F(x=2..7, 含左列端点 (2,1)),
 *                          bytes[9..14]=0xFF(x=8..55 全亮),
 *                          bytes[15]=0xFE(x=56..62, 末位 0x01=x63 不亮)
 *   右列 x=62(P2→P3 竖线): 每行 y∈1..61 的 bytes[y*8+7] 置 0x02 位
 *   底行 y=61 仅两个端点:  bytes[488]=0x20(P0), bytes[495]=0x02(P3),
 *                          bytes[489..494]=0x00(P3→P0 非相邻不连线)
 *   其余字节全 0; 总置位像素 61+61+59=181
 * 附当前位置 cur=(30.002,120.001): x=round(2+0.001*15000)=17,
 *   y=round(63-(2+0.002*15000))=31 → pos=(17,31), hasPos=true。
 *   位置点不置位进位图数据(位图 bytes[250] 仍为 0), 只随 #p,17,31 发送由固件画点;
 *   若按同一置位规则画它, 落点是 bytes[31*8+2]=bytes[250] 的 0x40 位, 供复核。
 * 退化样例: route=[(30.0,120.0)] 单点 → scale=0 → 路线像素画在居中 (32,32):
 *   bytes[32*8+4]=bytes[260]=0x80(32 ushr 3=4, 32 and 7=0); cur 不论值亦投影为 (32,32)
 */
object MinimapEncoder {

    /** 包围盒四周留白(像素) */
    private const val MARGIN_PX = 2

    /** 位图边长(单一事实来源取 HudProtocol.MAP_W=MAP_H=64) */
    private val DIM = HudProtocol.MAP_W

    /** 可用像素跨度 60 = 64 - 2*2 边距 */
    private val SPAN_PX = DIM - 2 * MARGIN_PX

    /** 退化单点路线的居中坐标 32 */
    private val CENTER = DIM / 2

    /** 每行字节数 8 = MAP_W(64) ÷ 8 位/字节 */
    private val BYTES_PER_ROW = HudProtocol.MAP_W / 8

    /**
     * 编码路线 + 当前位置。
     * @param route 路线点列, 元素为 (lat,lon)(T3 RouteOption.points 深拷贝坐标)
     * @param cur   当前位置 (lat,lon), null=导航中无有效坐标(如未在导航)
     * @return 512B 位图与位置点; cur 非空即 hasPos=true(投影 clamp 已保证坐标
     *         恒在 0..63 合法域, 极端偏航点被钳到边缘像素, 随后续定位自动回归)。
     *         route 为空属调用方违约(HudService 已守卫), 此处兜底回全零图+无位置。
     */
    fun encode(route: List<Pair<Double, Double>>, cur: Pair<Double, Double>?): MinimapResult {
        val bytes = ByteArray(HudProtocol.MAP_BYTES)   // 512B, 全零起步
        val t = computeTransform(route)
        if (t == null) {
            return MinimapResult(bytes, 0, 0, false)
        }
        // 先整体投影(同一仿射参数), 再首点 + 相邻点 Bresenham 连线
        val px = IntArray(route.size)
        val py = IntArray(route.size)
        for (i in route.indices) {
            val p = t.project(route[i].first, route[i].second)
            px[i] = p.first
            py[i] = p.second
        }
        plot(bytes, px[0], py[0])
        for (i in 1 until route.size) {
            drawLine(bytes, px[i - 1], py[i - 1], px[i], py[i])
        }
        var posX = 0
        var posY = 0
        var hasPos = false
        if (cur != null) {
            val p = t.project(cur.first, cur.second)
            posX = p.first
            posY = p.second
            hasPos = true
        }
        return MinimapResult(bytes, posX, posY, hasPos)
    }

    /**
     * 把任意经纬度点投影到【该路线】的位图坐标系 —— 与 [encode] 完全同一公式/参数。
     * HudService 逐秒 #p 用它取坐标, 与全量位图编码共享实现, 杜绝两处公式漂移
     * (验收要求: #p 坐标与位图编码必须同一投影)。
     * route 为空时返回居中 (32,32), 与 encode 的退化行为一致。
     */
    fun projectInto(route: List<Pair<Double, Double>>, point: Pair<Double, Double>): Pair<Int, Int> {
        val t = computeTransform(route) ?: return CENTER to CENTER
        return t.project(point.first, point.second)
    }

    /**
     * 路线包围盒 + 等比缩放参数(encode/projectInto 共用, 单一公式来源)。
     * 空路线返回 null。
     */
    private fun computeTransform(route: List<Pair<Double, Double>>): Transform? {
        if (route.isEmpty()) return null
        var minLat = route[0].first
        var maxLat = route[0].first
        var minLon = route[0].second
        var maxLon = route[0].second
        for ((lat, lon) in route) {
            if (lat < minLat) minLat = lat
            if (lat > maxLat) maxLat = lat
            if (lon < minLon) minLon = lon
            if (lon > maxLon) maxLon = lon
        }
        val dLat = maxLat - minLat
        val dLon = maxLon - minLon
        // 等比缩放: 大维度跨度 → SPAN_PX(60)px; 两个跨度都为 0(单点)时 scale=0,
        // project() 对一切输入输出居中 (32,32)(工单规定)
        val scale = if (dLat <= 0.0 && dLon <= 0.0) 0.0 else SPAN_PX / maxOf(dLat, dLon)
        return Transform(minLat, minLon, scale)
    }

    /** 投影参数(包围盒 + 缩放), 持参投影避免每点重算包围盒 */
    private class Transform(
        val minLat: Double,
        val minLon: Double,
        val scale: Double
    ) {
        /** 经纬度 → 位图像素 (x,y), 公式见类头; scale=0(单点路线)一律居中 */
        fun project(lat: Double, lon: Double): Pair<Int, Int> {
            if (scale <= 0.0) return CENTER to CENTER
            val x = (MARGIN_PX + (lon - minLon) * scale).roundToInt().coerceIn(0, DIM - 1)
            val y = ((DIM - 1) - (MARGIN_PX + (lat - minLat) * scale)).roundToInt().coerceIn(0, DIM - 1)
            return x to y
        }
    }

    /** Bresenham 直线: 相邻路线投影点间补像素, 避免大跨度点对在位图上断线 */
    private fun drawLine(bytes: ByteArray, x0: Int, y0: Int, x1: Int, y1: Int) {
        if (x0 == x1 && y0 == y1) return   // 同像素跳过(端点已由首点/上一段画出)
        var x = x0
        var y = y0
        val dx = abs(x1 - x0)
        val dy = abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var err = dx - dy
        while (true) {
            plot(bytes, x, y)
            if (x == x1 && y == y1) break
            val e2 = err shl 1
            if (e2 > -dy) {
                err -= dy
                x += sx
            }
            if (e2 < dx) {
                err += dx
                y += sy
            }
        }
    }

    /**
     * 置一个像素: bytes[y*8 + (x ushr 3)] 的第 (7-(x and 7)) 位(MSB-first, 1=亮点)。
     * 8 = 每行字节数(64 像素/行 ÷ 8); x/y 须已在 0..63(调用方: 投影 clamp 与
     * Bresenham 端点内插保证), 此处不再钳位。
     */
    private fun plot(bytes: ByteArray, x: Int, y: Int) {
        val idx = y * BYTES_PER_ROW + (x ushr 3)
        bytes[idx] = (bytes[idx].toInt() or (0x80 ushr (x and 7))).toByte()
    }
}

/**
 * 编码结果(顶层类, 沿 NavInfoLite 先例避免跨编译单元嵌套解析问题):
 * bytes 每次 encode 新建 512B 数组, 无共享, 调用方可直接分片发送。
 */
data class MinimapResult(
    val bytes: ByteArray,   // 512B 位图, 布局见 MinimapEncoder 类头
    val posX: Int,          // 当前位置像素 x(0~63)
    val posY: Int,          // 当前位置像素 y(0~63)
    val hasPos: Boolean     // false=无有效当前位置, 调用方跳过 #p
)
