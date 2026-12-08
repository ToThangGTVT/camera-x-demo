package vn.cameratools.rgb

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.roundToInt

class ReviewActivity : ComponentActivity() {
    private lateinit var clip: Uri
    private lateinit var clipName: String
    private lateinit var analyzer: FrameAnalysis
    private lateinit var image: ImageView
    private lateinit var summary: TextView
    private lateinit var exportStatus: TextView
    private lateinit var position: TextView
    private lateinit var colors: List<TextView>
    private lateinit var slider: SeekBar
    private lateinit var progress: ProgressBar
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var csvButton: Button
    private lateinit var frameButton: Button

    private val worker = Executors.newSingleThreadExecutor()

    private var report: FrameReport? = null
    private var selected = 0
    private var exportIndex = 0
    private var frameRequest: Future<*>? = null
    private var requestNumber = 0
    private var visibleFrame: Bitmap? = null

    private val saveVideo = registerForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        if (uri != null) saveTo(uri, "Đã lưu MP4.") { output ->
            checkNotNull(contentResolver.openInputStream(clip)).use { it.copyTo(output) }
        }
    }
    private val saveCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val current = report
        if (uri != null) saveTo(uri, "Đã lưu CSV.") { output ->
            val data = current ?: analyzer.analyze { _, _ -> }
            output.bufferedWriter(Charsets.UTF_8).use(data::writeCsv)
        }
    }
    private val saveFrame = registerForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        val index = exportIndex
        if (uri != null) saveTo(uri, "Đã lưu ảnh khung hình.") { output ->
            val frame = analyzer.frame(index)
            try {
                check(frame.compress(Bitmap.CompressFormat.JPEG, 95, output))
            } finally {
                frame.recycle()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val imported = intent.data?.takeIf { it.scheme == "content" }
        if (imported != null) {
            clip = imported
            val name = runCatching {
                contentResolver.query(imported, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.getOrNull()
            clipName = name?.let { File(it).name }?.takeIf { it.isNotBlank() } ?: "RGB_video.mp4"
        } else {
            val fileName = intent.getStringExtra("clip").orEmpty()
            val file = File(File(filesDir, "clips"), fileName)
            if (!Regex("RGB_[0-9_]+\\.mp4").matches(fileName) || !file.isFile) {
                finish()
                return
            }
            clip = Uri.fromFile(file)
            clipName = fileName
        }
        selected = savedInstanceState?.getInt("frame") ?: 0
        exportIndex = savedInstanceState?.getInt("exportIndex") ?: 0
        analyzer = FrameAnalysis(applicationContext, clip)
        buildUi()
        analyze()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("frame", selected)
        outState.putInt("exportIndex", exportIndex)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        if (::image.isInitialized) {
            image.setImageDrawable(null)
            visibleFrame?.recycle()
        }
        super.onDestroy()
    }

    private fun buildUi() {
        val root = screen()
        val back = action("‹ Camera", onClick = ::finish)
        root.fill(row().apply {
            share(label("Khung hình", 27f, bold = true))
            addView(back, LinearLayout.LayoutParams(dp(94), dp(48)))
        })
        summary = label("Đang đọc video…", 13f, Palette.muted)
        root.fill(summary)
        exportStatus = label("", 13f, Palette.green).apply { visibility = android.view.View.GONE }
        root.fill(exportStatus)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        root.fill(progress, 7, 5)

        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Khung hình từ video"
        }
        val panel = FrameLayout(this).apply {
            background = rounded(Color.BLACK, 16)
            clipToOutline = true
            addView(image, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(panel, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })

        position = label("—", 15f, bold = true)
        root.fill(position, top = 8)
        slider = SeekBar(this).apply {
            isEnabled = false
            contentDescription = "Chọn khung hình"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onProgressChanged(seekBar: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser) showFrame(value)
                }
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        }
        root.fill(slider, 42)

        val colorRow = row()
        colors = listOf("Đỏ" to Palette.red, "Xanh lá" to Palette.green, "Xanh dương" to Palette.blue,
            "Khác" to Palette.muted).mapIndexed { index, (name, tint) ->
            val value = label("—", 15f, tint, true)
            colorRow.share(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(7), dp(6), dp(4), dp(6))
                background = rounded(Palette.panel, 8)
                fill(label(name, 11f, tint))
                fill(value)
            }, left = if (index == 0) 0 else 5)
            value
        }
        root.fill(colorRow)
        previous = action("‹ Trước") { showFrame(selected - 1) }.apply { isEnabled = false }
        next = action("Sau ›") { showFrame(selected + 1) }.apply { isEnabled = false }
        root.fill(row().apply {
            share(previous, 45)
            share(next, 45, 6)
        }, top = 4)
        csvButton = action("Lưu CSV", true) {
            saveCsv.launch(clipName.substringBeforeLast(".") + ".csv")
        }.apply { isEnabled = false }
        frameButton = action("Lưu ảnh") {
            exportIndex = selected
            saveFrame.launch("${clipName.substringBeforeLast(".")}_frame_${exportIndex + 1}.jpg")
        }.apply { isEnabled = false }
        root.fill(row().apply {
            share(action("Lưu MP4") { saveVideo.launch(clipName) }, 49)
            share(frameButton, 49, 6)
            share(csvButton, 49, 6)
        })
    }

    private fun analyze() {
        progress.isIndeterminate = true
        worker.submit {
            try {
                val result = analyzer.analyze { done, total ->
                    runOnUiThread {
                        if (!isDestroyed) {
                            summary.text = "Đang phân tích $done / $total khung hình…"
                            progress.isIndeterminate = false
                            progress.max = total
                            progress.progress = done
                        }
                    }
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    report = result
                    val count = result.colors.size
                    val rate = result.averageFps?.let { " · ${String.format(Locale.ROOT, "%.1f", it)} FPS TB" }.orEmpty()
                    summary.text = "${result.resolution} · $count khung hình$rate"
                    progress.visibility = android.view.View.GONE
                    slider.max = count - 1
                    slider.isEnabled = count > 1
                    csvButton.isEnabled = true
                    frameButton.isEnabled = true
                    showFrame(selected.coerceIn(result.colors.indices))
                }
            } catch (_: CancellationException) {
                // Leaving the review cancels analysis between batches.
            } catch (error: Exception) {
                Log.w("RgbCamera", "Frame analysis failed", error)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    progress.visibility = android.view.View.GONE
                    summary.text = error.message ?: "Không phân tích được video."
                }
            }
        }
    }

    private fun showFrame(index: Int) {
        val current = report ?: return
        val values = current.colors.getOrNull(index) ?: return
        selected = index
        slider.progress = index
        previous.isEnabled = index > 0
        next.isEnabled = index < current.colors.lastIndex
        val pts = current.timestampsUs?.get(index)?.let {
            " · ${String.format(Locale.ROOT, "%.3f", it / 1_000_000.0)} s"
        }.orEmpty()
        position.text = "Khung ${index + 1} / ${current.colors.size}$pts"
        listOf(values.red, values.green, values.blue, values.other).forEachIndexed { i, value ->
            colors[i].text = String.format(Locale.ROOT, "%.1f%%", value)
        }

        image.setImageDrawable(null)
        visibleFrame?.recycle()
        visibleFrame = null
        val request = ++requestNumber
        frameRequest?.cancel(false)
        frameRequest = worker.submit {
            try {
                val bitmap = analyzer.frame(index)
                val size = maxOf(bitmap.width, bitmap.height)
                val display = if (size > 1080) {
                    val scale = 1080.0 / size
                    Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                        (bitmap.height * scale).roundToInt().coerceAtLeast(1), true).also { scaled ->
                        if (scaled !== bitmap) bitmap.recycle()
                    }
                } else bitmap
                runOnUiThread {
                    if (isDestroyed || request != requestNumber) display.recycle()
                    else {
                        visibleFrame = display
                        image.setImageBitmap(display)
                    }
                }
            } catch (error: Exception) {
                Log.w("RgbCamera", "Frame preview failed", error)
                runOnUiThread {
                    if (!isDestroyed && request == requestNumber) {
                        Toast.makeText(this, "Không hiện được ảnh khung hình.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun saveTo(uri: Uri, success: String, write: (OutputStream) -> Unit) {
        exportStatus.visibility = android.view.View.VISIBLE
        exportStatus.text = "Đang ghi file…"
        writeDocument(uri, write) { saved ->
            if (!isDestroyed) {
                val message = if (saved) success else "Không lưu được file."
                exportStatus.text = message
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
