package com.sc.gtradio.media

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.preference.PreferenceManager
import com.sc.gtradio.media.core.RadioTelemetryBridge
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Optional headset de-harsh / tone-smoothing preset scoped strictly to Gen3.1 (RPF3) playback.
 */
enum class Rpf3HeadsetPolishMode(val prefValue: String) {
    OFF("off"),
    SUBTLE("subtle"),
    WARM("warm");

    companion object {
        const val PREF_KEY = "rpf3_headset_polish_mode"

        fun fromPref(value: String?): Rpf3HeadsetPolishMode = when (value?.lowercase(Locale.US)) {
            SUBTLE.prefValue -> SUBTLE
            WARM.prefValue -> WARM
            else -> OFF
        }
    }
}

/**
 * High-performance Media3 [AudioProcessor] for cross-series loudness normalization,
 * optional car stereo FM equalizer, and optional Gen3.1 (RPF3) headset audio polish.
 *
 * Designed with zero per-buffer allocations and direct 16-bit PCM processing.
 */
class RadioAudioProcessor(context: Context? = null) : BaseAudioProcessor() {

    private class PolishCoeffSet(
        var pkB0: Float = 1f, var pkB1: Float = 0f, var pkB2: Float = 0f, var pkA1: Float = 0f, var pkA2: Float = 0f,
        var hsB0: Float = 1f, var hsB1: Float = 0f, var hsB2: Float = 0f, var hsA1: Float = 0f, var hsA2: Float = 0f,
        var lsB0: Float = 1f, var lsB1: Float = 0f, var lsB2: Float = 0f, var lsA1: Float = 0f, var lsA2: Float = 0f,
        var makeupGain: Float = 1f
    )

    @Volatile
    var isLoudnessEnabled: Boolean = true

    @Volatile
    var isCarEqEnabled: Boolean = false

    @Volatile
    var rpf3HeadsetPolishMode: Rpf3HeadsetPolishMode = Rpf3HeadsetPolishMode.OFF
        private set

    @Volatile
    var isRpf3EngineActive: Boolean = false
        private set

    @Volatile
    private var pendingStateReset: Boolean = false

    private val prefs: SharedPreferences? = context?.let { PreferenceManager.getDefaultSharedPreferences(it) }

    // Loudness Normalization DSP state
    // Target RMS ~ -14 LUFS equivalent in normalized [-1.0, 1.0] float scale (~0.20)
    private val targetRms = 0.1995f
    private var smoothedRms = targetRms
    private var currentGain = 1.0f

    // Biquad EQ state (Direct Form I: 3 filters x 2 channels)
    // Filter 1: HPF ~90 Hz, Q=0.707
    private var hpfB0 = 1f; private var hpfB1 = 0f; private var hpfB2 = 0f
    private var hpfA1 = 0f; private var hpfA2 = 0f
    private var hpfX1L = 0f; private var hpfX2L = 0f; private var hpfY1L = 0f; private var hpfY2L = 0f
    private var hpfX1R = 0f; private var hpfX2R = 0f; private var hpfY1R = 0f; private var hpfY2R = 0f

    // Filter 2: Peaking EQ ~1800 Hz, Q=0.8, +2.5 dB
    private var peakB0 = 1f; private var peakB1 = 0f; private var peakB2 = 0f
    private var peakA1 = 0f; private var peakA2 = 0f
    private var peakX1L = 0f; private var peakX2L = 0f; private var peakY1L = 0f; private var peakY2L = 0f
    private var peakX1R = 0f; private var peakX2R = 0f; private var peakY1R = 0f; private var peakY2R = 0f

    // Filter 3: LPF ~11000 Hz, Q=0.707
    private var lpfB0 = 1f; private var lpfB1 = 0f; private var lpfB2 = 0f
    private var lpfA1 = 0f; private var lpfA2 = 0f
    private var lpfX1L = 0f; private var lpfX2L = 0f; private var lpfY1L = 0f; private var lpfY2L = 0f
    private var lpfX1R = 0f; private var lpfX2R = 0f; private var lpfY1R = 0f; private var lpfY2R = 0f

    // Gen3.1 (RPF3) Headset Polish DSP: RBJ stereo Direct Form II Transposed 3-stage biquad chain
    // Stage 1: Peaking EQ @ 4000 Hz, Q = 1.1
    // Stage 2: High-Shelf @ 9500 Hz, S = 0.707
    // Stage 3: Low-Shelf  @ 105 Hz,  S = 0.707
    private var polishSubtleCoeffs = PolishCoeffSet()
    private var polishWarmCoeffs = PolishCoeffSet()
    private val polishMorphStartBuf = PolishCoeffSet()
    private var polishMorphTarget: PolishCoeffSet? = null
    private var polishMorphT = 1f

    // Active running polish coefficients (updated smoothly on live SUBTLE <-> WARM switches)
    private var pPkB0 = 1f; private var pPkB1 = 0f; private var pPkB2 = 0f; private var pPkA1 = 0f; private var pPkA2 = 0f
    private var pHsB0 = 1f; private var pHsB1 = 0f; private var pHsB2 = 0f; private var pHsA1 = 0f; private var pHsA2 = 0f
    private var pLsB0 = 1f; private var pLsB1 = 0f; private var pLsB2 = 0f; private var pLsA1 = 0f; private var pLsA2 = 0f
    private var pMakeupGain = 1f

