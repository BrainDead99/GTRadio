package com.sc.gtradio

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceScreen
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.databinding.ViewRevampedSettingsBinding
import com.sc.gtradio.media.core.LibraryIndexCache
import com.sc.gtradio.media.core.RadioConfIni
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.TracklistCatalogCache
import com.sc.gtradio.media.rpf3.Rpf3KeyManager
import com.sc.gtradio.media.rpf3.Rpf3LibraryCombineMode
import com.sc.gtradio.media.rpf3.Rpf3MetadataRepository
import com.sc.gtradio.media.rpf7.Rpf7KeyManager
import com.sc.gtradio.media.rpf7.Rpf7MetadataRepository
import com.sc.gtradio.media.rpf7.ImportResult
import com.sc.gtradio.media.artwork.AlbumArtBulkScanner
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.skins.BuiltInSkin
import com.sc.gtradio.skins.SkinStyleTokens
import com.sc.gtradio.ui.RevampedBrandPalette
import com.sc.gtradio.ui.RevampedSettingsController
import com.sc.gtradio.utils.InjectorUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class SettingsActivity : AppCompatActivity(), PreferenceFragmentCompat.OnPreferenceStartScreenCallback {
    private var appliedSkin: BuiltInSkin = BuiltInSkin.CLASSIC
    private var appliedDayMode: Boolean = false
    private var activeSkinTokens: SkinStyleTokens? = null
    private var revampedSettingsController: RevampedSettingsController? = null
    private var isFirstResumeAfterCreate: Boolean = true
    private var pendingCustomImageCallback: ((Uri) -> Unit)? = null
    private var pendingWriteGrantCallback: (() -> Unit)? = null
    private var pendingIconFolderPickCallback: ((Uri) -> Unit)? = null

    private val revampedDocTreeContract = object : ActivityResultContracts.OpenDocumentTree() {
        override fun createIntent(context: Context, input: Uri?): Intent {
            val intent = super.createIntent(context, input)
            intent.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            if (input != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, input)
            }
            return intent
        }
    }

    private val revampedCustomImageLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val cb = pendingCustomImageCallback
        pendingCustomImageCallback = null
        if (uri != null) {
            cb?.invoke(uri)
        }
    }

    private val revampedGrantWriteLauncher = registerForActivityResult(revampedDocTreeContract) { result: Uri? ->
        val cb = pendingWriteGrantCallback
        pendingWriteGrantCallback = null
        if (result == null) return@registerForActivityResult
        takeTreePermission(result, write = true)
        cb?.invoke()
    }

    private val revampedIconFolderPickLauncher = registerForActivityResult(revampedDocTreeContract) { result: Uri? ->
        val cb = pendingIconFolderPickCallback
        pendingIconFolderPickCallback = null
        if (result != null) {
            cb?.invoke(result)
        }
    }

    private val revampedAudioFolderLauncher = registerForActivityResult(revampedDocTreeContract) { result: Uri? ->
        if (result == null) return@registerForActivityResult
        takeTreePermission(result, write = true)
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        RadioTelemetryBridge.notifyManualRescanRequested()
        sharedPref.edit().putString(getString(R.string.radio_folders_uri_key), result.toString()).apply()
        lifecycleScope.launch(Dispatchers.IO) {
            DynamicThemeManager.forceRescan(applicationContext)
            withContext(Dispatchers.Main.immediate) {
                revampedSettingsController?.refreshAllSummaries()
            }
        }
    }

    private val revampedThemeFolderLauncher = registerForActivityResult(revampedDocTreeContract) { result: Uri? ->
        if (result == null) return@registerForActivityResult
        takeTreePermission(result, write = true)
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        sharedPref.edit().putString(getString(R.string.dynamic_theme_uri_key), result.toString()).apply()
        lifecycleScope.launch(Dispatchers.IO) {
            DynamicThemeManager.forceRescan(applicationContext)
            withContext(Dispatchers.Main.immediate) {
                revampedSettingsController?.refreshAllSummaries()
            }
        }
    }

    private val revampedKeyFolderLauncher = registerForActivityResult(revampedDocTreeContract) { result: Uri? ->
        if (result == null) return@registerForActivityResult
        takeTreePermission(result, write = false)
        val ctx = applicationContext
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(ctx)
        sharedPref.edit()
            .putString("game_key_folder_uri", result.toString())
            .putString("gtav_key_folder_uri", result.toString())
            .apply()
        revampedSettingsController?.updateKeyStatusSummary("Scanning selected folder for archive keys...")
        lifecycleScope.launch(Dispatchers.IO) {
            val rootDoc = DocumentFile.fromTreeUri(ctx, result)
            val foldersToScan = ArrayList<DocumentFile>()
            if (rootDoc != null && rootDoc.isDirectory) {
                foldersToScan.add(rootDoc)
                runCatching {
                    for (sub in rootDoc.listFiles()) {
                        if (sub.isDirectory) {
                            foldersToScan.add(sub)
                            runCatching {
                                for (sub2 in sub.listFiles()) {
                                    if (sub2.isDirectory) foldersToScan.add(sub2)
                                }
                            }
                        }
                    }
                }
            }
            var rpf3Unlocked = false
            var rpf7Unlocked = false
            var rpf7MissingMagic = false
            for (folder in foldersToScan) {
                if (!Rpf3KeyManager.isUnlocked(ctx)) {
                    if (Rpf3KeyManager.importFromFolder(ctx, folder) is Rpf3KeyManager.ImportResult.Success) {
                        rpf3Unlocked = true
                    }
                }
                if (!Rpf7KeyManager.isUnlocked(ctx)) {
                    when (Rpf7KeyManager.importFromFolder(ctx, folder, allowMagicDownload = true)) {
                        is ImportResult.Success -> rpf7Unlocked = true
                        is ImportResult.MissingMagicDat -> rpf7MissingMagic = true
                        else -> Unit
                    }
                }
                if (Rpf3KeyManager.isUnlocked(ctx) && Rpf7KeyManager.isUnlocked(ctx)) break
            }
            withContext(Dispatchers.Main.immediate) {
                revampedSettingsController?.updateKeyStatusSummary()
                val msg = when {
                    rpf3Unlocked && rpf7Unlocked -> "Archive keys unlocked for Gen3.1 (RPF3) and Gen3.2 (RPF7)!"
                    rpf3Unlocked -> "Gen3.1 (RPF3) key unlocked!"
                    rpf7Unlocked -> "Gen3.2 (RPF7) keys unlocked!"
                    Rpf3KeyManager.isUnlocked(ctx) && Rpf7KeyManager.isUnlocked(ctx) -> "All supported archive keys are already unlocked."
                    rpf7MissingMagic -> "Gen3.2 executable found, but magic.dat download failed (offline?)."
                    else -> "No supported archive keys found in selected folder."
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                sharedPref.edit().putLong("game_keys_updated", System.currentTimeMillis()).apply()
            }
        }
    }

    private fun takeTreePermission(uri: Uri, write: Boolean) {
        val flags = if (write) {
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        } else {
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    private val subScreenBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (supportFragmentManager.backStackEntryCount > 0) {
                supportFragmentManager.popBackStack()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = BuiltInSkin.fromPrefs(this)
        appliedDayMode = SkinStyleTokens.isDayMode(this)
        val skinTokens = SkinStyleTokens.forSkin(appliedSkin, appliedDayMode)
        activeSkinTokens = skinTokens
        if (appliedSkin == BuiltInSkin.REVAMPED) {
            setTheme(R.style.Theme_GTRadio_Revamped_Light)
        } else if (skinTokens != null) {
            setTheme(skinTokens.settingsThemeOverlayRes)
        }
        super.onCreate(savedInstanceState)
        if (appliedSkin == BuiltInSkin.REVAMPED && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, android.R.anim.fade_in, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, android.R.anim.fade_out)
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)

        if (appliedSkin == BuiltInSkin.REVAMPED) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
            window.setBackgroundDrawable(ColorDrawable(RevampedBrandPalette.WHISPER_LAVENDER))
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.isAppearanceLightStatusBars = true
            insetsController.isAppearanceLightNavigationBars = true

            val m3LightInflater = android.view.LayoutInflater.from(
                RevampedBrandPalette.wrapMaterial3LightContext(this)
            )
            val revampedBinding = ViewRevampedSettingsBinding.inflate(m3LightInflater)
            setContentView(revampedBinding.root)
            val musicConnection = InjectorUtils.provideMusicServiceConnection(this)
            revampedSettingsController = RevampedSettingsController(
                activity = this,
                binding = revampedBinding,
                musicServiceConnection = musicConnection,
                onPickAudioFolder = { revampedAudioFolderLauncher.launch(null) },
                onPickKeyFolder = { revampedKeyFolderLauncher.launch(null) },
                onPickThemeFolder = { revampedThemeFolderLauncher.launch(null) },
                onSkinChanged = { recreate() },
                onRequestImagePick = { onPicked ->
                    pendingCustomImageCallback = onPicked
                    revampedCustomImageLauncher.launch(RadioConfIni.ALLOWED_PICKER_MIME_TYPES)
                },
                onRequestGrantWriteAccess = { initialTreeUri, onGranted ->
                    pendingWriteGrantCallback = onGranted
                    revampedGrantWriteLauncher.launch(initialTreeUri)
                },
                onRequestFolderPick = { onPicked ->
                    pendingIconFolderPickCallback = onPicked
                    revampedIconFolderPickLauncher.launch(null)
                }
            )
            return
        }

        setContentView(R.layout.settings_activity)

        val settingsRoot = findViewById<View>(R.id.settings)
        if (skinTokens != null) {
            window.decorView.setBackgroundColor(skinTokens.windowBg)
            settingsRoot.setBackgroundColor(skinTokens.windowBg)
            @Suppress("DEPRECATION")
            window.statusBarColor = skinTokens.statusBarColor
            @Suppress("DEPRECATION")
            window.navigationBarColor = skinTokens.navBarColor
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.isAppearanceLightStatusBars = skinTokens.lightStatusBar
            supportActionBar?.setBackgroundDrawable(ColorDrawable(skinTokens.toolbarBg))
        }

        ViewCompat.setOnApplyWindowInsetsListener(settingsRoot) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(top = systemBars.top, bottom = systemBars.bottom)
            insets
        }

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(R.id.settings, SettingsFragment())
                .commit()
        }
        onBackPressedDispatcher.addCallback(this, subScreenBackCallback)
        supportFragmentManager.addOnBackStackChangedListener {
            syncToolbarAndBackState()
        }
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        if (skinTokens != null) {
            ContextCompat.getDrawable(this, R.drawable.ic_skin_back_24)?.let { arrow ->
                val wrapped = DrawableCompat.wrap(arrow).mutate()
                DrawableCompat.setTint(wrapped, skinTokens.toolbarTitleColor)
                supportActionBar?.setHomeAsUpIndicator(wrapped)
            }
        }
        syncToolbarAndBackState()
    }

    private fun syncToolbarAndBackState() {
        val hasBackStack = supportFragmentManager.backStackEntryCount > 0
        subScreenBackCallback.isEnabled = hasBackStack
        val topKey = if (hasBackStack) {
            supportFragmentManager.getBackStackEntryAt(supportFragmentManager.backStackEntryCount - 1).name
        } else {
            null
        }
        val titleText = if (topKey == getString(R.string.broadcast_engine_flow_screen_key)) {
            getString(R.string.broadcast_engine_flow_title)
        } else {
            getString(R.string.title_activity_settings)
        }
        val skinTokens = activeSkinTokens
        if (skinTokens != null) {
            val span = SpannableString(titleText)
            span.setSpan(ForegroundColorSpan(skinTokens.toolbarTitleColor), 0, span.length, 0)
            supportActionBar?.title = span
        } else {
            supportActionBar?.title = titleText
        }
    }

    override fun onPreferenceStartScreen(
        caller: PreferenceFragmentCompat,
        pref: PreferenceScreen
    ): Boolean {
        val subFragment = SettingsFragment().apply {
            arguments = Bundle().apply {
                putString(PreferenceFragmentCompat.ARG_PREFERENCE_ROOT, pref.key)
            }
        }
        supportFragmentManager
            .beginTransaction()
            .replace(R.id.settings, subFragment)
            .addToBackStack(pref.key)
            .commit()
        return true
    }

    override fun onSupportNavigateUp(): Boolean {
        if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStack()
            return true
        }
        finish()
        return true
    }

    override fun onResume() {
        super.onResume()
        val curSkin = BuiltInSkin.fromPrefs(this)
        val curDay = SkinStyleTokens.isDayMode(this)
        if (curSkin != appliedSkin || (curSkin == BuiltInSkin.MODERN_HEAD_UNIT && curDay != appliedDayMode)) {
            recreate()
            return
        }
        val skipInitial = isFirstResumeAfterCreate
        isFirstResumeAfterCreate = false
        revampedSettingsController?.onResume(skipInitialRefresh = skipInitial)
    }

    override fun onPause() {
        revampedSettingsController?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        revampedSettingsController?.onDestroy()
        revampedSettingsController = null
        super.onDestroy()
    }

    class SettingsFragment : PreferenceFragmentCompat() {
        private var lastCompletedVersion = -1
        private val mainHandler = Handler(Looper.getMainLooper())
        private val skinPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == BuiltInSkin.PREF_KEY || key == SkinStyleTokens.PREF_KEY_DAY_MODE) {
                val act = activity ?: return@OnSharedPreferenceChangeListener
                mainHandler.post {
                    if (!act.isFinishing && !act.isDestroyed) {
                        act.recreate()
                    }
                }
            }
        }

        private val contract = object : ActivityResultContracts.OpenDocumentTree() {
            override fun createIntent(context: Context, input: Uri?): Intent {
                val intent = super.createIntent(context, input)
                intent.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                return intent
            }
        }

        private val libraryResultLauncher = registerForActivityResult(contract) { result: Uri? ->
            if (result == null) return@registerForActivityResult
            GTRadioLogger.log("SettingsActivity: Selected library URI: $result")
            try {
                activity?.contentResolver?.takePersistableUriPermission(result, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) {
                try { activity?.contentResolver?.takePersistableUriPermission(result, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
            val sharedPref = activity?.applicationContext?.let { PreferenceManager.getDefaultSharedPreferences(it) }
            RadioTelemetryBridge.notifyManualRescanRequested()
            with(sharedPref?.edit()) {
                this?.putString(getString(R.string.radio_folders_uri_key), result.toString())
                this?.apply()
            }
            val ctx = context?.applicationContext
            if (ctx != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    DynamicThemeManager.forceRescan(ctx)
                    withContext(Dispatchers.Main.immediate) {
                        val pathPref = findPreference<Preference>(getString(R.string.radio_folders_uri_key))
                        pathPref?.summary = result.toString()
                    }
                }
            }
        }

        private val themeResultLauncher = registerForActivityResult(contract) { result: Uri? ->
            if (result == null) return@registerForActivityResult
            GTRadioLogger.log("SettingsActivity: Selected Dynamic Theme URI: $result")
            try {
                activity?.contentResolver?.takePersistableUriPermission(result, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) {
                try { activity?.contentResolver?.takePersistableUriPermission(result, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
            val sharedPref = activity?.applicationContext?.let { PreferenceManager.getDefaultSharedPreferences(it) }
            with(sharedPref?.edit()) {
                this?.putString(getString(R.string.dynamic_theme_uri_key), result.toString())
                this?.apply()
            }
            val ctx = context?.applicationContext
            if (ctx != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    DynamicThemeManager.forceRescan(ctx)
                    withContext(Dispatchers.Main.immediate) {
                        val themePathPref = findPreference<Preference>(getString(R.string.dynamic_theme_uri_key))
                        themePathPref?.summary = result.toString()
                    }
                }
            }
        }

        private fun buildKeyStatusSummary(ctx: Context, folderName: String? = null): String {
            val ivStatus = Rpf3KeyManager.getStatusLabel(ctx)
            val vStatus = if (Rpf7KeyManager.isUnlocked(ctx)) "Unlocked" else "Locked"
            val base = "GTA IV/EFLC: $ivStatus • GTA V: $vStatus\nGTRadio does not bundle game keys. Select a folder with your own GTAIV.exe, EFLC.exe, GTA5.exe, GTA5_Enhanced.exe, or .dat key files to unlock playback."
            return if (!folderName.isNullOrBlank()) {
                "$base\nFolder: $folderName"
            } else {
                base
            }
        }

        private val gameKeyResultLauncher = registerForActivityResult(contract) { result: Uri? ->
            if (result == null) return@registerForActivityResult
            GTRadioLogger.log("SettingsActivity: Selected Game Key directory URI: $result")
            val ctx = context?.applicationContext ?: return@registerForActivityResult
            try {
                activity?.contentResolver?.takePersistableUriPermission(result, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}

            val sharedPref = PreferenceManager.getDefaultSharedPreferences(ctx)
            sharedPref.edit()
                .putString("game_key_folder_uri", result.toString())
                .putString("gtav_key_folder_uri", result.toString())
                .apply()

            val keyPref = findPreference<Preference>("game_key_folder_uri")
            keyPref?.summary = "Scanning for GTA IV / EFLC & GTA V keys..."

            lifecycleScope.launch(Dispatchers.IO) {
                val rootDoc = DocumentFile.fromTreeUri(ctx, result)
                val foldersToScan = ArrayList<DocumentFile>()
                if (rootDoc != null && rootDoc.isDirectory) {
                    foldersToScan.add(rootDoc)
                    // Immediate subfolders (depth 1) and depth 2
                    try {
                        val subFiles = rootDoc.listFiles()
                        for (sub in subFiles) {
                            if (sub.isDirectory) {
                                foldersToScan.add(sub)
                                try {
                                    val sub2Files = sub.listFiles()
                                    for (sub2 in sub2Files) {
                                        if (sub2.isDirectory) {
                                            foldersToScan.add(sub2)
                                        }
                                    }
                                } catch (_: Exception) {}
                            }
                        }
                    } catch (_: Exception) {}
                }

                var ivNewlyUnlocked = false
                var vNewlyUnlocked = false
                var vMissingMagic = false

                for (folder in foldersToScan) {
                    if (!Rpf3KeyManager.isUnlocked(ctx)) {
                        val ivRes = Rpf3KeyManager.importFromFolder(ctx, folder)
                        if (ivRes is Rpf3KeyManager.ImportResult.Success) {
                            ivNewlyUnlocked = true
                        }
                    }
                    if (!Rpf7KeyManager.isUnlocked(ctx)) {
                        val vRes = Rpf7KeyManager.importFromFolder(ctx, folder, allowMagicDownload = true)
                        if (vRes is ImportResult.Success) {
                            vNewlyUnlocked = true
                        } else if (vRes is ImportResult.MissingMagicDat) {
                            vMissingMagic = true
                        }
                    }
                    if (Rpf3KeyManager.isUnlocked(ctx) && Rpf7KeyManager.isUnlocked(ctx)) {
                        break
                    }
                }

                withContext(Dispatchers.Main.immediate) {
                    val folderName = rootDoc?.name ?: result.lastPathSegment
                    keyPref?.summary = buildKeyStatusSummary(ctx, folderName)

                    val ivStatus = Rpf3KeyManager.getStatusLabel(ctx)
                    val vStatus = if (Rpf7KeyManager.isUnlocked(ctx)) "Unlocked" else "Locked"

                    val toastMsg = when {
                        ivNewlyUnlocked && vNewlyUnlocked -> "Keys Unlocked: GTA IV/EFLC and GTA V!"
                        ivNewlyUnlocked -> "GTA IV/EFLC Key Unlocked! (GTA V: $vStatus)"
                        vNewlyUnlocked -> "GTA V Keys Unlocked! (GTA IV/EFLC: $ivStatus)"
                        Rpf3KeyManager.isUnlocked(ctx) && Rpf7KeyManager.isUnlocked(ctx) -> "All game keys already unlocked! (GTA IV/EFLC: Unlocked, GTA V: Unlocked)"
                        vMissingMagic -> "GTA5.exe / GTA5_Enhanced.exe detected, but magic.dat could not be downloaded (offline?). Check internet connection. (GTA IV/EFLC: $ivStatus)"
                        else -> "No game keys found in selected folder. (GTA IV/EFLC: $ivStatus • GTA V: $vStatus)"
                    }
                    Toast.makeText(ctx, toastMsg, Toast.LENGTH_LONG).show()

                    val now = System.currentTimeMillis()
                    sharedPref.edit()
                        .putLong("game_keys_updated", now)
                        .apply()
                }
            }
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.root_preferences, rootKey)

            val builtInSkinPref = findPreference<ListPreference>(BuiltInSkin.PREF_KEY)
            builtInSkinPref?.let { pref ->
                pref.summaryProvider = Preference.SummaryProvider<ListPreference> { listPref ->
                    val label = listPref.entry ?: BuiltInSkin.REVAMPED.displayName
                    "$label — Matching Dynamic Themes automatically override the built-in skin on the Radio screen when Dynamic Theme is enabled."
                }
            }

            val gen2EnginePref = findPreference<ListPreference>(getString(R.string.gen2_broadcast_engine_mode_key))
            gen2EnginePref?.let { pref ->
                pref.summaryProvider = Preference.SummaryProvider<ListPreference> { listPref ->
                    val valStr = listPref.value ?: "enhanced_rdhq_hybrid"
                    val label = listPref.entry ?: getString(R.string.gen2_broadcast_engine_mode_hybrid)
                    if (valStr == "authentic_1to1") {
                        "$label — Original per-category ring buffers (20/40/8/15), max 2 songs/break, uniform 3-part splicing, mid-song tune-in."
                    } else {
                        "$label — Anti-repeat RDHQ, station advert rules, clean talk-show progression, full intro/outro preservation."
                    }
                }
            }

            val rpf3EnginePref = findPreference<ListPreference>(getString(R.string.rpf3_broadcast_engine_mode_key))
            rpf3EnginePref?.let { pref ->
                pref.summaryProvider = Preference.SummaryProvider<ListPreference> { listPref ->
                    val valStr = listPref.value ?: "enhanced_hybrid"
                    val label = listPref.entry ?: getString(R.string.rpf3_broadcast_engine_mode_hybrid)
                    if (valStr == "authentic_1to1") {
                        "$label — 10-slot song & 5-slot DJ history, authentic continuous mix stations, Hit-the-Post timing & -8 dB symmetric ducking, 30m TOD cooldown."
                    } else {
                        "$label — Age-biased anti-repeat selection, full discrete mix track rotation, 12m TOD cooldown, balanced -6 dB symmetric ducking."
                    }
                }
            }

            val rpf3CombinePref = findPreference<ListPreference>(Rpf3LibraryCombineMode.PREF_KEY)
            rpf3CombinePref?.let { pref ->
                val available = RadioTelemetryBridge.rpf3CombineAvailable.value
                pref.isEnabled = available
                pref.summaryProvider = Preference.SummaryProvider<ListPreference> { listPref ->
                    if (!RadioTelemetryBridge.rpf3CombineAvailable.value) {
                        getString(R.string.rpf3_library_combine_mode_requires_both)
                    } else {
                        when (Rpf3LibraryCombineMode.fromPref(listPref.value)) {
                            Rpf3LibraryCombineMode.COMBINED_UNIFIED ->
                                "${getString(R.string.rpf3_library_combine_mode_unified)} — Merges Base + Episodic into one 22-station dial in memory."
                            Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT ->
                                "${getString(R.string.rpf3_library_combine_mode_smart_split)} — Merges 5 same-host stations and splits 5 dual-personality stations into Base + (Episodic)."
                            Rpf3LibraryCombineMode.SEPARATED ->
                                "${getString(R.string.rpf3_library_combine_mode_separated)} — Keeps Base and Episodic Gen3.1 folders as separate libraries."
                        }
                    }
                }
            }

            val rpf3HeadsetPolishPref = findPreference<ListPreference>(getString(R.string.rpf3_headset_polish_mode_key))
            rpf3HeadsetPolishPref?.let { pref ->
                pref.summaryProvider = Preference.SummaryProvider<ListPreference> { listPref ->
                    val label = listPref.entry ?: getString(R.string.rpf3_headset_polish_mode_off)
                    "$label — ${getString(R.string.rpf3_headset_polish_mode_summary_note)}"
                }
            }

            val rpf7EnginePref = findPreference<ListPreference>(getString(R.string.rpf7_broadcast_engine_mode_key))
            rpf7EnginePref?.let { pref ->
                pref.summaryProvider = Preference.SummaryProvider<ListPreference> { listPref ->
                    val valStr = listPref.value ?: "enhanced_hybrid"
                    val label = listPref.entry ?: getString(R.string.rpf7_broadcast_engine_mode_hybrid)
                    if (valStr == "authentic_1to1") {
                        "$label — 10-slot ring buffers, 600s News / 90s Solo / 180s Lead-In / 60s TOD cooldowns, Morning/Evening-only TOD, -6 dB equal-power ducking, 0 ms Hit-the-Post pad."
                    } else {
                        "$label — RDHQ anti-starvation queues, mobile-tuned TOD & solos, pre-roll intro fallback, smooth -4.4 dB equal-power ducking."
                    }
                }
            }

            val pathPref = findPreference<Preference>(getString(R.string.radio_folders_uri_key))
            pathPref?.setOnPreferenceClickListener {
                libraryResultLauncher.launch(null)
                true
            }

            val gameKeyPref = findPreference<Preference>("game_key_folder_uri")
            gameKeyPref?.let { pref ->
                val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
                val savedUri = prefs.getString("game_key_folder_uri", null)
                    ?: prefs.getString("gtav_key_folder_uri", null)
                val folderName = savedUri?.let { Uri.parse(it).lastPathSegment }
                pref.summary = buildKeyStatusSummary(requireContext(), folderName)
                pref.setOnPreferenceClickListener {
                    gameKeyResultLauncher.launch(null)
                    true
                }
            }

            val rescanPref = findPreference<Preference>("rescan_library_themes")
            rescanPref?.setOnPreferenceClickListener {
                val ctx = context?.applicationContext ?: return@setOnPreferenceClickListener true
                rescanPref.summary = "Rescanning audio library & themes..."
                RadioTelemetryBridge.notifyManualRescanRequested()
                lifecycleScope.launch(Dispatchers.IO) {
                    LibraryIndexCache.invalidate(ctx)
                    DynamicThemeManager.invalidateCache(ctx)
                    TracklistCatalogCache.invalidateAll(ctx)
                    PreferenceManager.getDefaultSharedPreferences(ctx)
                        .edit()
                        .putLong("library_rescan_requested_at", System.currentTimeMillis())
                        .apply()
                    withContext(Dispatchers.Main.immediate) {
                        rescanPref.summary = getString(R.string.rescan_library_summary)
                        activity?.finish()
                    }
                }
                true
            }

            val themePathPref = findPreference<Preference>(getString(R.string.dynamic_theme_uri_key))
            themePathPref?.setOnPreferenceClickListener {
                themeResultLauncher.launch(null)
                true
            }

            val scanPref = findPreference<Preference>(getString(R.string.scan_album_art_key))
            scanPref?.setOnPreferenceClickListener {
                if (AlbumArtBulkScanner.state.value.isScanning) {
                    AlbumArtBulkScanner.cancelScan()
                    Toast.makeText(requireContext(), "Album art scan cancelled.", Toast.LENGTH_SHORT).show()
                } else {
                    AlbumArtBulkScanner.startScan(requireContext())
                }
                true
            }

            val clearArtPref = findPreference<Preference>("clear_album_art_cache")
            clearArtPref?.let { pref ->
                updateClearArtSummary(pref)
                pref.setOnPreferenceClickListener {
                    val ctx = requireContext()
                    val (count, _) = AlbumArtDownloader.getAlbumArtCacheStats(ctx)
                    if (count == 0) {
                        Toast.makeText(ctx, "Album art cache is already empty.", Toast.LENGTH_SHORT).show()
                    } else {
                        AlertDialog.Builder(ctx)
                            .setTitle(R.string.clear_album_art_title)
                            .setMessage("Delete all cached album covers and album titles? You can re-download them anytime via Scan & Download All Album Art.")
                            .setPositiveButton("Delete") { _, _ ->
                                AlbumArtBulkScanner.cancelScan("Scan cancelled due to cache clear.")
                                lifecycleScope.launch(Dispatchers.IO) {
                                    val (_, delBytes) = AlbumArtDownloader.clearAlbumArtCache(ctx)
                                    val freedMb = String.format(Locale.US, "%.2f MB", delBytes / (1024.0 * 1024.0))
                                    withContext(Dispatchers.Main.immediate) {
                                        updateClearArtSummary(pref)
                                        Toast.makeText(ctx, "Album art cache cleared ($freedMb freed).", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    true
                }
            }

            val verbosePref = findPreference<Preference>(getString(R.string.verbose_logging_key))
            verbosePref?.setOnPreferenceChangeListener { _, newValue ->
                val enabled = newValue as? Boolean ?: true
                GTRadioLogger.setVerboseEnabled(enabled)
                GTRadioLogger.syncMainThreadWatchdog()
                if (enabled) {
                    GTRadioLogger.checkHistoricalExitReasons(requireContext())
                }
                true
            }

            val logsPref = findPreference<Preference>(getString(R.string.view_logs_key))
            logsPref?.setOnPreferenceClickListener {
                showDiagnosticLogsDialog()
                true
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            lastCompletedVersion = AlbumArtBulkScanner.state.value.completedVersion
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    AlbumArtBulkScanner.state.collect { scanState ->
                        val scanPref = findPreference<Preference>(getString(R.string.scan_album_art_key))
                        if (scanPref != null) {
                            if (scanState.isScanning) {
                                scanPref.title = "Cancel Album Art Scan"
                                scanPref.summary = if (scanState.progressTotal > 0) {
                                    "Scanning (${scanState.progressCurrent} / ${scanState.progressTotal}): ${scanState.currentTrackLabel} (tap to cancel)"
                                } else {
                                    scanState.statusMessage ?: "Preparing tracklists... tap to cancel"
                                }
                            } else {
                                scanPref.title = getString(R.string.scan_album_art_title)
                                scanPref.summary = scanState.statusMessage ?: getString(R.string.scan_album_art_summary)
                            }
                        }
                        if (!scanState.isScanning && scanState.completedVersion != lastCompletedVersion) {
                            lastCompletedVersion = scanState.completedVersion
                            val clearArtPref = findPreference<Preference>("clear_album_art_cache")
                            if (clearArtPref != null) {
                                updateClearArtSummary(clearArtPref)
                            }
                        }
                    }
                }
            }
        }

        override fun onResume() {
            super.onResume()
            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .registerOnSharedPreferenceChangeListener(skinPrefListener)
            val clearArtPref = findPreference<Preference>("clear_album_art_cache")
            if (clearArtPref != null) {
                updateClearArtSummary(clearArtPref)
            }
        }

        override fun onPause() {
            PreferenceManager.getDefaultSharedPreferences(requireContext())
                .unregisterOnSharedPreferenceChangeListener(skinPrefListener)
            super.onPause()
        }

        private fun showDiagnosticLogsDialog() {
            val ctx = requireContext()
            var reportText = GTRadioLogger.buildDiagnosticReport(ctx)
            val tv = TextView(ctx).apply {
                text = reportText
                textSize = 11f
                setPadding(32, 24, 32, 24)
                setTextIsSelectable(true)
            }
            val scroll = ScrollView(ctx).apply { addView(tv) }

            AlertDialog.Builder(ctx)
                .setTitle("Diagnostic Logs")
                .setView(scroll)
                .setPositiveButton("Copy Report") { _, _ ->
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("GTRadio Diagnostic Report", reportText))
                    Toast.makeText(ctx, "Diagnostic report copied to clipboard!", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Clear Logs") { _, _ ->
                    GTRadioLogger.clearLogs(ctx)
                    reportText = GTRadioLogger.buildDiagnosticReport(ctx)
                    tv.text = reportText
                    Toast.makeText(ctx, "Logs cleared.", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }

        private fun updateClearArtSummary(pref: Preference, ctxOverride: Context? = null) {
            val ctx = ctxOverride ?: context ?: return
            val (count, bytes) = AlbumArtDownloader.getAlbumArtCacheStats(ctx)
            if (count == 0) {
                pref.summary = "Cache is empty (0.00 MB)."
            } else {
                val sizeStr = String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
                pref.summary = "$count file(s) • $sizeStr cached offline. Tap to delete."
            }
        }
    }
}
