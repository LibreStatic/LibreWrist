package io.openshm.patcher.device.guide

import io.openshm.patcher.device.SettingsTarget

/**
 * Which Settings walk-through a hand-off asks for. Only the guide build (`-Pguide`) acts on it, through its
 * accessibility service; the other builds ignore it and open the screen plainly.
 */
sealed interface GuideRequest {
    /** Developer options → Wireless debugging → pair with a code (unhiding developer options first if needed). */
    data object WirelessDebugging : GuideRequest

    /**
     * One permission page of another app ([SettingsTarget.AppDetails] has no guide). [pkg] is that app:
     * some pages open on the list of all apps, and Tic opens its row first.
     */
    data class Permission(val target: SettingsTarget, val pkg: String? = null) : GuideRequest

    /** "Install unknown apps" for this app. */
    data object UnknownSources : GuideRequest

    /** Google Play services → Storage → Manage space → Clear all data (the last taps are the user's). */
    data object PlayServicesClearData : GuideRequest
}