    // Direct Form II Transposed delay states (3 stages x 2 channels)
    private var pPkZ1L = 0f; private var pPkZ2L = 0f; private var pPkZ1R = 0f; private var pPkZ2R = 0f
    private var pHsZ1L = 0f; private var pHsZ2L = 0f; private var pHsZ1R = 0f; private var pHsZ2R = 0f
    private var pLsZ1L = 0f; private var pLsZ2L = 0f; private var pLsZ1R = 0f; private var pLsZ2R = 0f

    // Smooth 32 ms linear dry/wet ramp state
    private var polishWetMix = 0f
    private var polishRampStep = 1f / (44100f * 0.032f)
    private var polishActiveMode: Rpf3HeadsetPolishMode = Rpf3HeadsetPolishMode.OFF

    private var activeSampleRate = 44100

    // Pre-allocated zero-allocation FFT visualizer state (1024-sample mono ring -> 32 log bands)
    private val fftSize = 1024
    private val fftMask = fftSize - 1
    private val bandCount = RadioTelemetryBridge.SPECTRUM_BANDS
    private val vizRing = FloatArray(fftSize)
    private val hannWindow = FloatArray(fftSize)
    private val bitRev = IntArray(fftSize)
    private val twiddleCos = FloatArray(fftSize / 2)
    private val twiddleSin = FloatArray(fftSize / 2)
    private val fftRe = FloatArray(fftSize)
    private val fftIm = FloatArray(fftSize)
    private val bandBinStart = IntArray(bandCount)
    private val bandBinEnd = IntArray(bandCount)
    private val bandCenterBin = FloatArray(bandCount)
    private val smoothedBands = FloatArray(bandCount)
    private var vizRingPos = 0
    private var vizSamplesSinceEmit = 0
    private var vizHopSamples = 735
    private var vizSumSqL = 0f
    private var vizSumSqR = 0f
    private var vizPeakL = 0f
    private var vizPeakR = 0f
    private var vizMeterSamples = 0

    init {
        initFftTables()
        computeVisualizerBins(44100)
        prefs?.let { updateSettings(it) }
        computeFilterCoefficients(44100)
        syncPolishStateForNewStream()
    }

    private fun initFftTables() {
        val logN = 10 // log2(1024)
        for (i in 0 until fftSize) {
            hannWindow[i] = (0.5 * (1.0 - cos(2.0 * PI * i / (fftSize - 1)))).toFloat()
            var rev = 0
            var x = i
            for (b in 0 until logN) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = rev
        }
        for (k in 0 until fftSize / 2) {
            val angle = -2.0 * PI * k / fftSize
            twiddleCos[k] = cos(angle).toFloat()
            twiddleSin[k] = sin(angle).toFloat()
        }
    }

    private fun computeVisualizerBins(sampleRate: Int) {
        val fs = sampleRate.toDouble().coerceAtLeast(8000.0)
        vizHopSamples = (sampleRate / 60).coerceIn(256, 2048)
        val nyquist = fs * 0.5
        val fMin = 55.0
        val fMax = minOf(15000.0, nyquist * 0.92).coerceAtLeast(fMin * 2.0)
        val maxBin = (fftSize / 2) - 1
        val binHz = fs / fftSize.toDouble()
        for (b in 0 until bandCount) {
            val t0 = b.toDouble() / bandCount.toDouble()
            val t1 = (b + 1).toDouble() / bandCount.toDouble()
            val edge0 = fMin * (fMax / fMin).pow(t0)
            val edge1 = fMin * (fMax / fMin).pow(t1)
            val centerHz = sqrt(edge0 * edge1)
            val start = (edge0 / binHz).toInt().coerceIn(1, maxBin)
            val end = (edge1 / binHz).toInt().coerceIn(start, maxBin)
            bandBinStart[b] = start
            bandBinEnd[b] = end
            bandCenterBin[b] = (centerHz / binHz).toFloat().coerceIn(1f, maxBin.toFloat())
        }
    }

    private fun resetVisualizerState() {
        vizRing.fill(0f)
        smoothedBands.fill(0f)
        vizRingPos = 0
        vizSamplesSinceEmit = 0
        vizSumSqL = 0f
        vizSumSqR = 0f
        vizPeakL = 0f
        vizPeakR = 0f
        vizMeterSamples = 0
    }

    fun updateSettings(preferences: SharedPreferences) {
        val newLoudness = preferences.getBoolean("loudness_normalization_enabled", true)
        val newCarEq = preferences.getBoolean("car_stereo_eq_enabled", false)
        val newPolish = Rpf3HeadsetPolishMode.fromPref(
            preferences.getString(Rpf3HeadsetPolishMode.PREF_KEY, Rpf3HeadsetPolishMode.OFF.prefValue)
        )
        if (newLoudness != isLoudnessEnabled || newCarEq != isCarEqEnabled) {
            pendingStateReset = true
        }
        isLoudnessEnabled = newLoudness
        isCarEqEnabled = newCarEq
        rpf3HeadsetPolishMode = newPolish
    }

    fun setRpf3HeadsetPolishMode(mode: Rpf3HeadsetPolishMode) {
        rpf3HeadsetPolishMode = mode
    }

    fun setRpf3EngineActive(active: Boolean) {
        isRpf3EngineActive = active
    }

    fun isRpf3PolishEffectivelyActive(): Boolean {
        return isRpf3EngineActive && rpf3HeadsetPolishMode != Rpf3HeadsetPolishMode.OFF
    }

    override fun isActive(): Boolean {
        return outputAudioFormat != AudioProcessor.AudioFormat.NOT_SET
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        activeSampleRate = if (inputAudioFormat.sampleRate > 0) inputAudioFormat.sampleRate else 44100
        RadioTelemetryBridge.updateAudioFormat(inputAudioFormat.channelCount, activeSampleRate)
        computeFilterCoefficients(activeSampleRate)
        computeVisualizerBins(activeSampleRate)
        resetFilterState()
        syncPolishStateForNewStream()
        resetVisualizerState()
        return inputAudioFormat
    }

