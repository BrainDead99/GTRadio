package com.sc.gtradio.media

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure JVM unit tests for the Gen3.1 (RPF3) Headset Audio Polish DSP chain in [RadioAudioProcessor].
 */
class Rpf3HeadsetPolishUnitTest {

    private fun createProcessor(
        sampleRate: Int,
        channelCount: Int,
        polishMode: Rpf3HeadsetPolishMode = Rpf3HeadsetPolishMode.OFF,
        rpf3EngineActive: Boolean = false,
        loudnessEnabled: Boolean = false,
        carEqEnabled: Boolean = false
    ): RadioAudioProcessor {
        val processor = RadioAudioProcessor(context = null)
        processor.isLoudnessEnabled = loudnessEnabled
        processor.isCarEqEnabled = carEqEnabled
        processor.setRpf3HeadsetPolishMode(polishMode)
        processor.setRpf3EngineActive(rpf3EngineActive)
        processor.configure(
            AudioProcessor.AudioFormat(sampleRate, channelCount, C.ENCODING_PCM_16BIT)
        )
        processor.flush()
        return processor
    }

    private fun generateSinePcm(
        sampleRate: Int,
        channelCount: Int,
        freqHz: Double,
        amplitude: Double,
        numFrames: Int,
        startFrame: Int = 0
    ): ShortArray {
        val samples = ShortArray(numFrames * channelCount)
        val omega = 2.0 * PI * freqHz / sampleRate.toDouble()
        for (frame in 0 until numFrames) {
            val phase = omega * (startFrame + frame).toDouble()
            val v = (sin(phase) * amplitude * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
            for (ch in 0 until channelCount) {
                samples[frame * channelCount + ch] = v
            }
        }
        return samples
    }

    private fun processPcm(processor: RadioAudioProcessor, input: ShortArray): ShortArray {
        val inBuf = ByteBuffer.allocateDirect(input.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in input) {
            inBuf.putShort(s)
        }
        inBuf.flip()
        processor.queueInput(inBuf)
        val outBuf = processor.output
        val outCount = outBuf.remaining() / 2
        val result = ShortArray(outCount)
        for (i in 0 until outCount) {
            result[i] = outBuf.short
        }
        return result
    }

    private fun measureRms(samples: ShortArray, startIndex: Int, endIndex: Int): Double {
        var sumSq = 0.0
        var count = 0
        for (i in startIndex until endIndex) {
            val norm = samples[i].toDouble() / 32768.0
            sumSq += norm * norm
            count++
        }
        return if (count > 0) sqrt(sumSq / count.toDouble()) else 0.0
    }

    private fun measureGainDb(
        sampleRate: Int,
        channelCount: Int,
        freqHz: Double,
        mode: Rpf3HeadsetPolishMode,
        amplitude: Double = 0.5
    ): Double {
        val processor = createProcessor(
            sampleRate = sampleRate,
            channelCount = channelCount,
            polishMode = mode,
            rpf3EngineActive = true,
            loudnessEnabled = false,
            carEqEnabled = false
        )
        // 0.6s steady-state sine; skip first 0.2s for biquad settling
        val totalFrames = (sampleRate * 0.6).toInt()
        val settleFrames = (sampleRate * 0.2).toInt()
        val input = generateSinePcm(sampleRate, channelCount, freqHz, amplitude, totalFrames)
        val output = processPcm(processor, input)
        val startSample = settleFrames * channelCount
        val inRms = measureRms(input, startSample, input.size)
        val outRms = measureRms(output, startSample, output.size)
        return 20.0 * log10((outRms + 1e-12) / (inRms + 1e-12))
    }

    @Test
    fun prefParsingDefaultsToOffAndMapsModes() {
        assertEquals(Rpf3HeadsetPolishMode.OFF, Rpf3HeadsetPolishMode.fromPref(null))
        assertEquals(Rpf3HeadsetPolishMode.OFF, Rpf3HeadsetPolishMode.fromPref(""))
        assertEquals(Rpf3HeadsetPolishMode.OFF, Rpf3HeadsetPolishMode.fromPref("unknown"))
        assertEquals(Rpf3HeadsetPolishMode.OFF, Rpf3HeadsetPolishMode.fromPref("off"))
        assertEquals(Rpf3HeadsetPolishMode.SUBTLE, Rpf3HeadsetPolishMode.fromPref("subtle"))
        assertEquals(Rpf3HeadsetPolishMode.WARM, Rpf3HeadsetPolishMode.fromPref("warm"))
        assertEquals(Rpf3HeadsetPolishMode.WARM, Rpf3HeadsetPolishMode.fromPref("WARM"))
    }

    @Test
    fun strictEngineIsolationBitExactPassThrough() {
        val sampleRate = 32000
        val input = generateSinePcm(sampleRate, 2, 4000.0, 0.7, 4096)

        // Case 1: WARM mode selected, but active engine is NOT RPF3 (e.g. Gen2/RPF7 32 kHz stream)
        val nonRpf3Processor = createProcessor(
            sampleRate = sampleRate,
            channelCount = 2,
            polishMode = Rpf3HeadsetPolishMode.WARM,
            rpf3EngineActive = false,
            loudnessEnabled = false,
            carEqEnabled = false
        )
        assertTrue("Processor must stay active for live toggling", nonRpf3Processor.isActive)
        assertFalse(nonRpf3Processor.isRpf3PolishEffectivelyActive())
        val outNonRpf3 = processPcm(nonRpf3Processor, input)
        assertArrayEquals("Non-RPF3 stream must be bit-exact pass-through even with WARM selected", input, outNonRpf3)

        // Case 2: RPF3 engine active, but mode is OFF (default)
        val rpf3OffProcessor = createProcessor(
            sampleRate = sampleRate,
            channelCount = 2,
            polishMode = Rpf3HeadsetPolishMode.OFF,
            rpf3EngineActive = true,
            loudnessEnabled = false,
            carEqEnabled = false
        )
        assertTrue("Processor must stay active for live toggling", rpf3OffProcessor.isActive)
        assertFalse(rpf3OffProcessor.isRpf3PolishEffectivelyActive())
        val outRpf3Off = processPcm(rpf3OffProcessor, input)
        assertArrayEquals("RPF3 stream with OFF mode must be bit-exact pass-through", input, outRpf3Off)
    }

    @Test
    fun frequencyResponseAt32kHzStereoAndMono() {
        val sr = 32000
        for (ch in intArrayOf(2, 1)) {
            val subtle100 = measureGainDb(sr, ch, 100.0, Rpf3HeadsetPolishMode.SUBTLE)
            val subtle1k = measureGainDb(sr, ch, 1000.0, Rpf3HeadsetPolishMode.SUBTLE)
            val subtle4k = measureGainDb(sr, ch, 4000.0, Rpf3HeadsetPolishMode.SUBTLE)
            val subtle12k = measureGainDb(sr, ch, 12000.0, Rpf3HeadsetPolishMode.SUBTLE)

            val warm100 = measureGainDb(sr, ch, 100.0, Rpf3HeadsetPolishMode.WARM)
            val warm1k = measureGainDb(sr, ch, 1000.0, Rpf3HeadsetPolishMode.WARM)
            val warm4k = measureGainDb(sr, ch, 4000.0, Rpf3HeadsetPolishMode.WARM)
            val warm12k = measureGainDb(sr, ch, 12000.0, Rpf3HeadsetPolishMode.WARM)

            if (ch == 2) {
                println(
                    String.format(
                        Locale.US,
                        "RPF3_POLISH_METRICS_32K_STEREO | SUBTLE: 100Hz=%.2fdB 1kHz=%.2fdB 4kHz=%.2fdB 12kHz=%.2fdB | WARM: 100Hz=%.2fdB 1kHz=%.2fdB 4kHz=%.2fdB 12kHz=%.2fdB",
                        subtle100, subtle1k, subtle4k, subtle12k,
                        warm100, warm1k, warm4k, warm12k
                    )
                )
            }

            // 4 kHz upper-mid glare attenuation (expected ~ -2.8 to -3.2 dB SUBTLE, ~ -4.6 to -5.2 dB WARM)
            assertTrue("ch=$ch SUBTLE 4kHz ($subtle4k dB) should attenuate harsh upper-mids", subtle4k in -3.6..-2.3)
            assertTrue("ch=$ch WARM 4kHz ($warm4k dB) should attenuate more strongly", warm4k in -5.6..-4.1)
            assertTrue("ch=$ch WARM 4kHz ($warm4k) must be stronger than SUBTLE ($subtle4k)", warm4k < subtle4k - 1.0)

            // 11-13 kHz ADPCM hiss/grain attenuation (tested at 12 kHz)
            assertTrue("ch=$ch SUBTLE 12kHz ($subtle12k dB) should calm high-freq grain", subtle12k in -3.6..-2.0)
            assertTrue("ch=$ch WARM 12kHz ($warm12k dB) should calm high-freq grain stronger", warm12k in -5.8..-4.0)
            assertTrue("ch=$ch WARM 12kHz ($warm12k) must be stronger than SUBTLE ($subtle12k)", warm12k < subtle12k - 1.2)

            // 100 Hz gentle relative warmth over 1 kHz mid-band reference
            val subtleLowWarmth = subtle100 - subtle1k
            val warmLowWarmth = warm100 - warm1k
            assertTrue("ch=$ch SUBTLE 100Hz relative warmth ($subtleLowWarmth dB) should be positive", subtleLowWarmth in 0.25..1.4)
            assertTrue("ch=$ch WARM 100Hz relative warmth ($warmLowWarmth dB) should be warmer", warmLowWarmth in 0.6..2.4)
            assertTrue("ch=$ch WARM relative low warmth must exceed SUBTLE", warmLowWarmth > subtleLowWarmth + 0.25)
        }
    }

    @Test
    fun loudLowFrequencyInputNeverHardClipsOrWraps() {
        val sr = 32000
        // Test -1 dBFS (~0.891) and 0 dBFS (1.0) at 60 Hz & 100 Hz where Low-Shelf boost is highest
        val amplitudes = doubleArrayOf(10.0.pow(-1.0 / 20.0), 1.0)
        val freqs = doubleArrayOf(60.0, 100.0)
        for (mode in listOf(Rpf3HeadsetPolishMode.SUBTLE, Rpf3HeadsetPolishMode.WARM)) {
            for (amp in amplitudes) {
                for (freq in freqs) {
                    val processor = createProcessor(
                        sampleRate = sr,
                        channelCount = 2,
                        polishMode = mode,
                        rpf3EngineActive = true,
                        loudnessEnabled = false,
                        carEqEnabled = false
                    )
                    val input = generateSinePcm(sr, 2, freq, amp, sr / 2)
                    val output = processPcm(processor, input)
                    assertEquals(input.size, output.size)
                    var maxAbs = 0
                    for (s in output) {
                        val a = abs(s.toInt())
                        if (a > maxAbs) maxAbs = a
                    }
                    assertTrue("Output peak ($maxAbs) must stay safely below full-scale clip", maxAbs <= 32760)
                    // Ensure no sign-flip wrap-around discontinuities on smooth 60-100 Hz sine
                    val maxExpectedStep = (2.0 * PI * freq / sr * 32767.0 * 1.5).toInt().coerceAtLeast(1200)
                    for (frame in (sr / 10) until (sr / 2)) {
                        val prev = output[(frame - 1) * 2].toInt()
                        val curr = output[frame * 2].toInt()
                        val diff = abs(curr - prev)
                        assertTrue(
                            "Unexpected discontinuity ($diff > $maxExpectedStep) at frame=$frame mode=$mode freq=$freq amp=$amp",
                            diff <= maxExpectedStep
                        )
                    }
                }
            }
        }
    }

    @Test
    fun liveToggleOffToWarmToOffIsClickFreeAndReturnsToBitExactBypass() {
        val sr = 32000
        val chunkFrames = 256 // 8 ms chunks -> 4 chunks = 32 ms ramp
        val freqHz = 1000.0
        val amp = 0.6
        val maxNormalStep = (2.0 * PI * freqHz / sr * amp * 32767.0).toInt()

        val processor = createProcessor(
            sampleRate = sr,
            channelCount = 2,
            polishMode = Rpf3HeadsetPolishMode.OFF,
            rpf3EngineActive = true,
            loudnessEnabled = false,
            carEqEnabled = false
        )

        var frameCursor = 0
        val allOut = ArrayList<Short>()

        // Phase 1: 4 chunks OFF (bit-exact pass-through)
        for (c in 0 until 4) {
            val chunk = generateSinePcm(sr, 2, freqHz, amp, chunkFrames, startFrame = frameCursor)
            val out = processPcm(processor, chunk)
            assertArrayEquals("Initial OFF chunk must be bit-exact", chunk, out)
            for (s in out) allOut.add(s)
            frameCursor += chunkFrames
        }

        // Phase 2: Toggle live OFF -> WARM mid-stream (8 chunks = 64 ms)
        processor.setRpf3HeadsetPolishMode(Rpf3HeadsetPolishMode.WARM)
        for (c in 0 until 8) {
            val chunk = generateSinePcm(sr, 2, freqHz, amp, chunkFrames, startFrame = frameCursor)
            val out = processPcm(processor, chunk)
            for (s in out) allOut.add(s)
            frameCursor += chunkFrames
        }

        // Phase 3: Toggle live WARM -> SUBTLE -> OFF mid-stream
        processor.setRpf3HeadsetPolishMode(Rpf3HeadsetPolishMode.SUBTLE)
        for (c in 0 until 6) {
            val chunk = generateSinePcm(sr, 2, freqHz, amp, chunkFrames, startFrame = frameCursor)
            val out = processPcm(processor, chunk)
            for (s in out) allOut.add(s)
            frameCursor += chunkFrames
        }

        processor.setRpf3HeadsetPolishMode(Rpf3HeadsetPolishMode.OFF)
        for (c in 0 until 8) {
            val chunk = generateSinePcm(sr, 2, freqHz, amp, chunkFrames, startFrame = frameCursor)
            val out = processPcm(processor, chunk)
            // After 32 ms ramp completes (after first 5 chunks = 40 ms), output must be bit-exact bypass again
            if (c >= 5) {
                assertArrayEquals("Post-ramp OFF chunk $c must return to bit-exact bypass", chunk, out)
            }
            for (s in out) allOut.add(s)
            frameCursor += chunkFrames
        }

        // Verify zero sudden step pops across the entire continuous stream (left channel)
        val totalFrames = allOut.size / 2
        var worstDelta = 0
        for (f in 1 until totalFrames) {
            val delta = abs(allOut[f * 2].toInt() - allOut[(f - 1) * 2].toInt())
            if (delta > worstDelta) worstDelta = delta
        }
        assertTrue(
            "Live toggle worst sample step ($worstDelta) exceeded smooth bound (${maxNormalStep * 2})",
            worstDelta <= maxNormalStep * 2
        )
    }

    @Test
    fun stabilityAcrossStandardSampleRatesAndStackedDsp() {
        val rates = intArrayOf(32000, 44100, 48000)
        for (sr in rates) {
            for (ch in intArrayOf(1, 2)) {
                val processor = createProcessor(
                    sampleRate = sr,
                    channelCount = ch,
                    polishMode = Rpf3HeadsetPolishMode.WARM,
                    rpf3EngineActive = true,
                    loudnessEnabled = true,
                    carEqEnabled = true
                )
                val input = generateSinePcm(sr, ch, 4000.0, 0.9, sr / 4)
                val output = processPcm(processor, input)
                assertEquals(input.size, output.size)
                val rms = measureRms(output, output.size / 2, output.size)
                assertTrue("Output RMS ($rms) at sr=$sr ch=$ch must be finite and non-zero", rms.isFinite() && rms > 0.01)
                for (s in output) {
                    assertTrue("Stacked DSP sample must stay within valid 16-bit range", s in Short.MIN_VALUE..Short.MAX_VALUE)
                }
            }
        }
    }
}
