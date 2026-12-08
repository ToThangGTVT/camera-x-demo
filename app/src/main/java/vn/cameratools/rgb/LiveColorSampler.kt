package vn.cameratools.rgb

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Surface
import android.view.Window
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Samples the current preview with a single asynchronous readback in flight. */
internal class LiveColorSampler(
    private val window: Window,
    private val source: () -> Source?,
    private val onColors: (FrameColors, Double?) -> Unit,
) : AutoCloseable {
    data class Source(val region: Rect, val surface: Surface? = null, val timestamp: Long = 0L)

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("RGB live colors").apply { start() }
    private val worker = Handler(thread.looper)
    private val sample = Runnable { collect() }
    private var bitmap: Bitmap? = null
    private var rate = 0
    private var inFlight = false
    private var closed = false
    private var epoch = 0
    private var lastTimestamp = 0L
    private var nextNanos = 0L
    private var count = 0
    private var rateSince = 0L
    private var lastRate: Double? = null

    fun setRate(fps: Int) {
        if (closed || fps == rate) return
        rate = fps
        reset()
    }

    fun reset() {
        epoch++
        lastTimestamp = 0
        nextNanos = 0
        count = 0
        rateSince = 0
        lastRate = null
        main.removeCallbacks(sample)
        if (rate > 0 && !closed) main.post(sample)
    }

    private fun collect() {
        if (closed || rate <= 0 || inFlight) return
        val target = source()
        if (target == null || (target.timestamp != 0L && target.timestamp == lastTimestamp)) {
            main.postDelayed(sample, 12)
            return
        }
        val rect = target.region
        val scale = 320.0 / maxOf(rect.width(), rect.height())
        val width = (rect.width() * scale).roundToInt().coerceAtLeast(1)
        val height = (rect.height() * scale).roundToInt().coerceAtLeast(1)
        val destination = bitmap?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                bitmap?.recycle()
                bitmap = it
            }
        val requestEpoch = epoch
        nextNanos = SystemClock.elapsedRealtimeNanos() + 1_000_000_000L / rate
        inFlight = true
        val copyFinished = PixelCopy.OnPixelCopyFinishedListener { result ->
            val colors = if (result == PixelCopy.SUCCESS) measureFrameColors(destination) else null
            main.post {
                inFlight = false
                if (closed) {
                    release()
                    return@post
                }
                if (requestEpoch == epoch && colors != null) {
                    lastTimestamp = target.timestamp
                    publish(colors)
                }
                schedule()
            }
        }
        try {
            val surface = target.surface
            if (surface != null) PixelCopy.request(surface, destination, copyFinished, worker)
            else PixelCopy.request(window, rect, destination, copyFinished, worker)
        } catch (_: IllegalArgumentException) {
            inFlight = false
            schedule()
        }
    }

    private fun publish(colors: FrameColors) {
        val now = SystemClock.elapsedRealtime()
        if (rateSince == 0L) rateSince = now else count++
        val elapsed = now - rateSince
        if (elapsed >= 1000L) {
            lastRate = count * 1000.0 / elapsed
            rateSince = now
            count = 0
        }
        onColors(colors, lastRate)
    }

    private fun schedule() {
        if (closed || rate <= 0) return
        val delay = ceil((nextNanos - SystemClock.elapsedRealtimeNanos()) / 1_000_000.0)
            .toLong().coerceAtLeast(0)
        main.postDelayed(sample, delay)
    }

    private fun release() {
        bitmap?.recycle()
        bitmap = null
        thread.quitSafely()
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(sample)
        if (!inFlight) release()
    }
}
