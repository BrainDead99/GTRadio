package com.sc.gtradio.skins

import android.content.Context
import androidx.preference.PreferenceManager

enum class BuiltInSkin(
    val prefValue: String,
    val displayName: String
) {
    CLASSIC("classic", "Classic (Default)"),
    MODERN_HEAD_UNIT("modern_head_unit", "Modern Car Head Unit");

    companion object {
        const val PREF_KEY = "built_in_ui_skin"

        fun fromPrefValue(value: String?): BuiltInSkin {
            return entries.firstOrNull { it.prefValue == value } ?: CLASSIC
        }

        fun fromPrefs(context: Context): BuiltInSkin {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            return fromPrefValue(prefs.getString(PREF_KEY, CLASSIC.prefValue))
        }
    }
}
