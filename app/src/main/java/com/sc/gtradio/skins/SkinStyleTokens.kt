package com.sc.gtradio.skins

import android.content.Context
import android.graphics.Color
import androidx.annotation.ColorInt
import androidx.annotation.StyleRes
import androidx.preference.PreferenceManager
import com.sc.gtradio.R

data class SkinStyleTokens(
    val skin: BuiltInSkin,
    val isDayMode: Boolean,
    @ColorInt val windowBg: Int,
    @ColorInt val surfaceBg: Int,
    @ColorInt val cardSurface: Int,
    @ColorInt val cardStroke: Int,
    val cardStrokeWidthDp: Int,
    val cardCornerRadiusDp: Int,
    @ColorInt val toolbarBg: Int,
    @ColorInt val toolbarTitleColor: Int,
    @ColorInt val statusBarColor: Int,
    @ColorInt val navBarColor: Int,
    @ColorInt val miniBarSurface: Int,
    @ColorInt val dividerColor: Int,
    @ColorInt val textPrimary: Int,
    @ColorInt val textSecondary: Int,
    @ColorInt val accentColor: Int,
    @ColorInt val accentSecondary: Int,
    @ColorInt val liveBadgeColor: Int,
    @ColorInt val iconTint: Int,
    val lightStatusBar: Boolean,
    @StyleRes val settingsThemeOverlayRes: Int,
    @ColorInt val canvasBgStart: Int,
    @ColorInt val canvasBgCenter: Int,
    @ColorInt val canvasBgEnd: Int,
    @ColorInt val badgeBg: Int,
    @ColorInt val badgeStroke: Int,
    @ColorInt val presetIdleBg: Int,
    @ColorInt val presetIdleStroke: Int,
    @ColorInt val presetActiveBg: Int,
    @ColorInt val powerOffBg: Int,
    @ColorInt val powerOffStroke: Int,
    @ColorInt val powerOnBg: Int,
    @ColorInt val visualizerTrackColor: Int,
    @ColorInt val visualizerBarStart: Int,
    @ColorInt val visualizerBarMid: Int,
    @ColorInt val visualizerBarEnd: Int,
    @ColorInt val visualizerCapColor: Int,
    @ColorInt val visualizerGlowStart: Int,
    @ColorInt val visualizerGlowEnd: Int
) {
    companion object {
        const val PREF_KEY_DAY_MODE = "built_in_ui_day_mode"

        val MODERN_HEAD_UNIT_TOKENS = SkinStyleTokens(
            skin = BuiltInSkin.MODERN_HEAD_UNIT,
            isDayMode = false,
            windowBg = Color.parseColor("#090D14"),
            surfaceBg = Color.parseColor("#101724"),
            cardSurface = Color.parseColor("#141E2E"),
            cardStroke = Color.parseColor("#24354E"),
            cardStrokeWidthDp = 1,
            cardCornerRadiusDp = 14,
            toolbarBg = Color.parseColor("#0D1420"),
            toolbarTitleColor = Color.parseColor("#F8FAFC"),
            statusBarColor = Color.parseColor("#0D1420"),
            navBarColor = Color.parseColor("#090D14"),
            miniBarSurface = Color.parseColor("#111927"),
            dividerColor = Color.parseColor("#1F2E44"),
            textPrimary = Color.parseColor("#F8FAFC"),
            textSecondary = Color.parseColor("#94A3B8"),
            accentColor = Color.parseColor("#2DD4BF"),
            accentSecondary = Color.parseColor("#38BDF8"),
            liveBadgeColor = Color.parseColor("#F43F5E"),
            iconTint = Color.parseColor("#E2E8F0"),
            lightStatusBar = false,
            settingsThemeOverlayRes = R.style.Theme_GTRadio_PreferencesTheme_ModernHeadUnit,
            canvasBgStart = Color.parseColor("#090D14"),
            canvasBgCenter = Color.parseColor("#0D1420"),
            canvasBgEnd = Color.parseColor("#101826"),
            badgeBg = Color.parseColor("#18263A"),
            badgeStroke = Color.parseColor("#2B4263"),
            presetIdleBg = Color.parseColor("#101826"),
            presetIdleStroke = Color.parseColor("#1E2D42"),
            presetActiveBg = Color.parseColor("#17273D"),
            powerOffBg = Color.parseColor("#141E2E"),
            powerOffStroke = Color.parseColor("#334155"),
            powerOnBg = Color.parseColor("#163042"),
            visualizerTrackColor = Color.parseColor("#1E2D42"),
            visualizerBarStart = Color.parseColor("#0284C7"),
            visualizerBarMid = Color.parseColor("#2DD4BF"),
            visualizerBarEnd = Color.parseColor("#99F6E4"),
            visualizerCapColor = Color.parseColor("#CCFBF1"),
            visualizerGlowStart = Color.parseColor("#180284C7"),
            visualizerGlowEnd = Color.parseColor("#342DD4BF")
        )

        val MODERN_HEAD_UNIT_DAY_TOKENS = SkinStyleTokens(
            skin = BuiltInSkin.MODERN_HEAD_UNIT,
            isDayMode = true,
            windowBg = Color.parseColor("#EEF2F7"),
            surfaceBg = Color.parseColor("#F1F5F9"),
            cardSurface = Color.parseColor("#FFFFFF"),
            cardStroke = Color.parseColor("#CBD5E1"),
            cardStrokeWidthDp = 1,
            cardCornerRadiusDp = 14,
            toolbarBg = Color.parseColor("#F1F5F9"),
            toolbarTitleColor = Color.parseColor("#0F172A"),
            statusBarColor = Color.parseColor("#F1F5F9"),
            navBarColor = Color.parseColor("#EEF2F7"),
            miniBarSurface = Color.parseColor("#F1F5F9"),
            dividerColor = Color.parseColor("#CBD5E1"),
            textPrimary = Color.parseColor("#0F172A"),
            textSecondary = Color.parseColor("#475569"),
            accentColor = Color.parseColor("#0D9488"),
            accentSecondary = Color.parseColor("#0284C7"),
            liveBadgeColor = Color.parseColor("#E11D48"),
            iconTint = Color.parseColor("#1E293B"),
            lightStatusBar = true,
            settingsThemeOverlayRes = R.style.Theme_GTRadio_PreferencesTheme_ModernHeadUnitDay,
            canvasBgStart = Color.parseColor("#EEF2F7"),
            canvasBgCenter = Color.parseColor("#E8EDF4"),
            canvasBgEnd = Color.parseColor("#E2E8F0"),
            badgeBg = Color.parseColor("#E2E8F0"),
            badgeStroke = Color.parseColor("#CBD5E1"),
            presetIdleBg = Color.parseColor("#F8FAFC"),
            presetIdleStroke = Color.parseColor("#CBD5E1"),
            presetActiveBg = Color.parseColor("#CCFBF1"),
            powerOffBg = Color.parseColor("#FFFFFF"),
            powerOffStroke = Color.parseColor("#94A3B8"),
            powerOnBg = Color.parseColor("#CCFBF1"),
            visualizerTrackColor = Color.parseColor("#CBD5E1"),
            visualizerBarStart = Color.parseColor("#0284C7"),
            visualizerBarMid = Color.parseColor("#0D9488"),
            visualizerBarEnd = Color.parseColor("#14B8A6"),
            visualizerCapColor = Color.parseColor("#0F172A"),
            visualizerGlowStart = Color.parseColor("#180284C7"),
            visualizerGlowEnd = Color.parseColor("#2E0D9488")
        )

        fun isDayMode(context: Context): Boolean {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            return prefs.getBoolean(PREF_KEY_DAY_MODE, false)
        }

        fun forSkin(skin: BuiltInSkin, isDayMode: Boolean = false): SkinStyleTokens? = when (skin) {
            BuiltInSkin.REVAMPED,
            BuiltInSkin.CLASSIC -> null
            BuiltInSkin.MODERN_HEAD_UNIT -> if (isDayMode) MODERN_HEAD_UNIT_DAY_TOKENS else MODERN_HEAD_UNIT_TOKENS
        }

        fun forPrefs(context: Context): SkinStyleTokens? =
            forSkin(BuiltInSkin.fromPrefs(context), isDayMode(context))

        fun fromPrefsOrNull(context: Context): SkinStyleTokens? = forPrefs(context)
    }
}
