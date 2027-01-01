package net.sletov.tunevoicelistener

import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streams recognized text to configured relay servers.
 *
 * Protocol per server (host:port from Settings):
 *  - when a configured code word appears in the streaming recognition of the
 *    current utterance, POST /start (no body) is sent immediately ->
 *    response contains dialogueId (UUID);
 *  - while the dialogue is active, recognized words are streamed to the
 *    server via POST /text?id={id} as soon as they are complete (see
 *    onStreamDelta), without waiting for the utterance to be finalized;
 *    each chunk includes its trailing space so the server can accumulate
 *    the phrase with word separation; a word right after a code word is
 *    held back for one word so that the [code word][stop word] pattern
 *    can still suppress the whole phrase;
 *  - the finalized line then carries only the not-yet-streamed tail
 *    (processLine): the stop-word check runs on it as a fallback, and any
 *    remaining text (incl. the last word and punctuation) is sent with the
 *    phrase-end marker (?final=1 — even when the tail is empty, so the
 *    server always evaluates the accumulated phrase);
 *  - the dialogue ends when the server calls back POST /stop?id={id}
 *    (the app listens for that request on the configured stop-callback port,
 *    default 8080, while recognition is running);
 *  - while a dialogue is active, other code words are ignored, except for the
 *    stop-word pattern: a code word of the active dialogue followed
 *    immediately (only spaces/punctuation in between, no other words) by one
 *    of the server's stop words ends the dialogue locally, exactly like
 *    POST /stop, and the phrase containing the stop word is not sent; the
 *    server is additionally notified with POST /stop?id={dialogueId}
 *    (best effort, so it can release the dialogue).
 *
 * Duplicate text across sources is not processed: the same finalized line
 * recognized from two or more sources within [DEDUPE_WINDOW_MS] (compared
 * ignoring case and punctuation — one speech picked up by two microphones, or
 * one stream fed to two sources) is an echo, not a command: the first copy is
 * processed as usual, every later copy from another source within the window
 * is dropped (see [registerLineOrDuplicateSource]). The word-by-word stream
 * is echo-suppressed the same way: only the active dialogue's owner (the
 * source whose detection fired /start) streams its words to the server; the
 * other sources' words for the same utterance are dropped as echoes (see
 * [isEchoUtterance] and RecognitionService.processStreamWord).
 *
 * Every request is retried: on error up to 2 additional attempts with a 50 ms
 * delay; if all attempts fail, the dialogue with that server is terminated.
 *
 * Audio signals (R2-D2 style frequency warbles, shared engine [R2d2Sounds]
 * with microphone mode — the same event sounds the same in both modes):
 *  - code word detected: a deterministic sound computed from the detected
 *    code word itself (algorithm in [R2d2Sounds]: word -> hash -> PRNG ->
 *    blip sequence — exactly 3 blips, 150 ms apart, so every word always
 *    sounds the same and the blips never overlap; no per-word sound is
 *    hardcoded anywhere). The specs of
 *    all configured code words are precomputed when the text relay starts
 *    ([warmupCodeWordSounds]);
 *  - dialogue finished (server's POST /stop or a stop word): three
 *    ascending major triad tones;
 *  - dialogue terminated due to an error (/start or /text failed): three
 *    descending minor triad tones;
 *  - action start (server's POST /do, sent before executing a mapped
 *    skill): three ascending major triad tones; played on the device that
 *    captured the dialogue's audio — on this phone, or forwarded to the
 *    source's control host (see below).
 *
 * When the audio source feeding a dialogue has a control endpoint, the
 * dialogue events (/start, /stop, /error, /do) are forwarded to it and the
 * processor phone stays silent for that dialogue (the control host plays
 * the sounds instead); see [sourceHasControl] and [playSignalUnlessSourceControlled].
 */
class TextRelay(
    private val onStatus: (String) -> Unit = {},
    /**
     * Notified when a dialogue event must be forwarded to the source host that
     * feeds the dialogue. Arguments: the source key ("host:port"), the
     * endpoint ("start", "stop", "error" or "do") and — for "start" only — the
     * detected code word (null otherwise), so the control host can play the
     * word's sound (the microphone-mode device receives it as /start?word=...). The
     * callback owner (RecognitionService) maps the key to the source's
     * configured control port and performs the POST. Null = no forwarding.
     */
    private val onSourceControl: ((String, String, String?) -> Unit)? = null,
    /**
     * True when the audio source identified by [sourceKey] has a control
     * endpoint (controlHost:controlPort) configured. When it does, the
     * dialogue sounds are played by that control host (it receives the
     * forwarded /start, /stop, /error and /do), so the processor phone stays
     * silent for this dialogue instead of double-playing them. Default: never
     * (all sounds stay on the processor phone).
     */
    private val sourceHasControl: (String?) -> Boolean = { false },
    /**
     * Notified about the dialogue-circle lifecycle (ambient display feature).
     * Arguments: the [sourceKey] of the audio source feeding the dialogue and
     * the event — "show" when the dialogue started (code word recognized),
     * "word" when words of the dialogue are recognized (pulse), "hide" when
     * the dialogue ends (server /stop, stop word, error, timeout, local stop).
     * The callback owner (RecognitionService) routes the event to the device
     * that owns the source's audio (its control host, or the local UI for the
     * phone's own microphone). Null = no circle events.
     */
    private val onDialogueCircle: ((String?, String) -> Unit)? = null,
) {
    /** Playback volume for the generated signals (0.05..1.0), changeable live. */
    @Volatile private var volumeLevel: Double = 1.0

    /**
     * Held by the playback thread for the whole duration of a sound: all
     * signals queue up on it instead of mixing, so two sounds never
     * overlap — the next one starts only after the previous has finished
     * (plus R2d2Sounds' built-in 150 ms pause).
     */
    private val toneLock = Any()

    fun setVolumeLevel(level: Double) {
        volumeLevel = level.coerceIn(0.05, 1.0)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var servers: List<TextServer> = emptyList()

    /** Currently active dialogue, if any. Only one at a time (no other code words fire). */
    @Volatile private var activeDialogue: ActiveDialogue? = null

    /** [sourceKey] identifies the audio source ("host:port" or "mic") whose
     *  recognized speech started this dialogue; used to forward the dialogue
     *  events (/start on detection, inbound /stop, /error and /do) to the source's
     *  control port and to decide whether the dialogue sounds are played on
     *  the processor phone or left to the control host (see sourceHasControl). */
    private data class ActiveDialogue(val server: TextServer, val dialogueId: String, val sourceKey: String? = null)

    // Idle-timeout for the active dialogue: if no new text arrives within
    // endDialogueTimeoutMs (and the server does not send POST /stop), the
    // dialogue is terminated locally. 0 = disabled. Guarded by dialogueLock.
    @Volatile private var endDialogueTimeoutMs: Long = Prefs.DEFAULT_END_DIALOGUE_TIMEOUT_S * 1000L
    private val dialogueLock = Any()
    private var dialogueTimeoutJob: Job? = null

    // Sequential queue so lines are relayed to the server in recognition order.
    private val lineQueue = Channel<RelayItem>(Channel.UNLIMITED)
    private var consumerJob: Job? = null

    /** Queue entry: a finalized line (with the number of leading chars already
     *  streamed word-by-word) or a batch of streaming words. [sourceKey] on a
     *  line identifies the audio source it came from (dialogue bookkeeping). */
    private sealed class RelayItem {
        class Line(
            val text: String,
            val sent: Int,
            val sourceKey: String? = null,
            // true when the streaming check already fired /start for the
            // utterance this line finalizes (see processLine)
            val startFired: Boolean = false,
        ) : RelayItem()
        class Words(val text: String) : RelayItem()
    }

    // /start fired immediately when a code word was recognized — either in
    // the streaming text (see checkStream) or in the finalized line (the
    // fallback in processLine) — always through the tryFireStart gateway, so
    // only one /start is ever in flight. The finalized line that contained
    // the code word is relayed once this start completes. Guarded by startLock.
    private class PendingStart(val server: TextServer, val sourceKey: String?, val result: Deferred<String?>)
    private val startLock = Any()
    @Volatile private var pendingStart: PendingStart? = null

    // True once checkStream() fired a /start for the current utterance;
    // cleared by processLine() so the finalized line of the same utterance is
    // not detected (and /start not retried) a second time. Guarded by startLock.
    @Volatile private var streamDetected = false

    // Cross-source deduplication of finalized lines: the same text recognized
    // from two or more sources within DEDUPE_WINDOW_MS (compared ignoring case
    // and punctuation) is an echo of one speech, not a command — the first
    // copy is processed, later copies from other sources are dropped (see
    // [registerLineOrDuplicateSource]). Guarded by dedupeLock; entries are
    // appended in arrival order, so pruning only ever touches the front.
    private val dedupeLock = Any()
    private val recentLines = ArrayDeque<RecentLine>()

    /** One registered finalized line: the normalized [norm] text, the
     *  [sourceKey] that produced it and its arrival time (elapsedRealtime ms). */
    private data class RecentLine(val norm: String, val sourceKey: String?, val timeMs: Long)

    // Cross-source echo suppression of the word-by-word stream: the normalized
    // text of each source's current utterance, registered by the read loops as
    // recognition progresses (see [syncUtterance]/[clearUtterance]). Two
    // sources listening to the same speech transcribe the same words; only the
    // active dialogue's owner streams them, the other source's words are
    // dropped as echoes (see [isEchoUtterance]). Guarded by dedupeLock.
    private val utteranceNorms = HashMap<String, String>()

    // Inbound POST /stop listener: port is configurable and the listener is
    // started when recognition starts (Start button) and stopped when it stops.
    @Volatile private var stopCallbackPort: Int = Prefs.DEFAULT_STOP_CALLBACK_PORT
    @Volatile private var stopServer: StopCallbackServer? = null
    private val stopServerRunning = AtomicBoolean(false)

    fun setServers(list: List<TextServer>) {
        servers = list.toList()
    }

    /** Apply a new idle timeout (seconds, 0 = disabled) immediately. */
    fun setEndDialogueTimeout(seconds: Int) {
        val ms = seconds.toLong() * 1000L
        synchronized(dialogueLock) {
            endDialogueTimeoutMs = ms
            // re-arm so a change takes effect for the dialogue that is running
            activeDialogue?.let { armDialogueTimeoutLocked(it) }
        }
    }

    /** Start relaying finalized lines and streamed words (the /stop listener
     *  is started separately). */
    fun start() {
        if (consumerJob == null) {
            consumerJob = scope.launch {
                for (item in lineQueue) {
                    try {
                        when (item) {
                            is RelayItem.Line -> processLine(item.text, item.sent, item.sourceKey, item.startFired)
                            is RelayItem.Words -> processStreamWords(item.text)
                        }
                    } catch (e: Throwable) {
                        Log.e(TAG, "relay error", e)
                    }
                }
            }
        }
    }

    /** Start listening for POST /stop, POST /error and POST /do callbacks on
     *  the configured port. */
    fun startStopServer() {
        if (!stopServerRunning.compareAndSet(false, true)) return
        val port = stopCallbackPort
        val server = StopCallbackServer(
            port,
            { dialogueId -> handleStopCallback(dialogueId) },
            { handleErrorCallback() },
            { handleDoCallback() },
        )
        stopServer = server
        thread(name = "gigaam-stop-server", isDaemon = true) {
            try {
                server.start()
                DiagLog.log("stop callback server listening on port $port")
                Log.i(TAG, "stop callback server listening on port $port")
            } catch (e: Throwable) {
                DiagLog.log("stop callback server failed: ${Log.getStackTraceString(e)}")
                Log.e(TAG, "stop callback server failed", e)
                onStatus("stop callback server failed: ${e.message}")
                stopServerRunning.set(false)
                stopServer = null
            }
        }
    }

    /** Stop listening for POST /stop callbacks. */
    fun stopStopServer() {
        if (stopServerRunning.compareAndSet(true, false)) {
            stopServer?.stop()
            stopServer = null
        }
    }

    /** Apply a new stop-callback port; restarts the listener if it is running. */
    fun setStopCallbackPort(port: Int) {
        val old = stopCallbackPort
        stopCallbackPort = port
        if (old != port && stopServerRunning.get()) {
            stopStopServer()
            startStopServer()
        }
    }

    fun shutdown() {
        consumerJob?.cancel()
        consumerJob = null
        lineQueue.close()
        synchronized(dialogueLock) {
            dialogueTimeoutJob?.cancel()
            dialogueTimeoutJob = null
        }
        synchronized(startLock) {
            pendingStart = null
            streamDetected = false
        }
        stopStopServer()
        scope.coroutineContext[Job]?.cancel()
    }

    /** Called with every finalized transcript line. [streamedChars] is how
     *  many leading characters of the trimmed [line] were already streamed
     *  word-by-word via [onStreamDelta] (0 when nothing was streamed; the
     *  caller maps raw-utterance coordinates onto the trimmed line): only
     *  the remaining tail is sent to the server, so no word is delivered
     *  twice. The tail always carries the phrase-end marker (final=1) so
     *  the server can evaluate the accumulated phrase — even when the whole
     *  line was already streamed (empty tail). [sourceKey] identifies the
     *  audio source the line came from (dialogue bookkeeping: inbound /stop
     *  and /error are forwarded to its control port). Lines are deduplicated
     *  across sources: the same text (ignoring case and punctuation) from
     *  another source within [DEDUPE_WINDOW_MS] is an echo and is dropped.
     *  [startFired] tells the relay that the streaming check already fired
     *  /start for the utterance this line finalizes: the line must then
     *  never detect the code word again (one speech — one dialogue), even
     *  if the started dialogue already ended and the start guards were
     *  reset (e.g. by another source's line for the same speech). */
    fun onText(line: String, streamedChars: Int = 0, sourceKey: String? = null, startFired: Boolean = false) {
        val text = line.trim()
        if (text.isEmpty()) return
        val dupOf = registerLineOrDuplicateSource(text, sourceKey)
        if (dupOf != null) {
            Log.i(TAG, "duplicate text from ${sourceKey ?: "?"} ignored — same text already processed from $dupOf within ${DEDUPE_WINDOW_MS}ms: '$text'")
            return
        }
        val sent = streamedChars.coerceIn(0, text.length)
        if (sent >= text.length) {
            // Everything was already streamed word-by-word; still send the
            // phrase-end marker (empty body) so the server evaluates the
            // accumulated phrase.
            lineQueue.trySend(RelayItem.Line("", text.length, sourceKey, startFired))
            return
        }
        lineQueue.trySend(RelayItem.Line(text, sent, sourceKey, startFired))
    }

    /** Normalizes [text] for cross-source comparison: lowercased, letters and
     *  digits only (punctuation and other symbols are removed, runs of
     *  separators collapse to a single space). Returns "" when nothing
     *  comparable is left. */
    private fun normalizeForDedupe(text: String): String {
        val sb = StringBuilder(text.length)
        var pendingSpace = false
        for (ch in text.lowercase()) {
            if (ch.isLetterOrDigit()) {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                sb.append(ch)
            } else {
                pendingSpace = true
            }
        }
        return sb.toString()
    }

    /** Registers the finalized [line] from [sourceKey] for cross-source
     *  deduplication. If another source already produced the same text
     *  (normalized: ignoring case and punctuation) within [DEDUPE_WINDOW_MS],
     *  returns that source's key — the line is an echo and must not be
     *  processed. Otherwise registers the line and returns null. A line with
     *  nothing comparable (empty normalized text) is never a duplicate. */
    private fun registerLineOrDuplicateSource(line: String, sourceKey: String?): String? {
        val norm = normalizeForDedupe(line)
        if (norm.isEmpty()) return null
        val now = SystemClock.elapsedRealtime()
        synchronized(dedupeLock) {
            while (recentLines.isNotEmpty() && now - recentLines.first().timeMs > DEDUPE_WINDOW_MS) {
                recentLines.removeFirst()
            }
            for (e in recentLines) {
                if (e.norm == norm && e.sourceKey != sourceKey) return e.sourceKey
            }
            recentLines.addLast(RecentLine(norm, sourceKey, now))
            while (recentLines.size > DEDUPE_MAX_ENTRIES) recentLines.removeFirst()
            return null
        }
    }

    /** Called with each batch of newly recognized complete words of the
     *  current utterance (text up to and including the last space). The batch
     *  is relayed to the active dialogue immediately, without waiting for the
     *  utterance to be finalized. The caller (RecognitionService.readLoop)
     *  is responsible for the [code word][stop word] hold-back: it must not
     *  include a code word whose following word has not been resolved yet, so
     *  a phrase with a stop word is never sent. */
    fun onStreamDelta(delta: String) {
        if (delta.isEmpty()) return
        lineQueue.trySend(RelayItem.Words(delta))
    }

    // ---- helpers for the per-source streaming hold-back in the read loop ----

    /** True if [word] contains a configured code word. The read loop uses this
     *  to decide whether a newly completed word must be held back for one word
     *  (so a following stop word can still suppress the phrase). */
    fun containsCodeWord(word: String): Boolean = findCodeWordMatch(word) != null

    /** Server whose code word [word] contains, or null. Used to scope the
     *  hold-back to the code word of the dialogue that is starting/active. */
    fun codeWordServer(word: String): TextServer? = findCodeWordMatch(word)?.server

    /** Key of the active dialogue's server, or null if no dialogue is active.
     *  The read loop uses this to decide whether a code word must be held
     *  (the active server's code word, or any code word when no dialogue is
     *  active yet) or can be relayed as an ordinary word. */
    fun activeServerKey(): String? = activeDialogue?.server?.key()

    /** The [sourceKey] of the audio source that started the active dialogue
     *  (null if no dialogue is active). The read loops use it to decide who
     *  owns the dialogue's real-time word stream: only the owner streams its
     *  words to the server; the other sources' words for the same utterance
     *  are echoes of the same speech (see [isEchoUtterance]). */
    fun activeSourceKey(): String? = activeDialogue?.sourceKey

    /** Registers the current utterance text [raw] of [sourceKey] (normalized
     *  for comparison) for cross-source echo checking. Each read loop calls
     *  this as recognition progresses and [clearUtterance] when the utterance
     *  is finalized. */
    fun syncUtterance(sourceKey: String?, raw: String) {
        val key = sourceKey ?: return
        val norm = normalizeForDedupe(raw)
        synchronized(dedupeLock) { utteranceNorms[key] = norm }
    }

    /** Drops the registered utterance text of [sourceKey] (its utterance was
     *  finalized; the next utterance re-registers on its first partial). */
    fun clearUtterance(sourceKey: String?) {
        val key = sourceKey ?: return
        synchronized(dedupeLock) { utteranceNorms.remove(key) }
    }

    /** True when [sourceKey]'s current utterance ([mine] — the completed-word
     *  prefix being streamed) is an echo of the active dialogue owner's
     *  utterance: both transcribe the SAME speech (one speech picked up by
     *  two microphones), so the echo source's streamed words must not be sent
     *  to the server — the owner delivers them.
     *
     * The two normalized texts are compared by their FIRST word: the same
     * speech recognized by two sources starts with the same word (usually
     * the code word), while the following words may still differ slightly
     * (two microphones, two recognizers) — a full-text comparison would let
     * such near-identical echoes slip through and duplicate the stream. A
     * genuinely different utterance (a different first word, e.g. another
     * speaker without the code word) is NOT an echo and is streamed as usual.
     *
     * False when no dialogue is active, when [sourceKey] owns the dialogue
     * (the owner always streams), or when the owner has no utterance
     * registered yet (nothing to echo against). */
    fun isEchoUtterance(sourceKey: String?, mine: String): Boolean {
        val owner = activeSourceKey() ?: return false
        if (owner == sourceKey) return false
        val ownerNorm = synchronized(dedupeLock) { utteranceNorms[owner] }
        if (ownerNorm.isNullOrEmpty()) return false
        val myNorm = normalizeForDedupe(mine)
        if (myNorm.isEmpty()) return false
        return firstWord(myNorm) == firstWord(ownerNorm)
    }

    /** First word of a [normalizeForDedupe]-normalized text (words are
     *  space-separated; the text is guaranteed non-empty by callers). */
    private fun firstWord(norm: String): String {
        val sp = norm.indexOf(' ')
        return if (sp >= 0) norm.substring(0, sp) else norm
    }

    /** Returns the stop word if [nextWord] is one of [server]'s stop words
     *  following [heldCodeWord] (only spaces/punctuation in between), i.e. the
     *  [code word][stop word] pattern; otherwise null. The read loop uses this
     *  to resolve a held-back code word against the next recognized word. The
     *  two words are joined with a single space and checked with the same
     *  matcher used for finalized lines, so the semantics are identical. */
    fun stopWordFollows(server: TextServer, heldCodeWord: String, nextWord: String): String? {
        if (server.stopWords.isEmpty() || server.codeWords.isEmpty()) return null
        return findStopWordMatch(server, "$heldCodeWord $nextWord")
    }

    /**
     * Called from the read loop when the [code word][stop word] pattern was
     * detected word-by-word during streaming (the incremental StreamChecker
     * can miss it, e.g. with a separator longer than its overlap window).
     * Ends the dialogue exactly like a stop word found in the finalized
     * line: local end, "finished" signal, and best-effort POST /stop to the
     * server. Runs on the relay scope so the audio read loop is never
     * blocked (it may need to await an in-flight /start).
     */
    fun onStreamStopWord(server: TextServer, stop: String) {
        scope.launch {
            try {
                val pending = synchronized(startLock) { pendingStart }
                if (pending != null && pending.server === server) {
                    // /start for this very dialogue is still in flight (or
                    // just completed): wait for its result so the dialogue
                    // can be released properly.
                    val dialogueId = try {
                        pending.result.await()
                    } catch (_: Throwable) {
                        null // cancelled (e.g. recognition stopped)
                    }
                    synchronized(startLock) {
                        if (pendingStart === pending) pendingStart = null
                    }
                    if (dialogueId != null) {
                        finishByStopWord(server, dialogueId, stop, pending.sourceKey)
                    }
                    // on failure startDialogue() already played the error
                    // signal and the server has no dialogue to release
                } else {
                    val active = activeDialogue
                    if (active != null && active.server === server) {
                        finishByStopWord(server, active.dialogueId, stop, active.sourceKey)
                    }
                    // else: no dialogue with this server — nothing to finish
                }
            } finally {
                // The current utterance is poisoned (its finalized line will
                // not be relayed); make sure the next utterance can detect
                // code words again.
                synchronized(startLock) { streamDetected = false }
            }
        }
    }

    /** Stop-word ending of a dialogue: local end + "finished" signal (or its
     *  forwarding to the source's control host) + best-effort POST /stop to
     *  the server (shared by all stop-word paths). */
    private fun finishByStopWord(server: TextServer, dialogueId: String, stop: String, sourceKey: String?) {
        endDialogue("stop word '$stop' received after code word — dialogue with ${server.key()} finished (phrase not sent)")
        playSignalUnlessSourceControlled(Signal.DIALOGUE_DONE, sourceKey)
        onStatus("stop word '$stop' received — dialogue with ${server.key()} finished (phrase not sent)")
        notifyServerStop(server, dialogueId, stop)
    }

    /**
     * Relays a batch of newly completed streaming words to the active
     * dialogue. The read loop only enqueues words once a dialogue is active
     * (it holds them otherwise), so a missing active dialogue here means the
     * words belong to a /start that is still in flight or failed; they are
     * carried by the finalized line instead, so dropping is safe.
     */
    private suspend fun processStreamWords(text: String) {
        if (text.isBlank()) return
        val active = activeDialogue
        if (active == null) {
            Log.d(TAG, "stream words not relayed (no active dialogue): '${text.trim()}'")
            return
        }
        // New text arrived -> the idle-timeout window restarts.
        resetDialogueTimeout(active)
        // ambient display: words of the dialogue arrive -> smooth circle blink
        onDialogueCircle?.invoke(active.sourceKey, "word")
        sendText(active.server, active.dialogueId, text)
    }

    /** Result of [checkStream] for the current utterance's accumulated text. */
    enum class StreamCheckResult {
        /** Nothing happened; keep listening. */
        NONE,

        /** A code word was detected and POST /start was fired. */
        DIALOGUE_STARTED,

        /** A stop word was received: the active dialogue was ended locally
         *  (exactly like the server's POST /stop). The caller must not relay
         *  the finalized phrase that contained the stop word. */
        STOP_WORD_RECEIVED,
    }

    /**
     * Called with the accumulated text of the current (still in-progress)
     * utterance as it streams in:
     *  - if no dialogue is active and a configured code word appears,
     *    POST /start is fired immediately — without waiting for the utterance
     *    to be finalized (the finalized line itself is relayed via /text
     *    later, see processLine) -> [StreamCheckResult.DIALOGUE_STARTED];
     *  - if a dialogue is active and one of its code words is followed
     *    immediately (only spaces/punctuation in between, no other words) by
     *    one of the server's stop words, the dialogue is ended locally
     *    exactly like the server's POST /stop ->
     *    [StreamCheckResult.STOP_WORD_RECEIVED]; the phrase containing the
     *    stop word is not sent to the server;
     *  - otherwise [StreamCheckResult.NONE].
     *
     * The caller (RecognitionService.readLoop) must stop calling this method
     * for the current utterance once STOP_WORD_RECEIVED was returned and must
     * not relay that utterance's finalized line.
     *
     * For per-partial use prefer [newStreamChecker]: it feeds the same checks
     * only with the newly recognized delta (plus a bounded overlap tail), so
     * the work per partial does not grow with the utterance length.
     */
    fun checkStream(text: String): StreamCheckResult = checkText(text)

    /**
     * Per-utterance incremental streaming checker for the read loop.
     *
     * [check] is called with each newly recognized fragment (delta). Patterns
     * (code word / stop word) may straddle fragment boundaries, so the
     * checker keeps a bounded tail of the previously seen text — the longest
     * possible pattern span (code word + stop word + punctuation margin) —
     * and scans only `tail + delta`. This keeps the per-partial cost bounded
     * instead of rescanning the whole utterance on every partial.
     *
     * Not thread-safe: one checker per source read loop, like the read loop
     * itself. [reset] starts a new utterance.
     */
    inner class StreamChecker(private val sourceKey: String?) {
        private var tail = ""

        /**
         * Largest pattern span: code word + stop word + punctuation margin.
         * The tail must hold at least this many chars so a pattern straddling
         * the tail/delta boundary is still fully inside the scan window.
         */
        private fun overlapChars(): Int {
            var ov = 0
            for (s in servers) {
                var code = 0
                var stop = 0
                for (w in s.codeWords) code = maxOf(code, w.length)
                for (w in s.stopWords) stop = maxOf(stop, w.length)
                ov = maxOf(ov, code + stop)
            }
            return ov + 32 // punctuation margin between code word and stop word
        }

        fun check(delta: String): StreamCheckResult {
            if (delta.isEmpty()) return StreamCheckResult.NONE
            val ov = overlapChars()
            val from = (tail.length - ov).coerceAtLeast(0)
            val window = if (from > 0) tail.substring(from) + delta else tail + delta
            val res = checkText(window, sourceKey)
            tail = if (window.length > ov) window.substring(window.length - ov) else window
            return res
        }

        fun reset() {
            tail = ""
        }
    }

    fun newStreamChecker(sourceKey: String? = null): StreamChecker = StreamChecker(sourceKey)

    /** Core streaming check on [text] (see [checkStream]). [sourceKey] is
     *  recorded on the dialogue started by this check. */
    private fun checkText(text: String, sourceKey: String? = null): StreamCheckResult {
        val active: ActiveDialogue?
        val stop: String?
        val match: CodeWordMatch?
        synchronized(startLock) {
            active = activeDialogue
            if (active != null) {
                // Dialogue in progress: only the stop-word pattern matters.
                stop = findStopWordMatch(active.server, text)
                match = null
            } else {
                stop = null
                val m = findCodeWordMatch(text)
                // Fire /start through the single gateway: it acquires the one
                // dialogue slot atomically, so a code word recognized while
                // another source's dialogue is active or its /start is in
                // flight never fires a second /start (only the first code word
                // wins; match stays null when the slot is taken). A stop word
                // in the same utterance is handled when the line is finalized
                // (see processLine's pending branch).
                match = if (m != null && tryFireStartLocked(m.server, sourceKey) != null) m else null
            }
        }
        if (active != null) {
            if (stop != null) {
                Log.i(TAG, "stop word '$stop' received after code word (streaming) — dialogue with ${active.server.key()} finished")
                // The /start that made this dialogue active (if any) is done;
                // clear its pending state so the next utterance can detect
                // code words again and processLine does not relay into a
                // finished dialogue.
                synchronized(startLock) {
                    pendingStart = null
                    streamDetected = false
                }
                endDialogue("stop word '$stop' received — dialogue with ${active.server.key()} finished (phrase not sent)")
                playSignalUnlessSourceControlled(Signal.DIALOGUE_DONE, active.sourceKey)
                onStatus("stop word '$stop' received — dialogue with ${active.server.key()} finished (phrase not sent)")
                notifyServerStop(active.server, active.dialogueId, stop)
                return StreamCheckResult.STOP_WORD_RECEIVED
            }
            return StreamCheckResult.NONE
        }
        if (match != null) {
            Log.i(TAG, "code word '${match.word}' detected (streaming) -> ${match.server.key()}")
            // tell the source's control endpoint that a dialogue is starting
            // (it plays the start sound there); the processor phone stays
            // silent when the source has a control host
            // (see playSignalUnlessSourceControlled)
            playSignalUnlessSourceControlled(Signal.CODE_WORD, sourceKey, match.word) // requirement 7
            onStatus("code word '${match.word}' detected, starting dialogue with ${match.server.key()}")
            return StreamCheckResult.DIALOGUE_STARTED
        }
        return StreamCheckResult.NONE
    }

    private suspend fun processLine(line: String, sent: Int, sourceKey: String? = null, startFired: Boolean = false) {
        // The first [sent] characters of [line] were already streamed to the
        // server word-by-word (see onStreamDelta); only the remaining tail is
        // sent here. Stop/code-word checks still run on the full line as the
        // authoritative pass (a streaming tail-overlap miss must not leak a
        // stop-word phrase).
        val tail = line.substring(sent.coerceIn(0, line.length)).trim()
        val active = activeDialogue
        if (active != null) {
            // Stop word: a code word of the current dialogue followed
            // immediately (only spaces/punctuation in between) by one of the
            // server's stop words ends the dialogue exactly like the server's
            // POST /stop; the phrase containing the stop word is NOT sent.
            val stop = findStopWordMatch(active.server, line)
            if (stop != null) {
                Log.i(TAG, "stop word '$stop' received after code word — dialogue with ${active.server.key()} finished")
                endDialogue("stop word '$stop' received — dialogue with ${active.server.key()} finished (phrase not sent)")
                playSignalUnlessSourceControlled(Signal.DIALOGUE_DONE, active.sourceKey)
                notifyServerStop(active.server, active.dialogueId, stop)
                return
            }
            // Dialogue in progress: relay the tail to the same server,
            // ignoring any code words (requirement 5).
            // New text arrived -> the idle-timeout window restarts.
            resetDialogueTimeout(active)
            // If a streaming /start for this utterance already completed,
            // its pending state is done — clean it up.
            synchronized(startLock) {
                if (pendingStart != null) {
                    pendingStart = null
                    streamDetected = false
                }
            }
            // The tail is the phrase's last chunk: mark the phrase end
            // (possibly with an empty body when everything was streamed).
            sendText(active.server, active.dialogueId, tail, final = true, sourceKey = active.sourceKey)
            return
        }
        // Read (do not clear yet) the pending streaming /start: it is cleared
        // only after the result arrives, so checkCodeWord() cannot fire a
        // duplicate /start while we are waiting.
        var pending = synchronized(startLock) { pendingStart }
        if (pending == null) {
            // Fallback: the code word only became visible in the finalized line
            // (e.g. it arrived in the flush tail, after the last partial).
            // Skipped when [startFired]: this very utterance already fired
            // /start through the streaming check. Its guards
            // (pendingStart/streamDetected) may have been reset meanwhile —
            // e.g. another source's line for the same speech consumed the
            // pending start, or the started dialogue already ended via the
            // server's /stop — but the finalized line of the same utterance
            // must still NOT detect the code word again: one speech opens
            // one dialogue, never two.
            val streamFired = synchronized(startLock) {
                val f = streamDetected
                streamDetected = false
                f
            }
            if (!streamFired && !startFired) {
                val match = findCodeWordMatch(line)
                if (match != null) {
                    // Acquire the single dialogue slot through the same gateway
                    // as the streaming detection: if another source's code word
                    // already started (or is starting) a dialogue, this one must
                    // NOT fire a second /start — only the first code word wins.
                    pending = tryFireStart(match.server, sourceKey)
                    if (pending == null) {
                        Log.i(TAG, "code word '${match.word}' detected but a dialogue is already active/starting — ignored (only one dialogue at a time)")
                        return
                    }
                    Log.i(TAG, "code word '${match.word}' detected -> ${match.server.key()}")
                    // tell the source's control endpoint that a dialogue is
                    // starting (it plays the start sound there); the processor
                    // phone stays silent when the source has a control host
                    // (see playSignalUnlessSourceControlled)
                    playSignalUnlessSourceControlled(Signal.CODE_WORD, sourceKey, match.word) // requirement 7
                    onStatus("code word '${match.word}' detected, starting dialogue with ${match.server.key()}")
                }
            } else if (!streamFired && startFired && findCodeWordMatch(line) != null) {
                // observability (diag.log): the finalized line carries the code
                // word, but this utterance already fired /start through the
                // streaming check — re-detection is suppressed on purpose
                DiagLog.log("code word re-detection skipped ($sourceKey): /start already fired for this utterance via the streaming check")
            }
        }
        if (pending != null) {
            // Stop word right after the code word that started this very
            // dialogue (/start was still in flight when the line was
            // finalized): do NOT send the phrase; end the dialogue exactly
            // like the server's POST /stop.
            val stop = findStopWordMatch(pending.server, line)
            if (stop != null) {
                val dialogueId = try {
                    pending.result.await()
                } catch (_: Throwable) {
                    null // cancelled (e.g. recognition stopped)
                }
                synchronized(startLock) {
                    if (pendingStart === pending) pendingStart = null
                    streamDetected = false
                }
                Log.i(TAG, "stop word '$stop' received after code word — dialogue with ${pending.server.key()} finished (phrase not sent)")
                endDialogue("stop word '$stop' received — dialogue with ${pending.server.key()} finished (phrase not sent)")
                // the "finished" signal and the server notification only if
                // the dialogue really started; a failed /start already played
                // the error signal and the server has no dialogue to release
                if (dialogueId != null) {
                    playSignalUnlessSourceControlled(Signal.DIALOGUE_DONE, pending.sourceKey)
                    notifyServerStop(pending.server, dialogueId, stop)
                }
                return
            }
            // /start was already fired when the code word appeared in the
            // streaming text; wait for its result, then relay the tail.
            val dialogueId = try {
                pending.result.await()
            } catch (_: Throwable) {
                null // cancelled (e.g. recognition stopped)
            }
            synchronized(startLock) {
                if (pendingStart === pending) pendingStart = null
                streamDetected = false
            }
            if (dialogueId != null) {
                // last chunk of the phrase -> phrase-end marker (may be an
                // empty body when the whole line was already streamed)
                sendText(pending.server, dialogueId, tail, final = true, sourceKey = pending.sourceKey)
            }
            // on failure startDialogue() already played the error signal
            return
        }
    }

    private data class CodeWordMatch(val server: TextServer, val word: String)

    private fun findCodeWordMatch(line: String): CodeWordMatch? {
        for (server in servers) {
            for (word in server.codeWords) {
                if (word.isNotEmpty() && line.contains(word, ignoreCase = true)) {
                    return CodeWordMatch(server, word)
                }
            }
        }
        return null
    }

    /**
     * Stop-word check for an ongoing dialogue with [server]: looks for one of
     * the server's code words followed immediately by one of the server's stop
     * words. Only spaces and punctuation (any non-letter, non-digit character)
     * may stand between them — other words in between invalidate the match.
     * Returns the matched stop word, or null.
     */
    private fun findStopWordMatch(server: TextServer, line: String): String? {
        if (server.stopWords.isEmpty() || server.codeWords.isEmpty()) return null
        for (code in server.codeWords) {
            if (code.isEmpty()) continue
            var from = 0
            while (from <= line.length) {
                val codeIdx = line.indexOf(code, ignoreCase = true, startIndex = from)
                if (codeIdx < 0) break
                var i = codeIdx + code.length
                // skip the allowed separators between code word and stop word
                while (i < line.length && !line[i].isLetterOrDigit()) i++
                for (stop in server.stopWords) {
                    if (stop.isNotEmpty() &&
                        line.startsWith(stop, ignoreCase = true, startIndex = i)
                    ) {
                        return stop
                    }
                }
                from = codeIdx + 1 // allow overlapping occurrences
            }
        }
        return null
    }

    /**
     * The single gateway for starting dialogues. Atomically acquires the one
     * dialogue slot (under [startLock]) and, if it is free, fires POST /start
     * for [server] on its own coroutine — the caller is never blocked by the
     * request. Both start paths go through it: the streaming detection in
     * [checkText] and the finalized-line fallback in [processLine]. When two
     * sources speak the code word at the same time, only the first /start to
     * acquire the slot is fired; the loser gets null and must not start a
     * second dialogue.
     *
     * Returns the registered [PendingStart], or null if a dialogue is already
     * active or a /start is already in flight.
     */
    private fun tryFireStart(server: TextServer, sourceKey: String?): PendingStart? =
        synchronized(startLock) { tryFireStartLocked(server, sourceKey) }

    /** Caller must hold startLock. */
    private fun tryFireStartLocked(server: TextServer, sourceKey: String?): PendingStart? {
        if (activeDialogue != null || pendingStart != null) return null
        val pending = PendingStart(server, sourceKey, scope.async {
            val dialogueId = startDialogue(server, sourceKey)
            if (dialogueId != null) {
                // A cancelled start (recognition stopped) must not resurrect a
                // dialogue; the check runs outside the critical section.
                val cancelled = coroutineContext[Job]?.isActive == false
                var registered = false
                synchronized(dialogueLock) {
                    // Guarded registration: the slot may have been taken while
                    // this /start was in flight (e.g. recognition was stopped
                    // and a new code word fired), so the new dialogue must not
                    // silently overwrite an active one — it is released on the
                    // server instead of being orphaned.
                    if (activeDialogue == null && !cancelled) {
                        val dialogue = ActiveDialogue(server, dialogueId, sourceKey)
                        activeDialogue = dialogue
                        armDialogueTimeoutLocked(dialogue)
                        registered = true
                    }
                }
                if (registered) {
                    Log.i(TAG, "dialogue ${dialogueId.take(8)}… started with ${server.key()}")
                    onStatus("dialogue ${dialogueId.take(8)}… started with ${server.key()}")
                    // ambient display: the circle appears on the device whose
                    // audio source feeds this dialogue
                    onDialogueCircle?.invoke(sourceKey, "show")
                } else {
                    Log.w(TAG, "dialogue ${dialogueId.take(8)}… with ${server.key()} not registered (slot taken or start cancelled) — releasing it on the server")
                    scope.launch {
                        postWithRetry { httpPost(server, "/stop?id=$dialogueId", null) }
                    }
                }
            }
            dialogueId
        })
        pendingStart = pending
        streamDetected = true
        return pending
    }

    /**
     * POST /start with retries; on success registers the dialogue as active
     * (caller must hold no lock — registration happens here). Returns the
     * dialogueId, or null if the request failed after all attempts (in which
     * case the error signal is played here, unless the source feeding the
     * dialogue has a control endpoint — see [sourceKey]).
     */
    private suspend fun startDialogue(server: TextServer, sourceKey: String?): String? {
        val dialogueId = postWithRetry {
            val body = httpPost(server, "/start", null) ?: return@postWithRetry null
            parseDialogueId(body)
        }
        if (dialogueId == null) {
            Log.w(TAG, "dialogue with ${server.key()} not started: POST /start failed")
            onStatus("dialogue with ${server.key()} not started: POST /start failed")
            playSignalUnlessSourceControlled(Signal.DIALOGUE_ERROR, sourceKey)
        }
        return dialogueId
    }

    /** POSTs a text chunk to /text?id={dialogueId}. The server accumulates
     *  the chunks of a phrase; [final] marks the end of the phrase
     *  (?final=1) — the server then matches the accumulated text against
     *  its code-phrase mapping (even with an empty body). [sourceKey] is the
     *  audio source feeding the dialogue (for sound suppression). */
    private suspend fun sendText(server: TextServer, dialogueId: String, text: String, final: Boolean = false, sourceKey: String? = null) {
        val path = "/text?id=$dialogueId" + if (final) "&final=1" else ""
        val ok = postWithRetry {
            httpPost(server, path, text) != null
        } == true
        if (!ok) {
            endDialogue("POST /text failed after retries — dialogue with ${server.key()} terminated")
            playSignalUnlessSourceControlled(Signal.DIALOGUE_ERROR, sourceKey)
        }
    }

    /**
     * Notifies the relay server that the dialogue was interrupted by a stop
     * word: POST /stop?id={dialogueId} on the server's host:port (the same
     * endpoint shape the server uses to end a dialogue with the app). The
     * dialogue is already finished locally at this point, so this is best
     * effort: the request uses the usual retry policy, but failures are only
     * logged (no error signal, the dialogue stays finished).
     */
    private fun notifyServerStop(server: TextServer, dialogueId: String, stop: String) {
        scope.launch {
            val ok = postWithRetry {
                httpPost(server, "/stop?id=$dialogueId", null) != null
            } == true
            if (ok) {
                Log.i(TAG, "POST /stop?id=${dialogueId.take(8)}… sent to ${server.key()} (stop word '$stop')")
            } else {
                Log.w(TAG, "failed to notify ${server.key()} about stop word '$stop' (POST /stop)")
            }
        }
    }

    /** 1 attempt + 2 retries with 50 ms delay (requirement 6). */
    private suspend fun <T> postWithRetry(block: suspend () -> T?): T? {
        repeat(MAX_ATTEMPTS) { attempt ->
            val result = try {
                block()
            } catch (e: Throwable) {
                Log.w(TAG, "request attempt ${attempt + 1} error: ${e.message}")
                null
            }
            if (result != null) return result
            if (attempt < MAX_ATTEMPTS - 1) delay(RETRY_DELAY_MS)
        }
        Log.w(TAG, "request failed after $MAX_ATTEMPTS attempts")
        return null
    }

    private fun httpPost(server: TextServer, path: String, body: String?): String? {
        val url = URL("http://${server.host}:${server.port}$path")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "POST ${server.key()}$path -> HTTP $code")
                return null
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Response may be a raw UUID or JSON with a "dialogueId" field. */
    private fun parseDialogueId(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        return try {
            val o = JSONObject(trimmed)
            o.optString("dialogueId", "").trim().ifEmpty { null }
        } catch (_: Throwable) {
            trimmed // plain UUID string
        }
    }

    /** Inbound POST /stop?id={dialogueId} from the relay server. Ends the
     *  dialogue and forwards /stop to the source host that feeds it (when the
     *  source has a control port configured). */
    private fun handleStopCallback(dialogueId: String) {
        val active = activeDialogue
        if (active == null) {
            Log.i(TAG, "stop callback for unknown dialogue $dialogueId — ignored")
            return
        }
        if (!active.dialogueId.equals(dialogueId, ignoreCase = true)) {
            Log.i(TAG, "stop callback id mismatch — ignored")
            return
        }
        endDialogue("server sent POST /stop — dialogue with ${active.server.key()} finished")
        // plays the "finished" sound on the processor phone, or forwards
        // /stop to the source's control host when it has one (the control
        // host plays it)
        playSignalUnlessSourceControlled(Signal.DIALOGUE_DONE, active.sourceKey)
    }

    /** Inbound POST /error: forwarded to the source host that feeds the
     *  active dialogue (when the source has a control port configured). */
    private fun handleErrorCallback() {
        val active = activeDialogue
        if (active == null) {
            Log.i(TAG, "error callback with no active dialogue — ignored")
            return
        }
        forwardSourceControl(active.sourceKey, "error")
    }

    /**
     * Inbound POST /do from the relay server: the server is about to execute
     * a skill (a mapped code phrase was recognized). Plays the "action
     * start" sound on the device where the dialogue's audio was captured:
     * on this phone when the source is local (e.g. the phone's own mic),
     * otherwise /do is forwarded to the source's control host — a
     * microphone-mode device plays the sound there (same mechanism as the
     * other dialogue signals, see [playSignalUnlessSourceControlled]).
     */
    private fun handleDoCallback() {
        val sourceKey = activeDialogue?.sourceKey
        if (sourceKey == null) {
            // No active dialogue (e.g. it ended right before /do arrived):
            // play the sound on this phone.
            Log.i(TAG, "do callback with no active dialogue — playing action-start sound locally")
            playSignal(Signal.ACTION_START)
            return
        }
        playSignalUnlessSourceControlled(Signal.ACTION_START, sourceKey)
    }

    private fun forwardSourceControl(sourceKey: String?, endpoint: String, codeWord: String? = null) {
        val cb = onSourceControl ?: return
        val key = sourceKey ?: return
        try {
            cb(key, endpoint, codeWord)
        } catch (e: Throwable) {
            Log.w(TAG, "source-control forward failed ($key $endpoint): ${e.message}")
        }
    }

    private fun endDialogue(reason: String) {
        synchronized(dialogueLock) { endDialogueLocked(reason) }
    }

    /** Caller must hold dialogueLock. */
    private fun endDialogueLocked(reason: String) {
        val active = activeDialogue ?: return
        activeDialogue = null
        dialogueTimeoutJob?.cancel()
        dialogueTimeoutJob = null
        // the registered utterance texts belonged to the finished dialogue's
        // stream; the next dialogue re-registers them on its first partial
        synchronized(dedupeLock) { utteranceNorms.clear() }
        Log.i(TAG, reason)
        onStatus(reason)
        // ambient display: the circle disappears with the dialogue
        onDialogueCircle?.invoke(active.sourceKey, "hide")
    }

    /** Restart the idle-timeout countdown because new text arrived. */
    private fun resetDialogueTimeout(dialogue: ActiveDialogue) {
        synchronized(dialogueLock) {
            if (activeDialogue === dialogue) armDialogueTimeoutLocked(dialogue)
        }
    }

    /**
     * (Re)start the idle-timeout countdown for [dialogue]: after
     * endDialogueTimeoutMs without new text (and without POST /stop from the
     * server) the dialogue is terminated locally. 0 disables the timeout.
     * Caller must hold dialogueLock.
     */
    private fun armDialogueTimeoutLocked(dialogue: ActiveDialogue) {
        dialogueTimeoutJob?.cancel()
        dialogueTimeoutJob = null
        val timeoutMs = endDialogueTimeoutMs
        if (timeoutMs <= 0L) return
        dialogueTimeoutJob = scope.launch {
            delay(timeoutMs)
            synchronized(dialogueLock) {
                if (activeDialogue === dialogue) {
                    endDialogueLocked(
                        "no new text for ${timeoutMs / 1000}s — dialogue with ${dialogue.server.key()} terminated (endDialogueTimeout)"
                    )
                }
            }
        }
    }

    /** Is a dialogue currently active? (used for UI/status hints) */
    fun isDialogueActive(): Boolean = activeDialogue != null

    /** End the active dialogue without waiting for the server's POST /stop (e.g. recognition stopped). */
    fun stopDialogue() {
        val pending = synchronized(startLock) {
            val p = pendingStart
            pendingStart = null
            streamDetected = false
            p
        }
        pending?.result?.cancel()
        endDialogue("dialogue stopped locally")
    }

    /** Audio signals played by [playSignal]; each is a distinct R2-D2 style sequence. */
    private enum class Signal {
        /** Code word detected: a pair of rising "boop-boop" warbles. */
        CODE_WORD,

        /** Dialogue finished successfully (server sent POST /stop): a rising three-step chirp run. */
        DIALOGUE_DONE,

        /** Dialogue terminated due to an error (/start or /text failed): a descending wail. */
        DIALOGUE_ERROR,

        /** Action start (server's POST /do before executing a skill): three ascending major triad tones. */
        ACTION_START
    }

    /**
     * Deterministic code-word sound specs, keyed by the normalized word.
     * Precomputed for all configured code words when the text relay starts
     * ([warmupCodeWordSounds]); computed on demand for any other word. The
     * algorithm lives in [R2d2Sounds] and is shared with microphone mode, so
     * the same word sounds the same everywhere.
     */
    private val soundSpecs = ConcurrentHashMap<String, R2d2Sounds.Spec>()

    /**
     * Precomputes the R2-D2 sound specs of all configured code words — called
     * when the text relay starts (and whenever the server list changes), so the
     * sound of a code word is ready the moment it is detected. The specs are
     * pure deterministic computations (word -> hash -> PRNG -> blips), so
     * warming up only caches them and validates the words.
     */
    fun warmupCodeWordSounds() {
        val words = servers.flatMap { it.codeWords }.distinct()
        for (w in words) codeWordSpec(w)
        Log.i(TAG, "code-word sounds warmed up: ${words.size} word(s)")
        DiagLog.vlog("code-word sounds warmed up: ${words.size} word(s)")
    }

    /** The (cached) sound spec of [word]; computed with the shared algorithm. */
    private fun codeWordSpec(word: String): R2d2Sounds.Spec =
        soundSpecs.getOrPut(R2d2Sounds.normalize(word)) {
            val s = R2d2Sounds.spec(word)
            val desc = "code-word sound: '$word' -> ${s.blips.size} blips, gap ${s.gapMs}ms"
            Log.i(TAG, desc)
            DiagLog.vlog(desc)
            s
        }

    /**
     * Plays [signal] on the processor phone unless the audio source feeding
     * the dialogue has a control endpoint. When the source has one, the
     * corresponding event (/start, /stop, /error or /do) is forwarded to its control
     * host, which plays the sound there — so the processor phone stays
     * silent for this dialogue instead of double-playing it. [sourceKey]
     * identifies the source of the dialogue the signal belongs to.
     */
    private fun playSignalUnlessSourceControlled(signal: Signal, sourceKey: String?, codeWord: String? = null) {
        val key = sourceKey
        if (key != null && runCatching { sourceHasControl(key) }.getOrDefault(false)) {
            Log.d(TAG, "signal $signal not played locally: source $key has a control host — forwarding /${signalEndpoint(signal)} instead")
            forwardSourceControl(key, signalEndpoint(signal), codeWord)
            return
        }
        playSignal(signal, codeWord)
    }

    /** The source-control endpoint corresponding to a dialogue signal:
     *  CODE_WORD -> "start", DIALOGUE_DONE -> "stop", DIALOGUE_ERROR -> "error",
     *  ACTION_START -> "do". */
    private fun signalEndpoint(signal: Signal): String = when (signal) {
        Signal.CODE_WORD -> "start"
        Signal.DIALOGUE_DONE -> "stop"
        Signal.DIALOGUE_ERROR -> "error"
        Signal.ACTION_START -> "do"
    }

    /**
     * Plays a short R2-D2 style signal on the media stream via the shared
     * engine [R2d2Sounds] (the same synthesis microphone mode uses, so the
     * sounds are identical in both modes): CODE_WORD uses the deterministic
     * 3-blip spec of the detected code word (generic pair when no word is
     * known), DIALOGUE_DONE / DIALOGUE_ERROR / ACTION_START use the generic
     * triad sequences. Playback is serialized on [toneLock] — sounds never
     * overlap. Runs on a daemon thread; failures are logged but never
     * thrown (best-effort).
     */
    private fun playSignal(signal: Signal, codeWord: String? = null) {
        val spec = when {
            signal == Signal.CODE_WORD && !codeWord.isNullOrBlank() -> codeWordSpec(codeWord)
            signal == Signal.CODE_WORD -> R2d2Sounds.START
            signal == Signal.DIALOGUE_DONE -> R2d2Sounds.DONE
            signal == Signal.ACTION_START -> R2d2Sounds.ACTION_START
            else -> R2d2Sounds.ERROR
        }
        val label = if (signal == Signal.CODE_WORD && !codeWord.isNullOrBlank()) {
            "CODE_WORD('$codeWord')"
        } else {
            signal.name
        }
        Log.i(TAG, "beep: starting ($label)")
        DiagLog.vlog("beep: starting ($label)")
        R2d2Sounds.play(spec, volumeLevel, label, toneLock)
    }

    companion object {
        private const val TAG = "GigaAMTextRelay"
        private const val MAX_ATTEMPTS = 3 // 1 + 2 retries
        private const val RETRY_DELAY_MS = 50L
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 5000
        // Cross-source dedup window for finalized lines (see onText): the same
        // text from another source within this window is an echo, not a command.
        // 3 s: two sources' copies of one speech finalize at different times
        // (production logs show gaps of 2–3 s between the sources' finalized
        // lines); a 1 s window let the later copy slip through and open a
        // second dialogue. Same-source repeats are never deduplicated (the
        // comparison is only across different sources), so a genuine repeated
        // command from one source is unaffected.
        private const val DEDUPE_WINDOW_MS = 3000L
        // Bound for the dedup registry (pruned by window first, then by size).
        private const val DEDUPE_MAX_ENTRIES = 64
    }
}

/**
 * Minimal HTTP/1.1 server that accepts POST /stop?id={dialogueId},
 * POST /error and POST /do callbacks from text-relay servers and replies
 * 200 OK. Everything else gets 404.
 */
class StopCallbackServer(
    private val port: Int,
    private val onStop: (String) -> Unit,
    private val onError: () -> Unit = {},
    private val onDo: () -> Unit = {},
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Throws(Exception::class)
    fun start() {
        val ss = ServerSocket(port)
        serverSocket = ss
        running = true
        acceptThread = thread(name = "gigaam-stop-callback", isDaemon = true) {
            DiagLog.vlog("stop-callback accept loop started (port $port)")
            while (running && !ss.isClosed) {
                try {
                    val sock = ss.accept()
                    DiagLog.vlog("stop-callback connection accepted")
                    thread(name = "gigaam-stop-conn", isDaemon = true) { handle(sock) }
                } catch (_: Throwable) {
                    // socket closed or accept error: exit loop
                    break
                }
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Throwable) {}
        acceptThread?.interrupt()
    }

    private fun handle(sock: Socket) {
        try {
            sock.use { s ->
                s.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
                val requestLine = reader.readLine() ?: return
                // consume headers
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                }
                val parts = requestLine.split(" ")
                val path = if (parts.size >= 2) parts[1] else ""
                val id = parseQueryParam(path, "id")
                if (parts.size >= 2 && parts[0].equals("POST", true) &&
                    parts[1].substringBefore('?') == "/stop" && id != null
                ) {
                    respond(s, 200, "OK")
                    onStop(id)
                } else if (parts.size >= 2 && parts[0].equals("POST", true) &&
                    parts[1].substringBefore('?') == "/error"
                ) {
                    respond(s, 200, "OK")
                    onError()
                } else if (parts.size >= 2 && parts[0].equals("POST", true) &&
                    parts[1].substringBefore('?') == "/do"
                ) {
                    respond(s, 200, "OK")
                    onDo()
                } else {
                    respond(s, 404, "Not Found")
                }
            }
        } catch (_: Throwable) {
            // client went away; nothing to do
        }
    }

    private fun respond(s: Socket, code: Int, message: String) {
        val body = "$code $message"
        val resp = "HTTP/1.1 $body\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        s.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
        s.getOutputStream().flush()
    }

    private fun parseQueryParam(path: String, name: String): String? {
        val query = path.substringAfter('?', "")
        if (query.isEmpty()) return null
        for (pair in query.split("&")) {
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            if (k == name && v.isNotEmpty()) {
                return java.net.URLDecoder.decode(v, "UTF-8")
            }
        }
        return null
    }
}
