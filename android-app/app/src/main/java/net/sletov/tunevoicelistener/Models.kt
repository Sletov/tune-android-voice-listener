package net.sletov.tunevoicelistener

/**
 * A TCP audio source (raw PCM s16le mono 16 kHz pushed by a remote host).
 *
 * Optionally a control endpoint ([controlHost]:[controlPort]) can be
 * configured: when set, the app forwards the dialogue events to
 * `http://controlHost:controlPort/start`, `.../stop`, `.../error` and
 * `.../do` (POST) — /start when a dialogue fed by this source begins,
 * /stop and /error when the relay server ends it, /do when the server is
 * about to execute a mapped skill — so the control host can react to
 * dialogue events. The relay also stays silent for such dialogues: the
 * control host plays the sounds instead.
 *
 * [enabled] deactivates a source without removing it: a deactivated source
 * stays in the configured list (shown faded in Settings) but the service does
 * not connect to it and does not recognize its audio until it is activated
 * again.
 */
data class AudioSource(
    val host: String,
    val port: Int,
    val controlHost: String? = null,
    val controlPort: Int? = null,
    /** Active (connected + recognized) vs. deactivated (kept, not used). */
    val enabled: Boolean = true
) {
    fun key() = "$host:$port"

    /** True when a control endpoint (host+port) is configured. */
    fun hasControl() = !controlHost.isNullOrBlank() && controlPort != null

    /** Settings-list display: "host:port" or "host:port -> ctrlHost:ctrlPort". */
    override fun toString(): String =
        if (hasControl()) "$host:$port -> $controlHost:$controlPort" else key()
}

data class TranscriptEvent(
    val source: String,
    val text: String,
    val isFinal: Boolean
)

/**
 * Remote text-relay server. When one of [codeWords] is recognized in the
 * transcript, a dialogue session is started on this server (POST /start) and
 * all recognized text is streamed to it (POST /text?id={dialogueId}) until the
 * server sends POST /stop?id={dialogueId} back to the app.
 *
 * While a dialogue is active, saying one of [codeWords] followed immediately
 * (only spaces/punctuation in between) by one of [stopWords] ends the dialogue
 * locally, exactly like the server's POST /stop; the phrase containing the
 * stop word is not sent to the server.
 */
data class TextServer(
    val host: String,
    val port: Int,
    val codeWords: List<String>,
    val stopWords: List<String> = emptyList()
) {
    fun key() = "$host:$port"
    override fun toString(): String = buildString {
        append("${key()} -> ${codeWords.joinToString(", ")}")
        if (stopWords.isNotEmpty()) append(" [stop: ${stopWords.joinToString(", ")}]")
    }
}
