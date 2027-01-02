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
 * MapBitmapComposer —— v0.10 底图缩略图合成器(T9, 协议 v3 16 色索引升级)。
 *
 * 降级链升级为【三级混合】(任一级失败静默降级并 Log.i 记原因与耗时):
 *   ① 高德静态地图 API(Web 服务 Key, 主) —— 128×128 下载 → 2× 盒式均值 → 64×64 RGB
 *      → 最近色量化为 16 色索引 + 道路占比安全网 → 量化后强制 stamping 路线/位置点;
 *   ② webrd 瓦片(备) —— 以当前位置为中心拼合 256×256 裁剪窗(至多 2×2 片) → 4× 盒式
 *      均值 → 64×64 RGB → 同一套量化+叠加;
 *   ③ 纯折线(兜底, 不变) —— 直接调既有 [MinimapEncoder.encode](不改其公开函数),
 *      走 1-bit #G/#g 通道(协议 v2 原样)。
 *
 * 线程契约: [composeAsync] 在调用线程(主线程/tick)立即返回; 网络与解码全部在
 * 单线程后台池执行; 结果经 main handler 回调 —— 永不阻塞导航数据路径(#v/#n/#d/#p)。
 * 单飞(inFlight): 上一张未完成时跳过本轮。总耗时上限 4s: 每个请求的
 * connect/read 超时 = min(2s, 距总 deadline 剩余), 预算耗尽立即放弃并降级。
 *
 * 缩放与瓦片数学(v0.10 彩色管线, 1304px 大窗 + 盒式降采样):
 *   瓦片级: z = clamp(round(log2(156543.03392·cos(lat)/(TARGET_M/64))), 12, 15)
 *     (基础 zoom 推导沿 v0.9.1 公式原样), 以 cur 为中心拼合 256×256 裁剪窗(至多
 *     2×2 片), 4× 盒式均值回 64×64 → 输出米/像素 = 4·(E·cos/2^z);
 *   静态图级: zoom = z − 1、size 128×128, 解码后 2× 盒式均值回 64×64 →
 *     输出米/像素 = 2·(E·cos/2^(z−1)) = 4·(E·cos/2^z) —— 与瓦片级严格一致
 *     (两级输出窗同视野, 路线投影同一比例, 与路网严格对齐);
 *   ── 演算两组(评审复核用, 深圳 lat=22.5°, baseZoom=13) ──
 *     瓦片级: z13 源 17.654 m/px, 256px 窗覆盖 4519.4m, 4× 均值 → 70.616 m/px,
 *       64px 输出覆盖 4519.4m;
 *     静态图级: z12 源 35.308 m/px, 128px 窗覆盖 4519.4m, 2× 均值 → 70.616 m/px
 *       —— 两级窗与比例逐项相等 ✓(视野由 v0.9.1 的 1km 放宽为 4×TARGET_M ≈ 4.5km,
 *       扁平彩色地图以色块辨区域, 宽视野信息量更优; 降采样把 3~6px 制图路压为
 *       1~1.5px, 由调色板"道路白灰/底·纸白"匹配保留路网形状)。
 *   整数 zoom 量化导致实际视野在 4×TARGET_M 附近小幅浮动, 属固有误差;
 *   世界像素(slippy): px=(lon+180)/360·256·2^z; py=(1−ln(tan(φ)+sec(φ))/π)/2·256·2^z;
 *   高层级个别瓦片缺失: 瓦片画布先铺底·纸白(调色板 0), 逐片失败已记日志并跳过,
 *     剩余片拼图仍有效(全部缺失才降级);
 *   路线投影: cur 锚定 + 该级实际米/像素的同一仿射(与路网严格对齐);
 *   [TARGET_M] 保持在常量区可调(改 1000 → 其它基准, zoom 推导随动, 输出视野=4×该值)。
 *
 * 16 色量化(docs/PROTOCOL_V3.md §V3-2, 逐像素最近色匹配, 无重量化算法):
 *   匹配色板 = 固化调色板 v1 全 16 色【剔除语义色 5/7/6/13/14】(防品红/白/黑/亮黄/
 *   橙"抢走"自然色像素), 每像素取 RGB888 欧氏距离(整数平方距离)最近的可匹配色;
 *   道路占比安全网沿 2%/70% 阈值, 判定对象改为"量化结果中索引 0/1/12 之和":
 *   <2%(整图无白系路网, 如纯水面/纯绿地) 或 >70%(白系淹没一切) → 判定失效 →
 *   降级下一级(安全网: 防极端样本花屏)。
 *
 * 叠加要素(v0.10, 量化后【强制 stamping】保证醒目):
 *   ① 路线: Bresenham 2×2 索引 5(品红) —— "品红粗路线";
 *   ② 位置点: 6×6 索引 6(黑描边) 内嵌 4×4 索引 7(白芯) —— "白色箭头+黑描边"。
 *   与参考图扁平彩色底图风格一致(水蓝/绿地绿/建筑灰可辨, 品红路线第一视觉)。
 *   投影与 v0.9.1 同一公式形状(线性经纬差 + y 翻转 + round + clamp), 但【锚定当前
 *   位置视野而非路线包围盒】, 比例取该级底图的实际米/像素。
 * [projectCur] 对外暴露同源投影(校正单裁决 2): 合成位图生效期间, 逐秒 #p
 *   用它投影, 消除 #p 与位图的坐标基准跳变; 彩色帧与 1-bit 帧一样写投影上下文。
 *
 * 打包(V3-1 半字节序, 写死): 每字节【高半字节 = 行内较左像素, 低半字节 = 右侧像素】,
 *   行序上→下; 64×64 → 2048B → 76 条(MTU≥61, chunk=27)或 256 条(MTU23, chunk=8)
 *   "#c" 行, 分片与流量控制由 HudService 按 V3-3 跨拍续发。
 *
 * 静态图 URL(≤8KB 控制): paths=5,0x0000FF,1:{polyline}(weight=5/高对比深蓝/
 * 不透明, 无填充); 抽稀 = 每第 N 点取一 + 首尾必含, N = ceil(点数/380) 起步,
 * 构造后实测长度仍超 8192 则 N+1 重建(见 [buildStaticUrl] 注释)。
 */
object MapBitmapComposer {

    private const val TAG = "MapComposer"

    // ---- 视野与缩放(v0.10: 瓦片 256px 窗 4× / 静态图 128px 窗 2×, 演算见类头) ----
    /** 缩放推导基准视野(zoom 取"64px 1:1 覆盖此视野"的层级; v0.10 输出视野 = 4×此值) */
    private const val TARGET_M = 1000.0
    /** 输出位图边长 = HudProtocol.MAP_W(64) */
    private const val OUT_PX = 64
    /** 静态图 128px → 64px 的 2× 盒式降采样因子(zoom=z−1 时输出与瓦片级 4× 一致) */
    private const val S_STATIC = 2
    /** 瓦片 256px 源窗 → 64px 的 4× 盒式降采样因子(v0.10 瓦片级) */
    private const val S_TILE = 4
    /** 基准源米/像素 = TARGET_M/OUT_PX = 1000/64 = 15.625(仅 zoom 推导用;
     *  整数 zoom 取整导致实际值小幅浮动, 演算见类头) */
    private const val M_PER_PX_SRC = TARGET_M / OUT_PX
    /** 赤道处 z=0 每像素米数(256px 瓦片, slippy 标准常数) */
    private const val EARTH_M_PER_PX_Z0 = 156543.03392
    /** 基准视野落在中层级(深圳/北纬30° 演算均 z=13; 钳 12..15 留纬度/取整裕量,
     *  webrd style=7 支持到 17; 静态图级再取 z−1, 下界 11 仍在高德静态图支持域) */
    private const val Z_MIN = 12
    private const val Z_MAX = 15
    /** 纬差 1° 近似米数(仿射投影用, 与高德骑行场景精度匹配) */
    private const val M_PER_DEG_LAT = 111320.0
    /** 单片瓦片边长 256(v0.10 瓦片级裁剪窗边长与此一致, 至多 2×2 片) */
    private const val TILE_PX = 256

    // ---- 超时与预算 ----
    /** 单次合成总预算(工单: 总耗时上限 4s) */
    private const val TOTAL_BUDGET_MS = 4000L
    /** 单请求 connect/read 超时各 2s(实际取 min(2s, 剩余总预算)) */
    private const val REQ_TIMEOUT_MS = 2000
    /** 响应字节上限(防御: 静态图/瓦片正常几 KB~几十 KB) */
    private const val MAX_RESP_BYTES = 512 * 1024

    // ---- 量化安全网阈值(沿 v0.9.1 道路占比 2%/70%, 判定对象改为量化索引 0/1/12 之和;
    //      真机若常见"安全网失效"日志在此调参) ----
    private const val MASK_RATIO_MIN = 0.02
    private const val MASK_RATIO_MAX = 0.70

    // ---- 16 色固化调色板 v1(docs/PROTOCOL_V3.md §V3-2, RGB888 列; 固件端按
    //      rgb565=(R>>3)<<11|(G>>2)<<5|(B>>3) 固化, App 只用 RGB888 做匹配) ----
    private val PALETTE_RGB888 = intArrayOf(
        0xF0F0EA,   //  0 底·纸白 (240,240,234)
        0xE0E0DC,   //  1 道路白灰 (224,224,220)
        0xA5D7FF,   //  2 水系蓝 (165,215,255)
        0xB4E6A8,   //  3 绿地绿 (180,230,168)
        0xD0C8BE,   //  4 建筑灰 (208,200,190)
        0xEC008C,   //  5 品红路线 (236,0,140)   —— 语义色, 仅叠加
        0x000000,   //  6 黑描边 (0,0,0)          —— 语义色, 仅叠加
        0xFFFFFF,   //  7 位置箭头白 (255,255,255) —— 语义色, 仅叠加
        0xB4B4B4,   //  8 铁路灰 (180,180,180)
        0x8CC878,   //  9 林地深绿 (140,200,120)
        0x78AADC,   // 10 深水 (120,170,220)
        0xE0D8C8,   // 11 浅建筑 (224,216,200)
        0xCCCCCC,   // 12 道路描边灰 (204,204,204)
        0xFFDC78,   // 13 主路黄 (255,220,120)    —— 语义色, 仅叠加
        0xFF963C,   // 14 橙警示 (255,150,60)     —— 语义色, 仅叠加
        0x404040    // 15 深灰 (64,64,64)
    )

    /** 底图最近色匹配【可参与】的调色板索引 = 全 16 色剔除语义色 5/6/7/13/14(契约
     *  V3-2: 语义色只由叠加步骤显式 stamping, 不参与匹配, 防抢走自然色像素) */
    private val BASE_MATCH_INDICES = intArrayOf(0, 1, 2, 3, 4, 8, 9, 10, 11, 12, 15)

    /** 语义色索引: 品红路线(叠加) */
    private const val IDX_ROUTE = 5
    /** 语义色索引: 黑描边(位置点分离圈) */
    private const val IDX_POS_RING = 6
    /** 语义色索引: 位置白芯 */
    private const val IDX_POS_CORE = 7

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
    // finishColor 在位图产出时写入(io 单线程), 纯折线帧置 null; projectCur 在主线程
    // 读(@Volatile 保证可见)。供 HudService 把逐秒 #p 投进当前生效位图, 消除
    // "#p 包围盒投影 vs 位图 cur 锚定投影"的基准跳变。彩色帧与 1-bit 合成帧同待遇。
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
     * "staticmap" / "tile"(彩色, result.color 非空) | "polyline"(1-bit, result.mono 非空)。
     * 任一级失败静默降级并 Log.i 记原因。
     */
    fun composeAsync(
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        onDone: (MapComposeResult, String) -> Unit
    ) {
        // 单飞: 上一张未完成(composeAsync ~ onDone 之间)直接跳过本轮(工单 A)
        if (!inFlight.compareAndSet(false, true)) {
            Log.i(TAG, "[底图] 上一张仍在合成, 跳过本轮")
            return
        }
        val routeSnap = route.toList()   // 快照: NaviController 可能并发发布新路线
        val t0 = System.currentTimeMillis()
        ioPool.execute {
            var out: Pair<MapComposeResult, String>? = null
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
                // ③ 纯折线(兜底, 不变): 调既有 MinimapEncoder(只调用, 不改公开函数),
                //    1-bit #G/#g 通道(协议 v2 原样)
                if (out == null) {
                    out = Pair(MapComposeResult(null, MinimapEncoder.encode(routeSnap, cur)), "polyline")
                    Log.i(TAG, "[底图] 纯折线兜底 耗时=${System.currentTimeMillis() - t0}ms")
                }
            } catch (e: Exception) {
                Log.i(TAG, "[底图] 合成异常(${e.javaClass.simpleName}: ${e.message}) → 纯折线兜底")
            }
            if (out == null) {
                out = Pair(MapComposeResult(null, MinimapEncoder.encode(routeSnap, cur)), "polyline")
            }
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

    // ==================== ① 高德静态地图(主, 彩色) ====================

    /**
     * 静态图级(v0.10 彩色)。paths 让 API 直接画路线(weight=5/深蓝/不透明, 抽稀控
     * URL ≤8KB); 响应成功为 PNG(128×128), 失败为 JSON(status!="1")。zoom = 基础
     * z − 1(128px 源窗覆盖 ≈ 瓦片级 256px 窗, 演算见类头), 解码后 2× 盒式均值回
     * 64×64 RGB → 最近色量化(含安全网) → 强制 stamping 路线/位置点 → 2048B 打包。
     * 成功返回 (彩色结果, "staticmap"), 失败返回 null(已记日志)。
     */
    private fun tryStaticMap(
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        webKey: String,
        deadline: Long
    ): Pair<MapComposeResult, String>? {
        val t0 = System.currentTimeMillis()
        try {
            // v0.10 彩色管线: zoom = 基础 z − 1 —— 静态图 128px 源窗经 2× 盒式均值后,
            // 输出米/像素 = 2·(E·cos/2^(z−1)) = 4·(E·cos/2^z), 与瓦片级 256px 窗 4×
            // 严格一致(两级同视野同比例, 路线投影共用)
            val zStatic = baseZoom(cur.first) - 1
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
            // 2× 盒式均值(128→64) → 最近色量化(含安全网, 失效则降级下一级)
            val px128 = IntArray(STATIC_PX * STATIC_PX)
            bmp.getPixels(px128, 0, STATIC_PX, 0, 0, STATIC_PX, STATIC_PX)
            val idx = quantizeToIndices(boxAverage2x(px128, STATIC_PX))
                ?: run { logFail("静态图", "量化安全网失效(白系占比越界)", t0); return null }
            // 静态图 2× 均值后实际米/输出像素 = S_STATIC · (E·cos/2^zStatic)
            // = 4·(E·cos/2^z), 与瓦片级完全一致(zStatic = z−1), 路线投影同比例
            val mPerPxOut = S_STATIC * EARTH_M_PER_PX_Z0 *
                cos(Math.toRadians(cur.first)) / 2.0.pow(zStatic)
            Log.i(TAG, "[底图] 静态图 成功: ${bmp.width}x${bmp.height} " +
                "zoom=$zStatic 耗时=${System.currentTimeMillis() - t0}ms")
            return Pair(MapComposeResult(finishColor(idx, route, cur, mPerPxOut), null), "staticmap")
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

    // ==================== ② webrd 瓦片(备, 彩色) ====================

    /**
     * 瓦片级(v0.10 彩色)。以当前位置世界像素为中心直接拼合 256×256 裁剪窗
     * (至多 2×2 片), 逐片下载(connect/read = min(2s, 剩余总预算), 预算耗尽中断
     * 剩余片)拼合后 4× 盒式均值回 64×64 → 同一套量化+叠加。画布先铺底·纸白
     * (调色板 0): 个别瓦片缺失时缺区呈纸白而非透明黑, 量化仍得自然色块。
     * 成功返回 (彩色结果, "tile"), 失败返回 null。
     */
    private fun tryTiles(
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        deadline: Long
    ): Pair<MapComposeResult, String>? {
        val t0 = System.currentTimeMillis()
        try {
            val lat = cur.first
            val z = baseZoom(lat)   // 钳 12..15(基础 zoom 推导沿 v0.9.1 公式, 演算见 baseZoom)
            val cpx = lonToPx(cur.second, z)
            val cpy = latToPy(lat, z)
            // 裁剪窗 = 256×256(v0.10: 大窗 + 4× 降采样, 至多 2×2 片, 演算见类头)
            val left = cpx.roundToInt() - TILE_PX / 2
            val top = cpy.roundToInt() - TILE_PX / 2
            // 裁剪窗覆盖的瓦片范围: floorDiv 保证负索引也正确(实际中国境内恒正)
            val tx0 = Math.floorDiv(left, TILE_PX)
            val tx1 = Math.floorDiv(left + TILE_PX - 1, TILE_PX)
            val ty0 = Math.floorDiv(top, TILE_PX)
            val ty1 = Math.floorDiv(top + TILE_PX - 1, TILE_PX)
            val agg = Bitmap.createBitmap(TILE_PX, TILE_PX, Bitmap.Config.ARGB_8888)
            // 缺片兜底: 未覆盖区铺"底·纸白"(量化后即纸白色块, 与扁平地图风格一致)
            agg.eraseColor(0xFFF0F0EA.toInt())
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
            // 4× 盒式均值(256→64) → 与静态图级同一套量化+叠加
            val px256 = IntArray(TILE_PX * TILE_PX)
            agg.getPixels(px256, 0, TILE_PX, 0, 0, TILE_PX, TILE_PX)
            val idx = quantizeToIndices(boxAverage4x(px256, TILE_PX))
                ?: run { logFail("瓦片", "量化安全网失效(白系占比越界)", t0); return null }
            // 瓦片级 4× 均值实际米/输出像素 = S_TILE · (E·cos/2^z)
            val mPerPxOut = S_TILE * EARTH_M_PER_PX_Z0 * cos(Math.toRadians(lat)) / 2.0.pow(z)
            Log.i(TAG, "[底图] 瓦片 成功: $ok 片 z=$z 耗时=${System.currentTimeMillis() - t0}ms")
            return Pair(MapComposeResult(finishColor(idx, route, cur, mPerPxOut), null), "tile")
        } catch (e: Exception) {
            logFail("瓦片", "异常 ${e.javaClass.simpleName}: ${e.message}", t0)
            return null
        }
    }

    /**
     * 基础 zoom 公式(沿 v0.9.1): z = clamp(round(log2(156543.03392·cos(lat)/(TARGET_M/64))), 12, 15)。
     * 演算: 深圳 lat=22.5° → 144626.9/15.625 = 9256.1 → log2=13.18 → 13
     *       (z13 源 17.654 m/px, 256px 窗覆盖 4519.4m, 4× 均值 → 70.616 m/px);
     *       北纬30° lat=30° → 135567.7/15.625 = 8676.3 → log2=13.08 → 13。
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

    // ==================== 公共尾: 量化 → 叠加 → 半字节打包(彩色) ====================

    /**
     * 64×64 RGB 像素数组 → 最近色量化为 16 色索引阵 + 道路占比安全网, 判定失效
     * 返回 null(调用方降级下一级):
     *   每像素: 在 [BASE_MATCH_INDICES](剔除语义色 5/6/7/13/14, 契约 V3-2)内取
     *   RGB888 欧氏距离(整数平方距离, 避免浮点/开方)最近的调色板色, 平局取更低索引;
     *   安全网沿 2%/70% 阈值, 判定对象 = 量化结果中索引 0(纸白)/1(道路白灰)/
     *   12(道路描边灰)之和: <2%(纯水面/纯绿地等无路网样本) 或 >70%(白系淹没一切)
     *   → 判定失效。
     */
    private fun quantizeToIndices(px: IntArray): IntArray? {
        val out = IntArray(OUT_PX * OUT_PX)
        var whiteish = 0
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            var best = 0
            var bestD = Int.MAX_VALUE
            for (k in BASE_MATCH_INDICES) {
                val pc = PALETTE_RGB888[k]
                val dr = r - (pc shr 16 and 0xFF)
                val dg = g - (pc shr 8 and 0xFF)
                val db = b - (pc and 0xFF)
                val d = dr * dr + dg * dg + db * db
                if (d < bestD) {   // 严格小于 → 平局归先出现(更低)索引, 结果确定
                    bestD = d
                    best = k
                }
            }
            out[i] = best
            if (best == 0 || best == 1 || best == 12) whiteish++
        }
        val ratio = whiteish.toDouble() / (OUT_PX * OUT_PX)
        if (ratio < MASK_RATIO_MIN || ratio > MASK_RATIO_MAX) return null
        return out
    }

    /**
     * 量化索引阵 → 强制 stamping 叠加 → 打包 [ColorMapResult]。
     * 叠加(v0.10, 量化后【强制】保证醒目):
     *   ① 路线整条 Bresenham 2×2 索引 5(品红粗路线);
     *   ② 位置点 6×6 索引 6(黑描边圈) 内嵌 4×4 索引 7(白芯)。
     * @param mPerPxOut 该级底图的实际米/输出像素(路线投影必须同比例)
     */
    private fun finishColor(
        idx: IntArray,
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        mPerPxOut: Double
    ): ColorMapResult {
        if (route.isNotEmpty()) {
            drawRoutePolyline(idx, route, cur, mPerPxOut, size = 2, v = IDX_ROUTE, off = 0)
        }
        val pos = project(cur.first, cur.second, cur, mPerPxOut)   // cur=锚点 → (32,32)
        fillBox(idx, pos.first - 3, pos.second - 3, 6, IDX_POS_RING)   // 6×6 黑描边圈
        fillBox(idx, pos.first - 2, pos.second - 2, 4, IDX_POS_CORE)   // 4×4 白芯
        // 记录本帧投影上下文(裁决 2): projectCur 据此把逐秒 #p 投进本帧位图
        lastAnchor = cur
        lastMPerPxOut = mPerPxOut
        return ColorMapResult(packNibbles(idx), pos.first, pos.second)
    }

    /**
     * 128×128 像素数组 2× 盒式降采样(2×2 取均值) → 64×64 像素数组。
     * 用于静态图级(zoom=z−1, 128px 源窗): 3~6px 道路制图线保留为 1.5~3px。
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
     * 256×256 像素数组 4× 盒式降采样(4×4 取均值) → 64×64 像素数组。
     * 用于瓦片级(256px 源窗, v0.10): 与静态图级 2× 同视野同比例(演算见类头)。
     */
    private fun boxAverage4x(src: IntArray, w: Int): IntArray {
        val quarter = w / 4
        val out = IntArray(quarter * quarter)
        for (oy in 0 until quarter) {
            for (ox in 0 until quarter) {
                // 逐通道 16 像素均值后重新打包 ARGB(alpha 恒取 0xFF, 底图不透明)
                var r = 0
                var g = 0
                var b = 0
                for (dy in 0 until 4) {
                    val row = (oy * 4 + dy) * w
                    for (dx in 0 until 4) {
                        val c = src[row + ox * 4 + dx]
                        r += (c shr 16) and 0xFF
                        g += (c shr 8) and 0xFF
                        b += c and 0xFF
                    }
                }
                out[oy * quarter + ox] =
                    (0xFF shl 24) or ((r / 16) shl 16) or ((g / 16) shl 8) or (b / 16)
            }
        }
        return out
    }

    /**
     * 64×64 索引阵 → 2048B(4bit/像素, 行序上→下)。
     * 半字节序(契约 V3-1 写死): 每字节【高半字节 = 行内较左像素, 低半字节 = 右侧像素】。
     * ── 手算样例(评审复核用) ── 设首行前 4 像素索引为 [1,2,3,4]:
     *   bytes[0] = (1 shl 4) or 2 = 0x12
     *   bytes[1] = (3 shl 4) or 4 = 0x34
     *   即固件断言"首字节 0x12 → 像素(0,0)=1、(1,0)=2"(PROTOCOL_V3 V3-7)。
     * 行内恒按 (x 偶, x+1 奇) 配对: bytes[y*32 + (x/2)]。
     */
    private fun packNibbles(idx: IntArray): ByteArray {
        val bytes = ByteArray(HudProtocol.COLOR_MAP_BYTES)
        for (y in 0 until OUT_PX) {
            val rowBase = y * (OUT_PX / 2)
            for (x in 0 until OUT_PX step 2) {
                bytes[rowBase + (x ushr 1)] =
                    ((idx[y * OUT_PX + x] shl 4) or idx[y * OUT_PX + x + 1]).toByte()
            }
        }
        return bytes
    }

    /**
     * 整条路线折线按 size×size 章内偏移 (off,off) 盖调色板索引 v —— 彩色叠加共用
     * 同一投影与 Bresenham 像素序(与 v0.9.1 单色版同形状, 载体由布尔阵改为索引阵)。
     */
    private fun drawRoutePolyline(
        img: IntArray,
        route: List<Pair<Double, Double>>,
        cur: Pair<Double, Double>,
        mPerPxOut: Double,
        size: Int,
        v: Int,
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
     * (章内偏移 off,off), 越界由 fillBox 裁剪。
     */
    private fun bresenham(
        img: IntArray,
        x0: Int, y0: Int, x1: Int, y1: Int,
        size: Int, v: Int, off: Int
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

    /** size×size 方块整体盖调色板索引 v, 越界裁剪 */
    private fun fillBox(img: IntArray, x0: Int, y0: Int, size: Int, v: Int) {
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

/**
 * v0.10 彩色合成结果(顶层类, 沿 MinimapResult/NavInfoLite 先例避免跨编译单元
 * 嵌套解析问题): bytes 每次 [MapBitmapComposer.finishColor] 新建 2048B 数组
 * (4bit/像素索引, 半字节序见 packNibbles 类头), 无共享, 调用方可直接分片发送。
 */
data class ColorMapResult(
    val bytes: ByteArray,   // 2048B 索引位图(64×64, 每字节高半字节=行内较左像素)
    val posX: Int,          // 当前位置像素 x(0~63, 合成锚点帧恒为 (32,32))
    val posY: Int           // 当前位置像素 y(0~63)
)

/**
 * v0.10 合成结果统一载体(composeAsync 回调 result 参数): color 与 mono 恰一非空 ——
 *   color 非空 = 16 色彩色位图(source = "staticmap"/"tile", HudService 走 #C/#c 彩色通路);
 *   mono  非空 = 1-bit 纯折线(source = "polyline", 走既有 #G/#g 通路, MinimapEncoder 产出)。
 */
data class MapComposeResult(
    val color: ColorMapResult?,
    val mono: MinimapResult?
)
