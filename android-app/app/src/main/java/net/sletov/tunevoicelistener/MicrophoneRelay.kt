package net.sletov.tunevoicelistener

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Microphone mode: the phone's own microphone is captured and streamed raw —
 * the model is NOT used — to every TCP receiver that connects to [audioPort]
 * (typically another phone running the app in processor mode), while a small
 * HTTP API on [httpPort] accepts control requests:
 *
 *  - POST /start → play the "dialogue started" sound; with an optional
 *    URL-encoded `?word=<code word>` query parameter, play that word's
 *    deterministic R2-D2 sound instead (same algorithm as processor mode
 *    uses — [R2d2Sounds] — so the same word sounds the same in both modes)
 *  - POST /stop  → play the "dialogue finished" sound
 *  - POST /error → play the "error" sound
 *  - POST /do    → play the "action start" sound (the processor-mode phone
 *    forwards the relay server's POST /do here when this device feeds the
 *    dialogue: the server is about to execute a mapped skill)
 *  - POST /circle?event=show|hide|word → ambient-display circle event for a
 *    dialogue this device's microphone feeds (the processor-mode phone
 *    forwards it): show/hide the white ring, word pulses it
 *
 * Audio format pushed to receivers: 16 kHz, 16-bit signed, mono little-endian
 * PCM — exactly the format a processor-mode TCP source feeds, so a receiver
 * can point its configured source at this stream as-is.
 *
 * The recorded samples are multiplied by a software capture gain
 * ([Prefs] `mic_gain`, Settings → "Microphone capture gain") before being
 * broadcast, to raise the effective sensitivity of a quiet mic path.
 */
