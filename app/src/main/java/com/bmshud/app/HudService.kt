package com.bmshud.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import kotlin.math.abs

/**
 * HudService —— 前台服务,Phase 4 的"发送调度中枢"。
 *
 * 职责:
 * 1. 持有 NusBleClient(扫描/连接/发送)与 GpsSpeedSource(GPS 车速);
 * 2. 读 NotificationListenerImpl.latestNav(通知解析缓存);
 * 3. 1s 节拍 + 节流:速度变化 >1 km/h 才发 #v;转向变化才发 #n;
 *    距离变化才发 #d;行程累计变化 >0.1 km 才发 #t;时钟每逢整分钟发 #c;
 * 4. 板子每 2s 回传 #b 行 → 缓存到 companion,MainActivity 轮询展示;
 * 5. v0.7 地图指令(PROTOCOL_V2 §4,同在 1s tick 内追加,与 v1 分支零交叉):
 *    routePreviewSeq 变化 → 全量 #G+19~64 条 #g+#p 同 tick 连续入队;
 *    导航中位置像素变化才发 #p(≤1 条/秒);导航退出发 #R 一次;
 *    #D/#e 各 10s 节流。
 * 6. v0.8 车速滤波(死区+零速连拍+EMA,单一咽喉点在 tick 内两路汇合处);
 *    底图缩略图由 MapBitmapComposer 异步合成(降级链见其类头, v0.10 起升级为
 *    16 色三级混合, 见 7), 导航中每 12s
 *    且位移 ≥30m 触发, 产出经
 *    pendingResult 标志下一 tick 走既有全量通路入队; 逐秒 #p 的投影基准跟随
 *    最近一次全量位图来源(合成帧走 projectCur 同源投影, 纯折线帧维持
 *    MinimapEncoder.projectInto, 校正单裁决 2)。
 * 7. v0.10 协议 v3 彩色通路(docs/PROTOCOL_V3.md): 合成器产出 16 色索引位图时
 *    改走 #C,64,64,1 → #c 分片(76 条@MTU185 / 256 条@MTU23) → #p;跨拍流量受控
 *    (V3-3: 每拍入队 ≤ 128-队列-4 条, cmapSentBytes 记进度, 同 generation FIFO
 *    保序续发, 完成拍才更新 lastFullMapSource 并内嵌 #p); seq++ 作废在途彩色
 *    分片进度与 pending(彩色/单色一视同仁); 导航退出 #R 复位双通道+清进度。
 *    1-bit 纯折线通路(source=polyline)零改动, 仍单拍连续入队(V3-5 冲突修订 1)。
 */
class HudService : Service() {

    companion object {
        private const val TAG = "HudService"
        private const val CHANNEL_ID = "hud_foreground"
        private const val NOTIF_ID = 1

        /** #D/#e 重发节流窗(PROTOCOL_V2 §4: 各 10s 节流, 数据无效不发) */
        private const val REMAIN_RESEND_MS = 10000L

        // ---- v0.8 车速滤波(T5-A, 单一咽喉点在 tick 内两路汇合处) ----
        /** raw ≤1.5 km/h 判 0(室内网络定位抖动带) */
        private const val SPEED_DEAD_ZONE = 1.5f
        /** 1Hz tick 下的 EMA 系数 */
        private const val SPEED_EMA_ALPHA = 0.45f
        /** 连续 3 tick 判 0 → 直接归零(防 EMA 慢衰减拖尾) */
        private const val SPEED_ZERO_SNAP_TICKS = 3

        // ---- v0.8 底图重合成节拍(T5-B/E) ----
        /** 导航中底图重合成节拍: 每 12s(位移门另计), 底图请求 ≤每 12s 一次 */
        private const val MAP_RECOMPOSE_MS = 12000L
        /** 自上次合成锚点移动 ≥30m 才值得重发(静止等灯不刷底图) */
        private const val MAP_RECOMPOSE_MOVE_M = 30f

        // ---- v0.10 彩色位图跨拍发送(协议 v3 V3-3 流量受控) ----
        /** 发送队列容量: 与 NusBleClient 私有 SEND_QUEUE_CAPACITY(=128)同步, 两处必须一起改 */
        private const val SEND_QUEUE_CAPACITY = 128
        /** 每拍跨拍配额预留项(128 - 队列长度 - 4 的"4"): 给 #v/#n/#d/#c(#D/#e)常规
         *  指令留余量, 位图行永不把队列挤满(V3-3: 满丢最旧会毁掉位图流) */
        private const val CMAP_QUEUE_RESERVE = 4

        // ---- MainActivity 轮询展示用的共享状态 ----
        @Volatile var bleStateText: String = "未启动"
        @Volatile var batteryText: String = ""
        @Volatile var gpsText: String = "定位: 未启动"
        @Volatile var isRunning: Boolean = false

        /** 服务实例(运行期间非空), 供 Activity 直接发指令(电池绑定 #m) */
        @Volatile private var instance: HudService? = null

        /** 从 Activity 向板子发一条原始指令行(如 "#m,aa:bb:cc:dd:ee:ff")。
         *  @return false = 服务未启动或 BLE 未连上 */
        fun sendCommand(line: String): Boolean = instance?.ble?.sendLine(line) ?: false
    }

