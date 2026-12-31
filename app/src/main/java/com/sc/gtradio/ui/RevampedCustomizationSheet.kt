package com.sc.gtradio.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import com.google.android.material.materialswitch.MaterialSwitch
import com.sc.gtradio.R
import com.sc.gtradio.databinding.SheetRevampedCustomizationBinding
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.core.IconCandidateFile
import com.sc.gtradio.media.core.IconMatchResult
import com.sc.gtradio.media.core.IconMatchTarget
import com.sc.gtradio.media.core.RadioConfIni
import com.sc.gtradio.media.core.RadioConfKeySpec
import com.sc.gtradio.media.core.RadioIconAutoMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Target descriptor for editing a Series Card (`display_name` + `series_logo`) in `radioconf.ini`.
 */
data class SeriesCustomizationTarget(
    val groupId: String,
    val seriesId: String,
    val folderUri: String,
    val currentDisplayName: String,
    val baseDisplayName: String,
    val customDisplayName: String?,
    val currentLogoUri: Uri?,
    val iconFolder: String = RadioConfIni.DEFAULT_ICON_FOLDER,
    val radioConfUri: String? = null,
    val seriesSubEra: String = "",
    val seriesFormat: String = "",
    val fallbackKeySpecs: List<RadioConfKeySpec> = emptyList(),
    val episodicGroupId: String = "",
    val episodicSeriesId: String = "",
    val episodicFolderUri: String = "",
    val episodicIconFolder: String = RadioConfIni.DEFAULT_ICON_FOLDER,
    val episodicRadioConfUri: String? = null,
    val items: List<ItemCustomizationTarget> = emptyList()
)

/**
 * Target descriptor for editing a Radio Station, Talk Radio Show, Podcast, or Mix icon in `[icons]`.
 */
data class ItemCustomizationTarget(
    val groupId: String,
    val seriesId: String,
    val folderUri: String,
    val seriesName: String,
    val entryKey: String,
    val itemTitle: String,
    val itemKindLabel: String, // "Radio Station", "Talk Radio", "Podcast", "Club Mix"
    val currentIconUri: Uri?,
    val fallbackIconRes: Int,
    val iconFolder: String = RadioConfIni.DEFAULT_ICON_FOLDER,
    val radioConfUri: String? = null,
    val seriesSubEra: String = "",
    val seriesFormat: String = "",
    val mediaId: String = "",
    val fallbackKeySpecs: List<RadioConfKeySpec> = emptyList()
)

/**
 * Pearl-Aurora In-App Series / Station / Show Customization Bottom Sheet backed by per-series
 * `radioconf.ini` and lossless raw-byte image copying into `<SeriesFolder>/icons/`.
 */
