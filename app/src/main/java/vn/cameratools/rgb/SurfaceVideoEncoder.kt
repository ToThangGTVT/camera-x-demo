package vn.cameratools.rgb

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/** A continuous high-speed encoder. Clip boundaries do not reconfigure the camera session. */
internal class SurfaceVideoEncoder(
    size: Size,
    fps: Int,
    mime: String,
    codecName: String,
    private val handler: Handler,
    private val ready: () -> Unit,
    private val finished: (Exception?) -> Unit,
) {
    private data class Clip(val file: File, val rotation: Int, val done: (Exception?) -> Unit)
    private sealed interface Command {
        data class Start(val clip: Clip) : Command
        data object Stop : Command
    }

    private val codec = MediaCodec.createByCodecName(codecName)
    val surface: Surface
    private val commands = ConcurrentLinkedQueue<Command>()
    @Volatile var previewSurface: Surface? = null
    @Volatile private var closing = false
    private var started = false

    // The worker owns clip state and the muxer.
    private var clip: Clip? = null
    private var clipDeadline = 0L
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var firstPts = 0L
    private var frames = 0

    init {
        try {
            val format = MediaFormat.createVideoFormat(mime, size.width, size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, (size.width.toLong() * size.height * fps / 6)
                    .coerceIn(4_000_000L, 75_000_000L).toInt())
                setInteger(MediaFormat.KEY_FRAME_RATE, minOf(60, fps))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
        } catch (error: Exception) {
            runCatching { codec.release() }
            throw error
        }
    }

    fun start() {
        codec.start()
        started = true
        Thread(::drain, "RGB high-speed encoder").start()
    }

    fun startClip(file: File, rotation: Int, done: (Exception?) -> Unit) {
        if (closing) done(IllegalStateException("Camera chưa sẵn sàng."))
        else commands.add(Command.Start(Clip(file, rotation, done)))
    }

    fun stopClip() {
        commands.add(Command.Stop)
    }

    fun close() {
        if (closing) return
        closing = true
        if (!started) release()
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        val firstFrameDeadline = SystemClock.elapsedRealtime() + 5500
        var error: Exception? = null
        var receivedFrame = false
        var outputFormat: MediaFormat? = null
        var preview: LiveVideoPreview? = null
        try {
            while (true) {
                handleCommands()
                if (closing) break
                val index = codec.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = codec.outputFormat
                } else if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            if (!receivedFrame) {
                                receivedFrame = true
                                handler.post { if (!closing) ready() }
                            }
                            val data = checkNotNull(codec.getOutputBuffer(index))
                            val format = checkNotNull(outputFormat)
                            writeClip(data, info, format)
                            val target = previewSurface?.takeIf { it.isValid }
                            if (target !== preview?.surface) {
                                preview?.close()
                                preview = target?.let { LiveVideoPreview(format, it) }
                            }
                            preview?.offer(data, info)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                }
                val now = SystemClock.elapsedRealtime()
                check(receivedFrame || now < firstFrameDeadline) { "Camera không trả khung hình tốc độ cao." }
                if (clip != null && muxer == null && now >= clipDeadline) {
                    finishClip(IllegalStateException("Không nhận được khung hình bắt đầu clip."))
                }
            }
        } catch (failure: Exception) {
            error = failure
        } finally {
            closing = true
            finishClip(error)
            while (true) {
                val command = commands.poll() ?: break
                if (command is Command.Start) {
                    handler.post { command.clip.done(error ?: IllegalStateException("Camera đã đóng.")) }
                }
            }
            preview?.close()
            release()
        }
        handler.post { finished(error) }
    }

    private fun handleCommands() {
        while (true) {
            when (val command = commands.poll() ?: return) {
                is Command.Start -> {
                    clip = command.clip
                    clipDeadline = SystemClock.elapsedRealtime() + 3000
                    runCatching {
                        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                    }
                }
                Command.Stop -> finishClip(null)
            }
        }
    }

    private fun writeClip(data: java.nio.ByteBuffer, info: MediaCodec.BufferInfo, format: MediaFormat) {
        val active = clip ?: return
        try {
            if (muxer == null) {
                if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0) return
                val writer = MediaMuxer(active.file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer = writer
                writer.setOrientationHint(active.rotation)
                track = writer.addTrack(format)
                writer.start()
                firstPts = info.presentationTimeUs
            }
            val adjusted = MediaCodec.BufferInfo().apply {
                set(info.offset, info.size, info.presentationTimeUs - firstPts, info.flags)
            }
            checkNotNull(muxer).writeSampleData(track, data.duplicate(), adjusted)
            frames++
        } catch (error: Exception) {
            finishClip(error)
        }
    }

    private fun finishClip(error: Exception?) {
        val active = clip ?: return
        var result = error
        try {
            val writer = muxer
            if (frames > 0 && writer != null) writer.stop()
            else if (result == null) result = IllegalStateException("Clip quá ngắn để lưu.")
        } catch (failure: Exception) {
            if (result == null) result = failure
        } finally {
            runCatching { muxer?.release() }
            muxer = null
            clip = null
            track = -1
            frames = 0
        }
        handler.post { active.done(result) }
    }

    private fun release() {
        runCatching { codec.release() }
        runCatching { surface.release() }
    }
}
