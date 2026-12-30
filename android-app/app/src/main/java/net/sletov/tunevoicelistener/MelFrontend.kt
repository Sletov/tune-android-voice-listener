package net.sletov.tunevoicelistener

import kotlin.math.*

/**
 * Log-mel feature extractor matching GigaAM preprocess.py (torchaudio MelSpectrogram + SpecScaler).
 * Input: mono float32 samples at 16kHz. Output: [nMels][T] (natural log).
 */
class MelFrontend(
    private val sampleRate: Int,
    val nMels: Int,
    val nFft: Int,
    private val winLength: Int,
    val hopLength: Int,
    private val center: Boolean,
    filterbank: Array<FloatArray> // [nMels][nFreqs]
) {
    private val fb: Array<FloatArray> = filterbank
    private val window: FloatArray = hannWindow(winLength)
    private val nFreqs: Int = nFft / 2 + 1

    // Precomputed DFT tables (cos/sin of 2*pi*k*t/nFft), flattened [nFreqs * nFft].
    // nFft=320 is NOT a power of two, so a radix-2 FFT is invalid here; a direct
    // DFT with these tables is exact for any nFft and cheap at ~100 frames/s.
    private val cosT: FloatArray
    private val sinT: FloatArray

    init {
        cosT = FloatArray(nFreqs * nFft)
        sinT = FloatArray(nFreqs * nFft)
        val step = 2.0 * Math.PI / nFft
        for (k in 0 until nFreqs) {
            val base = k * nFft
            for (t in 0 until nFft) {
                // keep the argument small for precision: (k*t) mod nFft
                val idx = (k * t) % nFft
                val ang = step * idx
                cosT[base + t] = cos(ang).toFloat()
                sinT[base + t] = sin(ang).toFloat()
            }
        }
    }

    constructor(cfg: org.json.JSONObject, filterbank: Array<FloatArray>) : this(
        sampleRate = cfg.getInt("sample_rate"),
        nMels = cfg.getInt("n_mels"),
        nFft = cfg.getInt("n_fft"),
        winLength = cfg.getInt("win_length"),
        hopLength = cfg.getInt("hop_length"),
        center = cfg.optBoolean("center", false),
        filterbank = filterbank,
    )

    fun extract(samples: FloatArray): Array<FloatArray> {
        if (samples.isEmpty()) return Array(nMels) { FloatArray(0) }
        val x = if (center) reflectPad(samples, nFft / 2) else samples
        if (x.size < winLength) return Array(nMels) { FloatArray(0) }
        val frames = 1 + (x.size - winLength) / hopLength
        if (frames <= 0) return Array(nMels) { FloatArray(0) }
        val out = Array(nMels) { FloatArray(frames) }
        val frame = FloatArray(nFft) // windowed frame, zero-padded to nFft
        val power = FloatArray(nFreqs)
        for (t in 0 until frames) {
            val start = t * hopLength
            java.util.Arrays.fill(frame, 0f)
            for (i in 0 until winLength) {
                frame[i] = x[start + i] * window[i]
            }
            // Power spectrum |X[k]|^2 via direct DFT (matches torchaudio power=2.0)
            for (k in 0 until nFreqs) {
                val base = k * nFft
                var sr = 0.0
                var si = 0.0
                for (i in 0 until nFft) {
                    val v = frame[i].toDouble()
                    sr += v * cosT[base + i]
                    si += v * sinT[base + i]
                }
                power[k] = (sr * sr + si * si).toFloat()
            }
            for (m in 0 until nMels) {
                var sum = 0f
                val row = fb[m]
                for (k in 0 until nFreqs) sum += row[k] * power[k]
                // SpecScaler: log(clamp(1e-9, 1e9))
                val v = max(1e-9f, min(1e9f, sum))
                out[m][t] = ln(v)
            }
        }
        return out
    }

    private fun reflectPad(x: FloatArray, pad: Int): FloatArray {
        if (pad <= 0) return x
        val out = FloatArray(x.size + pad * 2)
        // reflect
        for (i in 0 until pad) {
            val src = (pad - i).coerceIn(0, x.size - 1)
            out[i] = x[src]
        }
        System.arraycopy(x, 0, out, pad, x.size)
        for (i in 0 until pad) {
            val src = (x.size - 2 - i).coerceIn(0, x.size - 1)
            out[pad + x.size + i] = x[src]
        }
        return out
    }

    companion object {
        private fun hannWindow(n: Int): FloatArray {
            val w = FloatArray(n)
            if (n == 1) { w[0] = 1f; return w }
            for (i in 0 until n) {
                w[i] = (0.5 - 0.5 * cos(2.0 * Math.PI * i / n)).toFloat()
            }
            return w
        }
    }
}
