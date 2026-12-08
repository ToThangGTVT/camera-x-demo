package vn.cameratools.rgb

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

internal object Palette {
    val background = Color.rgb(14, 21, 29)
    val panel = Color.rgb(23, 36, 48)
    val text = Color.rgb(239, 246, 252)
    val muted = Color.rgb(162, 184, 201)
    val green = Color.rgb(120, 225, 194)
    val red = Color.rgb(255, 126, 132)
    val blue = Color.rgb(130, 182, 255)
}

internal fun Context.dp(value: Int): Int = (resources.displayMetrics.density * value).roundToInt()

internal fun Context.rounded(color: Int, radius: Int = 12) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
}

internal fun ComponentActivity.screen(): LinearLayout {
    enableEdgeToEdge()
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Palette.background)
    }
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
        val safe = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        view.setPadding(safe.left + dp(18), safe.top + dp(10), safe.right + dp(18), safe.bottom + dp(10))
        insets
    }
    setContentView(root)
    return root
}

internal fun Context.label(value: String, size: Float = 14f, color: Int = Palette.text, bold: Boolean = false) =
    TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

internal fun Context.action(value: String, primary: Boolean = false, onClick: () -> Unit) =
    Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 14f
        setPadding(dp(6), 0, dp(6), 0)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        backgroundTintList = ColorStateList.valueOf(if (primary) Palette.green else Palette.panel)
        setTextColor(if (primary) Palette.background else Palette.text)
        setOnClickListener { onClick() }
    }

internal fun Context.row() = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

internal fun LinearLayout.fill(view: View, height: Int = -2, top: Int = 0) {
    addView(view, LinearLayout.LayoutParams(-1, if (height < 0) height else context.dp(height)).apply {
        topMargin = context.dp(top)
    })
}

internal fun LinearLayout.share(view: View, height: Int = -2, left: Int = 0) {
    addView(view, LinearLayout.LayoutParams(0, if (height < 0) height else context.dp(height), 1f).apply {
        leftMargin = context.dp(left)
    })
}

internal fun Spinner.setOptions(labels: List<String>, selected: Int = 0) {
    adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, labels).apply {
        setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    }
    if (labels.isNotEmpty()) setSelection(selected.coerceIn(labels.indices), false)
}
