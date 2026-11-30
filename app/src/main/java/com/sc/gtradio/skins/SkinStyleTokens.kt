package com.sc.gtradio.skins

import android.content.Context
import android.graphics.Color
import androidx.annotation.ColorInt
import androidx.annotation.StyleRes
import com.sc.gtradio.R

data class SkinStyleTokens(
    val skin: BuiltInSkin,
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
    @StyleRes val settingsThemeOverlayRes: Int
) {
    companion object {
        val MODERN_HEAD_UNIT_TOKENS = SkinStyleTokens(
            skin = BuiltInSkin.MODERN_HEAD_UNIT,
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
            settingsThemeOverlayRes = R.style.Theme_GTRadio_PreferencesTheme_ModernHeadUnit
        )

        fun forSkin(skin: BuiltInSkin): SkinStyleTokens? = when (skin) {
            BuiltInSkin.CLASSIC -> null
            BuiltInSkin.MODERN_HEAD_UNIT -> MODERN_HEAD_UNIT_TOKENS
        }

        fun fromPrefsOrNull(context: Context): SkinStyleTokens? = forSkin(BuiltInSkin.fromPrefs(context))
    }
}
