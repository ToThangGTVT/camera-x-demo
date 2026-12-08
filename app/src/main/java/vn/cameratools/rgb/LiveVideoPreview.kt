package vn.cameratools.rgb

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue

/** Preview can catch up at a keyframe without making the recorder wait for the decoder. */
internal class LiveVideoPreview(private val format: MediaFormat, val surface: Surface) : AutoCloseable {
    private data class Sample(val bytes: ByteArray, val pts: Long, val sync: Boolean, val reset: Boolean)

    private val queue = ArrayBlockingQueue<Sample>(24)
    @Volatile private var closed = false
    private var needsKeyframe = true
    private var resetDecoder = false

    init {
        Thread(::decode, "RGB live preview").start()
    }

    fun offer(data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (closed) return
        val sync = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (needsKeyframe && !sync) return
        if (queue.remainingCapacity() == 0) {
            queue.clear()
            needsKeyframe = true
            resetDecoder = true
            if (!sync) return
        }
        val bytes = ByteArray(info.size)
        data.duplicate().apply {
            position(info.offset)
            limit(info.offset + info.size)
            get(bytes)
        }
        if (queue.offer(Sample(bytes, info.presentationTimeUs, sync, resetDecoder))) {
            needsKeyframe = false
            resetDecoder = false
        }
    }

    private fun decode() {
        var decoder: MediaCodec? = null
        try {
            val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
            decoder = MediaCodec.createDecoderByType(mime)
            val config = MediaFormat.createVideoFormat(
                mime, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT)
            )
            for (key in listOf("csd-0", "csd-1", "csd-2")) {
                format.getByteBuffer(key)?.let { config.setByteBuffer(key, it.duplicate()) }
            }
            decoder.configure(config, surface, null, 0)
            decoder.start()
            var pending: Sample? = null
            var lastShown = 0L
            val info = MediaCodec.BufferInfo()
            while (!closed) {
                if (pending == null) pending = queue.poll()
                val sample = pending
                if (sample != null) {
                    if (sample.reset) {
                        decoder.flush()
                        pending = sample.copy(reset = false)
                    }
                    val index = decoder.dequeueInputBuffer(0)
                    if (index >= 0) {
                        checkNotNull(decoder.getInputBuffer(index)).apply {
                            clear()
                            put(sample.bytes)
                        }
                        decoder.queueInputBuffer(index, 0, sample.bytes.size, sample.pts,
                            if (sample.sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        pending = null
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 4_000)
                if (index >= 0) {
                    val now = SystemClock.elapsedRealtime()
                    val render = now - lastShown >= 32
                    decoder.releaseOutputBuffer(index, render)
                    if (render) lastShown = now
                }
            }
        } catch (error: Exception) {
            if (!closed) Log.w("RgbCamera", "High-speed preview decoder failed", error)
        } finally {
            closed = true
            queue.clear()
            runCatching { decoder?.release() }
        }
    }

    override fun close() { closed = true }
}
