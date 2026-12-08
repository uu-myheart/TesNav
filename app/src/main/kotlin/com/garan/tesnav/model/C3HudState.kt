package com.garan.tesnav.model

/** The five independent display flags sent in each C3 HUD snapshot. */
data class C3HudState(
    val keepCloseStart: Boolean = false,
    val keepCloseStop: Boolean = false,
    val radarFallback: Boolean = false,
    val kickAss: Boolean = false,
    val autoSpeedDecrease: Boolean = false,
) {
    fun displayLines(): List<String> = buildList {
        if (keepCloseStart) add("Keep Close Start")
        if (keepCloseStop) add("Keep Close Stop")
        if (radarFallback) add("Radar Fallback")
        if (kickAss) add("Kick Ass")
        if (autoSpeedDecrease) add("Auto Speed Decrease")
    }
}
