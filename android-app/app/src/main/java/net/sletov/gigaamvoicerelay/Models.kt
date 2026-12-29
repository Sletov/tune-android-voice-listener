package net.sletov.gigaamvoicerelay

data class AudioSource(
    val host: String,
    val port: Int,
    val enabled: Boolean = true
) {
    fun key() = "$host:$port"
    override fun toString(): String = key()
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
