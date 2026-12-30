package com.sc.gtradio.media.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseR35UiLogicUnitTest {

    @Test
    fun genreTitleCaseConvertsAllCapsAndPreservesAcronyms() {
        assertEquals("Rare Groove • Funk", RevampedHubLogic.formatGenreTitleCase("RARE GROOVE / FUNK"))
        assertEquals("Pop • Dance-Pop", RevampedHubLogic.formatGenreTitleCase("POP / DANCE-POP"))
        assertEquals("Hip-Hop • R&B", RevampedHubLogic.formatGenreTitleCase("HIP-HOP / R&B"))
        assertEquals("UK Garage • EDM • FM", RevampedHubLogic.formatGenreTitleCase("UK GARAGE / EDM / FM"))
        assertEquals("DJ Mix • 80s Synthpop", RevampedHubLogic.formatGenreTitleCase("DJ MIX / 80S SYNTHPOP"))
        assertEquals("Classic Rock and Roll", RevampedHubLogic.formatGenreTitleCase("CLASSIC ROCK AND ROLL"))
        assertEquals("", RevampedHubLogic.formatGenreTitleCase("   "))
        assertEquals("", RevampedHubLogic.formatGenreTitleCase(null))

        assertEquals("DJ • Host One", RevampedHubLogic.formatHostLine("Host One", isTalkStation = false))
        assertEquals("Host • Panel Lead", RevampedHubLogic.formatHostLine("Panel Lead", isTalkStation = true))
        assertEquals("Hosted • Live Mix", RevampedHubLogic.formatHostLine("", isTalkStation = false))
        assertEquals("DJ Alpha", RevampedHubLogic.formatHostLine("DJ Alpha", isTalkStation = false))
    }

    @Test
    fun artworkFitClassifierDistinguishesTransparentCutoutsOpaqueSquaresAndWideBanners() {
        // 1. Transparent cutout logo -> TRANSPARENT_CUTOUT on both square & wide headers
        val transparentCorners = intArrayOf(0, 0, 0, 0)
        val transparentBorder = IntArray(24) { 0x00000000 }
        val cutout = ArtworkFitClassifier.classify(512, 512, transparentCorners, transparentBorder)
        assertFalse(cutout.isOpaqueEdge)
        assertFalse(cutout.isOpaqueSquare)
        assertEquals(ArtworkFitMode.TRANSPARENT_CUTOUT, cutout.squareTileMode)
        assertEquals(ArtworkFitMode.TRANSPARENT_CUTOUT, cutout.wideHeaderMode)

        // 2. Opaque square icon -> FULL_BLEED_CROP on square tiles, EDGE_EXTEND on wide headers
        val solidNavy = 0xFF102040.toInt()
        val opaqueCorners = intArrayOf(255, 255, 255, 255)
        val opaqueBorder = IntArray(24) { solidNavy }
        // Inject one noisy anti-aliased edge pixel to confirm median rejects outliers
        opaqueBorder[0] = 0xFFFFFFFF.toInt()
        val opaqueSq = ArtworkFitClassifier.classify(512, 512, opaqueCorners, opaqueBorder)
        assertTrue(opaqueSq.isOpaqueEdge)
        assertTrue(opaqueSq.isOpaqueSquare)
        assertEquals(solidNavy, opaqueSq.edgeColor)
        assertEquals(ArtworkFitMode.OPAQUE_FULL_BLEED_CROP, opaqueSq.squareTileMode)
        assertEquals(ArtworkFitMode.OPAQUE_EDGE_EXTEND, opaqueSq.wideHeaderMode)

        // 3. Opaque wide banner (aspect 2.0) -> EDGE_EXTEND on both without cropping text
        val opaqueWide = ArtworkFitClassifier.classify(800, 400, opaqueCorners, opaqueBorder)
        assertTrue(opaqueWide.isOpaqueEdge)
        assertFalse(opaqueWide.isOpaqueSquare)
        assertEquals(ArtworkFitMode.OPAQUE_EDGE_EXTEND, opaqueWide.squareTileMode)
        assertEquals(ArtworkFitMode.OPAQUE_EDGE_EXTEND, opaqueWide.wideHeaderMode)
    }

    @Test
    fun occasionalAuroraSchedulerRespectsSleepBoundsEdgeSelectionAndSmoothPulse() {
        val scheduler = OccasionalAuroraScheduler(seed = 42L)
        val initial = scheduler.currentSnapshot()
        assertFalse("Should start calm on pearl-white canvas", initial.isVisible)
        assertEquals(0f, initial.alpha, 0.0001f)
        assertTrue(
            "Initial sleep must be in 10..18s range (was ${initial.nextSleepRemainingSec})",
            initial.nextSleepRemainingSec in OccasionalAuroraScheduler.MIN_SLEEP_SEC..OccasionalAuroraScheduler.MAX_SLEEP_SEC
        )

        var sawTop = false
        var sawBottom = false
        var sawPeakAlpha = false
        var pulseTransitions = 0
        var wasVisible = false
        var currentPulseDuration = 0f
        val completedPulseDurations = ArrayList<Float>()

        // Simulate 240 seconds in 0.2s steps
        val step = 0.2f
        for (tick in 0 until 1200) {
            val snap = scheduler.advance(step)
            assertTrue("Alpha must stay clamped in [0, 1]", snap.alpha in 0f..1f)
            if (snap.isVisible) {
                currentPulseDuration += step
                if (snap.activeEdge == AuroraEdge.TOP) sawTop = true
                if (snap.activeEdge == AuroraEdge.BOTTOM) sawBottom = true
                if (snap.alpha >= 0.98f) sawPeakAlpha = true
                if (!wasVisible) pulseTransitions++
            } else if (wasVisible) {
                completedPulseDurations.add(currentPulseDuration)
                currentPulseDuration = 0f
            }
            wasVisible = snap.isVisible
        }

        assertTrue("Expected multiple aurora pulses over 240s, got $pulseTransitions", pulseTransitions >= 8)
        assertTrue("Should randomly anchor along TOP edge", sawTop)
        assertTrue("Should randomly anchor along BOTTOM edge", sawBottom)
        assertTrue("Pulse should smoothly reach full peak alpha", sawPeakAlpha)
        assertTrue("Should complete pulses cleanly", completedPulseDurations.isNotEmpty())
        for (dur in completedPulseDurations) {
            assertTrue("Each pulse should last ~5..8s (was ${dur}s)", dur in 4.6f..8.0f)
        }
    }

    @Test
    fun silkWaveEnvelopeProcessorHasSnappierAttackReleaseAndHigherVelocity() {
        assertTrue(SilkWaveEnvelopeProcessor.VELOCITY_MULTIPLIER >= 1.8f)

        val proc = SilkWaveEnvelopeProcessor()
        val hotBands = FloatArray(32) { 0.95f }
        // Single 50ms frame should rise sharply with the higher attack rate
        proc.update(hotBands, isPlaybackActive = true, dtSeconds = 0.05f)
        assertTrue("Low energy should react crisply (> 0.55), was ${proc.lowEnergy}", proc.lowEnergy > 0.55f)
        assertTrue("Mid energy should react crisply (> 0.55), was ${proc.midEnergy}", proc.midEnergy > 0.55f)
        assertTrue("High energy should react crisply (> 0.55), was ${proc.highEnergy}", proc.highEnergy > 0.55f)

        // Release when paused should decay smoothly back toward rest
        val peak = proc.lowEnergy
        proc.update(null, isPlaybackActive = false, dtSeconds = 0.1f)
        assertTrue("Energy should decay when playback stops", proc.lowEnergy < peak * 0.65f)
    }
}