    private val ble = NusBleClient(this)
    private var gps: AmapSpeedSource? = null
    private val handler = Handler(Looper.getMainLooper())

    // ---- 节流状态 ----
    private var lastSpeedSent = Float.NaN
    private var lastSpeedSentMs = 0L
    private var lastTurnSent: HudProtocol.TurnDir? = null
    private var lastDistSent = -1
    private var lastClockMin = -1
    private var gpsKmh = 0f
    private var lastGpsMs = 0L          // 最后一次拿到速度的时刻(停更 5s 判停车)
    private var gpsAccM = 999f          // 最后一次定位精度(米, 显示用)
    // v0.8 滤波状态(T5-A): 导航源(NaviController.latest.speedKmh)与定位源
    // (AmapSpeedSource 回调)两路原始值先汇合进 rawKmh, tick 内统一滤波后写 gpsKmh。
    // 两路源头的原始值本身不修改, 既有 3s 强制刷节流位置在滤波之后(原样保留)。
    private var rawKmh = 0f             // 滤波前原始车速(两路汇合)
    private var spdEma = 0f             // EMA 平滑值(经首帧初始化后写 gpsKmh)
    private var zeroRun = 0             // 死区判 0 的连续 tick 计数

    // ---- v0.7 地图发送状态(v2 指令, 与上方 v1 节流字段互不读写) ----
    private var lastMapSeqSent = 0L     // 最近一次实际全量发出的 routePreviewSeq(未发出不记, 断连后补发)
    private var lastPosSentX = -1       // 最近实际入队的 #p 像素坐标(-1=从未发过)
    private var lastPosSentY = -1
    private var lastRemainSentMs = 0L   // 最近一次 #D/#e 实际入队时刻(10s 节流)
    private var navWasActive = false    // 导航活性边沿检测: active→false 发 #R

    // ---- v0.8 底图合成状态(T5-B/E) ----
    // MapBitmapComposer.composeAsync 在后台线程合成(总预算 4s), 结果经 main
    // handler 回调存入 pendingMapResult; 下一 tick 走上方全量通路入队(seq 未变也发)。
    // pending* 与节拍字段全部只在主线程(handler/tick/回调同线程)读写, 无需锁。
    private var pendingMapResult: MinimapResult? = null   // 非空 = 有待入队的合成位图
    private var pendingMapSource = ""                     // 该位图来源(staticmap/tile, 日志用)
    private var lastFullMapSource = "polyline"            // 最近一次实际全量发出的位图来源(裁决 2:
                                                          //   staticmap/tile → #p 走 projectCur 同源投影;
                                                          //   polyline(含初始)→ #p 走 MinimapEncoder.projectInto)
    private var lastComposeMs = 0L                        // 上次发起合成时刻(12s 节拍)
    private var composeAnchorLat = 0.0                    // 上次合成锚点(位移 ≥30m 门)
    private var composeAnchorLon = 0.0
    private var composeAnchorValid = false                // 首次合成前无锚点 → 视为满足位移门