    private fun computeFilterCoefficients(sampleRate: Int) {
        val fs = sampleRate.toDouble().coerceAtLeast(8000.0)

        // 1. High-Pass Filter: 90 Hz, Q = 0.707
        val w0Hp = 2.0 * Math.PI * 90.0 / fs
        val cosW0Hp = cos(w0Hp)
        val sinW0Hp = sin(w0Hp)
        val alphaHp = sinW0Hp / (2.0 * 0.707)
        val a0Hp = 1.0 + alphaHp
        hpfB0 = (((1.0 + cosW0Hp) / 2.0) / a0Hp).toFloat()
        hpfB1 = ((-(1.0 + cosW0Hp)) / a0Hp).toFloat()
        hpfB2 = (((1.0 + cosW0Hp) / 2.0) / a0Hp).toFloat()
        hpfA1 = ((-2.0 * cosW0Hp) / a0Hp).toFloat()
        hpfA2 = ((1.0 - alphaHp) / a0Hp).toFloat()

        // 2. Peaking EQ: 1800 Hz, Q = 0.8, Gain = +2.5 dB
        val w0Peak = 2.0 * Math.PI * 1800.0 / fs
        val cosW0Peak = cos(w0Peak)
        val sinW0Peak = sin(w0Peak)
        val alphaPeak = sinW0Peak / (2.0 * 0.8)
        val aPeak = Math.pow(10.0, 2.5 / 40.0)
        val a0Peak = 1.0 + (alphaPeak / aPeak)
        peakB0 = ((1.0 + (alphaPeak * aPeak)) / a0Peak).toFloat()
        peakB1 = ((-2.0 * cosW0Peak) / a0Peak).toFloat()
        peakB2 = ((1.0 - (alphaPeak * aPeak)) / a0Peak).toFloat()
        peakA1 = ((-2.0 * cosW0Peak) / a0Peak).toFloat()
        peakA2 = ((1.0 - (alphaPeak / aPeak)) / a0Peak).toFloat()

        // 3. Low-Pass Filter: 11000 Hz, Q = 0.707 (FM roll-off)
        val fcLp = Math.min(11000.0, fs * 0.45)
        val w0Lp = 2.0 * Math.PI * fcLp / fs
        val cosW0Lp = cos(w0Lp)
        val sinW0Lp = sin(w0Lp)
        val alphaLp = sinW0Lp / (2.0 * 0.707)
        val a0Lp = 1.0 + alphaLp
        lpfB0 = (((1.0 - cosW0Lp) / 2.0) / a0Lp).toFloat()
        lpfB1 = ((1.0 - cosW0Lp) / a0Lp).toFloat()
        lpfB2 = (((1.0 - cosW0Lp) / 2.0) / a0Lp).toFloat()
        lpfA1 = ((-2.0 * cosW0Lp) / a0Lp).toFloat()
        lpfA2 = ((1.0 - alphaLp) / a0Lp).toFloat()

        // 4. Gen3.1 (RPF3) Headset Audio Polish biquad coefficient sets
        polishRampStep = (1.0 / (fs * 0.032).coerceAtLeast(1.0)).toFloat()
        polishSubtleCoeffs = buildPolishCoeffSet(
            fs = fs,
            peakFreqHz = 4000.0,
            peakQ = 1.1,
            peakGainDb = -2.0,
            highShelfFreqHz = 9500.0,
            highShelfS = 0.707,
            highShelfGainDb = -2.0,
            lowShelfFreqHz = 105.0,
            lowShelfS = 0.707,
            lowShelfGainDb = 1.2,
            makeupTrimDb = -0.8
        )
        polishWarmCoeffs = buildPolishCoeffSet(
            fs = fs,
            peakFreqHz = 4000.0,
            peakQ = 1.1,
            peakGainDb = -3.2,
            highShelfFreqHz = 9500.0,
            highShelfS = 0.707,
            highShelfGainDb = -3.5,
            lowShelfFreqHz = 105.0,
            lowShelfS = 0.707,
            lowShelfGainDb = 2.2,
            makeupTrimDb = -1.5
        )
    }

