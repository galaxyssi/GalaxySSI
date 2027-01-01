package com.galaxyssi.chat

/** Coordinates are relative to the visible target (or one shared window), never the whole display. */
internal data class SkydiveGesture(val paths: List<Track>, val duration: Long, val hold: Long = 0) {
    data class Point(val x: Float, val y: Float)
    data class Track(val start: Point, val end: Point = start) {
        fun at(t: Float) = Point(start.x + (end.x - start.x) * t, start.y + (end.y - start.y) * t)
    }
    data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
        val center get() = point(500, 500)
        fun coordinates(p: Point): String {
            fun axis(value: Float, start: Int, size: Int) =
                ((value - start) * 1000f / (size - 1).coerceAtLeast(1) + 0.5f).toInt().coerceIn(0, 1000)
            return "${axis(p.x, left, width)},${axis(p.y, top, height)}"
        }
        fun point(x: Int, y: Int) = Point(left + (width - 1) * (x / 1000f), top + (height - 1) * (y / 1000f))
        fun contains(p: Point) = p.x >= left && p.x < right && p.y >= top && p.y < bottom
    }

    companion object {
        val actions = setOf("move", "drag", "swipe", "pinch")
        fun control(action: String, value: String, area: Area): SkydiveGesture? = when (action) {
            "click", "select" -> parse("click", "500,500", area)
            "long_click" -> parse("long_click", "500,500", area)
            "scroll" -> when (value) {
                "down" -> parse("swipe", "500,800,500,200", area)
                "up" -> parse("swipe", "500,200,500,800", area)
                "right" -> parse("swipe", "800,500,200,500", area)
                "left" -> parse("swipe", "200,500,800,500", area)
                else -> null
            }
            else -> null
        }

        fun parse(action: String, value: String, area: Area): SkydiveGesture? {
            if (area.width < 2 || area.height < 2) return null
            val numbers = value.split(',').map { part ->
                part.trim().toIntOrNull()?.takeIf { it in 0..1000 } ?: return null
            }
            fun point(i: Int) = area.point(numbers[i], numbers[i + 1])
            return when (action) {
                "move", "click", "long_click" -> {
                    if (numbers.size != 2) return null
                    SkydiveGesture(listOf(Track(point(0))), if (action == "long_click") 650 else 60)
                }
                "drag", "swipe" -> {
                    if (numbers.size != 4 || point(0) == point(2)) return null
                    if (action == "drag") SkydiveGesture(listOf(Track(point(0), point(2))), 360, 570)
                    else SkydiveGesture(listOf(Track(point(0), point(2))), 230)
                }
                "pinch" -> {
                    if (numbers.size != 4) return null
                    val (x, y, from, to) = numbers
                    val limit = minOf(area.width, area.height) - 1
                    val c = area.point(x, y)
                    val a = limit * from / 1000f
                    val b = limit * to / 1000f
                    if (minOf(a, b) < 4 || kotlin.math.abs(a - b) < 4) return null
                    // Preserve the requested focal point and scale near the edges of a tall viewport.
                    fun fingers(vertical: Boolean) = listOf(-1, 1).map { sign ->
                        fun at(radius: Float) = if (vertical) Point(c.x, c.y + sign * radius)
                            else Point(c.x + sign * radius, c.y)
                        Track(at(a), at(b))
                    }
                    val paths = sequenceOf(false, true).map(::fingers).firstOrNull { tracks ->
                        tracks.all { area.contains(it.start) && area.contains(it.end) }
                    } ?: return null
                    SkydiveGesture(paths, 310)
                }
                else -> null
            }
        }
    }
}
