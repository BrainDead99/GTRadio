package com.sc.gtradio.media.core

import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseR1RevampedUnitTest {

    @After
    fun tearDown() {
        RadioTelemetryBridge.resetScanTelemetry()
    }

    @Test
    fun albumArtDownloaderUpgradesApiUrlsToHighRes() {
        // iTunes: 100x100bb and legacy 300x300bb both upgrade cleanly to 600x600bb
        assertEquals(
            "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/600x600bb.jpg",
            AlbumArtDownloader.upgradeItunesArtworkUrl(
                "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/100x100bb.jpg"
            )
        )
        assertEquals(
            "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/600x600bb.png",
            AlbumArtDownloader.upgradeItunesArtworkUrl(
                "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/100x100bb.png"
            )
        )
        assertEquals(
            "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/600x600bb.jpg",
            AlbumArtDownloader.upgradeItunesArtworkUrl(
                "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/300x300bb.jpg"
            )
        )
        assertEquals("", AlbumArtDownloader.upgradeItunesArtworkUrl(""))

        // Deezer: prefer cover_xl (1000x1000) or cover_big (500x500) over cover_medium (250x250)
        assertEquals(
            "https://cdn.example/cover_xl.jpg",
            AlbumArtDownloader.selectBestDeezerCoverUrl(
                coverBig = "https://cdn.example/cover_big.jpg",
                coverXl = "https://cdn.example/cover_xl.jpg",
                coverMedium = "https://cdn.example/cover_medium.jpg"
            )
        )
        assertEquals(
            "https://cdn.example/cover_big.jpg",
            AlbumArtDownloader.selectBestDeezerCoverUrl(
                coverBig = "https://cdn.example/cover_big.jpg",
                coverXl = "",
                coverMedium = "https://cdn.example/cover_medium.jpg"
            )
        )
        assertEquals(
            "https://cdn.example/cover_medium.jpg",
            AlbumArtDownloader.selectBestDeezerCoverUrl(
                coverBig = null,
                coverXl = null,
                coverMedium = "https://cdn.example/cover_medium.jpg"
            )
        )

        // Cover Art Archive: prefer front-500 over front-250
        assertEquals(
            "https://coverartarchive.org/release/1234-5678/front-500",
            AlbumArtDownloader.buildCoverArtArchiveUrl("1234-5678")
        )
    }

    @Test
    fun albumArtScalingPreservesAspectRatioAt600PxAndCrispQualityTargets() {
        assertEquals(600, AlbumArtDownloader.CACHE_MAX_DIMENSION_PX)
        assertEquals(90, AlbumArtDownloader.CACHE_JPEG_QUALITY)
        assertEquals(512, MEDIA_SESSION_ART_MAX_DIM_PX)
        assertEquals(88, MEDIA_SESSION_ART_JPEG_QUALITY)

        // Square high-res cover -> 600x600
        assertEquals(Pair(600, 600), AlbumArtDownloader.computeScaledDimensions(1000, 1000))
        // Landscape high-res -> proportional <= 600
        assertEquals(Pair(600, 400), AlbumArtDownloader.computeScaledDimensions(1200, 800))
        // Portrait high-res -> proportional <= 600
        assertEquals(Pair(400, 600), AlbumArtDownloader.computeScaledDimensions(800, 1200))
        // Already <= 600 -> never upscaled
        assertEquals(Pair(500, 500), AlbumArtDownloader.computeScaledDimensions(500, 500))
        assertEquals(Pair(600, 450), AlbumArtDownloader.computeScaledDimensions(600, 450))
        // Custom IPC limit (512 px)
        assertEquals(Pair(512, 512), AlbumArtDownloader.computeScaledDimensions(600, 600, MEDIA_SESSION_ART_MAX_DIM_PX))
    }

    @Test
    fun dynamicThemeDefaultsToFalseAndRespectsExplicitUserOptIn() {
        assertFalse(
            "External Dynamic Theme must default to OFF on fresh installs",
            DynamicThemeManager.DEFAULT_DYNAMIC_THEME_ENABLED
        )
        // Fresh install: neither primary nor legacy key present
        assertFalse(
            DynamicThemeManager.resolveDynamicThemeEnabled(
                hasPrimaryKey = false,
                primaryValue = DynamicThemeManager.DEFAULT_DYNAMIC_THEME_ENABLED,
                legacyValue = DynamicThemeManager.DEFAULT_DYNAMIC_THEME_ENABLED
            )
        )
        // Explicit user opt-in via primary key
        assertTrue(
            DynamicThemeManager.resolveDynamicThemeEnabled(
                hasPrimaryKey = true,
                primaryValue = true,
                legacyValue = false
            )
        )
        // Explicit opt-out via primary key overrides legacy true
        assertFalse(
            DynamicThemeManager.resolveDynamicThemeEnabled(
                hasPrimaryKey = true,
                primaryValue = false,
                legacyValue = true
            )
        )
        // Legacy opt-in still respected when primary key absent
        assertTrue(
            DynamicThemeManager.resolveDynamicThemeEnabled(
                hasPrimaryKey = false,
                primaryValue = false,
                legacyValue = true
            )
        )
    }

    @Test
    fun radioTelemetryBridgeProgressesScanStagesMonotonically() {
        RadioTelemetryBridge.resetScanTelemetry()
        assertEquals(LibraryScanStage.IDLE, RadioTelemetryBridge.scanStage.value)
        assertFalse(RadioTelemetryBridge.isLibraryScanning.value)
        assertEquals(0f, RadioTelemetryBridge.scanStage.value.progressFraction, 0.001f)

        // Stage 1: Stations & Broadcasts
        RadioTelemetryBridge.updateScanStage(LibraryScanStage.SCANNING_STATIONS)
        assertTrue(RadioTelemetryBridge.isLibraryScanning.value)
        val p1 = RadioTelemetryBridge.scanStage.value.progressFraction
        assertTrue("Stage 1 progress should be in (0, 0.5)", p1 > 0f && p1 < 0.5f)

        // Stage 2: Tracklists & Metadata
        RadioTelemetryBridge.updateScanStage(LibraryScanStage.SCANNING_METADATA)
        assertTrue(RadioTelemetryBridge.isLibraryScanning.value)
        val p2 = RadioTelemetryBridge.scanStage.value.progressFraction
        assertTrue("Stage 2 progress should exceed Stage 1", p2 > p1)

        // Stage 3: Themes & Icons
        RadioTelemetryBridge.updateScanStage(LibraryScanStage.SCANNING_THEMES)
        assertTrue(RadioTelemetryBridge.isLibraryScanning.value)
        val p3 = RadioTelemetryBridge.scanStage.value.progressFraction
        assertTrue("Stage 3 progress should exceed Stage 2", p3 > p2 && p3 < 1f)

        // Completion
        RadioTelemetryBridge.updateScanStage(LibraryScanStage.COMPLETE)
        assertFalse(RadioTelemetryBridge.isLibraryScanning.value)
        assertEquals(1.0f, RadioTelemetryBridge.scanStage.value.progressFraction, 0.001f)

        // Manual rescan request increments sequence and re-enters stage 1
        val seqBefore = RadioTelemetryBridge.manualRescanSequence.value
        val seqAfter = RadioTelemetryBridge.notifyManualRescanRequested()
        assertEquals(seqBefore + 1L, seqAfter)
        assertEquals(LibraryScanStage.SCANNING_STATIONS, RadioTelemetryBridge.scanStage.value)
        assertTrue(RadioTelemetryBridge.isLibraryScanning.value)

        // Ending scan via setLibraryScanning(false) lands cleanly on COMPLETE
        RadioTelemetryBridge.setLibraryScanning(false)
        assertFalse(RadioTelemetryBridge.isLibraryScanning.value)
        assertEquals(LibraryScanStage.COMPLETE, RadioTelemetryBridge.scanStage.value)
    }
}
