package net.sletov.gigaamvoicerelay

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.sin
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

/**
 * Listening mode: the phone's own microphone is captured and streamed raw —
 * the model is NOT used — to every TCP receiver that connects to [audioPort]
 * (typically another phone running the app in relay mode), while a small HTTP
 * API on [httpPort] accepts control requests:
 *
 *  - POST /start → play the "dialogue started" sound
 *  - POST /stop  → play the "dialogue finished" sound
 *  - POST /error → play the "error" sound
 *
 * Audio format pushed to receivers: 16 kHz, 16-bit signed, mono little-endian
 * PCM — exactly the format a relay-mode TCP source feeds, so a receiver can
 * point its configured source at this stream as-is.
 */
class ListeningRelay(
    private val audioPort: Int,
    private val httpPort: Int,
    volumeLevel: Double,
    private val onLog: (String) -> Unit,
    private val onCaptureFailed: () -> Unit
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

    /** The ports this relay was created with (for change detection). */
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
        onLog("listening mode: started (audio stream :$audioPort, HTTP API :$httpPort)")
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
        onLog("listening mode: stopped")
    }

    private fun launchServers() {
        scope.launch {
            try {
                ServerSocket(audioPort).use { server ->
                    audioServer = server
                    onLog("listening mode: audio stream server on :$audioPort")
                    while (isActive) {
                        val sock = server.accept()
                        launch { handleReceiver(sock) }
                    }
                }
            } catch (t: Throwable) {
                // Socket closed on stop() is expected; a bind failure is not.
                if (running) onLog("listening mode: audio stream server failed on :$audioPort — ${t.message}")
            }
        }
        scope.launch {
            try {
                ServerSocket(httpPort).use { server ->
                    httpServer = server
                    onLog("listening mode: HTTP API server on :$httpPort")
                    while (isActive) {
                        val sock = server.accept()
                        launch { handleHttp(sock) }
                    }
                }
            } catch (t: Throwable) {
                if (running) onLog("listening mode: HTTP API server failed on :$httpPort — ${t.message}")
            }
        }
    }

    /** Streams the phone microphone to all connected receivers. */
    private fun launchCapture() {
        scope.launch {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) {
                onLog("listening mode: mic unavailable (invalid buffer size $minBuf)")
                running = false
                onCaptureFailed()
                return@launch
            }
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, rate)
                ).apply { if (state != AudioRecord.STATE_INITIALIZED) release() }
            } catch (_: Throwable) {
                null
            } ?: run {
                // Fallback to the plain MIC source, like the relay-mode mic.
                try {
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, rate)
                    )
                } catch (_: Throwable) {
                    null
                }
            }
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                onLog("listening mode: microphone capture failed to initialize")
                running = false
                onCaptureFailed()
                return@launch
            }
            try {
                record.startRecording()
            } catch (t: Throwable) {
                onLog("listening mode: mic capture failed: ${t.message}")
                try { record.release() } catch (_: Throwable) {}
                running = false
                onCaptureFailed()
                return@launch
            }
            onLog("listening mode: capturing microphone")
            val buf = ShortArray(1600)
            try {
                while (isActive) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val bytes = shortArrayToBytes(buf, n)
                    broadcast(bytes)
                }
            } catch (_: Throwable) {
            } finally {
                try { record.stop() } catch (_: Throwable) {}
                try { record.release() } catch (_: Throwable) {}
                onLog("listening mode: microphone capture stopped")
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
        onLog("listening mode: receiver connected (${receiver.socket.inetAddress?.hostAddress ?: "?"})")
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
            onLog("listening mode: receiver disconnected")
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
                        playTone("start")
                        "dialogue start sound played"
                    }
                    method == "POST" && path == "/stop" -> {
                        playTone("stop")
                        "dialogue end sound played"
                    }
                    method == "POST" && path == "/error" -> {
                        playTone("error")
                        "error sound played"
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

    /** Plays a short synthetic sound at [volumeLevel] (0..1). */
    fun playTone(kind: String) {
        val freqs = when (kind) {
            "start" -> doubleArrayOf(440.0, 587.33)    // ascending fifth: "dialogue started"
            "stop" -> doubleArrayOf(587.33, 440.0)     // descending fifth: "dialogue finished"
            else -> doubleArrayOf(196.0, 146.83)       // low pair: "error"
        }
        val noteMs = if (kind == "error") 300 else 220
        onLog("listening mode: playing $kind sound")
        thread(isDaemon = true, name = "listening-tone-$kind") {
            synchronized(toneLock) {
                var track: AudioTrack? = null
                try {
                    val rate = 16000
                    val noteSamples = rate * noteMs / 1000
                    val totalSamples = noteSamples * freqs.size
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(totalSamples * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    val ramp = noteSamples / 8
                    val amp = (32767 * volumeLevel.coerceIn(0.05, 1.0)).toInt()
                    val pcm = ShortArray(totalSamples)
                    var pos = 0
                    for (f in freqs) {
                        for (i in 0 until noteSamples) {
                            var v = sin(2.0 * Math.PI * f * i / rate)
                            if (i < ramp) v *= i.toDouble() / ramp
                            else if (i > noteSamples - ramp) v *= (noteSamples - i).toDouble() / ramp
                            pcm[pos++] = (v * amp).toInt().toShort()
                        }
                    }
                    track.write(pcm, 0, pcm.size)
                    track.play()
                    Thread.sleep(noteMs.toLong() * freqs.size + 200)
                } catch (_: Throwable) {
                } finally {
                    try { track?.release() } catch (_: Throwable) {}
                }
            }
        }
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