    private fun buildPolishCoeffSet(
        fs: Double,
        peakFreqHz: Double,
        peakQ: Double,
        peakGainDb: Double,
        highShelfFreqHz: Double,
        highShelfS: Double,
        highShelfGainDb: Double,
        lowShelfFreqHz: Double,
        lowShelfS: Double,
        lowShelfGainDb: Double,
        makeupTrimDb: Double
    ): PolishCoeffSet {
        val maxFc = fs * 0.45

        // Stage 1: RBJ Peaking EQ
        val pkFc = peakFreqHz.coerceIn(20.0, maxFc)
        val pkW0 = 2.0 * PI * pkFc / fs
        val pkCos = cos(pkW0)
        val pkSin = sin(pkW0)
        val pkAlpha = pkSin / (2.0 * peakQ)
        val pkA = 10.0.pow(peakGainDb / 40.0)
        val pkA0 = 1.0 + pkAlpha / pkA
        val pkB0 = ((1.0 + pkAlpha * pkA) / pkA0).toFloat()
        val pkB1 = ((-2.0 * pkCos) / pkA0).toFloat()
        val pkB2 = ((1.0 - pkAlpha * pkA) / pkA0).toFloat()
        val pkA1 = ((-2.0 * pkCos) / pkA0).toFloat()
        val pkA2 = ((1.0 - pkAlpha / pkA) / pkA0).toFloat()

        // Stage 2: RBJ High-Shelf EQ
        val hsFc = highShelfFreqHz.coerceIn(20.0, maxFc)
        val hsW0 = 2.0 * PI * hsFc / fs
        val hsCos = cos(hsW0)
        val hsSin = sin(hsW0)
        val hsA = 10.0.pow(highShelfGainDb / 40.0)
        val hsAlpha = (hsSin / 2.0) * sqrt(((hsA + 1.0 / hsA) * (1.0 / highShelfS - 1.0) + 2.0).coerceAtLeast(0.0))
        val hsBeta = 2.0 * sqrt(hsA) * hsAlpha
        val hsA0 = (hsA + 1.0) - (hsA - 1.0) * hsCos + hsBeta
        val hsB0 = ((hsA * ((hsA + 1.0) + (hsA - 1.0) * hsCos + hsBeta)) / hsA0).toFloat()
        val hsB1 = ((-2.0 * hsA * ((hsA - 1.0) + (hsA + 1.0) * hsCos)) / hsA0).toFloat()
        val hsB2 = ((hsA * ((hsA + 1.0) + (hsA - 1.0) * hsCos - hsBeta)) / hsA0).toFloat()
        val hsA1 = ((2.0 * ((hsA - 1.0) - (hsA + 1.0) * hsCos)) / hsA0).toFloat()
        val hsA2 = (((hsA + 1.0) - (hsA - 1.0) * hsCos - hsBeta) / hsA0).toFloat()

        // Stage 3: RBJ Low-Shelf EQ
        val lsFc = lowShelfFreqHz.coerceIn(20.0, maxFc)
        val lsW0 = 2.0 * PI * lsFc / fs
        val lsCos = cos(lsW0)
        val lsSin = sin(lsW0)
        val lsA = 10.0.pow(lowShelfGainDb / 40.0)
        val lsAlpha = (lsSin / 2.0) * sqrt(((lsA + 1.0 / lsA) * (1.0 / lowShelfS - 1.0) + 2.0).coerceAtLeast(0.0))
        val lsBeta = 2.0 * sqrt(lsA) * lsAlpha
        val lsA0 = (lsA + 1.0) + (lsA - 1.0) * lsCos + lsBeta
        val lsB0 = ((lsA * ((lsA + 1.0) - (lsA - 1.0) * lsCos + lsBeta)) / lsA0).toFloat()
        val lsB1 = ((2.0 * lsA * ((lsA - 1.0) - (lsA + 1.0) * lsCos)) / lsA0).toFloat()
        val lsB2 = ((lsA * ((lsA + 1.0) - (lsA - 1.0) * lsCos - lsBeta)) / lsA0).toFloat()
        val lsA1 = ((-2.0 * ((lsA - 1.0) + (lsA + 1.0) * lsCos)) / lsA0).toFloat()
        val lsA2 = (((lsA + 1.0) + (lsA - 1.0) * lsCos - lsBeta) / lsA0).toFloat()

        val makeupGain = 10.0.pow(makeupTrimDb / 20.0).toFloat()

        return PolishCoeffSet(
            pkB0 = pkB0, pkB1 = pkB1, pkB2 = pkB2, pkA1 = pkA1, pkA2 = pkA2,
            hsB0 = hsB0, hsB1 = hsB1, hsB2 = hsB2, hsA1 = hsA1, hsA2 = hsA2,
            lsB0 = lsB0, lsB1 = lsB1, lsB2 = lsB2, lsA1 = lsA1, lsA2 = lsA2,
            makeupGain = makeupGain
        )
    }

    private fun loadPolishCoeffsImmediate(coeffs: PolishCoeffSet) {
        pPkB0 = coeffs.pkB0; pPkB1 = coeffs.pkB1; pPkB2 = coeffs.pkB2; pPkA1 = coeffs.pkA1; pPkA2 = coeffs.pkA2
        pHsB0 = coeffs.hsB0; pHsB1 = coeffs.hsB1; pHsB2 = coeffs.hsB2; pHsA1 = coeffs.hsA1; pHsA2 = coeffs.hsA2
        pLsB0 = coeffs.lsB0; pLsB1 = coeffs.lsB1; pLsB2 = coeffs.lsB2; pLsA1 = coeffs.lsA1; pLsA2 = coeffs.lsA2
        pMakeupGain = coeffs.makeupGain
    }

    private fun snapshotActivePolishCoeffsInto(dst: PolishCoeffSet) {
        dst.pkB0 = pPkB0; dst.pkB1 = pPkB1; dst.pkB2 = pPkB2; dst.pkA1 = pPkA1; dst.pkA2 = pPkA2
        dst.hsB0 = pHsB0; dst.hsB1 = pHsB1; dst.hsB2 = pHsB2; dst.hsA1 = pHsA1; dst.hsA2 = pHsA2
        dst.lsB0 = pLsB0; dst.lsB1 = pLsB1; dst.lsB2 = pLsB2; dst.lsA1 = pLsA1; dst.lsA2 = pLsA2
        dst.makeupGain = pMakeupGain
    }

