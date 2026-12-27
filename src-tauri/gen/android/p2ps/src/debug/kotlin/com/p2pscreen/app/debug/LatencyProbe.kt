package com.p2pscreen.app.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import com.p2pscreen.app.R
import com.p2pscreen.app.session.SessionController
import com.p2pscreen.app.session.SessionManager
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.RTCStats
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.io.File

/**
 * 延迟探针（只在调试构建里）：量「电脑画出这一帧 → 手机上这一帧能读出来」的延迟。
 *
 * 宿主用 --dry-run 加 P2PS_PATTERN_CLOCK=1 时，测试图样里带着每一帧画出来的时刻（[PatternClock]）。探针做两件事：
 * - 在解码之后每收到一帧就把它读出来，和自己此刻的时钟比：「画出来 → 解码完、交给渲染器」；
 * - 每隔 100 毫秒用 PixelCopy 读一次这块画面的 Surface 上此刻显示着的内容：「画出来 → 显示出来」，
 *   给的是一个范围（发出复制请求到复制完成之间显示的是这一帧）。
 *
 * ```
 * adb shell am broadcast -n com.p2pscreen.app/com.p2pscreen.app.debug.DebugTouchReceiver --es cmd latency --ei seconds 10
 * adb exec-out run-as com.p2pscreen.app cat files/latency.json
 * ```
 * 结果写进应用私有目录的 files/latency.json，日志里有一行摘要。手机和电脑的时钟不是同一个：模拟器和电脑的时钟
 * 要先对一下，隔着网络量真实电脑的时候更是（README「画面延迟」一节）。分辨率是 1 毫秒。
 */
internal object LatencyProbe {
    private const val TAG = "P2PScreen-Debug"
    const val FILE = "latency.json"
    private const val COPY_INTERVAL_MS = 100L
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var run: Run? = null

    /** adb 的 latency 命令：start（量 seconds 秒；display 为 false 时不读屏幕）、stop（提前结束）。 */
    fun command(context: Context, action: String, seconds: Int, display: Boolean) {
        when (action) {
            "start" -> start(context, seconds, display)
            "stop" -> {
                run?.finish()
                Log.i(TAG, "latency probe: stopped")
            }
        }
    }

    private fun start(context: Context, seconds: Int, display: Boolean) {
        val app = context.applicationContext
        run?.finish()
        val controller = SessionManager.current.value
        val track = controller?.videoTrack?.value
        if (controller == null || track == null) {
            Log.w(TAG, "latency probe: no video track (not connected to a computer)")
            return
        }
        val started = System.currentTimeMillis()
        val next = Run(app, seconds.coerceIn(1, 120), display, controller, track)
        run = next
        next.begin()
        Log.i(TAG, "latency probe: started ${next.seconds} s, display=${display}, at $started")
    }

    private fun percentile(sorted: List<Long>, percent: Int): Long? {
        if (sorted.isEmpty()) return null
        return sorted[maxOf(0, Math.ceil(percent / 100.0 * sorted.size).toInt() - 1)]
    }