    // ---- v0.10 彩色位图跨拍发送状态(协议 v3 V3-3, 与上方 v0.8 单拍 pending 并列) ----
    // cmapPending 非空 = 彩色通路活动: 本幅图分拍续发, cmapSentBytes 记已入队数据
    // 字节(0 = 连 #C 头尚未入队); 完成拍内嵌 #p、更新 lastFullMapSource 并清进度。
    // 断连/中断时进度清零 → 下一拍从 #C 起整幅重发(固件断连后旧 RX 态已失效)。
    // cmap* 全部只在主线程(tick/回调同线程)读写, 无需锁。
    private var cmapPending: ColorMapResult? = null
    private var cmapPendingSource = ""                    // 该彩色位图来源(完成拍写 lastFullMapSource)
    private var cmapSentBytes = 0                         // 已入队数据字节(0=未开始)

    /** 1s 节拍:节流判定后经 NusBleClient 发指令。
     *  屏幕只显示 时间/车速/电量/导航 四项(用户需求 v2), 不再发行程 #t。 */
    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()

            // 速度源: 导航激活时用导航 SDK 回调速度(与导航同源, 最准)
            if (NaviController.latest.active) {
                rawKmh = NaviController.latest.speedKmh
                lastGpsMs = now
            }
            // 停更 5s 视为停车(隧道/室内定位丢失时不至于卡在 25km/h)
            if (lastGpsMs != 0L && now - lastGpsMs > 5000L) rawKmh = 0f
            // v0.8 车速滤波管线(T5-A, 单一咽喉点: 两路原始值汇合后、进入节流前):
            //   死区: raw ≤1.5 km/h 判 0(压室内网络定位抖动带);
            //   零速连拍: dz 连续 0 达 3 tick → 直接归零(防 EMA 慢衰减拖尾);
            //   EMA: spdEma += α·(dz − spdEma), α=0.45(1Hz tick 下时间常数约 2s);
            //   首帧初始化: spdEma==0 且 dz>0 → 直接取 dz(起步不从 0 缓爬)。
            //   NaviController/AmapSpeedSource 的原始值不在此修改。
            val dz = if (rawKmh <= SPEED_DEAD_ZONE) 0f else rawKmh
            if (dz == 0f) { zeroRun++ } else zeroRun = 0
            spdEma = if (zeroRun >= SPEED_ZERO_SNAP_TICKS) 0f
                     else spdEma + SPEED_EMA_ALPHA * (dz - spdEma)
            if (spdEma == 0f && dz > 0f) spdEma = dz
            gpsKmh = spdEma
            // 定位状态文本(主界面显示): 速度/精度/是否停更
            gpsText = if (lastGpsMs == 0L) "定位: 等待首次 Fix..."
                      else if (now - lastGpsMs > 5000L) "定位: 停更 ${((now - lastGpsMs) / 1000)}s (已归零)"
                      else "定位: %.1f km/h  精度±%.0fm".format(gpsKmh, gpsAccM)

            // 数据源: 自建导航(高德 SDK, 优先) / 通知监听(备用)。导航激活时用 SDK 数据
            val nav = if (NaviController.latest.active) {
                val st = NaviController.latest
                val dir = HudProtocol.TurnDir.entries.firstOrNull { it.code == st.turnCode }
                if (dir == null) null else NavInfoLite(dir, st.distM)
            } else {
                NotificationListenerImpl.latestNav?.let {
                    NavInfoLite(it.turn, it.distM)
                }
            }

            // 速度:变化 >0.5 km/h 才发, 且至少每 3s 强制刷一次(防小幅波动卡旧值)
            val speedChanged = lastSpeedSent.isNaN() || abs(gpsKmh - lastSpeedSent) > 0.5f
            val speedStale = now - lastSpeedSentMs > 3000L
            if (speedChanged || speedStale) {
                ble.sendLine(HudProtocol.toSpeedLine(gpsKmh))
                lastSpeedSent = gpsKmh
                lastSpeedSentMs = now
            }
            // 转向/距离:有活跃导航且变化才发; 导航通知消失(用户退出导航)则发 N 清屏
            if (nav != null) {
                if (nav.turn != null && nav.turn != lastTurnSent) {
                    ble.sendLine(HudProtocol.toTurnLine(nav.turn))
                    lastTurnSent = nav.turn
                }
                if (nav.distM != null && nav.distM != lastDistSent) {
                    ble.sendLine(HudProtocol.toDistLine(nav.distM))
                    lastDistSent = nav.distM
                }
            } else if (lastTurnSent != null) {
                ble.sendLine(HudProtocol.toTurnLine(HudProtocol.TurnDir.NONE))
                lastTurnSent = null
                lastDistSent = -1
            }
            // 时钟:每分钟一次
            val minuteOfDay = (now / 60000L).toInt()
            if (minuteOfDay != lastClockMin) {
                ble.sendLine(HudProtocol.toClockLine())
                lastClockMin = minuteOfDay
            }

