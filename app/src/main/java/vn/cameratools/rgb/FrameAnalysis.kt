package vn.cameratools.rgb

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.abs

internal data class FrameColors(val red: Double, val green: Double, val blue: Double, val other: Double)

internal data class FrameReport(
    val colors: List<FrameColors>,
    val timestampsUs: LongArray?,
    val averageFps: Double?,
    val resolution: String,
) {
    fun writeCsv(output: Appendable) {
        output.append("frame,pts_ms,red_pct,green_pct,blue_pct,other_pct\n")
        colors.forEachIndexed { index, frame ->
            val timestamp = timestampsUs?.get(index)?.let {
                String.format(Locale.ROOT, "%.3f", it / 1000.0)
            }.orEmpty()
            output.append(String.format(Locale.ROOT, "%d,%s,%.4f,%.4f,%.4f,%.4f\n",
                index + 1, timestamp, frame.red, frame.green, frame.blue, frame.other))
        }
    }
}

internal class FrameAnalysis(private val context: Context, private val clip: Uri) {
    fun analyze(progress: (Int, Int) -> Unit): FrameReport = withRetriever { retriever ->
        val count = retriever.meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
            ?: error("Không xác định được số khung hình của video.")
        check(count > 0) { "Video không có khung hình." }
        val width = retriever.meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val height = retriever.meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        val rotation = retriever.meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val resolution = if (rotation % 180 == 90) "${height} × ${width}" else "${width} × ${height}"
        val (timestamps, durationUs) = readTiming(count)
        val batchSize = (24L * 1024 * 1024 / (4L * width * height).coerceAtLeast(1))
            .coerceIn(1, 20).toInt()
        val colors = ArrayList<FrameColors>(count)
        val params = bitmapParams()
        var lastProgress = 0L
        progress(0, count)
        while (colors.size < count) {
            checkRunning()
            val first = colors.size
            val size = minOf(count - first, batchSize)
            val frames = if (size > 1) {
                retriever.getFramesAtIndex(first, size, params)
            } else {
                listOfNotNull(retriever.getFrameAtIndex(first, params))
            }.ifEmpty {
                listOfNotNull(retriever.getFrameAtIndex(first, params))
            }
            check(frames.isNotEmpty()) { "Không đọc được khung hình ${first + 1} / $count." }
            try {
                for (frame in frames) {
                    checkRunning()
                    colors.add(measureFrameColors(frame))
                }
            } finally {
                frames.forEach(Bitmap::recycle)
            }
            val now = SystemClock.elapsedRealtime()
            if (colors.size == count || now - lastProgress >= 250L) {
                lastProgress = now
                progress(colors.size, count)
            }
        }
        FrameReport(colors, timestamps, durationUs?.let { count * 1_000_000.0 / it }, resolution)
    }

    fun frame(index: Int): Bitmap = withRetriever {
        it.getFrameAtIndex(index, bitmapParams()) ?: error("Không đọc được khung hình ${index + 1}.")
    }

    private fun readTiming(count: Int): Pair<LongArray?, Long?> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, clip, null)
            val video = (0 until extractor.trackCount).first { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            val format = extractor.getTrackFormat(video)
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 }
            } else null
            extractor.selectTrack(video)
            val timestamps = LongArray(count)
            var index = 0
            while (index < count && extractor.sampleTime >= 0) {
                checkRunning()
                timestamps[index++] = extractor.sampleTime
                extractor.advance()
            }
            if (index != count || extractor.sampleTime >= 0) return null to duration
            timestamps.sort()
            return timestamps to duration
        } finally {
            extractor.release()
        }
    }

    private fun bitmapParams() = MediaMetadataRetriever.BitmapParams().apply {
        preferredConfig = Bitmap.Config.ARGB_8888
    }

    private fun <T> withRetriever(block: (MediaMetadataRetriever) -> T): T {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, clip)
            return block(retriever)
        } finally {
            retriever.release()
        }
    }

    private fun MediaMetadataRetriever.meta(key: Int) = extractMetadata(key)

    private fun checkRunning() {
        if (Thread.currentThread().isInterrupted) throw CancellationException()
    }
}

internal fun measureFrameColors(frame: Bitmap): FrameColors {
    var red = 0L
    var green = 0L
    var blue = 0L
    val row = IntArray(frame.width)
    for (y in 0 until frame.height) {
        frame.getPixels(row, 0, row.size, 0, y, row.size, 1)
        for (pixel in row) {
            val r = (pixel shr 16) and 255
            val g = (pixel shr 8) and 255
            val b = pixel and 255
            val max = maxOf(r, g, b)
            val chroma = max - minOf(r, g, b)
            // HSV saturation >= 25% and value >= 16%. Each hue band spans +/- 30°.
            if (max < 41 || chroma * 4 < max) continue
            when {
                r == max && abs(g - b) * 2 <= chroma -> red++
                g == max && abs(r - b) * 2 <= chroma -> green++
                b == max && abs(r - g) * 2 <= chroma -> blue++
            }
        }
    }
    val pixels = frame.width.toLong() * frame.height
    return FrameColors(
        red * 100.0 / pixels,
        green * 100.0 / pixels,
        blue * 100.0 / pixels,
        (pixels - red - green - blue) * 100.0 / pixels,
    )
}
