package vn.tung.facedemo

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.min

/** Draws face boxes and labels over a FIT_CENTER camera preview. */
class OverlayView(ctx: Context) : View(ctx) {
    class Item(val box: RectF, val label: String, val known: Boolean)

    private var items = emptyList<Item>()
    private var srcW = 1
    private var srcH = 1
    private var mirror = false

    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6f }
    private val bg = Paint()
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 40f; isFakeBoldText = true }

    fun update(w: Int, h: Int, mirror: Boolean, items: List<Item>) {
        srcW = w; srcH = h; this.mirror = mirror; this.items = items
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val s = min(width.toFloat() / srcW, height.toFloat() / srcH)
        val dx = (width - srcW * s) / 2
        val dy = (height - srcH * s) / 2
        for (it in items) {
            val l = if (mirror) srcW - it.box.right else it.box.left
            val r = if (mirror) srcW - it.box.left else it.box.right
            val rect = RectF(dx + l * s, dy + it.box.top * s, dx + r * s, dy + it.box.bottom * s)
            val color = if (it.known) Color.rgb(60, 220, 90) else Color.rgb(255, 200, 40)
            box.color = color
            bg.color = color
            canvas.drawRect(rect, box)
            val tw = text.measureText(it.label)
            val top = (rect.top - 52f).coerceAtLeast(0f)
            canvas.drawRect(rect.left, top, rect.left + tw + 20f, top + 52f, bg)
            canvas.drawText(it.label, rect.left + 10f, top + 40f, text)
        }
    }
}
