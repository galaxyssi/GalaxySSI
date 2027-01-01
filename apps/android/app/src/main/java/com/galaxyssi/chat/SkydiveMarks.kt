package com.galaxyssi.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.galaxyssi.chat.SkydiveGesture.Area

/** Only the model's explicitly requested, aligned window image gets labels. Never overlay touch targets. */
internal object SkydiveMarks {
    fun layout(window: Area, controls: Map<String, Area>): Map<String, Area> {
        val height = (maxOf(window.width, window.height) / 45).coerceAtLeast(18)
        val width = height * 2
        if (window.width < width || window.height < height) return emptyMap()
        val result = linkedMapOf<String, Area>()
        // Prefer small buttons over their enclosing panels. Avoid covering the icon itself.
        val centers = controls.values.map { it.center }
        for ((id, control) in controls.entries.sortedBy { it.value.width.toLong() * it.value.height }) {
            val x = control.center.x.toInt()
            val y = control.center.y.toInt()
            val candidates = listOf(
                x - width / 2 to control.top - height, x - width / 2 to control.bottom,
                control.right to y - height / 2, control.left - width to y - height / 2,
                control.left to control.top, control.right - width to control.top)
            for ((left, top) in candidates) {
                val l = left.coerceIn(window.left, window.right - width)
                val t = top.coerceIn(window.top, window.bottom - height)
                val box = Area(l, t, l + width, t + height)
                if (centers.any(box::contains) || result.values.any {
                        it.right > l && it.bottom > t && it.left < box.right && it.top < box.bottom
                    }) continue
                result[id] = box
                break
            }
        }
        return result
    }

    fun draw(bitmap: Bitmap, window: Area, controls: Map<String, Area>): List<String> {
        val labels = layout(window, controls)
        val canvas = Canvas(bitmap)
        canvas.translate(-window.left.toFloat(), -window.top.toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        for ((id, box) in labels) {
            val target = controls.getValue(id)
            paint.color = Color.rgb(22, 64, 181)
            paint.strokeWidth = (box.height / 14f).coerceAtLeast(1f)
            val x = target.center.x.coerceIn(box.left.toFloat(), box.right.toFloat())
            val y = target.center.y.coerceIn(box.top.toFloat(), box.bottom.toFloat())
            canvas.drawLine(x, y, x.coerceIn(target.left.toFloat(), target.right.toFloat()),
                y.coerceIn(target.top.toFloat(), target.bottom.toFloat()), paint)
            canvas.drawRoundRect(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(),
                box.bottom.toFloat(), 5f, 5f, paint)
            paint.color = Color.WHITE
            paint.textSize = box.height * 0.7f
            canvas.drawText(id, box.center.x, box.center.y - (paint.ascent() + paint.descent()) / 2, paint)
        }
        return labels.keys.toList()
    }
}