class MicrophoneRelay(
    private val audioPort: Int,
    private val httpPort: Int,
    volumeLevel: Double,
    micGain: Double,
    private val onLog: (String) -> Unit,
    private val onCaptureFailed: () -> Unit,
    /** Ambient display: a dialogue-circle event (show / hide / word) arrived
     * for a dialogue this device's microphone feeds (forwarded by the
     * processor-mode phone via POST /circle). */
    private val onCircle: (String) -> Unit = {}
) {
    @Volatile
    var running = false
        private set

    /** Playback volume for the generated sounds (0.05..1.0), changeable live. */
    @Volatile
    private var volumeLevel: Double = volumeLevel.coerceIn(0.05, 1.0)

    fun setVolumeLevel(level: Double) {
        volumeLevel = level.coerceIn(0.05, 1.0)
    }

    /** Capture gain (0.5..4.0) applied to the recorded samples, changeable
     * live: the capture loop reads it on every chunk, no restart needed. */
    @Volatile
    private var micGain: Double = micGain.coerceIn(Prefs.MIN_MIC_GAIN, Prefs.MAX_MIC_GAIN)

    fun setMicGain(gain: Double) {
        micGain = gain.coerceIn(Prefs.MIN_MIC_GAIN, Prefs.MAX_MIC_GAIN)
    }

    /** The ports this engine was created with (for change detection). */
    fun ports(): Pair<Int, Int> = audioPort to httpPort

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var audioServer: ServerSocket? = null
    private var httpServer: ServerSocket? = null

    private data class Receiver(val socket: Socket, val out: PrintStream)
    private val receivers = mutableListOf<Receiver>()
    private val receiverLock = Any()

    private val toneLock = Any()

    fun start() {
        if (running) return
        running = true
        launchServers()
        launchCapture()
        onLog("microphone mode: started (audio stream :$audioPort, HTTP API :$httpPort)")
    }

    fun stop() {
        if (!running) return
        running = false
        // Closing the listening sockets unblocks accept() in the server loops.
        try { audioServer?.close() } catch (_: Throwable) {}
        try { httpServer?.close() } catch (_: Throwable) {}
        audioServer = null
        httpServer = null
        scope.coroutineContext[Job]?.cancelChildren()
        synchronized(receiverLock) {
            for (r in receivers) {
                try { r.socket.close() } catch (_: Throwable) {}
            }
            receivers.clear()
        }
        onLog("microphone mode: stopped")
    }

    private fun launchServers() {
        scope.launch {
            try {
                ServerSocket(audioPort).use { server ->
                    audioServer = server
                    onLog("microphone mode: audio stream server on :$audioPort")
                    while (isActive) {
                        val sock = server.accept()
                        launch { handleReceiver(sock) }
                    }
                }
            } catch (t: Throwable) {
                // Socket closed on stop() is expected; a bind failure is not.
                if (running) onLog("microphone mode: audio stream server failed on :$audioPort — ${t.message}")
            }
        }
        scope.launch {
            try {
                ServerSocket(httpPort).use { server ->
                    httpServer = server
                    onLog("microphone mode: HTTP API server on :$httpPort")
                    while (isActive) {
                        val sock = server.accept()
                        launch { handleHttp(sock) }
                    }
                }
            } catch (t: Throwable) {
                if (running) onLog("microphone mode: HTTP API server failed on :$httpPort — ${t.message}")
            }
        }
    }

    /** Streams the phone microphone to all connected receivers. */
    private fun launchCapture() {
        scope.launch {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) {
                onLog("microphone mode: mic unavailable (invalid buffer size $minBuf)")
                running = false
                onCaptureFailed()
                return@launch
            }
            // Source preference order, same as the processor-mode mic
            // (RecognitionService.createMicRecord): VOICE_RECOGNITION first
            // (platform processing tuned for recognition), falling back to
            // plain MIC. A constructor failure or a non-initialized state
            // falls through to the next source.
            var opened: AudioRecord? = null
            var sourceName = ""
            for ((src, name) in listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )) {
                val ar = try {
                    AudioRecord(
                        src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, rate)
                    )
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (ar.state == AudioRecord.STATE_INITIALIZED) {
                    opened = ar; sourceName = name; break
                }
                try { ar.release() } catch (_: Throwable) {}
            }
            val record = opened
            if (record == null) {
                onLog("microphone mode: microphone capture failed to initialize")
                running = false
                onCaptureFailed()
                return@launch
            }
            try {
                record.startRecording()
            } catch (t: Throwable) {
                onLog("microphone mode: mic capture failed: ${t.message}")
                try { record.release() } catch (_: Throwable) {}
                running = false
                onCaptureFailed()
                return@launch
            }
            onLog("microphone mode: capturing microphone (source=$sourceName, gain=$micGain)")
            val buf = ShortArray(1600)
            // Level stats for the periodic diag line — post-gain, i.e. the
            // level that is actually streamed / recognized. DiagLog.log is a
            // no-op while debug logging is off.
            var diagAtMs = System.currentTimeMillis()
            var rmsAcc = 0.0
            var peak = 0
            var samples = 0L
            try {
                while (isActive) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val gain = micGain
                    if (gain != 1.0) {
                        // Software capture gain: the platform exposes no
                        // hardware mic gain to apps, so a quiet mic path is
                        // boosted here — round (not truncate) and clamp to
                        // the s16 range.
                        for (i in 0 until n) {
                            buf[i] = (buf[i] * gain).roundToInt().coerceIn(-32768, 32767).toShort()
                        }
                    }
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        val a = if (v < 0) -v else v
                        if (a > peak) peak = a
                        rmsAcc += v.toDouble() * v
                    }
                    samples += n
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - diagAtMs >= 5000) {
                        val rms = if (samples > 0) sqrt(rmsAcc / samples) else 0.0
                        DiagLog.log("mic capture: source=$sourceName gain=$gain rms=${rms.toInt()} peak=$peak")
                        diagAtMs = nowMs; rmsAcc = 0.0; peak = 0; samples = 0
                    }
                    val bytes = shortArrayToBytes(buf, n)
                    broadcast(bytes)
                }
            } catch (_: Throwable) {
            } finally {
                try { record.stop() } catch (_: Throwable) {}
                try { record.release() } catch (_: Throwable) {}
                onLog("microphone mode: microphone capture stopped")
            }
        }
    }

    private fun handleReceiver(sock: Socket) {
        val receiver: Receiver = try {
            val out = PrintStream(sock.getOutputStream(), true)
            Receiver(sock, out).also {
                synchronized(receiverLock) { receivers.add(it) }
            }
        } catch (_: Throwable) {
            try { sock.close() } catch (_: Throwable) {}
            return
        }
        onLog("microphone mode: receiver connected (${receiver.socket.inetAddress?.hostAddress ?: "?"})")
        try {
            // Receivers send nothing; drain their input so a clean close ends
            // the loop. stop() closes the socket, which unblocks this read.
            val input = receiver.socket.getInputStream()
            val sink = ByteArray(1024)
            while (true) {
                if (input.read(sink) < 0) break
            }
        } catch (_: Throwable) {
        } finally {
            synchronized(receiverLock) { receivers.remove(receiver) }
            try { receiver.socket.close() } catch (_: Throwable) {}
            onLog("microphone mode: receiver disconnected")
        }
    }

    private fun broadcast(bytes: ByteArray) {
        val snapshot = synchronized(receiverLock) { receivers.toList() }
        for (r in snapshot) {
            try {
                r.out.write(bytes)
                r.out.flush()
            } catch (_: Throwable) {
                synchronized(receiverLock) { receivers.remove(r) }
                try { r.socket.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun handleHttp(sock: Socket) {
        try {
            sock.use { s ->
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val requestLine = reader.readLine() ?: return@use
                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0).orEmpty()
                val target = parts.getOrNull(1).orEmpty()
                val path = target.substringBefore('?')
                val params = parseQuery(target.substringAfter('?', ""))
                var contentLength = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.length >= 15 && line.substring(0, 15).equals("content-length:", ignoreCase = true)) {
                        contentLength = line.substring(15).trim().toIntOrNull() ?: 0
                    }
                }
                // Drain a small request body so keep-alive peers stay consistent.
                var remaining = contentLength
                while (remaining > 0) {
                    val c = reader.read()
                    if (c < 0) break
                    remaining--
                }
                val body = when {
                    method == "POST" && path == "/start" -> {
                        val word = params["word"]
                        onLog("microphone mode: playing start sound${if (!word.isNullOrBlank()) " for code word '$word'" else ""}")
                        if (!word.isNullOrBlank()) {
                            // the processor-mode phone forwarded the detected
                            // code word: play its deterministic R2-D2 sound
                            // (same algorithm as processor mode uses — R2d2Sounds)
                            R2d2Sounds.playWord(word, volumeLevel, "start", toneLock)
                            "code-word start sound played (word '$word')"
                        } else {
                            R2d2Sounds.play(R2d2Sounds.START, volumeLevel, "start", toneLock)
                            "dialogue start sound played"
                        }
                    }
                    method == "POST" && path == "/stop" -> {
                        onLog("microphone mode: playing dialogue-finished sound")
                        R2d2Sounds.play(R2d2Sounds.DONE, volumeLevel, "stop", toneLock)
                        "dialogue end sound played"
                    }
                    method == "POST" && path == "/error" -> {
                        onLog("microphone mode: playing error sound")
                        R2d2Sounds.play(R2d2Sounds.ERROR, volumeLevel, "error", toneLock)
                        "error sound played"
                    }
                    method == "POST" && path == "/do" -> {
                        onLog("microphone mode: playing action-start sound")
                        R2d2Sounds.play(R2d2Sounds.ACTION_START, volumeLevel, "do", toneLock)
                        "action start sound played"
                    }
                    method == "POST" && path == "/circle" -> {
                        val ev = params["event"].orEmpty()
                        if (ev == "show" || ev == "hide" || ev == "word") {
                            // word events are high-frequency: diag.log only,
                            // never the UI status line
                            DiagLog.vlog("microphone mode: circle event '$ev'")
                            onCircle(ev)
                            "circle event '$ev' applied"
                        } else {
                            null
                        }
                    }
                    else -> null
                }
                val status = if (body != null) "200 OK" else "404 Not Found"
                val message = body ?: "unknown endpoint"
                val payload = """{"status":"$status","message":"$message"}"""
                val header = "HTTP/1.1 $status\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${payload.toByteArray(Charsets.UTF_8).size}\r\n" +
                    "Connection: close\r\n\r\n"
                val out = s.getOutputStream()
                out.write(header.toByteArray(Charsets.UTF_8))
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: Throwable) {
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Parses a URL query string ("a=1&b=2") into a map of URL-decoded
     * keys/values; malformed pairs are skipped.
     */
    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            try {
                out[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            } catch (_: Throwable) {
                // undecodable pair: skip it
            }
        }
        return out
    }

    private fun shortArrayToBytes(buf: ShortArray, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = buf[i].toInt() and 0xFFFF
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }
}
