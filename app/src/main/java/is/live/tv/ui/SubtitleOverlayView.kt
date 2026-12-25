package `is`.live.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import `is`.live.tv.data.model.SubtitleBgStyle
import `is`.live.tv.data.model.SubtitleColor
import `is`.live.tv.data.model.SubtitleEdgeStyle
import `is`.live.tv.data.model.SubtitleSize

/**
 * Lightweight broadcast-grade subtitle renderer with configurable size, color,
 * background pill style, glyph outline/drop shadow, and clean per-line layout.
 */
class SubtitleOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var lines: List<String> = emptyList()
    private var sizePreset: SubtitleSize = SubtitleSize.NORMAL
    private var colorPreset: SubtitleColor = SubtitleColor.WHITE
    private var bgStyle: SubtitleBgStyle = SubtitleBgStyle.SEMI_BLACK
    private var edgeStyle: SubtitleEdgeStyle = SubtitleEdgeStyle.SHADOW

    private val density = context.resources.displayMetrics.density
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private var layout: StaticLayout? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        applyStyle(sizePreset, colorPreset, bgStyle, edgeStyle)
    }

    fun applyStyle(
        size: SubtitleSize,
        color: SubtitleColor,
        bg: SubtitleBgStyle,
        edge: SubtitleEdgeStyle
    ) {
        sizePreset = size
        colorPreset = color
        bgStyle = bg
        edgeStyle = edge

        val sp = size.sp
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
        textPaint.textSize = px
        textPaint.color = color.argb
        strokePaint.textSize = px
        strokePaint.color = Color.BLACK
        strokePaint.strokeWidth = (2.6f * density).coerceAtLeast(2f)

        when (edge) {
            SubtitleEdgeStyle.SHADOW -> textPaint.setShadowLayer(4f * density, 1.5f * density, 1.5f * density, Color.argb(230, 0, 0, 0))
            SubtitleEdgeStyle.OUTLINE, SubtitleEdgeStyle.NONE -> textPaint.clearShadowLayer()
        }
        bgPaint.color = bg.argb
        rebuildLayout()
        requestLayout()
        invalidate()
    }

    fun setLines(newLines: List<String>) {
        if (lines == newLines) return
        lines = newLines
        rebuildLayout()
        requestLayout()
        invalidate()
    }

    fun clear() {
        if (lines.isEmpty()) return
        lines = emptyList()
        layout = null
        requestLayout()
        invalidate()
    }

    private fun availableTextWidth(): Int {
        val parentW = (parent as? View)?.width ?: resources.displayMetrics.widthPixels
        val maxW = (parentW * 0.84f).toInt()
        val hPad = (28f * density).toInt()
        return (maxW - hPad).coerceAtLeast(120)
    }

    private fun rebuildLayout() {
        val joined = lines.joinToString("\n").trim()
        if (joined.isEmpty()) {
            layout = null
            return
        }
        val maxW = availableTextWidth()
        val longest = lines.maxOfOrNull { textPaint.measureText(it) } ?: 0f
        val targetW = kotlin.math.ceil(longest + 8f * density).toInt().coerceIn(40, maxW)
        layout = StaticLayout.Builder.obtain(joined, 0, joined.length, textPaint, targetW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(2f * density, 1.08f)
            .setIncludePad(false)
            .build()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val sl = layout
        if (sl == null) {
            setMeasuredDimension(0, 0)
            return
        }
        val hPad = (24f * density).toInt()
        val vPad = (14f * density).toInt()
        setMeasuredDimension(sl.width + hPad, sl.height + vPad)
    }

    override fun onDraw(canvas: Canvas) {
        val sl = layout ?: return
        val linePadX = 10f * density
        val linePadY = 3.5f * density
        val corner = 6f * density
        val baseX = (width - sl.width) / 2f
        val baseY = (height - sl.height) / 2f

        if (bgStyle != SubtitleBgStyle.NONE) {
            for (i in 0 until sl.lineCount) {
                val left = baseX + sl.getLineLeft(i) - linePadX
                val right = baseX + sl.getLineRight(i) + linePadX
                if (right - left <= linePadX * 2f + 2f) continue
                val top = baseY + sl.getLineTop(i) - linePadY
                val bottom = baseY + sl.getLineBottom(i) + linePadY
                rect.set(left, top, right, bottom)
                canvas.drawRoundRect(rect, corner, corner, bgPaint)
            }
        }

        canvas.save()
        canvas.translate(baseX, baseY)
        if (edgeStyle == SubtitleEdgeStyle.OUTLINE) {
            val outlineLayout = StaticLayout.Builder.obtain(sl.text, 0, sl.text.length, strokePaint, sl.width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(2f * density, 1.08f)
                .setIncludePad(false)
                .build()
            outlineLayout.draw(canvas)
        }
        sl.draw(canvas)
        canvas.restore()
    }
}
