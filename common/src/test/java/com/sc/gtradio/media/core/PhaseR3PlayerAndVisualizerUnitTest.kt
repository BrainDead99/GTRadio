package com.sc.gtradio.media.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseR3PlayerAndVisualizerUnitTest {

    @Test
    fun silkWaveEnvelopeProcessorHandlesSilenceImpulseFullScaleAndNonFiniteValues() {
        val proc = SilkWaveEnvelopeProcessor()

        // 1. Starts calm at resting whisper
        assertEquals(SilkWaveEnvelopeProcessor.REST_ENERGY, proc.lowEnergy, 0.001f)
        assertEquals(SilkWaveEnvelopeProcessor.REST_ENERGY, proc.midEnergy, 0.001f)
        assertEquals(SilkWaveEnvelopeProcessor.REST_ENERGY, proc.highEnergy, 0.001f)

        // 2. Single-band low impulse raises lowEnergy selectively without NaN or overshoot
        val bassImpulse = FloatArray(32) { idx -> if (idx < 6) 1.0f else 0.0f }
        repeat(6) { proc.update(bassImpulse, isPlaybackActive = true, dtSeconds = 1f / 60f) }
        assertTrue("Bass impulse must raise lowEnergy above midEnergy", proc.lowEnergy > proc.midEnergy + 0.25f)
        assertTrue(proc.lowEnergy in 0f..1f)
        assertTrue(proc.midEnergy in 0f..1f)
        assertTrue(proc.highEnergy in 0f..1f)

        // 3. Full-scale 32-band input converges cleanly near 1.0f
        val fullScale = FloatArray(32) { 1.0f }
        repeat(60) { proc.update(fullScale, isPlaybackActive = true, dtSeconds = 1f / 60f) }
        assertTrue("Full scale lowEnergy should exceed 0.95", proc.lowEnergy > 0.95f)
        assertTrue("Full scale midEnergy should exceed 0.95", proc.midEnergy > 0.95f)
        assertTrue("Full scale highEnergy should exceed 0.95", proc.highEnergy > 0.95f)

        // 4. Hostile NaN / Infinity / negative inputs stay strictly finite and clamped in [0, 1]
        val hostile = FloatArray(32) { idx ->
            when (idx % 4) {
                0 -> Float.NaN
                1 -> Float.POSITIVE_INFINITY
                2 -> Float.NEGATIVE_INFINITY
                else -> -99.5f
            }
        }
        proc.update(hostile, isPlaybackActive = true, dtSeconds = Float.NaN)
        assertTrue(proc.lowEnergy.isFinite() && proc.lowEnergy in 0f..1f)
        assertTrue(proc.midEnergy.isFinite() && proc.midEnergy in 0f..1f)
        assertTrue(proc.highEnergy.isFinite() && proc.highEnergy in 0f..1f)

        // 5. Paused / silent input smoothly decays back down toward calm resting whisper
        repeat(120) { proc.update(null, isPlaybackActive = false, dtSeconds = 1f / 60f) }
        assertTrue("Paused lowEnergy must decay below 0.10", proc.lowEnergy < 0.10f)
        assertTrue("Paused midEnergy must decay below 0.10", proc.midEnergy < 0.10f)
        assertTrue("Paused highEnergy must decay below 0.10", proc.highEnergy < 0.10f)

        // 6. Tapered edge envelope pinches cleanly to 0 at both edges and peaks at 1 in center
        assertEquals(0f, SilkWaveEnvelopeProcessor.edgeTaper(0f), 0.0001f)
        assertEquals(1f, SilkWaveEnvelopeProcessor.edgeTaper(0.5f), 0.0001f)
        assertEquals(0f, SilkWaveEnvelopeProcessor.edgeTaper(1f), 0.0001f)
        assertEquals(0f, SilkWaveEnvelopeProcessor.edgeTaper(Float.NaN), 0.0001f)
    }

    @Test
    fun expandedPlayerModeVisibilityEnforcesStrictRadioMusicPodcastRulesAndZeroHeartButton() {
        // Live Radio Mode: strictly NO SeekBar, NO timestamps, NO Shuffle/Repeat, NO -15/+15, NO Queue, NO Heart
        val radio = RevampedPlayerLogic.resolveExpandedPlayerVisibility(
            isTracklistMode = false,
            isTalkEpisode = false,
            isPodcastEpisode = false
        )
        assertEquals(ExpandedPlayerMode.LIVE_RADIO, radio.mode)
        assertEquals("ON AIR", radio.modeBadgeText)
        assertFalse(radio.showSeekBarAndTimestamps)
        assertFalse(radio.showShuffleAndRepeat)
        assertFalse(radio.showSkip15Buttons)
        assertFalse(radio.showQueueButton)
        assertFalse(radio.showHeartButton)
        assertFalse(radio.showAudioOutputPill)
        assertTrue(radio.showBottomSilkVisualizer)

        // Tracklist Music Mode: SeekBar + Shuffle/Repeat + Queue, NO -15/+15, NO Heart
        val music = RevampedPlayerLogic.resolveExpandedPlayerVisibility(
            isTracklistMode = true,
            isTalkEpisode = false,
            isPodcastEpisode = false
        )
        assertEquals(ExpandedPlayerMode.TRACKLIST_MUSIC, music.mode)
        assertEquals("TRACKLIST", music.modeBadgeText)
        assertTrue(music.showSeekBarAndTimestamps)
        assertTrue(music.showShuffleAndRepeat)
        assertFalse(music.showSkip15Buttons)
        assertTrue(music.showQueueButton)
        assertFalse(music.showHeartButton)
        assertFalse(music.showAudioOutputPill)
        assertTrue(music.showBottomSilkVisualizer)

        // Podcast Mode: SeekBar + -15s/+15s + Queue, NO Shuffle/Repeat, NO Heart
        val podcast = RevampedPlayerLogic.resolveExpandedPlayerVisibility(
            isTracklistMode = true,
            isTalkEpisode = true,
            isPodcastEpisode = true
        )
        assertEquals(ExpandedPlayerMode.PODCAST_TALK, podcast.mode)
        assertEquals("PODCAST", podcast.modeBadgeText)
        assertTrue(podcast.showSeekBarAndTimestamps)
        assertFalse(podcast.showShuffleAndRepeat)
        assertTrue(podcast.showSkip15Buttons)
        assertTrue(podcast.showQueueButton)
        assertFalse(podcast.showHeartButton)
        assertFalse(podcast.showAudioOutputPill)
        assertTrue(podcast.showBottomSilkVisualizer)

        // Talk Radio Tracklist Mode: SeekBar + -15s/+15s + Queue, TALK RADIO badge, NO Heart
        val talk = RevampedPlayerLogic.resolveExpandedPlayerVisibility(
            isTracklistMode = true,
            isTalkEpisode = true,
            isPodcastEpisode = false
        )
        assertEquals(ExpandedPlayerMode.PODCAST_TALK, talk.mode)
        assertEquals("TALK RADIO", talk.modeBadgeText)
        assertTrue(talk.showSeekBarAndTimestamps)
        assertTrue(talk.showSkip15Buttons)
        assertTrue(talk.showQueueButton)
        assertFalse(talk.showHeartButton)
    }

    @Test
    fun showDetailMetadataAndRuntimeFormattingAreCleanAndNonEmpty() {
        assertEquals("5 Episodes • 40m", RevampedPlayerLogic.formatShowHeaderSummary(5, 2400))
        assertEquals("1 Episode • 1h 5m", RevampedPlayerLogic.formatShowHeaderSummary(1, 3900))
        assertEquals("3 Episodes", RevampedPlayerLogic.formatShowHeaderSummary(3, 0))

        assertEquals("Host Alpha • Talk Net", RevampedPlayerLogic.formatShowBadgePill("Host Alpha", "Talk Net", false))
        assertEquals("Host Beta • Podcast", RevampedPlayerLogic.formatShowBadgePill("Host Beta", "Show Name", true))
        assertEquals("Podcast", RevampedPlayerLogic.formatShowBadgePill("", "Show Name", true))
        assertEquals("Talk Net", RevampedPlayerLogic.formatShowBadgePill("", "Talk Net", false))
        assertEquals("Talk Radio", RevampedPlayerLogic.formatShowBadgePill("", "", false))

        assertEquals("8:15", RevampedPlayerLogic.formatEpisodeDurationPill(495))
        assertEquals("", RevampedPlayerLogic.formatEpisodeDurationPill(0))
    }
}
