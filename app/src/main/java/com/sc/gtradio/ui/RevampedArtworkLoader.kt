package com.sc.gtradio.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.net.Uri
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.core.widget.ImageViewCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.sc.gtradio.R
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.ArtworkEdgeAnalysis
import com.sc.gtradio.media.core.ArtworkFitClassifier
import com.sc.gtradio.media.core.ArtworkFitMode
import com.sc.gtradio.media.rpf9.Rpf9TtpfIconLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Bounded LruCache + async Dispatchers.IO artwork/icon loader for the Revamped Pearl-Aurora UI.
 *
 * Implements Smart Opaque Square Icon Fit + Edge-Color Seamless Extend:
 * - Transparent cutouts (`!isOpaqueEdge`): dark-violet gradient backing (`#240A4E -> #170636`),
 *   `FIT_CENTER`, tight inner padding (`3dp` on square tiles, `6dp` on wide headers) so logos look bold.
 * - Opaque square icons (`isOpaqueSquare == true`):
 *   - Square tiles: `0dp` padding, transparent backing, `CENTER_CROP` clipped cleanly to rounded corners.
 *   - Wide headers: Edge-Color Seamless Extend (`edgeColor` fill + centered uncropped `FIT_CENTER`).
 * - Wide opaque non-square icons: Edge-Color Seamless Extend cleanly with zero purple borders.
 */
object RevampedArtworkLoader {

    data class CachedArtEntry(
        val bitmap: Bitmap,
        val analysis: ArtworkEdgeAnalysis
    )

