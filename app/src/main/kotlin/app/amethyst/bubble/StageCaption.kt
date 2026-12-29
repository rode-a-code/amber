package app.amethyst.bubble

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import app.amethyst.core.bubble.Box
import app.amethyst.core.bubble.MessagePlacement
import app.amethyst.core.bubble.Screen
import app.amethyst.ui.theme.AmberColors
import kotlin.math.roundToInt

/**
 * The bubble's caption while a dictation waits for its text: what is going on just now, in the
 * phone's language ("Loading model on server…"), in a small pill beside the bubble with a dot
 * that says where the work is done - the phone's green or the server's amber.
 *
 * Its own overlay, not the [app.amethyst.accessibility.MessagePill]: that one queues its
 * messages and has each spoken like a toast, and a caption that changes with every stage would
 * talk over the user and wait its turn. This one shows at once, follows the bubble, takes no
 * touch and no focus, and is not announced - the bubble's own state says that sayEmber is
 * working. Main thread, like the bubble.
 */
class StageCaption(private val service: AccessibilityService, private val dark: () -> Boolean) {

    private var view: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var label: TextView? = null

    /** The dot's own shape, coloured by where the work is done. */
    private var dot: GradientDrawable? = null

    /** What the caption says; null while none is wanted. */
    private var caption: String? = null

    /** Whether the bubble is on screen: the caption only ever shows with it. */
    private var bubbleShown = false

    /** The screen and the bubble's frame as last told ([move]). */
    private var screen: Screen? = null
    private var bubble: Box? = null

    private val windows: WindowManager? get() = service.getSystemService(WindowManager::class.java)

    /**
     * The caption says [text] now; null takes it away. [onPhone]: the work is done on the
     * phone (green dot), on a server (amber), or not known yet.
     */
    fun show(text: String?, onPhone: Boolean?) {
        if (text == null) {
            caption = null
            apply()
            return
        }
        // A view just made after remove() is blank: its label and dot are set again too.
        val changed = caption != text || view == null
        caption = text
        val pill = view ?: newView().also { attach(it) } ?: return
        if (changed) {
            label?.text = text
            dot?.setColor(if (onPhone == true) PHONE else AmberColors.of(dark()).primary.toArgb())
        }
        apply()
        relayout()
    }

    /** The bubble moved, the screen turned or the bubble came back: placed again beside its frame. */
    fun move(screen: Screen, bubble: Box?) {
        if (screen == this.screen && bubble == this.bubble) return
        this.screen = screen
        this.bubble = bubble
        relayout()
    }

    /** Whether the bubble is on screen; the caption follows it. */
    fun bubbleShown(shown: Boolean) {
        bubbleShown = shown
        apply()
    }

    /** Off at once - the service is going, or the bubble is detached. */
    fun remove() {
        val pill = view ?: return
        view = null
        params = null
        label = null
        dot = null
        runCatching { windows?.removeView(pill) }
    }

    private fun apply() {
        view?.visibility = if (caption != null && bubbleShown) View.VISIBLE else View.INVISIBLE
    }

    private fun attach(pill: LinearLayout): Boolean {
        val windows = windows ?: return false
        val layout = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Plain screen coordinates, as the bubble's and the message pill's.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        pill.visibility = View.INVISIBLE
        return try {
            windows.addView(pill, layout)
            view = pill
            params = layout
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not show the caption", e)
            view = null
            false
        }
    }

    /** Measures the pill for the screen as it is and puts it where it belongs, if that is not where it is. */
    private fun relayout() {
        val pill = view ?: return
        if (caption == null) return
        val layout = params ?: return
        val area = screen ?: Screen(service.resources.displayMetrics.widthPixels, service.resources.displayMetrics.heightPixels)
        val maxWidth = MessagePlacement.maxWidth(area, dp(MARGIN_DP), dp(MAX_WIDTH_DP))
        pill.measure(
            View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val (x, y) = MessagePlacement.beside(area, pill.measuredWidth, pill.measuredHeight, dp(GAP_DP), bubble)
        if (x == layout.x && y == layout.y && layout.width == pill.measuredWidth && layout.height == pill.measuredHeight) return
        layout.x = x
        layout.y = y
        layout.width = pill.measuredWidth
        layout.height = pill.measuredHeight
        runCatching { windows?.updateViewLayout(pill, layout) }.onFailure { Log.w(TAG, "could not move the caption", it) }
    }

    private fun newView(): LinearLayout = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(PADDING_H_DP), dp(PADDING_V_DP), dp(PADDING_H_DP), dp(PADDING_V_DP))
        val colors = AmberColors.of(dark())
        background = GradientDrawable().apply {
            cornerRadius = dp(CORNER_DP).toFloat()
            setColor((if (colors.dark) colors.elevated else colors.surface).toArgb())
            setStroke(dp(1), colors.outline.toArgb())
        }
        // The caption is the bubble's, and the bubble's state says that sayEmber works: the
        // pill itself is nothing to a screen reader.
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        dot = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(colors.primary.toArgb()) }
        addView(View(service).apply { background = this@StageCaption.dot }, LinearLayout.LayoutParams(dp(DOT_DP), dp(DOT_DP)))
        label = TextView(service).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TEXT_SP)
            setTextColor(colors.text.toArgb())
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(DOT_GAP_DP), 0, 0, 0)
        }.also { addView(it) }
    }

    private fun dp(value: Int): Int = (value * service.resources.displayMetrics.density).roundToInt()

    private companion object {
        const val TAG = "Embersay"

        /** The phone's own colour, as the trust badge has it (AmberColors.trustOnDevice): the bubble follows no theme. */
        const val PHONE = 0xFF6CCB8F.toInt()

        const val TEXT_SP = 13f
        const val PADDING_H_DP = 12
        const val PADDING_V_DP = 7
        const val CORNER_DP = 16
        const val MARGIN_DP = 16
        const val MAX_WIDTH_DP = 260
        const val GAP_DP = 8
        const val DOT_DP = 8
        const val DOT_GAP_DP = 8
    }
}
