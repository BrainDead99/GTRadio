package com.sc.gtradio.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.core.widget.ImageViewCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.sc.gtradio.R
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.rpf9.Rpf9TtpfIconLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Bounded LruCache + async Dispatchers.IO artwork/icon loader for the Revamped Pearl-Aurora UI.
 *
 * Ensures user-supplied white-only transparent station PNGs always render crisply inside dark-violet
 * rounded-square backing tiles (`#240A4E -> #3B1578`) while full-bleed square `600x600` album covers
 * render edge-to-edge with `CENTER_CROP`.
 */
object RevampedArtworkLoader {

    private val maxCacheBytes = minOf(
        12 * 1024 * 1024,
        (Runtime.getRuntime().maxMemory() / 12L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    ).coerceAtLeast(4 * 1024 * 1024)

    private val cache = object : LruCache<String, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    fun getCached(key: String): Bitmap? = synchronized(cache) {
        cache.get(key)?.takeIf { !it.isRecycled }
    }

    fun putCached(key: String, bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        synchronized(cache) {
            cache.put(key, bitmap)
        }
    }

    fun bindStationOrShowIcon(
        imageView: ImageView,
        scope: CoroutineScope,
        explicitUri: Uri?,
        seriesName: String,
        label: String,
        @DrawableRes fallbackRes: Int,
        maxDimPx: Int = 192
    ) {
        val ctx = imageView.context.applicationContext
        val density = imageView.resources.displayMetrics.density
        val padPx = (6f * density).roundToInt()

        val tagKey = "icon|$seriesName|$label|${explicitUri?.toString().orEmpty()}"
        imageView.tag = tagKey
        imageView.setBackgroundResource(R.drawable.bg_revamped_icon_tile)
        imageView.clipToOutline = true

        fun applyLogoBitmap(bmp: Bitmap) {
            ImageViewCompat.setImageTintList(imageView, null)
            imageView.scaleType = ImageView.ScaleType.FIT_CENTER
            imageView.setPadding(padPx, padPx, padPx, padPx)
            imageView.setImageBitmap(bmp)
        }

        fun applyFallback() {
            imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
            imageView.setPadding(padPx + (2f * density).roundToInt(), padPx + (2f * density).roundToInt(), padPx + (2f * density).roundToInt(), padPx + (2f * density).roundToInt())
            imageView.setImageResource(fallbackRes)
            ImageViewCompat.setImageTintList(imageView, ColorStateList.valueOf(Color.parseColor("#E9D5FF")))
        }

        getCached(tagKey)?.let {
            applyLogoBitmap(it)
            return
        }

        // Fast memory check before spawning IO work
        val quickUri = explicitUri
            ?: Rpf9TtpfIconLoader.getCachedIconUriAnyArchive(label)
        if (quickUri != null) {
            DynamicThemeManager.getCachedBitmap(quickUri, maxDimPx)?.let { memBmp ->
                putCached(tagKey, memBmp)
                applyLogoBitmap(memBmp)
                return
            }
        }

        applyFallback()

        scope.launch(Dispatchers.IO) {
            val resolvedUri = quickUri
                ?: DynamicThemeManager.resolveStationIconUriForSeries(ctx, seriesName, label)
                ?: Rpf9TtpfIconLoader.getCachedIconUriAnyArchive(label)
            val loaded = resolvedUri?.let { DynamicThemeManager.loadBitmap(ctx, it, maxDimPx) }
            if (loaded != null && !loaded.isRecycled) {
                putCached(tagKey, loaded)
                withContext(Dispatchers.Main.immediate) {
                    if (imageView.tag == tagKey) {
                        applyLogoBitmap(loaded)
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
        maxDimPx: Int = 256
    ) {
        if (skipAlbumArt || artist.isBlank() || songTitle.isBlank()) {
            bindStationOrShowIcon(
                imageView = imageView,
                scope = scope,
                explicitUri = fallbackStationUri,
                seriesName = seriesName,
                label = stationName,
                fallbackRes = R.drawable.ic_revamped_music_note_20,
                maxDimPx = maxDimPx
            )
            return
        }

        val ctx = imageView.context.applicationContext
        val artKey = "song|${AlbumArtDownloader.cacheKey(artist, songTitle)}"
        imageView.tag = artKey
        imageView.setBackgroundResource(R.drawable.bg_revamped_icon_tile)
        imageView.clipToOutline = true

        fun applySquareCover(bmp: Bitmap) {
            ImageViewCompat.setImageTintList(imageView, null)
            imageView.setPadding(0, 0, 0, 0)
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
            imageView.setImageBitmap(bmp)
        }

        getCached(artKey)?.let {
            applySquareCover(it)
            return
        }

        AlbumArtDownloader.getMemoryCachedAlbumArt(artist, songTitle)?.let { mem ->
            putCached(artKey, mem)
            applySquareCover(mem)
            return
        }

        // Show station icon/fallback cleanly while checking disk album art on IO
        val density = imageView.resources.displayMetrics.density
        val pad = (8f * density).roundToInt()
        imageView.setPadding(pad, pad, pad, pad)
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageView.setImageResource(R.drawable.ic_revamped_music_note_20)
        ImageViewCompat.setImageTintList(imageView, ColorStateList.valueOf(Color.parseColor("#E9D5FF")))

        scope.launch(Dispatchers.IO) {
            val diskArt = AlbumArtDownloader.getCachedAlbumArt(ctx, artist, songTitle)
            if (diskArt != null && !diskArt.isRecycled) {
                putCached(artKey, diskArt)
                withContext(Dispatchers.Main.immediate) {
                    if (imageView.tag == artKey) {
                        applySquareCover(diskArt)
                    }
                }
            } else if (fallbackStationUri != null) {
                val logo = DynamicThemeManager.loadBitmap(ctx, fallbackStationUri, maxDimPx)
                if (logo != null && !logo.isRecycled) {
                    withContext(Dispatchers.Main.immediate) {
                        if (imageView.tag == artKey) {
                            val logoPad = (6f * density).roundToInt()
                            ImageViewCompat.setImageTintList(imageView, null)
                            imageView.setPadding(logoPad, logoPad, logoPad, logoPad)
                            imageView.scaleType = ImageView.ScaleType.FIT_CENTER
                            imageView.setImageBitmap(logo)
                        }
                    }
                }
            }
        }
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