    private fun interpolatePolishCoeffs(start: PolishCoeffSet, target: PolishCoeffSet, t: Float) {
        pPkB0 = start.pkB0 + (target.pkB0 - start.pkB0) * t
        pPkB1 = start.pkB1 + (target.pkB1 - start.pkB1) * t
        pPkB2 = start.pkB2 + (target.pkB2 - start.pkB2) * t
        pPkA1 = start.pkA1 + (target.pkA1 - start.pkA1) * t
        pPkA2 = start.pkA2 + (target.pkA2 - start.pkA2) * t

        pHsB0 = start.hsB0 + (target.hsB0 - start.hsB0) * t
        pHsB1 = start.hsB1 + (target.hsB1 - start.hsB1) * t
        pHsB2 = start.hsB2 + (target.hsB2 - start.hsB2) * t
        pHsA1 = start.hsA1 + (target.hsA1 - start.hsA1) * t
        pHsA2 = start.hsA2 + (target.hsA2 - start.hsA2) * t

        pLsB0 = start.lsB0 + (target.lsB0 - start.lsB0) * t
        pLsB1 = start.lsB1 + (target.lsB1 - start.lsB1) * t
        pLsB2 = start.lsB2 + (target.lsB2 - start.lsB2) * t
        pLsA1 = start.lsA1 + (target.lsA1 - start.lsA1) * t
        pLsA2 = start.lsA2 + (target.lsA2 - start.lsA2) * t

        pMakeupGain = start.makeupGain + (target.makeupGain - start.makeupGain) * t
    }

    private fun resetPolishFilterDelays() {
        pPkZ1L = 0f; pPkZ2L = 0f; pPkZ1R = 0f; pPkZ2R = 0f
        pHsZ1L = 0f; pHsZ2L = 0f; pHsZ1R = 0f; pHsZ2R = 0f
        pLsZ1L = 0f; pLsZ2L = 0f; pLsZ1R = 0f; pLsZ2R = 0f
    }

    private fun syncPolishStateForNewStream() {
        resetPolishFilterDelays()
        polishMorphTarget = null
        polishMorphT = 1f
        val effective = if (isRpf3EngineActive) rpf3HeadsetPolishMode else Rpf3HeadsetPolishMode.OFF
        polishActiveMode = effective
        when (effective) {
            Rpf3HeadsetPolishMode.SUBTLE -> {
                loadPolishCoeffsImmediate(polishSubtleCoeffs)
                polishWetMix = 1f
            }
            Rpf3HeadsetPolishMode.WARM -> {
                loadPolishCoeffsImmediate(polishWarmCoeffs)
                polishWetMix = 1f
            }
            Rpf3HeadsetPolishMode.OFF -> {
                polishWetMix = 0f
            }
        }
    }

    private fun resetFilterState() {
        hpfX1L = 0f; hpfX2L = 0f; hpfY1L = 0f; hpfY2L = 0f
        hpfX1R = 0f; hpfX2R = 0f; hpfY1R = 0f; hpfY2R = 0f
        peakX1L = 0f; peakX2L = 0f; peakY1L = 0f; peakY2L = 0f
        peakX1R = 0f; peakX2R = 0f; peakY1R = 0f; peakY2R = 0f
        lpfX1L = 0f; lpfX2L = 0f; lpfY1L = 0f; lpfY2L = 0f
        lpfX1R = 0f; lpfX2R = 0f; lpfY1R = 0f; lpfY2R = 0f
        smoothedRms = targetRms
        currentGain = 1.0f
    }

    override fun onReset() {
        resetFilterState()
        syncPolishStateForNewStream()
        resetVisualizerState()
    }

