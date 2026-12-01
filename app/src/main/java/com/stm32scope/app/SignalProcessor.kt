package com.stm32scope.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

enum class TriggerMode { AUTO, NORMAL, SINGLE }
enum class TriggerEdge { RISING, FALLING }
enum class DemoWaveform { SINE, SQUARE, TRIANGLE, AM_MOD }

data class Measurements(
    val vpp: Float,
    val vmax: Float,
    val vmin: Float,
    val vavg: Float,
    val vrms: Float,
    val freqHz: Float,
    val triggered: Boolean
)

data class TriggerResult(
    val triggerIndex: Int,
    val triggered: Boolean
)

object SignalProcessor {

    /**
     * Finds the first clean trigger crossing near the left-center of the buffer
     * using hysteresis to eliminate false triggers from ADC noise.
     */
    fun findTrigger(
        samples: FloatArray,
        level: Float,
        edge: TriggerEdge,
        hysteresis: Float = 0.04f
    ): TriggerResult {
        val n = samples.size
        if (n < 16) return TriggerResult(0, false)

        val searchStart = (n / 8).coerceAtLeast(2)
        val searchEnd = (n * 3 / 4).coerceAtMost(n - 2)
        var armed = false

        for (i in searchStart until searchEnd) {
            val s = samples[i]
            if (edge == TriggerEdge.RISING) {
                if (s < level - hysteresis) armed = true
                if (armed && s >= level && samples[i - 1] < level) {
                    return TriggerResult(i, true)
                }
            } else {
                if (s > level + hysteresis) armed = true
                if (armed && s <= level && samples[i - 1] > level) {
                    return TriggerResult(i, true)
                }
            }
        }
        return TriggerResult(0, false)
    }

    /**
     * Computes Vpp, Vmax, Vmin, Vavg, Vrms, and interpolated frequency.
     */
    fun measure(samples: FloatArray, sampleRateHz: Int, triggered: Boolean): Measurements {
        val n = samples.size
        if (n == 0) {
            return Measurements(0f, 0f, 0f, 0f, 0f, 0f, false)
        }

        var vmin = Float.MAX_VALUE
        var vmax = -Float.MAX_VALUE
        var sum = 0.0
        var sumSq = 0.0

        for (s in samples) {
            if (s < vmin) vmin = s
            if (s > vmax) vmax = s
            sum += s
            sumSq += s * s
        }

        val vavg = (sum / n).toFloat()
        val vrms = sqrt(sumSq / n).toFloat()
        val vpp = vmax - vmin

        // Frequency estimation via interpolated rising crossings through midpoint
        var freqHz = 0f
        if (vpp > 0.05f && sampleRateHz > 0) {
            val mid = (vmax + vmin) * 0.5f
            val hyst = vpp * 0.12f
            var armed = false
            var firstCross = -1.0
            var lastCross = -1.0
            var crossings = 0

            for (i in 1 until n) {
                val prev = samples[i - 1]
                val curr = samples[i]
                if (curr < mid - hyst) armed = true
                if (armed && prev < mid && curr >= mid) {
                    val frac = if (curr != prev) (mid - prev) / (curr - prev) else 0f
                    val exactPos = (i - 1) + frac.toDouble()
                    if (firstCross < 0) firstCross = exactPos
                    lastCross = exactPos
                    crossings++
                    armed = false
                }
            }
            if (crossings >= 2 && lastCross > firstCross) {
                val avgPeriodSamples = (lastCross - firstCross) / (crossings - 1)
                if (avgPeriodSamples > 0.0) {
                    freqHz = (sampleRateHz / avgPeriodSamples).toFloat()
                }
            }
        }

        return Measurements(vpp, vmax, vmin, vavg, vrms, freqHz, triggered)
    }

