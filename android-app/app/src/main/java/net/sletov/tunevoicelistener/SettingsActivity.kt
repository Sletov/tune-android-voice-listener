package net.sletov.tunevoicelistener

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ListView
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * Settings screen.
 *
 * There is no Save button: every scalar field is persisted (and applied to a
 * running service) automatically a short pause after the user stops editing
 * it, and the source / server lists are persisted the moment their add/edit
 * dialog is confirmed. Each field's explanation sits behind a "?" icon
 * (HelpLabel) instead of an always-visible hint paragraph. Audio sources and
 * text servers are managed through modal dialogs: "Add …" opens an empty
 * dialog, tapping an existing entry opens it pre-filled for editing, and a
 * trash icon removes it. Audio source entries also carry a power icon that
 * deactivates / reactivates the source without removing it (a deactivated
 * source is kept in the list, shown faded, but is not connected).
 */
class SettingsActivity : AppCompatActivity() {
    private lateinit var modelPathInput: EditText
    private lateinit var silencePauseInput: EditText
    private lateinit var endDialogueTimeoutInput: EditText
    private lateinit var volumeLevelInput: EditText
    private lateinit var stopPortInput: EditText
    private lateinit var micCheckBox: CheckBox
    private lateinit var debugCheck: CheckBox
    private lateinit var ambientCheck: CheckBox
    private lateinit var ambientDimCheck: CheckBox
    private lateinit var ambientBrightnessInput: EditText
    private lateinit var micGainInput: EditText
    private lateinit var ambientOverlay: AmbientOverlay
    private lateinit var modeSpinner: Spinner
    private lateinit var micAudioPortInput: EditText
    private lateinit var micHttpPortInput: EditText
    private lateinit var processorSettingsGroup: View
    private lateinit var microphoneSettingsGroup: View
    private lateinit var list: ListView
    private lateinit var serverList: ListView

    // Typed source-of-truth lists; the list adapters render them and the
    // add/edit dialogs mutate them, then persist.
    private val sourceItems = ArrayList<AudioSource>()
    private val serverItems = ArrayList<TextServer>()
    private lateinit var sourceAdapter: ConfigItemAdapter<AudioSource>
    private lateinit var serverAdapter: ConfigItemAdapter<TextServer>

    private var service: RecognitionService? = null
    private var bound = false

