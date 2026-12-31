package com.sc.gtradio.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.sc.gtradio.R
import com.sc.gtradio.databinding.SheetRevampedCustomizationBinding
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.core.RadioConfIni
import com.sc.gtradio.media.core.RadioConfKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val fallbackKeySpecs: List<RadioConfKeySpec> = emptyList()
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
    private val onRequestGrantWriteAccess: (initialTreeUri: Uri?, onGranted: () -> Unit) -> Unit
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

        RevampedArtworkLoader.applyRoundedCornerClip(b.customSheetPreviewImg, 16f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetPickIconBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetResetIconBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetSaveNameBtn, 0.96f)
        RevampedArtworkLoader.attachSpringPress(b.customSheetGrantWriteBtn, 0.95f)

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
                maxDimPx = 0,
                seriesSubEra = target.seriesSubEra,
                seriesFormat = target.seriesFormat,
                cornerRadiusDp = 16f,
                fullResolution = true
            )
            updateDimensionsAndHint(b, activeLogoUri)
        }

        fun setBusy(busy: Boolean, label: String = "Saving radioconf.ini...") {
            b.customSheetProgressRow.visibility = if (busy) View.VISIBLE else View.GONE
            b.customSheetProgressText.text = label
            b.customSheetPickIconBtn.isEnabled = !busy
            b.customSheetResetIconBtn.isEnabled = !busy
            b.customSheetSaveNameBtn.isEnabled = !busy
        }

        refreshPermissionUi()
        refreshPreview()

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
                maxDimPx = 0,
                seriesSubEra = target.seriesSubEra,
                seriesFormat = target.seriesFormat,
                mediaId = target.mediaId,
                cornerRadiusDp = 16f,
                fullResolution = true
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
                maxDimPx = 0,
                seriesSubEra = currentSeriesTarget.seriesSubEra,
                seriesFormat = currentSeriesTarget.seriesFormat,
                cornerRadiusDp = 12f,
                fullResolution = true
            )
        }
        bindHeaderArt()

        editSeriesBtn.setOnClickListener {
            showSeriesEditor(currentSeriesTarget) { newName, newLogo ->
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

        val listTitle = TextView(context).apply {
            text = "STATIONS, TALK RADIO & PODCASTS"
            setTextColor(Color.parseColor("#7C3AED"))
            textSize = 11.5f
            letterSpacing = 0.06f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (16f * density).roundToInt()
                bottomMargin = (8f * density).roundToInt()
            }
        }
        root.addView(listTitle)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (380f * density).roundToInt()
            )
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val mutableItems = items.toMutableList()
        for (i in mutableItems.indices) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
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
            val iconIv = ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (44f * density).roundToInt(),
                    (44f * density).roundToInt()
                )
                setBackgroundResource(R.drawable.bg_revamped_icon_tile)
            }
            RevampedArtworkLoader.applyRoundedCornerClip(iconIv, 10f)
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (12f * density).roundToInt()
                }
            }
            val titleTv = TextView(context).apply {
                text = mutableItems[i].itemTitle
                setTextColor(Color.parseColor("#0F0D1A"))
                textSize = 14.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
            }
            val subTv = TextView(context).apply {
                text = "${mutableItems[i].itemKindLabel} • key: ${mutableItems[i].entryKey}"
                setTextColor(Color.parseColor("#6B7280"))
                textSize = 11.5f
                maxLines = 1
            }
            textCol.addView(titleTv)
            textCol.addView(subTv)

            val editChip = TextView(context).apply {
                text = "Icon"
                setTextColor(Color.parseColor("#7C3AED"))
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_revamped_filter_active)
                val ph = (10f * density).roundToInt()
                val pv = (5f * density).roundToInt()
                setPadding(ph, pv, ph, pv)
            }

            row.addView(iconIv)
            row.addView(textCol)
            row.addView(editChip)
            RevampedArtworkLoader.attachSpringPress(row, 0.97f)

            fun bindRowArt() {
                val it = mutableItems[i]
                RevampedArtworkLoader.bindStationOrShowIcon(
                    imageView = iconIv,
                    scope = scope,
                    explicitUri = it.currentIconUri,
                    seriesName = currentSeriesTarget.currentDisplayName,
                    label = it.itemTitle,
                    fallbackRes = it.fallbackIconRes,
                    maxDimPx = 0,
                    seriesSubEra = it.seriesSubEra,
                    seriesFormat = it.seriesFormat,
                    mediaId = it.mediaId,
                    cornerRadiusDp = 10f,
                    fullResolution = true
                )
            }
            bindRowArt()

            row.setOnClickListener {
                val latest = mutableItems[i].copy(seriesName = currentSeriesTarget.currentDisplayName)
                showItemIconEditor(latest) { newUri ->
                    mutableItems[i] = latest.copy(currentIconUri = newUri)
                    bindRowArt()
                    onAnyChanged()
                }
            }
            listContainer.addView(row)
        }

        scroll.addView(listContainer)
        root.addView(scroll)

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
}