            // ==================== v0.7 地图指令(v2, PROTOCOL_V2 §4) ====================
            // 追加在既有 tick 内, 与上方 #v/#n/#d/#c 分支零交叉:只读 NaviController
            // 与 ble, 节流状态全部用下方 v0.7 独立字段, v1 逻辑一行未动。

            val stNow = NaviController.latest
            var fullMapSentThisTick = false

            // 1) 全量位图: routePreviewSeq 变化(算路成功/卡片切换/偏航重算/停止等,
            //    T3 交接语义: seq++ = "选中路线集已变化, 需全量重发")【或】v0.8 合成器
            //    产出待入队(pendingMapResult 非空, 12s 底图到期), 且 BLE 已 CONNECTED。
            //    1-bit 通道: #G + 全部 #g + #p 必须同一 tick 连续入队(队列容量 128 ≥
            //    MTU23 时 66 条, FIFO 保序 → 固件流式拼接不出乱序), 禁止拆到多个 tick
            //    (v0.10 协议 v3 V3-5 冲突修订 1: 该单拍条款只对 1-bit 通道维持;
            //    彩色通道按 V3-3 流量受控跨拍, 见下方 else-if 分支)。
            val seq = NaviController.routePreviewSeq
            // v0.8 位图来源裁决: seq 变化 = 路线集已变, 在途合成位图(按旧路线合成)作废,
            // 用 MinimapEncoder 即时编码(v0.7 语义); 仅 pending(路线未变, 底图到期)才用合成位图。
            val seqChanged = seq != lastMapSeqSent
            // v0.10 epoch 纪律扩展(V3-3): seq 变化 → 在途彩色分片进度与 pending 一并
            // 作废(与 pendingMapResult 同待遇, 彩色/单色一视同仁)。已入队的半截 #c 流
            // 固件侧永不攒满 2048B(不提交不切换显示通道), 由随后的 1-bit 全量接管。
            if (seqChanged && (cmapPending != null || cmapSentBytes > 0)) {
                Log.i(TAG, "[CMAP] seq 变化, 作废在途彩色位图(已入队 $cmapSentBytes/2048B)")
                cmapPending = null
                cmapSentBytes = 0
            }
            // v0.10: 彩色进度活动期间观测到断连 → 进度清零(重连后从 #C 起整幅重发)。
            // 契约 V3-4 未定义固件断连是否保留 RX 态, 整幅重发对两种固件行为都安全
            // (代价 ≤2KB 重传); 半截流中途续发若固件已回 IDLE 会被整段忽略, 图永不上屏。
            if (cmapSentBytes > 0 && ble.state != NusBleClient.State.CONNECTED) {
                Log.i(TAG, "[CMAP] 断连期间彩色进度清零(原 $cmapSentBytes/2048B), 重连后整幅重发")
                cmapSentBytes = 0
            }
            val hasPending = pendingMapResult != null
            // 注: seq 与 routeOptions 是两次 @Volatile 读, 间隙里若恰好发生新一轮发布,
            // 会出现"新路线配旧 seq"的一次全量发送; 因发布必 seq++, 下个 tick 会按新
            // seq 再发一次 —— 最坏=相邻 1s 重复全量, 固件按序覆盖, 无害, 不加锁。
            if ((seqChanged || hasPending) && ble.state == NusBleClient.State.CONNECTED) {
                val pts = currentSelectedPoints()
                if (pts != null) {
                    val curLat = stNow.curLat
                    val curLon = stNow.curLon
                    val cur = if (curLat != null && curLon != null) Pair(curLat, curLon) else null
                    val r: MinimapResult
                    if (seqChanged) {
                        pendingMapResult = null   // 路线已变, 在途合成位图作废
                        r = MinimapEncoder.encode(pts, cur)
                        lastFullMapSource = "polyline"   // 包围盒位图上板, #p 基准随之切换
                    } else {
                        r = pendingMapResult!!
                        pendingMapResult = null
                        lastFullMapSource = pendingMapSource   // staticmap/tile 位图上板
                        Log.i(TAG, "[MAP] 底图合成位图入队: source=$pendingMapSource")
                    }
                    ble.sendLine(HudProtocol.toMapHeaderLine(HudProtocol.MAP_W, HudProtocol.MAP_H))
                    val chunk = HudProtocol.mapChunkSize(ble.effectiveMtu)
                    var pieces = 0
                    var sentBytes = 0
                    var i = 0
                    while (i < HudProtocol.MAP_BYTES) {
                        val end = minOf(i + chunk, HudProtocol.MAP_BYTES)
                        ble.sendLine(HudProtocol.toMapChunkLine(r.bytes.copyOfRange(i, end)))
                        pieces++
                        sentBytes += end - i
                        i = end
                    }
                    if (r.hasPos) {
                        ble.sendLine(HudProtocol.toPosLine(r.posX, r.posY))
                        lastPosSentX = r.posX
                        lastPosSentY = r.posY
                    } else {
                        lastPosSentX = -1
                        lastPosSentY = -1
                    }
                    lastMapSeqSent = seq   // 只有实际发出才记: 断连期间的 seq 变更在重连后补发
                    fullMapSentThisTick = true
                    // 验收日志: 片数 = ceil(512/chunk)(MTU23→64 片 / 185→19 片), 字节合计 512
                    Log.i(TAG, "[MAP] 全量位图入队: seq=$seq chunk=$chunk B/片 片数=$pieces 位图字节=$sentBytes mtu=${ble.effectiveMtu} pos=${if (r.hasPos) "(${r.posX},${r.posY})" else "无"}")
                }
            } else if (!seqChanged && cmapPending != null &&
                ble.state == NusBleClient.State.CONNECTED
            ) {
                // ==================== v0.10 彩色通路跨拍续发(协议 v3 V3-3 流量受控) ====================
                // 本拍配额 = 队列容量 - 当前队列长度 - 4(预留 #v/#n/#d/#c/#D/#e 常规指令),
                // 位图行永不把队列挤满(满丢最旧会毁掉位图流)。#C 头 → #c 分片 → 完成拍
                // #p 依 FIFO 入队, 同 generation 保序; 固件状态机流式拼接无拍边界概念
                // (V3-3 跨拍条款), 中途拍不抑制逐秒 #p(#p 双通道通用, 接收中途照常解析)。
                val cr = cmapPending!!
                val chunk = HudProtocol.mapChunkSize(ble.effectiveMtu)   // #c 与 #g 同公式(57B 铁律)
                var quota = SEND_QUEUE_CAPACITY - ble.queuedCount() - CMAP_QUEUE_RESERVE
                var aborted = false
                if (cmapSentBytes == 0 && quota > 0) {
                    // 本幅图第一拍先入队 #C 头(固件清接收计数进 RX 态, pos 失效, 屏上旧图不动)
                    if (ble.sendLine(
                            HudProtocol.toColorHeaderLine(
                                HudProtocol.MAP_W, HudProtocol.MAP_H, HudProtocol.PALETTE_VER
                            )
                        )
                    ) {
                        quota--
                    } else {
                        aborted = true
                    }
                }
                while (!aborted && cmapSentBytes < HudProtocol.COLOR_MAP_BYTES && quota > 0) {
                    val end = minOf(cmapSentBytes + chunk, HudProtocol.COLOR_MAP_BYTES)
                    if (ble.sendLine(
                            HudProtocol.toColorChunkLine(cr.bytes.copyOfRange(cmapSentBytes, end))
                        )
                    ) {
                        cmapSentBytes = end
                        quota--
                    } else {
                        // 竞态断连: 队列已被断开清理清空, 半截流作废 —— 进度清零, 下拍
                        // 从 #C 起整幅重发(固件侧断连亦复位, 无脏状态可残留)
                        aborted = true
                    }
                }
                if (!aborted && cmapSentBytes >= HudProtocol.COLOR_MAP_BYTES) {
                    // 完成拍: 内嵌 #p(预留 4 条配额保证放得下), 此刻才切换 #p 投影基准
                    ble.sendLine(HudProtocol.toPosLine(cr.posX, cr.posY))
                    lastPosSentX = cr.posX
                    lastPosSentY = cr.posY
                    lastFullMapSource = cmapPendingSource
                    cmapPending = null
                    cmapSentBytes = 0
                    fullMapSentThisTick = true   // 本拍已内嵌 #p, 抑制逐秒 #p 防重复
                    // 验收: 片数 = ceil(2048/chunk)(MTU185→76 片=75×27+1×23 / MTU23→256 片)
                    Log.i(TAG, "[CMAP] 彩色位图入队完成: source=$cmapPendingSource chunk=$chunk B/片 " +
                        "位图字节=${HudProtocol.COLOR_MAP_BYTES} mtu=${ble.effectiveMtu} " +
                        "pos=(${cr.posX},${cr.posY})")
                } else if (aborted) {
                    cmapSentBytes = 0
                    Log.i(TAG, "[CMAP] 发送中断(断连), 进度重置待下拍整幅重发")
                } else {
                    // 未完: 下一拍续发(同 generation 保序)
                    Log.i(TAG, "[CMAP] 跨拍续发: 已入队 $cmapSentBytes/2048B 队列=${ble.queuedCount()}")
                }
            }