    private val maxCacheBytes = minOf(
        28 * 1024 * 1024,
        (Runtime.getRuntime().maxMemory() / 10L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    ).coerceAtLeast(6 * 1024 * 1024)

    private val cache = object : LruCache<String, CachedArtEntry>(maxCacheBytes) {
        override fun sizeOf(key: String, value: CachedArtEntry): Int =
            value.bitmap.allocationByteCount.coerceAtLeast(1)
    }

    private val analysisByIdentity = object : LruCache<Int, ArtworkEdgeAnalysis>(64) {}

    fun getCached(key: String): CachedArtEntry? = synchronized(cache) {
        cache.get(key)?.takeIf { !it.bitmap.isRecycled }
    }

    /**
     * Fast synchronous RAM lookup for any already-decoded station/show/series bitmap matching
     * [uri] (e.g. from Home Tune In cards or Mini-Player) so the Expanded Player can pre-bind
     * crisp artwork before its open transition begins with zero fallback-icon flash.
     */
    fun findCachedByUri(uri: Uri?): CachedArtEntry? {
        val uriStr = uri?.toString()?.takeIf { it.isNotBlank() } ?: return null
        val token = "|$uriStr|"
        synchronized(cache) {
            for ((k, v) in cache.snapshot()) {
                if ((k.contains(token) || k.endsWith("|$uriStr")) && !v.bitmap.isRecycled) {
                    return v
                }
            }
        }
        return null
    }

    fun putCached(key: String, bitmap: Bitmap, analysis: ArtworkEdgeAnalysis = analyzeBitmap(bitmap)) {
        if (bitmap.isRecycled) return
        synchronized(cache) {
            cache.put(key, CachedArtEntry(bitmap, analysis))
        }
    }

    fun invalidateSongArt(artist: String, songTitle: String) {
        val artKey = "song|${AlbumArtDownloader.cacheKey(artist, songTitle)}"
        synchronized(cache) {
            cache.remove(artKey)
        }
    }

    /**
     * Immediately evicts cached bitmaps matching [uri] or [seriesName] / [label] after an in-app
     * `radioconf.ini` icon edit or reset so the UI reflects changes without a full rescan.
     */
    fun invalidateCustomArtwork(uri: Uri? = null, seriesName: String? = null, label: String? = null) {
        if (uri != null) {
            DynamicThemeManager.invalidateBitmapUri(uri)
        }
        val uriStr = uri?.toString().orEmpty()
        val seriesToken = seriesName?.takeIf { it.isNotBlank() }?.let { "|$it|" }
        val labelToken = label?.takeIf { it.isNotBlank() }?.let { "|$it|" }
        synchronized(cache) {
            val keys = cache.snapshot().keys.toList()
            for (k in keys) {
                val matchUri = uriStr.isNotEmpty() && k.contains(uriStr)
                val matchSeriesAndLabel = seriesToken != null && labelToken != null &&
                    k.contains(seriesToken) && k.contains(labelToken)
                val matchSeriesOnly = seriesToken != null && labelToken == null && k.contains(seriesToken)
                if (matchUri || matchSeriesAndLabel || matchSeriesOnly) {
                    cache.remove(k)
                }
            }
        }
    }

    /**
     * Fast (< 0.1 ms) border & corner pixel check on an already-decoded [Bitmap].
     * Always run on `Dispatchers.IO` for freshly decoded bitmaps; cached by bitmap identity.
     */
    fun analyzeBitmap(bitmap: Bitmap): ArtworkEdgeAnalysis {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return ArtworkFitClassifier.classify(0, 0, IntArray(0), IntArray(0))
        }
        val idKey = System.identityHashCode(bitmap)
        synchronized(analysisByIdentity) {
            analysisByIdentity.get(idKey)?.let { return it }
        }
        val w = bitmap.width
        val h = bitmap.height
        val insetX = (w / 40).coerceIn(0, (w - 1) / 4)
        val insetY = (h / 40).coerceIn(0, (h - 1) / 4)
        val x0 = insetX
        val x1 = (w - 1 - insetX).coerceAtLeast(x0)
        val y0 = insetY
        val y1 = (h - 1 - insetY).coerceAtLeast(y0)

        val corners = intArrayOf(
            Color.alpha(bitmap.getPixel(x0, y0)),
            Color.alpha(bitmap.getPixel(x1, y0)),
            Color.alpha(bitmap.getPixel(x0, y1)),
            Color.alpha(bitmap.getPixel(x1, y1))
        )

        // Sample 24 evenly spaced outer-edge pixels (6 per side)
        val samples = IntArray(24)
        var idx = 0
        val steps = 6
        for (i in 0 until steps) {
            val frac = (i + 0.5f) / steps.toFloat()
            val sx = (x0 + ((x1 - x0) * frac).roundToInt()).coerceIn(0, w - 1)
            val sy = (y0 + ((y1 - y0) * frac).roundToInt()).coerceIn(0, h - 1)
            samples[idx++] = bitmap.getPixel(sx, y0)
            samples[idx++] = bitmap.getPixel(sx, y1)
            samples[idx++] = bitmap.getPixel(x0, sy)
            samples[idx++] = bitmap.getPixel(x1, sy)
        }

        val result = ArtworkFitClassifier.classify(w, h, corners, samples)
        synchronized(analysisByIdentity) {
            analysisByIdentity.put(idKey, result)
        }
        return result
    }

