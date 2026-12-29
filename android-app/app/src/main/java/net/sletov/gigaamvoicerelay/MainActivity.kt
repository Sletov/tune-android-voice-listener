package net.sletov.gigaamvoicerelay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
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

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as RecognitionService.LocalBinder).get()
            bound = true
            loadFromPrefs()
            history.clear()
            historyLineCount = 0
            val snapshot = service?.transcriptSnapshot().orEmpty()
            history.append(snapshot)
            historyLineCount = snapshot.count { it == '\n' }
            trimHistory()
            renderLive()
            observe()
            status.text = "Ready. Configure sources/model in Settings, then Start."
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
        scroll = findViewById(R.id.scroll)
        sourcesList = findViewById(R.id.sourcesList)

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, sourceItems)
        sourcesList.adapter = adapter

        findViewById<Button>(R.id.settingsBtn).setOnClickListener {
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

        val i = Intent(this, RecognitionService::class.java)
        ContextCompat.startForegroundService(this, i)
        bindService(i, conn, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        if (bound) loadFromPrefs() else renderModelPath()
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
        modelPathLabel.text = "Model: ${Prefs.getModelPath(this)}"
    }

    private fun observe() {
        val svc = service ?: return
        observeJob?.cancel()
        observeJob = lifecycleScope.launch {
            svc.events.collectLatest { ev -> handleEvent(ev) }
        }
    }

    private fun handleEvent(ev: TranscriptEvent) {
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
            if (live.isNotEmpty()) latestText.text = "[${ev.source}] $live"
            scheduleRender()
        }
    }

    private fun appendLine(line: String) {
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
        val sb = StringBuilder(history)
        for ((src, buf) in sourceBuffers) {
            val t = buf.toString()
            if (t.isNotBlank()) sb.append('[').append(src).append("] ").append(t).append(" …\n")
        }
        // Remember where the reader is BEFORE the text is replaced: a new line
        // must not move the view. Follow along only when already pinned near
        // the bottom; otherwise the exact scroll position is restored after the
        // new layout pass.
        val stickToBottom = isPinnedToBottom()
        val prevScrollY = scroll.scrollY
        transcript.text = sb.toString()
        // doOnPreDraw runs after the layout pass for the new text. A plain
        // post() can run earlier and would pin to the stale (shorter) content
        // height, leaving the view short of the bottom — which reads as the
        // log jumping when a line is added.
        scroll.doOnPreDraw {
            if (stickToBottom) {
                scroll.fullScroll(ScrollView.FOCUS_DOWN)
            } else {
                scroll.scrollTo(0, prevScrollY.coerceIn(0, maxScrollY()))
            }
        }
    }

    /** Largest valid scrollY for the transcript viewport (0 when it all fits). */
    private fun maxScrollY(): Int =
        (transcript.height + scroll.paddingTop + scroll.paddingBottom - scroll.height)
            .coerceAtLeast(0)

    /** True when the viewport sits at (or within a snap tolerance of) the bottom. */
    private fun isPinnedToBottom(): Boolean =
        scroll.scrollY >= maxScrollY() - bottomSnapTolerancePx

    override fun onDestroy() {
        observeJob?.cancel()
        transcript.removeCallbacks(renderRunnable)
        if (bound) unbindService(conn)
        super.onDestroy()
    }

    companion object {
        private const val MAX_HISTORY_LINES = 500
        private const val RENDER_THROTTLE_MS = 120L
        // Per-source live buffer cap (chars): bounds the transcript even when a
        // source only emits status updates and never finalizes a line.
        private const val MAX_LIVE_BUFFER_CHARS = 4000
    }

    /** How close to the bottom (px) still counts as "following" the log. */
    private val bottomSnapTolerancePx by lazy {
        (16 * resources.displayMetrics.density).toInt()
    }
}