            // 2) 逐秒位置点: 导航中且逐点坐标有效, 投影像素与上次不同才发
            //    (tick 1s 一次 → ≤1 条/秒天然满足; 全量位图的 tick 已内嵌 #p, 跳过防重复)。
            //    投影基准跟随最近一次全量位图来源(T5 校正单裁决 2, 消除基准跳变):
            //    - 合成位图生效(lastFullMapSource = staticmap/tile)→ MapBitmapComposer
            //      .projectCur 同源投影(cur 锚定当前视野); 越界返回 null = 位置漂出视野,
            //      该秒不发 #p(合理行为, 等下一 12s 节拍重合成);
            //    - 纯折线生效(含初始/兜底)→ 维持 MinimapEncoder.projectInto(与编码器
            //      包围盒位图同一公式)。
            if (stNow.active && !fullMapSentThisTick) {
                val curLat = stNow.curLat
                val curLon = stNow.curLon
                if (curLat != null && curLon != null) {
                    val composerFrame = lastFullMapSource == "staticmap" ||
                        lastFullMapSource == "tile"
                    val p: Pair<Int, Int>? = if (composerFrame) {
                        MapBitmapComposer.projectCur(Pair(curLat, curLon))
                    } else {
                        currentSelectedPoints()?.let {
                            MinimapEncoder.projectInto(it, Pair(curLat, curLon))
                        }
                    }
                    if (p != null && (p.first != lastPosSentX || p.second != lastPosSentY)) {
                        // 未实际入队(BLE 未连)不记"已发", 重连后坐标一变即补发
                        if (ble.sendLine(HudProtocol.toPosLine(p.first, p.second))) {
                            lastPosSentX = p.first
                            lastPosSentY = p.second
                        }
                    }
                }
            }