    private class RoundedRectOutlineProvider(val radiusPx: Float) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            if (view.width > 0 && view.height > 0) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
    }

    /**
     * Enforces an explicit rounded-rectangle [ViewOutlineProvider] + `clipToOutline = true` so
     * opaque square station icons, song covers, and Mini-Player thumbnails clip cleanly to tile
     * corner radii even when their background drawable is cleared (`background = null`).
     */
    fun applyRoundedCornerClip(view: View, cornerRadiusDp: Float = 12f) {
        val radiusPx = (cornerRadiusDp * view.resources.displayMetrics.density).coerceAtLeast(0f)
        val existing = view.outlineProvider as? RoundedRectOutlineProvider
        if (existing == null || existing.radiusPx != radiusPx) {
            view.outlineProvider = RoundedRectOutlineProvider(radiusPx)
        }
        if (!view.clipToOutline) {
            view.clipToOutline = true
        }
    }

    /**
     * Applies smart opaque/transparent fitting to an [ImageView] (and optional [backingContainer]).
     */
    fun applySmartFit(
        imageView: ImageView,
        bitmap: Bitmap,
        analysis: ArtworkEdgeAnalysis,
        isWideHeader: Boolean = false,
        backingContainer: View? = null,
        squareCutoutPadDp: Float = 3.5f,
        wideCutoutPadDp: Float = 8f,
        wideOpaquePadDp: Float = 4f,
        transparentBgRes: Int = R.drawable.bg_revamped_icon_tile,
        cornerRadiusDp: Float = 12f
    ) {
        val density = imageView.resources.displayMetrics.density
        val mode = if (isWideHeader) analysis.wideHeaderMode else analysis.squareTileMode
        ImageViewCompat.setImageTintList(imageView, null)
        if (!isWideHeader && cornerRadiusDp > 0f) {
            applyRoundedCornerClip(imageView, cornerRadiusDp)
        }

        when (mode) {
            ArtworkFitMode.OPAQUE_FULL_BLEED_CROP -> {
                if (backingContainer != null) {
                    backingContainer.setBackgroundColor(analysis.edgeColor)
                }
                imageView.background = null
                imageView.setPadding(0, 0, 0, 0)
                imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                imageView.setImageBitmap(bitmap)
            }
            ArtworkFitMode.OPAQUE_EDGE_EXTEND -> {
                if (backingContainer != null) {
                    backingContainer.setBackgroundColor(analysis.edgeColor)
                    imageView.background = null
                } else {
                    imageView.setBackgroundColor(analysis.edgeColor)
                }
                val vPad = (wideOpaquePadDp * density).roundToInt()
                imageView.setPadding(0, vPad, 0, vPad)
                imageView.scaleType = ImageView.ScaleType.FIT_CENTER
                imageView.setImageBitmap(bitmap)
            }
            ArtworkFitMode.TRANSPARENT_CUTOUT -> {
                if (backingContainer != null) {
                    backingContainer.setBackgroundResource(transparentBgRes)
                    imageView.background = null
                } else {
                    imageView.setBackgroundResource(transparentBgRes)
                }
                val pad = ((if (isWideHeader) wideCutoutPadDp else squareCutoutPadDp) * density).roundToInt()
                imageView.setPadding(pad, pad, pad, pad)
                imageView.scaleType = ImageView.ScaleType.FIT_CENTER
                imageView.setImageBitmap(bitmap)
            }
        }
    }

    fun bindStationOrShowIcon(
        imageView: ImageView,
        scope: CoroutineScope,
        explicitUri: Uri?,
        seriesName: String,
        label: String,
        @DrawableRes fallbackRes: Int,
        maxDimPx: Int = 256,
        isWideHeader: Boolean = false,
        backingContainer: View? = null,
        transparentBgRes: Int = R.drawable.bg_revamped_icon_tile,
        seriesSubEra: String? = null,
        seriesFormat: String? = null,
        mediaId: String? = null,
        cornerRadiusDp: Float = 12f,
        fullResolution: Boolean = true,
        onAnalysisReady: ((ArtworkEdgeAnalysis) -> Unit)? = null
    ) {
        val ctx = imageView.context.applicationContext
        val density = imageView.resources.displayMetrics.density
        val fallbackPadPx = ((if (isWideHeader) 18f else 8f) * density).roundToInt()
        val isGen4 = Rpf9TtpfIconLoader.isGen4Rpf9Series(
            seriesSubEra = seriesSubEra,
            seriesFormat = seriesFormat,
            mediaId = mediaId,
            seriesName = seriesName
        )
        val dynamicEnabled = DynamicThemeManager.isDynamicThemeEnabled(ctx)
        // Custom user radioconf.ini icons render at full original sharpness (0 = no auto-downscale)
        val decodeMaxDim = if (fullResolution && explicitUri != null) 0 else maxDimPx

        val tagKey = "icon|$seriesName|$isGen4|$dynamicEnabled|$label|${explicitUri?.toString().orEmpty()}|w=$isWideHeader"
        val cacheKey = "icon|$seriesName|$isGen4|$dynamicEnabled|$label|${explicitUri?.toString().orEmpty()}|$decodeMaxDim"
        imageView.tag = tagKey
        if (!isWideHeader && cornerRadiusDp > 0f) {
            applyRoundedCornerClip(imageView, cornerRadiusDp)
        } else {
            imageView.clipToOutline = true
        }

        fun applyEntry(entry: CachedArtEntry) {
            applySmartFit(
                imageView = imageView,
                bitmap = entry.bitmap,
                analysis = entry.analysis,
                isWideHeader = isWideHeader,
                backingContainer = backingContainer,
                transparentBgRes = transparentBgRes,
                cornerRadiusDp = cornerRadiusDp
            )
            onAnalysisReady?.invoke(entry.analysis)
        }

        fun applyFallback() {
            if (backingContainer != null) {
                backingContainer.setBackgroundResource(transparentBgRes)
                imageView.background = null
            } else {
                imageView.setBackgroundResource(transparentBgRes)
            }
            imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
            imageView.setPadding(fallbackPadPx, fallbackPadPx, fallbackPadPx, fallbackPadPx)
            imageView.setImageResource(fallbackRes)
            ImageViewCompat.setImageTintList(imageView, ColorStateList.valueOf(Color.parseColor("#E9D5FF")))
        }

        getCached(cacheKey)?.let {
            applyEntry(it)
            return
        }

        // Strict 4-tier icon priority:
        // 1. Active matched External Dynamic Theme (ONLY when Dynamic Theme is enabled)
        // 2. Per-series radioconf.ini / explicit URI
        // 3. Gen4 native ttdb_ui.ttpf cache (strictly gen4_rpf9 only)
        // 4. Built-in default icon
        val quickDynamicUri = if (dynamicEnabled) {
            DynamicThemeManager.resolveCachedStationIconUriForSeries(ctx, seriesName, label)
        } else {
            null
        }
        val quickUri = quickDynamicUri
            ?: explicitUri
            ?: if (isGen4) {
                Rpf9TtpfIconLoader.getScopedCachedIconUri(
                    seriesSubEra = seriesSubEra,
                    seriesFormat = seriesFormat,
                    mediaId = mediaId,
                    seriesName = seriesName,
                    keys = arrayOf(label)
                )
            } else {
                null
            }
        val quickDecodeDim = if (quickUri != null && quickUri == explicitUri && fullResolution) 0 else maxDimPx
        if (quickUri != null) {
            DynamicThemeManager.getCachedBitmap(quickUri, quickDecodeDim)?.let { memBmp ->
                val analysis = analyzeBitmap(memBmp)
                val entry = CachedArtEntry(memBmp, analysis)
                putCached(cacheKey, memBmp, analysis)
                applyEntry(entry)
                return
            }
        }

        applyFallback()

        scope.launch(Dispatchers.IO) {
            val resolvedDynamicUri = quickDynamicUri ?: if (dynamicEnabled) {
                DynamicThemeManager.resolveStationIconUriForSeries(ctx, seriesName, label)
            } else {
                null
            }
            val resolvedUri = resolvedDynamicUri
                ?: explicitUri
                ?: if (isGen4) {
                    Rpf9TtpfIconLoader.getScopedCachedIconUri(
                        seriesSubEra = seriesSubEra,
                        seriesFormat = seriesFormat,
                        mediaId = mediaId,
                        seriesName = seriesName,
                        keys = arrayOf(label)
                    )
                } else {
                    null
                }
            val finalDecodeDim = if (resolvedUri != null && resolvedUri == explicitUri && fullResolution) 0 else maxDimPx
            val loaded = resolvedUri?.let { DynamicThemeManager.loadBitmap(ctx, it, finalDecodeDim) }
            if (loaded != null && !loaded.isRecycled) {
                val analysis = analyzeBitmap(loaded)
                val entry = CachedArtEntry(loaded, analysis)
                putCached(cacheKey, loaded, analysis)
                withContext(Dispatchers.Main.immediate) {
                    if (imageView.tag == tagKey) {
                        applyEntry(entry)
                    }
                }
            }
        }
    }

    fun bindSongAlbumArt(
        imageView: ImageView,
        scope: CoroutineScope,
        artist: String,
        songTitle: String,
        skipAlbumArt: Boolean,
        fallbackStationUri: Uri?,
        seriesName: String,
        stationName: String,
        maxDimPx: Int = 256,
        cornerRadiusDp: Float = 12f
    ) {
        applyRoundedCornerClip(imageView, cornerRadiusDp)
        if (skipAlbumArt || artist.isBlank() || songTitle.isBlank()) {
            applyMusicNoteFallback(imageView)
            return
        }

        val ctx = imageView.context.applicationContext
        val artKey = "song|${AlbumArtDownloader.cacheKey(artist, songTitle)}"
        imageView.tag = artKey

        fun applySquareCover(bmp: Bitmap) {
            imageView.background = null
            ImageViewCompat.setImageTintList(imageView, null)
            imageView.setPadding(0, 0, 0, 0)
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
            imageView.setImageBitmap(bmp)
        }

        getCached(artKey)?.let {
            applySquareCover(it.bitmap)
            return
        }

        AlbumArtDownloader.getMemoryCachedAlbumArt(artist, songTitle)?.let { mem ->
            putCached(artKey, mem)
            applySquareCover(mem)
            return
        }

        // Crisp music-note fallback while checking disk cache on Dispatchers.IO
        applyMusicNoteFallback(imageView)

        scope.launch(Dispatchers.IO) {
            val diskArt = AlbumArtDownloader.getCachedAlbumArt(ctx, artist, songTitle)
            if (diskArt != null && !diskArt.isRecycled) {
                putCached(artKey, diskArt)
                withContext(Dispatchers.Main.immediate) {
                    if (imageView.tag == artKey) {
                        applySquareCover(diskArt)
                    }
                }
            }
        }
    }

    private fun applyMusicNoteFallback(imageView: ImageView) {
        val density = imageView.resources.displayMetrics.density
        val pad = (10f * density).roundToInt()
        imageView.setBackgroundResource(R.drawable.bg_revamped_icon_tile)
        imageView.setPadding(pad, pad, pad, pad)
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageView.setImageResource(R.drawable.ic_revamped_music_note_20)
        ImageViewCompat.setImageTintList(imageView, ColorStateList.valueOf(Color.parseColor("#E9D5FF")))
    }

    @SuppressLint("ClickableViewAccessibility")
    fun attachSpringPress(view: View, pressedScale: Float = 0.95f) {
        val downX = SpringAnimation(view, DynamicAnimation.SCALE_X, pressedScale).apply {
            spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
            spring.stiffness = 700f
        }
        val downY = SpringAnimation(view, DynamicAnimation.SCALE_Y, pressedScale).apply {
            spring.dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
            spring.stiffness = 700f
        }
        val upX = SpringAnimation(view, DynamicAnimation.SCALE_X, 1f).apply {
            spring.dampingRatio = 0.56f
            spring.stiffness = 460f
        }
        val upY = SpringAnimation(view, DynamicAnimation.SCALE_Y, 1f).apply {
            spring.dampingRatio = 0.56f
            spring.stiffness = 460f
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    upX.cancel()
                    upY.cancel()
                    downX.start()
                    downY.start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    downX.cancel()
                    downY.cancel()
                    upX.start()
                    upY.start()
                }
            }
            false
        }
    }
}
