package net.sletov.gigaamvoicerelay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object Prefs {
    private const val FILE = "gigaam_prefs"
    private const val KEY_SOURCES = "sources_json"
    private const val KEY_MODEL_PATH = "model_path"
    private const val KEY_SILENCE_PAUSE_MS = "silence_pause_ms"
    private const val KEY_TEXT_SERVERS = "text_servers_json"
    private const val KEY_USE_PHONE_MIC = "use_phone_mic"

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
                if (host.isNotEmpty()) out.add(AudioSource(host, port))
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