    /**
     * Radix-2 Cooley-Tukey FFT with Hann window and DC removal.
     * Returns array of normalized magnitudes in dB (-80 dB .. 0 dB) for bins 0..N/2-1.
     */
    fun computeFftDb(samples: FloatArray): FloatArray {
        var n = 1
        while (n * 2 <= samples.size && n < 1024) {
            n *= 2
        }
        if (n < 32) return FloatArray(0)

        var mean = 0.0
        for (i in 0 until n) mean += samples[i]
        mean /= n

        val re = DoubleArray(n)
        val im = DoubleArray(n)
        for (i in 0 until n) {
            val window = 0.5 * (1.0 - cos(2.0 * PI * i / (n - 1)))
            re[i] = (samples[i] - mean) * window
        }

        // Bit-reversal permutation
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }

        // Butterfly stages
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenRe = cos(ang)
            val wlenIm = sin(ang)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until len / 2) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + len / 2] * wRe - im[i + k + len / 2] * wIm
                    val vIm = re[i + k + len / 2] * wIm + im[i + k + len / 2] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + len / 2] = uRe - vRe
                    im[i + k + len / 2] = uIm - vIm
                    val nextWRe = wRe * wlenRe - wIm * wlenIm
                    wIm = wRe * wlenIm + wIm * wlenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }

        val half = n / 2
        val db = FloatArray(half)
        val norm = n / 2.0
        for (i in 0 until half) {
            val mag = hypot(re[i], im[i]) / norm
            val valDb = if (mag > 1e-6) (20.0 * ln(mag) / ln(10.0)).toFloat() else -80f
            db[i] = valDb.coerceIn(-80f, 10f)
        }
        return db
    }

    /**
     * Built-in waveform generator for testing UI, triggers, and FFT without hardware attached.
     */
    fun generateDemoFrame(
        waveform: DemoWaveform,
        phaseRad: Double,
        sampleCount: Int = 1024,
        sampleRateHz: Int = 200_000
    ): ScopeFrame {
        val ch1 = FloatArray(sampleCount)
        val ch2 = FloatArray(sampleCount)
        val freq = 2_500.0
        val dcOffset = 1.65
        val amp = 1.15

        for (i in 0 until sampleCount) {
            val t = i.toDouble() / sampleRateHz
            val theta = 2.0 * PI * freq * t + phaseRad
            val noise = ((Math.random() - 0.5) * 0.03)
            val v1 = when (waveform) {
                DemoWaveform.SINE -> dcOffset + amp * sin(theta)
                DemoWaveform.SQUARE -> dcOffset + if (sin(theta) >= 0) amp else -amp
                DemoWaveform.TRIANGLE -> {
                    val p = ((theta / (2.0 * PI)) % 1.0 + 1.0) % 1.0
                    dcOffset + amp * (if (p < 0.5) 4.0 * p - 1.0 else 3.0 - 4.0 * p)
                }
                DemoWaveform.AM_MOD -> {
                    val carrier = sin(2.0 * PI * 25_000.0 * t + phaseRad)
                    val mod = 0.5 + 0.5 * sin(2.0 * PI * 1_500.0 * t)
                    dcOffset + amp * mod * carrier
                }
            }
            ch1[i] = (v1 + noise).toFloat().coerceIn(0f, 3.3f)
            ch2[i] = (dcOffset + 0.65 * cos(theta) + noise).toFloat().coerceIn(0f, 3.3f)
        }
        return ScopeFrame(ch1, ch2, sampleRateHz)
    }

    fun formatFreq(hz: Float): String {
        return when {
            hz <= 0.1f -> "--"
            hz >= 1_000_000f -> String.format("%.3f MHz", hz / 1_000_000f)
            hz >= 1_000f -> String.format("%.2f kHz", hz / 1_000f)
            else -> String.format("%.1f Hz", hz)
        }
    }

    fun formatSampleRate(hz: Int): String {
        return when {
            hz >= 1_000_000 -> String.format("%.2f MSPS", hz / 1_000_000f)
            hz >= 1_000 -> String.format("%.0f kSPS", hz / 1_000f)
            else -> "$hz SPS"
        }
    }
}