            // 3) 导航退出(active→false 边沿, 覆盖 stop 与导航结束)→ 发 #R 清固件缩略图一次。
            //    发送失败(BLE 未连)保留边沿状态, 之后每 tick 重试, 入队成功一次即清。
            if (navWasActive && !stNow.active) {
                // v0.8: 退出导航即作废在途合成位图并复位节拍/锚点(下次导航首个 12s 节拍重合成);
                // #p 投影基准回落包围盒(板上位图即将被 #R 清掉)
                pendingMapResult = null
                // v0.10: 在途彩色分片一并作废 + 进度清零(契约 V3-4 双通道复位:
                // #R 清 1-bit 与彩色 valid, App 侧不再续发半截 #c 流)
                cmapPending = null
                cmapSentBytes = 0
                lastFullMapSource = "polyline"
                lastComposeMs = 0L
                composeAnchorValid = false
                if (ble.sendLine(HudProtocol.toMapClearLine())) {
                    navWasActive = false
                    lastPosSentX = -1
                    lastPosSentY = -1
                    Log.i(TAG, "[MAP] 导航退出, #R 已入队")
                }
            } else if (stNow.active) {
                navWasActive = true
            }

            // 4) 剩余里程/时间: 各 10s 节流, 数据无效(T3 已把负值防御为 null)不发。
            //    加 latest.active 门: 预览态会残留上一程 pathRemain(T3 previewRoute 不清),
            //    非导航期间不发, 防陈旧 #D 刷固件导航活性时间戳。
            if (stNow.active && now - lastRemainSentMs >= REMAIN_RESEND_MS) {
                val remainM = stNow.pathRemainM
                val remainSec = stNow.pathRemainSec
                if (remainM != null || remainSec != null) {
                    var anySent = false
                    if (remainM != null && ble.sendLine(HudProtocol.toRemainKmLine(remainM / 1000f))) {
                        anySent = true
                    }
                    if (remainSec != null && ble.sendLine(HudProtocol.toRemainMinLine(remainSec / 60))) {
                        anySent = true
                    }
                    // 至少一条实际入队才记节流时刻, 避免断连期间空转烧掉 10s 窗口
                    if (anySent) {
                        lastRemainSentMs = now
                        Log.i(TAG, "[MAP] #D/#e 入队: remainM=$remainM remainSec=$remainSec")
                    }
                }
            }

