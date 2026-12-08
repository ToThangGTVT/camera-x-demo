package vn.cameratools.rgb

import android.app.Activity
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.OutputStream
import java.util.concurrent.Executors

private val documentExports = Executors.newSingleThreadExecutor()

internal fun Activity.writeDocument(uri: Uri, write: (OutputStream) -> Unit, onComplete: (Boolean) -> Unit) {
    val resolver = applicationContext.contentResolver
    // The document picker creates an empty destination before returning to the app.
    documentExports.execute {
        val saved = try {
            val stream = resolver.openOutputStream(uri, "wt") ?: error("Không mở được file.")
            stream.use { raw ->
                val output = CountedOutput(raw)
                write(output)
                output.flush()
                check(output.bytes > 0L) { "File xuất không có dữ liệu." }
            }
            true
        } catch (error: Exception) {
            Log.w("RgbCamera", "Export failed", error)
            runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            false
        }
        runOnUiThread { onComplete(saved) }
    }
}

private class CountedOutput(private val output: OutputStream) : OutputStream() {
    var bytes = 0L
        private set

    override fun write(value: Int) {
        output.write(value)
        bytes++
    }

    override fun write(buffer: ByteArray, offset: Int, count: Int) {
        output.write(buffer, offset, count)
        bytes += count
    }

    override fun flush() = output.flush()
}