    override fun onFlush() {
        // Preserved filter and AGC state across gapless chunk seams and MediaItem transitions.
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val outputBuffer = replaceOutputBuffer(remaining)

        if (pendingStateReset) {
            pendingStateReset = false
            resetFilterState()
        }

        val loudnessOn = isLoudnessEnabled
        val carEqOn = isCarEqEnabled
        val effectivePolishMode = if (isRpf3EngineActive) rpf3HeadsetPolishMode else Rpf3HeadsetPolishMode.OFF
        if (effectivePolishMode != Rpf3HeadsetPolishMode.OFF) {
            val targetCoeffs = if (effectivePolishMode == Rpf3HeadsetPolishMode.WARM) {
                polishWarmCoeffs
            } else {
                polishSubtleCoeffs
            }
            if (polishActiveMode == Rpf3HeadsetPolishMode.OFF) {
                resetPolishFilterDelays()
                loadPolishCoeffsImmediate(targetCoeffs)
                polishMorphTarget = null
                polishMorphT = 1f
                polishActiveMode = effectivePolishMode
            } else if (polishActiveMode != effectivePolishMode) {
                snapshotActivePolishCoeffsInto(polishMorphStartBuf)
                polishMorphTarget = targetCoeffs
                polishMorphT = 0f
                polishActiveMode = effectivePolishMode
            }
        }

        val targetPolishWetMix = if (effectivePolishMode != Rpf3HeadsetPolishMode.OFF) 1f else 0f
        val polishRunning = targetPolishWetMix > 0f || polishWetMix > 0f
        val vizActive = RadioTelemetryBridge.isVisualizerActive
        val channelCount = inputAudioFormat.channelCount

        // Fast path: bit-exact pass-through if all DSP features are disabled and polish ramp has settled
        if (!loudnessOn && !carEqOn && !polishRunning) {
            outputBuffer.put(inputBuffer)
            outputBuffer.flip()
            if (vizActive) {
                feedVisualizerFromOutputBuffer(outputBuffer, remaining, channelCount)
            }
            return
        }

        val samplePairs = remaining / (2 * channelCount)

        // Pass 1: Envelope calculation for loudness normalization
        if (loudnessOn) {
            val startPos = inputBuffer.position()
            var sumSq = 0.0
            var count = 0
            while (inputBuffer.hasRemaining()) {
                val s = inputBuffer.short
                val norm = s / 32768.0
                sumSq += norm * norm
                count++
            }
            inputBuffer.position(startPos)

            if (count > 0) {
                val blockRms = sqrt(sumSq / count).toFloat()
                if (blockRms > 0.003f) { // Above noise gate threshold (-50 dB)
                    val alpha = if (blockRms > smoothedRms) 0.08f else 0.008f
                    smoothedRms += alpha * (blockRms - smoothedRms)
                    val targetGain = (targetRms / (smoothedRms + 0.0001f)).coerceIn(0.25f, 2.82f)
                    currentGain += 0.03f * (targetGain - currentGain)
                }
            }
        } else {
            currentGain = 1.0f
        }

        val gain = currentGain
        val useLegacyLimiter = loudnessOn || carEqOn

        // Pass 2: Audio processing & soft-clip limiting
        if (channelCount == 2) {
            for (i in 0 until samplePairs) {
                var sL = inputBuffer.short / 32768.0f
                var sR = inputBuffer.short / 32768.0f

                if (polishRunning) {
                    if (polishWetMix < targetPolishWetMix) {
                        polishWetMix = (polishWetMix + polishRampStep).coerceAtMost(targetPolishWetMix)
                    } else if (polishWetMix > targetPolishWetMix) {
                        polishWetMix = (polishWetMix - polishRampStep).coerceAtLeast(targetPolishWetMix)
                    }
                    val morphTarget = polishMorphTarget
                    if (morphTarget != null && polishMorphT < 1f) {
                        polishMorphT = (polishMorphT + polishRampStep).coerceAtMost(1f)
                        interpolatePolishCoeffs(polishMorphStartBuf, morphTarget, polishMorphT)
                        if (polishMorphT >= 1f) {
                            polishMorphTarget = null
                        }
                    }

                    // Left channel DF2T cascade: Peaking 4 kHz -> High-Shelf 9.5 kHz -> Low-Shelf 105 Hz
                    val dryL = sL
                    val pkL = pPkB0 * dryL + pPkZ1L
                    pPkZ1L = pPkB1 * dryL - pPkA1 * pkL + pPkZ2L
                    pPkZ2L = pPkB2 * dryL - pPkA2 * pkL

                    val hsL = pHsB0 * pkL + pHsZ1L
                    pHsZ1L = pHsB1 * pkL - pHsA1 * hsL + pHsZ2L
                    pHsZ2L = pHsB2 * pkL - pHsA2 * hsL

                    val lsL = pLsB0 * hsL + pLsZ1L
                    pLsZ1L = pLsB1 * hsL - pLsA1 * lsL + pLsZ2L
                    pLsZ2L = pLsB2 * hsL - pLsA2 * lsL

                    val wetL = lsL * pMakeupGain
                    sL = dryL + polishWetMix * (wetL - dryL)

                    // Right channel DF2T cascade: Peaking 4 kHz -> High-Shelf 9.5 kHz -> Low-Shelf 105 Hz
                    val dryR = sR
                    val pkR = pPkB0 * dryR + pPkZ1R
                    pPkZ1R = pPkB1 * dryR - pPkA1 * pkR + pPkZ2R
                    pPkZ2R = pPkB2 * dryR - pPkA2 * pkR

                    val hsR = pHsB0 * pkR + pHsZ1R
                    pHsZ1R = pHsB1 * pkR - pHsA1 * hsR + pHsZ2R
                    pHsZ2R = pHsB2 * pkR - pHsA2 * hsR

                    val lsR = pLsB0 * hsR + pLsZ1R
                    pLsZ1R = pLsB1 * hsR - pLsA1 * lsR + pLsZ2R
                    pLsZ2R = pLsB2 * hsR - pLsA2 * lsR

                    val wetR = lsR * pMakeupGain
                    sR = dryR + polishWetMix * (wetR - dryR)
                }

                if (carEqOn) {
                    // Left channel cascade: HPF -> Peak -> LPF
                    val hpfOutL = hpfB0 * sL + hpfB1 * hpfX1L + hpfB2 * hpfX2L - hpfA1 * hpfY1L - hpfA2 * hpfY2L
                    hpfX2L = hpfX1L; hpfX1L = sL; hpfY2L = hpfY1L; hpfY1L = hpfOutL

                    val peakOutL = peakB0 * hpfOutL + peakB1 * peakX1L + peakB2 * peakX2L - peakA1 * peakY1L - peakA2 * peakY2L
                    peakX2L = peakX1L; peakX1L = hpfOutL; peakY2L = peakY1L; peakY1L = peakOutL

                    val lpfOutL = lpfB0 * peakOutL + lpfB1 * lpfX1L + lpfB2 * lpfX2L - lpfA1 * lpfY1L - lpfA2 * lpfY2L
                    lpfX2L = lpfX1L; lpfX1L = peakOutL; lpfY2L = peakY1L; lpfY1L = lpfOutL
                    sL = lpfOutL

                    // Right channel cascade: HPF -> Peak -> LPF
                    val hpfOutR = hpfB0 * sR + hpfB1 * hpfX1R + hpfB2 * hpfX2R - hpfA1 * hpfY1R - hpfA2 * hpfY2R
                    hpfX2R = hpfX1R; hpfX1R = sR; hpfY2R = hpfY1R; hpfY1R = hpfOutR

                    val peakOutR = peakB0 * hpfOutR + peakB1 * peakX1R + peakB2 * peakX2R - peakA1 * peakY1R - peakA2 * peakY2R
                    peakX2R = peakX1R; peakX1R = hpfOutR; peakY2R = peakY1R; peakY1R = peakOutR

                    val lpfOutR = lpfB0 * peakOutR + lpfB1 * lpfX1R + lpfB2 * lpfX2R - lpfA1 * lpfY1R - lpfA2 * lpfY2R
                    lpfX2R = lpfX1R; lpfX1R = peakOutR; lpfY2R = peakY1R; lpfY1R = lpfOutR
                    sR = lpfOutR
                }

                if (loudnessOn) {
                    sL *= gain
                    sR *= gain
                }

                // Soft-clip limiter: 0.95f knee when only RPF3 polish runs; legacy 0.8f knee when Car EQ / Loudness active
                val outL = if (useLegacyLimiter) softClip(sL) else softClipPolish(sL)
                val outR = if (useLegacyLimiter) softClip(sR) else softClipPolish(sR)

                if (vizActive) {
                    feedVisualizerStereo(outL, outR)
                }

                outputBuffer.putShort((outL * 32767.0f).toInt().coerceIn(-32768, 32767).toShort())
                outputBuffer.putShort((outR * 32767.0f).toInt().coerceIn(-32768, 32767).toShort())
            }
        } else {
            // Mono / multi-channel fallback
            while (inputBuffer.hasRemaining()) {
                var s = inputBuffer.short / 32768.0f

                if (polishRunning) {
                    if (polishWetMix < targetPolishWetMix) {
                        polishWetMix = (polishWetMix + polishRampStep).coerceAtMost(targetPolishWetMix)
                    } else if (polishWetMix > targetPolishWetMix) {
                        polishWetMix = (polishWetMix - polishRampStep).coerceAtLeast(targetPolishWetMix)
                    }
                    val morphTarget = polishMorphTarget
                    if (morphTarget != null && polishMorphT < 1f) {
                        polishMorphT = (polishMorphT + polishRampStep).coerceAtMost(1f)
                        interpolatePolishCoeffs(polishMorphStartBuf, morphTarget, polishMorphT)
                        if (polishMorphT >= 1f) {
                            polishMorphTarget = null
                        }
                    }

                    val dry = s
                    val pk = pPkB0 * dry + pPkZ1L
                    pPkZ1L = pPkB1 * dry - pPkA1 * pk + pPkZ2L
                    pPkZ2L = pPkB2 * dry - pPkA2 * pk

                    val hs = pHsB0 * pk + pHsZ1L
                    pHsZ1L = pHsB1 * pk - pHsA1 * hs + pHsZ2L
                    pHsZ2L = pHsB2 * pk - pHsA2 * hs

                    val ls = pLsB0 * hs + pLsZ1L
                    pLsZ1L = pLsB1 * hs - pLsA1 * ls + pLsZ2L
                    pLsZ2L = pLsB2 * hs - pLsA2 * ls

                    val wet = ls * pMakeupGain
                    s = dry + polishWetMix * (wet - dry)
                }

                if (carEqOn) {
                    val hpfOut = hpfB0 * s + hpfB1 * hpfX1L + hpfB2 * hpfX2L - hpfA1 * hpfY1L - hpfA2 * hpfY2L
                    hpfX2L = hpfX1L; hpfX1L = s; hpfY2L = hpfY1L; hpfY1L = hpfOut

                    val peakOut = peakB0 * hpfOut + peakB1 * peakX1L + peakB2 * peakX2L - peakA1 * peakY1L - peakA2 * peakY2L
                    peakX2L = peakX1L; peakX1L = hpfOut; peakY2L = peakY1L; peakY1L = peakOut

                    val lpfOut = lpfB0 * peakOut + lpfB1 * lpfX1L + lpfB2 * lpfX2L - lpfA1 * lpfY1L - lpfA2 * lpfY2L
                    lpfX2L = lpfX1L; lpfX1L = peakOut; lpfY2L = peakY1L; lpfY1L = lpfOut
                    s = lpfOut
                }
                if (loudnessOn) {
                    s *= gain
                }
                val outSample = if (useLegacyLimiter) softClip(s) else softClipPolish(s)
                if (vizActive) {
                    feedVisualizerStereo(outSample, outSample)
                }
                outputBuffer.putShort((outSample * 32767.0f).toInt().coerceIn(-32768, 32767).toShort())
            }
        }

        if (targetPolishWetMix == 0f && polishWetMix <= 0f) {
            polishWetMix = 0f
            polishActiveMode = Rpf3HeadsetPolishMode.OFF
            polishMorphTarget = null
            polishMorphT = 1f
            resetPolishFilterDelays()
        }

        outputBuffer.flip()
    }

