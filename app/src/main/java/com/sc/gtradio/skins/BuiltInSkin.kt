package com.sc.gtradio.skins

import android.content.Context
import androidx.preference.PreferenceManager
import com.sc.gtradio.media.core.RevampedHubLogic

enum class BuiltInSkin(
    val prefValue: String,
    val displayName: String
) {
    REVAMPED(RevampedHubLogic.SKIN_VALUE_REVAMPED, "GTRadio Revamped (Default)"),
    MODERN_HEAD_UNIT(RevampedHubLogic.SKIN_VALUE_MODERN_HEAD_UNIT, "Modern Car Head Unit"),
    CLASSIC(RevampedHubLogic.SKIN_VALUE_CLASSIC, "Classic (Original)");

    companion object {
        const val PREF_KEY = "built_in_ui_skin"

        fun fromPrefValue(value: String?): BuiltInSkin {
            val resolved = RevampedHubLogic.resolveSkinPrefValue(value)
            return entries.firstOrNull { it.prefValue == resolved } ?: REVAMPED
        }

        fun fromPrefs(context: Context): BuiltInSkin {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            return fromPrefValue(prefs.getString(PREF_KEY, REVAMPED.prefValue))
        }
    }
}
