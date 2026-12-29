package net.sletov.gigaamvoicerelay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/**
 * Foreground service that:
 * - holds the ONNX recognizer (shared, sequential inference)
 * - maintains TCP connections to 1..N audio sources (raw PCM s16le mono 16k)
 * - optionally captures the phone's own microphone as an extra source (key
 *   "mic", see Prefs.getUsePhoneMic) so the phone itself is an audio source
 *   and no external mic-to-TCP software is needed on it
 * - feeds decoded text to UI via a SharedFlow
 */
class RecognitionService : Service() {
    inner class LocalBinder : Binder() { fun get(): RecognitionService = this@RecognitionService }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
            DiagLog.log("CORO-UNCAUGHT: ${Log.getStackTraceString(e)}")
        }
    )

    private val _events = MutableSharedFlow<TranscriptEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<TranscriptEvent> = _events

    @Volatile private var running = false
    // One recognizer (and thus one stream state) per source. Sessions are loaded per source
    // to keep per-source streaming state isolated. For fewer duplicates, refactor to shared
    // sessions + per-source state.
    private val recognizers = ConcurrentHashMap<String, GigaamOnnxRecognizer>()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val sources = LinkedHashSet<AudioSource>()
    @Volatile private var modelDirPath: String? = null

    // Finalized transcript lines kept in the service so UI recreation does not
    // lose text. Bounded to MAX_HISTORY_LINES (same cap as the UI) so memory
    // stays flat no matter how long recognition runs.
    private val historyLock = Any()
    private val history = StringBuilder()
    private var historyLineCount = 0

    fun transcriptSnapshot(): String = synchronized(historyLock) { history.toString() }
    fun clearTranscript() = synchronized(historyLock) {
        history.clear()
        historyLineCount = 0
    }

    /** Caller must hold historyLock. */
    private fun trimHistoryLocked() {
        val excess = historyLineCount - MAX_HISTORY_LINES
        if (excess <= 0) return
        var idx = 0
        var dropped = 0
        while (dropped < excess) {
            val nl = history.indexOf('\n', idx)
            if (nl < 0) break
            idx = nl + 1
            dropped++
        }
        if (dropped > 0) {
            history.delete(0, idx)
            historyLineCount -= dropped
        }
    }

    // simple energy-based utterance segmentation (like server defaults);
    // the silence pause is configurable in Settings and persisted via Prefs.
    @Volatile var silenceMs: Int = Prefs.DEFAULT_SILENCE_PAUSE_MS
    @Volatile var silenceRms: Float = 0.01f
    @Volatile var minUtteranceMs: Int = 300

    // idle timeout (s) for an active text-relay dialogue; 0 = disabled
    @Volatile var endDialogueTimeoutS: Int = Prefs.DEFAULT_END_DIALOGUE_TIMEOUT_S

    // phone microphone as a local audio source (opt-in in Settings); the
    // mic joins the TCP sources as an extra source with key MIC_SOURCE_KEY
    @Volatile private var usePhoneMic: Boolean = false

    // relays finalized transcript lines to configured text servers (code words -> dialogue)
    private lateinit var textRelay: TextRelay

    override fun onCreate() {
        super.onCreate()
        DiagLog.log("service onCreate")
        // Restore persisted settings so a restarted service uses the configured model/sources
        modelDirPath = Prefs.getModelPath(this)
        sources.addAll(Prefs.getSources(this))
        silenceMs = Prefs.getSilencePauseMs(this)
        usePhoneMic = Prefs.getUsePhoneMic(this)
        endDialogueTimeoutS = Prefs.getEndDialogueTimeoutS(this)
        textRelay = TextRelay { msg -> emit("system", msg, true) }
        textRelay.setServers(Prefs.getTextServers(this))
        textRelay.setEndDialogueTimeout(endDialogueTimeoutS)
        textRelay.setStopCallbackPort(Prefs.getStopCallbackPort(this))
        textRelay.start()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotif()
        val action = intent?.action
        DiagLog.log("onStartCommand action=$action")
        when (action) {
            ACTION_START -> startAll()
            ACTION_STOP -> stopAll()
        }
        return START_STICKY
    }

    fun setSources(list: List<AudioSource>) {
        sources.clear(); sources.addAll(list)
    }
    fun getSources(): List<AudioSource> = sources.toList()

    fun setModelDirPath(path: String) { modelDirPath = path }
    fun getModelDirPath(): String = modelDirPath ?: resolveModelDir().absolutePath
    fun isRunning(): Boolean = running

    fun startAll() {
        if (running) return
        val sourcesSnapshot = sources.toList()
        DiagLog.log("startAll: sources=${sourcesSnapshot.size} phoneMic=$usePhoneMic modelDir=${resolveModelDir().absolutePath}")
        if (sourcesSnapshot.isEmpty() && !usePhoneMic) {
            emit("system", "No audio sources configured. Open Settings and add at least one host:port, or turn on the phone microphone.", true)
            return
        }
        val modelDir = resolveModelDir()
        if (!File(modelDir, "mel_config.json").exists()) {
            emit("system", "Model not found in ${modelDir.absolutePath}. Run export_mobile_onnx.py and copy files there, or set model path in Settings.", true)
            return
        }
        running = true
        for (s in sources) startSource(s)
        if (usePhoneMic) startMicSource()
        // listen for the servers' POST /stop callbacks while recognizing
        textRelay.startStopServer()
        val total = sources.size + if (usePhoneMic) 1 else 0
        emit("system", "Recognition started. Sources: $total", true)
        updateNotif("Listening $total source(s)")
    }

    fun stopAll() {
        DiagLog.log("stopAll")
        running = false
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        val toClose = recognizers.values.toList()
        recognizers.clear()
        scope.launch {
            for (rec in toClose) {
                try { rec.flush() } catch (_: Throwable) {}
                try { rec.close() } catch (_: Throwable) {}
            }
        }
        // no more text will be recognized: close any open dialogue session
        // and stop listening for /stop callbacks
        textRelay.stopDialogue()
        textRelay.stopStopServer()
        emit("system", "Recognition stopped.", true)
        updateNotif("Stopped")
        stopForeground(STOP_FOREGROUND_DETACH)
    }

    /** Apply new settings immediately if running. */
    fun applySettings(sources: List<AudioSource>, modelPath: String) {
        modelDirPath = modelPath
        val wasRunning = running
        if (wasRunning) stopAll()
        setSources(sources)
        if (wasRunning) startAll()
    }

    /**
     * Apply a new silence pause (ms, 0 = segmentation off) immediately.
     * Read loops pick the change up on their next chunk, no restart needed.
     */
    fun applySilenceSettings(silencePauseMs: Int) {
        silenceMs = silencePauseMs
    }

    /** Apply new text-relay servers (code words) immediately. */
    fun applyTextServers(servers: List<TextServer>) {
        textRelay.setServers(servers)
    }

    /** Apply a new dialogue idle timeout (seconds, 0 = off) immediately. */
    fun applyEndDialogueTimeout(seconds: Int) {
        endDialogueTimeoutS = seconds
        textRelay.setEndDialogueTimeout(seconds)
    }

    /** Apply a new stop-callback port immediately (restarts the listener if running). */
    fun applyStopCallbackPort(port: Int) {
        textRelay.setStopCallbackPort(port)
    }

    /**
     * Apply the phone-microphone setting immediately: start/stop the mic
     * source while recognition is running. The setting is also persisted by
     * the caller (SettingsActivity), so a service restart picks it up.
     */
    fun applyPhoneMic(enabled: Boolean) {
        usePhoneMic = enabled
        if (running) {
            if (enabled) startMicSource() else stopMicSource()
        }
    }

    private fun stopMicSource() {
        jobs.remove(MIC_SOURCE_KEY)?.cancel()
    }

    fun addAndStartSource(source: AudioSource) {
        sources.add(source)
        if (running) startSource(source)
    }

    fun removeSource(key: String) {
        sources.removeAll { it.key() == key }
        jobs.remove(key)?.cancel()
    }

    private fun startSource(source: AudioSource) {
        val key = source.key()
        if (jobs.containsKey(key)) return
        jobs[key] = scope.launch {
            // per-source recognizer = per-source streaming state
            val tRec = System.nanoTime()
            val rec = try {
                recognizers.getOrPut(key) { GigaamOnnxRecognizer(this@RecognitionService, resolveModelDir()) }
            } catch (e: Throwable) {
                DiagLog.log("model load failed ($key): ${Log.getStackTraceString(e)}")
                Log.e(TAG, "model load failed ($key)", e)
                emit(key, "model load failed: ${e.message}", true)
                return@launch
            }
            DiagLog.log("recognizer ready ($key) in ${(System.nanoTime() - tRec) / 1_000_000}ms")
            var backoff = 1000L
            while (isActive && running) {
                emit(key, "connecting...", false)
                try {
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(source.host, source.port), 5000)
                        sock.tcpNoDelay = true
                        backoff = 1000L
                        DiagLog.log("connected ($key) ${source.host}:${source.port}")
                        emit(key, "connected", false)
                        readLoop(key, SocketChunkSource(sock), rec)
                    }
                } catch (e: CancellationException) {
                    throw e // job cancelled (source removed / stop): not an error
                } catch (e: Throwable) {
                    if (running) emit(key, "disconnected: ${e.message}", false)
                }
                if (!running) break
                delay(backoff)
                backoff = minOf(backoff * 2, 10000L)
            }
        }
    }

    /**
     * Starts the phone-microphone source: captures 16 kHz mono s16le from the
     * built-in mic via [AudioRecord] and feeds it through the same recognition
     * pipeline as a TCP source (source key [MIC_SOURCE_KEY]). Requires the
     * RECORD_AUDIO runtime permission (requested from the Settings screen).
     *
     * Like the TCP loop, retries with backoff — the mic can be temporarily
     * busy (another app recording) or the permission revoked meanwhile. While
     * the service runs as a foreground service with the "microphone" type
     * declared, capture also works with the app in the background.
     */
    private fun startMicSource() {
        val key = MIC_SOURCE_KEY
        if (jobs.containsKey(key)) return
        jobs[key] = scope.launch {
            // per-source recognizer = per-source streaming state (same as TCP)
            val tRec = System.nanoTime()
            val rec = try {
                recognizers.getOrPut(key) { GigaamOnnxRecognizer(this@RecognitionService, resolveModelDir()) }
            } catch (e: Throwable) {
                DiagLog.log("model load failed ($key): ${Log.getStackTraceString(e)}")
                Log.e(TAG, "model load failed ($key)", e)
                emit(key, "model load failed: ${e.message}", true)
                return@launch
            }
            DiagLog.log("recognizer ready ($key) in ${(System.nanoTime() - tRec) / 1_000_000}ms")
            var backoff = 1000L
            while (isActive && running) {
                if (!hasMicrophonePermission()) {
                    DiagLog.log("mic ($key): RECORD_AUDIO permission not granted")
                    emit(key, "microphone permission not granted — grant it in Settings", false)
                } else {
                    emit(key, "opening microphone...", false)
                    var ar: AudioRecord? = null
                    try {
                        ar = createMicRecord()
                            ?: throw IllegalStateException("AudioRecord unavailable (sample rate unsupported?)")
                        ar.startRecording()
                        DiagLog.log("microphone recording started ($key) ${ar.sampleRate}Hz")
                        emit(key, "recording", false)
                        backoff = 1000L
                        readLoop(key, MicChunkSource(ar), rec)
                    } catch (e: CancellationException) {
                        throw e // job cancelled (mic disabled / stop): not an error
                    } catch (e: Throwable) {
                        DiagLog.log("microphone error ($key): ${Log.getStackTraceString(e)}")
                        if (running) emit(key, "microphone error: ${e.message}", false)
                    } finally {
                        try { ar?.stop() } catch (_: Throwable) {}
                        try { ar?.release() } catch (_: Throwable) {}
                    }
                }
                if (!running) break
                delay(backoff)
                backoff = minOf(backoff * 2, 10000L)
            }
            DiagLog.log("mic source loop ended ($key)")
        }
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Creates an initialized 16 kHz mono s16le [AudioRecord] for speech
     * recognition. Tries [MediaRecorder.AudioSource.VOICE_RECOGNITION] first
     * (platform processing tuned for recognition) and falls back to [MIC].
     * Returns null when no capture device/parameter combination works.
     */
    private fun createMicRecord(): AudioRecord? {
        val rate = MIC_SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            DiagLog.log("mic: getMinBufferSize($rate) returned $minBuf")
            return null
        }
        // headroom so a slow recognizer does not overflow the native buffer
        val bufBytes = maxOf(minBuf * 2, PCM_CHUNK_BYTES * 4)
        for (src in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            val ar = try {
                AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
            } catch (e: Throwable) {
                DiagLog.log("mic: AudioRecord(source=$src) failed: ${e.message}")
                null
            } ?: continue
            if (ar.state == AudioRecord.STATE_INITIALIZED) return ar
            DiagLog.log("mic: AudioRecord(source=$src) not initialized")
            try { ar.release() } catch (_: Throwable) {}
        }
        return null
    }

    /**
     * Abstraction over an audio chunk source for [readLoop]: a TCP socket or
     * the phone microphone. [readChunk] blocks until a chunk is available.
     */
    private interface PcmChunkSource {
        /** Reads up to [buf].size bytes; returns the byte count (<= 0 = source ended). */
        suspend fun readChunk(buf: ByteArray): Int

        /** Estimated milliseconds of unread audio queued up (0 = not tracked). */
        fun backlogMs(): Long
    }

    /** TCP source: raw PCM s16le mono 16 kHz pushed by a remote host. */
    private inner class SocketChunkSource(sock: Socket) : PcmChunkSource {
        private val input = sock.getInputStream()
        override suspend fun readChunk(buf: ByteArray): Int =
            withContext(Dispatchers.IO) { input.read(buf) }
        override fun backlogMs(): Long = input.available().toLong() * 1000 / BYTES_PER_SEC
    }

    /**
     * Microphone source. No application-level backlog guard is needed: when
     * the recognizer falls behind, the AudioRecord native buffer overflows
     * and drops the stale audio on its own (built-in latency cap).
     */
    private inner class MicChunkSource(private val record: AudioRecord) : PcmChunkSource {
        override suspend fun readChunk(buf: ByteArray): Int =
            withContext(Dispatchers.IO) { record.read(buf, 0, buf.size) }
        override fun backlogMs(): Long = 0
    }

    private suspend fun readLoop(sourceKey: String, audio: PcmChunkSource, rec: GigaamOnnxRecognizer) {
        val buf = ByteArray(PCM_CHUNK_BYTES) // 100ms at 16kHz s16le
        var utterMs = 0
        var speechMs = 0
        var silenceAccum = 0
        var lineOpen = false
        // per-utterance guard: once the streaming stop-word check ended the
        // dialogue for this utterance, stop checking and do not relay the
        // finalized phrase — it must not reach the server
        var stopWordHandled = false
        val utterance = StringBuilder()
        // Incremental streaming detection: fed with each newly recognized
        // fragment only (bounded work per partial), reset per utterance.
        val streamChecker = textRelay.newStreamChecker()

        // Word-by-word streaming to the relay: completed words are sent as soon
        // as they are recognized (not only at utterance end). A code word is
        // held back for one word so the [code word][stop word] pattern can
        // still suppress the whole phrase. Offsets are utterance coordinates:
        //  - streamPtr:    chars of `utterance` already scanned for words
        //  - holdStart:    start of the held-back region (-1 = nothing held)
        //  - streamedChars: end of the last region enqueued via onStreamDelta
        var streamPtr = 0
        var holdStart = -1
        var heldCodeWord: String? = null
        var heldServer: TextServer? = null
        var streamedChars = 0

        // Latency guard + perf diagnostics: when recognition cannot keep up
        // with the incoming stream, chunks queue up in the socket buffer and
        // end-to-end latency grows without bound. Every DIAG_INTERVAL_MS the
        // processing cost and the estimated backlog are logged; if the
        // backlog exceeds MAX_BACKLOG_MS, stale chunks are dropped (closing
        // the current utterance first) until it drains below
        // RESUME_BACKLOG_MS, so latency stays bounded instead of growing.
        var dropping = false
        var diagAtMs = System.currentTimeMillis()
        var procMsEma = 0.0
        var procMsMax = 0.0
        var procChunks = 0L

        /** Decide for one completed word [word] spanning utterance[i..j):
         *  hold it back (code word / no dialogue) or enqueue it. */
        fun processStreamWord(word: String, start: Int, end: Int) {
            if (stopWordHandled) return
            val held = heldCodeWord
            if (held != null) {
                val server = heldServer
                // A punctuation-only token (no letters/digits) does NOT resolve
                // the held code word: spaces and punctuation may stand between
                // the code word and the stop word (findStopWordMatch skips any
                // non-letter/non-digit separator), so a stop word can still
                // follow the punctuation. Keep holding — the punctuation stays
                // in the held region [holdStart..) and is carried by the
                // resolving word's delta or the finalized line. Resolving on
                // punctuation would leak "[code] — " before the stop word is
                // seen, violating "a phrase with a stop word is never sent".
                if (server != null && word.none { it.isLetterOrDigit() }) return
                if (server != null) {
                    // this word resolves the held code word
                    val stop = textRelay.stopWordFollows(server, held, word)
                    if (stop != null) {
                        // [code word][stop word]: suppress the whole phrase —
                        // the held region is dropped and the finalized line
                        // will not be relayed (stopWordHandled). The dialogue
                        // handling (end + signal + server notify) runs on the
                        // relay scope so the read loop is not blocked.
                        stopWordHandled = true
                        heldCodeWord = null; heldServer = null; holdStart = -1
                        textRelay.onStreamStopWord(server, stop)
                        Log.i(TAG, "stop-word phrase not streamed to relay ($sourceKey): '$word' after code word")
                        return
                    }
                }
                // resolved (next word is not a stop word): the held code word
                // becomes sendable; it stays in the held region [holdStart..).
                heldCodeWord = null; heldServer = null
            }
            if (textRelay.containsCodeWord(word)) {
                val server = textRelay.codeWordServer(word)
                val activeKey = textRelay.activeServerKey()
                // hold the code word when no dialogue is active yet (it will
                // start one) or when it belongs to the active dialogue (the
                // [code word][stop word] pattern may follow); a code word of
                // another server while a dialogue is active is ignored
                // (requirement 5) and treated as an ordinary word.
                if (server != null && (activeKey == null || server.key() == activeKey)) {
                    if (holdStart < 0) holdStart = start
                    heldCodeWord = word; heldServer = server
                    return
                }
            }
            // ordinary word: enqueue when a dialogue is active, else hold
            if (textRelay.isDialogueActive()) {
                if (holdStart < 0) holdStart = start
                // include the trailing space so the server's accumulated
                // text keeps word separation (every processed word is
                // followed by a space in the utterance)
                textRelay.onStreamDelta(utterance.substring(holdStart, end + 1))
                streamedChars = end + 1
                holdStart = -1
            } else {
                if (holdStart < 0) holdStart = start
            }
        }

        /**
         * Streams newly completed words of the current utterance to the relay.
         * A word is "complete" once a space follows it in [utterance]; the
         * trailing incomplete word is not processed (it is finalized later).
         * Words are enqueued via [TextRelay.onStreamDelta] only when a
         * dialogue is active; otherwise they are held (a code word is also
         * held for one word so a following stop word can suppress the whole
         * phrase).
         */
        fun processStreamingWords() {
            if (stopWordHandled) return // phrase poisoned; nothing more to stream
            val sp = utterance.lastIndexOf(' ')
            if (sp < streamPtr) return // no new complete word
            val limit = sp + 1
            var i = streamPtr
            while (i < limit) {
                while (i < limit && utterance[i] == ' ') i++
                if (i >= limit) break
                var j = i
                while (j < limit && utterance[j] != ' ') j++
                val word = utterance.substring(i, j)
                processStreamWord(word, i, j)
                i = j
            }
            streamPtr = limit
        }

        suspend fun flushUtterance() {
            DiagLog.log("flush start ($sourceKey): utterMs=$utterMs speechMs=$speechMs rawLen=${utterance.length}")
            val tail = try {
                synchronized(rec) { rec.flush() }
            } catch (e: Throwable) {
                DiagLog.log("flush FAILED ($sourceKey): ${Log.getStackTraceString(e)}")
                Log.e(TAG, "recognition error ($sourceKey) in flush", e)
                emit("system", "recognition error ($sourceKey): ${e.message}", true)
                ""
            }
            DiagLog.log("flush done ($sourceKey): tailLen=${tail.length}")
            if (tail.isNotEmpty()) utterance.append(tail)
            // Stream any word(s) the flush tail may have completed. The final
            // incomplete word is intentionally NOT streamed here — it is
            // carried by the finalized line (and a held code word likewise),
            // so the stop-word check stays authoritative.
            processStreamingWords()
            val raw = utterance.toString()
            val text = raw.trim()
            // streamedChars is in raw-utterance coordinates; onText expects
            // coordinates of the trimmed line (trimming may shift the start)
            val trimOff = raw.length - raw.trimStart().length
            utterance.clear()
            if (text.isNotEmpty()) {
                if (stopWordHandled) {
                    // The phrase contained a stop word: the dialogue was
                    // already ended locally; the phrase must NOT be sent to
                    // the relay server (shown in the UI, just not relayed).
                    Log.i(TAG, "stop-word phrase not sent to relay: '$text'")
                    emitFinal(sourceKey, text, relay = false)
                } else {
                    emitFinal(sourceKey, text, streamedChars = (streamedChars - trimOff).coerceAtLeast(0))
                }
            } else {
                _events.emit(TranscriptEvent(sourceKey, "", true))
            }
            utterMs = 0; speechMs = 0; silenceAccum = 0; lineOpen = false
            stopWordHandled = false
            streamChecker.reset()
            // reset word-by-word streaming state for the next utterance
            streamPtr = 0; holdStart = -1
            heldCodeWord = null; heldServer = null; streamedChars = 0
        }

        while (running) {
            val n = audio.readChunk(buf)
            if (n <= 0) break
            val chunk = buf.copyOf(n)
            val backlogMs = audio.backlogMs()
            if (!dropping && backlogMs > MAX_BACKLOG_MS) {
                dropping = true
                Log.w(
                    TAG,
                    "audio backlog ≈${backlogMs}ms > ${MAX_BACKLOG_MS}ms — " +
                        "dropping stale audio to cap latency ($sourceKey)"
                )
                if (lineOpen) flushUtterance()
            } else if (dropping && backlogMs <= RESUME_BACKLOG_MS) {
                dropping = false
                Log.i(TAG, "audio backlog drained (≈${backlogMs}ms) — resuming ($sourceKey)")
            }
            val nowMs = System.currentTimeMillis()
            if (nowMs - diagAtMs >= DIAG_INTERVAL_MS) {
                diagAtMs = nowMs
                val perfLine = "perf($sourceKey): proc avg=${procMsEma.toInt()}ms max=${procMsMax.toInt()}ms " +
                    "chunks=$procChunks backlog≈${backlogMs}ms | ${rec.takePerf()}" +
                    if (dropping) " DROPPING" else ""
                DiagLog.log(perfLine)
                Log.i(
                    TAG,
                    perfLine
                )
                procMsEma = 0.0; procMsMax = 0.0; procChunks = 0
            }
            if (dropping) continue
            val rms = pcmRmsS16(chunk, n)
            // feed to recognizer (one recognizer per source; @Synchronized)
            val t0 = System.nanoTime()
            val partial = try {
                synchronized(rec) { rec.acceptPcm(chunk, n) }
            } catch (e: Throwable) {
                Log.e(TAG, "recognition error ($sourceKey) in acceptPcm", e)
                emit("system", "recognition error ($sourceKey): ${e.message}", true)
                ""
            }
            val procMs = (System.nanoTime() - t0) / 1_000_000.0
            procChunks++
            procMsEma = if (procChunks == 1L) procMs else procMsEma + (procMs - procMsEma) * 0.1
            if (procMs > procMsMax) procMsMax = procMs
            if (partial.isNotEmpty()) {
                lineOpen = true
                utterance.append(partial)
                // Live partials are droppable (tryEmit): when the UI falls
                // behind, losing a fragment is harmless — the finalized line
                // carries the full text. A suspend emit here would stall the
                // read loop (backing up the audio socket) under UI lag.
                emit(sourceKey, partial, false)
                // NOTE: no updateNotif here — the notification is refreshed on
                // finalized lines only; per-partial notification spam was a
                // significant source of lag during continuous speech.
                // streaming detection: fire POST /start as soon as the code
                // word appears; end the dialogue as soon as a stop word
                // follows it immediately (the finalized phrase containing the
                // stop word is then not relayed — see flushUtterance)
                if (!stopWordHandled &&
                    streamChecker.check(partial) ==
                    TextRelay.StreamCheckResult.STOP_WORD_RECEIVED
                ) {
                    stopWordHandled = true
                }
                // word-by-word streaming: relay completed words to the active
                // dialogue as soon as they are recognized (a code word is held
                // for one word; see processStreamWord)
                processStreamingWords()
            }
            val chunkMs = (n / 2) * 1000 / 16000
            utterMs += chunkMs
            val isSpeech = rms >= silenceRms || partial.isNotEmpty()
            if (isSpeech) { silenceAccum = 0; speechMs += chunkMs } else { silenceAccum += chunkMs }

            if (silenceMs > 0 && lineOpen && silenceAccum >= silenceMs && utterMs >= minUtteranceMs) {
                flushUtterance()
            }
        }
        // audio source ended (TCP socket closed / microphone stopped)
        DiagLog.log("audio source ended ($sourceKey): speechMs=$speechMs rawLen=${utterance.length}")
        if (speechMs > 0 || utterance.isNotEmpty()) {
            flushUtterance()
        } else {
            synchronized(rec) { try { rec.flush() } catch (_: Throwable) {} }
        }
    }

    private suspend fun emitFinal(sourceKey: String, text: String, relay: Boolean = true, streamedChars: Int = 0) {
        synchronized(historyLock) {
            history.append('[').append(sourceKey).append("] ").append(text).append('\n')
            historyLineCount++
            trimHistoryLocked()
        }
        _events.emit(TranscriptEvent(sourceKey, text, true))
        updateNotif("[$sourceKey] $text")
        // hand the finalized line to the text relay (code words -> dialogue
        // sessions); phrases containing a stop word are never relayed.
        // [streamedChars] = how many leading characters were already streamed
        // word-by-word, so only the remaining tail is sent (no duplication).
        if (relay) textRelay.onText(text, streamedChars)
    }

    private fun pcmRmsS16(bytes: ByteArray, len: Int): Float {
        val n = len / 2
        if (n <= 0) return 0f
        var sum = 0.0
        var i = 0
        var count = 0
        while (i + 1 < len) {
            val lo = bytes[i].toInt() and 0xff
            val hi = bytes[i + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toInt() / 32768.0
            sum += s * s
            count++
            i += 2
        }
        return if (count == 0) 0f else sqrt(sum / count).toFloat()
    }

    private fun emit(source: String, text: String, isFinal: Boolean) {
        _events.tryEmit(TranscriptEvent(source, text, isFinal))
    }

    private fun resolveModelDir(): File {
        val configured = modelDirPath
        val dir = if (!configured.isNullOrBlank()) File(configured) else File(getExternalFilesDir(null), "model")
        return dir
    }

    private fun modelDir(): File = resolveModelDir()

    private fun startForegroundNotif() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CH_ID, "GigaAM Voice Relay", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        startForeground(1, buildNotif("Idle"))
    }

    private fun updateNotif(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, buildNotif(text))
    }

    private fun buildNotif(text: String): Notification =
        NotificationCompat.Builder(this, CH_ID)
            .setContentTitle("GigaAM offline recognition")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        stopAll()
        textRelay.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GigaAMVoiceRelay"
        const val ACTION_START = "net.sletov.gigaamvoicerelay.START"
        const val ACTION_STOP = "net.sletov.gigaamvoicerelay.STOP"
        private const val CH_ID = "gigaam_voice"
        private const val MAX_HISTORY_LINES = 500
        // 16 kHz mono s16le = 32000 bytes per second of audio
        private const val BYTES_PER_SEC = 32000L
        // Source key of the phone-microphone source (shown in the transcript)
        const val MIC_SOURCE_KEY = "mic"
        // Capture rate of the phone microphone (matches the pipeline: 16 kHz)
        private const val MIC_SAMPLE_RATE = 16000
        // Read chunk size: 100ms at 16 kHz s16le
        private const val PCM_CHUNK_BYTES = 3200
        // Latency guard: drop stale audio once the backlog grows beyond this
        private const val MAX_BACKLOG_MS = 2000L
        // ...and resume processing once it drains back below this
        private const val RESUME_BACKLOG_MS = 500L
        // How often the perf line (processing cost / backlog) is logged
        private const val DIAG_INTERVAL_MS = 10_000L
    }
}
