package com.agent.mobile.phone

/** The two finger movements of a pinch: horizontally, symmetric around the middle of an area. */
internal object PinchGesture {

    data class Finger(val startX: Int, val endX: Int, val y: Int)

    /** Below this finger distance (in pixels) apps do not recognise a pinch. */
    private const val MIN_REACH = 60

    /** Null when [area] is too small for two fingers. */
    fun of(area: Bounds, zoomIn: Boolean): List<Finger>? {
        val far = (minOf(area.width, area.height * 2) * 0.35).toInt()
        if (far < MIN_REACH) return null
        val near = far / 4
        val (from, to) = if (zoomIn) near to far else far to near
        val x = area.centerX
        val y = area.centerY
        return listOf(Finger(x - from, x - to, y), Finger(x + from, x + to, y))
    }
}
