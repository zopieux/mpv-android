package `is`.xyz.mpv.browser.prefs

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.preference.PreferenceManager

enum class BrowserUiMode {
    TV,
    PHONE,
}

object BrowserUiModeResolver {
    const val PREF_KEY = "browser_ui_mode"
    const val VALUE_AUTO = "auto"
    const val VALUE_TV = "tv"
    const val VALUE_PHONE = "phone"

    fun resolve(context: Context): BrowserUiMode {
        val pref = PreferenceManager.getDefaultSharedPreferences(context)
            .getString(PREF_KEY, VALUE_AUTO)
        return resolveForPreference(
            prefValue = pref,
            isTelevision = isTelevisionDevice(context),
        )
    }

    internal fun resolveForPreference(prefValue: String?, isTelevision: Boolean): BrowserUiMode =
        when (prefValue) {
            VALUE_TV -> BrowserUiMode.TV
            VALUE_PHONE -> BrowserUiMode.PHONE
            else -> if (isTelevision) BrowserUiMode.TV else BrowserUiMode.PHONE
        }

    private fun isTelevisionDevice(context: Context): Boolean {
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
            return true
        }
        val pm = context.packageManager
        return !pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }
}
