package net.sletov.tunevoicelistener

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * R2-D2 style signal sounds shared by BOTH operating modes (processor and
 * microphone), so the same event always sounds the same wherever it is
 * played.
 *
 * Every code word gets its own deterministic sound, computed by an
 * algorithm (no per-word sound is hardcoded anywhere):
 *
 *  1. the word is normalized (trim + locale-independent lowercase — code
 *     word matching is case-insensitive too, so «Железяка» and «железяка»
 *     are the same word);
 *  2. its UTF-8 bytes are hashed with FNV-1a (64-bit) -> a 64-bit seed;
 *  3. a SplitMix64 PRNG seeded with it draws the blip sequence: exactly
 *     3 blips, per blip direction (mostly rising, ~70%), start/end
 *     frequency, duration (60-159 ms; the last blip is sometimes a longer
 *     220-339 ms "whine" — R2-D2's signature), vibrato depth (50-199 Hz)
 *     and rate (18-37 Hz);
 *  4. plus a fixed 150 ms silence gap between blips — blips never
 *     overlap, in any sound.
 *
 * The generic event signals are musical triads, also separated by 150 ms:
 * action start and dialogue finished are rising MAJOR triads (bright,
 * "all good"), the error is a descending MINOR triad (dark, "something
 * went wrong").
 *
 * The whole computation is pure integer/float arithmetic (no locale, no
 * platform randomness), so the same word always produces the same sound —
 * on any device, in either mode, at any time.
 *
 * When the spec is computed: the processor phone precomputes the specs of
 * all configured code words when it starts (TextRelay.warmupCodeWordSounds).
 * The microphone-mode device does not know the words in advance (they
 * arrive with POST /start?word=...), so it computes the spec of the received
 * word with the SAME algorithm — the result is identical to the processor
 * phone's.
 */
object R2d2Sounds {
    private const val TAG = "GigaAMR2d2"
    private const val RATE = 16000

    /**
     * Silence between blips of every sound (code-word and generic): blips
     * never overlap, each signal is followed by this fixed delay.
     */
    const val GAP_MS = 150

    /** One glide segment of an R2-D2 style signal: a pitch sweep with vibrato. */
    data class Blip(
        val startFreqHz: Int,
        val endFreqHz: Int,
        val durationMs: Int,
        /** Vibrato depth in Hz (how far the pitch wobbles around the sweep). */
        val vibratoDepthHz: Int,
        /** Vibrato rate in Hz (how fast the wobble oscillates). */
        val vibratoRateHz: Int
    )

    /** A deterministic R2-D2 blip sequence derived from a code word. */
    data class Spec(val blips: List<Blip>, val gapMs: Int)

    /**
     * Normalizes a code word the same way the code-word matching does:
     * trim + lowercase (locale-independent, so Turkish «I» is handled).
     */
    fun normalize(word: String): String = word.trim().lowercase()

    /**
     * Computes the blip spec for [word] with the deterministic algorithm
     * described in the class docs. Pure function: same word -> same spec.
     */
    fun spec(word: String): Spec {
        val seed = fnv1a64(normalize(word))
        val rng = SplitMix64(seed)
        // Always exactly 3 blips per code word (R2-D2-style reply).
        val count = 3
        val blips = ArrayList<Blip>(count)
        for (i in 0 until count) {
            val rising = rng.nextInt(0, 10) < 7
            val (s, e) = if (rising) {
                rng.nextInt(450, 950) to rng.nextInt(1300, 2700)
            } else {
                rng.nextInt(1300, 2500) to rng.nextInt(200, 650)
            }
            var ms = rng.nextInt(60, 160)
            if (i == count - 1 && rng.nextInt(0, 10) < 4) ms = rng.nextInt(220, 340)
            blips.add(
                Blip(
                    startFreqHz = s,
                    endFreqHz = e,
                    durationMs = ms,
                    vibratoDepthHz = rng.nextInt(50, 200),
                    vibratoRateHz = rng.nextInt(18, 38)
                )
            )
        }
        // Fixed 150 ms gap: blips never overlap, same for every word.
        return Spec(blips, gapMs = GAP_MS)
    }

    /** FNV-1a 64-bit hash of the UTF-8 bytes of [s] (as unsigned 64-bit). */
    private fun fnv1a64(s: String): ULong {
        var h = 0xCBF29CE484222325UL
        for (b in s.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xFF).toULong()
            h = h * 0x100000001B3UL
        }
        return h
    }

    /** SplitMix64 PRNG — fast, well-distributed, easy to reproduce exactly. */
    private class SplitMix64(private var state: ULong) {
        /** Uniform integer in [from, to) (to > from). */
        fun nextInt(from: Int, to: Int): Int {
            require(to > from) { "empty range" }
            val v = nextULong() shr 32  // shr on ULong is logical; use the high bits: best-mixed
            return from + (v % (to - from).toULong()).toInt()
        }

        private fun nextULong(): ULong {
            state += 0x9E3779B97F4A7C15UL
            var z = state
            z = (z xor (z shr 30)) * 0xBF58476D1CE4E5B9UL
            z = (z xor (z shr 27)) * 0x94D049BB133111EBUL
            return z xor (z shr 31)
        }
    }

    // ---- generic (word-independent) signal sequences ----
    //
    // Event signals are musical triads of steady tones (start == end
    // frequency, only a hint of vibrato keeps the robotic timbre), each
    // separated by GAP_MS (150 ms) so the intervals stay clean:
    //   major = root + major third + fifth  -> bright, "all good";
    //   minor = root + minor third + fifth  -> dark, "something is wrong".

    /**
     * Attention pair: two quick rising warbles ("boop-boop!") — the classic
     * dialogue-start signal, and the fallback for POST /start without a word.
     */
    val START: Spec = Spec(
        listOf(
            Blip(700, 2100, 90, vibratoDepthHz = 120, vibratoRateHz = 30),
            Blip(900, 2500, 120, vibratoDepthHz = 150, vibratoRateHz = 30)
        ),
        gapMs = GAP_MS
    )

    /**
     * Dialogue finished (POST /stop): three ascending MAJOR triad tones
     * (G4–B4–D5, G major) — a bright "all done" resolution. Higher and
     * slower than the action-start triad so the two never sound alike.
     */
    val DONE: Spec = Spec(
        listOf(
            Blip(392, 392, 140, vibratoDepthHz = 12, vibratoRateHz = 25),   // G4
            Blip(494, 494, 140, vibratoDepthHz = 12, vibratoRateHz = 25),   // B4
            Blip(587, 587, 200, vibratoDepthHz = 12, vibratoRateHz = 25)    // D5
        ),
        gapMs = GAP_MS
    )

    /**
     * Dialogue terminated due to an error (POST /error): three descending
     * MINOR triad tones (G4–E♭4–C4, C minor) — a dark "something went
     * wrong" fall.
     */
    val ERROR: Spec = Spec(
        listOf(
            Blip(392, 392, 140, vibratoDepthHz = 12, vibratoRateHz = 25),   // G4
            Blip(311, 311, 140, vibratoDepthHz = 12, vibratoRateHz = 25),   // E♭4
            Blip(262, 262, 220, vibratoDepthHz = 12, vibratoRateHz = 25)    // C4
        ),
        gapMs = GAP_MS
    )

    /**
     * Action start (server's POST /do before executing a skill): three
     * ascending MAJOR triad tones (C5–E5–G5, C major) — "task received,
     * getting to work". Quick and high-register, distinct from the slower,
     * lower done triad, the error fall and the code-word warbles.
     */
    val ACTION_START: Spec = Spec(
        listOf(
            Blip(523, 523, 110, vibratoDepthHz = 12, vibratoRateHz = 25),   // C5
            Blip(659, 659, 110, vibratoDepthHz = 12, vibratoRateHz = 25),   // E5
            Blip(784, 784, 110, vibratoDepthHz = 12, vibratoRateHz = 25)    // G5
        ),
        gapMs = GAP_MS
    )

    /**
     * Renders [spec] to 16 kHz mono s16le little-endian PCM: each blip is a
     * pitch sweep with vibrato and a touch of the second harmonic (robotic
     * R2-D2 timbre), with a fast fade in/out and silence gaps between blips.
     * Pure function — the same spec always renders the same bytes.
     */
    fun render(spec: Spec, volume: Double): ByteArray {
        val gapSamples = RATE * spec.gapMs / 1000
        val blipSamples = spec.blips.map { RATE * it.durationMs / 1000 }
        val totalSamples =
            blipSamples.sum() + gapSamples * (spec.blips.size - 1).coerceAtLeast(0)
        val buf = ByteArray(totalSamples * 2)
        val amp = 0.45 * volume.coerceIn(0.05, 1.0) * 32767
        var pos = 0
        for ((idx, blip) in spec.blips.withIndex()) {
            val samples = blipSamples[idx]
            val fade = (samples / 8).coerceAtLeast(1)
            var phase = 0.0 // accumulated phase -> smooth glide, no clicks
            for (i in 0 until samples) {
                val prog = i.toDouble() / samples
                val t = i.toDouble() / RATE
                val base = blip.startFreqHz + (blip.endFreqHz - blip.startFreqHz) * prog
                val f = base + blip.vibratoDepthHz * sin(2.0 * PI * blip.vibratoRateHz * t)
                phase += 2.0 * PI * f / RATE
                // fade in/out to avoid clicks
                val env = when {
                    i < fade -> i.toDouble() / fade
                    i > samples - fade -> (samples - i).toDouble() / fade
                    else -> 1.0
                }
                // fundamental + a touch of octave: robotic R2-D2 timbre
                val v = (sin(phase) + 0.3 * sin(2.0 * phase)) / 1.3 * env * amp
                val vi = v.toInt().coerceIn(-32768, 32767)
                buf[2 * (pos + i)] = (vi and 0xFF).toByte()
                buf[2 * (pos + i) + 1] = ((vi shr 8) and 0xFF).toByte()
            }
            pos += samples
            if (idx < spec.blips.size - 1) pos += gapSamples // gap stays silent (zeros)
        }
        return buf
    }

    /**
     * Plays [spec] best-effort on a daemon thread (never throws). When
     * [serializeWith] is given, the playback thread holds that lock for the
     * whole sound, so overlapping calls queue up instead of mixing.
     */
    fun play(spec: Spec, volume: Double, name: String, serializeWith: Any? = null) {
        thread(name = "r2d2-sound-$name", isDaemon = true) {
            val block = {
                var track: AudioTrack? = null
                try {
                    val buf = render(spec, volume)
                    val minBuf = AudioTrack.getMinBufferSize(
                        RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
                    )
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(RATE)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minBuf, buf.size))
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    track!!.write(buf, 0, buf.size)
                    track!!.play()
                    val totalMs = spec.blips.sumOf { it.durationMs.toLong() } +
                        spec.gapMs * (spec.blips.size - 1).coerceAtLeast(0)
                    Thread.sleep(totalMs + 150)
                } catch (e: Throwable) {
                    // sounds are best-effort
                    Log.w(TAG, "sound '$name' failed: ${e.message}")
                } finally {
                    try { track?.release() } catch (_: Throwable) {}
                }
            }
            if (serializeWith != null) synchronized(serializeWith) { block() } else block()
        }
    }

    /**
     * Plays the deterministic code-word sound of [word]: the spec is computed
     * with [spec] (same algorithm as the relay uses), so the same word always
     * sounds the same, in either mode, on any device.
     */
    fun playWord(word: String, volume: Double, name: String, serializeWith: Any? = null) {
        val s = spec(word)
        val desc = "code-word sound: '$word' -> ${s.blips.size} blips, gap ${s.gapMs}ms"
        Log.i(TAG, desc)
        // diag.log too: some devices (Flyme) filter logcat entirely
        DiagLog.vlog(desc)
        play(s, volume, "codeword-$name", serializeWith)
    }
}