            // 5) v0.8 底图重合成触发(T5-B/E): 导航中每 12s 且自上次合成位置移动 ≥30m
            //    才发起(isBusy 防对在途合成重复计时); 合成在后台线程(总预算 4s),
            //    产出经 pendingMapResult 下一 tick 走上方全量通路入队。
            //    #p 1Hz 节奏不变, 投影基准跟随最近全量位图来源(见 ②); 底图请求
            //    ≤每 12s 一次; 偏航重算走 ② 的 seq++ 即时刷新。
            // v0.10: cmapPending == null 门 —— 彩色位图跨拍发送进行中不发起新合成,
            // 防回调覆盖正在续发的 cmapPending(进度对应的字节流被换图 = 半截流错图,
            // 必须整幅隔离)。彩色全量至多 1~4 拍发完(MTU185 → 1~2 拍), 对 12s 节拍
            // 影响可忽略; 12s & 位移 ≥30m 节拍本身不变。
            if (stNow.active && cmapPending == null &&
                now - lastComposeMs >= MAP_RECOMPOSE_MS &&
                !MapBitmapComposer.isBusy()
            ) {
                val cLat = stNow.curLat
                val cLon = stNow.curLon
                if (cLat != null && cLon != null) {
                    val movedM = if (composeAnchorValid) {
                        val d = FloatArray(1)
                        android.location.Location.distanceBetween(
                            composeAnchorLat, composeAnchorLon, cLat, cLon, d
                        )
                        d[0]
                    } else {
                        Float.MAX_VALUE   // 首次合成无锚点: 直接满足位移门
                    }
                    if (movedM >= MAP_RECOMPOSE_MOVE_M) {
                        val pts = currentSelectedPoints()
                        if (pts != null) {
                            lastComposeMs = now
                            composeAnchorLat = cLat
                            composeAnchorLon = cLon
                            composeAnchorValid = true
                            // 竞态守卫(P4 返修 R-epoch): 捕获发起时的 seq, 在途窗口
                            // (最长 4s)内若偏航重算/快速切卡片/stop 使 seq++ —— 本轮
                            // 合成属旧路线旧锚点, 回调时直接丢弃, 防止覆盖刚发出的
                            // 新鲜折线位图(#p 基准也会错位到旧锚点, 12s 后才自愈)。
                            // seq 单调递增, 变了即过期; stop 也 seq++ 故一并覆盖。
                            val seqAtLaunch = NaviController.routePreviewSeq
                            Log.i(TAG, "[MAP] 发起底图合成: 12s节拍 自锚点位移=%.0fm".format(movedM))
                            MapBitmapComposer.composeAsync(pts, Pair(cLat, cLon)) { r, src ->
                                if (NaviController.routePreviewSeq != seqAtLaunch) {
                                    Log.i(TAG, "[MAP] 在途合成过期(路线已变), 丢弃")
                                    return@composeAsync
                                }
                                // v0.10: 彩色/单色分槽 pending(闭包捕获 seq 守卫原样,
                                // 彩色/单色一视同仁); 触发门已保证回调落点 cmapPending
                                // 必为空(进度必为 0), 整幅替换安全。
                                val color = r.color
                                if (color != null) {
                                    cmapPending = color
                                    cmapPendingSource = src
                                    cmapSentBytes = 0
                                    Log.i(TAG, "[MAP] 底图合成回调 source=$src(彩色), 下一 tick #C/#c 跨拍入队")
                                } else if (r.mono != null) {
                                    pendingMapResult = r.mono
                                    pendingMapSource = src
                                    Log.i(TAG, "[MAP] 底图合成回调 source=$src(纯折线), 下一 tick 全量入队")
                                }
                            }
                        }
                    }
                }
            }

