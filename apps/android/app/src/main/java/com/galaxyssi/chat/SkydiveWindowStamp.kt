package com.galaxyssi.chat

import android.graphics.Bitmap
import com.galaxyssi.chat.SkydiveGesture.Area

/** One observation, before numbered marks are drawn. Keep tile checksums, not the screenshot. */
internal class SkydiveWindowStamp(val area: Area, read: (IntArray, Int, Int, Int, Int) -> Unit) {
    private val columns = (area.width + TILE - 1) / TILE
    private val tiles = IntArray(columns * ((area.height + TILE - 1) / TILE))

    init {
        visit(area, read) { index, value -> tiles[index] = value; true }
    }

    fun matches(box: Area, read: (IntArray, Int, Int, Int, Int) -> Unit) =
        box.width > 0 && box.height > 0 && box.left >= area.left && box.top >= area.top &&
            box.right <= area.right && box.bottom <= area.bottom &&
            visit(box, read) { index, value -> tiles[index] == value }

    private inline fun visit(box: Area, read: (IntArray, Int, Int, Int, Int) -> Unit,
                             check: (Int, Int) -> Boolean): Boolean {
        val x0 = (box.left - area.left) / TILE * TILE
        val y0 = (box.top - area.top) / TILE * TILE
        val width = minOf(area.width, (box.right - area.left + TILE - 1) / TILE * TILE) - x0
        val row = IntArray(width * TILE)
        for (y in y0 until box.bottom - area.top step TILE) {
            val height = minOf(TILE, area.height - y)
            read(row, x0, y, width, height)
            for (x in 0 until width step TILE) {
                var hash = 1
                for (i in 0 until height) {
                    val start = i * width
                    for (j in x until minOf(x + TILE, width)) hash = 31 * hash + row[start + j]
                }
                if (!check(y / TILE * columns + (x0 + x) / TILE, hash)) return false
            }
        }
        return true
    }

    companion object {
        private const val TILE = 12
        fun pixels(bitmap: Bitmap): (IntArray, Int, Int, Int, Int) -> Unit =
            { row, x, y, width, height -> bitmap.getPixels(row, 0, width, x, y, width, height) }
    }
}
