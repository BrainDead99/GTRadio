package com.sc.gtradio

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.databinding.FragmentGrouplistBinding
import com.sc.gtradio.databinding.FragmentStationgroupitemBinding
import com.sc.gtradio.media.EMPTY_PLAYBACK_STATE
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.NOTHING_PLAYING
import com.sc.gtradio.media.SubscriptionCallback
import com.sc.gtradio.media.core.LibraryScanStage
import com.sc.gtradio.media.core.RadioConfIni
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.TracklistContract
import com.sc.gtradio.skins.BuiltInSkin
import com.sc.gtradio.skins.SkinStyleTokens
import com.sc.gtradio.ui.RevampedCustomizationSheet
import com.sc.gtradio.ui.RevampedDetailPagesController
import com.sc.gtradio.ui.RevampedExpandedPlayerController
import com.sc.gtradio.ui.RevampedHubController
import com.sc.gtradio.utils.InjectorUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class GroupList : Fragment() {
    companion object {
        @Volatile
        private var cachedProcessPermUri: String? = null
        @Volatile
        private var cachedProcessPermValid: Boolean = false
    }

    private var _binding: FragmentGrouplistBinding? = null
    private var musicServiceConnection: MusicServiceConnection? = null
    private var isFolderScanPending = false
    private var isRadarScannerActive = false
    private var hasReceivedNonEmptyOrFinished = false
    private var isRootSubscribed = false
    private var lastSubmittedChildrenSig: String? = null
    private var lastHandledManualRescanSeq: Long = 0L
    private var scannerDismissJob: Job? = null
    private var permissionVerifyJob: Job? = null
    private var playbackCoalesceJob: Job? = null
    private var revampedHubController: RevampedHubController? = null
    private var revampedDetailController: RevampedDetailPagesController? = null
    private var revampedExpandedPlayerController: RevampedExpandedPlayerController? = null
    private var revampedCustomizationSheet: RevampedCustomizationSheet? = null
    private var pendingImagePickCallback: ((Uri) -> Unit)? = null
    private var pendingWriteGrantCallback: (() -> Unit)? = null
    private var pendingIconFolderPickCallback: ((Uri) -> Unit)? = null
    private var revampedHubRevealed = false

    private val revampedBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val handled = revampedExpandedPlayerController?.handleBackPress() == true ||
                revampedDetailController?.handleBackPress() == true ||
                revampedHubController?.handleBackPress() == true
            if (!handled) {
                isEnabled = false
                activity?.onBackPressedDispatcher?.onBackPressed()
                syncBackCallbackEnabled()
            }
        }
    }

    private fun isRevampedHubSkin(): Boolean {
        val ctx = context ?: return false
        return BuiltInSkin.fromPrefs(ctx) == BuiltInSkin.REVAMPED
    }

    private fun syncBackCallbackEnabled() {
        revampedBackCallback.isEnabled = _binding != null &&
            isRevampedHubSkin() &&
            binding.revampedHub.revampedHubRoot.visibility == View.VISIBLE &&
            (binding.revampedHub.drillDownLayer.visibility == View.VISIBLE ||
                binding.revampedHub.revampedDetailHost.visibility == View.VISIBLE ||
                binding.revampedHub.revampedExpandedPlayerHost.visibility == View.VISIBLE)
    }

    private fun buildChildrenSignature(children: List<MediaItem>): String {
        if (children.isEmpty()) return ""
        return children.joinToString("|") { item ->
            val meta = item.mediaMetadata
            val indexing = meta.extras?.getBoolean("is_indexing", false) ?: false
            val stCount = meta.extras?.getInt("station_count", -1) ?: -1
            "${item.mediaId}:${meta.title}:${meta.subtitle}:${meta.artworkUri}:$indexing:$stCount"
        }
    }

    private val subscriptionCallback = object : SubscriptionCallback() {
        override fun onChildrenLoaded(parentId: String, children: List<MediaItem>) {
            if (_binding == null || !isAdded) return
            val sig = buildChildrenSignature(children)
            if (sig == lastSubmittedChildrenSig && children.isNotEmpty() && !isRadarScannerActive) {
                return
            }
            lastSubmittedChildrenSig = sig
            GTRadioLogger.log("GroupList.onChildrenLoaded: parentId=$parentId, count=${children.size}")
            val hasValidFolder = hasValidLibraryPermission()
            val scanActive = isFolderScanPending || RadioTelemetryBridge.isLibraryScanning.value
            if (children.isEmpty()) {
                binding.stationList.visibility = View.GONE
                binding.revampedHub.revampedHubRoot.visibility = View.GONE
                if (hasValidFolder) {
                    showWelcomeOverlay(false)
                    if (scanActive) {
                        if (isRadarScannerActive) {
                            showRadarScannerOverlay(true)
                            showLoadingOverlay(false)
                        } else {
                            showLoadingOverlay(true)
                        }
                        binding.textviewNogroups.visibility = View.INVISIBLE
                        binding.sadFaceIcon.visibility = View.INVISIBLE
                    } else {
                        hasReceivedNonEmptyOrFinished = true
                        finishRadarScannerIfActive()
                        showLoadingOverlay(false)
                        binding.textviewNogroups.visibility = View.VISIBLE
                        binding.sadFaceIcon.visibility = View.VISIBLE
                        (activity as? MainActivity)?.notifyHubFirstFrameReady()
                    }
                } else {
                    isFolderScanPending = false
                    dismissRadarScannerImmediate()
                    showLoadingOverlay(false)
                    binding.textviewNogroups.visibility = View.INVISIBLE
                    binding.sadFaceIcon.visibility = View.INVISIBLE
                    showWelcomeOverlay(true)
                }
            } else {
                val stillScanning = RadioTelemetryBridge.isLibraryScanning.value
                if (!stillScanning) {
                    isFolderScanPending = false
                    hasReceivedNonEmptyOrFinished = true
                    finishRadarScannerIfActive()
                }
                showLoadingOverlay(false)
                showWelcomeOverlay(false)
                binding.textviewNogroups.visibility = View.INVISIBLE
                binding.sadFaceIcon.visibility = View.INVISIBLE
                if (isRevampedHubSkin()) {
                    binding.stationList.visibility = View.GONE
                    val hubRoot = binding.revampedHub.revampedHubRoot
                    if (hubRoot.visibility != View.VISIBLE) {
                        hubRoot.visibility = View.VISIBLE
                        if (!revampedHubRevealed) {
                            revampedHubRevealed = true
                            val splashCovering = (activity as? MainActivity)?.isSplashOverlayShowing() == true
                            if (splashCovering) {
                                // Stage 2 splash cross-fades directly into the loaded Hub with zero white gap
                                hubRoot.alpha = 1f
                            } else {
                                hubRoot.alpha = 0f
                                hubRoot.animate().alpha(1f).setDuration(220L).start()
                            }
                        }
                    }
                    revampedHubController?.onRootGroupsUpdated(children)
                    syncRevampedChromeMode()
                } else {
                    binding.revampedHub.revampedHubRoot.visibility = View.GONE
                    binding.stationList.visibility = View.VISIBLE
                    (activity as? MainActivity)?.notifyHubFirstFrameReady()
                }
            }
            listAdapter.submitList(children)
        }
    }

    private val listAdapter = StationGroupMediaItemListAdapter { clickedItem ->
        val groupName = clickedItem.mediaMetadata.title?.toString() ?: ""
        musicServiceConnection?.sendCommand(
            "setActiveStationGroupId",
            Bundle().apply {
                putString("stationGroupId", clickedItem.mediaId)
                putString("groupName", groupName)
            }
        )
        (activity as MainActivity).navigateToRadioList(clickedItem.mediaId, groupName)
    }

    private val binding get() = _binding!!

    private val contract = object : ActivityResultContracts.OpenDocumentTree() {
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

    private val customIconPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val cb = pendingImagePickCallback
        pendingImagePickCallback = null
        if (uri != null) {
            cb?.invoke(uri)
        }
    }

    private val customIconFolderPickerLauncher = registerForActivityResult(contract) { uri: Uri? ->
        val cb = pendingIconFolderPickCallback
        pendingIconFolderPickCallback = null
        if (uri != null) {
            cb?.invoke(uri)
        }
    }

    private val grantWriteAccessLauncher = registerForActivityResult(contract) { result: Uri? ->
        val cb = pendingWriteGrantCallback
        pendingWriteGrantCallback = null
        if (result == null) return@registerForActivityResult
        try {
            activity?.contentResolver?.takePersistableUriPermission(
                result,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
            runCatching {
                activity?.contentResolver?.takePersistableUriPermission(result, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        cachedProcessPermUri = null
        cachedProcessPermValid = false
        cb?.invoke()
    }

    private val permissionResultLauncher = registerForActivityResult(contract) { result: Uri? ->
        if (result == null) {
            GTRadioLogger.log("GroupList: Folder picker cancelled by user.")
            return@registerForActivityResult
        }
        GTRadioLogger.log("GroupList: Folder selected: $result")
        try {
            activity?.contentResolver?.takePersistableUriPermission(
                result,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
            try {
                activity?.contentResolver?.takePersistableUriPermission(result, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                GTRadioLogger.log("GroupList: takePersistableUriPermission error", e)
            }
        }
        cachedProcessPermUri = result.toString()
        cachedProcessPermValid = true
        RevampedHubController.invalidateSessionCache()
        isFolderScanPending = true
        hasReceivedNonEmptyOrFinished = false
        startRadarScannerForScan()
        val sharedPref = activity?.applicationContext?.let { PreferenceManager.getDefaultSharedPreferences(it) }
        with(sharedPref?.edit()) {
            this?.putString(getString(R.string.radio_folders_uri_key), result.toString())
            this?.apply()
        }
        updateLibrarySelectedComponents()
        reloadRootSubscription()
    }

    private val sharedPrefListener = GroupListOnSharedPrefChange()
    private inner class GroupListOnSharedPrefChange : SharedPreferences.OnSharedPreferenceChangeListener {
        override fun onSharedPreferenceChanged(prefs: SharedPreferences?, key: String?) {
            if (prefs != null && _binding != null && isAdded && key == getString(R.string.radio_folders_uri_key)) {
                updateLibrarySelectedComponents()
                reloadRootSubscription()
            }
        }
    }

    private fun reloadRootSubscription() {
        if (_binding != null && hasValidLibraryPermission() && listAdapter.currentList.isEmpty()) {
            if (isRadarScannerActive) {
                showRadarScannerOverlay(true)
            } else {
                showLoadingOverlay(true)
            }
        }
        isRootSubscribed = true
        musicServiceConnection?.unsubscribe("root", subscriptionCallback)
        musicServiceConnection?.subscribe("root", subscriptionCallback)
    }

    private fun startRadarScannerForScan() {
        val b = _binding ?: return
        scannerDismissJob?.cancel()
        scannerDismissJob = null
        permissionVerifyJob?.cancel()
        permissionVerifyJob = null
        playbackCoalesceJob?.cancel()
        playbackCoalesceJob = null
        isRadarScannerActive = true
        b.revampedScannerOverlay.alpha = 1f
        b.revampedScannerOverlay.resetForNewScan()
        showWelcomeOverlay(false)
        showLoadingOverlay(false)
        showRadarScannerOverlay(true)
    }

    private fun finishRadarScannerIfActive() {
        if (!isRadarScannerActive) return
        val b = _binding ?: return
        if (scannerDismissJob?.isActive == true) return
        b.revampedScannerOverlay.setScanStage(LibraryScanStage.COMPLETE)
        scannerDismissJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(380L)
            val currentBinding = _binding ?: return@launch
            currentBinding.revampedScannerOverlay.animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction {
                    if (_binding != null) {
                        isRadarScannerActive = false
                        currentBinding.revampedScannerOverlay.visibility = View.GONE
                        currentBinding.revampedScannerOverlay.alpha = 1f
                        syncRevampedChromeMode()
                    }
                }
                .start()
        }
    }

    private fun dismissRadarScannerImmediate() {
        scannerDismissJob?.cancel()
        scannerDismissJob = null
        permissionVerifyJob?.cancel()
        permissionVerifyJob = null
        playbackCoalesceJob?.cancel()
        playbackCoalesceJob = null
        isRadarScannerActive = false
        _binding?.revampedScannerOverlay?.apply {
            animate().cancel()
            visibility = View.GONE
            alpha = 1f
        }
        syncRevampedChromeMode()
    }

    private fun showWelcomeOverlay(show: Boolean) {
        val b = _binding ?: return
        b.welcomeOverlay.visibility = if (show) View.VISIBLE else View.GONE
        syncRevampedChromeMode()
        if (show) {
            (activity as? MainActivity)?.dismissSplashForWelcome()
        }
    }

    private fun showRadarScannerOverlay(show: Boolean) {
        val b = _binding ?: return
        b.revampedScannerOverlay.visibility = if (show) View.VISIBLE else View.GONE
        syncRevampedChromeMode()
        if (show) {
            (activity as? MainActivity)?.notifyHubFirstFrameReady()
        }
    }

    private fun syncRevampedChromeMode() {
        val b = _binding ?: return
        val hubVisible = isRevampedHubSkin() &&
            b.revampedHub.revampedHubRoot.visibility == View.VISIBLE
        val overlayVisible = hubVisible ||
            b.welcomeOverlay.visibility == View.VISIBLE ||
            b.revampedScannerOverlay.visibility == View.VISIBLE
        (activity as? MainActivity)?.setRevampedOverlayChromeMode(overlayVisible)
        syncBackCallbackEnabled()
    }

    private fun showLoadingOverlay(show: Boolean) {
        val b = _binding ?: return
        val ctx = context ?: return
        if (!show || isRadarScannerActive || isRevampedHubSkin()) {
            b.groupLoadingProgress.visibility = View.GONE
            b.skinBootOverlay.visibility = View.GONE
            return
        }
        val skin = BuiltInSkin.fromPrefs(ctx)
        if (skin == BuiltInSkin.MODERN_HEAD_UNIT) {
            b.groupLoadingProgress.visibility = View.GONE
            b.skinBootOverlay.visibility = View.VISIBLE
        } else {
            b.skinBootOverlay.visibility = View.GONE
            b.groupLoadingProgress.visibility = View.VISIBLE
        }
    }

    private fun hasValidLibraryPermission(forceRefresh: Boolean = false): Boolean {
        val ctx = context?.applicationContext ?: return false
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(ctx)
        val radioUri = sharedPref.getString(getString(R.string.radio_folders_uri_key), "")
        if (radioUri.isNullOrEmpty()) {
            cachedProcessPermUri = null
            cachedProcessPermValid = false
            return false
        }
        if (!forceRefresh && cachedProcessPermUri == radioUri) {
            return cachedProcessPermValid
        }
        // Avoid synchronous system_server persistedUriPermissions Binder IPC on the Main thread
        // during ActivityThread$H msg 159 resume; validate off-main and update only if revoked.
        scheduleAsyncPermissionCheck(ctx, radioUri)
        return if (cachedProcessPermUri == radioUri) cachedProcessPermValid else true
    }

    private fun scheduleAsyncPermissionCheck(appCtx: Context, radioUri: String) {
        val lifecycleOwner = runCatching { viewLifecycleOwner }.getOrNull() ?: return
        if (permissionVerifyJob?.isActive == true && cachedProcessPermUri == radioUri) return
        permissionVerifyJob?.cancel()
        permissionVerifyJob = lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val valid = try {
                appCtx.contentResolver.persistedUriPermissions.any { x ->
                    x.uri == Uri.parse(radioUri) && x.isReadPermission
                }
            } catch (_: Throwable) {
                false
            }
            val changed = (cachedProcessPermUri != radioUri || cachedProcessPermValid != valid)
            cachedProcessPermUri = radioUri
            cachedProcessPermValid = valid
            if (changed && !valid) {
                withContext(Dispatchers.Main.immediate) {
                    if (_binding != null && isAdded) {
                        updateLibrarySelectedComponents()
                    }
                }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        GTRadioLogger.init(requireContext())
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(requireActivity().applicationContext)
        sharedPref.registerOnSharedPreferenceChangeListener(sharedPrefListener)

        if (musicServiceConnection == null) {
            musicServiceConnection = InjectorUtils.provideMusicServiceConnection(requireContext())
        }

        lastHandledManualRescanSeq = RadioTelemetryBridge.manualRescanSequence.value
        _binding = FragmentGrouplistBinding.inflate(inflater, container, false)
        return binding.root
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val density = resources.displayMetrics.density
        val basePadH = (24f * density).roundToInt()
        val basePadTop = (36f * density).roundToInt()
        val basePadBottom = (28f * density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.welcomeOverlay) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.welcomeContentContainer.updatePadding(
                left = basePadH + sys.left,
                top = basePadTop + sys.top,
                right = basePadH + sys.right,
                bottom = basePadBottom + sys.bottom
            )
            insets
        }

        // Tactile SpringAnimation press feedback on the Select Audio Folder CTA pill
        val ctaBtn = binding.welcomeSelectFolderBtn
        val scaleDownX = SpringAnimation(ctaBtn, DynamicAnimation.SCALE_X, 0.96f).apply {
            spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
            spring.stiffness = 650f
        }
        val scaleDownY = SpringAnimation(ctaBtn, DynamicAnimation.SCALE_Y, 0.96f).apply {
            spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
            spring.stiffness = 650f
        }
        val scaleUpX = SpringAnimation(ctaBtn, DynamicAnimation.SCALE_X, 1.0f).apply {
            spring.dampingRatio = 0.55f
            spring.stiffness = 420f
        }
        val scaleUpY = SpringAnimation(ctaBtn, DynamicAnimation.SCALE_Y, 1.0f).apply {
            spring.dampingRatio = 0.55f
            spring.stiffness = 420f
        }
        ctaBtn.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scaleUpX.cancel()
                    scaleUpY.cancel()
                    scaleDownX.start()
                    scaleDownY.start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    scaleDownX.cancel()
                    scaleDownY.cancel()
                    scaleUpX.start()
                    scaleUpY.start()
                }
            }
            false
        }
        ctaBtn.setOnClickListener {
            GTRadioLogger.log("GroupList: Select Audio Folder CTA tapped, launching SAF folder picker.")
            permissionResultLauncher.launch(null)
        }

        binding.stationList.layoutManager = LinearLayoutManager(context)
        binding.stationList.adapter = listAdapter

        if (isRevampedHubSkin()) {
            binding.root.setBackgroundColor(android.graphics.Color.parseColor("#F8F5FF"))
            binding.stationList.visibility = View.GONE
            binding.groupLoadingProgress.visibility = View.GONE
            binding.skinBootOverlay.visibility = View.GONE
            val conn = musicServiceConnection
            if (conn != null) {
                val controller = RevampedHubController(
                    context = requireContext(),
                    binding = binding.revampedHub,
                    scope = viewLifecycleOwner.lifecycleScope,
                    musicServiceConnection = conn
                )
                val detailController = RevampedDetailPagesController(
                    context = requireContext(),
                    detailHost = controller.detailHostContainer,
                    scope = viewLifecycleOwner.lifecycleScope,
                    musicServiceConnection = conn,
                    onVisibilityChanged = { syncBackCallbackEnabled() },
                    underlyingViewProvider = { controller.activeUnderlyingViewForDetail() }
                )
                val expandedController = RevampedExpandedPlayerController(
                    context = requireContext(),
                    hostContainer = controller.expandedPlayerHostContainer,
                    scope = viewLifecycleOwner.lifecycleScope,
                    musicServiceConnection = conn,
                    onVisibilityChanged = { syncBackCallbackEnabled() },
                    onExpansionProgressChanged = { progress ->
                        controller.applyExpandedPlayerDepth(progress)
                    }
                )

                controller.onOpenMusicStationDetail = { station, anchor ->
                    detailController.openStationDetail(station, anchor)
                }
                controller.onHomeFirstFrameBound = {
                    (activity as? MainActivity)?.notifyHubFirstFrameReady()
                }
                controller.onOpenShowDetail = { show, anchor ->
                    detailController.openShowDetail(show, anchor)
                }
                controller.onExpandMiniPlayer = {
                    expandedController.expand()
                }
                controller.onMiniPlayerDragStart = {
                    expandedController.beginInteractiveExpand()
                }
                controller.onMiniPlayerDragProgress = { progress ->
                    expandedController.updateInteractiveDragProgress(progress)
                }
                controller.onMiniPlayerDragEnd = { velocityY ->
                    expandedController.finishInteractiveDrag(velocityY)
                }

                val customizationSheet = RevampedCustomizationSheet(
                    context = requireContext(),
                    scope = viewLifecycleOwner.lifecycleScope,
                    musicServiceConnection = conn,
                    onRequestImagePick = { onPicked ->
                        pendingImagePickCallback = onPicked
                        customIconPickerLauncher.launch(RadioConfIni.ALLOWED_PICKER_MIME_TYPES)
                    },
                    onRequestGrantWriteAccess = { initialTreeUri, onGranted ->
                        pendingWriteGrantCallback = onGranted
                        val fallbackRoot = PreferenceManager.getDefaultSharedPreferences(requireContext().applicationContext)
                            .getString(getString(R.string.radio_folders_uri_key), null)
                            ?.takeIf { it.isNotBlank() }
                            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                        grantWriteAccessLauncher.launch(fallbackRoot ?: initialTreeUri)
                    },
                    onRequestFolderPick = { onPicked ->
                        pendingIconFolderPickCallback = onPicked
                        customIconFolderPickerLauncher.launch(null)
                    }
                )
                revampedCustomizationSheet = customizationSheet

                controller.onCustomizeSeries = { target ->
                    customizationSheet.showSeriesEditor(target) { newName, newLogo ->
                        lastSubmittedChildrenSig = null
                        controller.refreshSeriesAfterCustomization(
                            groupId = target.groupId,
                            newDisplayName = newName,
                            updateDisplayName = true,
                            newLogoUri = newLogo,
                            updateLogo = true
                        )
                    }
                }
                controller.onCustomizeItem = { target ->
                    customizationSheet.showItemIconEditor(target) { _ ->
                        controller.refreshSeriesAfterCustomization(groupId = target.groupId)
                    }
                }
                detailController.onCustomizeStation = { station ->
                    controller.buildItemTargetForTracklistStation(station)?.let { target ->
                        customizationSheet.showItemIconEditor(target) { newUri ->
                            detailController.refreshActiveStationIcon(newUri)
                            controller.refreshSeriesAfterCustomization(groupId = target.groupId)
                        }
                    }
                }
                detailController.onCustomizeShow = { show ->
                    controller.buildItemTargetForShow(show)?.let { target ->
                        customizationSheet.showItemIconEditor(target) { newUri ->
                            detailController.refreshActiveShowIcon(newUri)
                            controller.refreshSeriesAfterCustomization(groupId = target.groupId)
                        }
                    }
                }

                revampedHubController = controller
                revampedDetailController = detailController
                revampedExpandedPlayerController = expandedController

                // Restore hydrated Hub immediately on activity recreation/resume to prevent white flash
                if (controller.hasHydratedSeries() && hasValidLibraryPermission()) {
                    binding.revampedHub.revampedHubRoot.visibility = View.VISIBLE
                    binding.revampedHub.revampedHubRoot.alpha = 1f
                    revampedHubRevealed = true
                    (activity as? MainActivity)?.notifyHubFirstFrameReady()
                }

                fun dispatchPlaybackSnapshot() {
                    val state = conn.playbackState.value ?: EMPTY_PLAYBACK_STATE
                    val meta = conn.nowPlaying.value ?: NOTHING_PLAYING
                    val extras = conn.sessionExtras.value
                    val shuffle = extras?.getBoolean(TracklistContract.EXTRA_SHUFFLE_ENABLED, false) == true
                    controller.onPlaybackSnapshotUpdated(state, meta, extras)
                    expandedController.onPlaybackStateUpdated(state)
                    expandedController.onNowPlayingUpdated(meta)
                    expandedController.onSessionExtrasUpdated(extras)
                    detailController.onPlaybackUpdated(
                        state = state,
                        nowPlaying = meta,
                        shuffleEnabled = shuffle,
                        miniPlayerShown = controller.isMiniPlayerShown()
                    )
                }

                fun schedulePlaybackSnapshot() {
                    if (playbackCoalesceJob?.isActive == true) return
                    playbackCoalesceJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                        if (_binding != null && isAdded) {
                            dispatchPlaybackSnapshot()
                        }
                    }
                }

                conn.playbackState.observe(viewLifecycleOwner) { schedulePlaybackSnapshot() }
                conn.nowPlaying.observe(viewLifecycleOwner) { schedulePlaybackSnapshot() }
                conn.sessionExtras.observe(viewLifecycleOwner) { schedulePlaybackSnapshot() }
            }
            requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, revampedBackCallback)
            binding.revampedHub.drillDownLayer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                syncBackCallbackEnabled()
            }
        }

        applySkinTokens()
        updateLibrarySelectedComponents()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    RadioTelemetryBridge.manualRescanSequence.collect { seq ->
                        if (_binding == null || !isAdded) return@collect
                        if (seq > lastHandledManualRescanSeq && hasValidLibraryPermission()) {
                            lastHandledManualRescanSeq = seq
                            RevampedHubController.invalidateSessionCache()
                            isFolderScanPending = true
                            hasReceivedNonEmptyOrFinished = false
                            startRadarScannerForScan()
                            reloadRootSubscription()
                        }
                    }
                }
                launch {
                    RadioTelemetryBridge.scanStage.collect { stage ->
                        if (_binding == null || !isAdded) return@collect
                        if (isRadarScannerActive) {
                            binding.revampedScannerOverlay.setScanStage(stage)
                        }
                    }
                }
                launch {
                    var wasScanning = RadioTelemetryBridge.isLibraryScanning.value
                    RadioTelemetryBridge.isLibraryScanning.collect { scanning ->
                        if (_binding == null || !isAdded) return@collect
                        if (scanning) {
                            isFolderScanPending = true
                            if (hasValidLibraryPermission()) {
                                // Show the Frequency-Radar Scanner whenever a real SAF scan (cache MISS) runs
                                if (!isRadarScannerActive) {
                                    startRadarScannerForScan()
                                    binding.revampedScannerOverlay.setScanStage(RadioTelemetryBridge.scanStage.value)
                                }
                                binding.textviewNogroups.visibility = View.INVISIBLE
                                binding.sadFaceIcon.visibility = View.INVISIBLE
                            }
                        } else if (wasScanning) {
                            isFolderScanPending = false
                            if (hasValidLibraryPermission()) {
                                if (listAdapter.currentList.isEmpty()) {
                                    reloadRootSubscription()
                                } else {
                                    finishRadarScannerIfActive()
                                }
                            }
                        }
                        wasScanning = scanning
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        revampedExpandedPlayerController?.onStart()
        // Avoid redundant unsubscribe+resubscribe IPC bursts on resume when already subscribed & hydrated
        if (!isRootSubscribed || lastSubmittedChildrenSig.isNullOrEmpty()) {
            isRootSubscribed = true
            musicServiceConnection?.subscribe("root", subscriptionCallback)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isRevampedHubSkin()) {
            applySkinTokens()
        }
        revampedHubController?.onResume()
        revampedDetailController?.onResume()
        revampedExpandedPlayerController?.onResume()
        if (RadioTelemetryBridge.manualRescanSequence.value > lastHandledManualRescanSeq && hasValidLibraryPermission(forceRefresh = true)) {
            lastHandledManualRescanSeq = RadioTelemetryBridge.manualRescanSequence.value
            RevampedHubController.invalidateSessionCache()
            isFolderScanPending = true
            hasReceivedNonEmptyOrFinished = false
            lastSubmittedChildrenSig = null
            startRadarScannerForScan()
            reloadRootSubscription()
        } else if (revampedHubController?.hasHydratedSeries() != true) {
            updateLibrarySelectedComponents()
        }
        syncRevampedChromeMode()
    }

    override fun onPause() {
        revampedHubController?.onPause()
        revampedDetailController?.onPause()
        revampedExpandedPlayerController?.onPause()
        super.onPause()
    }

    private fun applySkinTokens() {
        val ctx = context ?: return
        val b = _binding ?: return
        val tokens = SkinStyleTokens.fromPrefsOrNull(ctx)
        listAdapter.updateSkinTokens(tokens)
        if (tokens == null) return

        b.root.setBackgroundColor(tokens.windowBg)
        b.textviewNogroups.setTextColor(tokens.textSecondary)
        b.groupLoadingProgress.indeterminateTintList = ColorStateList.valueOf(tokens.accentColor)

        val density = ctx.resources.displayMetrics.density
        b.skinBootOverlay.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(tokens.cardSurface)
            cornerRadius = 16f * density
            setStroke((1f * density).roundToInt().coerceAtLeast(1), tokens.cardStroke)
        }
        ImageViewCompat.setImageTintList(b.skinBootEmblem, ColorStateList.valueOf(tokens.accentColor))
        b.skinBootTitle.setTextColor(tokens.textPrimary)
        b.skinBootProgress.indeterminateTintList = ColorStateList.valueOf(tokens.accentColor)
    }

    override fun onStop() {
        super.onStop()
        revampedExpandedPlayerController?.onStop()
    }

    private fun updateLibrarySelectedComponents() {
        if (_binding == null) return
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(requireActivity().applicationContext)
        val radioUri = sharedPref?.getString(getString(R.string.radio_folders_uri_key), "")
        if (!hasValidLibraryPermission()) {
            if (!radioUri.isNullOrEmpty()) {
                with(sharedPref?.edit()) {
                    this?.putString(getString(R.string.radio_folders_uri_key), "")
                    this?.apply()
                }
            }
            isFolderScanPending = false
            dismissRadarScannerImmediate()
            showLoadingOverlay(false)
            binding.stationList.visibility = View.GONE
            binding.revampedHub.revampedHubRoot.visibility = View.GONE
            binding.textviewNogroups.visibility = View.INVISIBLE
            binding.sadFaceIcon.visibility = View.INVISIBLE
            showWelcomeOverlay(true)
        } else {
            showWelcomeOverlay(false)
            if (listAdapter.currentList.isEmpty()) {
                val activeSafScan = RadioTelemetryBridge.isLibraryScanning.value
                if (activeSafScan && !isRadarScannerActive) {
                    startRadarScannerForScan()
                    binding.revampedScannerOverlay.setScanStage(RadioTelemetryBridge.scanStage.value)
                }
                val scanActive = isFolderScanPending || activeSafScan || !hasReceivedNonEmptyOrFinished
                if (isRadarScannerActive) {
                    showRadarScannerOverlay(true)
                    showLoadingOverlay(false)
                } else {
                    showLoadingOverlay(scanActive)
                }
                binding.stationList.visibility = View.GONE
                if (scanActive) {
                    binding.textviewNogroups.visibility = View.INVISIBLE
                    binding.sadFaceIcon.visibility = View.INVISIBLE
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        scannerDismissJob?.cancel()
        scannerDismissJob = null
        permissionVerifyJob?.cancel()
        permissionVerifyJob = null
        playbackCoalesceJob?.cancel()
        playbackCoalesceJob = null
        revampedHubController?.destroy()
        revampedHubController = null
        revampedDetailController = null
        revampedExpandedPlayerController?.onStop()
        revampedExpandedPlayerController = null
        revampedHubRevealed = false
        (activity as? MainActivity)?.setRevampedOverlayChromeMode(false)
        isRootSubscribed = false
        musicServiceConnection?.unsubscribe("root", subscriptionCallback)
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(requireActivity().applicationContext)
        sharedPref.unregisterOnSharedPreferenceChangeListener(sharedPrefListener)
        _binding = null
    }
}

class StationGroupMediaItemListAdapter(
    private val itemClickedListener: (MediaItem) -> Unit
) : ListAdapter<MediaItem, StationGroupViewHolder>(MediaItemDiffCallback) {

    init {
        setHasStableIds(true)
    }

    private var skinTokens: SkinStyleTokens? = null

    override fun getItemId(position: Int): Long = getItem(position).mediaId.hashCode().toLong()

    fun updateSkinTokens(tokens: SkinStyleTokens?) {
        if (skinTokens != tokens) {
            skinTokens = tokens
            notifyItemRangeChanged(0, itemCount)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StationGroupViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        val binding = FragmentStationgroupitemBinding.inflate(inflater, parent, false)
        return StationGroupViewHolder(binding, itemClickedListener)
    }

    override fun onBindViewHolder(holder: StationGroupViewHolder, position: Int, payloads: MutableList<Any>) {
        val mediaItem = getItem(position)
        if (payloads.isEmpty()) {
            holder.item = mediaItem
            holder.titleView.text = mediaItem.mediaMetadata.title
            val subtitle = mediaItem.mediaMetadata.subtitle?.toString().orEmpty()
            val isIndexing = mediaItem.mediaMetadata.extras?.getBoolean("is_indexing", false) == true
            if (isIndexing || subtitle.isNotBlank()) {
                holder.subtitleView.text = subtitle.ifBlank { "Indexing audio archive..." }
                holder.subtitleView.visibility = View.VISIBLE
            } else {
                holder.subtitleView.visibility = View.GONE
            }
            holder.applySkinTokens(skinTokens)
            val seriesTitle = mediaItem.mediaMetadata.title?.toString().orEmpty()
            val artUri = mediaItem.mediaMetadata.artworkUri
                ?: DynamicThemeManager.resolveCachedSeriesLogoUri(seriesTitle)
            val itemTag = mediaItem.mediaId
            holder.groupArt.tag = itemTag
            val cachedBmp = artUri?.let { DynamicThemeManager.getCachedBitmap(it, 512) }
            if (cachedBmp != null) {
                holder.groupArt.setImageBitmap(cachedBmp)
            } else {
                holder.groupArt.setImageResource(R.drawable.outline_radio_24)
                if (artUri != null || seriesTitle.isNotBlank()) {
                    val ctx = holder.itemView.context.applicationContext
                    CoroutineScope(Dispatchers.IO).launch {
                        val resolvedUri = artUri ?: DynamicThemeManager.resolveSeriesLogoUri(ctx, seriesTitle)
                        val loaded = resolvedUri?.let { DynamicThemeManager.loadBitmap(ctx, it, 512) }
                        if (loaded != null) {
                            withContext(Dispatchers.Main.immediate) {
                                if (holder.bindingAdapterPosition != RecyclerView.NO_POSITION && holder.groupArt.tag == itemTag) {
                                    holder.groupArt.setImageBitmap(loaded)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onBindViewHolder(holder: StationGroupViewHolder, position: Int) {
        onBindViewHolder(holder, position, mutableListOf())
    }
}

class StationGroupViewHolder(
    binding: FragmentStationgroupitemBinding,
    itemClickedListener: (MediaItem) -> Unit
) : RecyclerView.ViewHolder(binding.root) {

    private val cardView: MaterialCardView = binding.root
    val titleView: TextView = binding.groupTitle
    val subtitleView: TextView = binding.groupSubtitle
    val groupArt: ImageView = binding.groupArt
    var item: MediaItem? = null

    init {
        binding.root.setOnClickListener { item?.let { itemClickedListener(it) } }
    }

    fun applySkinTokens(tokens: SkinStyleTokens?) {
        if (tokens == null) return
        val density = cardView.resources.displayMetrics.density
        cardView.setCardBackgroundColor(tokens.cardSurface)
        cardView.strokeColor = tokens.cardStroke
        cardView.strokeWidth = (tokens.cardStrokeWidthDp * density).roundToInt()
        cardView.radius = tokens.cardCornerRadiusDp * density
        titleView.setTextColor(tokens.textPrimary)
        subtitleView.setTextColor(tokens.textSecondary)
    }
}
