package com.excent.audioenhancer

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect

/** Layout slots stay fixed during a gesture; the route changes only on drop. */
internal class QualityDragState {
    val bounds = mutableStateMapOf<Mode, Rect>()
    var viewport by mutableStateOf(Rect.Zero)
    var tier by mutableStateOf<Mode?>(null)
        private set
    private var pointerY by mutableFloatStateOf(0f)
    private var grabOffset = 0f
    private var active = emptyList<Mode>()

    fun start(value: Mode, y: Float, route: Settings.Route, includeAtmos: Boolean = true) {
        val rect = bounds[value] ?: return
        val visibleActive = route.active(includeAtmos)
        if (value !in visibleActive) return
        active = visibleActive.toList()
        grabOffset = y - rect.top
        pointerY = y
        tier = value
    }

    fun drag(delta: Float) { pointerY += delta }

    fun target(): Int {
        val selected = tier ?: return -1
        val rect = bounds[selected] ?: return -1
        val center = pointerY - grabOffset + rect.height / 2f
        val from = active.indexOf(selected)
        var to = from
        for ((index, value) in active.withIndex()) {
            val slot = bounds[value] ?: continue
            if (index > from && center > slot.center.y) to = index
            if (index < from && center < slot.center.y) { to = index; break }
        }
        return to
    }

    fun translation(value: Mode): Float {
        val selected = tier ?: return 0f
        val rect = bounds[selected] ?: return 0f
        if (value == selected) return pointerY - grabOffset - rect.top
        val from = active.indexOf(selected)
        val to = target()
        val index = active.indexOf(value)
        return when {
            to > from && index > from && index <= to -> -rect.height
            to < from && index >= to && index < from -> rect.height
            else -> 0f
        }
    }

    fun scrollSpeed(edge: Float, maximum: Float): Float {
        if (tier == null || viewport.height <= 0 || active.isEmpty()) return 0f
        val first = bounds[active.first()] ?: return 0f
        val last = bounds[active.last()] ?: return 0f
        return when {
            pointerY < viewport.top + edge && first.top < viewport.top ->
                -maximum * ((viewport.top + edge - pointerY) / edge).coerceIn(0f, 1f)
            pointerY > viewport.bottom - edge && last.bottom > viewport.bottom ->
                maximum * ((pointerY - viewport.bottom + edge) / edge).coerceIn(0f, 1f)
            else -> 0f
        }
    }

    fun drop(route: Settings.Route, includeAtmos: Boolean = true): Settings.Route {
        val selected = tier ?: return route
        val to = target()
        val result = if (route.active(includeAtmos) == active) {
            route.moveActiveTier(selected, to, includeAtmos)
        } else {
            route
        }
        cancel()
        return result
    }

    fun cancel() { tier = null; active = emptyList() }
}
