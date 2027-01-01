package net.sletov.tunevoicelistener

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
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Foreground service with two mutually exclusive operating modes
 * (Prefs.AppMode, selected in Settings):
 *
 *  - PROCESSOR: holds the ONNX recognizer, maintains TCP connections
 *    to 1..N audio sources (raw PCM s16le mono 16k), optionally captures the
 *    phone's own microphone as an extra source (key "mic", see
 *    Prefs.getUsePhoneMic), transcribes the audio and feeds the text to the
 *    configured relay servers / UI.
 *  - MICROPHONE: the model is NOT used; the phone microphone is streamed raw
 *    to TCP receivers that connect to the configured audio port
 *    (MicrophoneRelay), while a small HTTP API accepts POST /start, /stop,
 *    /error and /do (each plays a sound).
 *
 * Switching modes in Settings restarts the service in the new mode
 * (applyAppMode); both modes never run at the same time.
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
    // One recognizer (and thus one stream state) per source. The ORT sessions
    // live in a single shared GigaamOnnxModel (loaded lazily, once) so the ~250 MB
    // fp32 weights are not duplicated per source; each recognizer keeps only its
    // own streaming state. ORT sessions are thread-safe for concurrent run().
    private val recognizers = ConcurrentHashMap<String, GigaamOnnxRecognizer>()
    private val modelLock = Any()
    @Volatile private var sharedModel: GigaamOnnxModel? = null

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

    // software capture gain applied to the phone-mic samples before they are
    // recognized (0.5..4.0, 1.0 = off); changeable live — MicChunkSource reads
    // it per chunk, the microphone-mode relay gets it via applyMicGain()
    @Volatile private var micGain: Double = Prefs.DEFAULT_MIC_GAIN

    // operating mode (PROCESSOR / MICROPHONE); the app runs in exactly one mode
    @Volatile private var appMode: Prefs.AppMode = Prefs.DEFAULT_APP_MODE

    // microphone-mode engine: mic -> TCP receivers + HTTP /stop /error API
    private lateinit var microphoneRelay: MicrophoneRelay

    // sourceKey -> control endpoint (host, port) for /stop, /error and /do
    // forwarding (processor mode); only sources with a control endpoint appear
    private val sourceControlPorts = ConcurrentHashMap<String, Pair<String, Int>>()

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
        micGain = Prefs.getMicGain(this)
        endDialogueTimeoutS = Prefs.getEndDialogueTimeoutS(this)
        appMode = Prefs.getAppMode(this)
        refreshSourceControlPorts()
        textRelay = TextRelay(
            onStatus = { msg -> emit("system", msg, true) },
            onSourceControl = { sourceKey, endpoint, codeWord -> notifySourceControl(sourceKey, endpoint, codeWord) },
            // a source with a control endpoint gets the dialogue events
            // forwarded (/start, /stop, /error, /do) and plays the sounds
            // itself, so this phone stays silent for its dialogues
            sourceHasControl = { sourceKey -> sourceKey != null && sourceControlPorts.containsKey(sourceKey) },
            // ambient display: dialogue-circle events go to the device that
            // owns the dialogue's audio source (see routeCircleEvent)
            onDialogueCircle = { sourceKey, event -> routeCircleEvent(sourceKey, event) }
        )
        textRelay.setServers(Prefs.getTextServers(this))
        textRelay.setEndDialogueTimeout(endDialogueTimeoutS)
        textRelay.setStopCallbackPort(Prefs.getStopCallbackPort(this))
        textRelay.setVolumeLevel(Prefs.getVolumeLevel(this))
        textRelay.start()
        microphoneRelay = createMicrophoneRelay(
            Prefs.getMicAudioPort(this),
            Prefs.getMicHttpPort(this)
        )
    }

    private fun createMicrophoneRelay(audioPort: Int, httpPort: Int) = MicrophoneRelay(
        audioPort = audioPort,
        httpPort = httpPort,
        volumeLevel = Prefs.getVolumeLevel(this),
        micGain = micGain,
        onLog = { msg -> emit("system", msg, true) },
        onCaptureFailed = {
            emit("system", "Microphone mode stopped: microphone capture failed", true)
            running = false
            updateNotif("Stopped")
        },
        // ambient display: the processor-mode phone forwards the dialogue's
        // circle events to this device's HTTP API (POST /circle?event=...)
        onCircle = { event -> emit("circle", event, true) }
    )

    /**
     * Apply new microphone-mode ports: when microphone mode is running, the
     * streaming/HTTP servers are restarted on the new ports. No-op otherwise.
     */
    fun applyMicrophonePorts(audioPort: Int, httpPort: Int) {
        if (appMode != Prefs.AppMode.MICROPHONE || !running) return
        val (curAudio, curHttp) = microphoneRelay.ports()
        if (curAudio == audioPort && curHttp == httpPort) return
        DiagLog.log("applyMicrophonePorts: $curAudio:$curHttp -> $audioPort:$httpPort")
        microphoneRelay.stop()
        microphoneRelay = createMicrophoneRelay(audioPort, httpPort)
        microphoneRelay.start()
    }

    /** Rebuild the sourceKey -> control-endpoint map from the configured
     * sources. Deactivated sources are skipped: they feed no dialogues, so
     * their control endpoints are not used. */
    private fun refreshSourceControlPorts() {
        sourceControlPorts.clear()
        for (s in sources) {
            if (!s.enabled) continue
            val ch = s.controlHost
            val cp = s.controlPort
            if (ch != null && cp != null) {
                sourceControlPorts[s.key()] = ch to cp
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotif()
        val action = intent?.action
        DiagLog.log("onStartCommand action=$action")
        when (action) {
            ACTION_START -> startAll()
            ACTION_STOP -> stopAll()
            // No action: START_STICKY restart after the process/service was
            // killed (OEM battery managers, "remove task"), or the plain
            // startForegroundService() from MainActivity.onCreate. Resume
            // whatever was running before the death so background operation
            // survives the kill; a user-initiated Stop clears the flag, so an
            // idle app stays idle.
            null -> if (Prefs.getWasRunning(this)) {
                DiagLog.log("onStartCommand: was running before restart — resuming")
                startAll()
            }
        }
        return START_STICKY
    }

    fun setSources(list: List<AudioSource>) {
        sources.clear(); sources.addAll(list)
        refreshSourceControlPorts()
    }
    fun getSources(): List<AudioSource> = sources.toList()

    fun setModelDirPath(path: String) { modelDirPath = path }
    fun getModelDirPath(): String = modelDirPath ?: resolveModelDir().absolutePath
    fun isRunning(): Boolean = running

    fun startAll() {
        if (running) return
        if (appMode == Prefs.AppMode.MICROPHONE) {
            startMicrophoneMode()
            return
        }
        val sourcesSnapshot = sources.toList()
        // Deactivated sources (enabled = false) stay configured but are not
        // connected and not recognized.
        val activeSources = sourcesSnapshot.filter { it.enabled }
        DiagLog.log("startAll: sources=${activeSources.size}/${sourcesSnapshot.size} phoneMic=$usePhoneMic modelDir=${resolveModelDir().absolutePath}")
        if (activeSources.isEmpty() && !usePhoneMic) {
            emit(
                "system",
                if (sourcesSnapshot.isEmpty())
                    "No audio sources configured. Open Settings and add at least one host:port, or turn on the phone microphone."
                else
                    "All audio sources are deactivated. Activate one in Settings, or turn on the phone microphone.",
                true
            )
            return
        }
        val modelDir = resolveModelDir()
        if (!File(modelDir, "mel_config.json").exists()) {
            emit("system", "Model not found in ${modelDir.absolutePath}. Run export_mobile_onnx.py and copy files there, or set model path in Settings.", true)
            return
        }
        running = true
        Prefs.setWasRunning(this, true)
        // compute the deterministic R2-D2 code-word sounds up front (they are
        // ready the moment a code word is detected)
        textRelay.warmupCodeWordSounds()
        for (s in activeSources) startSource(s)
        if (usePhoneMic) startMicSource()
        // listen for the servers' POST /stop callbacks while recognizing
        textRelay.startStopServer()
        val total = activeSources.size + if (usePhoneMic) 1 else 0
        emit("system", "Recognition started. Sources: $total", true)
        updateNotif("Processing $total source(s)")
    }

    /**
     * Microphone mode: stream the phone microphone to TCP receivers and serve
     * the /start, /stop, /error and /do HTTP API (no model involved). Requires
     * the RECORD_AUDIO runtime permission.
     */
    private fun startMicrophoneMode() {
        DiagLog.log("startMicrophoneMode: audioPort=${Prefs.getMicAudioPort(this)} httpPort=${Prefs.getMicHttpPort(this)}")
        if (!hasMicrophonePermission()) {
            emit("system", "Microphone permission not granted — grant it in Settings", true)
            return
        }
        running = true
        Prefs.setWasRunning(this, true)
        microphoneRelay.start()
        emit(
            "system",
            "Microphone mode started. Mic streams to receivers on port ${Prefs.getMicAudioPort(this)}, HTTP API (/start, /stop, /error, /do) on port ${Prefs.getMicHttpPort(this)}",
            true
        )
        updateNotif("Microphone mode")
    }

    fun stopAll() {
        DiagLog.log("stopAll")
        running = false
        // Explicit stop: do not resume on the next service restart.
        Prefs.setWasRunning(this, false)
        microphoneRelay.stop()
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        val toClose = recognizers.values.toList()
        recognizers.clear()
        // Detach the shared model from the field first so a concurrent restart
        // loads a fresh one; close the captured instance only after every stream
        // has been flushed (flush() still runs ONNX through the shared sessions).
        val model = sharedModel
        sharedModel = null
        scope.launch {
            for (rec in toClose) {
                try { rec.flush() } catch (_: Throwable) {}
                try { rec.close() } catch (_: Throwable) {}
            }
            try { model?.close() } catch (_: Throwable) {}
        }
        // no more text will be recognized: close any open dialogue session
        // and stop listening for /stop callbacks
        textRelay.stopDialogue()
        textRelay.stopStopServer()
        emit(
            "system",
            if (appMode == Prefs.AppMode.MICROPHONE) "Microphone mode stopped." else "Recognition stopped.",
            true
        )
        updateNotif("Stopped")
        stopForeground(STOP_FOREGROUND_DETACH)
    }

    /** Apply new settings immediately if running. */
    fun applySettings(sources: List<AudioSource>, modelPath: String) {
        modelDirPath = modelPath
        setSources(sources)
        if (appMode == Prefs.AppMode.MICROPHONE) return // sources are processor-mode only
        val wasRunning = running
        if (wasRunning) stopAll()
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
        // precompute the R2-D2 sounds of the new/changed code words
        textRelay.warmupCodeWordSounds()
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

    /** Current operating mode (PROCESSOR / MICROPHONE). */
    fun getAppMode(): Prefs.AppMode = appMode

    /**
     * Apply a new operating mode: the current mode is stopped and the new one
     * started (when the service was running). The two modes never run at the
     * same time. The setting is persisted by the caller (SettingsActivity).
     */
    fun applyAppMode(mode: Prefs.AppMode) {
        if (appMode == mode) return
        appMode = mode
        DiagLog.log("applyAppMode -> $mode (running=$running)")
        if (running) {
            stopAll()
            startForegroundNotif() // stopAll detached the foreground notification
            startAll()
        }
    }

    /** Apply a new sound volume level immediately (all app-generated sounds). */
    fun applyVolumeLevel(level: Double) {
        microphoneRelay.setVolumeLevel(level)
        textRelay.setVolumeLevel(level)
    }

    /** Apply a new microphone capture gain immediately. The processor-mode
     * phone-mic source reads [micGain] per chunk; the microphone-mode relay
     * gets it via [MicrophoneRelay.setMicGain] — no restart needed either. */
    fun applyMicGain(gain: Double) {
        micGain = gain.coerceIn(Prefs.MIN_MIC_GAIN, Prefs.MAX_MIC_GAIN)
        microphoneRelay.setMicGain(micGain)
        DiagLog.log("applyMicGain -> $micGain")
    }

    /**
     * Forwards a dialogue event (POST /start, /stop, /error or /do) to the
     * control endpoint configured for the audio source that feeds the
     * dialogue (processor mode). For /start the detected code word is
     * appended as a URL-encoded `?word=...` query parameter, so the control
     * host (a microphone-mode device) can play the word's deterministic
     * R2-D2 sound. Best effort: up to 3 attempts with a short delay;
     * failures are reported to the UI but never crash the service.
     */
    private fun notifySourceControl(sourceKey: String, endpoint: String, codeWord: String? = null) {
        val (ctrlHost, ctrlPort) = sourceControlPorts[sourceKey] ?: run {
            Log.i(TAG, "source $sourceKey has no control endpoint — /$endpoint not forwarded")
            return
        }
        scope.launch {
            val wordParam = if (endpoint == "start" && !codeWord.isNullOrBlank()) {
                "?word=" + URLEncoder.encode(codeWord, "UTF-8")
            } else {
                ""
            }
            val url = URL("http://$ctrlHost:$ctrlPort/$endpoint$wordParam")
            var ok = false
            // NOTE: a plain for-loop, not repeat{} — inside the non-inline
            // launch{} a `return@repeat` would only continue the lambda and
            // the POST would fire up to 3 times even after success.
            for (attempt in 0 until 3) {
                try {
                    val conn = url.openConnection() as HttpURLConnection
                    try {
                        conn.requestMethod = "POST"
                        conn.connectTimeout = 5000
                        conn.readTimeout = 5000
                        val code = conn.responseCode
                        ok = code in 200..299
                        val wordNote = if (wordParam.isEmpty()) "" else " $wordParam"
                        DiagLog.log("POST /$endpoint$wordNote -> $ctrlHost:$ctrlPort => HTTP $code")
                    } finally {
                        conn.disconnect()
                    }
                } catch (e: Throwable) {
                    DiagLog.log("POST /$endpoint attempt ${attempt + 1} to $ctrlHost:$ctrlPort failed: ${e.message}")
                }
                if (ok) break
                delay(50)
            }
            if (!ok) emit("system", "Failed to forward /$endpoint to $ctrlHost:$ctrlPort", true)
        }
    }

    /**
     * Routes a dialogue-circle event (ambient display) to the device that owns
     * the dialogue's audio source: the source's control host (a microphone-mode
     * device, POST /circle?event=...) when it has one, the local UI when the
     * source is this phone's own microphone. A source without a control
     * endpoint has no known device, so no circle is shown for it.
     */
    private fun routeCircleEvent(sourceKey: String?, event: String) {
        if (sourceKey == null) return
        val ctrl = sourceControlPorts[sourceKey]
        if (ctrl != null) {
            postCircleEvent(ctrl, event)
        } else if (sourceKey == MIC_SOURCE_KEY) {
            emit("circle", event, true)
        }
    }

    /** POSTs a circle event (show / hide / word) to a source's control host.
     * Best effort: "word" events are high-frequency and sent once without
     * retries, show/hide get the usual short retry; failures only go to
     * diag.log (the circle is a visual aid, never worth failing a dialogue). */
    private fun postCircleEvent(ctrl: Pair<String, Int>, event: String) {
        val (host, port) = ctrl
        val url = URL("http://$host:$port/circle?event=$event")
        scope.launch {
            val attempts = if (event == "word") 1 else 3
            var ok = false
            for (attempt in 0 until attempts) {
                try {
                    val conn = url.openConnection() as HttpURLConnection
                    try {
                        conn.requestMethod = "POST"
                        conn.connectTimeout = 3000
                        conn.readTimeout = 3000
                        ok = conn.responseCode in 200..299
                    } finally {
                        conn.disconnect()
                    }
                } catch (e: Throwable) {
                    DiagLog.vlog("POST /circle?event=$event attempt ${attempt + 1} to $host:$port failed: ${e.message}")
                }
                if (ok) break
                delay(50)
            }
            if (!ok && event != "word") {
                DiagLog.vlog("POST /circle?event=$event to $host:$port failed")
            }
        }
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
        // a deactivated source is stored but not connected
        if (running && source.enabled) startSource(source)
    }

    fun removeSource(key: String) {
        sources.removeAll { it.key() == key }
        jobs.remove(key)?.cancel()
    }

    private fun startSource(source: AudioSource) {
        val key = source.key()
        if (jobs.containsKey(key)) return
        jobs[key] = scope.launch {
            // per-source recognizer = per-source streaming state on the shared model
            val tRec = System.nanoTime()
            val rec = try {
                recognizers.getOrPut(key) { GigaamOnnxRecognizer(sharedModel(resolveModelDir())) }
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
                recognizers.getOrPut(key) { GigaamOnnxRecognizer(sharedModel(resolveModelDir())) }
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
                        DiagLog.log("microphone recording started ($key) ${ar.sampleRate}Hz gain=$micGain")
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
        override suspend fun readChunk(buf: ByteArray): Int {
            val n = withContext(Dispatchers.IO) { record.read(buf, 0, buf.size) }
            val gain = micGain
            if (n > 0 && gain != 1.0) applyGainToS16le(buf, n, gain)
            return n
        }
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
        // per-utterance guard: once the streaming check fired /start for this
        // utterance, the finalized line must not detect the code word again —
        // the same speech must not open a second dialogue even if the started
        // dialogue already ended and the relay's start guards were reset by
        // another source's line (see TextRelay.processLine)
        var utteranceStartFired = false
        // per-utterance guard: this source's streamed words were suppressed as
        // echoes of the dialogue owner's transcription of the same speech (see
        // processStreamWord); logged once, and the finalized line inherits
        // utteranceStartFired — /start for this utterance fired via the owner
        var echoSuppressed = false
        val utterance = StringBuilder()
        // Incremental streaming detection: fed with each newly recognized
        // fragment only (bounded work per partial), reset per utterance.
        // sourceKey ties the dialogue started from this source to it, so
        // inbound /stop, /error and /do can be forwarded to its control port.
        val streamChecker = textRelay.newStreamChecker(sourceKey)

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
                // Cross-source echo suppression: two sources listening to the
                // same speech (e.g. the processor phone's mic and a mic-mode
                // device) transcribe the same words; streaming both would
                // deliver every word to the server twice. The dialogue's
                // owner (the source whose detection fired /start) streams;
                // this source's words for the same utterance are dropped as
                // echoes — they still count as streamed (the owner delivers
                // them), so this source's finalized line carries only the
                // true tail and the cross-source line dedup resolves the
                // phrase exactly once, whichever source finalizes first.
                // A genuinely different utterance (different first word than
                // the owner's current utterance) is NOT an echo and is
                // streamed as usual.
                if (textRelay.isEchoUtterance(sourceKey, utterance.substring(0, end + 1))) {
                    if (!echoSuppressed) {
                        echoSuppressed = true
                        // /start for this utterance fired via the owner's
                        // detection — the finalized line must not detect the
                        // code word again (even if the dialogue already ended)
                        utteranceStartFired = true
                        DiagLog.log("stream words not relayed ($sourceKey): echo of the active dialogue owner's utterance (same speech)")
                    }
                    streamedChars = end + 1
                    holdStart = -1
                    return
                }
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
                    emitFinal(
                        sourceKey, text,
                        streamedChars = (streamedChars - trimOff).coerceAtLeast(0),
                        startFired = utteranceStartFired
                    )
                }
            } else {
                _events.emit(TranscriptEvent(sourceKey, "", true))
            }
            utterMs = 0; speechMs = 0; silenceAccum = 0; lineOpen = false
            stopWordHandled = false
            utteranceStartFired = false
            echoSuppressed = false
            // the utterance is finalized: drop its echo-registration so the
            // next utterance starts with a clean slate
            textRelay.clearUtterance(sourceKey)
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
                // register this utterance's text for cross-source echo
                // comparison (see TextRelay.isEchoUtterance / processStreamWord)
                textRelay.syncUtterance(sourceKey, utterance.toString())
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
                if (!stopWordHandled) {
                    val checkResult = streamChecker.check(partial)
                    if (checkResult == TextRelay.StreamCheckResult.STOP_WORD_RECEIVED) {
                        stopWordHandled = true
                    } else if (checkResult == TextRelay.StreamCheckResult.DIALOGUE_STARTED) {
                        // this utterance already fired /start through the
                        // streaming check — remember it so the finalized line
                        // does not detect the code word a second time
                        utteranceStartFired = true
                    }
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

    private suspend fun emitFinal(
        sourceKey: String,
        text: String,
        relay: Boolean = true,
        streamedChars: Int = 0,
        startFired: Boolean = false,
    ) {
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
        // [startFired] = the streaming check already fired /start for this
        // utterance; the relay must not detect the code word again here.
        if (relay) textRelay.onText(text, streamedChars, sourceKey, startFired)
    }

    /**
     * Multiplies the first [len] bytes of [buf] (s16le, little-endian) by
     * [gain] in place, rounding and clamping to the s16 range — the software
     * capture gain (Settings → "Microphone capture gain") applied to the
     * phone-mic samples before recognition.
     */
    private fun applyGainToS16le(buf: ByteArray, len: Int, gain: Double) {
        var end = minOf(len, buf.size)
        end -= end % 2 // whole samples only
        var i = 0
        while (i < end) {
            var s = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
            if (s and 0x8000 != 0) s -= 0x10000 // sign-extend to Int
            s = (s * gain).roundToInt().coerceIn(-32768, 32767)
            buf[i] = (s and 0xff).toByte()
            buf[i + 1] = ((s shr 8) and 0xff).toByte()
            i += 2
        }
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

    /**
     * Returns the single shared [GigaamOnnxModel] for [modelDir], loading it on
     * first use (double-checked locking). All audio sources run recognition
     * through this one model so the ONNX weights are loaded once; per-source
     * streaming state lives in the individual [GigaamOnnxRecognizer]s. Must be
     * called off the main thread (session creation reads ~250 MB from disk).
     */
    private fun sharedModel(modelDir: File): GigaamOnnxModel {
        sharedModel?.let { return it }
        synchronized(modelLock) {
            sharedModel?.let { return it }
            val m = GigaamOnnxModel(this, modelDir)
            sharedModel = m
            DiagLog.log("shared GigaamOnnxModel loaded from ${modelDir.absolutePath}")
            return m
        }
    }

    private fun modelDir(): File = resolveModelDir()

    private fun startForegroundNotif() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CH_ID, "TUNE Voice Listener", NotificationManager.IMPORTANCE_LOW)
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
        private const val TAG = "TuneVoiceListener"
        const val ACTION_START = "net.sletov.tunevoicelistener.START"
        const val ACTION_STOP = "net.sletov.tunevoicelistener.STOP"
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
