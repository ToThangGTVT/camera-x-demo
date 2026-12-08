package vn.cameratools.rgb

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.File
import kotlin.math.abs

/** Constrained high-speed recording with a public Camera2 stream and surface encoder. */
internal class HighSpeedFallback(
    private val context: Context,
    private val cameraId: String,
    private val size: Size,
    private val rate: Rate,
    private val rotation: () -> Int,
    private val onReady: (Boolean) -> Unit,
    private val onError: (Exception) -> Unit,
) : AutoCloseable {
    data class Rate(val fps: Int, val mime: String, val codecName: String)
    data class CameraConfig(val cameraId: String, val sizes: Map<Size, List<Rate>>)

    companion object {
        fun configurations(context: Context, id: String): CameraConfig? {
            val manager = context.getSystemService(CameraManager::class.java)
            for (candidate in equivalentPhysicalCameraIds(context, id) + id) {
                val sizes = supportedSizes(manager.getCameraCharacteristics(candidate))
                if (sizes.isNotEmpty()) return CameraConfig(candidate, sizes)
            }
            return null
        }

        fun equivalentPhysicalCameraIds(context: Context, id: String): List<String> {
            val manager = context.getSystemService(CameraManager::class.java)
            val logical = manager.getCameraCharacteristics(id)
            val publicIds = manager.cameraIdList.toSet()
            val focalLengths = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val orientation = logical.get(CameraCharacteristics.SENSOR_ORIENTATION)
            val facing = logical.get(CameraCharacteristics.LENS_FACING)
            return logical.physicalCameraIds.filter { candidate ->
                candidate in publicIds && runCatching {
                    val physical = manager.getCameraCharacteristics(candidate)
                    val lenses = physical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    orientation != null && orientation == physical.get(CameraCharacteristics.SENSOR_ORIENTATION) &&
                        facing != null && facing == physical.get(CameraCharacteristics.LENS_FACING) &&
                        focalLengths?.any { focal -> lenses?.any { abs(it - focal) < 0.01f } == true } == true
                }.getOrDefault(false)
            }
        }

        private fun supportedSizes(camera: CameraCharacteristics): Map<Size, List<Rate>> {
            val capabilities = camera.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            if (capabilities?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) != true) {
                return emptyMap()
            }
            val streams = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return emptyMap()
            val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
            val types = listOf("video/hevc", "video/avc")
            return streams.highSpeedVideoSizes.sortedByDescending { it.width.toLong() * it.height }
                .mapNotNull { size ->
                    val rates = streams.getHighSpeedVideoFpsRangesFor(size)
                        .filter { it.lower == it.upper && it.upper >= 120 }.sortedBy { it.upper }
                        .mapNotNull { range -> findEncoder(encoders, types, size, range.upper) }
                    if (rates.isEmpty()) null else size to rates
                }.toMap()
        }

        private fun findEncoder(encoders: List<MediaCodecInfo>, types: List<String>, size: Size, fps: Int): Rate? {
            for (mime in types) {
                for (encoder in encoders) {
                    val supported = runCatching {
                        val caps = encoder.getCapabilitiesForType(mime)
                        caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) &&
                            caps.videoCapabilities?.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) == true
                    }.getOrDefault(false)
                    if (supported) return Rate(fps, mime, encoder.name)
                }
            }
            return null
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var camera: CameraDevice? = null
    private var encoder: SurfaceVideoEncoder? = null
    private var preview: Surface? = null
    private var closed = false

    fun setPreviewSurface(surface: Surface?) {
        preview = surface
        encoder?.previewSurface = surface
    }

    @SuppressLint("MissingPermission")
    fun open() {
        if (closed || encoder != null) return
        try {
            val video = SurfaceVideoEncoder(size, rate.fps, rate.mime, rate.codecName, handler,
                ready = { if (!closed) onReady(true) },
                finished = { error -> if (!closed && error != null) fail(error) })
            video.previewSurface = preview
            encoder = video
            // The camera sends frames only to the encoder. The preview decodes that same stream.
            Log.i("RgbCamera", "High speed camera=$cameraId ${size.width}x${size.height}@${rate.fps} codec=${rate.codecName}")
            context.getSystemService(CameraManager::class.java).openCamera(cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (closed) device.close()
                        else {
                            camera = device
                            configure(device, video)
                        }
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (!closed) fail(IllegalStateException("Camera đã ngắt kết nối."))
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (!closed) fail(IllegalStateException("Lỗi Camera2 ($error)."))
                    }
                }, handler)
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun configure(device: CameraDevice, video: SurfaceVideoEncoder) {
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(video.surface)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(rate.fps, rate.fps))
            }.build()
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (closed) {
                        configured.close()
                        return
                    }
                    try {
                        val high = configured as CameraConstrainedHighSpeedCaptureSession
                        high.setRepeatingBurst(high.createHighSpeedRequestList(request), null, handler)
                        video.start()
                    } catch (error: Exception) {
                        fail(error)
                    }
                }

                override fun onConfigureFailed(configured: CameraCaptureSession) {
                    configured.close()
                    if (!closed) fail(IllegalStateException("Không cấu hình được phiên Camera2."))
                }
            }
            device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_HIGH_SPEED,
                listOf(OutputConfiguration(video.surface)), context.mainExecutor, callback))
        } catch (error: Exception) {
            fail(error)
        }
    }

    fun start(target: File, finished: (Exception?) -> Unit) {
        val video = encoder
        if (closed || video == null) finished(IllegalStateException("Camera chưa sẵn sàng."))
        else video.startClip(target, rotation(), finished)
    }

    fun stop() {
        encoder?.stopClip()
    }

    private fun fail(error: Exception) {
        close()
        onReady(false)
        onError(error)
    }

    override fun close() {
        if (closed) return
        closed = true
        camera?.close()
        camera = null
        encoder?.close()
        encoder = null
    }
}
