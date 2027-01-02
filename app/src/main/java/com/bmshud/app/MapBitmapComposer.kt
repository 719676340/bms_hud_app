package com.bmshud.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * MapBitmapComposer —— v0.8 底图缩略图合成器(T5-B)。
 *
 * 降级链(顺序按工单定稿, 任一级失败静默降级并 Log.i 记原因与耗时):
 *   ① 高德静态地图 API(Web 服务 Key, 主) —— API 直接画路线, 128px 下载后 2× 盒式降采样;
 *   ② webrd 瓦片(备) —— 以当前位置为中心 64×64 裁剪窗(至多 2×2 片), 1:1 采样;
 *   ③ 纯折线(兜底) —— 直接调既有 [MinimapEncoder.encode](不改其公开函数)。
 *
 * 线程契约: [composeAsync] 在调用线程(主线程/tick)立即返回; 网络与解码全部在
 * 单线程后台池执行; 结果经 main handler 回调 —— 永不阻塞导航数据路径(#v/#n/#d/#p)。
 * 单飞(inFlight): 上一张未完成时跳过本轮。总耗时上限 4s: 每个请求的
 * connect/read 超时 = min(2s, 距总 deadline 剩余), 预算耗尽立即放弃并降级。
 *
 * 缩放与瓦片数学(按【二次返工】改 1:1 采样 + 1000m 视野):
 *   依据: 2km 视野(源 8.8m/px)下 4×4 降采样把 1~3px 宽的道路压没 —— 降采样本身
 *   就是可读性杀手。高德瓦片 z13~14 时主干道路按制图线宽画 3~6px 粗线,
 *   1:1 逐像素取样才能保留路网形状。
 *   目标: 输出 64px 覆盖 TARGET_M=1000m(源窗 = 输出窗 = 64×64, 1:1, 源 m/px
 *   = TARGET_M/64 = 15.625, 理论输出同 15.625 m/px);
 *   瓦片: z = clamp(round(log2(156543.03392·cos(lat)/(TARGET_M/64))), 12, 15),
 *     以 cur 为中心从瓦片拼图上直接抠 64×64(至多 2×2 片), 逐像素道路判定;
 *   ── 演算两组(评审复核用) ──
 *   深圳 lat=22.5°: cos=0.9238795 → 156543.03392×0.9238795 = 144626.9
 *     ÷15.625 = 9256.1 → log2 = 13 + log2(9256.1/8192) = 13.18 → round = 13
 *     → z13 源 17.654 m/px, 64px 裁剪覆盖 1129.9m ≈ 1km ✓
 *   北纬30° lat=30°: cos=0.866025 → 156543.03392×0.866025 = 135567.7
 *     ÷15.625 = 8676.3 → log2 = 13.08 → round = 13 → 64px 覆盖 1059.1m
 *   (整数 zoom 量化导致实际视野在 1000m 附近小幅浮动, 属固有误差)
 *   静态图: 要把同样 1000m 装进 128px → m/px 减半 → zoom = z + 1、size 128×128,
 *     解码后 2× 盒式降采样回 64px(2×2 取均值; 道路 3~6px 制图线保留为 1.5~3px),
 *     输出米/像素与瓦片级完全一致(取代上一版 z−1 规则);
 *   世界像素(slippy): px=(lon+180)/360·256·2^z; py=(1−ln(tan(φ)+sec(φ))/π)/2·256·2^z;
 *   高层级个别瓦片缺失: 逐片失败已记日志并跳过, 剩余片拼图仍有效(全部缺失才降级);
 *   路线投影: cur 锚定 + 该级实际米/像素的同一仿射(与路网严格对齐);
 *   [TARGET_M] 保持在常量区可调(改 1000 → 其它视野, 其余推导全部随动)。
 *
 * 单色化(二次返工起改逐像素判定):
 *   L = 0.299R + 0.587G + 0.114B; 道路 ⇔ L ≥ 190 且 (max(R,G,B)−min(R,G,B)) ≤ 24
 *   (1:1 采样下每个输出像素就是一个源像素, 不再 s×s 块占比聚合;
 *    静态图级先 128→64 2× 盒均值再逐像素判定)
 *   roadMask 总占比 <2% 或 >70% → 判定失效 → 降级下一级(安全网: 防整图浅色误判)
 *   底图点阵: out(x,y) = roadMask 且 x 偶且 y 偶
 *   (25% 点阵; 原 50% 棋盘在密集城区抖成白噪声淹没路线, 减半墨量弱化底图)
 *
 * 叠加要素(C 节): 绘制层次自底向上为
 *   ① 底图 25% 点阵 → ② 路线 4×4 黑走廊(清掉底图, 黑描边) → ③ 路线 2×2 白芯
 *   → ④ 位置点 6×6 清空(分离圈) → ⑤ 位置点 4×4 实心白。
 *   黑描边白芯 = 折线先整条画 4×4 清走廊、再整条画 2×2 置亮, 任何底图密度下
 *   路线都是第一视觉。投影与 MinimapEncoder 同一仿射公式形状(线性经纬差 +
 *   y 翻转 + round + clamp), 但【锚定当前位置视野而非路线包围盒】, 比例取该级
 *   底图的实际米/像素 —— 路线与路网严格对齐。
 * [projectCur] 对外暴露同源投影(校正单裁决 2): 合成位图生效期间, 逐秒 #p
 * 用它投影, 消除 #p 与位图的坐标基准跳变(随 TARGET_M 常量自动适应)。
 *
 * 静态图 URL(≤8KB 控制): paths=5,0x0000FF,1:{polyline}(weight=5/高对比深蓝/
 * 不透明, 无填充); 抽稀 = 每第 N 点取一 + 首尾必含, N = ceil(点数/380) 起步,
 * 构造后实测长度仍超 8192 则 N+1 重建(见 [buildStaticUrl] 注释)。
 */
object MapBitmapComposer {

    private const val TAG = "MapComposer"

    // ---- 视野与缩放(二次返工: 1:1 采样 + 1000m 视野, 演算见类头) ----
    /** 目标视野米数(输出 64px 覆盖此视野; 推导与深圳/北纬30°演算见类头) */
    private const val TARGET_M = 1000.0
    /** 输出位图边长 = HudProtocol.MAP_W(64); 1:1 采样下源窗 = 输出窗 */
    private const val OUT_PX = 64
    /** 静态图 128px → 64px 的 2× 盒式降采样因子(zoom=z+1 时输出与瓦片级 1:1 一致) */
    private const val S_STATIC = 2
    /** 源米/像素 = TARGET_M/OUT_PX = 1000/64 = 15.625(1:1 采样, 源窗=输出窗;
     *  整数 zoom 取整导致实际值小幅浮动, 演算见类头) */
    private const val M_PER_PX_SRC = TARGET_M / OUT_PX
    /** 赤道处 z=0 每像素米数(256px 瓦片, slippy 标准常数) */
    private const val EARTH_M_PER_PX_Z0 = 156543.03392
    /** 1000m 视野落在中层级(深圳/北纬30° 演算均 z=13; 钳 12..15 留纬度/取整裕量,
     *  webrd style=7 支持到 17) */
    private const val Z_MIN = 12
    private const val Z_MAX = 15
    /** 纬差 1° 近似米数(仿射投影用, 与高德骑行场景精度匹配) */
    private const val M_PER_DEG_LAT = 111320.0
    /** 单片瓦片边长 256 */
    private const val TILE_PX = 256

    // ---- 超时与预算 ----
    /** 单次合成总预算(工单: 总耗时上限 4s) */
    private const val TOTAL_BUDGET_MS = 4000L
    /** 单请求 connect/read 超时各 2s(实际取 min(2s, 剩余总预算)) */
    private const val REQ_TIMEOUT_MS = 2000
    /** 响应字节上限(防御: 静态图/瓦片正常几 KB~几十 KB) */
    private const val MAX_RESP_BYTES = 512 * 1024

    // ---- 单色化阈值(写死; 真机若常见"判定失效"日志在此调参) ----
    private const val ROAD_L_MIN = 190
    private const val ROAD_CHROMA_MAX = 24
    private const val MASK_RATIO_MIN = 0.02
    private const val MASK_RATIO_MAX = 0.70

    // ---- URL ----
    private const val STATIC_URL_BASE = "https://restapi.amap.com/v3/staticmap"
    /** 静态图 URL ≤8KB(路线抽稀控制目标) */
    private const val URL_LIMIT_BYTES = 8 * 1024
    /** 静态图下载边长 128(2× 盒式降采样回 64) */
    private const val STATIC_PX = 128

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newSingleThreadExecutor { r -> Thread(r, "map-compose") }
    private val inFlight = AtomicBoolean(false)

    // ---- 最近一次合成位图的投影上下文(T5 校正单裁决 2) ----
    // finishBits 在位图产出时写入(io 单线程), 纯折线帧置 null; projectCur 在主线程
    // 读(@Volatile 保证可见)。供 HudService 把逐秒 #p 投进当前生效位图, 消除
    // "#p 包围盒投影 vs 位图 cur 锚定投影"的基准跳变。
    @Volatile private var lastAnchor: Pair<Double, Double>? = null   // 该帧锚点(=合成时的 cur)
    @Volatile private var lastMPerPxOut = 0.0                        // 该帧输出米/像素

    /** 合成进行中? (HudService 12s 节拍判定用, 避免对在途合成重复计时) */
    fun isBusy(): Boolean = inFlight.get()

    /**
     * 查询: 把任意经纬度(逐秒 #p 的当前位置)投影进【最近一次合成】的位图坐标 ——
     * 与该帧位图同锚点、同比例(同源投影), 消除 #p 与位图的基准跳变(裁决 2)。
     * @return 位图内像素 (0..63); 返回 null 则调用方跳过该秒 #p:
     *   - 尚无有效上下文(只有纯折线兜底帧 / 刚启动): 纯折线帧位图是包围盒投影,
     *     本函数无从对齐, 由调用方回落 MinimapEncoder.projectInto;
     *   - 目标点投影后落在位图外(位置漂出当前视野, 等下一 12s 节拍重合成)。
     */
    fun projectCur(point: Pair<Double, Double>): Pair<Int, Int>? {
        val anchor = lastAnchor ?: return null
        val mPerPx = lastMPerPxOut
        if (mPerPx <= 0.0) return null
        val pxPerDegLon = M_PER_DEG_LAT * cos(Math.toRadians(anchor.first)) / mPerPx
        val pxPerDegLat = M_PER_DEG_LAT / mPerPx
        val xf = OUT_PX / 2.0 + (point.second - anchor.second) * pxPerDegLon
        val yf = OUT_PX / 2.0 - (point.first - anchor.first) * pxPerDegLat
        // 越界(取整前判定)返回 null 而非钳边: 位置出视野时不该贴边显示
        if (xf < 0.0 || xf > OUT_PX - 1.0 || yf < 0.0 || yf > OUT_PX - 1.0) return null
        return xf.roundToInt().coerceIn(0, OUT_PX - 1) to yf.roundToInt().coerceIn(0, OUT_PX - 1)
    }

    /**
     * 异步合成底图缩略图(降级链见类头), 结果经 main handler 回调
     * onDone(result, source); 永不阻塞导航数据路径。source 取值:
     * "staticmap" / "tile" / "polyline"。任一级失败静默降级并 Log.i 记原因。
     */
    fun composeAsync(
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        onDone: (MinimapResult, String) -> Unit
    ) {
        // 单飞: 上一张未完成(composeAsync ~ onDone 之间)直接跳过本轮(工单 A)
        if (!inFlight.compareAndSet(false, true)) {
            Log.i(TAG, "[底图] 上一张仍在合成, 跳过本轮")
            return
        }
        val routeSnap = route.toList()   // 快照: NaviController 可能并发发布新路线
        val t0 = System.currentTimeMillis()
        ioPool.execute {
            var out: Pair<MinimapResult, String>? = null
            try {
                // ① 高德静态地图(Web 服务 Key, 主): Key 空串整级跳过(工单接线约定)
                val webKey = BuildConfig.AMAP_WEB_KEY
                if (webKey.isEmpty()) {
                    Log.i(TAG, "[底图] 静态图跳过(AMAP_WEB_KEY 未配置) → 直接瓦片")
                } else {
                    out = tryStaticMap(routeSnap, cur, webKey, t0 + TOTAL_BUDGET_MS)
                }
                // ② webrd 瓦片(备)
                if (out == null) out = tryTiles(routeSnap, cur, t0 + TOTAL_BUDGET_MS)
                // ③ 纯折线(兜底): 调既有 MinimapEncoder(只调用, 不改公开函数)
                if (out == null) {
                    out = Pair(MinimapEncoder.encode(routeSnap, cur), "polyline")
                    Log.i(TAG, "[底图] 纯折线兜底 耗时=${System.currentTimeMillis() - t0}ms")
                }
            } catch (e: Exception) {
                Log.i(TAG, "[底图] 合成异常(${e.javaClass.simpleName}: ${e.message}) → 纯折线兜底")
            }
            if (out == null) out = Pair(MinimapEncoder.encode(routeSnap, cur), "polyline")
            val res = out.first
            val src = out.second
            if (src == "polyline") {
                // 纯折线帧无 cur 锚定投影上下文(包围盒位图): 清掉, projectCur 随之
                // 返回 null, HudService 的 #p 回落 MinimapEncoder.projectInto(裁决 2)
                lastAnchor = null
            }
            Log.i(TAG, "[底图] 合成完成 source=$src 总耗时=${System.currentTimeMillis() - t0}ms")
            mainHandler.post {
                inFlight.set(false)
                onDone(res, src)
            }
        }
    }

    // ==================== ① 高德静态地图(主) ====================

    /**
     * 静态图级。paths 让 API 直接画路线(weight=5/深蓝/不透明, 抽稀控 URL ≤8KB);
     * 响应成功为 PNG(128×128), 失败为 JSON(status!="1"); 解码后 2× 盒式降采样
     * (128→64, 道路 3~6px 制图线保留为 1.5~3px)再逐像素道路判定, 最后叠加自身
     * 投影的黑描边白芯路线与 4×4 位置点。
     * 成功返回 (结果, "staticmap"), 失败返回 null(已记日志)。
     */
    private fun tryStaticMap(
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        webKey: String,
        deadline: Long
    ): Pair<MinimapResult, String>? {
        val t0 = System.currentTimeMillis()
        try {
            // 二次返工: zoom = 基础 z + 1、size 128×128 —— 要把 1000m 装进 128px,
            // m/px 需减半(= EARTH·cos/2^(z+1)), 128px 源窗覆盖 ≈ 瓦片级 z 的 64px
            // 覆盖; 2× 盒式降采样回 64px 后输出米/像素与瓦片级完全一致
            val zStatic = baseZoom(cur.first) + 1
            val url = buildStaticUrl(cur, route, zStatic, webKey)
            if (url == null) {
                logFail("静态图", "路线抽稀后 URL 仍超 8KB", t0)
                return null
            }
            val bytes = fetchBytes(url, deadline)
            if (bytes == null) {
                logFail("静态图", "下载失败/超时", t0)
                return null
            }
            var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp == null) {
                // 高德失败时回 JSON 文本({"status":"0","info":...}), 取字段记日志
                val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8)
                var st = "?"
                var info = "?"
                try {
                    val jo = JSONObject(head)
                    st = jo.optString("status", "?")
                    info = jo.optString("info", "?")
                } catch (_: Exception) {
                }
                logFail("静态图", "解码失败(status=$st info=$info)", t0)
                return null
            }
            if (bmp.width != STATIC_PX || bmp.height != STATIC_PX) {
                // 防御: 返回尺寸与请求不符时缩放到 128×128 再走统一管线
                bmp = Bitmap.createScaledBitmap(bmp, STATIC_PX, STATIC_PX, true)
            }
            // 2× 盒式降采样(128→64, 2×2 取均值)后逐像素道路判定
            val px128 = IntArray(STATIC_PX * STATIC_PX)
            bmp.getPixels(px128, 0, STATIC_PX, 0, 0, STATIC_PX, STATIC_PX)
            val mask = pixelsToRoadMask(boxAverage2x(px128, STATIC_PX))
                ?: run { logFail("静态图", "道路判定失效(占比越界)", t0); return null }
            // 静态图 2× 降采样后实际米/输出像素 = S_STATIC · (EARTH·cos(lat)/2^zStatic),
            // 与瓦片级 1:1 完全一致(zStatic = z+1), 路线投影同比例(与路网对齐)
            val mPerPxOut = S_STATIC * EARTH_M_PER_PX_Z0 *
                cos(Math.toRadians(cur.first)) / 2.0.pow(zStatic)
            Log.i(TAG, "[底图] 静态图 成功: ${bmp.width}x${bmp.height} " +
                "zoom=$zStatic 耗时=${System.currentTimeMillis() - t0}ms")
            return Pair(finishBits(mask, route, cur, mPerPxOut), "staticmap")
        } catch (e: Exception) {
            logFail("静态图", "异常 ${e.javaClass.simpleName}: ${e.message}", t0)
            return null
        }
    }

    /**
     * 静态图 URL 组装 + 路线抽稀(工单 D: 控 URL ≤8KB)。
     *
     * 抽稀算法: 每第 N 点取一, 首尾必含;
     *   N 初值 = ceil(点数 / 380) —— 380 ≈ (8192B 预算 − URL 固定开销约 150B) ÷
     *   每点均值 "120.123456,30.123456;" ≈ 21B(6 位小数);
     *   构造后【实测】URL 字符长度, 仍超限则 N+1 重建(循环), 至多点数轮;
     *   抽到只剩首尾仍超限返回 null(理论不可达, 8KB 容得下首尾两点)。
     */
    private fun buildStaticUrl(
        cur: Pair<Double, Double>,
        route: List<Pair<Double, Double>>,
        zStatic: Int,
        webKey: String
    ): String? {
        var n = ceil(route.size / 380.0).toInt().coerceAtLeast(1)
        while (true) {
            val sb = StringBuilder(1024)
            sb.append(STATIC_URL_BASE)
                .append("?location=")
                .append(String.format(Locale.US, "%.6f,%.6f", cur.second, cur.first)) // lon,lat
                .append("&zoom=").append(zStatic)
                .append("&size=").append(STATIC_PX).append('*').append(STATIC_PX)
                .append("&paths=5,0x0000FF,1:")   // weight=5, 高对比深蓝, alpha=1, 无填充
            var lastPrinted = -1
            var i = 0
            while (i < route.size) {
                appendPt(sb, route[i])
                lastPrinted = i
                i += n
            }
            if (lastPrinted != route.size - 1) appendPt(sb, route[route.size - 1]) // 首尾必含
            sb.append("&key=").append(webKey)
            val url = sb.toString()
            if (url.length <= URL_LIMIT_BYTES) return url
            if (n >= route.size) return null
            n++
        }
    }

    /** 追加一个 "lon,lat" 点(首点前无 ';', 其余以 ';' 串联) */
    private fun appendPt(sb: StringBuilder, p: Pair<Double, Double>) {
        if (sb.isNotEmpty() && sb[sb.length - 1] != ':') sb.append(';')
        sb.append(String.format(Locale.US, "%.6f,%.6f", p.second, p.first)) // lon,lat
    }

    // ==================== ② webrd 瓦片(备) ====================

    /**
     * 瓦片级。以当前位置世界像素为中心直接抠 64×64 裁剪窗(1:1 采样, 至多 2×2 片),
     * 逐片下载(connect/read = min(2s, 剩余总预算), 预算耗尽中断剩余片)拼合后
     * 逐像素道路判定。成功返回 (结果, "tile"), 失败返回 null。
     */
    private fun tryTiles(
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        deadline: Long
    ): Pair<MinimapResult, String>? {
        val t0 = System.currentTimeMillis()
        try {
            val lat = cur.first
            val z = baseZoom(lat)   // 钳 12..15(二次返工公式, 演算见 baseZoom)
            val cpx = lonToPx(cur.second, z)
            val cpy = latToPy(lat, z)
            // 裁剪窗 = 输出窗 64×64(1:1, 不降采样): 高德瓦片 z13~14 主干路是
            // 3~6px 制图线宽, 1:1 逐像素取样才能保留路网形状(二次返工依据)
            val left = cpx.roundToInt() - OUT_PX / 2
            val top = cpy.roundToInt() - OUT_PX / 2
            // 裁剪窗覆盖的瓦片范围: floorDiv 保证负索引也正确(实际中国境内恒正)
            val tx0 = Math.floorDiv(left, TILE_PX)
            val tx1 = Math.floorDiv(left + OUT_PX - 1, TILE_PX)
            val ty0 = Math.floorDiv(top, TILE_PX)
            val ty1 = Math.floorDiv(top + OUT_PX - 1, TILE_PX)
            val agg = Bitmap.createBitmap(OUT_PX, OUT_PX, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(agg)
            var ok = 0
            for (ty in ty0..ty1) {
                if (System.currentTimeMillis() >= deadline) {
                    Log.i(TAG, "[底图] 瓦片: 总预算耗尽, 中断剩余片(已取 $ok 片)")
                    break
                }
                for (tx in tx0..tx1) {
                    val bytes = fetchBytes(tileUrl(tx, ty, z), deadline)
                    if (bytes == null) {
                        Log.i(TAG, "[底图] 瓦片($tx,$ty) 下载失败")
                        continue
                    }
                    val tile = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (tile == null) {
                        Log.i(TAG, "[底图] 瓦片($tx,$ty) 解码失败")
                        continue
                    }
                    canvas.drawBitmap(
                        tile,
                        (tx * TILE_PX - left).toFloat(),
                        (ty * TILE_PX - top).toFloat(),
                        null
                    )
                    ok++
                }
            }
            if (ok == 0) {
                logFail("瓦片", "无一瓦片可用", t0)
                return null
            }
            // 1:1: 拼合图即 64×64 输出窗, 直接逐像素道路判定(无降采样)
            val px = IntArray(OUT_PX * OUT_PX)
            agg.getPixels(px, 0, OUT_PX, 0, 0, OUT_PX, OUT_PX)
            val mask = pixelsToRoadMask(px)
                ?: run { logFail("瓦片", "道路判定失效(占比越界)", t0); return null }
            // 瓦片级 1:1 实际米/输出像素 = EARTH·cos(lat)/2^z
            val mPerPxOut = EARTH_M_PER_PX_Z0 * cos(Math.toRadians(lat)) / 2.0.pow(z)
            Log.i(TAG, "[底图] 瓦片 成功: $ok 片 z=$z 耗时=${System.currentTimeMillis() - t0}ms")
            return Pair(finishBits(mask, route, cur, mPerPxOut), "tile")
        } catch (e: Exception) {
            logFail("瓦片", "异常 ${e.javaClass.simpleName}: ${e.message}", t0)
            return null
        }
    }

    /**
     * 二次返工公式: z = clamp(round(log2(156543.03392·cos(lat)/(TARGET_M/64))), 12, 15)。
     * 与 log2(EARTH·cos(lat)/M_PER_PX_SRC) 严格等价(M_PER_PX_SRC = TARGET_M/64)。
     * 演算: 深圳 lat=22.5° → 144626.9/15.625 = 9256.1 → log2=13.18 → 13
     *       (z13 源 17.654 m/px, 64px 覆盖 1129.9m ≈ 1km);
     *       北纬30° lat=30° → 135567.7/15.625 = 8676.3 → log2=13.08 → 13
     *       (64px 覆盖 1059.1m)。
     */
    private fun baseZoom(latDeg: Double): Int =
        log2(EARTH_M_PER_PX_Z0 * cos(Math.toRadians(latDeg)) / M_PER_PX_SRC)
            .roundToInt().coerceIn(Z_MIN, Z_MAX)

    /** slippy 世界像素 x: (lon+180)/360·256·2^z */
    private fun lonToPx(lon: Double, z: Int): Double =
        (lon + 180.0) / 360.0 * TILE_PX * (1 shl z)

    /** slippy 世界像素 y: (1−ln(tan(φ)+sec(φ))/π)/2·256·2^z(φ 弧度) */
    private fun latToPy(latDeg: Double, z: Int): Double {
        val phi = Math.toRadians(latDeg)
        return (1.0 - ln(tan(phi) + 1.0 / cos(phi)) / Math.PI) / 2.0 * TILE_PX * (1 shl z)
    }

    /** 瓦片 URL: 主机 webrd0{x%4+1} 轮换(工单 A) */
    private fun tileUrl(tx: Int, ty: Int, z: Int): String {
        val host = Math.floorMod(tx, 4) + 1
        return "https://webrd0$host.is.autonavi.com/appmaptile" +
            "?lang=zh_cn&size=1&scale=1&style=7&x=$tx&y=$ty&z=$z"
    }

    // ==================== 公共尾: 掩膜 → 点阵 → 叠加 → 打包 ====================

    /**
     * 道路掩膜 → 25% 点阵 → 叠加路线/位置点 → 打包 [MinimapResult](复用既有类型,
     * bytes 512B + posX/posY/hasPos)。
     * @param mPerPxOut 该级底图的实际米/输出像素(路线投影必须同比例)
     */
    private fun finishBits(
        mask: BooleanArray,
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        mPerPxOut: Double
    ): MinimapResult {
        val img = BooleanArray(OUT_PX * OUT_PX)
        for (y in 0 until OUT_PX) {
            for (x in 0 until OUT_PX) {
                val i = y * OUT_PX + x
                // 底图 = roadMask 且 x 偶且 y 偶: 25% 点阵(真机可读性返工 —— 原 50%
                // 棋盘在密集城区抖成白噪声淹没路线, 减半墨量弱化底图)
                img[i] = mask[i] && (x and 1) == 0 && (y and 1) == 0
            }
        }
        overlayRouteAndPos(img, route, cur, mPerPxOut)
        val pos = project(cur.first, cur.second, cur, mPerPxOut)   // cur=锚点 → (32,32)
        // 记录本帧投影上下文(裁决 2): projectCur 据此把逐秒 #p 投进本帧位图
        lastAnchor = cur
        lastMPerPxOut = mPerPxOut
        return MinimapResult(packBits(img), pos.first, pos.second, true)
    }

    /**
     * 128×128 像素数组 2× 盒式降采样(2×2 取均值) → 64×64 像素数组。
     * 用于静态图级(zoom=z+1, 128px 源窗): 3~6px 道路制图线保留为 1.5~3px。
     */
    private fun boxAverage2x(src: IntArray, w: Int): IntArray {
        val half = w / 2
        val out = IntArray(half * half)
        for (oy in 0 until half) {
            val row0 = (oy * 2) * w
            val row1 = (oy * 2 + 1) * w
            for (ox in 0 until half) {
                val x0 = ox * 2
                val x1 = ox * 2 + 1
                // 逐通道 4 像素均值后重新打包 ARGB(alpha 恒取 0xFF, 底图不透明)
                val c00 = src[row0 + x0]
                val c01 = src[row0 + x1]
                val c10 = src[row1 + x0]
                val c11 = src[row1 + x1]
                val r = ((c00 shr 16 and 0xFF) + (c01 shr 16 and 0xFF) +
                    (c10 shr 16 and 0xFF) + (c11 shr 16 and 0xFF)) / 4
                val g = ((c00 shr 8 and 0xFF) + (c01 shr 8 and 0xFF) +
                    (c10 shr 8 and 0xFF) + (c11 shr 8 and 0xFF)) / 4
                val b = ((c00 and 0xFF) + (c01 and 0xFF) +
                    (c10 and 0xFF) + (c11 and 0xFF)) / 4
                out[oy * half + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * 64×64 输出窗像素数组 → 道路掩膜(逐像素判定, 二次返工起不再块聚合),
     * 判定失效返回 null:
     *   每像素: L = 0.299R+0.587G+0.114B; 道路 ⇔ L≥190 且 (max−min)≤24(浅色路网);
     *   roadMask 总占比 <2% 或 >70% → 判定失效。
     */
    private fun pixelsToRoadMask(px: IntArray): BooleanArray? {
        val out = BooleanArray(OUT_PX * OUT_PX)
        var roadTotal = 0
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            val lum = 0.299 * r + 0.587 * g + 0.114 * b
            if (lum >= ROAD_L_MIN && mx - mn <= ROAD_CHROMA_MAX) {
                out[i] = true
                roadTotal++
            }
        }
        val ratio = roadTotal.toDouble() / (OUT_PX * OUT_PX)
        if (ratio < MASK_RATIO_MIN || ratio > MASK_RATIO_MAX) return null
        return out
    }

    /**
     * 叠加要素(真机可读性返工): 路线 = 黑描边白芯 —— ②整条折线 4×4 黑走廊
     * (清掉底图点阵) + ③整条折线 2×2 白芯(居中偏移 +1,+1, 四周各留 1px 黑边);
     * 两遍分开画而非逐段交替, 否则后段黑走廊会清掉前段白芯。
     * ④⑤ 位置点先 6×6 清空(分离圈)再 4×4 实心白(不变)。
     * 绘制层次: ①底图 25% 点阵 → ②黑走廊 → ③白芯 → ④分离圈 → ⑤位置点。
     */
    private fun overlayRouteAndPos(
        img: BooleanArray,
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        mPerPxOut: Double
    ) {
        if (route.isNotEmpty()) {
            drawRoutePolyline(img, route, cur, mPerPxOut, size = 4, v = false, off = 0)   // ② 黑走廊
            drawRoutePolyline(img, route, cur, mPerPxOut, size = 2, v = true, off = 1)    // ③ 白芯(居中)
        }
        val pc = project(cur.first, cur.second, cur, mPerPxOut)
        fillBox(img, pc.first - 3, pc.second - 3, 6, false)   // ④ 6×6 清空(分离圈)
        fillBox(img, pc.first - 2, pc.second - 2, 4, true)    // ⑤ 4×4 实心位置点
    }

    /**
     * 整条路线折线按 size×size 章内偏移 (off,off) 盖 v 值 —— 黑走廊/白芯两遍共用
     * 同一投影与 Bresenham 像素序, 保证白芯严格落在走廊中轴上。
     */
    private fun drawRoutePolyline(
        img: BooleanArray,
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        mPerPxOut: Double,
        size: Int,
        v: Boolean,
        off: Int
    ) {
        var prev = project(route[0].first, route[0].second, cur, mPerPxOut)
        fillBox(img, prev.first + off, prev.second + off, size, v)
        for (i in 1 until route.size) {
            val p = project(route[i].first, route[i].second, cur, mPerPxOut)
            bresenham(img, prev.first, prev.second, p.first, p.second, size, v, off)
            prev = p
        }
    }

    /**
     * 仿射投影 —— 与 MinimapEncoder 同一公式形状(线性经纬差 + y 翻转 +
     * roundToInt + clamp), 但【锚定当前位置视野而非路线包围盒】(MinimapEncoder
     * 是路线包围盒): 原点 = cur 落在图中心 (32,32), 比例 = 该级底图的
     * 实际米/像素, 保证路线叠加与底图路网对齐。
     */
    private fun project(
        lat: Double,
        lon: Double,
        anchor: Pair<Double, Double>,
        mPerPxOut: Double
    ): Pair<Int, Int> {
        val pxPerDegLon = M_PER_DEG_LAT * cos(Math.toRadians(anchor.first)) / mPerPxOut
        val pxPerDegLat = M_PER_DEG_LAT / mPerPxOut
        val x = (OUT_PX / 2.0 + (lon - anchor.second) * pxPerDegLon)
            .roundToInt().coerceIn(0, OUT_PX - 1)
        val y = (OUT_PX / 2.0 - (lat - anchor.first) * pxPerDegLat)
            .roundToInt().coerceIn(0, OUT_PX - 1)
        return x to y
    }

    /**
     * Bresenham 直线(与 MinimapEncoder 同一经典整数算法), 每步盖 size×size 方块
     * (章内偏移 off,off; 4×4 黑走廊 / 2×2 白芯两遍共用), 越界由 fillBox 裁剪。
     */
    private fun bresenham(
        img: BooleanArray,
        x0: Int, y0: Int, x1: Int, y1: Int,
        size: Int, v: Boolean, off: Int
    ) {
        var x = x0
        var y = y0
        val dx = abs(x1 - x0)
        val dy = abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var err = dx - dy
        while (true) {
            fillBox(img, x + off, y + off, size, v)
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

    /** size×size 方块整体置 v(true=实心 / false=清空), 越界裁剪 */
    private fun fillBox(img: BooleanArray, x0: Int, y0: Int, size: Int, v: Boolean) {
        for (dy in 0 until size) {
            val y = y0 + dy
            if (y < 0 || y >= OUT_PX) continue
            for (dx in 0 until size) {
                val x = x0 + dx
                if (x < 0 || x >= OUT_PX) continue
                img[y * OUT_PX + x] = v
            }
        }
    }

    /** 64×64 布尔阵 → 512B(行序上→下, 每字节 MSB-first)—— 与 MinimapEncoder 同一布局 */
    private fun packBits(img: BooleanArray): ByteArray {
        val bytes = ByteArray(HudProtocol.MAP_BYTES)
        for (y in 0 until OUT_PX) {
            for (x in 0 until OUT_PX) {
                if (img[y * OUT_PX + x]) {
                    val idx = y * (OUT_PX / 8) + (x ushr 3)
                    bytes[idx] = (bytes[idx].toInt() or (0x80 ushr (x and 7))).toByte()
                }
            }
        }
        return bytes
    }

    // ==================== 网络与日志 ====================

    /**
     * HTTP GET 字节下载(仅 io 线程调用)。connect/read 超时 = min(2s, 距总
     * deadline 剩余), 剩余 ≤0 直接放弃 —— 硬性保证整条降级链总耗时 ≤4s。
     * 非 200 / 异常 / 响应超上限返回 null(已记日志)。
     */
    private fun fetchBytes(urlStr: String, deadline: Long): ByteArray? {
        val t0 = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        try {
            val remain = (deadline - t0).toInt()
            if (remain <= 0) {
                logNet(urlStr, "总预算已耗尽, 放弃请求")
                return null
            }
            val c = URL(urlStr).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = "GET"
            c.connectTimeout = REQ_TIMEOUT_MS.coerceAtMost(remain)
            c.readTimeout = REQ_TIMEOUT_MS.coerceAtMost(remain)
            c.connect()
            if (c.responseCode != 200) {
                logNet(urlStr, "HTTP ${c.responseCode}")
                return null
            }
            val input = c.inputStream ?: return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                out.write(buf, 0, r)
                if (out.size() > MAX_RESP_BYTES) {
                    logNet(urlStr, "响应超 512KB, 丢弃")
                    return null
                }
            }
            return out.toByteArray()
        } catch (e: Exception) {
            logNet(urlStr, "${e.javaClass.simpleName}: ${e.message}")
            return null
        } finally {
            conn?.disconnect()
        }
    }

    /** 各级失败统一日志: 原因 + 该级耗时 + 去向(验收: 日志含每级来源与耗时) */
    private fun logFail(level: String, reason: String, t0: Long) {
        Log.i(TAG, "[底图] $level 失败($reason) 耗时=${System.currentTimeMillis() - t0}ms → 降级下一级")
    }

    /** 网络层失败日志(URL 截断防刷屏) */
    private fun logNet(urlStr: String, reason: String) {
        Log.i(TAG, "[底图] 请求失败($reason) url=${urlStr.substring(0, minOf(96, urlStr.length))}…")
    }
}