    private class Run(
        private val context: Context,
        val seconds: Int,
        private val display: Boolean,
        private val controller: SessionController,
        private val track: VideoTrack,
    ) : VideoSink {
        @Volatile
        private var active = true
        private var attached = false
        private val frames = ArrayList<JSONObject>() // 解码之后的每一帧
        private val shown = ArrayList<JSONObject>() // PixelCopy 的每一次
        private val before = JSONObject()
        @Volatile
        private var statsBefore: JSONObject? = null
        @Volatile
        private var statsAfter: JSONObject? = null

        fun begin() {
            readStats { statsBefore = it }
            main.post {
                if (!active) return@post
                attached = controller.addVideoSink(track, this@Run)
                if (!attached) Log.w(TAG, "latency probe: video track is gone, not attached")
            }
            main.postDelayed({ finish() }, seconds * 1000L)
            if (display) main.postDelayed({ if (active) copyLoop() }, 500)
        }

        // 解码线程上调用：只读这一帧，不留着它。
        override fun onFrame(frame: VideoFrame) {
            if (!active) return
            val wall = System.currentTimeMillis()
            val mono = SystemClock.elapsedRealtimeNanos()
            val drawn = try {
                PatternClock.readFrame(frame, wall)
            } catch (e: Exception) {
                null
            }
            val row = JSONObject()
                .put("m", mono) // 读这一帧的时刻：手机的单调时钟（纳秒）
                .put("w", wall) // 同一时刻的手机墙上时钟（毫秒）：用来和电脑对时
                .put("ts", frame.timestampNs) // 这一帧自己带的时刻（解码器给的），看看它是什么
                .put("buf", "${frame.buffer.bufferType}:${frame.buffer.width}x${frame.buffer.height}")
            if (drawn === null) row.put("unreadable", 1) else row.put("d", wall - drawn) // 画出来 → 读出来，毫秒
            synchronized(frames) { frames.add(row) }
        }

        private fun copyLoop() {
            if (!active) return
            val view = DebugHooks.remote?.get()?.findViewById<SurfaceView>(R.id.renderer)
            val surface = view?.holder?.surface
            if (view == null || surface == null || !surface.isValid || view.width == 0 || view.height == 0) {
                Log.w(TAG, "latency probe: the picture is not on screen, nothing to copy")
            } else {
                copyOnce(view, surface)
            }
            main.postDelayed({ copyLoop() }, COPY_INTERVAL_MS)
        }

        private fun copyOnce(view: SurfaceView, surface: android.view.Surface) {
            val full = Rect(0, 0, view.width, view.height)
            val band = PatternClock.region(view.width, view.height)
            val part = Rect(band[0], band[1], band[0] + band[2], band[1] + band[3])
            val copy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) part else full
            val bitmap = Bitmap.createBitmap(copy.width(), copy.height(), Bitmap.Config.ARGB_8888)
            val radius = PatternClock.radius(view.width)
            val requestWall = System.currentTimeMillis()
            val requestMono = SystemClock.elapsedRealtimeNanos()
            try {
                val listener = PixelCopy.OnPixelCopyFinishedListener { result ->
                    val doneWall = System.currentTimeMillis()
                    val doneMono = SystemClock.elapsedRealtimeNanos()
                    val drawn = if (result == PixelCopy.SUCCESS) {
                        try {
                            PatternClock.read({ i -> PatternClock.sampleBitmap(bitmap, intArrayOf(copy.left, copy.top, copy.width(), copy.height()), view.width, view.height, i, radius) }, doneWall)
                        } catch (e: Exception) {
                            null
                        }
                    } else {
                        null
                    }
                    bitmap.recycle()
                    val row = JSONObject()
                        .put("m", requestMono)
                        .put("took", (doneMono - requestMono) / 1_000_000.0) // 复制用了多久（毫秒）
                    if (drawn === null) row.put("unreadable", 1).put("result", result) else row.put("before", requestWall - drawn).put("after", doneWall - drawn) // 请求时、复制完成时，画面上的这一帧已经画出来多久
                    synchronized(shown) { shown.add(row) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) PixelCopy.request(surface, copy, bitmap, listener, main)
                else @Suppress("DEPRECATION") PixelCopy.request(surface, bitmap, listener, main)
            } catch (e: Exception) {
                bitmap.recycle()
                Log.w(TAG, "latency probe: PixelCopy failed", e)
            }
        }

        /** 接收端的统计（inbound-rtp 的数字字段，加上往返延迟），异步回来。 */
        private fun readStats(done: (JSONObject) -> Unit) {
            val pc = DebugHooks.peer?.get()
            if (pc == null) {
                done(before)
                return
            }
            pc.getStats { report ->
                val out = JSONObject()
                try {
                    for (stat in report.statsMap.values) summarize(stat, out)
                } catch (e: Exception) {
                    Log.w(TAG, "latency probe: stats failed", e)
                }
                done(out)
            }
        }

        fun finish() {
            if (!active) return
            active = false
            main.post {
                if (attached) controller.removeVideoSink(track, this)
                readStats { statsAfter = it }
                main.postDelayed({ write() }, 600) // 等统计回来
            }
        }

        private fun write() {
            val framesAll: List<JSONObject>
            val shownAll: List<JSONObject>
            synchronized(frames) { framesAll = frames.toList() }
            synchronized(shown) { shownAll = shown.toList() }
            val decoded = framesAll.filter { it.has("d") }.map { it.getLong("d") }.sorted()
            val late = shownAll.filter { it.has("after") }
            val out = JSONObject()
                .put("seconds", seconds)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("rttMs", controller.state.value.roundTripMs ?: JSONObject.NULL) // 协议里 ping 的往返延迟
                .put("frames", framesAll.size)
                .put("unreadable", framesAll.count { it.has("unreadable") })
                .put("latencyMs", spread(decoded))
                .put("shown", JSONArray().also { array -> late.forEach { array.put(it) } })
                .put("copies", shownAll.size)
                .put("copiesUnreadable", shownAll.count { it.has("unreadable") })
                .put("displayBeforeMs", spread(late.map { it.getLong("before") }.sorted()))
                .put("displayAfterMs", spread(late.map { it.getLong("after") }.sorted()))
                .put("samples", JSONArray().also { array -> framesAll.forEach { array.put(it) } })
                .put("statsBefore", statsBefore ?: JSONObject.NULL)
                .put("statsAfter", statsAfter ?: JSONObject.NULL)
            try {
                File(context.filesDir, FILE).writeText(out.toString())
            } catch (e: Exception) {
                Log.w(TAG, "latency probe: cannot write ${FILE}", e)
            }
            val l = out.getJSONObject("latencyMs")
            Log.i(TAG, "latency probe: ${out.getInt("frames")} frames (${out.getInt("unreadable")} unreadable), decoded+${l.optLong("p50", -1)} ms median, p95 ${l.optLong("p95", -1)}, max ${l.optLong("max", -1)}; on screen ${out.getJSONObject("displayAfterMs").optLong("p50", -1)} ms median -> files/${FILE}")
        }

        private fun spread(sorted: List<Long>): JSONObject = JSONObject().put("n", sorted.size).put("min", sorted.firstOrNull() ?: JSONObject.NULL).put("p50", percentile(sorted, 50) ?: JSONObject.NULL).put("p95", percentile(sorted, 95) ?: JSONObject.NULL).put("max", sorted.lastOrNull() ?: JSONObject.NULL)
    }

    /** inbound-rtp（视频）的数字字段和候选对上的往返延迟，抄进 out。 */
    private fun summarize(stat: RTCStats, out: JSONObject) {
        val members = stat.members
        if (stat.type == "inbound-rtp" && "video" == members["kind"]) {
            for ((key, value) in members) if (value is Number) out.put(key, value)
            out.put("decoder", members["decoderImplementation"] ?: "")
        } else if (stat.type == "candidate-pair" && "succeeded" == members["state"] && java.lang.Boolean.TRUE == members["nominated"]) {
            val rtt = members["currentRoundTripTime"]
            if (rtt is Number) out.put("rttMs", rtt.toDouble() * 1000)
        }
    }

}
