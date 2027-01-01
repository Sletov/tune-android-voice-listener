package net.sletov.tunevoicelistener

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private var service: RecognitionService? = null
    private var bound = false
    private var observeJob: Job? = null

    private lateinit var status: TextView
    private lateinit var modelPathLabel: TextView
    private lateinit var latestText: TextView
    private lateinit var transcript: TextView
    private lateinit var scroll: ScrollView
    private lateinit var transcriptHeader: TextView
    private lateinit var sourcesList: ListView
    private lateinit var adapter: ArrayAdapter<String>

    private val sourceItems = ArrayList<String>() // "host:port"
    private val sourceBuffers = LinkedHashMap<String, StringBuilder>() // per-source current utterance
    // Bounded transcript: only the newest MAX_HISTORY_LINES lines are kept, so
    // the TextView (and the per-update cost of re-rendering it) stays small
    // no matter how long the app runs.
    private val history = StringBuilder()
    private var historyLineCount = 0
    // Coalesced rendering: partial events arrive several times per second;
    // redrawing the transcript on every one of them is the main source of UI
    // lag, so live redraws are throttled to ~RENDER_THROTTLE_MS (finalized
    // lines always render immediately).
    private var renderPending = false
    private val renderRunnable = Runnable {
        renderPending = false
        renderLive()
    }

    // Debug-logging switch mirror (Prefs.getDebug): when off, the
    // Transcription section is hidden and no lines are accumulated/rendered.
    private var debugEnabled = false

    // Ambient display (Prefs.getAmbient): idle blackout + dialogue circle.
    private lateinit var ambient: AmbientOverlay

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as RecognitionService.LocalBinder).get()
            bound = true
            loadFromPrefs()
            history.clear()
            historyLineCount = 0
            if (debugEnabled) {
                val snapshot = service?.transcriptSnapshot().orEmpty()
                history.append(snapshot)
                historyLineCount = snapshot.count { it == '\n' }
                trimHistory()
                renderLive()
            }
            observe()
            status.text = if (Prefs.getAppMode(this@MainActivity) == Prefs.AppMode.MICROPHONE) {
                "Ready. Microphone mode: Start streams the phone mic to TCP receivers (Settings → mode, ports)."
            } else {
                "Ready. Configure sources/model in Settings, then Start."
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) { bound = false; service = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.statusText)
        modelPathLabel = findViewById(R.id.modelPathLabel)
        latestText = findViewById(R.id.latestText)
        transcript = findViewById(R.id.transcript)
        // The transcript is textIsSelectable (hence focusable) and selectable
        // TextViews default to revealOnFocusHint=true: whenever it holds
        // focus, the ScrollView scrolls its WHOLE rect into view on re-layout
        // / size changes — and for a child taller than the viewport that
        // snaps scrollY to 0, yanking the log around. The hint is never
        // wanted here; StableScrollView backstops the remaining paths.
        // setRevealOnFocusHint only exists on API 26+ (minSdk is 24), so
        // guard it — on older releases StableScrollView alone suffices.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            transcript.revealOnFocusHint = false
        }
        scroll = findViewById(R.id.scroll)
        transcriptHeader = findViewById(R.id.transcriptHeader)
        sourcesList = findViewById(R.id.sourcesList)
        debugEnabled = Prefs.getDebug(this)

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, sourceItems)
        sourcesList.adapter = adapter

        findViewById<android.widget.ImageButton>(R.id.settingsBtn).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<Button>(R.id.startBtn).setOnClickListener {
            loadFromPrefs()
            val i = Intent(this, RecognitionService::class.java).setAction(RecognitionService.ACTION_START)
            ContextCompat.startForegroundService(this, i)
            service?.startAll()
        }
        findViewById<Button>(R.id.stopBtn).setOnClickListener {
            service?.stopAll()
        }
        findViewById<Button>(R.id.clearBtn).setOnClickListener {
            history.clear()
            historyLineCount = 0
            sourceBuffers.clear()
            service?.clearTranscript()
            latestText.text = ""
            renderLive()
        }

        // ambient layer (blackout + dialogue circle) goes on the decor view
        ambient = AmbientOverlay(this)

        val i = Intent(this, RecognitionService::class.java)
        ContextCompat.startForegroundService(this, i)
        bindService(i, conn, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        applyDebugSettings()
        ambient.onResume()
        if (bound) loadFromPrefs() else renderModelPath()
    }

    override fun onPause() {
        super.onPause()
        ambient.onPause()
    }

    // Any touch on the screen counts as user input for the idle blackout
    // (the overlay lifts the black screen and restarts the 60 s countdown).
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        ambient.onUserInput()
        return super.dispatchTouchEvent(ev)
    }

    /** Applies the debug-logging setting to the Transcription section:
     * hidden entirely when off (and the accumulated log dropped, so turning
     * it on again starts a fresh log); shown when on. Runs on every resume so
     * a toggle in Settings takes effect right away. */
    private fun applyDebugSettings() {
        val debug = Prefs.getDebug(this)
        if (debug != debugEnabled) {
            debugEnabled = debug
            if (!debug) {
                history.clear()
                historyLineCount = 0
                sourceBuffers.clear()
                transcript.text = ""
            }
        }
        val vis = if (debug) View.VISIBLE else View.GONE
        transcriptHeader.visibility = vis
        scroll.visibility = vis
        if (debug) renderLive()
    }

    private fun loadFromPrefs() {
        val sources = Prefs.getSources(this)
        val modelPath = Prefs.getModelPath(this)
        sourceItems.clear()
        sourceItems.addAll(sources.map { it.toString() })
        if (Prefs.getUsePhoneMic(this)) {
            // display-only entry: the phone mic is a local source, not a TCP host
            sourceItems.add("${RecognitionService.MIC_SOURCE_KEY} (phone microphone)")
        }
        adapter.notifyDataSetChanged()
        renderModelPath()
        val svc = service
        if (svc != null) {
            if (svc.isRunning() && (svc.getSources() != sources || svc.getModelDirPath() != modelPath)) {
                svc.applySettings(sources, modelPath)
            } else {
                svc.setSources(sources)
                svc.setModelDirPath(modelPath)
            }
        }
    }

    private fun renderModelPath() {
        // The model is only used in processor mode; microphone mode shows its
        // own summary instead (mic -> TCP stream + HTTP API, no model).
        modelPathLabel.text = if (Prefs.getAppMode(this) == Prefs.AppMode.MICROPHONE) {
            "Mode: microphone — mic → TCP stream (port ${Prefs.getMicAudioPort(this)}), HTTP API (port ${Prefs.getMicHttpPort(this)}); no model"
        } else {
            "Model: ${Prefs.getModelPath(this)}"
        }
    }

    private fun observe() {
        val svc = service ?: return
        observeJob?.cancel()
        observeJob = lifecycleScope.launch {
            svc.events.collectLatest { ev -> handleEvent(ev) }
        }
    }

    private fun handleEvent(ev: TranscriptEvent) {
        if (ev.source == "circle") {
            // dialogue-circle events routed to this device (it owns the audio
            // source of the dialogue): show / word (pulse) / hide
            when (ev.text) {
                "show" -> ambient.showCircle()
                "word" -> ambient.pulseCircle()
                "hide" -> ambient.hideCircle()
            }
            return
        }
        if (ev.source == "system") {
            appendLine("[system] ${ev.text}")
            status.text = ev.text
            return
        }
        val buf = sourceBuffers.getOrPut(ev.source) { StringBuilder() }
        if (ev.isFinal) {
            // The final event carries the FULL utterance text (service accumulates
            // partials + flush tail); buf holds the same partials for live display only.
            buf.clear()
            val line = ev.text.trim()
            if (line.isNotEmpty()) {
                appendLine("[${ev.source}] $line")
                latestText.text = line
            }
        } else {
            buf.append(ev.text)
            // Status updates (connecting/disconnected/…) land in the same buffer
            // as speech partials; cap it so a source that never finalizes (e.g.
            // a dead host retrying forever) cannot grow the transcript without
            // bound. The tail is kept: it holds the most recent status/partial.
            if (buf.length > MAX_LIVE_BUFFER_CHARS) {
                buf.delete(0, buf.length - MAX_LIVE_BUFFER_CHARS)
            }
            val live = buf.toString().trim()
            if (live.isNotEmpty()) {
                // The preview box is a fixed 2 lines; show the TAIL of the live
                // text (the newest words), not the head which is mostly status
                // noise like "opening microphone...recording".
                val tail = live.takeLast(LATEST_PREVIEW_CHARS)
                latestText.text = if (tail.length < live.length) {
                    "…[${ev.source}] $tail"
                } else {
                    "[${ev.source}] $tail"
                }
            }
            scheduleRender()
        }
    }

    private fun appendLine(line: String) {
        if (!debugEnabled) return // debug logging off: the log is not kept
        history.append(line).append('\n')
        historyLineCount++
        trimHistory()
        renderLive()
    }

    /** Drop the oldest lines beyond [MAX_HISTORY_LINES] from [history]. */
    private fun trimHistory() {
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

    /** Queue a throttled transcript redraw (coalesces bursts of partials). */
    private fun scheduleRender() {
        if (renderPending) return
        renderPending = true
        transcript.postDelayed(renderRunnable, RENDER_THROTTLE_MS)
    }

    private fun renderLive() {
        if (!debugEnabled) return // Transcription section hidden
        // Newest first: live partials on top, then the history in reverse
        // order. Incoming lines therefore appear at the TOP of the log —
        // where a reader watching the live log already is — and the view
        // never has to chase the bottom.
        val sb = StringBuilder()
        for ((src, buf) in sourceBuffers) {
            val t = buf.toString().trim()
            if (t.isNotEmpty()) sb.append('[').append(src).append("] ").append(t).append(" …\n")
        }
        val hist = history.toString()
        if (hist.isNotEmpty()) {
            // History ends with '\n' (appendLine convention); drop that
            // trailing empty element, then emit the lines newest-first.
            val lines = hist.split('\n')
            val count = if (lines.isNotEmpty() && lines.last().isEmpty()) lines.size - 1 else lines.size
            for (i in count - 1 downTo 0) sb.append(lines[i]).append('\n')
        }
        // Remember where the reader is BEFORE the text is replaced. New
        // content is prepended above the viewport: a reader at the top stays
        // at the top (the new lines are right there); a reader somewhere in
        // the middle keeps the very same lines on screen by shifting down by
        // the inserted height.
        val wasAtTop = scroll.scrollY <= TOP_SNAP_PX
        val prevScrollY = scroll.scrollY
        val prevHeight = transcript.height
        transcript.text = sb.toString()
        // doOnPreDraw runs after the layout pass for the new text, so the
        // transcript height already reflects the inserted lines. A plain
        // post() can run earlier, against the stale height.
        scroll.doOnPreDraw {
            val target = if (wasAtTop) {
                0
            } else {
                (prevScrollY + (transcript.height - prevHeight)).coerceIn(0, maxScrollY())
            }
            scroll.scrollTo(0, target)
        }
    }

    /** Largest valid scrollY for the transcript viewport (0 when it all fits). */
    private fun maxScrollY(): Int =
        (transcript.height + scroll.paddingTop + scroll.paddingBottom - scroll.height)
            .coerceAtLeast(0)

    override fun onDestroy() {
        observeJob?.cancel()
        transcript.removeCallbacks(renderRunnable)
        if (bound) unbindService(conn)
        super.onDestroy()
    }

    companion object {
        private const val MAX_HISTORY_LINES = 500
        // A viewport within this many pixels of the top still counts as "at
        // the top" and snaps back to 0 after new lines are prepended.
        private const val TOP_SNAP_PX = 8
        private const val RENDER_THROTTLE_MS = 120L
        // Per-source live buffer cap (chars): bounds the transcript even when a
        // source only emits status updates and never finalizes a line.
        private const val MAX_LIVE_BUFFER_CHARS = 4000
        // Chars of the live buffer shown in the (fixed-height) preview box.
        private const val LATEST_PREVIEW_CHARS = 100
    }
}
