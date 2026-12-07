package com.garan.tesnav.ui

import com.garan.tesnav.model.CameraState
import com.garan.tesnav.model.CameraType
import com.garan.tesnav.model.LaneAction
import com.garan.tesnav.model.LaneState
import com.garan.tesnav.model.NavigationState
import java.math.BigDecimal
import java.math.RoundingMode

/** Presentation rules matching the C3 amap_navd, amap_nav_renderer and lane_guidance pipeline. */
internal object C3NavigationGuidance {
    private enum class Direction(val nameInAtlas: String, val side: Int) {
        U_TURN("uturn", -1), SHARP_LEFT("sharp turn", -1), LEFT("turn", -1),
        SLIGHT_LEFT("slight turn", -1), STRAIGHT("straight", 0), SLIGHT_RIGHT("slight turn", 1),
        RIGHT("turn", 1), SHARP_RIGHT("sharp turn", 1), RIGHT_U_TURN("uturn", 1),
    }

    data class Icon(val canvas: String, val flipX: Boolean) {
        fun candidates(): List<String> {
            val base = canvas.substringBefore(" using ")
            return if (base != canvas) {
                val action = canvas.substringAfter(" using ")
                listOf(canvas, "lane $action using $action", base, "lane straight")
            } else {
                listOf(canvas, "lane straight")
            }
        }
    }

    data class Turn(val distance: String, val icon: Icon)
    data class Camera(val distance: String, val label: String, val limit: Int)
    data class Frame(val turn: Turn?, val lanes: List<Icon>, val camera: Camera?) {
        val isEmpty get() = turn == null && lanes.isEmpty() && camera == null
    }

    private val canvasOrder = listOf(
        "opposite uturn", "opposite sharp turn", "opposite turn", "opposite slight turn",
        "straight", "slight turn", "turn", "sharp turn", "uturn",
    )
    private val cameraLabels = mapOf(
        CameraType.SPEED to "SPEED", CameraType.FLOW_SPEED to "FLOW SPEED",
        CameraType.INTERVAL_START to "INTERVAL START", CameraType.INTERVAL_END to "INTERVAL END",
    )

    fun frame(state: NavigationState): Frame {
        val type = state.nextTurnType
        val distance = state.nextTurnDistanceMeters
        return Frame(
            turn = if (type != null && distance != null) Turn(formatDistance(distance), turnIcon(type)) else null,
            // C3 decodes at most 16 source lanes, filters unsupported ones, then fits 7 slots in its HUD.
            lanes = state.lanes.asSequence().take(16).mapNotNull(::laneIcon).take(7).toList(),
            camera = nearestCamera(state.cameras),
        )
    }

    fun formatDistance(meters: Int): String = when {
        meters < 1000 -> "${meters.coerceAtLeast(0)} m"
        else -> BigDecimal(meters / 1000.0).setScale(
            if (meters >= 10000) 0 else 1,
            RoundingMode.HALF_EVEN,
        ).toPlainString() + " km"
    }

    fun turnIcon(type: Int): Icon = resolve(
        setOf(when (type) {
            2 -> Direction.LEFT
            3 -> Direction.RIGHT
            4 -> Direction.SLIGHT_LEFT
            5 -> Direction.SLIGHT_RIGHT
            6 -> Direction.SHARP_LEFT
            7 -> Direction.SHARP_RIGHT
            8, 11, 12, 18, 21 -> Direction.U_TURN
            19 -> Direction.RIGHT_U_TURN
            else -> Direction.STRAIGHT
        }),
        emptySet(),
    )

    fun laneIcon(lane: LaneState): Icon? {
        val allowed = lane.allowedActions.mapNotNull(::direction).toSet()
        if (allowed.isEmpty()) return null
        val recommended = lane.recommendedActions.mapNotNull(::direction).toSet()
            .ifEmpty { if (lane.recommended) allowed else emptySet() }
        return resolve(allowed, recommended)
    }

    private fun direction(action: LaneAction): Direction? = when (action) {
        LaneAction.STRAIGHT -> Direction.STRAIGHT
        LaneAction.LEFT -> Direction.LEFT
        LaneAction.RIGHT -> Direction.RIGHT
        LaneAction.U_TURN, LaneAction.LEFT_U_TURN -> Direction.U_TURN
        LaneAction.RIGHT_U_TURN -> Direction.RIGHT_U_TURN
        else -> null
    }

    private fun resolve(allowed: Set<Direction>, recommended: Set<Direction>): Icon {
        // The C3 atlas highlights one arm only. All arms recommended means no blue highlight.
        val selected = allowed.intersect(recommended).singleOrNull()
        val left = allowed.any { it.side < 0 }
        val right = allowed.any { it.side > 0 }
        // Both U-turn tokens are named "uturn" in C3, whose first match is the left one.
        val selectsLeft = selected?.side == -1 ||
            (selected == Direction.RIGHT_U_TURN && Direction.U_TURN in allowed)
        val flip = left && (!right || selectsLeft)
        val selectedName = selected?.nameInAtlas
        val names = allowed.map { direction ->
            val opposite = left && right && if (flip) direction.side > 0 else direction.side < 0
            if (opposite) "opposite ${direction.nameInAtlas}" else direction.nameInAtlas
        }.distinct().sortedBy(canvasOrder::indexOf)
        val visible = if (names.size <= 3) names else {
            (listOfNotNull(selectedName) + names).distinct().take(3).sortedBy(canvasOrder::indexOf)
        }
        val canvas = "lane " + visible.joinToString(" or ")
        return Icon(if (selectedName == null) canvas else "$canvas using $selectedName", flip)
    }

    fun nearestCamera(cameras: List<CameraState>): Camera? {
        // Choose by distance first. Even if it has no valid limit, C3 doesn't skip to the next camera.
        val nearest = cameras.asSequence()
            .filter { it.type in cameraLabels && it.distanceMeters != null && it.distanceMeters >= 0 }
            .minWithOrNull(compareBy<CameraState> { it.distanceMeters }.thenByDescending { cameraPriority(it.type) })
            ?: return null
        val limit = nearest.limitSpeedKph?.takeIf { it in 1..300 } ?: return null
        return Camera(formatDistance(requireNotNull(nearest.distanceMeters)), cameraLabels.getValue(nearest.type), limit)
    }

    private fun cameraPriority(type: CameraType): Int = when (type) {
        CameraType.INTERVAL_START, CameraType.INTERVAL_END -> 2
        CameraType.FLOW_SPEED -> 1
        else -> 0
    }
}
