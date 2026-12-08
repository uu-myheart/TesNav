package com.garan.tesnav.model

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class C3LeadOne(
    val speedKph: Double,
    val dRel: Double,
    val yRel: Double,
)

/** Display state sent in each C3 HUD snapshot. */
data class C3HudState(
    val keepCloseStart: Boolean = false,
    val keepCloseStop: Boolean = false,
    val radarFallback: Boolean = false,
    val leadOne: C3LeadOne? = null,
    val kickAss: Boolean = false,
    val autoSpeedDecrease: Boolean = false,
    val mppSpeedLimit: Int? = null,
    val openpilotEnabled: Boolean = false,
    val cpuMaxTempC: Int? = null,
) {
    fun displayLines(): List<String> = buildList {
        leadOne?.let {
            add(String.format(Locale.US, "%dkm/h d:%dm y:%.1fm", it.speedKph.roundToInt(), it.dRel.roundToInt(), abs(it.yRel)))
        }
        if (keepCloseStart) add("Keep Close Start")
        if (keepCloseStop) add("Keep Close Stop")
        if (kickAss) add("Kick Ass")
        if (autoSpeedDecrease) add("Auto Speed Decrease")
    }
}
