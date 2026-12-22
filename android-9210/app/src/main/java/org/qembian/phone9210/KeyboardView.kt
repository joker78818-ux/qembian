package org.qembian.phone9210

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View

/** The 9210's drawn keyboards: the command/application buttons and the inner QWERTY (Keys.kt's
 *  BUTTON_ROWS + KEY_ROWS), one touch target per key. A finger keeps its key until it lifts
 *  ([onKey] down on the way in, up on the way out, per pointer); latched modifiers
 *  ([latched]) paint pressed. Drawing and hit-testing only: what a press means is
 *  SoftKeyController's (Keys.kt, unit-tested there). */
class KeyboardView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    var rows: List<List<SoftKey>> = BUTTON_ROWS + KEY_ROWS
    var onKey: ((SoftKey, Boolean) -> Unit)? = null
    var latched: (String) -> Boolean = { false }

    private val cells = mutableListOf<Pair<RectF, SoftKey>>()
    private val downPointers = mutableMapOf<Int, SoftKey>()
    private val downKeys = mutableSetOf<SoftKey>()
    private val density = resources.displayMetrics.density
    private val gap = 3f * density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF101216.toInt() }
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A2F36.toInt() }
    private val keyDownPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2E7D9E.toInt() }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 14f * density
        isFakeBoldText = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        layoutCells()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // a throw here is on the UI thread and would take the app down: drawing must never crash
        try {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
            layoutCells()
            for ((r, key) in cells) {
                val pressed = key in downKeys ||
                    (key.kind == KeyKind.MODIFIER && latched(key.qcode))
                canvas.drawRoundRect(r, 2 * gap, 2 * gap, if (pressed) keyDownPaint else keyPaint)
                val ty = r.centerY() - (textPaint.fontMetrics.ascent + textPaint.descent()) / 2
                canvas.drawText(key.label, r.centerX(), ty, textPaint)
            }
        } catch (t: Throwable) {
            Log.e("qembian9210", "drawing the keyboards failed", t)
        }
    }

    /** Cell rectangles for the current size: rows share the height, keys share the width by weight. */
    private fun layoutCells() {
        cells.clear()
        if (width == 0 || height == 0) return
        val rowH = height / rows.size.toFloat()
        rows.forEachIndexed { ri, row ->
            val totalW = row.sumOf { it.weight.toDouble() }.toFloat()
            var x = gap
            val availW = width - 2 * gap
            for (key in row) {
                val w = availW * key.weight / totalW
                cells += RectF(x, ri * rowH + gap, x + w - gap, (ri + 1) * rowH - gap) to key
                x += w
            }
        }
    }

    private fun keyAt(x: Float, y: Float): SoftKey? =
        cells.firstOrNull { it.first.contains(x, y) }?.second

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                keyAt(e.getX(i), e.getY(i))?.let { k ->
                    downPointers[e.getPointerId(i)] = k
                    downKeys += k
                    onKey?.invoke(k, true)
                    postInvalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val i = e.actionIndex
                downPointers.remove(e.getPointerId(i))?.let { k ->
                    downKeys -= k
                    onKey?.invoke(k, false)
                    postInvalidate()
                }
            }
        }
        return true
    }
}