    // Debounced auto-save: fields are persisted a short pause after the last
    // edit, so there is no Save button yet changes are not lost.
    private val saveHandler = Handler(Looper.getMainLooper())
    private var pendingSave: Runnable? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as RecognitionService.LocalBinder).get()
            bound = true
            // The service may have been created before the mic toggle / mode
            // was changed (its bind was still pending); sync the persisted
            // state so the service field never diverges from Prefs.
            service?.applyPhoneMic(Prefs.getUsePhoneMic(this@SettingsActivity))
            service?.applyAppMode(Prefs.getAppMode(this@SettingsActivity))
        }
        override fun onServiceDisconnected(name: ComponentName?) { bound = false; service = null }
    }

    private val pickModelDir = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) importModelFolder(uri)
    }

    private val pickModelArchive = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importModelArchive(uri)
    }

    /**
     * Result of the RECORD_AUDIO request launched when the user turns on the
     * phone-microphone source. The toggle is only persisted (and applied to
     * the service) once the permission decision is known.
     */
    private val micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micCheckBox.isChecked = granted
        persistPhoneMic(granted)
        if (!granted) {
            toast("Microphone permission is required to listen to the phone mic")
        }
    }

    /**
     * RECORD_AUDIO request launched when the user switches to microphone mode
     * (the mode streams the phone microphone). The result only informs the
     * user; the service re-checks the permission when Start is pressed.
     */
    private val micModePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            toast("Microphone permission is required for microphone mode")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        modelPathInput = findViewById(R.id.modelPathInput)
        silencePauseInput = findViewById(R.id.silencePauseInput)
        endDialogueTimeoutInput = findViewById(R.id.endDialogueTimeoutInput)
        volumeLevelInput = findViewById(R.id.volumeLevelInput)
        stopPortInput = findViewById(R.id.stopPortInput)
        micCheckBox = findViewById(R.id.usePhoneMicCheck)
        debugCheck = findViewById(R.id.debugCheck)
        ambientCheck = findViewById(R.id.ambientCheck)
        ambientDimCheck = findViewById(R.id.ambientDimCheck)
        ambientBrightnessInput = findViewById(R.id.ambientBrightnessInput)
        micGainInput = findViewById(R.id.micGainInput)
        ambientOverlay = AmbientOverlay(this)
        modeSpinner = findViewById(R.id.modeSpinner)
        micAudioPortInput = findViewById(R.id.micAudioPortInput)
        micHttpPortInput = findViewById(R.id.micHttpPortInput)
        processorSettingsGroup = findViewById(R.id.processorSettingsGroup)
        microphoneSettingsGroup = findViewById(R.id.microphoneSettingsGroup)
        list = findViewById(R.id.settingsSourcesList)
        serverList = findViewById(R.id.settingsServersList)

        modelPathInput.setText(Prefs.getModelPath(this))
        silencePauseInput.setText(Prefs.getSilencePauseMs(this).toString())
        endDialogueTimeoutInput.setText(Prefs.getEndDialogueTimeoutS(this).toString())
        stopPortInput.setText(Prefs.getStopCallbackPort(this).toString())
        volumeLevelInput.setText(Prefs.getVolumeLevel(this).toString())
        micAudioPortInput.setText(Prefs.getMicAudioPort(this).toString())
        micHttpPortInput.setText(Prefs.getMicHttpPort(this).toString())
        micCheckBox.isChecked = Prefs.getUsePhoneMic(this)
        // Debug logging: file breadcrumbs + the main screen's Transcription
        // log. Toggled live (same process), persisted immediately.
        debugCheck.isChecked = Prefs.getDebug(this)
        debugCheck.setOnClickListener {
            val want = debugCheck.isChecked
            Prefs.setDebug(this, want)
            DiagLog.setEnabled(want)
        }
        findViewById<ImageButton>(R.id.debugHelpBtn).setOnClickListener {
            showHelp(
                "Debug logging",
                "When on: diagnostic breadcrumbs are written to diag.log (Android/data/<package>/files/diag.log) and the transcription log is shown on the main screen (Transcription section). When off: nothing is written to diag.log and the Transcription section on the main screen is hidden. Turning the switch on starts a fresh log; the recognition itself keeps working in both states."
            )
        }
        // Ambient display: idle blackout + the dialogue circle. Toggled live,
        // persisted immediately.
        ambientCheck.isChecked = Prefs.getAmbient(this)
        ambientCheck.setOnClickListener {
            val want = ambientCheck.isChecked
            Prefs.setAmbient(this, want)
            ambientOverlay.setEnabled(want)
        }
        findViewById<ImageButton>(R.id.ambientHelpBtn).setOnClickListener {
            showHelp(
                "Ambient display",
                "When on: after 60 seconds without any touch the whole interface goes pure black (the screen stays dark on AMOLED) until the next tap anywhere on the screen. During an active code-word dialogue a white ring appears in the centre of the screen on the device whose audio source feeds the dialogue: it pulses while words are recognized and disappears when the dialogue stops (/stop). Recognition is not affected in either state."
            )
        }
        // Ambient brightness controls: dim-to-minimum switch + circle
        // brightness percentage. Both persisted immediately, live.
        ambientDimCheck.isChecked = Prefs.getAmbientDim(this)
        ambientDimCheck.setOnClickListener {
            Prefs.setAmbientDim(this, ambientDimCheck.isChecked)
        }
        findViewById<ImageButton>(R.id.ambientDimHelpBtn).setOnClickListener {
            showHelp(
                "Dim during blackout",
                "When on: while the idle blackout is up the screen brightness drops to the minimum (the app window covers the whole screen, so the whole display goes dark); when off the blackout keeps the system brightness. The dialogue ring raises the brightness to the configured percentage regardless of this switch."
            )
        }
        ambientBrightnessInput.setText(Prefs.getAmbientCircleBrightness(this).toString())
        ambientBrightnessInput.doAfterTextChanged {
            val v = ambientBrightnessInput.text.toString().trim().toIntOrNull()
            if (v != null && v in Prefs.MIN_CIRCLE_BRIGHTNESS..Prefs.MAX_CIRCLE_BRIGHTNESS) {
                Prefs.setAmbientCircleBrightness(this, v)
            }
        }
        // Microphone capture gain (both modes): persisted immediately, applied
        // live to a running service (no restart).
        micGainInput.setText(Prefs.getMicGain(this).toString())
        micGainInput.doAfterTextChanged {
            val v = micGainInput.text.toString().trim().toDoubleOrNull()
            if (v != null && v in Prefs.MIN_MIC_GAIN..Prefs.MAX_MIC_GAIN) {
                Prefs.setMicGain(this, v)
                service?.applyMicGain(v)
            }
        }
        // Operating mode selector: the app runs in exactly one mode at a time.
        val modeNames = listOf("Microphone (mic → TCP stream, no model)", "Processor (model → text servers)")
        val modeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modeNames)
        modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        modeSpinner.adapter = modeAdapter
        val initialMode = Prefs.getAppMode(this)
        modeSpinner.setSelection(if (initialMode == Prefs.AppMode.MICROPHONE) 0 else 1)
        modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val mode = if (position == 0) Prefs.AppMode.MICROPHONE else Prefs.AppMode.PROCESSOR
                showModeSections(mode)
                if (mode != Prefs.getAppMode(this@SettingsActivity)) {
                    Prefs.setAppMode(this@SettingsActivity, mode)
                    service?.applyAppMode(mode)
                    if (mode == Prefs.AppMode.MICROPHONE && !hasRecordAudioPermission()) {
                        micModePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        showModeSections(initialMode)

        micCheckBox.setOnClickListener {
            val want = micCheckBox.isChecked
            if (want && !hasRecordAudioPermission()) {
                // Ask for the runtime permission; the box is corrected (and
                // the setting persisted) when the result arrives.
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                persistPhoneMic(want)
            }
        }
        findViewById<ImageButton>(R.id.micHelpBtn).setOnClickListener {
            showHelp(
                "Listen to phone microphone",
                "The phone itself becomes an audio source: speech is recognized from the built-in microphone, so no external mic-to-TCP software is needed on this phone. Works in addition to the TCP sources below; asks for the microphone permission when turned on."
            )
        }

        // Audio sources list: tap an entry to edit it, power icon to
        // deactivate / activate it (kept in the list), trash icon to remove.
        // Clicks are handled by the row view inside the adapter (a ListView
        // item-click listener does not fire for rows with a clickable child).
        sourceItems.clear()
        sourceItems.addAll(Prefs.getSources(this))
        sourceAdapter = ConfigItemAdapter(this, sourceItems, { it.toString() },
            { pos -> showSourceDialog(pos) }, { pos -> deleteSource(pos) },
            onToggle = { pos -> toggleSource(pos) }, isItemEnabled = { it.enabled })
        list.adapter = sourceAdapter

        // Text relay servers list: tap an entry to edit it, trash icon to remove.
        serverItems.clear()
        serverItems.addAll(Prefs.getTextServers(this))
        serverAdapter = ConfigItemAdapter(this, serverItems, { it.toString() },
            { pos -> showServerDialog(pos) }, { pos -> deleteServer(pos) })
        serverList.adapter = serverAdapter

        findViewById<Button>(R.id.addSourceBtn).setOnClickListener { showSourceDialog(null) }
        findViewById<Button>(R.id.addServerBtn).setOnClickListener { showServerDialog(null) }

        findViewById<Button>(R.id.resetModelPathBtn).setOnClickListener {
            modelPathInput.setText(Prefs.defaultModelDir(this))
        }
        findViewById<Button>(R.id.pickModelBtn).setOnClickListener {
            pickModelDir.launch(null)
        }
        findViewById<Button>(R.id.pickArchiveBtn).setOnClickListener {
            pickModelArchive.launch(arrayOf("*/*"))
        }

        bindService(Intent(this, RecognitionService::class.java), conn, Context.BIND_AUTO_CREATE)

        // Auto-save: persist (and apply) the scalar fields a short pause after
        // the last edit. Attached after the initial setText() calls above so
        // the programmatic fill does not schedule a save.
        modelPathInput.doAfterTextChanged { scheduleAutoSave() }
        silencePauseInput.doAfterTextChanged { scheduleAutoSave() }
        endDialogueTimeoutInput.doAfterTextChanged { scheduleAutoSave() }
        volumeLevelInput.doAfterTextChanged { scheduleAutoSave() }
        stopPortInput.doAfterTextChanged { scheduleAutoSave() }
        micAudioPortInput.doAfterTextChanged { scheduleAutoSave() }
        micHttpPortInput.doAfterTextChanged { scheduleAutoSave() }
    }

    // ------------------------------------------------------------------
    // Auto-save: debounce + per-group persist routines
    // ------------------------------------------------------------------

    /** Schedules a debounced persist of the fields of the visible groups. */
    private fun scheduleAutoSave() {
        pendingSave?.let { saveHandler.removeCallbacks(it) }
        val save = Runnable {
            pendingSave = null
            if (processorSettingsGroup.visibility == View.VISIBLE) {
                persistProcessorFields()
            }
            if (microphoneSettingsGroup.visibility == View.VISIBLE) {
                persistMicrophonePorts()
            }
        }
        pendingSave = save
        saveHandler.postDelayed(save, 600)
    }

    /** Persists pending edits immediately (mode switch / onPause / back). */
    private fun flushAutoSave() {
        pendingSave?.let {
            saveHandler.removeCallbacks(it)
            pendingSave = null
            it.run()
        }
    }

    /** Persists (and applies to the service) the scalar fields of the PROCESSOR
     * group. Invalid fields are reported with a toast and simply not
     * persisted; nothing is lost because the typed text stays in the field. */
    private fun persistProcessorFields() {
        Prefs.setModelPath(this, modelPathInput.text.toString().trim().ifEmpty { Prefs.defaultModelDir(this) })

        val silence = silencePauseInput.text.toString().trim().toIntOrNull()
        if (silence == null || silence !in 0..Prefs.MAX_SILENCE_PAUSE_MS) {
            toast("Silence pause must be 0-${Prefs.MAX_SILENCE_PAUSE_MS} ms")
            return
        }
        Prefs.setSilencePauseMs(this, silence)
        service?.applySilenceSettings(silence)

        val timeout = endDialogueTimeoutInput.text.toString().trim().toIntOrNull()
        if (timeout == null || timeout !in 0..Prefs.MAX_END_DIALOGUE_TIMEOUT_S) {
            toast("End dialogue timeout must be 0-${Prefs.MAX_END_DIALOGUE_TIMEOUT_S} s")
            return
        }
        Prefs.setEndDialogueTimeoutS(this, timeout)
        service?.applyEndDialogueTimeout(timeout)

        val volume = volumeLevelInput.text.toString().trim().toDoubleOrNull()
        if (volume == null || volume !in 0.05..1.0) {
            toast("Volume level must be 0.05-1.0")
            return
        }
        Prefs.setVolumeLevel(this, volume)
        service?.applyVolumeLevel(volume)

        val stopPort = stopPortInput.text.toString().trim().toIntOrNull()
        if (stopPort == null || stopPort !in 1..65535) {
            toast("Stop callback port must be 1-65535")
            return
        }
        Prefs.setStopCallbackPort(this, stopPort)
        service?.applyStopCallbackPort(stopPort)
    }

    /** Persists (and applies) the two microphone-mode port fields. */
    private fun persistMicrophonePorts() {
        val audio = micAudioPortInput.text.toString().trim().toIntOrNull()
        if (audio == null || audio !in 1..65535) {
            toast("Audio stream port must be 1-65535")
            return
        }
        val http = micHttpPortInput.text.toString().trim().toIntOrNull()
        if (http == null || http !in 1..65535) {
            toast("HTTP API port must be 1-65535")
            return
        }
        Prefs.setMicAudioPort(this, audio)
        Prefs.setMicHttpPort(this, http)
        service?.applyMicrophonePorts(audio, http)
    }

    /** Turns the phone-mic source on/off and persists the decision. */
    private fun persistPhoneMic(enabled: Boolean) {
        Prefs.setUsePhoneMic(this, enabled)
        service?.applyPhoneMic(enabled)
    }

    /** Shows a field/section help text in a dialog. */
    private fun showHelp(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ------------------------------------------------------------------
    // Audio sources / text servers: add / edit / delete (persisted on change)
    // ------------------------------------------------------------------

    /** Add (index == null) or edit (index != null) one audio source. */
    private fun showSourceDialog(index: Int?) {
        val view = layoutInflater.inflate(R.layout.dialog_source, null)
        val hostInput = view.findViewById<EditText>(R.id.dialogSourceHost)
        val portInput = view.findViewById<EditText>(R.id.dialogSourcePort)
        val ctlHostInput = view.findViewById<EditText>(R.id.dialogSourceControlHost)
        val ctlPortInput = view.findViewById<EditText>(R.id.dialogSourceControlPort)
        if (index != null && index in sourceItems.indices) {
            val s = sourceItems[index]
            hostInput.setText(s.host)
            portInput.setText(s.port.toString())
            ctlHostInput.setText(s.controlHost ?: "")
            ctlPortInput.setText(s.controlPort?.toString() ?: "")
        }
        val title = if (index == null) "Add audio source" else "Edit audio source"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val host = hostInput.text.toString().trim()
                val port = portInput.text.toString().trim().toIntOrNull()
                if (host.isEmpty() || port == null || port !in 1..65535) {
                    toast("Source: host required, port must be 1-65535")
                    return@setPositiveButton
                }
                // control endpoint is optional, but host and port go together
                val ctlHost = ctlHostInput.text.toString().trim()
                val ctlPortText = ctlPortInput.text.toString().trim()
                val ctlPort = if (ctlPortText.isEmpty()) null else ctlPortText.toIntOrNull()
                if (ctlHost.isEmpty() != (ctlPort == null)) {
                    toast("Control endpoint needs both host and port (or neither)")
                    return@setPositiveButton
                }
                if (ctlPort != null && ctlPort !in 1..65535) {
                    toast("Control port must be 1-65535")
                    return@setPositiveButton
                }
                val source = AudioSource(
                    host, port, ctlHost.ifEmpty { null }, ctlPort,
                    // editing keeps the deactivated/active state; a new source
                    // starts active
                    enabled = if (index != null && index in sourceItems.indices) sourceItems[index].enabled else true
                )
                if (index == null) sourceItems.add(source) else sourceItems[index] = source
                Prefs.saveSources(this, sourceItems)
                service?.applySettings(sourceItems, Prefs.getModelPath(this))
                refreshLists()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Deactivates (or reactivates) a source without removing it from the
     * list: a deactivated source stays configured but is not connected and
     * not recognized until it is activated again. */
    private fun toggleSource(index: Int) {
        if (index !in sourceItems.indices) return
        val s = sourceItems[index]
        sourceItems[index] = s.copy(enabled = !s.enabled)
        Prefs.saveSources(this, sourceItems)
        service?.applySettings(sourceItems, Prefs.getModelPath(this))
        refreshLists()
    }

    private fun deleteSource(index: Int) {
        if (index !in sourceItems.indices) return
        sourceItems.removeAt(index)
        Prefs.saveSources(this, sourceItems)
        service?.applySettings(sourceItems, Prefs.getModelPath(this))
        refreshLists()
    }

    /** Add (index == null) or edit (index != null) one text relay server. */
    private fun showServerDialog(index: Int?) {
        val view = layoutInflater.inflate(R.layout.dialog_server, null)
        val hostInput = view.findViewById<EditText>(R.id.dialogServerHost)
        val portInput = view.findViewById<EditText>(R.id.dialogServerPort)
        val codeInput = view.findViewById<EditText>(R.id.dialogServerCodeWords)
        val stopInput = view.findViewById<EditText>(R.id.dialogServerStopWords)
        if (index != null && index in serverItems.indices) {
            val s = serverItems[index]
            hostInput.setText(s.host)
            portInput.setText(s.port.toString())
            codeInput.setText(s.codeWords.joinToString(", "))
            stopInput.setText(s.stopWords.joinToString(", "))
        }
        val title = if (index == null) "Add text relay server" else "Edit text relay server"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val host = hostInput.text.toString().trim()
                val portText = portInput.text.toString().trim()
                val port = if (portText.isEmpty()) Prefs.DEFAULT_TEXT_SERVER_PORT else portText.toIntOrNull()
                val codeWords = codeInput.text.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                val stopWords = stopInput.text.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (host.isEmpty()) {
                    toast("Server: host required")
                    return@setPositiveButton
                }
                if (port == null || port !in 1..65535) {
                    toast("Server: port must be 1-65535")
                    return@setPositiveButton
                }
                if (codeWords.isEmpty()) {
                    toast("Server: at least one code word is required")
                    return@setPositiveButton
                }
                val server = TextServer(host, port, codeWords, stopWords)
                if (index == null) serverItems.add(server) else serverItems[index] = server
                Prefs.saveTextServers(this, serverItems)
                service?.applyTextServers(serverItems)
                refreshLists()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteServer(index: Int) {
        if (index !in serverItems.indices) return
        serverItems.removeAt(index)
        Prefs.saveTextServers(this, serverItems)
        service?.applyTextServers(serverItems)
        refreshLists()
    }

    /** Re-binds both list adapters after any add/edit/delete. */
    private fun refreshLists() {
        sourceAdapter.notifyDataSetChanged()
        serverAdapter.notifyDataSetChanged()
    }

    // ------------------------------------------------------------------
    // Model import (SAF folder / ZIP archive)
    // ------------------------------------------------------------------

    /** Copy files from a SAF-picked folder into the app's default model directory. */
    private fun importModelFolder(treeUri: Uri) {
        val destDir = File(Prefs.defaultModelDir(this))
        if (!destDir.exists() && !destDir.mkdirs()) {
            toast("Cannot create ${destDir.absolutePath}")
            return
        }
        try {
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
            var count = 0
            contentResolver.query(childrenUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx) ?: continue
                    val docId = cursor.getString(idIdx) ?: continue
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    contentResolver.openInputStream(docUri)?.use { input ->
                        FileOutputStream(File(destDir, name)).use { output ->
                            input.copyTo(output)
                        }
                    }
                    count++
                }
            }
            modelPathInput.setText(destDir.absolutePath)
            toast("Imported $count file(s) to ${destDir.absolutePath}")
        } catch (e: Throwable) {
            toast("Import failed: ${e.message}")
        }
    }

    /** Extract a ZIP archive picked via SAF into the app's default model directory. */
    private fun importModelArchive(archiveUri: Uri) {
        val destDir = File(Prefs.defaultModelDir(this))
        if (!destDir.exists() && !destDir.mkdirs()) {
            toast("Cannot create ${destDir.absolutePath}")
            return
        }
        val pickBtn = findViewById<Button>(R.id.pickModelBtn)
        val archiveBtn = findViewById<Button>(R.id.pickArchiveBtn)
        pickBtn.isEnabled = false
        archiveBtn.isEnabled = false
        toast("Extracting archive…")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                var count = 0
                var bytes = 0L
                try {
                    contentResolver.openInputStream(archiveUri)?.use { input ->
                        ZipInputStream(BufferedInputStream(input)).use { zip ->
                            while (true) {
                                val entry = zip.nextEntry ?: break
                                val raw = entry.name
                                // Flatten entry names: protects against zip-slip and subfolders.
                                val name = File(raw).name
                                val skip = entry.isDirectory || name.isBlank() ||
                                    name == ".DS_Store" || name == "Thumbs.db" ||
                                    raw.startsWith("__MACOSX")
                                if (!skip) {
                                    FileOutputStream(File(destDir, name)).use { output ->
                                        val buf = ByteArray(64 * 1024)
                                        while (true) {
                                            val n = zip.read(buf)
                                            if (n <= 0) break
                                            output.write(buf, 0, n)
                                            bytes += n
                                        }
                                    }
                                    count++
                                }
                                zip.closeEntry()
                            }
                        }
                    }
                    Result.success(count to bytes)
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
            pickBtn.isEnabled = true
            archiveBtn.isEnabled = true
            result.onSuccess { (count, bytes) ->
                if (count == 0) {
                    toast("Archive is empty or is not a ZIP file")
                } else {
                    modelPathInput.setText(destDir.absolutePath)
                    toast("Imported $count file(s), ${bytes / 1048576} MB -> ${destDir.absolutePath}")
                }
            }.onFailure { e ->
                toast("Import failed: ${e.message}")
            }
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    /** Show only the settings sections that belong to the selected mode.
     * Pending auto-saves are flushed first so edits made in the group that
     * is about to be hidden are not lost. */
    private fun showModeSections(mode: Prefs.AppMode) {
        flushAutoSave()
        processorSettingsGroup.visibility = if (mode == Prefs.AppMode.PROCESSOR) View.VISIBLE else View.GONE
        microphoneSettingsGroup.visibility = if (mode == Prefs.AppMode.MICROPHONE) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        ambientOverlay.onResume()
    }

    // Any touch counts as user input for the idle blackout (see AmbientOverlay).
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        ambientOverlay.onUserInput()
        return super.dispatchTouchEvent(ev)
    }

    override fun onPause() {
        // Persist any pending field edits immediately, so nothing is lost
        // when Settings is closed (there is no Save button).
        flushAutoSave()
        ambientOverlay.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        if (bound) unbindService(conn)
        super.onDestroy()
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}

