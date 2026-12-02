package dev.amenhancer.module.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.view.FrameMetrics
import android.view.View
import android.view.Window
import kotlin.math.roundToLong

/** Records a short window around each action when the capture script enables the log tag. */
internal object LyricsJankProbe {
    private const val TAG = "AMPP-LyricsProbe"
    private const val PROBE_MS = 2_800L
    private const val EARLY_NS = 120_000_000L
    private const val NS_PER_MS = 1_000_000L
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val worker by lazy {
        val thread = HandlerThread(TAG, Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        Handler(thread.looper)
    }
    private var active: Capture? = null
    private var nextId = 0
    private val timeout = Runnable { stopCapture("timeout") }

    val enabled: Boolean get() = Log.isLoggable(TAG, Log.DEBUG)

    fun start(view: View, event: String) {
        if (!enabled || Looper.myLooper() != Looper.getMainLooper()) return
        val startedNs = System.nanoTime()
        val bootNs = SystemClock.elapsedRealtimeNanos()
        val window = view.context.activity()?.window
        val id = ++nextId
        if (window == null) {
            worker.post { Log.d(TAG, "#$id $event bootNs=$bootNs unavailable=window") }
            return
        }

        val capture = active?.takeIf { it.window === window } ?: run {
            stopCapture("window-changed")
            val next = Capture(window)
            val registered = runCatching {
                Trace.beginSection("AM++/probe/attach-window")
                try {
                    window.addOnFrameMetricsAvailableListener(next.listener, worker)
                } finally {
                    Trace.endSection()
                }
            }
            if (registered.isFailure) {
                worker.post { Log.d(TAG, "#$id $event bootNs=$bootNs unavailable=frame-listener") }
                return
            }
            active = next
            next
        }
        val refreshRate = view.display?.refreshRate?.takeIf { it > 0f } ?: 60f
        val sample = Sample(id, event, startedNs, bootNs, (1_000_000_000.0 / refreshRate).roundToLong())
        capture.id = id
        worker.post {
            capture.report("next-action")
            capture.sample = sample
            Log.d(TAG, "#$id $event start bootNs=$bootNs refreshHz=$refreshRate")
        }
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, PROBE_MS)
    }

    fun <T> measure(name: String, block: () -> T): T {
        if (Looper.myLooper() != Looper.getMainLooper()) return block()
        val id = active?.id ?: return block()
        val started = System.nanoTime()
        val bootNs = SystemClock.elapsedRealtimeNanos()
        try {
            return block()
        } finally {
            val duration = System.nanoTime() - started
            worker.post { Log.d(TAG, "#$id $name bootNs=$bootNs durMs=${ms(duration)}") }
        }
    }

    private fun stopCapture(reason: String) {
        val capture = active ?: return
        active = null
        main.removeCallbacks(timeout)
        runCatching { capture.window.removeOnFrameMetricsAvailableListener(capture.listener) }
        worker.post { capture.report(reason) }
    }

    private class Capture(val window: Window) {
        var id = 0 // Read on the main thread for action-specific checkpoints.
        var sample: Sample? = null // Frame metrics and summaries live on the worker.
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            sample?.record(metrics, dropped)
        }

        fun report(reason: String) {
            sample?.report(reason)
            sample = null
        }
    }

    private class Sample(
        val id: Int,
        val event: String,
        val startedNs: Long,
        val bootNs: Long,
        val displayBudgetNs: Long,
    ) {
        private val frames = ArrayList<Frame>()
        private var reportsDropped = 0

        fun record(metrics: FrameMetrics, dropped: Int) {
            val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (total <= 0L || (vsync > 0L && vsync + total < startedNs)) return
            val at = if (vsync > 0L) vsync - startedNs else System.nanoTime() - startedNs
            if (at >= PROBE_MS * NS_PER_MS) return
            val deadline = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else -1L
            val gpu = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.GPU_DURATION) else -1L
            val budget = if (deadline > 0L) deadline else displayBudgetNs
            reportsDropped += dropped
            frames += Frame(at, total, budget, vsync > 0L, deadline > 0L, longArrayOf(
                metrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION),
                metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION),
                metrics.getMetric(FrameMetrics.ANIMATION_DURATION),
                metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION),
                metrics.getMetric(FrameMetrics.DRAW_DURATION),
                metrics.getMetric(FrameMetrics.SYNC_DURATION),
                metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION),
                metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION),
                gpu,
            ))
        }

        fun report(reason: String) {
            val ordered = frames.sortedBy(Frame::at)
            val early = ordered.filter { it.at < EARLY_NS }
            val late = ordered.filter { it.over > 0L }
            Log.d(TAG, "#$id $event end=$reason bootNs=$bootNs frames=${ordered.size} overBudget=${late.size} " +
                "earlyOverBudget=${early.count { it.over > 0L }}/${early.size} reportsDropped=$reportsDropped")
            val worst = late.sortedByDescending(Frame::over).take(3)
            val first = ordered.take(2) + listOfNotNull(early.maxByOrNull(Frame::over))
            for (frame in (first + worst).distinct().sortedBy(Frame::at)) {
                val durations = phaseNames.indices.joinToString(" ") { index ->
                    val ns = frame.phases[index]
                    "${phaseNames[index]}=${if (ns < 0L) "na" else ms(ns)}"
                }
                val timestamp = if (frame.vsync) "vsync" else "delivery"
                val budget = if (frame.deadline) "deadline" else "display-estimate"
                Log.d(TAG, "#$id frame dtMs=${ms(frame.at)} time=$timestamp totalMs=${ms(frame.total)} " +
                    "budgetMs=${ms(frame.budget)} budget=$budget $durations")
            }
        }
    }

    private data class Frame(
        val at: Long,
        val total: Long,
        val budget: Long,
        val vsync: Boolean,
        val deadline: Boolean,
        val phases: LongArray,
    ) {
        val over get() = total - budget
    }

    private val phaseNames = listOf("delayMs", "inputMs", "animMs", "layoutMs", "drawMs", "syncMs", "issueMs", "swapMs", "gpuMs")

    private fun ms(ns: Long) = (ns / 100_000L) / 10.0

    private fun Context.activity(): Activity? {
        var context = this
        while (context is ContextWrapper && context !is Activity) {
            val base = context.baseContext
            if (base === context) return null
            context = base
        }
        return context as? Activity
    }
}