            handler.postDelayed(this, 1000L)
        }
    }

    /** 当前选中路线的坐标列(全量位图与逐秒 #p 共用同一取法, 保证投影基准一致):
     *  按 selectedRouteIndex 取选中策略, 越界守卫回退第一条; 无路线/空坐标返回 null。 */
    private fun currentSelectedPoints(): List<Pair<Double, Double>>? {
        val opts = NaviController.routeOptions
        if (opts.isEmpty()) return null
        val opt = opts.getOrNull(NaviController.selectedRouteIndex) ?: opts.first()
        return opt.points.takeIf { it.isNotEmpty() }
    }


    override fun onCreate() {
        super.onCreate()
        // targetSdk 34(Android 14): startForeground 必须显式传 serviceType,
        // 且类型要与 Manifest 声明一致, 否则 MissingForegroundServiceTypeException 闪退。
        // connectedDevice=BLE 连板子, location=定位车速; 两者运行时权限缺一则降级为另一类。
        val hasLocation = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            (android.os.Build.VERSION.SDK_INT < 34 ||
             checkSelfPermission(android.Manifest.permission.FOREGROUND_SERVICE_LOCATION) ==
             android.content.pm.PackageManager.PERMISSION_GRANTED)
        val hasBt = android.os.Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        var type = 0
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            if (hasBt) type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (hasLocation) type = type or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (type == 0) {
                // 一个权限都没有: 至少用 connectedDevice 起服务(Manifest 已声明该权限),
                // 否则 startForeground 因 type=0 在 Android 14 上抛异常
                type = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            startForeground(NOTIF_ID, buildForegroundNotification(), type)
        } else {
            startForeground(NOTIF_ID, buildForegroundNotification())
        }
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true

        // 1) BLE 客户端:连接状态与 #b 回传
        ble.listener = object : NusBleClient.Listener {
            override fun onStateChanged(state: NusBleClient.State) {
                bleStateText = when (state) {
                    NusBleClient.State.IDLE -> "空闲/重连中"
                    NusBleClient.State.SCANNING -> "扫描 ESP-HUD…"
                    NusBleClient.State.CONNECTED -> "已连接"
                }
            }

            override fun onBattery(socPercent: Int, voltV: Float, curA: Float) {
                batteryText = "BMS $socPercent%%  %.2fV  %.2fA".format(voltV, curA)
            }

            override fun onLocationServiceOff() {
                bleStateText = "⚠ 定位服务未开, 无法扫描板子(下拉通知栏打开定位)"
            }
        }
        ble.start()

        // 2) GPS 车速源
        gps = AmapSpeedSource(this)
        val ok = gps?.start(object : AmapSpeedSource.Callback {
            override fun onSpeedKmh(kmh: Float, accuracyM: Float) {
                // v0.8: 只写原始值 rawKmh, 统一滤波在 tick 咽喉点做(回调本身不动)
                rawKmh = kmh
                lastGpsMs = System.currentTimeMillis()
                gpsAccM = accuracyM
            }
        }) ?: false
        if (!ok) {
            gps = null
            Log.w(TAG, "高德定位未启动(缺定位权限)"); gpsText = "定位: 无权限"
        }

        // 3) 启动 1s 节拍
        handler.post(tick)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        gps?.stop()
        gps = null
        ble.stop()
        ble.listener = null
        isRunning = false
        bleStateText = "未启动"
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 前台服务通知(IMPORTANCE_LOW,不吵人) */
    private fun buildForegroundNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.hud_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.hud_notif_title))
            .setContentText(getString(R.string.hud_notif_text))
            .setOngoing(true)
            .build()
    }
}