class RevampedCustomizationSheet(
    private val context: Context,
    private val scope: CoroutineScope,
    private val musicServiceConnection: MusicServiceConnection,
    private val onRequestImagePick: (onPicked: (Uri) -> Unit) -> Unit,
    private val onRequestGrantWriteAccess: (initialTreeUri: Uri?, onGranted: () -> Unit) -> Unit,
    private val onRequestFolderPick: (onPicked: (Uri) -> Unit) -> Unit = {}
) {

    fun showSeriesEditor(
        target: SeriesCustomizationTarget,
        onSaved: (newDisplayName: String?, newLogoUri: Uri?) -> Unit = { _, _ -> }
    ) {
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val b = SheetRevampedCustomizationBinding.inflate(LayoutInflater.from(dialog.context))
        dialog.setContentView(b.root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)

        var activeLogoUri: Uri? = target.currentLogoUri
        var activeDisplayName: String = target.currentDisplayName
        var activeCustomName: String? = target.customDisplayName
        var activeConfUri: String? = target.radioConfUri

        b.customSheetEyebrow.text = "SERIES LIBRARY"
        b.customSheetTitle.text = target.currentDisplayName
        b.customSheetSeriesIdBadge.text = target.seriesId.ifBlank { "custom" }
        b.customSheetKeyPill.visibility = View.GONE
        b.customSheetNameSection.visibility = View.VISIBLE
        b.customSheetSaveNameBtn.visibility = View.VISIBLE
        b.customSheetPreviewLabel.text = "Series Logo (series_logo)"
        b.customSheetPickIconText.text = "Pick Series Icon"
        b.customSheetResetIconText.text = "Reset Logo"
        b.customSheetNameInput.setText(target.customDisplayName ?: "")
        b.customSheetDefaultNameHint.text = "Default folder name: ${target.baseDisplayName}"
        b.customSheetBulkActionsRow.visibility = if (target.items.isNotEmpty()) View.VISIBLE else View.GONE

        RevampedArtworkLoader.applyRoundedCornerClip(b.customSheetPreviewImg, 16f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetPickIconBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetResetIconBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetSaveNameBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetGrantWriteBtn, 0.95f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetImportFolderBtn, 0.95f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetAutoMatchBtn, 0.95f)

        fun refreshPermissionUi() {
            val writable = RadioConfIni.hasSafWritePermission(context, target.folderUri)
            b.customSheetReadOnlyBanner.visibility = if (writable) View.GONE else View.VISIBLE
            b.customSheetConfStatus.text = when {
                !writable -> "Read-only folder • edit radioconf.ini manually or grant access"
                !activeConfUri.isNullOrBlank() -> "radioconf.ini active • folder writable"
                else -> "Will create radioconf.ini on save"
            }
            val alpha = if (writable) 1f else 0.48f
            b.customSheetPickIconBtn.alpha = alpha
            b.customSheetResetIconBtn.alpha = alpha
            b.customSheetSaveNameBtn.alpha = alpha
            b.customSheetImportFolderBtn.alpha = alpha
            b.customSheetAutoMatchBtn.alpha = alpha
            b.customSheetNameInput.isEnabled = writable
        }

        fun refreshPreview() {
            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = b.customSheetPreviewImg,
                scope = scope,
                explicitUri = activeLogoUri,
                seriesName = activeDisplayName,
                label = activeDisplayName,
                fallbackRes = R.drawable.ic_revamped_radio_20,
                maxDimPx = RevampedArtworkLoader.TARGET_HERO_DIM_PX,
                seriesSubEra = target.seriesSubEra,
                seriesFormat = target.seriesFormat,
                cornerRadiusDp = 16f,
                forceRebind = true
            )
            updateDimensionsAndHint(b, activeLogoUri)
        }

        fun setBusy(busy: Boolean, label: String = "Saving radioconf.ini...") {
            b.customSheetProgressRow.visibility = if (busy) View.VISIBLE else View.GONE
            b.customSheetProgressText.text = label
            b.customSheetPickIconBtn.isEnabled = !busy
            b.customSheetResetIconBtn.isEnabled = !busy
            b.customSheetSaveNameBtn.isEnabled = !busy
            b.customSheetImportFolderBtn.isEnabled = !busy
            b.customSheetAutoMatchBtn.isEnabled = !busy
        }

        refreshPermissionUi()
        refreshPreview()

        b.customSheetImportFolderBtn.setOnClickListener {
            if (!RadioConfIni.hasSafWritePermission(context, target.folderUri)) {
                Toast.makeText(context, "Grant folder edit access first to import custom icons.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startImportIconsFromFolderFlow(target, target.items) {
                onSaved(activeDisplayName, activeLogoUri)
            }
        }

        b.customSheetAutoMatchBtn.setOnClickListener {
            if (!RadioConfIni.hasSafWritePermission(context, target.folderUri)) {
                Toast.makeText(context, "Grant folder edit access first to auto-match icons.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startAutoMatchExistingIconsFlow(target, target.items) {
                onSaved(activeDisplayName, activeLogoUri)
            }
        }

        b.customSheetGrantWriteBtn.setOnClickListener {
            val initialUri = target.folderUri.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
            onRequestGrantWriteAccess(initialUri) {
                refreshPermissionUi()
            }
        }

        b.customSheetSaveNameBtn.setOnClickListener {
            if (!RadioConfIni.hasSafWritePermission(context, target.folderUri)) {
                Toast.makeText(context, "Grant folder edit access first to save changes.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val entered = b.customSheetNameInput.text?.toString()?.trim().orEmpty()
            val folderUri = runCatching { Uri.parse(target.folderUri) }.getOrNull() ?: return@setOnClickListener
            setBusy(true, "Updating series display_name...")
            scope.launch(Dispatchers.IO) {
                val existing = RadioConfIni.readIniFromFolderUri(context, folderUri)
                val updatedText = RadioConfIni.updateDisplayName(
                    existingText = existing?.second,
                    expectedSeriesId = target.seriesId,
                    newDisplayName = entered,
                    fallbackEntries = target.fallbackKeySpecs
                )
                val savedUri = RadioConfIni.writeIniToFolderUriSafe(context, folderUri, updatedText)
                withContext(Dispatchers.Main.immediate) {
                    setBusy(false)
                    if (savedUri == null) {
                        Toast.makeText(context, "Unable to write radioconf.ini (check folder permissions).", Toast.LENGTH_SHORT).show()
                        return@withContext
                    }
                    activeConfUri = savedUri.toString()
                    activeCustomName = entered.takeIf { it.isNotEmpty() }
                    activeDisplayName = activeCustomName ?: target.baseDisplayName
                    b.customSheetTitle.text = activeDisplayName
                    refreshPermissionUi()

                    sendLiveConfigUpdate(
                        groupId = target.groupId,
                        updateDisplayName = true,
                        customDisplayName = entered,
                        updatedConfUri = savedUri.toString(),
                        iconFolder = target.iconFolder
                    )
                    Toast.makeText(
                        context,
                        if (entered.isEmpty()) "Series name reset to default" else "Series name updated",
                        Toast.LENGTH_SHORT
                    ).show()
                    onSaved(activeDisplayName, activeLogoUri)
                }
            }
        }

        b.customSheetPickIconBtn.setOnClickListener {
            if (!RadioConfIni.hasSafWritePermission(context, target.folderUri)) {
                Toast.makeText(context, "Grant folder edit access first to pick a custom icon.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val folderUri = runCatching { Uri.parse(target.folderUri) }.getOrNull() ?: return@setOnClickListener
            onRequestImagePick { pickedUri ->
                setBusy(true, "Copying image losslessly into ${target.iconFolder}/...")
                scope.launch(Dispatchers.IO) {
                    val (rawName, mime) = queryPickedFileMeta(pickedUri)
                    val copied = RadioConfIni.copyPickedImageLossless(
                        context = context,
                        seriesFolderUri = folderUri,
                        iconFolderName = target.iconFolder,
                        pickedUri = pickedUri,
                        rawDisplayName = rawName,
                        mimeType = mime,
                        fallbackStem = "series_logo"
                    )
                    if (copied == null) {
                        withContext(Dispatchers.Main.immediate) {
                            setBusy(false)
                            Toast.makeText(
                                context,
                                "Unsupported or unreadable image. Use PNG, JPG, JPEG, or BMP.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        return@launch
                    }
                    val existing = RadioConfIni.readIniFromFolderUri(context, folderUri)
                    val updatedText = RadioConfIni.updateSeriesLogo(
                        existingText = existing?.second,
                        expectedSeriesId = target.seriesId,
                        newLogoFilename = copied.fileName,
                        fallbackEntries = target.fallbackKeySpecs
                    )
                    val savedUri = RadioConfIni.writeIniToFolderUriSafe(context, folderUri, updatedText)
                    withContext(Dispatchers.Main.immediate) {
                        setBusy(false)
                        if (savedUri == null) {
                            Toast.makeText(context, "Unable to update radioconf.ini.", Toast.LENGTH_SHORT).show()
                            return@withContext
                        }
                        val oldUri = activeLogoUri
                        activeLogoUri = copied.uri
                        activeConfUri = savedUri.toString()
                        RevampedArtworkLoader.invalidateCustomArtwork(oldUri, activeDisplayName)
                        RevampedArtworkLoader.invalidateCustomArtwork(copied.uri, activeDisplayName)
                        refreshPermissionUi()
                        refreshPreview()

                        sendLiveConfigUpdate(
                            groupId = target.groupId,
                            updateSeriesLogo = true,
                            seriesLogoUri = copied.uri.toString(),
                            updatedConfUri = savedUri.toString(),
                            iconFolder = target.iconFolder
                        )
                        Toast.makeText(context, "Series logo saved (${copied.widthPx}×${copied.heightPx})", Toast.LENGTH_SHORT).show()
                        onSaved(activeDisplayName, copied.uri)
                    }
                }
            }
        }

        b.customSheetResetIconBtn.setOnClickListener {
            if (!RadioConfIni.hasSafWritePermission(context, target.folderUri)) {
                Toast.makeText(context, "Grant folder edit access first to reset logo.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val folderUri = runCatching { Uri.parse(target.folderUri) }.getOrNull() ?: return@setOnClickListener
            setBusy(true, "Resetting series_logo in radioconf.ini...")
            scope.launch(Dispatchers.IO) {
                val existing = RadioConfIni.readIniFromFolderUri(context, folderUri)
                val updatedText = RadioConfIni.updateSeriesLogo(
                    existingText = existing?.second,
                    expectedSeriesId = target.seriesId,
                    newLogoFilename = "",
                    fallbackEntries = target.fallbackKeySpecs
                )
                val savedUri = RadioConfIni.writeIniToFolderUriSafe(context, folderUri, updatedText)
                withContext(Dispatchers.Main.immediate) {
                    setBusy(false)
                    if (savedUri == null) {
                        Toast.makeText(context, "Unable to update radioconf.ini.", Toast.LENGTH_SHORT).show()
                        return@withContext
                    }
                    val oldUri = activeLogoUri
                    activeLogoUri = null
                    activeConfUri = savedUri.toString()
                    RevampedArtworkLoader.invalidateCustomArtwork(oldUri, activeDisplayName)
                    refreshPermissionUi()
                    refreshPreview()

                    sendLiveConfigUpdate(
                        groupId = target.groupId,
                        updateSeriesLogo = true,
                        seriesLogoUri = "",
                        updatedConfUri = savedUri.toString(),
                        iconFolder = target.iconFolder
                    )
                    Toast.makeText(context, "Series logo reset to default", Toast.LENGTH_SHORT).show()
                    onSaved(activeDisplayName, null)
                }
            }
        }

        dialog.show()
    }

    fun showItemIconEditor(
        target: ItemCustomizationTarget,
        onSaved: (newIconUri: Uri?) -> Unit = {}
    ) {
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val b = SheetRevampedCustomizationBinding.inflate(LayoutInflater.from(dialog.context))
        dialog.setContentView(b.root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)

        var activeIconUri: Uri? = target.currentIconUri
        var activeConfUri: String? = target.radioConfUri
        val entryKey = RadioConfIni.normalizeEntryKey(target.entryKey).ifEmpty {
            RadioConfIni.normalizeEntryKey(target.itemTitle)
        }

        b.customSheetEyebrow.text = "${target.seriesName.uppercase()} • ${target.itemKindLabel.uppercase()}"
        b.customSheetTitle.text = target.itemTitle
        b.customSheetSeriesIdBadge.text = target.seriesId.ifBlank { "custom" }
        b.customSheetKeyPill.visibility = View.VISIBLE
        b.customSheetKeyPill.text = "key: $entryKey"
        b.customSheetNameSection.visibility = View.GONE
        b.customSheetSaveNameBtn.visibility = View.GONE
        b.customSheetPreviewLabel.text = target.itemTitle
        b.customSheetPickIconText.text = "Choose Custom Icon"
        b.customSheetResetIconText.text = "Reset to Default"

        RevampedArtworkLoader.applyRoundedCornerClip(b.customSheetPreviewImg, 16f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetPickIconBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetResetIconBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetGrantWriteBtn, 0.95f)

        fun refreshPermissionUi() {
            val writable = RadioConfIni.hasSafWritePermission(context, target.folderUri)
            b.customSheetReadOnlyBanner.visibility = if (writable) View.GONE else View.VISIBLE
            b.customSheetConfStatus.text = when {
                !writable -> "Read-only folder • edit radioconf.ini manually or grant access"
                !activeConfUri.isNullOrBlank() -> "radioconf.ini active • ${target.iconFolder}/"
                else -> "Will create radioconf.ini on save"
            }
            val alpha = if (writable) 1f else 0.48f
            b.customSheetPickIconBtn.alpha = alpha
            b.customSheetResetIconBtn.alpha = alpha
        }

        fun refreshPreview() {
            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = b.customSheetPreviewImg,
                scope = scope,
                explicitUri = activeIconUri,
                seriesName = target.seriesName,
                label = target.itemTitle,
                fallbackRes = target.fallbackIconRes,
                maxDimPx = RevampedArtworkLoader.TARGET_HERO_DIM_PX,
                seriesSubEra = target.seriesSubEra,
                seriesFormat = target.seriesFormat,
                mediaId = target.mediaId,
                cornerRadiusDp = 16f,
                forceRebind = true
            )
            updateDimensionsAndHint(b, activeIconUri)
        }

        fun setBusy(busy: Boolean, label: String = "Saving radioconf.ini...") {
            b.customSheetProgressRow.visibility = if (busy) View.VISIBLE else View.GONE
            b.customSheetProgressText.text = label
            b.customSheetPickIconBtn.isEnabled = !busy
            b.customSheetResetIconBtn.isEnabled = !busy
        }

        refreshPermissionUi()
        refreshPreview()

        b.customSheetGrantWriteBtn.setOnClickListener {
            val initialUri = target.folderUri.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
            onRequestGrantWriteAccess(initialUri) {
                refreshPermissionUi()
            }
        }

        b.customSheetPickIconBtn.setOnClickListener {
            if (!RadioConfIni.hasSafWritePermission(context, target.folderUri)) {
                Toast.makeText(context, "Grant folder edit access first to set a custom icon.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val folderUri = runCatching { Uri.parse(target.folderUri) }.getOrNull() ?: return@setOnClickListener
            onRequestImagePick { pickedUri ->
                setBusy(true, "Copying image losslessly into ${target.iconFolder}/...")
                scope.launch(Dispatchers.IO) {
                    val (rawName, mime) = queryPickedFileMeta(pickedUri)
                    val copied = RadioConfIni.copyPickedImageLossless(
                        context = context,
                        seriesFolderUri = folderUri,
                        iconFolderName = target.iconFolder,
                        pickedUri = pickedUri,
                        rawDisplayName = rawName,
                        mimeType = mime,
                        fallbackStem = entryKey
                    )
                    if (copied == null) {
                        withContext(Dispatchers.Main.immediate) {
                            setBusy(false)
                            Toast.makeText(
                                context,
                                "Unsupported or unreadable image. Use PNG, JPG, JPEG, or BMP.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        return@launch
                    }
                    val existing = RadioConfIni.readIniFromFolderUri(context, folderUri)
                    val updatedText = RadioConfIni.updateIconMapping(
                        existingText = existing?.second,
                        expectedSeriesId = target.seriesId,
                        entryKey = entryKey,
                        newIconFilename = copied.fileName,
                        displayNameComment = target.itemTitle,
                        fallbackEntries = target.fallbackKeySpecs
                    )
                    val savedUri = RadioConfIni.writeIniToFolderUriSafe(context, folderUri, updatedText)
                    withContext(Dispatchers.Main.immediate) {
                        setBusy(false)
                        if (savedUri == null) {
                            Toast.makeText(context, "Unable to update radioconf.ini.", Toast.LENGTH_SHORT).show()
                            return@withContext
                        }
                        val oldUri = activeIconUri
                        activeIconUri = copied.uri
                        activeConfUri = savedUri.toString()
                        RevampedArtworkLoader.invalidateCustomArtwork(oldUri, target.seriesName, target.itemTitle)
                        RevampedArtworkLoader.invalidateCustomArtwork(copied.uri, target.seriesName, target.itemTitle)
                        refreshPermissionUi()
                        refreshPreview()

                        sendLiveConfigUpdate(
                            groupId = target.groupId,
                            updateEntryIcon = true,
                            entryKey = entryKey,
                            entryIconUri = copied.uri.toString(),
                            updatedConfUri = savedUri.toString(),
                            iconFolder = target.iconFolder
                        )
                        Toast.makeText(
                            context,
                            "Custom icon saved (${copied.widthPx}×${copied.heightPx})",
                            Toast.LENGTH_SHORT
                        ).show()
                        onSaved(copied.uri)
                    }
                }
            }
        }

        b.customSheetResetIconBtn.setOnClickListener {
            if (!RadioConfIni.hasSafWritePermission(context, target.folderUri)) {
                Toast.makeText(context, "Grant folder edit access first to reset icon.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val folderUri = runCatching { Uri.parse(target.folderUri) }.getOrNull() ?: return@setOnClickListener
            setBusy(true, "Clearing icon mapping in radioconf.ini...")
            scope.launch(Dispatchers.IO) {
                val existing = RadioConfIni.readIniFromFolderUri(context, folderUri)
                val updatedText = RadioConfIni.updateIconMapping(
                    existingText = existing?.second,
                    expectedSeriesId = target.seriesId,
                    entryKey = entryKey,
                    newIconFilename = "",
                    displayNameComment = target.itemTitle,
                    fallbackEntries = target.fallbackKeySpecs
                )
                val savedUri = RadioConfIni.writeIniToFolderUriSafe(context, folderUri, updatedText)
                withContext(Dispatchers.Main.immediate) {
                    setBusy(false)
                    if (savedUri == null) {
                        Toast.makeText(context, "Unable to update radioconf.ini.", Toast.LENGTH_SHORT).show()
                        return@withContext
                    }
                    val oldUri = activeIconUri
                    activeIconUri = null
                    activeConfUri = savedUri.toString()
                    RevampedArtworkLoader.invalidateCustomArtwork(oldUri, target.seriesName, target.itemTitle)
                    refreshPermissionUi()
                    refreshPreview()

                    sendLiveConfigUpdate(
                        groupId = target.groupId,
                        updateEntryIcon = true,
                        entryKey = entryKey,
                        entryIconUri = "",
                        updatedConfUri = savedUri.toString(),
                        iconFolder = target.iconFolder
                    )
                    Toast.makeText(context, "Icon reset to default", Toast.LENGTH_SHORT).show()
                    onSaved(null)
                }
            }
        }

        dialog.show()
    }

    /**
     * Settings-entry per-series browser sheet letting users edit Series Display Name / Series Icon
     * and tap any Radio Station, Talk Radio show, or Podcast to customize or reset its icon.
     */
    fun showSeriesCatalogBrowser(
        seriesTarget: SeriesCustomizationTarget,
        items: List<ItemCustomizationTarget>,
        onAnyChanged: () -> Unit = {}
    ) {
        val density = context.resources.displayMetrics.density
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val sheetCtx = dialog.context
        val root = LinearLayout(sheetCtx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_revamped_sheet_surface)
            val padH = (20f * density).roundToInt()
            val padTop = (12f * density).roundToInt()
            val padBot = (20f * density).roundToInt()
            setPadding(padH, padTop, padH, padBot)
        }

        val handle = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                (40f * density).roundToInt(),
                (4f * density).roundToInt()
            ).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                bottomMargin = (14f * density).roundToInt()
            }
            setBackgroundResource(R.drawable.bg_revamped_sheet_handle)
        }
        root.addView(handle)

        var currentSeriesTarget = seriesTarget

        // Series summary header + Edit Series button
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_revamped_card_idle)
            val p = (12f * density).roundToInt()
            setPadding(p, p, p, p)
        }
        val seriesIconView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                (52f * density).roundToInt(),
                (52f * density).roundToInt()
            )
            setBackgroundResource(R.drawable.bg_revamped_icon_tile)
        }
        RevampedArtworkLoader.applyRoundedCornerClip(seriesIconView, 12f)
        val headerTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (12f * density).roundToInt()
                marginEnd = (8f * density).roundToInt()
            }
        }
        val seriesNameTv = TextView(context).apply {
            text = currentSeriesTarget.currentDisplayName
            setTextColor(Color.parseColor("#0F0D1A"))
            textSize = 16.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
        }
        val seriesMetaTv = TextView(context).apply {
            text = "series_id: ${currentSeriesTarget.seriesId} • ${items.size} entries"
            setTextColor(Color.parseColor("#6B7280"))
            textSize = 12f
        }
        headerTextCol.addView(seriesNameTv)
        headerTextCol.addView(seriesMetaTv)

        val editSeriesBtn = TextView(context).apply {
            text = "Edit Series"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_revamped_cta_pill)
            gravity = android.view.Gravity.CENTER
            val ph = (14f * density).roundToInt()
            val pv = (8f * density).roundToInt()
            setPadding(ph, pv, ph, pv)
        }
        RevampedArtworkLoader.attachSpringPress(editSeriesBtn, 0.95f)
        headerRow.addView(seriesIconView)
        headerRow.addView(headerTextCol)
        headerRow.addView(editSeriesBtn)
        root.addView(headerRow)

        fun bindHeaderArt() {
            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = seriesIconView,
                scope = scope,
                explicitUri = currentSeriesTarget.currentLogoUri,
                seriesName = currentSeriesTarget.currentDisplayName,
                label = currentSeriesTarget.currentDisplayName,
                fallbackRes = R.drawable.ic_revamped_radio_20,
                maxDimPx = RevampedArtworkLoader.TARGET_TILE_DIM_PX,
                seriesSubEra = currentSeriesTarget.seriesSubEra,
                seriesFormat = currentSeriesTarget.seriesFormat,
                cornerRadiusDp = 12f,
                forceRebind = true
            )
        }
        bindHeaderArt()

        val mutableItems = items.toMutableList()
        val rowIconUpdaters = HashMap<String, (Uri?) -> Unit>(items.size)

        editSeriesBtn.setOnClickListener {
            showSeriesEditor(currentSeriesTarget.copy(items = mutableItems.toList())) { newName, newLogo ->
                currentSeriesTarget = currentSeriesTarget.copy(
                    currentDisplayName = newName ?: currentSeriesTarget.currentDisplayName,
                    customDisplayName = if (newName == currentSeriesTarget.baseDisplayName) null else newName,
                    currentLogoUri = newLogo
                )
                seriesNameTv.text = currentSeriesTarget.currentDisplayName
                bindHeaderArt()
                onAnyChanged()
            }
        }

        // Top Pearl-Aurora bulk action buttons: "Import Folder" & "Auto-Match icons/"
        if (mutableItems.isNotEmpty()) {
            val bulkRow = LinearLayout(sheetCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (12f * density).roundToInt()
                }
            }
            val importFolderBtn = TextView(sheetCtx).apply {
                text = "Import Folder"
                setTextColor(Color.WHITE)
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_revamped_cta_pill)
                gravity = Gravity.CENTER
                elevation = 2f * density
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, (40f * density).roundToInt(), 1f).apply {
                    marginEnd = (6f * density).roundToInt()
                }
            }
            val autoMatchBtn = TextView(sheetCtx).apply {
                text = "Auto-Match icons/"
                setTextColor(Color.parseColor("#7C3AED"))
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_revamped_more_pill)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, (40f * density).roundToInt(), 1f).apply {
                    marginStart = (6f * density).roundToInt()
                }
            }
            RevampedArtworkLoader.attachSpringPress(importFolderBtn, 0.95f)
            RevampedArtworkLoader.attachSpringPress(autoMatchBtn, 0.95f)

            importFolderBtn.setOnClickListener {
                if (!RadioConfIni.hasSafWritePermission(context, currentSeriesTarget.folderUri)) {
                    Toast.makeText(context, "Grant folder edit access first to import custom icons.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                startImportIconsFromFolderFlow(currentSeriesTarget, mutableItems) { updatedMap ->
                    for (idx in mutableItems.indices) {
                        val it = mutableItems[idx]
                        val compositeKey = "${it.folderUri}|${it.entryKey}"
                        val newUri = updatedMap[compositeKey] ?: continue
                        mutableItems[idx] = it.copy(currentIconUri = newUri)
                        rowIconUpdaters[compositeKey]?.invoke(newUri)
                    }
                    onAnyChanged()
                }
            }
            autoMatchBtn.setOnClickListener {
                if (!RadioConfIni.hasSafWritePermission(context, currentSeriesTarget.folderUri)) {
                    Toast.makeText(context, "Grant folder edit access first to auto-match icons.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                startAutoMatchExistingIconsFlow(currentSeriesTarget, mutableItems) { updatedMap ->
                    for (idx in mutableItems.indices) {
                        val it = mutableItems[idx]
                        val compositeKey = "${it.folderUri}|${it.entryKey}"
                        val newUri = updatedMap[compositeKey] ?: continue
                        mutableItems[idx] = it.copy(currentIconUri = newUri)
                        rowIconUpdaters[compositeKey]?.invoke(newUri)
                    }
                    onAnyChanged()
                }
            }
            bulkRow.addView(importFolderBtn)
            bulkRow.addView(autoMatchBtn)
            root.addView(bulkRow)
        }

        val scroll = ScrollView(sheetCtx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (380f * density).roundToInt()
            ).apply {
                topMargin = (12f * density).roundToInt()
            }
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val listContainer = LinearLayout(sheetCtx).apply {
            orientation = LinearLayout.VERTICAL
        }

        val stationIndices = mutableItems.indices.filter { idx ->
            val kind = mutableItems[idx].itemKindLabel
            !kind.equals("Talk Radio", ignoreCase = true) && !kind.equals("Podcast", ignoreCase = true)
        }
        val talkIndices = mutableItems.indices.filter { idx ->
            mutableItems[idx].itemKindLabel.equals("Talk Radio", ignoreCase = true)
        }
        val podcastIndices = mutableItems.indices.filter { idx ->
            mutableItems[idx].itemKindLabel.equals("Podcast", ignoreCase = true)
        }

        var hasAddedSection = false
        fun addCategorySection(headerLabel: String, indices: List<Int>) {
            if (indices.isEmpty()) return
            if (hasAddedSection) {
                listContainer.addView(View(sheetCtx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (1f * density).roundToInt().coerceAtLeast(1)
                    ).apply {
                        topMargin = (6f * density).roundToInt()
                        bottomMargin = (12f * density).roundToInt()
                    }
                    setBackgroundColor(Color.parseColor("#EAE2FF"))
                })
            }
            hasAddedSection = true
            listContainer.addView(TextView(sheetCtx).apply {
                text = headerLabel
                setTextColor(Color.parseColor("#7C3AED"))
                textSize = 11.5f
                letterSpacing = 0.06f
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8f * density).roundToInt()
                }
            })

            for (i in indices) {
                val row = LinearLayout(sheetCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_revamped_card_idle)
                    val p = (10f * density).roundToInt()
                    setPadding(p, p, p, p)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = (8f * density).roundToInt()
                    }
                }
                val iconIv = ImageView(sheetCtx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        (44f * density).roundToInt(),
                        (44f * density).roundToInt()
                    )
                    setBackgroundResource(R.drawable.bg_revamped_icon_tile)
                }
                RevampedArtworkLoader.applyRoundedCornerClip(iconIv, 10f)
                val textCol = LinearLayout(sheetCtx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = (12f * density).roundToInt()
                    }
                }
                val titleTv = TextView(sheetCtx).apply {
                    text = mutableItems[i].itemTitle
                    setTextColor(Color.parseColor("#0F0D1A"))
                    textSize = 14.5f
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                }
                val subTv = TextView(sheetCtx).apply {
                    text = "${mutableItems[i].itemKindLabel} • key: ${mutableItems[i].entryKey}"
                    setTextColor(Color.parseColor("#6B7280"))
                    textSize = 11.5f
                    maxLines = 1
                }
                textCol.addView(titleTv)
                textCol.addView(subTv)

                val editChip = TextView(sheetCtx).apply {
                    text = "Icon"
                    setTextColor(Color.parseColor("#7C3AED"))
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setBackgroundResource(R.drawable.bg_revamped_filter_active)
                    val ph = (10f * density).roundToInt()
                    val pv = (5f * density).roundToInt()
                    setPadding(ph, pv, ph, pv)
                }

                row.addView(iconIv)
                row.addView(textCol)
                row.addView(editChip)
                RevampedArtworkLoader.attachSpringPress(row, 0.97f)

                fun bindRowArt(force: Boolean = false) {
                    val it = mutableItems[i]
                    RevampedArtworkLoader.bindStationOrShowIcon(
                        imageView = iconIv,
                        scope = scope,
                        explicitUri = it.currentIconUri,
                        seriesName = currentSeriesTarget.currentDisplayName,
                        label = it.itemTitle,
                        fallbackRes = it.fallbackIconRes,
                        maxDimPx = RevampedArtworkLoader.TARGET_TILE_DIM_PX,
                        seriesSubEra = it.seriesSubEra,
                        seriesFormat = it.seriesFormat,
                        mediaId = it.mediaId,
                        cornerRadiusDp = 10f,
                        forceRebind = force
                    )
                }
                bindRowArt(force = false)
                val compositeKey = "${mutableItems[i].folderUri}|${mutableItems[i].entryKey}"
                rowIconUpdaters[compositeKey] = { newUri ->
                    mutableItems[i] = mutableItems[i].copy(currentIconUri = newUri)
                    bindRowArt(force = true)
                }

                row.setOnClickListener {
                    val latest = mutableItems[i].copy(seriesName = currentSeriesTarget.currentDisplayName)
                    showItemIconEditor(latest) { newUri ->
                        mutableItems[i] = latest.copy(currentIconUri = newUri)
                        bindRowArt(force = true)
                        onAnyChanged()
                    }
                }
                listContainer.addView(row)
            }
        }

        addCategorySection("RADIO STATIONS", stationIndices)
        addCategorySection("TALK RADIO", talkIndices)
        addCategorySection("PODCASTS", podcastIndices)

        scroll.addView(listContainer)
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
    }

    // ── Bulk Folder Import & Auto-Match icons/ Flows ────────────────────

    private data class ResolvedBulkMatch(
        val item: ItemCustomizationTarget,
        val match: IconMatchResult,
        val sourceUri: Uri
    )

    private fun startImportIconsFromFolderFlow(
        seriesTarget: SeriesCustomizationTarget,
        items: List<ItemCustomizationTarget>,
        onApplied: (updatedByCompositeKey: Map<String, Uri>) -> Unit
    ) {
        showPreFolderPickerWarningDialog(seriesTarget.currentDisplayName) { replaceExisting ->
            onRequestFolderPick { pickedTreeUri ->
                scope.launch(Dispatchers.IO) {
                    val folderName = runCatching {
                        DocumentFile.fromTreeUri(context, pickedTreeUri)?.name
                    }.getOrNull() ?: pickedTreeUri.lastPathSegment?.substringAfterLast('/') ?: "Selected Folder"
                    val children = RadioConfIni.listDirChildren(context, pickedTreeUri)
                    val validImageFiles = children.filter {
                        !it.isDirectory && RadioConfIni.isValidIconFilename(it.name)
                    }
                    withContext(Dispatchers.Main.immediate) {
                        if (validImageFiles.isEmpty()) {
                            Toast.makeText(
                                context,
                                "No supported PNG, JPG, JPEG, or BMP images found in '$folderName'.",
                                Toast.LENGTH_LONG
                            ).show()
                            return@withContext
                        }
                        val proceedToMatch = {
                            runMatchAndShowPreview(
                                seriesTarget = seriesTarget,
                                items = items,
                                candidateFiles = validImageFiles.map { IconCandidateFile(it.name, it.uri.toString()) },
                                sourceLabel = folderName,
                                isSameFolderAutoMatch = false,
                                replaceExisting = replaceExisting,
                                onApplied = onApplied
                            )
                        }
                        if (RadioIconAutoMatcher.isSuspiciousMixedFolder(folderName, validImageFiles.size, items.size)) {
                            showMixedFolderSanityDialog(
                                folderName = folderName,
                                imageCount = validImageFiles.size,
                                entryCount = items.size,
                                onContinue = proceedToMatch,
                                onRepick = {
                                    startImportIconsFromFolderFlow(seriesTarget, items, onApplied)
                                }
                            )
                        } else {
                            proceedToMatch()
                        }
                    }
                }
            }
        }
    }

    private fun startAutoMatchExistingIconsFlow(
        seriesTarget: SeriesCustomizationTarget,
        items: List<ItemCustomizationTarget>,
        onApplied: (updatedByCompositeKey: Map<String, Uri>) -> Unit
    ) {
        scope.launch(Dispatchers.IO) {
            val allCandidates = ArrayList<IconCandidateFile>()
            val scannedFolders = HashSet<String>()

            fun scanIconsDirForFolder(folderUriStr: String, iconFolderName: String) {
                if (folderUriStr.isBlank() || !scannedFolders.add("$folderUriStr|$iconFolderName")) return
                val folderUri = runCatching { Uri.parse(folderUriStr) }.getOrNull() ?: return
                val rootChildren = RadioConfIni.listDirChildren(context, folderUri)
                val iconDir = rootChildren.firstOrNull {
                    it.isDirectory && it.name.equals(iconFolderName, ignoreCase = true)
                } ?: return
                val iconFiles = RadioConfIni.listDirChildren(context, iconDir.uri)
                for (f in iconFiles) {
                    if (!f.isDirectory && RadioConfIni.isValidIconFilename(f.name)) {
                        allCandidates.add(IconCandidateFile(f.name, f.uri.toString()))
                    }
                }
            }

            scanIconsDirForFolder(seriesTarget.folderUri, seriesTarget.iconFolder)
            if (seriesTarget.episodicFolderUri.isNotBlank()) {
                scanIconsDirForFolder(seriesTarget.episodicFolderUri, seriesTarget.episodicIconFolder)
            }
            for (it in items) {
                scanIconsDirForFolder(it.folderUri, it.iconFolder)
            }

            withContext(Dispatchers.Main.immediate) {
                if (allCandidates.isEmpty()) {
                    Toast.makeText(
                        context,
                        "No PNG, JPG, JPEG, or BMP files found in ${seriesTarget.iconFolder}/. Use Import Folder to copy icons in.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@withContext
                }
                runMatchAndShowPreview(
                    seriesTarget = seriesTarget,
                    items = items,
                    candidateFiles = allCandidates,
                    sourceLabel = "${seriesTarget.iconFolder}/",
                    isSameFolderAutoMatch = true,
                    replaceExisting = false,
                    onApplied = onApplied
                )
            }
        }
    }

    private fun runMatchAndShowPreview(
        seriesTarget: SeriesCustomizationTarget,
        items: List<ItemCustomizationTarget>,
        candidateFiles: List<IconCandidateFile>,
        sourceLabel: String,
        isSameFolderAutoMatch: Boolean,
        replaceExisting: Boolean,
        onApplied: (updatedByCompositeKey: Map<String, Uri>) -> Unit
    ) {
        scope.launch(Dispatchers.IO) {
            // Read live radioconf.ini per physical folder so `hasExistingIcon` reflects actual [icons] mappings
            val configuredKeysByFolder = HashMap<String, Set<String>>()
            for (it in items) {
                if (it.folderUri.isBlank() || it.folderUri in configuredKeysByFolder) continue
                val fUri = runCatching { Uri.parse(it.folderUri) }.getOrNull() ?: continue
                val ini = RadioConfIni.readIniFromFolderUri(context, fUri)
                val parsed = ini?.second?.let { txt ->
                    RadioConfIni.parseAndValidate(txt, it.seriesId, logMismatch = false)
                }
                val keys = (parsed as? com.sc.gtradio.media.core.RadioConfParseResult.Valid)
                    ?.data?.icons?.keys ?: emptySet()
                configuredKeysByFolder[it.folderUri] = keys
            }

            val itemByCompositeKey = HashMap<String, ItemCustomizationTarget>(items.size)
            val matchTargets = items.map { item ->
                val normKey = RadioConfIni.normalizeEntryKey(item.entryKey).ifEmpty {
                    RadioConfIni.normalizeEntryKey(item.itemTitle)
                }
                val existingInIni = configuredKeysByFolder[item.folderUri]?.contains(normKey) == true
                itemByCompositeKey["${item.folderUri}|$normKey"] = item
                IconMatchTarget(
                    entryKey = normKey,
                    displayName = item.itemTitle,
                    hasExistingIcon = existingInIni
                )
            }

            // Match per owning folder when scanning icons/ in Combined Mode, or globally for Import Folder
            val summary = RadioIconAutoMatcher.match(
                targets = matchTargets,
                candidateFiles = candidateFiles,
                replaceExisting = replaceExisting
            )

            val resolvedMatches = summary.matches.mapNotNull { m ->
                val item = items.firstOrNull {
                    RadioConfIni.normalizeEntryKey(it.entryKey) == m.target.entryKey &&
                        it.itemTitle == m.target.displayName
                } ?: items.firstOrNull { RadioConfIni.normalizeEntryKey(it.entryKey) == m.target.entryKey }
                    ?: return@mapNotNull null
                val srcUri = runCatching { Uri.parse(m.file.uriString) }.getOrNull() ?: return@mapNotNull null
                ResolvedBulkMatch(item = item, match = m, sourceUri = srcUri)
            }

            withContext(Dispatchers.Main.immediate) {
                showBulkMatchPreviewDialog(
                    seriesTarget = seriesTarget,
                    sourceLabel = sourceLabel,
                    resolvedMatches = resolvedMatches,
                    totalEligible = summary.eligibleTargetCount,
                    unmatchedCount = summary.unmatchedTargets.size,
                    skippedExistingCount = summary.skippedExistingCount,
                    allowToggleReplaceExisting = isSameFolderAutoMatch && summary.skippedExistingCount > 0,
                    onToggleReplaceExisting = {
                        runMatchAndShowPreview(
                            seriesTarget = seriesTarget,
                            items = items,
                            candidateFiles = candidateFiles,
                            sourceLabel = sourceLabel,
                            isSameFolderAutoMatch = false,
                            replaceExisting = true,
                            onApplied = onApplied
                        )
                    },
                    onApplied = onApplied
                )
            }
        }
    }

    private fun showPreFolderPickerWarningDialog(
        seriesName: String,
        onProceed: (replaceExisting: Boolean) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).roundToInt()
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val ctx = dialog.context

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_revamped_sheet_surface)
            setPadding(dp(20f), dp(12f), dp(20f), dp(24f))
        }
        root.addView(View(ctx).apply {
            setBackgroundResource(R.drawable.bg_revamped_sheet_handle)
            layoutParams = LinearLayout.LayoutParams(dp(40f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14f)
            }
        })
        root.addView(TextView(ctx).apply {
            text = "BULK ICON IMPORT"
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.06f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(ctx).apply {
            text = "Before Picking an Icons Folder"
            setTextColor(Color.parseColor("#0F0D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2f); bottomMargin = dp(10f) }
        })

        val tipsCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_revamped_card_idle)
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        }
        val tips = listOf(
            "1. Group icons into a dedicated folder for $seriesName only — avoid picking a mixed root Downloads folder because different series share station names.",
            "2. Rename image files to match station names or radioconf.ini keys so GTRadio can recognize them automatically.",
            "3. Supported formats: PNG, JPG, JPEG, or BMP (512×512 PNG recommended)."
        )
        for ((idx, tip) in tips.withIndex()) {
            tipsCard.addView(TextView(ctx).apply {
                text = tip
                setTextColor(Color.parseColor("#374151"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setLineSpacing(0f, 1.2f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = dp(8f) }
            })
        }
        root.addView(tipsCard)

        // Optional "Replace existing icons" toggle (OFF by default -> blank keys only)
        val replaceRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14f); bottomMargin = dp(14f) }
        }
        val replaceCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12f)
            }
        }
        replaceCol.addView(TextView(ctx).apply {
            text = "Replace existing custom icons"
            setTextColor(Color.parseColor("#0F0D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
        })
        replaceCol.addView(TextView(ctx).apply {
            text = "Off by default — fills blank keys only"
            setTextColor(Color.parseColor("#6B7280"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        val replaceSwitch = MaterialSwitch(ctx).apply {
            isChecked = false
        }
        RevampedBrandPalette.styleRevampedSwitch(replaceSwitch)
        replaceRow.addView(replaceCol)
        replaceRow.addView(replaceSwitch)
        root.addView(replaceRow)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cancelBtn = TextView(ctx).apply {
            text = "Cancel"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginEnd = dp(6f) }
            setOnClickListener { dialog.dismiss() }
        }
        val pickBtn = TextView(ctx).apply {
            text = "Choose Folder"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_revamped_cta_pill)
            elevation = 2f * density
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginStart = dp(6f) }
            setOnClickListener {
                val replace = replaceSwitch.isChecked
                dialog.dismiss()
                onProceed(replace)
            }
        }
        RevampedArtworkLoader.attachSpringPress(cancelBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(pickBtn, 0.96f)
        btnRow.addView(cancelBtn)
        btnRow.addView(pickBtn)
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
    }

    private fun showMixedFolderSanityDialog(
        folderName: String,
        imageCount: Int,
        entryCount: Int,
        onContinue: () -> Unit,
        onRepick: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).roundToInt()
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val ctx = dialog.context

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_revamped_sheet_surface)
            setPadding(dp(20f), dp(12f), dp(20f), dp(24f))
        }
        root.addView(View(ctx).apply {
            setBackgroundResource(R.drawable.bg_revamped_sheet_handle)
            layoutParams = LinearLayout.LayoutParams(dp(40f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14f)
            }
        })
        root.addView(TextView(ctx).apply {
            text = "Mixed or Large Folder Detected"
            setTextColor(Color.parseColor("#0F0D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(ctx).apply {
            text = "The selected folder \"$folderName\" contains $imageCount image files, while this series has $entryCount entries. Importing from a mixed folder may match icons intended for another series.\n\nYou can still inspect every match in the preview before anything is copied."
            setTextColor(Color.parseColor("#4B5563"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(0f, 1.22f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8f); bottomMargin = dp(18f) }
        })

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val repickBtn = TextView(ctx).apply {
            text = "Pick Another"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginEnd = dp(6f) }
            setOnClickListener {
                dialog.dismiss()
                onRepick()
            }
        }
        val continueBtn = TextView(ctx).apply {
            text = "Preview Matches"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_revamped_cta_pill)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginStart = dp(6f) }
            setOnClickListener {
                dialog.dismiss()
                onContinue()
            }
        }
        RevampedArtworkLoader.attachSpringPress(repickBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(continueBtn, 0.96f)
        btnRow.addView(repickBtn)
        btnRow.addView(continueBtn)
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
    }

    private fun showBulkMatchPreviewDialog(
        seriesTarget: SeriesCustomizationTarget,
        sourceLabel: String,
        resolvedMatches: List<ResolvedBulkMatch>,
        totalEligible: Int,
        unmatchedCount: Int,
        skippedExistingCount: Int,
        allowToggleReplaceExisting: Boolean,
        onToggleReplaceExisting: () -> Unit,
        onApplied: (updatedByCompositeKey: Map<String, Uri>) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).roundToInt()
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val ctx = dialog.context

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_revamped_sheet_surface)
            setPadding(dp(20f), dp(12f), dp(20f), dp(24f))
        }
        root.addView(View(ctx).apply {
            setBackgroundResource(R.drawable.bg_revamped_sheet_handle)
            layoutParams = LinearLayout.LayoutParams(dp(40f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14f)
            }
        })
        root.addView(TextView(ctx).apply {
            text = "MATCH PREVIEW • $sourceLabel"
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.06f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(ctx).apply {
            text = "Matched: ${resolvedMatches.size} / $totalEligible"
            setTextColor(Color.parseColor("#0F0D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2f) }
        })
        val summaryParts = ArrayList<String>(2)
        summaryParts.add("$unmatchedCount unmatched")
        if (skippedExistingCount > 0) {
            summaryParts.add("$skippedExistingCount already assigned (kept)")
        }
        root.addView(TextView(ctx).apply {
            text = summaryParts.joinToString(" • ")
            setTextColor(Color.parseColor("#6B7280"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3f); bottomMargin = dp(12f) }
        })

        if (allowToggleReplaceExisting) {
            val includeExistingBtn = TextView(ctx).apply {
                text = "Re-match including $skippedExistingCount existing icons"
                setTextColor(Color.parseColor("#7C3AED"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_revamped_filter_active)
                gravity = Gravity.CENTER
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10f) }
                setOnClickListener {
                    dialog.dismiss()
                    onToggleReplaceExisting()
                }
            }
            root.addView(includeExistingBtn)
        }

        if (resolvedMatches.isEmpty()) {
            root.addView(TextView(ctx).apply {
                text = "No matching icon filenames were found for blank entries. Rename images to match station names or radioconf.ini keys and try again."
                setTextColor(Color.parseColor("#4B5563"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(0f, 1.2f)
                setBackgroundResource(R.drawable.bg_revamped_card_idle)
                setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14f) }
            })
        } else {
            val scroll = ScrollView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    minOf(dp(300f), dp((resolvedMatches.size * 62).coerceAtLeast(110).toFloat()))
                ).apply { bottomMargin = dp(14f) }
                overScrollMode = View.OVER_SCROLL_NEVER
            }
            val listCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            for (rm in resolvedMatches) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_revamped_card_idle)
                    val p = dp(8f)
                    setPadding(p, p, p, p)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6f) }
                }
                val thumb = ImageView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f))
                    setBackgroundResource(R.drawable.bg_revamped_icon_tile)
                }
                RevampedArtworkLoader.applyRoundedCornerClip(thumb, 8f)
                RevampedArtworkLoader.bindStationOrShowIcon(
                    imageView = thumb,
                    scope = scope,
                    explicitUri = rm.sourceUri,
                    seriesName = seriesTarget.currentDisplayName,
                    label = rm.item.itemTitle,
                    fallbackRes = rm.item.fallbackIconRes,
                    maxDimPx = 128,
                    cornerRadiusDp = 8f
                )
                val txtCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(10f)
                    }
                }
                txtCol.addView(TextView(ctx).apply {
                    text = rm.item.itemTitle
                    setTextColor(Color.parseColor("#0F0D1A"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                })
                txtCol.addView(TextView(ctx).apply {
                    text = "${rm.match.file.fileName} → ${rm.item.entryKey}"
                    setTextColor(Color.parseColor("#6B7280"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 1
                })
                row.addView(thumb)
                row.addView(txtCol)
                listCol.addView(row)
            }
            scroll.addView(listCol)
            root.addView(scroll)
        }

        val progressTv = TextView(ctx).apply {
            text = "Importing matched icons..."
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10f) }
        }
        root.addView(progressTv)

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val cancelBtn = TextView(ctx).apply {
            text = if (resolvedMatches.isEmpty()) "Close" else "Cancel"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply {
                if (resolvedMatches.isNotEmpty()) marginEnd = dp(6f)
            }
            setOnClickListener { dialog.dismiss() }
        }
        btnRow.addView(cancelBtn)

        if (resolvedMatches.isNotEmpty()) {
            val applyBtn = TextView(ctx).apply {
                text = if (resolvedMatches.size == 1) "Apply 1 Icon" else "Apply ${resolvedMatches.size} Icons"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_revamped_cta_pill)
                elevation = 2f * density
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginStart = dp(6f) }
            }
            applyBtn.setOnClickListener {
                applyBtn.isEnabled = false
                cancelBtn.isEnabled = false
                progressTv.visibility = View.VISIBLE
                scope.launch(Dispatchers.IO) {
                    // Group strictly by owning physical folder so Combined Gen3.1 Base & Episodic
                    // radioconf.ini files stay 100% isolated (never leaking episodic keys into Base).
                    val byOwnerFolder = resolvedMatches.groupBy { it.item.folderUri }
                    val updatedByCompositeKey = LinkedHashMap<String, Uri>()
                    var appliedCount = 0

                    for ((folderUriStr, ownerMatches) in byOwnerFolder) {
                        val folderUri = runCatching { Uri.parse(folderUriStr) }.getOrNull() ?: continue
                        val firstItem = ownerMatches.first().item
                        val batchIniUpdates = ArrayList<Triple<String, String, String>>(ownerMatches.size)
                        val batchServiceKeys = ArrayList<String>(ownerMatches.size)
                        val batchServiceUris = ArrayList<String>(ownerMatches.size)

                        for (rm in ownerMatches) {
                            val copied = RadioConfIni.copyPickedImageLossless(
                                context = context,
                                seriesFolderUri = folderUri,
                                iconFolderName = rm.item.iconFolder,
                                pickedUri = rm.sourceUri,
                                rawDisplayName = rm.match.file.fileName,
                                mimeType = null,
                                fallbackStem = rm.item.entryKey
                            ) ?: continue
                            val normKey = RadioConfIni.normalizeEntryKey(rm.item.entryKey)
                            batchIniUpdates.add(Triple(normKey, copied.fileName, rm.item.itemTitle))
                            batchServiceKeys.add(normKey)
                            batchServiceUris.add(copied.uri.toString())
                            updatedByCompositeKey["${rm.item.folderUri}|$normKey"] = copied.uri
                            RevampedArtworkLoader.invalidateCustomArtwork(rm.item.currentIconUri, seriesTarget.currentDisplayName, rm.item.itemTitle)
                            RevampedArtworkLoader.invalidateCustomArtwork(copied.uri, seriesTarget.currentDisplayName, rm.item.itemTitle)
                            appliedCount++
                        }

                        if (batchIniUpdates.isNotEmpty()) {
                            val existing = RadioConfIni.readIniFromFolderUri(context, folderUri)
                            val updatedText = RadioConfIni.updateIconMappingsBatch(
                                existingText = existing?.second,
                                expectedSeriesId = firstItem.seriesId,
                                updates = batchIniUpdates,
                                fallbackEntries = firstItem.fallbackKeySpecs
                            )
                            val savedConfUri = RadioConfIni.writeIniToFolderUriSafe(context, folderUri, updatedText)
                            if (savedConfUri != null) {
                                withContext(Dispatchers.Main.immediate) {
                                    sendLiveBatchConfigUpdate(
                                        groupId = firstItem.groupId,
                                        keys = batchServiceKeys,
                                        uris = batchServiceUris,
                                        updatedConfUri = savedConfUri.toString(),
                                        iconFolder = firstItem.iconFolder
                                    )
                                }
                            }
                        }
                    }

                    withContext(Dispatchers.Main.immediate) {
                        dialog.dismiss()
                        Toast.makeText(
                            context,
                            "Applied $appliedCount custom icon(s) cleanly.",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (updatedByCompositeKey.isNotEmpty()) {
                            onApplied(updatedByCompositeKey)
                        }
                    }
                }
            }
            RevampedArtworkLoader.attachSpringPress(applyBtn, 0.96f)
            btnRow.addView(applyBtn)
        }
        RevampedArtworkLoader.attachSpringPress(cancelBtn, 0.96f)
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
    }

    private fun updateDimensionsAndHint(b: SheetRevampedCustomizationBinding, uri: Uri?) {
        if (uri == null) {
            b.customSheetDimsText.text = "Using default artwork • PNG, JPG, JPEG, BMP"
            b.customSheetHighResHint.visibility = View.GONE
            return
        }
        b.customSheetDimsText.text = "Inspecting image resolution..."
        b.customSheetHighResHint.visibility = View.GONE
        scope.launch(Dispatchers.IO) {
            val dims = RadioConfIni.peekImageDimensions(context, uri)
            withContext(Dispatchers.Main.immediate) {
                if (dims != null) {
                    val (w, h) = dims
                    b.customSheetDimsText.text = "${w} × ${h} px • Loaded at full sharpness"
                    val isHighRes = w > RadioConfIni.HIGH_RES_HINT_THRESHOLD_PX ||
                        h > RadioConfIni.HIGH_RES_HINT_THRESHOLD_PX
                    b.customSheetHighResHint.visibility = if (isHighRes) View.VISIBLE else View.GONE
                } else {
                    b.customSheetDimsText.text = "PNG, JPG, JPEG, or BMP supported"
                    b.customSheetHighResHint.visibility = View.GONE
                }
            }
        }
    }

    private fun queryPickedFileMeta(uri: Uri): Pair<String?, String?> {
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        var displayName: String? = null
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    displayName = c.getString(0)
                }
            }
        }
        if (displayName.isNullOrBlank()) {
            displayName = uri.lastPathSegment?.substringAfterLast('/')
        }
        return displayName to mime
    }

    private fun sendLiveConfigUpdate(
        groupId: String,
        updateDisplayName: Boolean = false,
        customDisplayName: String? = null,
        updateSeriesLogo: Boolean = false,
        seriesLogoUri: String? = null,
        updateEntryIcon: Boolean = false,
        entryKey: String? = null,
        entryIconUri: String? = null,
        updatedConfUri: String? = null,
        iconFolder: String = RadioConfIni.DEFAULT_ICON_FOLDER
    ) {
        musicServiceConnection.sendCommand(
            RadioConfIni.ACTION_UPDATE_SERIES_CONFIG,
            Bundle().apply {
                putString(RadioConfIni.EXTRA_GROUP_ID, groupId)
                putBoolean(RadioConfIni.EXTRA_UPDATE_DISPLAY_NAME, updateDisplayName)
                if (customDisplayName != null) putString(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME, customDisplayName)
                putBoolean(RadioConfIni.EXTRA_UPDATE_SERIES_LOGO, updateSeriesLogo)
                if (seriesLogoUri != null) putString(RadioConfIni.EXTRA_SERIES_LOGO_URI, seriesLogoUri)
                putBoolean(RadioConfIni.EXTRA_UPDATE_ENTRY_ICON, updateEntryIcon)
                if (entryKey != null) putString(RadioConfIni.EXTRA_ENTRY_KEY, entryKey)
                if (entryIconUri != null) putString(RadioConfIni.EXTRA_ENTRY_ICON_URI, entryIconUri)
                if (!updatedConfUri.isNullOrBlank()) putString(RadioConfIni.EXTRA_RADIOCONF_URI, updatedConfUri)
                putString(RadioConfIni.EXTRA_ICON_FOLDER, iconFolder)
            }
        )
    }

    private fun sendLiveBatchConfigUpdate(
        groupId: String,
        keys: ArrayList<String>,
        uris: ArrayList<String>,
        updatedConfUri: String?,
        iconFolder: String = RadioConfIni.DEFAULT_ICON_FOLDER
    ) {
        musicServiceConnection.sendCommand(
            RadioConfIni.ACTION_UPDATE_SERIES_CONFIG,
            Bundle().apply {
                putString(RadioConfIni.EXTRA_GROUP_ID, groupId)
                putStringArrayList(RadioConfIni.EXTRA_BATCH_ICON_KEYS, keys)
                putStringArrayList(RadioConfIni.EXTRA_BATCH_ICON_URIS, uris)
                if (!updatedConfUri.isNullOrBlank()) putString(RadioConfIni.EXTRA_RADIOCONF_URI, updatedConfUri)
                putString(RadioConfIni.EXTRA_ICON_FOLDER, iconFolder)
            }
        )
    }
}
