package net.sletov.gigaamvoicerelay

/**
 * A TCP audio source (raw PCM s16le mono 16 kHz pushed by a remote host).
 *
 * Optionally a control endpoint ([controlHost]:[controlPort]) can be
 * configured: when set, the app forwards API requests received for the
 * dialogue this source feeds to `http://controlHost:controlPort/stop` and
 * `.../error` (POST), so the control host can react to dialogue events.
 */
data class AudioSource(
    val host: String,
    val port: Int,
    val controlHost: String? = null,
    val controlPort: Int? = null,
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
