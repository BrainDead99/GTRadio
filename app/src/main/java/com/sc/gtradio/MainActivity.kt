package com.sc.gtradio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.navigation.findNavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.navigation.ui.AppBarConfiguration
import androidx.navigation.ui.navigateUp
import androidx.navigation.ui.setupActionBarWithNavController
import com.google.android.material.appbar.AppBarLayout
import com.sc.gtradio.databinding.ActivityMainBinding
import com.sc.gtradio.skins.BuiltInSkin
import com.sc.gtradio.skins.SkinStyleTokens
import com.sc.gtradio.ui.RevampedBrandPalette
import com.sc.gtradio.utils.InjectorUtils
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        @Volatile
        private var hasShownSplashThisProcess = false
    }

    private lateinit var appBarConfiguration: AppBarConfiguration
    private lateinit var binding: ActivityMainBinding
    private var defaultStatusBarColor: Int = 0
    private var defaultNavBarColor: Int = 0
    private var defaultCutoutMode: Int = 0
    private var defaultWindowBackground: Drawable? = null
    private var defaultRootBackground: Drawable? = null
    private var appliedSkin: BuiltInSkin = BuiltInSkin.CLASSIC
    private var appliedDayMode: Boolean = false
    private var skinTokens: SkinStyleTokens? = null
    private var isSplashOverlayActive: Boolean = false
    private var isRevampedEntranceOverlayActive: Boolean = false
    private var isFullscreenThemeActive: Boolean = false
    private var isPearlChromeApplied: Boolean = false
    private var hubFirstFrameReady: Boolean = false
    private var onHubFirstFrameReadyListener: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        splashScreen.setKeepOnScreenCondition { false }
        appliedSkin = BuiltInSkin.fromPrefs(this)
        appliedDayMode = SkinStyleTokens.isDayMode(this)
        if (appliedSkin == BuiltInSkin.REVAMPED) {
            setTheme(R.style.Theme_GTRadio_Revamped_Light)
        }
        super.onCreate(savedInstanceState)

        if (ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
                R.integer.read_storage_permission_request
            )
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                File("/sdcard/GTRadio/Dynamic Theme").mkdirs()
            } catch (_: Exception) {}
        }

        volumeControlStream = AudioManager.STREAM_MUSIC
        WindowCompat.setDecorFitsSystemWindows(window, false)

        appliedSkin = BuiltInSkin.fromPrefs(this)
        appliedDayMode = SkinStyleTokens.isDayMode(this)
        skinTokens = SkinStyleTokens.forSkin(appliedSkin, appliedDayMode)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        @Suppress("DEPRECATION")
        defaultStatusBarColor = window.statusBarColor
        @Suppress("DEPRECATION")
        defaultNavBarColor = window.navigationBarColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            defaultCutoutMode = window.attributes.layoutInDisplayCutoutMode
        }
        defaultWindowBackground = window.decorView.background
        defaultRootBackground = binding.root.background

        if (appliedSkin == BuiltInSkin.REVAMPED) {
            applyPearlEdgeToEdgeChrome()
        } else {
            applySkinChromeTokens()
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.appBarLayout.updatePadding(top = systemBars.top)
            insets
        }

        // Start service connection & zero-SAF library hydration concurrently during splash
        val musicConnection = InjectorUtils.provideMusicServiceConnection(this)

        val navController = findNavController(R.id.nav_host_fragment_content_main)
        if (appliedSkin == BuiltInSkin.REVAMPED &&
            savedInstanceState != null &&
            navController.currentDestination?.id != R.id.FirstFragment
        ) {
            navController.popBackStack(R.id.FirstFragment, false)
        }
        appBarConfiguration = AppBarConfiguration(navController.graph)
        setupActionBarWithNavController(navController, appBarConfiguration)

        navController.addOnDestinationChangedListener { _, destination, _ ->
            if (destination.id == R.id.FirstFragment) {
                val curSkin = BuiltInSkin.fromPrefs(this)
                val curDay = SkinStyleTokens.isDayMode(this)
                if (curSkin != appliedSkin || (curSkin == BuiltInSkin.MODERN_HEAD_UNIT && curDay != appliedDayMode)) {
                    recreate()
                    return@addOnDestinationChangedListener
                }
                if (!isRevampedEntranceOverlayActive && !isSplashOverlayActive) {
                    setFullscreenThemeMode(false)
                }
            } else {
                isRevampedEntranceOverlayActive = false
            }
            applyToolbarNavigationTint()
        }
        applyToolbarNavigationTint()

        if (savedInstanceState == null && !hasShownSplashThisProcess) {
            hasShownSplashThisProcess = true
            runAnimatedSplashOverlay(musicConnection)
        }
    }

    fun notifyHubFirstFrameReady() {
        if (hubFirstFrameReady) return
        hubFirstFrameReady = true
        onHubFirstFrameReadyListener?.invoke()
    }

    fun isSplashOverlayShowing(): Boolean = isSplashOverlayActive

    /**
     * Immediately hides and tears down Stage 2 splash when the first-run Welcome legal notice
     * card is displayed so splash graphics never ghost behind or over the Welcome screen.
     */
    fun dismissSplashForWelcome() {
        onHubFirstFrameReadyListener = null
        hubFirstFrameReady = true
        if (!::binding.isInitialized) return
        val wasActive = isSplashOverlayActive || binding.revampedSplashOverlay.visibility != View.GONE
        isSplashOverlayActive = false
        binding.revampedSplashOverlay.dismissImmediately()
        if (wasActive) {
            syncChromeForActiveOverlays()
        }
    }

    private fun runAnimatedSplashOverlay(musicConnection: com.sc.gtradio.media.MusicServiceConnection) {
        isSplashOverlayActive = true
        syncChromeForActiveOverlays()
        binding.revampedSplashOverlay.alpha = 1f
        binding.revampedSplashOverlay.visibility = View.VISIBLE

        var choreographyDone = false
        var serviceWarmupDone = musicConnection.isConnected.value == true
        var hubReady = hubFirstFrameReady || appliedSkin != BuiltInSkin.REVAMPED
        var dismissed = false

        fun tryDismissSplash() {
            if (dismissed || !isSplashOverlayActive || !choreographyDone || !serviceWarmupDone || !hubReady) return
            dismissed = true
            onHubFirstFrameReadyListener = null
            binding.revampedSplashOverlay.fadeOutAndDismiss {
                isSplashOverlayActive = false
                syncChromeForActiveOverlays()
            }
        }

        if (!hubReady) {
            onHubFirstFrameReadyListener = {
                hubReady = true
                tryDismissSplash()
            }
        }

        val connObserver = object : Observer<Boolean> {
            override fun onChanged(value: Boolean) {
                if (value) {
                    serviceWarmupDone = true
                    musicConnection.isConnected.removeObserver(this)
                    tryDismissSplash()
                }
            }
        }
        if (!serviceWarmupDone) {
            musicConnection.isConnected.observe(this, connObserver)
        }

        // Safety timeout so splash cross-fades cleanly even on first-launch cold scans
        lifecycleScope.launch {
            delay(4_500L)
            if (!dismissed) {
                serviceWarmupDone = true
                hubReady = true
                musicConnection.isConnected.removeObserver(connObserver)
                tryDismissSplash()
            }
        }

        binding.revampedSplashOverlay.startChoreography {
            choreographyDone = true
            tryDismissSplash()
        }
    }

    fun setRevampedOverlayChromeMode(enabled: Boolean) {
        if (isRevampedEntranceOverlayActive == enabled) return
        isRevampedEntranceOverlayActive = enabled
        syncChromeForActiveOverlays()
    }

    private fun syncChromeForActiveOverlays() {
        if (!::binding.isInitialized) return
        if (isFullscreenThemeActive) return
        if (isSplashOverlayActive || isRevampedEntranceOverlayActive || appliedSkin == BuiltInSkin.REVAMPED) {
            applyPearlEdgeToEdgeChrome()
        } else {
            restoreStandardAppChrome()
        }
    }

    private fun applyPearlEdgeToEdgeChrome() {
        if (isPearlChromeApplied && binding.appBarLayout.visibility == View.GONE) return
        isPearlChromeApplied = true
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        val contentLp = binding.contentMain.root.layoutParams as? CoordinatorLayout.LayoutParams
        supportActionBar?.hide()
        binding.appBarLayout.visibility = View.GONE
        if (contentLp?.behavior != null) {
            contentLp.behavior = null
            binding.contentMain.root.layoutParams = contentLp
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attrs = window.attributes
            if (attrs.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = attrs
            }
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        window.setBackgroundDrawable(ColorDrawable(RevampedBrandPalette.WHISPER_LAVENDER))
        binding.root.setBackgroundColor(RevampedBrandPalette.WHISPER_LAVENDER)
        insetsController.isAppearanceLightStatusBars = true
        insetsController.isAppearanceLightNavigationBars = true
        binding.root.requestLayout()
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun restoreStandardAppChrome() {
        isPearlChromeApplied = false
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        val contentLp = binding.contentMain.root.layoutParams as? CoordinatorLayout.LayoutParams
        if (contentLp != null && contentLp.behavior !is AppBarLayout.ScrollingViewBehavior) {
            contentLp.behavior = AppBarLayout.ScrollingViewBehavior()
            binding.contentMain.root.layoutParams = contentLp
        }
        binding.appBarLayout.visibility = View.VISIBLE
        supportActionBar?.show()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attrs = window.attributes
            if (attrs.layoutInDisplayCutoutMode != defaultCutoutMode) {
                attrs.layoutInDisplayCutoutMode = defaultCutoutMode
                window.attributes = attrs
            }
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = defaultStatusBarColor
        @Suppress("DEPRECATION")
        window.navigationBarColor = defaultNavBarColor
        window.setBackgroundDrawable(defaultWindowBackground)
        binding.root.background = defaultRootBackground
        val isNightMode = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val lightBars = skinTokens?.lightStatusBar ?: !isNightMode
        insetsController.isAppearanceLightStatusBars = lightBars
        insetsController.isAppearanceLightNavigationBars = lightBars
        applyToolbarNavigationTint()
        binding.root.requestLayout()
        ViewCompat.requestApplyInsets(binding.root)
    }

    override fun onResume() {
        super.onResume()
        val curSkin = BuiltInSkin.fromPrefs(this)
        val curDay = SkinStyleTokens.isDayMode(this)
        if (curSkin != appliedSkin || (curSkin == BuiltInSkin.MODERN_HEAD_UNIT && curDay != appliedDayMode)) {
            recreate()
        }
    }

    private fun applySkinChromeTokens() {
        val tokens = skinTokens ?: return
        binding.appBarLayout.setBackgroundColor(tokens.toolbarBg)
        binding.toolbar.setBackgroundColor(tokens.toolbarBg)
        binding.toolbar.setTitleTextColor(tokens.toolbarTitleColor)
        binding.toolbar.overflowIcon?.let {
            val wrapped = DrawableCompat.wrap(it).mutate()
            DrawableCompat.setTint(wrapped, tokens.toolbarTitleColor)
            binding.toolbar.overflowIcon = wrapped
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = tokens.statusBarColor
        @Suppress("DEPRECATION")
        window.navigationBarColor = tokens.navBarColor
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = tokens.lightStatusBar
        window.setBackgroundDrawable(ColorDrawable(tokens.windowBg))
        binding.root.setBackgroundColor(tokens.windowBg)

        defaultStatusBarColor = tokens.statusBarColor
        defaultNavBarColor = tokens.navBarColor
        defaultWindowBackground = ColorDrawable(tokens.windowBg)
        defaultRootBackground = ColorDrawable(tokens.windowBg)
    }

    private fun applyToolbarNavigationTint() {
        val tokens = skinTokens ?: return
        binding.toolbar.navigationIcon?.let {
            val wrapped = DrawableCompat.wrap(it).mutate()
            DrawableCompat.setTint(wrapped, tokens.toolbarTitleColor)
            binding.toolbar.navigationIcon = wrapped
        }
    }

    fun setFullscreenThemeMode(enabled: Boolean) {
        if (!::binding.isInitialized) return
        isFullscreenThemeActive = enabled
        if (enabled) isPearlChromeApplied = false
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        val contentLp = binding.contentMain.root.layoutParams as? CoordinatorLayout.LayoutParams
        if (enabled) {
            supportActionBar?.hide()
            binding.appBarLayout.visibility = View.GONE
            if (contentLp?.behavior != null) {
                contentLp.behavior = null
                binding.contentMain.root.layoutParams = contentLp
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val attrs = window.attributes
                if (attrs.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                    attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    window.attributes = attrs
                }
            }
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isStatusBarContrastEnforced = false
            }
            window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            binding.root.setBackgroundColor(Color.BLACK)
            insetsController.isAppearanceLightStatusBars = false
        } else if (isSplashOverlayActive || isRevampedEntranceOverlayActive || appliedSkin == BuiltInSkin.REVAMPED) {
            applyPearlEdgeToEdgeChrome()
            return
        } else {
            restoreStandardAppChrome()
            return
        }
        binding.root.requestLayout()
        ViewCompat.requestApplyInsets(binding.root)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        val tokens = skinTokens
        if (tokens != null) {
            menu.findItem(R.id.action_tracklist)?.let { item ->
                val span = SpannableString(item.title)
                span.setSpan(ForegroundColorSpan(tokens.accentColor), 0, span.length, 0)
                item.title = span
            }
            binding.toolbar.overflowIcon?.let {
                val wrapped = DrawableCompat.wrap(it).mutate()
                DrawableCompat.setTint(wrapped, tokens.toolbarTitleColor)
                binding.toolbar.overflowIcon = wrapped
            }
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_tracklist -> {
                startActivity(Intent(this, TracklistActivity::class.java))
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        val navController = findNavController(R.id.nav_host_fragment_content_main)
        return navController.navigateUp(appBarConfiguration) || super.onSupportNavigateUp()
    }

    fun navigateToRadioList(stationGroupId: String?, groupName: String? = null) {
        val navController = findNavController(R.id.nav_host_fragment_content_main)
        if (stationGroupId?.isNotBlank() == true) {
            navController.navigate(
                R.id.SecondFragment,
                Bundle().apply {
                    putString("stationGroupId", stationGroupId)
                    if (!groupName.isNullOrBlank()) {
                        putString("groupName", groupName)
                    }
                }
            )
        }
    }
}
