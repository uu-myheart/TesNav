package com.garan.tesnav.model

/** Latest UI_NAV_ROUTE_ACTIVE from the ScreenMate agent broadcast. */
data class ScreenmateTeslaNavState(
    val available: Boolean = false,
    val active: Int? = null,
)
