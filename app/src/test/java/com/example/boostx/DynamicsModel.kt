package com.example.boostx

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

const val SAMPLE_RATE = 48000

fun db(x: Double) = 20 * log10(maxOf(x, 1e-9))
fun linear(db: Double) = 10.0.pow(db / 20)
fun rms(x: DoubleArray) = sqrt(x.sumOf { it * it } / x.size)

/** The numbers DynamicsProcessing is given, in its own terms. */
class ModelBand(
    val cutoffHz: Float, val thresholdDb: Float, val ratio: Float, val kneeDb: Float,
    val attackMs: Float, val releaseMs: Float, val postGainDb: Float
)

class ModelChain(
    val blockSize: Int,
    val inputGainDb: Float,
    val eqCutoffs: List<Float>,
    val eqGainsDb: List<Float>,
    val bands: List<ModelBand>,
    val limiter: ModelBand
)

/**
 * One channel of Android's DynamicsProcessing, following DPFrequency.cpp in AOSP: half-overlapped
 * blocks with a square-root Hann window before and after, one gain per EQ band, RMS compressors
 * per band, then an RMS limiter. That limiter does not stop peaks, so whatever passes full scale
 * here is what a phone would clip.
 */
fun process(input: DoubleArray, chain: ModelChain): DoubleArray {
    val n = chain.blockSize
    val hop = n / 2
    val window = DoubleArray(n) { sqrt(0.5 - 0.5 * cos(2 * PI * (it + 0.5) / n)) }
    val windowRms = rms(window)
    fun bins(edges: List<Float>): List<IntRange> {
        var start = 0
        return edges.map { edge ->
            val stop = minOf((0.5 + edge * n / SAMPLE_RATE).toInt(), n / 2)
            (start..stop).also { start = stop + 1 }
        }
    }
    val gain = DoubleArray(n / 2 + 1) { 1.0 }
    bins(chain.eqCutoffs).forEachIndexed { i, range ->
        for (k in range) gain[k] = linear(chain.eqGainsDb[i].toDouble() + chain.inputGainDb)
    }
    val bandBins = bins(chain.bands.map { it.cutoffHz })
    val envelopes = DoubleArray(chain.bands.size + 1)
    fun follow(i: Int, level: Double, attackMs: Float, releaseMs: Float): Double {
        val time = (if (level > envelopes[i]) attackMs else releaseMs) / 1000.0
        val theta = exp(-hop / (time * SAMPLE_RATE))
        envelopes[i] = (1 - theta) * level + theta * envelopes[i]
        return db(envelopes[i])
    }

    val padded = DoubleArray(input.size + 2 * n)
    input.copyInto(padded, n)
    val output = DoubleArray(padded.size)
    val re = DoubleArray(n)
    val im = DoubleArray(n)
    fun level(range: IntRange) = sqrt(2 * range.sumOf { re[it] * re[it] + im[it] * im[it] }) / (n * windowRms)
    fun scale(range: IntRange, by: Double) = range.forEach { re[it] *= by; im[it] *= by }

    for (at in 0..padded.size - n step hop) {
        for (i in 0 until n) { re[i] = padded[at + i] * window[i]; im[i] = 0.0 }
        fft(re, im)
        for (k in 0..n / 2) scale(k..k, gain[k])
        chain.bands.forEachIndexed { i, band ->
            val env = follow(i, level(bandBins[i]), band.attackMs, band.releaseMs)
            val over = env - band.thresholdDb
            val half = band.kneeDb / 2.0
            val slope = 1.0 / band.ratio - 1
            val change = when {
                over > half -> slope * over
                over > -half -> slope * (over + half).pow(2) / (4 * half)
                else -> 0.0
            }
            scale(bandBins[i], linear(change + band.postGainDb))
        }
        val env = follow(chain.bands.size, level(0..n / 2), chain.limiter.attackMs, chain.limiter.releaseMs)
        val over = maxOf(env - chain.limiter.thresholdDb, 0.0)
        scale(0..n / 2, linear((1.0 / chain.limiter.ratio - 1) * over))

        for (k in 1 until n / 2) { re[n - k] = re[k]; im[n - k] = -im[k] }
        for (i in 0 until n) im[i] = -im[i]
        fft(re, im)
        for (i in 0 until n) output[at + i] += re[i] / n * window[i]
    }
    return output.copyOfRange(n, n + input.size)
}

private fun fft(re: DoubleArray, im: DoubleArray) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
        j = j or bit
        if (i < j) {
            re[i] = re[j].also { re[j] = re[i] }
            im[i] = im[j].also { im[j] = im[i] }
        }
    }
    var size = 2
    while (size <= n) {
        for (k in 0 until size / 2) {
            val wr = cos(-2 * PI * k / size)
            val wi = sin(-2 * PI * k / size)
            for (a in k until n step size) {
                val b = a + size / 2
                val tr = re[b] * wr - im[b] * wi
                val ti = re[b] * wi + im[b] * wr
                re[b] = re[a] - tr; im[b] = im[a] - ti
                re[a] += tr; im[a] += ti
            }
        }
        size *= 2
    }
}

/** How far the distortion from clipping sits below the signal, in dB. Infinite when nothing clips. */
fun distanceToClippingNoise(x: DoubleArray): Double {
    val clipped = DoubleArray(x.size) { x[it].coerceIn(-1.0, 1.0) }
    val error = rms(DoubleArray(x.size) { clipped[it] - x[it] })
    return if (error == 0.0) Double.POSITIVE_INFINITY else db(rms(clipped)) - db(error)
}

/**
 * Kick, bass, chords, voice and hats with peaks just below full scale. [drive] is how hard it was
 * mastered: 2.2 is a flattened, very loud release, 0.5 one that kept its dynamics.
 */
fun song(drive: Double, seconds: Int = 2): DoubleArray {
    val random = java.util.Random(7)
    val raw = DoubleArray(seconds * SAMPLE_RATE) {
        val t = it.toDouble() / SAMPLE_RATE
        val beat = t % 0.5
        val root = doubleArrayOf(55.0, 65.4, 49.0, 73.4)[(t / 2).toInt() % 4]
        val kick = 0.9 * sin(2 * PI * (48 * beat + 6 * (1 - exp(-35 * beat)))) * exp(-9 * beat)
        val bass = (1..4).sumOf { h -> 0.28 * sin(2 * PI * root * h * t) / h }
        val chord = listOf(4, 5, 6, 8).sumOf { q -> (1..5).sumOf { h -> 0.07 * sin(2 * PI * root * q * h * t + q) / h } }
        val voice = (2..14).sumOf { h -> 0.05 * sin(2 * PI * root * 4 * h * t / 2 + 0.3 * sin(2 * PI * 5 * t)) }
        val hat = 0.15 * random.nextGaussian() * exp(-60 * (t % 0.25))
        kick + bass + chord + voice + hat
    }
    val mastered = DoubleArray(raw.size) { tanh(drive * raw[it]) }
    val top = peak(mastered)
    return DoubleArray(raw.size) { 0.96 * mastered[it] / top }
}

fun peak(x: DoubleArray) = x.maxOf { abs(it) }