    private fun feedVisualizerFromOutputBuffer(outputBuffer: ByteBuffer, totalBytes: Int, channelCount: Int) {
        if (channelCount == 2) {
            var offset = 0
            while (offset + 3 < totalBytes) {
                val sL = outputBuffer.getShort(offset) / 32768.0f
                val sR = outputBuffer.getShort(offset + 2) / 32768.0f
                feedVisualizerStereo(sL, sR)
                offset += 4
            }
        } else {
            val stride = (channelCount.coerceAtLeast(1)) * 2
            var offset = 0
            while (offset + 1 < totalBytes) {
                val s = outputBuffer.getShort(offset) / 32768.0f
                feedVisualizerStereo(s, s)
                offset += stride
            }
        }
    }

    private fun feedVisualizerStereo(sampleL: Float, sampleR: Float) {
        vizSumSqL += sampleL * sampleL
        vizSumSqR += sampleR * sampleR
        val absL = abs(sampleL)
        val absR = abs(sampleR)
        if (absL > vizPeakL) vizPeakL = absL
        if (absR > vizPeakR) vizPeakR = absR
        vizMeterSamples++

        vizRing[vizRingPos] = 0.5f * (sampleL + sampleR)
        vizRingPos = (vizRingPos + 1) and fftMask
        vizSamplesSinceEmit++

        if (vizSamplesSinceEmit >= vizHopSamples) {
            vizSamplesSinceEmit = 0
            emitVisualizerSnapshot()
        }
    }

