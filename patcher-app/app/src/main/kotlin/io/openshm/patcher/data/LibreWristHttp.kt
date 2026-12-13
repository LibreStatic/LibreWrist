package io.openshm.patcher.data

import android.content.Context
import io.openshm.patcher.BuildConfig

/**
 * What the app's own HTTPS requests (catalogue and app update checks) say about themselves: only the app
 * name and version, never the default Android User-Agent (which names the device model and build).
 */
object LibreWristHttp {
    fun userAgent(versionName: String = BuildConfig.VERSION_NAME): String = "LibreWrist/$versionName"

    /** Headers for [HttpsCatalogueFetcher]; no identifiers, no secrets (the fetcher follows redirects). */
    fun headers(versionName: String = BuildConfig.VERSION_NAME): Map<String, String> = mapOf("User-Agent" to userAgent(versionName))
}

/** The "Check for patch catalogue updates" switch (on by default), in the "catalogue" preferences. */
class CatalogueCheckPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("catalogue", Context.MODE_PRIVATE)

    /** False stops the daily automatic check on Home; the manual check from the Home menu still works. */
    var autoCheck: Boolean
        get() = prefs.getBoolean(AUTO_CHECK, true)
        set(value) = prefs.edit().putBoolean(AUTO_CHECK, value).apply()

    private companion object {
        const val AUTO_CHECK = "autoCheck"
    }
}
