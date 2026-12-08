package vn.cameratools.rgb

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.DynamicRange
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.HighSpeedVideoSessionConfig
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity() {
    private lateinit var previewView: PreviewView
    private lateinit var cameraBody: LinearLayout
    private lateinit var previewPanel: FrameLayout
    private lateinit var controlScroll: ScrollView
    private lateinit var liveSampler: LiveColorSampler
    private lateinit var liveValues: List<TextView>
    private lateinit var liveSpeed: TextView
    private val analysisRates = listOf(30, 15, 10, 5, 0)
    private var analysisRate = 30
    private lateinit var highSpeedTexture: TextureView
    private var highSpeedSurface: Surface? = null
    private var highSpeedSize: Size? = null
    private var lastPreviewRecording: Boolean? = null
    private lateinit var cameraRecoveryView: LinearLayout
    private lateinit var cameraPicker: Spinner
    private lateinit var modePicker: Spinner
    private lateinit var qualityPicker: Spinner
    private lateinit var fpsPicker: Spinner
    private lateinit var recordButton: Button
    private lateinit var saveMp4Button: Button
    private lateinit var clipsButton: Button
    private lateinit var status: TextView

    private var provider: ProcessCameraProvider? = null
    private var cameras = listOf<CameraInfo>()
    private var qualityChoices = listOf<Quality>()
    private var fpsChoices = listOf<Range<Int>?>()
    private var capabilitySource = Recorder.VIDEO_CAPABILITIES_SOURCE_CAMCORDER_PROFILE
    private var cameraIndex = -1
    private var modeIndex = -1
    private var qualityIndex = -1
    private var fpsIndex = -1

    private var preview: Preview? = null
    private var capture: VideoCapture<Recorder>? = null
    private var boundState: LiveData<CameraState>? = null
    private val cameraHandler = Handler(Looper.getMainLooper())
    private var cameraDeadline: Runnable? = null
    private var cameraRetry: Runnable? = null
    private var handoff: Pair<LiveData<CameraState>, Observer<CameraState>>? = null
    private var cameraForeground = false
    private var cameraXRetries = 0
    private var cameraReady = false
    private var cameraXOpen = false
    private var cameraXStreaming = false
    private var recording: Recording? = null
    private var finalizing = false
    private var latestClip: File? = null
    private var pendingExport: File? = null
    private var exportingMp4 = false
    private var fallbackConfig: HighSpeedFallback.CameraConfig? = null
    private val fallbackConfigs get() = fallbackConfig?.sizes.orEmpty()
    private var fallback: HighSpeedFallback? = null
    private var fallbackRecording = false
    private var fallbackResult: String? = null
    private val isRecording get() = recording != null || fallbackRecording
    private val preferences by lazy { getPreferences(MODE_PRIVATE) }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) initializeCamera() else showStatus("Cần quyền camera để quay video.")
    }

    private val openVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startActivity(Intent(this, ReviewActivity::class.java).setData(uri))
    }

    private val saveVideo = registerForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        val source = pendingExport
        pendingExport = null
        if (uri != null && source != null) {
            exportingMp4 = true
            writeDocument(uri, { output -> source.inputStream().use { it.copyTo(output) } }) { saved ->
                exportingMp4 = false
                if (!isDestroyed) {
                    updateSaveButton()
                    Toast.makeText(this, if (saved) "Đã lưu MP4." else "Không lưu được MP4.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        updateSaveButton()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        latestClip = recordedClips().maxByOrNull { it.name }
        pendingExport = savedInstanceState?.getString("pending_mp4")?.let { File(clipsDirectory(), it) }
        buildUi()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            initializeCamera()
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pending_mp4", pendingExport?.name)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        cameraForeground = true
        liveSampler.setRate(analysisRate)
        if (capture != null) {
            val state = boundState?.value
            cameraXOpen = state?.type == CameraState.Type.OPEN && state.error == null
            cameraXStreaming = previewView.previewStreamState.value == PreviewView.StreamState.STREAMING
            updateCameraXReadiness()
        } else if (fallback == null && fpsIndex in fpsChoices.indices &&
            cameraRecoveryView.visibility != View.VISIBLE) {
            selectFps(fpsIndex)
        }
    }

    override fun onStop() {
        cameraForeground = false
        cancelCameraWork()
        liveSampler.setRate(0)
        if (isRecording && !finalizing) stopRecording()
        fallback?.close()
        fallback = null
        cameraReady = false
        cameraXOpen = false
        cameraXStreaming = false
        updateControls()
        clearLiveColors()
        super.onStop()
    }

    override fun onDestroy() {
        liveSampler.close()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        layoutCamera(newConfig)
        liveSampler.reset()
        val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
        preview?.targetRotation = rotation
        capture?.targetRotation = rotation
        highSpeedTexture.post(::updateHighSpeedTransform)
    }

    private fun buildUi() {
        val root = screen()
        root.fill(label("RGB Camera", 29f, bold = true))
        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            contentDescription = "Hình ảnh camera"
        }
        highSpeedTexture = TextureView(this).apply {
            visibility = View.GONE
            contentDescription = "Hình xem trước High speed"
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                    highSpeedSurface = Surface(texture)
                    fallback?.setPreviewSurface(highSpeedSurface)
                    updateHighSpeedTransform()
                }

                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                    updateHighSpeedTransform()
                }

                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    fallback?.setPreviewSurface(null)
                    highSpeedSurface?.release()
                    highSpeedSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                    if (lastPreviewRecording == fallbackRecording) return
                    lastPreviewRecording = fallbackRecording
                    Log.i("RgbCamera", "High-speed preview rendering; recording=$fallbackRecording")
                }
            }
        }
        cameraRecoveryView = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(action("Mở lại camera", true) {
                if (fpsIndex in fpsChoices.indices && !isRecording && !finalizing) selectFps(fpsIndex)
            }, LinearLayout.LayoutParams(dp(168), dp(49)))
        }
        previewPanel = FrameLayout(this).apply {
            background = rounded(Color.BLACK, 16)
            clipToOutline = true
            addView(previewView, FrameLayout.LayoutParams(-1, -1))
            addView(highSpeedTexture, FrameLayout.LayoutParams(-1, -1))
            addView(cameraRecoveryView, FrameLayout.LayoutParams(-1, -1))
        }
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        controlScroll = ScrollView(this).apply {
            isFillViewport = false
            addView(controls, FrameLayout.LayoutParams(-1, -2))
        }
        cameraBody = LinearLayout(this).apply {
            addView(previewPanel)
            addView(controlScroll)
        }
        root.addView(cameraBody, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })
        layoutCamera(resources.configuration)
        analysisRate = preferences.getInt("analysis_rate", 30).takeIf { it in analysisRates } ?: 30
        buildLiveControls(controls)
        liveSampler = LiveColorSampler(window, ::liveSource, ::showLiveColors)
        cameraPicker = Spinner(this)
        modePicker = Spinner(this).apply {
            setOptions(listOf("Quay thường", "High speed"), preferences.getInt("capture_mode", 0))
        }
        qualityPicker = Spinner(this)
        fpsPicker = Spinner(this)
        addPickerRow(controls, "Camera", cameraPicker, "Chế độ", modePicker, 6)
        addPickerRow(controls, "Độ phân giải", qualityPicker, "FPS quay", fpsPicker, 4)

        status = label("Đang mở camera…", 13f, Palette.muted).apply { minLines = 1 }
        controls.fill(status, top = 4)
        recordButton = action("Quay", true, ::handleRecord).apply { isEnabled = false }
        saveMp4Button = action("Lưu MP4", onClick = ::exportLatestClip)
        clipsButton = action("Clip đã quay", onClick = ::showClips)
        controls.fill(row().apply {
            share(recordButton, 52)
            share(saveMp4Button, 52, 8)
            share(clipsButton, 52, 8)
        }, top = 4)
        updateSaveButton()

        previewView.previewStreamState.observe(this) { state ->
            cameraXStreaming = state == PreviewView.StreamState.STREAMING
            if (capture != null) updateCameraXReadiness()
        }

        cameraPicker.onSelected { if (it != cameraIndex) selectCamera(it) }
        modePicker.onSelected { if (it != modeIndex) selectMode(it) }
        qualityPicker.onSelected { if (it != qualityIndex) selectQuality(it) }
        fpsPicker.onSelected { if (it != fpsIndex) selectFps(it) }
    }

    private fun layoutCamera(config: Configuration) {
        val wide = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        cameraBody.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        previewPanel.layoutParams = if (wide) LinearLayout.LayoutParams(0, -1, 1f)
            else LinearLayout.LayoutParams(-1, 0, 1f)
        controlScroll.layoutParams = if (wide) {
            LinearLayout.LayoutParams(dp(322), -1).apply { leftMargin = dp(14) }
        } else LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }

    private fun buildLiveControls(controls: LinearLayout) {
        val selector = Spinner(this).apply {
            contentDescription = "Tốc độ phân tích trực tiếp"
            setOptions(analysisRates.map { if (it == 0) "Tắt" else "$it FPS" }, analysisRates.indexOf(analysisRate))
        }
        liveSpeed = label("Đang chờ hình ảnh…", 11f, Palette.muted)
        controls.fill(row().apply {
            share(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                fill(label("Màu trực tiếp", 15f, bold = true))
                fill(liveSpeed)
            })
            addView(selector, LinearLayout.LayoutParams(dp(128), dp(42)))
        })
        val cells = row()
        liveValues = listOf("Đỏ" to Palette.red, "Xanh lá" to Palette.green,
            "Xanh dương" to Palette.blue, "Khác" to Palette.muted).mapIndexed { i, (name, color) ->
            val value = label("—", 15f, color, true).apply { gravity = Gravity.CENTER_HORIZONTAL }
            cells.share(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(Palette.panel, 8)
                setPadding(0, dp(4), 0, dp(4))
                fill(label(name, 11f, color).apply { gravity = Gravity.CENTER_HORIZONTAL })
                fill(value)
            }, left = if (i == 0) 0 else 5)
            value
        }
        controls.fill(cells)
        selector.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                val rate = analysisRates[position]
                if (rate == analysisRate) return
                analysisRate = rate
                preferences.edit().putInt("analysis_rate", rate).apply()
                clearLiveColors()
                liveSampler.setRate(rate)
            }

            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
        clearLiveColors()
    }

    private fun clearLiveColors() {
        liveSpeed.text = if (analysisRate == 0) "Đã tắt" else "Đang chờ hình ảnh…"
        liveValues.forEach { it.text = "—" }
    }

    private fun showLiveColors(colors: FrameColors, fps: Double?) {
        val values = listOf(colors.red, colors.green, colors.blue, colors.other)
        liveValues.forEachIndexed { index, text ->
            val value = String.format(Locale.getDefault(), "%.1f%%", values[index])
            if (text.text.toString() != value) text.text = value
        }
        val speed = fps?.let { String.format(Locale.getDefault(), "%.1f khung/s thực tế", it) }
            ?: "Đang đo trực tiếp"
        if (liveSpeed.text.toString() != speed) {
            liveSpeed.text = speed
            if (fps != null) Log.d("RgbCamera", "Live analysis: $speed; recording=$isRecording")
        }
    }

    private fun liveSource(): LiveColorSampler.Source? {
        if (!cameraReady || !hasWindowFocus()) return null
        val size = highSpeedSize
        if (size != null) {
            val texture = highSpeedTexture.surfaceTexture ?: return null
            val time = texture.timestamp
            val output = highSpeedSurface?.takeIf { it.isValid } ?: return null
            if (time == 0L) return null
            val camera = cameras.getOrNull(cameraIndex) ?: return null
            val rotation = camera.getSensorRotationDegrees(highSpeedTexture.display?.rotation ?: Surface.ROTATION_0)
            val rect = previewRegion(highSpeedTexture, size.width, size.height, rotation) ?: return null
            return LiveColorSampler.Source(rect, output, time)
        }
        val info = preview?.resolutionInfo ?: return null
        val crop = info.cropRect
        val rect = previewRegion(previewView, crop.width(), crop.height(), info.rotationDegrees) ?: return null
        return LiveColorSampler.Source(rect)
    }

    private fun previewRegion(view: View, imageWidth: Int, imageHeight: Int, rotation: Int): Rect? {
        if (view.width <= 0 || view.height <= 0 || imageWidth <= 0 || imageHeight <= 0) return null
        val swap = rotation % 180 != 0
        val width = if (swap) imageHeight else imageWidth
        val height = if (swap) imageWidth else imageHeight
        val scale = minOf(view.width.toDouble() / width, view.height.toDouble() / height)
        val drawWidth = (width * scale).roundToInt()
        val drawHeight = (height * scale).roundToInt()
        val position = IntArray(2)
        view.getLocationInWindow(position)
        val left = position[0] + (view.width - drawWidth) / 2
        val top = position[1] + (view.height - drawHeight) / 2
        return Rect(left, top, left + drawWidth, top + drawHeight)
    }

    private fun addPickerRow(root: LinearLayout, firstTitle: String, first: Spinner,
                             secondTitle: String, second: Spinner, top: Int) {
        fun field(title: String, spinner: Spinner) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val caption = label(title, 12f, Palette.muted, true)
            caption.labelFor = View.generateViewId().also { spinner.id = it }
            fill(caption)
            fill(spinner, 44)
        }
        root.fill(row().apply {
            share(field(firstTitle, first))
            share(field(secondTitle, second), left = 8)
        }, top = top)
    }

    private fun Spinner.onSelected(callback: (Int) -> Unit) {
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                if (!isRecording && !finalizing) callback(position)
            }

            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
    }

    private fun initializeCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isDestroyed) return@addListener
            try {
                provider = future.get()
                cameras = provider!!.availableCameraInfos.sortedBy {
                    when (it.lensFacing) {
                        CameraSelector.LENS_FACING_BACK -> 0
                        CameraSelector.LENS_FACING_FRONT -> 1
                        else -> 2
                    }
                }
                if (cameras.isEmpty()) {
                    showStatus("Không tìm thấy camera.")
                    return@addListener
                }
                val names = mapOf(
                    CameraSelector.LENS_FACING_BACK to "Camera sau",
                    CameraSelector.LENS_FACING_FRONT to "Camera trước",
                    CameraSelector.LENS_FACING_EXTERNAL to "Camera ngoài"
                )
                val available = cameras
                val rear = available.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                val logicalId = rear?.let { Camera2CameraInfo.from(it).cameraId }
                val physicalRear = logicalId?.let { id ->
                    val equivalent = runCatching {
                        HighSpeedFallback.equivalentPhysicalCameraIds(this, id)
                    }.getOrElse { error ->
                        Log.w("RgbCamera", "Could not query matching physical cameras", error)
                        emptyList()
                    }
                    available.firstOrNull {
                        it.lensFacing == CameraSelector.LENS_FACING_BACK &&
                            Camera2CameraInfo.from(it).cameraId in equivalent
                    }
                }
                var savedId = preferences.getString("camera_id", null)
                if (physicalRear != null) {
                    // Use the publicly exposed physical camera for the same main rear lens.
                    cameras = listOf(physicalRear) + available.filter { it !== rear && it !== physicalRear }
                    val physicalId = Camera2CameraInfo.from(physicalRear).cameraId
                    if (savedId == logicalId) savedId = physicalId
                    Log.i("RgbCamera", "Main rear lens uses camera $physicalId")
                }
                val selected = cameras.indexOfFirst { Camera2CameraInfo.from(it).cameraId == savedId }
                    .coerceAtLeast(0)
                val counts = mutableMapOf<Int, Int>()
                cameraPicker.setOptions(cameras.map { info ->
                    val facing = info.lensFacing
                    val count = counts.getOrDefault(facing, 0) + 1
                    counts[facing] = count
                    val name = names[facing] ?: "Camera"
                    if (count == 1) name else "$name $count"
                }, selected)
                selectCamera(selected)
            } catch (error: Exception) {
                cameraError("Không thể mở camera.", error)
            }
        }, mainExecutor)
    }

    private fun selectCamera(index: Int) {
        if (index !in cameras.indices) return
        cameraIndex = index
        preferences.edit().putString("camera_id", Camera2CameraInfo.from(cameras[index]).cameraId).apply()
        selectMode(if (modeIndex >= 0) modeIndex else preferences.getInt("capture_mode", 0))
    }

    private fun selectMode(index: Int) {
        val camera = cameras.getOrNull(cameraIndex) ?: return
        val lastQuality = qualityChoices.getOrNull(qualityIndex)
        modeIndex = index
        preferences.edit().putInt("capture_mode", index).apply()
        fallbackConfig = null
        val highSpeed = index == 1
        try {
            if (highSpeed) {
                val cameraId = Camera2CameraInfo.from(camera).cameraId
                fallbackConfig = runCatching { HighSpeedFallback.configurations(this, cameraId) }
                    .getOrElse { error ->
                        Log.w("RgbCamera", "Could not query constrained high-speed recording", error)
                        null
                    }
                if (fallbackConfigs.isNotEmpty()) {
                    qualityChoices = emptyList()
                    val sizes = fallbackConfigs.keys.toList()
                    val selected = sizes.indexOf(Size(1920, 1080)).coerceAtLeast(0)
                    qualityPicker.setOptions(sizes.map { "${it.width} × ${it.height}" }, selected)
                    selectQuality(selected)
                    return
                }
            }

            capabilitySource = Recorder.VIDEO_CAPABILITIES_SOURCE_CAMCORDER_PROFILE
            fun qualities() = (if (highSpeed) {
                Recorder.getHighSpeedVideoCapabilities(camera)
            } else {
                Recorder.getVideoCapabilities(camera, capabilitySource)
            })?.getSupportedQualities(DynamicRange.SDR).orEmpty()

            qualityChoices = qualities()
            if (!highSpeed && qualityChoices.isEmpty()) {
                capabilitySource = Recorder.VIDEO_CAPABILITIES_SOURCE_CODEC_CAPABILITIES
                qualityChoices = qualities()
            }
            if (qualityChoices.isEmpty()) {
                fpsChoices = emptyList()
                clearSession()
                qualityIndex = -1
                fpsIndex = -1
                qualityPicker.setOptions(listOf("—"))
                fpsPicker.setOptions(listOf("—"))
                updateControls()
                showStatus(if (highSpeed) "Camera này không hỗ trợ High speed." else "Camera này không hỗ trợ quay video.")
                return
            }
            val default = if (highSpeed) Quality.HD else Quality.FHD
            val selected = qualityChoices.indexOf(lastQuality).takeIf { it >= 0 }
                ?: qualityChoices.indexOf(default).coerceAtLeast(0)
            qualityPicker.setOptions(qualityChoices.map(::qualityLabel), selected)
            selectQuality(selected)
        } catch (error: Exception) {
            clearSession()
            cameraError("Không đọc được cấu hình video.", error)
        }
    }

    private fun selectQuality(index: Int) {
        if (fallbackConfigs.isNotEmpty()) {
            val rates = fallbackConfigs.values.elementAtOrNull(index) ?: return
            val old = fpsChoices.getOrNull(fpsIndex)?.upper
            qualityIndex = index
            fpsChoices = rates.map { Range(it.fps, it.fps) }
            val selected = rates.indexOfFirst { it.fps == (old ?: 120) }.coerceAtLeast(0)
            fpsPicker.setOptions(fpsChoices.map(::fpsLabel), selected)
            selectFallback(selected)
            return
        }
        val quality = qualityChoices.getOrNull(index) ?: return
        val camera = cameras.getOrNull(cameraIndex) ?: return
        val hadFps = fpsIndex in fpsChoices.indices
        val previousFps = fpsChoices.getOrNull(fpsIndex)
        qualityIndex = index
        try {
            val useCases = createUseCases(quality)
            fpsChoices = camera.getSupportedFrameRateRanges(session(useCases, null))
                .filter { modeIndex != 1 || it.upper >= 120 }
                .sortedWith(compareBy({ it.upper }, { it.lower != it.upper }, { it.lower }))
            if (modeIndex == 0) fpsChoices = fpsChoices + listOf(null)
            if (fpsChoices.isEmpty()) {
                clearSession()
                fpsIndex = -1
                fpsPicker.setOptions(listOf("—"))
                showStatus("Không có FPS tốc độ cao cho độ phân giải này.")
                return
            }
            val preferredFps = if (modeIndex == 1) 120 else 30
            val selected = fpsChoices.indexOf(previousFps).takeIf { hadFps && it >= 0 }
                ?: fpsChoices.indexOf(Range(preferredFps, preferredFps)).takeIf { it >= 0 }
                ?: fpsChoices.indexOfLast { it?.contains(preferredFps) == true }.takeIf { it >= 0 }
                ?: if (modeIndex == 0) fpsChoices.lastIndex else 0
            fpsPicker.setOptions(fpsChoices.map(::fpsLabel), selected)
            selectFps(selected)
        } catch (error: Exception) {
            clearSession()
            fpsIndex = -1
            fpsChoices = emptyList()
            fpsPicker.setOptions(listOf("—"))
            cameraError("Không tra được FPS cho cấu hình này.", error)
        }
    }

    private fun createUseCases(quality: Quality): Pair<Preview, VideoCapture<Recorder>> {
        val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
        val recorder = Recorder.Builder()
            .setVideoCapabilitiesSource(capabilitySource)
            .setQualitySelector(QualitySelector.from(quality))
            .build()
        val preview = Preview.Builder().setTargetRotation(rotation).build()
        val video = VideoCapture.Builder(recorder).setTargetRotation(rotation).build()
        return preview to video
    }

    private fun session(useCases: Pair<Preview, VideoCapture<Recorder>>, fps: Range<Int>?): SessionConfig {
        val (preview, video) = useCases
        if (modeIndex == 1) {
            val builder = HighSpeedVideoSessionConfig.Builder(video).setPreview(preview)
                .setSlowMotionEnabled(false)
            if (fps != null) builder.setFrameRateRange(fps)
            return builder.build()
        }
        val builder = SessionConfig.Builder(preview, video)
        if (fps != null) builder.setFrameRateRange(fps)
        return builder.build()
    }

    private fun selectFallback(index: Int, retries: Int = 1) {
        val camera = cameras.getOrNull(cameraIndex) ?: return
        val config = fallbackConfigs.entries.elementAtOrNull(qualityIndex) ?: return
        val cameraId = fallbackConfig?.cameraId ?: return
        val rate = config.value.getOrNull(index) ?: return
        fpsIndex = index
        val oldState = boundState
        val replacingCapture = oldState != null || fallback != null
        clearSession()
        previewView.visibility = View.GONE
        highSpeedSize = config.key
        highSpeedTexture.visibility = View.VISIBLE
        updateHighSpeedTransform()
        showStatus("Đang mở hình xem trước High speed…")
        lateinit var candidate: HighSpeedFallback
        candidate = HighSpeedFallback(
            this, cameraId, config.key, rate,
            rotation = { camera.getSensorRotationDegrees(cameraRecoveryView.display?.rotation ?: Surface.ROTATION_0) },
            onReady = { ready ->
                cameraReady = ready
                updateControls()
                if (ready) {
                    cancelCameraDeadline()
                    cameraRecoveryView.visibility = View.GONE
                    if (!isRecording && !finalizing) {
                        showStatus(fallbackResult ?: "Sẵn sàng · ${config.key.height}p · ${rate.fps} FPS")
                    }
                }
            },
            onError = { error ->
                cancelCameraDeadline()
                cameraReady = false
                updateControls()
                if (retries > 0 && cameraForeground && !isRecording && !finalizing) {
                    Log.w("RgbCamera", "Preview startup failed", error)
                    retryCamera(index, retries - 1, 1600)
                } else {
                    showCameraRecovery("High speed không trả hình. Thử lại hoặc chọn cấu hình khác.", error)
                }
            },
        )
        fallback = candidate
        candidate.setPreviewSurface(highSpeedSurface)
        awaitCameraRelease(oldState, if (replacingCapture) 600 else 0) {
            if (fallback === candidate) {
                setCameraDeadline(7000) {
                    if (fallback === candidate && !cameraReady) {
                        if (retries > 0) retryCamera(index, retries - 1, 1200)
                        else {
                            clearSession()
                            showCameraRecovery("High speed không trả hình. Thử lại hoặc chọn cấu hình khác.")
                        }
                    }
                }
                candidate.open()
            }
        }
    }

    private fun updateHighSpeedTransform() {
        val size = highSpeedSize ?: return
        val camera = cameras.getOrNull(cameraIndex) ?: return
        val rotation = camera.getSensorRotationDegrees(highSpeedTexture.display?.rotation ?: Surface.ROTATION_0)
        val width = highSpeedTexture.width.toFloat()
        val height = highSpeedTexture.height.toFloat()
        if (width <= 0 || height <= 0) return
        val swapped = rotation % 180 != 0
        val uprightWidth = if (swapped) size.height else size.width
        val uprightHeight = if (swapped) size.width else size.height
        val scale = minOf(width / uprightWidth, height / uprightHeight)
        highSpeedTexture.setTransform(Matrix().apply {
            setScale(size.width * scale / width, size.height * scale / height, width / 2, height / 2)
            postRotate(rotation.toFloat(), width / 2, height / 2)
        })
    }

    private fun selectFps(index: Int, retries: Int = 1) {
        if (fallbackConfigs.isNotEmpty()) {
            selectFallback(index, retries)
            return
        }
        if (index !in fpsChoices.indices) return
        val camera = cameras.getOrNull(cameraIndex) ?: return
        val quality = qualityChoices.getOrNull(qualityIndex) ?: return
        val cameraProvider = provider ?: return
        val oldState = boundState
        val switchingBackend = fallback != null
        val fps = fpsChoices[index]
        fpsIndex = index
        clearSession()
        showStatus("Đang áp dụng cấu hình…")
        val wait = if (oldState != null || switchingBackend) 450L else 0L
        awaitCameraRelease(oldState, wait) {
            try {
                val (newPreview, video) = createUseCases(quality)
                newPreview.setSurfaceProvider(previewView.surfaceProvider)
                val bound = cameraProvider.bindToLifecycle(this, camera.cameraSelector, session(newPreview to video, fps))
                preview = newPreview
                capture = video
                cameraXRetries = retries
                val state = bound.cameraInfo.cameraState
                boundState = state
                state.observe(this) { current ->
                    cameraXOpen = current.type == CameraState.Type.OPEN && current.error == null
                    updateCameraXReadiness()
                }
                watchCameraXPreview()
            } catch (error: Exception) {
                clearSession()
                showCameraRecovery("Camera không mở được cấu hình này. Thử lại hoặc đổi FPS.", error)
            }
        }
    }

    private fun awaitCameraRelease(previous: LiveData<CameraState>?, settleMs: Long, open: () -> Unit) {
        fun start() {
            cancelCameraDeadline()
            removeHandoffObserver()
            if (settleMs > 0) {
                val task = Runnable {
                    cameraRetry = null
                    if (cameraForeground) open()
                }
                cameraRetry = task
                cameraHandler.postDelayed(task, settleMs)
            } else if (cameraForeground) {
                open()
            }
        }

        if (previous == null || previous.value?.type == CameraState.Type.CLOSED) {
            start()
            return
        }
        val observer = Observer<CameraState> { current ->
            if (current.type == CameraState.Type.CLOSED) start()
        }
        handoff = previous to observer
        setCameraDeadline(3000) {
            clearSession()
            showCameraRecovery("Camera cũ chưa đóng. Bấm Mở lại camera để thử tiếp.")
        }
        previous.observe(this, observer)
    }

    private fun watchCameraXPreview() {
        val video = capture ?: return
        if (!cameraForeground || cameraDeadline != null || cameraReady || isRecording || finalizing) return
        val index = fpsIndex
        setCameraDeadline(5000) {
            if (capture !== video || cameraReady || isRecording || finalizing) return@setCameraDeadline
            if (cameraXRetries > 0) {
                retryCamera(index, cameraXRetries - 1, 600)
            } else {
                val errorCode = boundState?.value?.error?.code
                clearSession()
                val detail = if (errorCode == null) "Camera không trả hình." else "Camera báo lỗi ($errorCode)."
                showCameraRecovery("$detail Thử mở lại hoặc chọn camera khác.")
            }
        }
    }

    private fun retryCamera(index: Int, retries: Int, delayMs: Long) {
        val previous = boundState
        clearSession()
        showStatus("Camera chưa trả hình. Đang thử mở lại…")
        awaitCameraRelease(previous, delayMs) { selectFps(index, retries) }
    }

    private fun updateCameraXReadiness() {
        if (capture == null) return
        cameraReady = cameraForeground && cameraXOpen && cameraXStreaming
        updateControls()
        if (!cameraReady) {
            watchCameraXPreview()
            return
        }
        cancelCameraDeadline()
        cameraXRetries = 1
        cameraRecoveryView.visibility = View.GONE
        val quality = qualityChoices.getOrNull(qualityIndex) ?: return
        if (!isRecording && !finalizing) {
            showStatus("Sẵn sàng · ${qualityLabel(quality)} · ${fpsLabel(fpsChoices[fpsIndex])}")
        }
    }

    private fun setCameraDeadline(delayMs: Long, expired: () -> Unit) {
        cancelCameraDeadline()
        val task = Runnable {
            cameraDeadline = null
            if (cameraForeground) expired()
        }
        cameraDeadline = task
        cameraHandler.postDelayed(task, delayMs)
    }

    private fun cancelCameraDeadline() {
        cameraDeadline?.let(cameraHandler::removeCallbacks)
        cameraDeadline = null
    }

    private fun removeHandoffObserver() {
        handoff?.let { (state, observer) -> state.removeObserver(observer) }
        handoff = null
    }

    private fun cancelCameraWork() {
        cancelCameraDeadline()
        removeHandoffObserver()
        cameraRetry?.let(cameraHandler::removeCallbacks)
        cameraRetry = null
    }

    private fun showCameraRecovery(message: String, error: Exception? = null) {
        showStatus(message)
        cameraRecoveryView.visibility = View.VISIBLE
        if (error != null) Log.w("RgbCamera", message, error)
    }

    private fun clearSession() {
        cancelCameraWork()
        fallbackResult = null
        liveSampler.reset()
        clearLiveColors()
        fallback?.close()
        fallback = null
        cameraRecoveryView.visibility = View.GONE
        highSpeedTexture.visibility = View.GONE
        highSpeedSize = null
        lastPreviewRecording = null
        previewView.visibility = View.VISIBLE
        boundState?.removeObservers(this)
        boundState = null
        cameraReady = false
        cameraXOpen = false
        cameraXStreaming = false
        provider?.unbindAll()
        preview = null
        capture = null
        updateControls()
    }

    @SuppressLint("MissingPermission")
    private fun handleRecord() {
        if (isRecording) {
            stopRecording()
            return
        }
        if (!cameraReady || finalizing) return
        val name = SimpleDateFormat("'RGB_'yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(Date())
        val target = File(clipsDirectory(), "$name.mp4")
        val pending = File(clipsDirectory(), "$name.mp4.part")
        val fps = fpsLabel(fpsChoices[fpsIndex])
        try {
            val directory = clipsDirectory()
            check(directory.isDirectory || directory.mkdirs())
            val highSpeedRecorder = fallback
            if (highSpeedRecorder != null) {
                fallbackResult = null
                fallbackRecording = true
                updateControls()
                showStatus("Đang quay · $fps")
                highSpeedRecorder.start(pending) { error ->
                    fallbackRecording = false
                    if (error != null) {
                        fallbackResult = "Không lưu được clip High speed ở $fps."
                    }
                    completeClip(pending, target, error == null, error, fallbackResult)
                }
                return
            }
            val current = capture ?: return
            recording = current.output.prepareRecording(this, FileOutputOptions.Builder(pending).build())
                .start(mainExecutor) { event ->
                    when (event) {
                        is VideoRecordEvent.Start -> {
                            if (!finalizing) showStatus("Đang quay · $fps")
                        }
                        is VideoRecordEvent.Status -> {
                            if (!finalizing) {
                                val seconds = event.recordingStats.recordedDurationNanos / 1_000_000_000
                                showStatus("Đang quay · ${seconds}s · $fps")
                            }
                        }
                        is VideoRecordEvent.Finalize -> {
                            recording = null
                            val saved = !event.hasError() ||
                                event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE
                            completeClip(pending, target, saved, event.cause ?: if (!saved) {
                                IllegalStateException("CameraX error ${event.error}")
                            } else null)
                        }
                    }
                }
            showStatus("Đang bắt đầu quay…")
            updateControls()
        } catch (error: Exception) {
            pending.delete()
            cameraError("Không bắt đầu quay được.", error)
        }
    }

    private fun completeClip(pending: File, target: File, saved: Boolean, error: Throwable?,
                             message: String? = null) {
        finalizing = false
        if (saved && pending.length() > 0L && pending.renameTo(target)) {
            latestClip = target
            showStatus("Đã quay xong.")
        } else {
            pending.delete()
            showStatus(message ?: "Không lưu được video. Hãy thử quay lại.")
            Log.w("RgbCamera", "Recording failed", error)
        }
        updateControls()
    }

    private fun stopRecording() {
        if (finalizing) return
        finalizing = true
        showStatus("Đang lưu video…")
        if (fallbackRecording) fallback?.stop() else recording?.stop()
        updateControls()
    }

    private fun updateControls() {
        val idle = !isRecording && !finalizing
        recordButton.isEnabled = !finalizing && (isRecording || cameraReady && (capture != null || fallback != null))
        recordButton.text = when {
            finalizing -> "Đang lưu…"
            isRecording -> "Dừng"
            else -> "Quay"
        }
        clipsButton.isEnabled = idle
        updateSaveButton()
        cameraPicker.isEnabled = idle && cameras.isNotEmpty()
        modePicker.isEnabled = idle && cameras.isNotEmpty()
        qualityPicker.isEnabled = idle && (qualityChoices.isNotEmpty() || fallbackConfigs.isNotEmpty())
        fpsPicker.isEnabled = idle && fpsChoices.isNotEmpty() && fpsIndex >= 0
    }

    private fun showStatus(message: String) {
        if (status.text.toString() != message) status.text = message
    }

    private fun cameraError(message: String, error: Exception) {
        Log.w("RgbCamera", message, error)
        showStatus(message)
    }

    private fun clipsDirectory() = File(filesDir, "clips")

    private fun recordedClips() =
        clipsDirectory().listFiles().orEmpty().filter { it.extension == "mp4" && it.length() > 0 }

    private fun updateSaveButton() {
        saveMp4Button.visibility = if (latestClip != null) View.VISIBLE else View.GONE
        saveMp4Button.isEnabled = !isRecording && !finalizing && pendingExport == null && !exportingMp4
        saveMp4Button.text = if (exportingMp4) "Đang lưu…" else "Lưu MP4"
    }

    private fun exportLatestClip() {
        val source = latestClip ?: return
        pendingExport = source
        updateSaveButton()
        try {
            saveVideo.launch(source.name)
        } catch (error: ActivityNotFoundException) {
            pendingExport = null
            updateSaveButton()
            cameraError("Không mở được trình chọn nơi lưu.", error)
        }
    }

    private fun showClips() {
        val files = recordedClips().sortedByDescending { it.name }
        val dialog = AlertDialog.Builder(this).setTitle("Clip đã quay")
            .setNegativeButton("Đóng", null)
            .setNeutralButton("Mở MP4…") { _, _ -> openVideo.launch(arrayOf("video/mp4")) }
        if (files.isEmpty()) dialog.setMessage("Chưa có clip.")
        else dialog.setItems(files.map { it.name }.toTypedArray()) { _, index -> openClip(files[index]) }
        dialog.show()
    }

    private fun openClip(file: File) {
        startActivity(Intent(this, ReviewActivity::class.java).putExtra("clip", file.name))
    }

    private fun qualityLabel(quality: Quality) = when (quality) {
        Quality.UHD -> "4K"
        Quality.FHD -> "1080p"
        Quality.HD -> "720p"
        Quality.SD -> "480p"
        else -> quality.toString()
    }

    private fun fpsLabel(fps: Range<Int>?) = when {
        fps == null -> "Tự động"
        fps.lower == fps.upper -> "${fps.upper} FPS"
        else -> "${fps.lower}–${fps.upper} FPS"
    }
}
