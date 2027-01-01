package net.sletov.tunevoicelistener

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object Prefs {
    private const val FILE = "tune_prefs"
    private const val KEY_SOURCES = "sources_json"
    private const val KEY_MODEL_PATH = "model_path"
    private const val KEY_SILENCE_PAUSE_MS = "silence_pause_ms"
    private const val KEY_TEXT_SERVERS = "text_servers_json"
    private const val KEY_USE_PHONE_MIC = "use_phone_mic"
    private const val KEY_APP_MODE = "app_mode"
    private const val KEY_MIC_AUDIO_PORT = "mic_audio_port"
    private const val KEY_MIC_HTTP_PORT = "mic_http_port"
    private const val KEY_VOLUME_LEVEL = "volume_level"
    private const val KEY_MIC_GAIN = "mic_gain"
    private const val KEY_WAS_RUNNING = "was_running"
    private const val KEY_DEBUG = "debug"
    private const val KEY_AMBIENT = "ambient_mode"
    private const val KEY_AMBIENT_DIM = "ambient_dim_blackout"
    private const val KEY_AMBIENT_CIRCLE_BRIGHT = "ambient_circle_brightness"

    /** Screen-brightness behaviour of the ambient display:
     *  - [getAmbientDim]: while the idle blackout is up, drop the screen
     *    brightness to the minimum (default on; off = leave brightness
     *    alone during the blackout);
     *  - [getAmbientCircleBrightness]: while the dialogue ring is shown,
     *    raise the brightness to this percentage (1-100, default 50). */
    fun getAmbientDim(context: Context): Boolean {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_AMBIENT_DIM, true)
    }

    fun setAmbientDim(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AMBIENT_DIM, enabled).apply()
    }

    fun getAmbientCircleBrightness(context: Context): Int {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return sp.getInt(KEY_AMBIENT_CIRCLE_BRIGHT, DEFAULT_CIRCLE_BRIGHTNESS)
            .coerceIn(MIN_CIRCLE_BRIGHTNESS, MAX_CIRCLE_BRIGHTNESS)
    }

    fun setAmbientCircleBrightness(context: Context, percent: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_AMBIENT_CIRCLE_BRIGHT, percent).apply()
    }

    const val MIN_CIRCLE_BRIGHTNESS = 1
    const val MAX_CIRCLE_BRIGHTNESS = 100
    const val DEFAULT_CIRCLE_BRIGHTNESS = 50

    /**
     * Ambient display switch (Settings → "Ambient display"). When on: after
     * 60 s without any touch the whole UI goes pure black (AMOLED-friendly,
     * status/navigation bars hidden) until the next tap, and a white ring
     * in the centre marks an active code-word dialogue on the device that
     * owns the dialogue's audio source (pulsing while words arrive). When
     * off, neither the blackout nor the ring is shown. Defaults to off.
     */
    fun getAmbient(context: Context): Boolean {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_AMBIENT, false)
    }

    fun setAmbient(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AMBIENT, enabled).apply()
    }

    /**
     * Debug logging switch (Settings → "Debug logging"). When on, diagnostic
     * breadcrumbs are written to diag.log and the main screen shows the
     * Transcription log; when off, nothing is written to the file and the
     * Transcription section is hidden. Defaults to off: a production install
     * stays quiet until debugging is explicitly turned on.
     */
    fun getDebug(context: Context): Boolean {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_DEBUG, false)
    }

    fun setDebug(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DEBUG, enabled).apply()
    }

    /**
     * Whether recognition was running when the process last died. Persisted so
     * a service restart (START_STICKY after an OEM kill / remove-task, or the
     * next app launch) can resume it: OEMs kill background processes freely,
     * and without this the recognition stayed stopped until the user pressed
     * Start again.
     */
    fun getWasRunning(context: Context): Boolean {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_WAS_RUNNING, false)
    }

    fun setWasRunning(context: Context, running: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_WAS_RUNNING, running).apply()
    }

    // Legacy keys from before the mode rename (relay/listening ->
    // processor/microphone): read as a fallback, removed on the next save.
    private const val LEGACY_KEY_LISTEN_AUDIO_PORT = "listen_audio_port"
    private const val LEGACY_KEY_LISTEN_HTTP_PORT = "listen_http_port"

    /**
     * Operating mode. The app runs in exactly one mode at a time:
     *  - [PROCESSOR]: the model transcribes audio from sources and streams
     *    text to relay servers (the classic behavior);
     *  - [MICROPHONE]: the model is NOT used; the phone microphone is
     *    streamed raw to TCP receivers, with a small HTTP API for /stop
     *    and /error.
     * Selected in Settings; switching restarts the service.
     */
    enum class AppMode { PROCESSOR, MICROPHONE }

    /** Default mode: processor (audio processing). */
    val DEFAULT_APP_MODE = AppMode.PROCESSOR

    fun getAppMode(context: Context): AppMode {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val name = sp.getString(KEY_APP_MODE, null) ?: return DEFAULT_APP_MODE
        return try {
            AppMode.valueOf(name)
        } catch (_: Throwable) {
            // Legacy values persisted before the mode rename
            when (name) {
                "RELAY" -> AppMode.PROCESSOR
                "LISTENING" -> AppMode.MICROPHONE
                else -> DEFAULT_APP_MODE
            }
        }
    }

    fun setAppMode(context: Context, mode: AppMode) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_APP_MODE, mode.name).apply()
    }

    /**
     * Microphone mode: TCP port on which the captured microphone audio is
     * streamed to receivers (raw 16 kHz mono s16le PCM). Receivers connect
     * themselves. Defaults to 6001.
     */
    const val DEFAULT_MIC_AUDIO_PORT = 6001

    fun getMicAudioPort(context: Context): Int {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        // Fallback: pre-rename "listen_audio_port" key
        val v = if (sp.contains(KEY_MIC_AUDIO_PORT)) {
            sp.getInt(KEY_MIC_AUDIO_PORT, DEFAULT_MIC_AUDIO_PORT)
        } else {
            sp.getInt(LEGACY_KEY_LISTEN_AUDIO_PORT, DEFAULT_MIC_AUDIO_PORT)
        }
        return if (v in 1..65535) v else DEFAULT_MIC_AUDIO_PORT
    }

    fun setMicAudioPort(context: Context, port: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_MIC_AUDIO_PORT, port).remove(LEGACY_KEY_LISTEN_AUDIO_PORT).apply()
    }

    /**
     * Microphone mode: TCP port on which the app listens for HTTP API requests
     * (POST /start, /stop, /error, /do). Defaults to 8081.
     */
    const val DEFAULT_MIC_HTTP_PORT = 8081

    fun getMicHttpPort(context: Context): Int {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        // Fallback: pre-rename "listen_http_port" key
        val v = if (sp.contains(KEY_MIC_HTTP_PORT)) {
            sp.getInt(KEY_MIC_HTTP_PORT, DEFAULT_MIC_HTTP_PORT)
        } else {
            sp.getInt(LEGACY_KEY_LISTEN_HTTP_PORT, DEFAULT_MIC_HTTP_PORT)
        }
        return if (v in 1..65535) v else DEFAULT_MIC_HTTP_PORT
    }

    fun setMicHttpPort(context: Context, port: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_MIC_HTTP_PORT, port).remove(LEGACY_KEY_LISTEN_HTTP_PORT).apply()
    }

    /**
     * Playback volume level (0.05..1.0) for sounds the app generates:
     * "dialogue finished" and "error" tones in microphone mode. Default 1.0.
     */
    const val DEFAULT_VOLUME_LEVEL = 1.0

    fun getVolumeLevel(context: Context): Double {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = sp.getFloat(KEY_VOLUME_LEVEL, DEFAULT_VOLUME_LEVEL.toFloat()).toDouble()
        return if (v in 0.05..1.0) v else DEFAULT_VOLUME_LEVEL
    }

    fun setVolumeLevel(context: Context, level: Double) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_VOLUME_LEVEL, level.toFloat()).apply()
    }

    /**
     * Microphone capture gain (0.5..4.0, default 1.0 = off): multiplies the
     * amplitude of the samples captured from the phone microphone before they
     * are recognized (processor-mode phone-mic source) or streamed to the
     * receivers (microphone mode). Raises the effective sensitivity when the
     * device's mic path is quiet; Android/Flyme expose no hardware mic gain
     * to apps, so the boost is done in software.
     */
    const val MIN_MIC_GAIN = 0.5
    const val MAX_MIC_GAIN = 4.0
    const val DEFAULT_MIC_GAIN = 1.0

    fun getMicGain(context: Context): Double {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = sp.getFloat(KEY_MIC_GAIN, DEFAULT_MIC_GAIN.toFloat()).toDouble()
        return if (v in MIN_MIC_GAIN..MAX_MIC_GAIN) v else DEFAULT_MIC_GAIN
    }

    fun setMicGain(context: Context, gain: Double) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_MIC_GAIN, gain.toFloat()).apply()
    }

    /** Default silence pause (ms) after which an utterance line is closed. */
    const val DEFAULT_SILENCE_PAUSE_MS = 800

    /** Upper bound accepted from the Settings screen. */
    const val MAX_SILENCE_PAUSE_MS = 60000

    /**
     * When enabled, the phone's own microphone becomes an audio source (in
     * addition to the TCP sources configured in Settings): speech is captured
     * directly from the built-in mic, so no external mic-to-TCP software is
     * needed on the same phone. Off by default.
     */
    fun getUsePhoneMic(context: Context): Boolean {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return sp.getBoolean(KEY_USE_PHONE_MIC, false)
    }

    fun setUsePhoneMic(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_USE_PHONE_MIC, enabled).apply()
    }

    private const val KEY_END_DIALOGUE_TIMEOUT_S = "end_dialogue_timeout_s"

    /**
     * Idle timeout for an active text-relay dialogue, in seconds. If no new
     * recognized text arrives (and the server does not send POST /stop) within
     * this window, the dialogue is terminated locally. 0 disables the timeout.
     */
    const val DEFAULT_END_DIALOGUE_TIMEOUT_S = 60

    /** Upper bound accepted from the Settings screen. */
    const val MAX_END_DIALOGUE_TIMEOUT_S = 3600

    fun getEndDialogueTimeoutS(context: Context): Int {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = sp.getInt(KEY_END_DIALOGUE_TIMEOUT_S, DEFAULT_END_DIALOGUE_TIMEOUT_S)
        return if (v in 0..MAX_END_DIALOGUE_TIMEOUT_S) v else DEFAULT_END_DIALOGUE_TIMEOUT_S
    }

    fun setEndDialogueTimeoutS(context: Context, seconds: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_END_DIALOGUE_TIMEOUT_S, seconds).apply()
    }

    /** Default HTTP port for text-relay servers. */
    const val DEFAULT_TEXT_SERVER_PORT = 80

    private const val KEY_STOP_CALLBACK_PORT = "stop_callback_port"

    /**
     * Default local port on which the app listens for POST /stop?id={dialogueId}
     * callbacks from text-relay servers. The server side must POST to
     * http://<phone-ip>:<port>/stop?id=<dialogueId>. Configurable in Settings;
     * the listener runs only while recognition is active.
     */
    const val DEFAULT_STOP_CALLBACK_PORT = 8080

    fun getStopCallbackPort(context: Context): Int {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = sp.getInt(KEY_STOP_CALLBACK_PORT, DEFAULT_STOP_CALLBACK_PORT)
        return if (v in 1..65535) v else DEFAULT_STOP_CALLBACK_PORT
    }

    fun setStopCallbackPort(context: Context, port: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_STOP_CALLBACK_PORT, port).apply()
    }

    fun defaultModelDir(context: Context): String {
        val ext = context.getExternalFilesDir(null)
        return File(ext, "model").absolutePath
    }

    fun getModelPath(context: Context): String {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return sp.getString(KEY_MODEL_PATH, null) ?: defaultModelDir(context)
    }

    fun setModelPath(context: Context, path: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODEL_PATH, path.trim()).apply()
    }

    /**
     * Silence pause (ms) after which an utterance line is closed; 0 disables
     * segmentation. Out-of-range stored values fall back to the default.
     */
    fun getSilencePauseMs(context: Context): Int {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val v = sp.getInt(KEY_SILENCE_PAUSE_MS, DEFAULT_SILENCE_PAUSE_MS)
        return if (v in 0..MAX_SILENCE_PAUSE_MS) v else DEFAULT_SILENCE_PAUSE_MS
    }

    fun setSilencePauseMs(context: Context, ms: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_SILENCE_PAUSE_MS, ms).apply()
    }

    fun getSources(context: Context): MutableList<AudioSource> {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_SOURCES, null) ?: return mutableListOf()
        val out = mutableListOf<AudioSource>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val host = o.optString("host", "").trim()
                val port = o.optInt("port", 6000)
                val ctrlHost = o.optString("controlHost", "").trim().ifEmpty { null }
                val ctrlPort = o.optInt("controlPort", 0).takeIf { it in 1..65535 }
                // Deactivated sources are kept in the list but skipped by the
                // service; missing key (older saves) = active.
                val enabled = o.optBoolean("enabled", true)
                if (host.isNotEmpty()) {
                    out.add(AudioSource(host, port, ctrlHost, ctrlPort, enabled))
                }
            }
        } catch (_: Throwable) {
            // fallback: legacy "host:port" lines
            for (line in raw.lines()) {
                val parts = line.trim().split(":")
                if (parts.size >= 2) {
                    val h = parts[0].trim()
                    val p = parts[1].trim().toIntOrNull() ?: 6000
                    if (h.isNotEmpty()) out.add(AudioSource(h, p))
                }
            }
        }
        return out
    }

    fun saveSources(context: Context, sources: List<AudioSource>) {
        val arr = JSONArray()
        for (s in sources) {
            val o = JSONObject()
            o.put("host", s.host)
            o.put("port", s.port)
            o.put("enabled", s.enabled)
            if (s.hasControl()) {
                o.put("controlHost", s.controlHost)
                o.put("controlPort", s.controlPort)
            }
            arr.put(o)
        }
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_SOURCES, arr.toString()).apply()
    }

    fun getTextServers(context: Context): MutableList<TextServer> {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_TEXT_SERVERS, null) ?: return mutableListOf()
        val out = mutableListOf<TextServer>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val host = o.optString("host", "").trim()
                val port = o.optInt("port", DEFAULT_TEXT_SERVER_PORT)
                val words = mutableListOf<String>()
                val wa = o.optJSONArray("codeWords")
                if (wa != null) {
                    for (j in 0 until wa.length()) {
                        val w = wa.optString(j, "").trim()
                        if (w.isNotEmpty()) words.add(w)
                    }
                }
                val stops = mutableListOf<String>()
                val sa = o.optJSONArray("stopWords")
                if (sa != null) {
                    for (j in 0 until sa.length()) {
                        val w = sa.optString(j, "").trim()
                        if (w.isNotEmpty()) stops.add(w)
                    }
                }
                if (host.isNotEmpty() && words.isNotEmpty()) out.add(TextServer(host, port, words, stops))
            }
        } catch (_: Throwable) {
            // corrupted settings: start with an empty list
        }
        return out
    }

    fun saveTextServers(context: Context, servers: List<TextServer>) {
        val arr = JSONArray()
        for (s in servers) {
            val o = JSONObject()
            o.put("host", s.host)
            o.put("port", s.port)
            val wa = JSONArray()
            for (w in s.codeWords) wa.put(w)
            o.put("codeWords", wa)
            val sa = JSONArray()
            for (w in s.stopWords) sa.put(w)
            o.put("stopWords", sa)
            arr.put(o)
        }
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_TEXT_SERVERS, arr.toString()).apply()
    }
}
