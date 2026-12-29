package net.sletov.gigaamvoicerelay

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

class SettingsActivity : AppCompatActivity() {
    private lateinit var modelPathInput: EditText
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var silencePauseInput: EditText
    private lateinit var serverHostInput: EditText
    private lateinit var serverPortInput: EditText
    private lateinit var serverCodeWordsInput: EditText
    private lateinit var serverStopWordsInput: EditText
    private lateinit var endDialogueTimeoutInput: EditText
    private lateinit var stopPortInput: EditText
    private lateinit var micCheckBox: CheckBox
    private lateinit var modeSpinner: Spinner
    private lateinit var volumeLevelInput: EditText
    private lateinit var sourceControlHostInput: EditText
    private lateinit var sourceControlPortInput: EditText
    private lateinit var listenAudioPortInput: EditText
    private lateinit var listenHttpPortInput: EditText
    private lateinit var relaySettingsGroup: View
    private lateinit var listeningSettingsGroup: View
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<String>
    private val sourceItems = ArrayList<String>()
    private lateinit var serverList: ListView
    private lateinit var serverAdapter: ArrayAdapter<String>
    private val serverItems = ArrayList<TextServer>()
    private val serverDisplay = ArrayList<String>()
    private var service: RecognitionService? = null
    private var bound = false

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
            Toast.makeText(this, "Microphone permission is required to listen to the phone mic", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * RECORD_AUDIO request launched when the user switches to listening mode
     * (the mode streams the phone microphone). The result only informs the
     * user; the service re-checks the permission when Start is pressed.
     */
    private val listenPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            Toast.makeText(this, "Microphone permission is required for listening mode", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        modelPathInput = findViewById(R.id.modelPathInput)
        hostInput = findViewById(R.id.sourceHostInput)
        portInput = findViewById(R.id.sourcePortInput)
        silencePauseInput = findViewById(R.id.silencePauseInput)
        list = findViewById(R.id.settingsSourcesList)
        serverHostInput = findViewById(R.id.serverHostInput)
        serverPortInput = findViewById(R.id.serverPortInput)
        serverCodeWordsInput = findViewById(R.id.serverCodeWordsInput)
        serverStopWordsInput = findViewById(R.id.serverStopWordsInput)
        endDialogueTimeoutInput = findViewById(R.id.endDialogueTimeoutInput)
        stopPortInput = findViewById(R.id.stopPortInput)
        micCheckBox = findViewById(R.id.usePhoneMicCheck)
        modeSpinner = findViewById(R.id.modeSpinner)
        volumeLevelInput = findViewById(R.id.volumeLevelInput)
        sourceControlHostInput = findViewById(R.id.sourceControlHostInput)
        sourceControlPortInput = findViewById(R.id.sourceControlPortInput)
        listenAudioPortInput = findViewById(R.id.listenAudioPortInput)
        listenHttpPortInput = findViewById(R.id.listenHttpPortInput)
        relaySettingsGroup = findViewById(R.id.relaySettingsGroup)
        listeningSettingsGroup = findViewById(R.id.listeningSettingsGroup)
        serverList = findViewById(R.id.settingsServersList)

        modelPathInput.setText(Prefs.getModelPath(this))
        silencePauseInput.setText(Prefs.getSilencePauseMs(this).toString())
        endDialogueTimeoutInput.setText(Prefs.getEndDialogueTimeoutS(this).toString())
        stopPortInput.setText(Prefs.getStopCallbackPort(this).toString())
        volumeLevelInput.setText(Prefs.getVolumeLevel(this).toString())
        listenAudioPortInput.setText(Prefs.getListenAudioPort(this).toString())
        listenHttpPortInput.setText(Prefs.getListenHttpPort(this).toString())
        micCheckBox.isChecked = Prefs.getUsePhoneMic(this)

        // Operating mode selector: the app runs in exactly one mode at a time.
        val modeNames = listOf("Listening (mic → TCP stream, no model)", "Relay (model → text servers)")
        val modeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modeNames)
        modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        modeSpinner.adapter = modeAdapter
        val initialMode = Prefs.getAppMode(this)
        modeSpinner.setSelection(if (initialMode == Prefs.AppMode.LISTENING) 0 else 1)
        modeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val mode = if (position == 0) Prefs.AppMode.LISTENING else Prefs.AppMode.RELAY
                showModeSections(mode)
                if (mode != Prefs.getAppMode(this@SettingsActivity)) {
                    Prefs.setAppMode(this@SettingsActivity, mode)
                    service?.applyAppMode(mode)
                    if (mode == Prefs.AppMode.LISTENING && !hasRecordAudioPermission()) {
                        listenPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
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
        sourceItems.clear()
        sourceItems.addAll(Prefs.getSources(this).map { it.toString() })

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, sourceItems)
        list.adapter = adapter

        serverItems.clear()
        serverItems.addAll(Prefs.getTextServers(this))
        refreshServerDisplay()
        serverAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, serverDisplay)
        serverList.adapter = serverAdapter

        bindService(Intent(this, RecognitionService::class.java), conn, Context.BIND_AUTO_CREATE)

        val helpBox = findViewById<android.view.View>(R.id.modelHelpBox)
        val helpBtn = findViewById<Button>(R.id.modelHelpBtn)
        helpBtn.setOnClickListener {
            val show = helpBox.visibility != android.view.View.VISIBLE
            helpBox.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
            helpBtn.setText(if (show) R.string.hide_model_help else R.string.show_model_help)
        }

        findViewById<Button>(R.id.resetModelPathBtn).setOnClickListener {
            modelPathInput.setText(Prefs.defaultModelDir(this))
        }
        findViewById<Button>(R.id.pickModelBtn).setOnClickListener {
            pickModelDir.launch(null)
        }
        findViewById<Button>(R.id.pickArchiveBtn).setOnClickListener {
            pickModelArchive.launch(arrayOf("*/*"))
        }

        findViewById<Button>(R.id.addSourceBtn).setOnClickListener {
            val host = hostInput.text.toString().trim()
            val port = portInput.text.toString().trim().toIntOrNull()
            val ctrlHost = sourceControlHostInput.text.toString().trim()
            val ctrlText = sourceControlPortInput.text.toString().trim()
            val controlPort = if (ctrlText.isEmpty()) null else ctrlText.toIntOrNull()
            if (host.isEmpty()) {
                Toast.makeText(this, "Enter host", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (port == null || port !in 1..65535) {
                Toast.makeText(this, "Enter a valid port (1-65535)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // control endpoint is optional, but host and port go together
            if (ctrlHost.isEmpty() != (controlPort == null)) {
                Toast.makeText(this, "Control endpoint needs both host and port (or neither)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (controlPort != null && controlPort !in 1..65535) {
                Toast.makeText(this, "Control port must be 1-65535", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val key = "$host:$port"
            val display = if (controlPort != null) "$key -> $ctrlHost:$controlPort" else key
            // replace an existing entry for the same host:port (control endpoint may change)
            val existing = sourceItems.indexOfFirst { it == key || it.startsWith("$key -> ") }
            if (existing >= 0) {
                sourceItems[existing] = display
            } else {
                sourceItems.add(display)
            }
            adapter.notifyDataSetChanged()
            persistSources() // keep the list even if Settings is closed without Save
            hostInput.setText("")
            sourceControlHostInput.setText("")
            sourceControlPortInput.setText("")
        }

        list.setOnItemClickListener { _, _, pos, _ ->
            sourceItems.removeAt(pos)
            adapter.notifyDataSetChanged()
            persistSources()
        }

        findViewById<Button>(R.id.addServerBtn).setOnClickListener {
            val host = serverHostInput.text.toString().trim()
            val portText = serverPortInput.text.toString().trim()
            val port = if (portText.isEmpty()) Prefs.DEFAULT_TEXT_SERVER_PORT else portText.toIntOrNull()
            val words = serverCodeWordsInput.text.toString()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val stops = serverStopWordsInput.text.toString()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            if (host.isEmpty()) {
                Toast.makeText(this, "Enter server host", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (port == null || port !in 1..65535) {
                Toast.makeText(this, "Enter a valid port (1-65535)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (words.isEmpty()) {
                Toast.makeText(this, "Enter at least one code word (comma separated)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // same host:port -> merge code/stop words into the existing entry
            val existing = serverItems.firstOrNull { it.host == host && it.port == port }
            if (existing != null) {
                serverItems[serverItems.indexOf(existing)] = existing.copy(
                    codeWords = (existing.codeWords + words).distinct(),
                    stopWords = (existing.stopWords + stops).distinct()
                )
            } else {
                serverItems.add(TextServer(host, port, words, stops))
            }
            refreshServerDisplay()
            serverAdapter.notifyDataSetChanged()
            persistTextServers() // keep the list even if Settings is closed without Save
            serverHostInput.setText("")
            serverCodeWordsInput.setText("")
            serverStopWordsInput.setText("")
        }

        serverList.setOnItemClickListener { _, _, pos, _ ->
            serverItems.removeAt(pos)
            refreshServerDisplay()
            serverAdapter.notifyDataSetChanged()
            persistTextServers()
        }

        findViewById<Button>(R.id.saveBtn).setOnClickListener {
            val modelPath = modelPathInput.text.toString().trim().ifEmpty { Prefs.defaultModelDir(this) }
            val sources = parseSourceItems()
            val silencePause = silencePauseInput.text.toString().trim().toIntOrNull()
            if (silencePause == null || silencePause !in 0..Prefs.MAX_SILENCE_PAUSE_MS) {
                Toast.makeText(
                    this,
                    "Enter silence pause in ms (0-${Prefs.MAX_SILENCE_PAUSE_MS}, 0 = off)",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val endDialogueTimeout = endDialogueTimeoutInput.text.toString().trim().toIntOrNull()
            if (endDialogueTimeout == null || endDialogueTimeout !in 0..Prefs.MAX_END_DIALOGUE_TIMEOUT_S) {
                Toast.makeText(
                    this,
                    "Enter end dialogue timeout in s (0-${Prefs.MAX_END_DIALOGUE_TIMEOUT_S}, 0 = off)",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val stopPort = stopPortInput.text.toString().trim().toIntOrNull()
            if (stopPort == null || stopPort !in 1..65535) {
                Toast.makeText(this, "Enter stop callback port (1-65535)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val volumeLevel = volumeLevelInput.text.toString().trim().toDoubleOrNull()
            if (volumeLevel == null || volumeLevel !in 0.05..1.0) {
                Toast.makeText(this, "Enter volume level (0.05-1.0)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val listenAudioPort = listenAudioPortInput.text.toString().trim().toIntOrNull()
            if (listenAudioPort == null || listenAudioPort !in 1..65535) {
                Toast.makeText(this, "Enter audio stream port (1-65535)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val listenHttpPort = listenHttpPortInput.text.toString().trim().toIntOrNull()
            if (listenHttpPort == null || listenHttpPort !in 1..65535) {
                Toast.makeText(this, "Enter HTTP API port (1-65535)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Prefs.setModelPath(this, modelPath)
            Prefs.saveSources(this, sources)
            Prefs.setSilencePauseMs(this, silencePause)
            Prefs.setEndDialogueTimeoutS(this, endDialogueTimeout)
            Prefs.setStopCallbackPort(this, stopPort)
            Prefs.setVolumeLevel(this, volumeLevel)
            Prefs.setListenAudioPort(this, listenAudioPort)
            Prefs.setListenHttpPort(this, listenHttpPort)
            Prefs.saveTextServers(this, serverItems)
            Prefs.setUsePhoneMic(this, micCheckBox.isChecked)
            service?.applySilenceSettings(silencePause)
            service?.applyEndDialogueTimeout(endDialogueTimeout)
            service?.applyStopCallbackPort(stopPort)
            service?.applyVolumeLevel(volumeLevel)
            service?.applyListenPorts(listenAudioPort, listenHttpPort)
            service?.applyTextServers(serverItems)
            service?.applyPhoneMic(micCheckBox.isChecked)
            service?.applySettings(sources, modelPath)
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    /** Rebuild the display strings for the text-server list. */
    private fun refreshServerDisplay() {
        serverDisplay.clear()
        serverDisplay.addAll(serverItems.map { it.toString() })
    }

    /** Persist text servers immediately and apply them to a bound service. */
    private fun persistTextServers() {
        Prefs.saveTextServers(this, serverItems)
        service?.applyTextServers(serverItems)
    }

    /**
     * Parse current list entries into AudioSource objects. Accepted formats:
     * "host:port" and "host:port -> ctrlHost:ctrlPort" (control endpoint
     * optional).
     */
    private fun parseSourceItems(): List<AudioSource> = sourceItems.mapNotNull {
        val (audioPart, ctrlPart) = if (it.contains(" -> ")) {
            it.substringBefore(" -> ").trim() to it.substringAfter(" -> ").trim()
        } else {
            it.trim() to null
        }
        val ap = audioPart.split(':')
        if (ap.size != 2) return@mapNotNull null
        val h = ap[0].trim()
        val p = ap[1].trim().toIntOrNull() ?: return@mapNotNull null
        if (h.isEmpty() || p !in 1..65535) return@mapNotNull null
        if (ctrlPart == null) return@mapNotNull AudioSource(h, p)
        val cp = ctrlPart.split(':')
        if (cp.size != 2) return@mapNotNull null
        val ch = cp[0].trim()
        val cport = cp[1].trim().toIntOrNull() ?: return@mapNotNull null
        if (ch.isEmpty() || cport !in 1..65535) return@mapNotNull null
        AudioSource(h, p, ch, cport)
    }

    /** Persist sources immediately and apply them to a bound service. */
    private fun persistSources() {
        val sources = parseSourceItems()
        Prefs.saveSources(this, sources)
        service?.applySettings(sources, Prefs.getModelPath(this))
    }

    /** Copy files from a SAF-picked folder into the app's default model directory. */
    private fun importModelFolder(treeUri: Uri) {
        val destDir = File(Prefs.defaultModelDir(this))
        if (!destDir.exists() && !destDir.mkdirs()) {
            Toast.makeText(this, "Cannot create ${destDir.absolutePath}", Toast.LENGTH_LONG).show()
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
            Toast.makeText(this, "Imported $count file(s) to ${destDir.absolutePath}", Toast.LENGTH_LONG).show()
        } catch (e: Throwable) {
            Toast.makeText(this, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** Extract a ZIP archive picked via SAF into the app's default model directory. */
    private fun importModelArchive(archiveUri: Uri) {
        val destDir = File(Prefs.defaultModelDir(this))
        if (!destDir.exists() && !destDir.mkdirs()) {
            Toast.makeText(this, "Cannot create ${destDir.absolutePath}", Toast.LENGTH_LONG).show()
            return
        }
        val pickBtn = findViewById<Button>(R.id.pickModelBtn)
        val archiveBtn = findViewById<Button>(R.id.pickArchiveBtn)
        pickBtn.isEnabled = false
        archiveBtn.isEnabled = false
        Toast.makeText(this, "Extracting archive…", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(this@SettingsActivity, "Archive is empty or is not a ZIP file", Toast.LENGTH_LONG).show()
                } else {
                    modelPathInput.setText(destDir.absolutePath)
                    Toast.makeText(
                        this@SettingsActivity,
                        "Imported $count file(s), ${bytes / 1048576} MB -> ${destDir.absolutePath}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.onFailure { e ->
                Toast.makeText(this@SettingsActivity, "Import failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onPause() {
        // Persist the dialogue timeout, the stop-callback port, the volume
        // level and the listening-mode ports immediately (like the source/
        // server lists), so they are not lost when Settings is closed
        // without Save.
        persistEndDialogueTimeout()
        persistStopCallbackPort()
        persistVolumeLevel()
        persistListenPorts()
        super.onPause()
    }

    /** Persists the dialogue-timeout field if it holds a valid value. */
    private fun persistEndDialogueTimeout() {
        val v = endDialogueTimeoutInput.text.toString().trim().toIntOrNull() ?: return
        if (v !in 0..Prefs.MAX_END_DIALOGUE_TIMEOUT_S) return
        Prefs.setEndDialogueTimeoutS(this, v)
        service?.applyEndDialogueTimeout(v)
    }

    /** Persists the stop-callback-port field if it holds a valid value. */
    private fun persistStopCallbackPort() {
        val v = stopPortInput.text.toString().trim().toIntOrNull() ?: return
        if (v !in 1..65535) return
        Prefs.setStopCallbackPort(this, v)
        service?.applyStopCallbackPort(v)
    }

    /** Persists the volume-level field if it holds a valid value. */
    private fun persistVolumeLevel() {
        val v = volumeLevelInput.text.toString().trim().toDoubleOrNull() ?: return
        if (v !in 0.05..1.0) return
        Prefs.setVolumeLevel(this, v)
        service?.applyVolumeLevel(v)
    }

    /** Persists the listening-mode ports if both hold valid values. */
    private fun persistListenPorts() {
        val audio = listenAudioPortInput.text.toString().trim().toIntOrNull() ?: return
        val http = listenHttpPortInput.text.toString().trim().toIntOrNull() ?: return
        if (audio !in 1..65535 || http !in 1..65535) return
        Prefs.setListenAudioPort(this, audio)
        Prefs.setListenHttpPort(this, http)
        service?.applyListenPorts(audio, http)
    }

    /** Show only the settings sections that belong to the selected mode. */
    private fun showModeSections(mode: Prefs.AppMode) {
        relaySettingsGroup.visibility = if (mode == Prefs.AppMode.RELAY) View.VISIBLE else View.GONE
        listeningSettingsGroup.visibility = if (mode == Prefs.AppMode.LISTENING) View.VISIBLE else View.GONE
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Persists the phone-mic toggle immediately and applies it to a bound service. */
    private fun persistPhoneMic(enabled: Boolean) {
        Prefs.setUsePhoneMic(this, enabled)
        service?.applyPhoneMic(enabled)
    }

    override fun onDestroy() {
        if (bound) unbindService(conn)
        super.onDestroy()
    }
}
