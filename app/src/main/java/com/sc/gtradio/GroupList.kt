package com.sc.gtradio

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.ImageViewCompat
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
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.SubscriptionCallback
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.skins.BuiltInSkin
import com.sc.gtradio.skins.SkinStyleTokens
import com.sc.gtradio.utils.InjectorUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class GroupList : Fragment() {
    private var _binding: FragmentGrouplistBinding? = null
    private var musicServiceConnection: MusicServiceConnection? = null
    private var isFolderScanPending = false
    private var hasReceivedNonEmptyOrFinished = false
    private var lastSubmittedChildrenSig: String? = null

    private fun buildChildrenSignature(children: List<MediaItem>): String {
        if (children.isEmpty()) return ""
        return children.joinToString("|") { item ->
            val meta = item.mediaMetadata
            val indexing = meta.extras?.getBoolean("is_indexing", false) ?: false
            "${item.mediaId}:${meta.title}:${meta.subtitle}:${meta.artworkUri}:$indexing"
        }
    }

    private val subscriptionCallback = object : SubscriptionCallback() {
        override fun onChildrenLoaded(parentId: String, children: List<MediaItem>) {
            if (_binding == null || !isAdded) return
            val sig = buildChildrenSignature(children)
            if (sig == lastSubmittedChildrenSig && children.isNotEmpty()) {
                return
            }
            lastSubmittedChildrenSig = sig
            GTRadioLogger.log("GroupList.onChildrenLoaded: parentId=$parentId, count=${children.size}")
            val hasValidFolder = hasValidLibraryPermission()
            val scanActive = isFolderScanPending || RadioTelemetryBridge.isLibraryScanning.value
            if (children.isEmpty()) {
                binding.stationList.visibility = View.GONE
                if (hasValidFolder) {
                    if (scanActive) {
                        showLoadingOverlay(true)
                        binding.textviewNogroups.visibility = View.INVISIBLE
                        binding.sadFaceIcon.visibility = View.INVISIBLE
                    } else {
                        hasReceivedNonEmptyOrFinished = true
                        showLoadingOverlay(false)
                        binding.textviewNogroups.visibility = View.VISIBLE
                        binding.sadFaceIcon.visibility = View.VISIBLE
                    }
                    binding.buttonSelect.visibility = View.GONE
                    binding.textviewNofolder.visibility = View.GONE
                    binding.textviewDisclaimer.visibility = View.GONE
                } else {
                    isFolderScanPending = false
                    showLoadingOverlay(false)
                    binding.textviewNogroups.visibility = View.INVISIBLE
                    binding.sadFaceIcon.visibility = View.INVISIBLE
                    binding.buttonSelect.visibility = View.VISIBLE
                    binding.textviewNofolder.visibility = View.VISIBLE
                    binding.textviewDisclaimer.visibility = View.VISIBLE
                }
            } else {
                isFolderScanPending = false
                hasReceivedNonEmptyOrFinished = true
                showLoadingOverlay(false)
                binding.stationList.visibility = View.VISIBLE
                binding.buttonSelect.visibility = View.GONE
                binding.textviewNofolder.visibility = View.GONE
                binding.textviewDisclaimer.visibility = View.GONE
                binding.textviewNogroups.visibility = View.INVISIBLE
                binding.sadFaceIcon.visibility = View.INVISIBLE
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
            return intent
        }
    }

    private val permissionResultLauncher = registerForActivityResult(contract) { result: Uri? ->
        if (result == null) {
            GTRadioLogger.log("GroupList: Folder picker cancelled by user.")
            return@registerForActivityResult
        }
        GTRadioLogger.log("GroupList: Folder selected: $result")
        try {
            activity?.contentResolver?.takePersistableUriPermission(result, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            GTRadioLogger.log("GroupList: takePersistableUriPermission error", e)
        }
        val sharedPref = activity?.applicationContext?.let { PreferenceManager.getDefaultSharedPreferences(it) }
        with(sharedPref?.edit()) {
            this?.putString(getString(R.string.radio_folders_uri_key), result.toString())
            this?.apply()
        }
        isFolderScanPending = true
        hasReceivedNonEmptyOrFinished = false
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
            showLoadingOverlay(true)
        }
        musicServiceConnection?.unsubscribe("root", subscriptionCallback)
        musicServiceConnection?.subscribe("root", subscriptionCallback)
    }

    private fun showLoadingOverlay(show: Boolean) {
        val b = _binding ?: return
        val ctx = context ?: return
        if (!show) {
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

    private fun hasValidLibraryPermission(): Boolean {
        val ctx = context?.applicationContext ?: return false
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(ctx)
        val radioUri = sharedPref.getString(getString(R.string.radio_folders_uri_key), "")
        if (radioUri.isNullOrEmpty()) return false
        return activity?.contentResolver?.persistedUriPermissions?.any { x ->
            x.uri == Uri.parse(radioUri) && x.isReadPermission
        } == true
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        GTRadioLogger.init(requireContext())
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(requireActivity().applicationContext)
        sharedPref.registerOnSharedPreferenceChangeListener(sharedPrefListener)

        if (musicServiceConnection == null) {
            musicServiceConnection = InjectorUtils.provideMusicServiceConnection(requireContext())
        }

        _binding = FragmentGrouplistBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.buttonSelect.setOnClickListener {
            GTRadioLogger.log("GroupList: Select button tapped, launching folder picker.")
            permissionResultLauncher.launch(null)
        }
        binding.stationList.layoutManager = LinearLayoutManager(context)
        binding.stationList.adapter = listAdapter
        applySkinTokens()
        updateLibrarySelectedComponents()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var wasScanning = RadioTelemetryBridge.isLibraryScanning.value
                RadioTelemetryBridge.isLibraryScanning.collect { scanning ->
                    if (_binding == null || !isAdded) return@collect
                    if (scanning) {
                        isFolderScanPending = true
                        if (hasValidLibraryPermission() && listAdapter.currentList.isEmpty()) {
                            showLoadingOverlay(true)
                            binding.textviewNogroups.visibility = View.INVISIBLE
                            binding.sadFaceIcon.visibility = View.INVISIBLE
                        }
                    } else if (wasScanning) {
                        isFolderScanPending = false
                        if (hasValidLibraryPermission() && listAdapter.currentList.isEmpty()) {
                            reloadRootSubscription()
                        }
                    }
                    wasScanning = scanning
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        musicServiceConnection?.unsubscribe("root", subscriptionCallback)
        musicServiceConnection?.subscribe("root", subscriptionCallback)
    }

    override fun onResume() {
        super.onResume()
        applySkinTokens()
        updateLibrarySelectedComponents()
    }

    private fun applySkinTokens() {
        val ctx = context ?: return
        val b = _binding ?: return
        val tokens = SkinStyleTokens.fromPrefsOrNull(ctx)
        listAdapter.updateSkinTokens(tokens)
        if (tokens == null) return

        b.root.setBackgroundColor(tokens.windowBg)
        b.textviewNofolder.setTextColor(tokens.textPrimary)
        b.textviewDisclaimer.setTextColor(tokens.textSecondary)
        b.textviewNogroups.setTextColor(tokens.textSecondary)
        b.buttonSelect.backgroundTintList = ColorStateList.valueOf(tokens.accentColor)
        b.buttonSelect.setTextColor(tokens.windowBg)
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
        musicServiceConnection?.unsubscribe("root", subscriptionCallback)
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
            showLoadingOverlay(false)
            binding.stationList.visibility = View.GONE
            binding.buttonSelect.visibility = View.VISIBLE
            binding.textviewNofolder.visibility = View.VISIBLE
            binding.textviewDisclaimer.visibility = View.VISIBLE
            binding.textviewNogroups.visibility = View.INVISIBLE
            binding.sadFaceIcon.visibility = View.INVISIBLE
        } else {
            binding.buttonSelect.visibility = View.GONE
            binding.textviewNofolder.visibility = View.GONE
            binding.textviewDisclaimer.visibility = View.GONE
            if (listAdapter.currentList.isEmpty()) {
                val scanActive = isFolderScanPending || RadioTelemetryBridge.isLibraryScanning.value || !hasReceivedNonEmptyOrFinished
                showLoadingOverlay(scanActive)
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