    private fun emitVisualizerSnapshot() {
        val start = vizRingPos
        for (i in 0 until fftSize) {
            val idx = (start + i) and fftMask
            val dst = bitRev[i]
            fftRe[dst] = vizRing[idx] * hannWindow[i]
            fftIm[dst] = 0f
        }

        // In-place radix-2 Cooley-Tukey FFT
        var halfSize = 1
        var step = fftSize ushr 1
        while (halfSize < fftSize) {
            val fullSize = halfSize shl 1
            var blockStart = 0
            while (blockStart < fftSize) {
                var twIdx = 0
                for (k in 0 until halfSize) {
                    val evenIdx = blockStart + k
                    val oddIdx = evenIdx + halfSize
                    val c = twiddleCos[twIdx]
                    val s = twiddleSin[twIdx]
                    val oddRe = fftRe[oddIdx]
                    val oddIm = fftIm[oddIdx]
                    val tRe = oddRe * c - oddIm * s
                    val tIm = oddRe * s + oddIm * c
                    val eRe = fftRe[evenIdx]
                    val eIm = fftIm[evenIdx]
                    fftRe[oddIdx] = eRe - tRe
                    fftIm[oddIdx] = eIm - tIm
                    fftRe[evenIdx] = eRe + tRe
                    fftIm[evenIdx] = eIm + tIm
                    twIdx += step
                }
                blockStart += fullSize
            }
            halfSize = fullSize
            step = step ushr 1
        }

        val scaleNorm = 2.0f / fftSize.toFloat()
        val maxBin = (fftSize / 2) - 1
        for (b in 0 until bandCount) {
            val bStart = bandBinStart[b]
            val bEnd = bandBinEnd[b]
            val bandMag: Float
            if (bStart == bEnd) {
                // Smoothly interpolate fractional center bin so low-frequency bands stay distinct
                val center = bandCenterBin[b]
                val lo = center.toInt().coerceIn(1, maxBin)
                val hi = (lo + 1).coerceAtMost(maxBin)
                val frac = (center - lo).coerceIn(0f, 1f)
                val reLo = fftRe[lo] * scaleNorm
                val imLo = fftIm[lo] * scaleNorm
                val magLo = sqrt(reLo * reLo + imLo * imLo)
                val reHi = fftRe[hi] * scaleNorm
                val imHi = fftIm[hi] * scaleNorm
                val magHi = sqrt(reHi * reHi + imHi * imHi)
                bandMag = magLo + (magHi - magLo) * frac
            } else {
                var energySum = 0f
                var peakMag = 0f
                var count = 0
                for (bin in bStart..bEnd) {
                    val re = fftRe[bin] * scaleNorm
                    val im = fftIm[bin] * scaleNorm
                    val magSq = re * re + im * im
                    energySum += magSq
                    val mag = sqrt(magSq)
                    if (mag > peakMag) peakMag = mag
                    count++
                }
                val rmsMag = if (count > 0) sqrt(energySum / count.toFloat()) else 0f
                bandMag = 0.65f * rmsMag + 0.35f * peakMag
            }

            // Convert to dB with gentle perceptual high-frequency tilt (+0.42 dB/band)
            val rawDb = 20f * log10(bandMag + 1e-6f)
            val tiltedDb = rawDb + b * 0.42f
            val linear = ((tiltedDb + 54f) / 50f).coerceIn(0f, 1.50f)
            val norm = if (linear <= 0.80f) {
                linear
            } else {
                val excess = linear - 0.80f
                (0.80f + 0.20f * (excess / (excess + 0.20f))).coerceIn(0f, 1f)
            }
            smoothedBands[b] = smoothedBands[b] * 0.55f + norm * 0.45f
        }

        val count = vizMeterSamples.coerceAtLeast(1).toFloat()
        val rmsL = sqrt(vizSumSqL / count).coerceIn(0f, 1f)
        val rmsR = sqrt(vizSumSqR / count).coerceIn(0f, 1f)
        RadioTelemetryBridge.publishVisualizerFrame(
            bands = smoothedBands,
            rmsL = rmsL,
            rmsR = rmsR,
            peakL = vizPeakL.coerceIn(0f, 1f),
            peakR = vizPeakR.coerceIn(0f, 1f)
        )
        vizSumSqL = 0f
        vizSumSqR = 0f
        vizPeakL = 0f
        vizPeakR = 0f
        vizMeterSamples = 0
    }

    private fun softClip(sample: Float): Float {
        if (!sample.isFinite()) return 0f
        val absVal = abs(sample)
        return if (absVal <= 0.8f) {
            sample
        } else {
            val sign = if (sample > 0f) 1f else -1f
            val excess = absVal - 0.8f
            sign * (0.8f + (excess / (1.0f + excess * 2.0f))).coerceAtMost(0.999f)
        }
    }

    private fun softClipPolish(sample: Float): Float {
        if (!sample.isFinite()) return 0f
        val absVal = abs(sample)
        return if (absVal <= 0.95f) {
            sample
        } else {
            val sign = if (sample > 0f) 1f else -1f
            val excess = absVal - 0.95f
            sign * (0.95f + 0.049f * (excess / (excess + 0.049f))).coerceAtMost(0.999f)
        }
    }
}
