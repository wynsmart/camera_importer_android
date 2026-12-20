package com.wynsmart.camera_importer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.wynsmart.camera_importer.core.AppLog
import com.wynsmart.camera_importer.core.Format
import com.wynsmart.camera_importer.core.ImportEngine
import com.wynsmart.camera_importer.core.ImportFinished
import com.wynsmart.camera_importer.core.ImportMode
import com.wynsmart.camera_importer.core.ImportProgress
import com.wynsmart.camera_importer.core.NasService
import com.wynsmart.camera_importer.core.RsyncRunner
import com.wynsmart.camera_importer.core.SnapshotInfo
import com.wynsmart.camera_importer.core.SnapshotStore
import com.wynsmart.camera_importer.core.SourceScanner
import com.wynsmart.camera_importer.core.UpdateManager
import com.wynsmart.camera_importer.core.UpdateState
import com.wynsmart.camera_importer.data.AppConfig
import com.wynsmart.camera_importer.data.CameraProfile
import com.wynsmart.camera_importer.data.ConfigStore
import com.wynsmart.camera_importer.data.PostProcessConfig
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : Activity() {

    companion object {
        private const val TAB_IMPORT = 0
        private const val TAB_CAMERAS = 1
        private const val TAB_SETTINGS = 2
        private const val TAB_UPDATE = 3
        private const val REQUEST_SOURCE_TREE = 1001
        private const val STATE_TAB = "tab"
        private const val STATE_CAMERA = "camera"
        private const val STATE_SNAPSHOT = "snapshot"
    }

    private lateinit var configStore: ConfigStore
    private var config = AppConfig.default()
    private lateinit var snapshotStore: SnapshotStore
    private lateinit var importEngine: ImportEngine
    private lateinit var updateManager: UpdateManager
    private val ioExecutor = Executors.newCachedThreadPool()

    private var currentTab = TAB_IMPORT
    private var selectedCameraKey: String? = null
    private var editingCameraOriginalKey: String? = null
    private var pendingSourceUri: String = ""
    private var importRunning = false
    private var modeDirect = false
    private var selectedSnapshotName: String? = null
    private var snapshots: List<SnapshotInfo> = emptyList()
    private var importCameraKeys: List<String> = emptyList()
    private var cameraTabKeys: List<String> = emptyList()
    private var snapshotLoadToken = 0
    private var suppressImportCameraCallback = false
    private var suppressCameraTabCallback = false
    private var suppressSnapshotCallback = false

    private lateinit var tabImport: Button
    private lateinit var tabCameras: Button
    private lateinit var tabSettings: Button
    private lateinit var tabUpdate: Button
    private lateinit var tabContainer: FrameLayout
    private lateinit var importTabView: View
    private lateinit var camerasTabView: View
    private lateinit var settingsTabView: View
    private lateinit var updateTabView: View

    private lateinit var importCameraSpinner: Spinner
    private lateinit var importModeGroup: RadioGroup
    private lateinit var modeFull: RadioButton
    private lateinit var modeDirectButton: RadioButton
    private lateinit var snapshotLabel: TextView
    private lateinit var snapshotSpinner: Spinner
    private lateinit var refreshSnapshotsButton: Button
    private lateinit var deleteSnapshotButton: Button
    private lateinit var dryRunCheckBox: CheckBox
    private lateinit var startImportButton: Button
    private lateinit var cancelImportButton: Button
    private lateinit var importStage: TextView
    private lateinit var importStatus: TextView
    private lateinit var importProgress: ProgressBar
    private lateinit var importCurrentFile: TextView
    private lateinit var clearLogButton: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var importLog: TextView

    private lateinit var cameraSpinner: Spinner
    private lateinit var cameraLabelEdit: EditText
    private lateinit var cameraKeyEdit: EditText
    private lateinit var cameraSourceName: TextView
    private lateinit var cameraSourceUri: TextView
    private lateinit var selectSourceButton: Button
    private lateinit var renameRulesEdit: EditText
    private lateinit var skipFoldersEdit: EditText
    private lateinit var saveCameraButton: Button
    private lateinit var addCameraButton: Button
    private lateinit var deleteCameraButton: Button
    private lateinit var cameraStatus: TextView

    private lateinit var cachePathText: TextView
    private lateinit var cacheSpaceText: TextView
    private lateinit var nasUrlEdit: EditText
    private lateinit var nasPasswordEdit: EditText
    private lateinit var retryCountEdit: EditText
    private lateinit var timeoutEdit: EditText
    private lateinit var contimeoutEdit: EditText
    private lateinit var saveSettingsButton: Button
    private lateinit var testNasButton: Button
    private lateinit var nasStatus: TextView
    private lateinit var rsyncStatusText: TextView

    private lateinit var updateVersionText: TextView
    private lateinit var updateStatus: TextView
    private lateinit var updateProgress: ProgressBar
    private lateinit var checkUpdateButton: Button
    private lateinit var installUpdateButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        configStore = ConfigStore(this)
        config = configStore.load()
        snapshotStore = SnapshotStore(this)
        importEngine = ImportEngine(this)
        updateManager = UpdateManager(this)

        selectedCameraKey = savedInstanceState?.getString(STATE_CAMERA)
            ?.takeIf { config.cameras.containsKey(it) }
            ?: config.cameras.keys.firstOrNull()
        editingCameraOriginalKey = selectedCameraKey
        selectedSnapshotName = savedInstanceState?.getString(STATE_SNAPSHOT)
        currentTab = savedInstanceState?.getInt(STATE_TAB, TAB_IMPORT) ?: TAB_IMPORT

        setContentView(R.layout.activity_main)
        buildTabs()
        bindImportTab()
        bindCameraTab()
        bindSettingsTab()
        bindUpdateTab()
        setupTabs()
        setupLog()
        setupImportListeners()
        setupCameraListeners()
        setupSettingsListeners()
        setupUpdateListeners()

        loadSettingsIntoFields()
        refreshAllCameraViews(loadEditor = true)
        refreshCacheInfo()
        refreshRsyncStatus()
        importEngine.onProgress = { progress -> renderImportProgress(progress) }
        importEngine.onFinished = { finished -> renderImportFinished(finished) }

        selectTab(currentTab)
        renderUpdateState(updateManager.currentState())
        updateManager.checkForUpdate()
    }

    override fun onResume() {
        super.onResume()
        if (!::updateManager.isInitialized) return
        val prefs = getSharedPreferences(InstallResultReceiver.PREFS, MODE_PRIVATE)
        val message = prefs.getString(InstallResultReceiver.KEY_MESSAGE, null)
        if (message != null) {
            updateManager.showInstallMessage(message)
            prefs.edit().remove(InstallResultReceiver.KEY_MESSAGE).apply()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, currentTab)
        outState.putString(STATE_CAMERA, selectedCameraKey)
        outState.putString(STATE_SNAPSHOT, selectedSnapshotName)
    }

    override fun onDestroy() {
        AppLog.listener = null
        importEngine.onProgress = null
        importEngine.onFinished = null
        updateManager.listener = null
        importEngine.shutdown()
        updateManager.shutdown()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (importRunning) {
            Toast.makeText(this, "导入进行中，请先在导入页取消后再退出", Toast.LENGTH_SHORT).show()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun buildTabs() {
        tabImport = findViewById(R.id.tabImport)
        tabCameras = findViewById(R.id.tabCameras)
        tabSettings = findViewById(R.id.tabSettings)
        tabUpdate = findViewById(R.id.tabUpdate)
        tabContainer = findViewById(R.id.tabContainer)
        importTabView = layoutInflater.inflate(R.layout.view_import, tabContainer, false)
        camerasTabView = layoutInflater.inflate(R.layout.view_cameras, tabContainer, false)
        settingsTabView = layoutInflater.inflate(R.layout.view_settings, tabContainer, false)
        updateTabView = layoutInflater.inflate(R.layout.view_update, tabContainer, false)
        tabContainer.addView(importTabView)
        tabContainer.addView(camerasTabView)
        tabContainer.addView(settingsTabView)
        tabContainer.addView(updateTabView)
    }

    private fun bindImportTab() {
        importCameraSpinner = importTabView.findViewById(R.id.importCameraSpinner)
        importModeGroup = importTabView.findViewById(R.id.importModeGroup)
        modeFull = importTabView.findViewById(R.id.modeFull)
        modeDirectButton = importTabView.findViewById(R.id.modeDirect)
        snapshotLabel = importTabView.findViewById(R.id.snapshotLabel)
        snapshotSpinner = importTabView.findViewById(R.id.snapshotSpinner)
        refreshSnapshotsButton = importTabView.findViewById(R.id.refreshSnapshotsButton)
        deleteSnapshotButton = importTabView.findViewById(R.id.deleteSnapshotButton)
        dryRunCheckBox = importTabView.findViewById(R.id.dryRunCheckBox)
        startImportButton = importTabView.findViewById(R.id.startImportButton)
        cancelImportButton = importTabView.findViewById(R.id.cancelImportButton)
        importStage = importTabView.findViewById(R.id.importStage)
        importStatus = importTabView.findViewById(R.id.importStatus)
        importProgress = importTabView.findViewById(R.id.importProgress)
        importCurrentFile = importTabView.findViewById(R.id.importCurrentFile)
        clearLogButton = importTabView.findViewById(R.id.clearLogButton)
        logScroll = importTabView.findViewById(R.id.logScroll)
        importLog = importTabView.findViewById(R.id.importLog)
    }

    private fun bindCameraTab() {
        cameraSpinner = camerasTabView.findViewById(R.id.cameraSpinner)
        cameraLabelEdit = camerasTabView.findViewById(R.id.cameraLabelEdit)
        cameraKeyEdit = camerasTabView.findViewById(R.id.cameraKeyEdit)
        cameraSourceName = camerasTabView.findViewById(R.id.cameraSourceName)
        cameraSourceUri = camerasTabView.findViewById(R.id.cameraSourceUri)
        selectSourceButton = camerasTabView.findViewById(R.id.selectSourceButton)
        renameRulesEdit = camerasTabView.findViewById(R.id.renameRulesEdit)
        skipFoldersEdit = camerasTabView.findViewById(R.id.skipFoldersEdit)
        saveCameraButton = camerasTabView.findViewById(R.id.saveCameraButton)
        addCameraButton = camerasTabView.findViewById(R.id.addCameraButton)
        deleteCameraButton = camerasTabView.findViewById(R.id.deleteCameraButton)
        cameraStatus = camerasTabView.findViewById(R.id.cameraStatus)
    }

    private fun bindSettingsTab() {
        cachePathText = settingsTabView.findViewById(R.id.cachePathText)
        cacheSpaceText = settingsTabView.findViewById(R.id.cacheSpaceText)
        nasUrlEdit = settingsTabView.findViewById(R.id.nasUrlEdit)
        nasPasswordEdit = settingsTabView.findViewById(R.id.nasPasswordEdit)
        retryCountEdit = settingsTabView.findViewById(R.id.retryCountEdit)
        timeoutEdit = settingsTabView.findViewById(R.id.timeoutEdit)
        contimeoutEdit = settingsTabView.findViewById(R.id.contimeoutEdit)
        saveSettingsButton = settingsTabView.findViewById(R.id.saveSettingsButton)
        testNasButton = settingsTabView.findViewById(R.id.testNasButton)
        nasStatus = settingsTabView.findViewById(R.id.nasStatus)
        rsyncStatusText = settingsTabView.findViewById(R.id.rsyncStatusText)
    }

    private fun bindUpdateTab() {
        updateVersionText = updateTabView.findViewById(R.id.updateVersionText)
        updateStatus = updateTabView.findViewById(R.id.updateStatus)
        updateProgress = updateTabView.findViewById(R.id.updateProgress)
        checkUpdateButton = updateTabView.findViewById(R.id.checkUpdateButton)
        installUpdateButton = updateTabView.findViewById(R.id.installUpdateButton)
    }

    private fun setupTabs() {
        val buttons = listOf(tabImport, tabCameras, tabSettings, tabUpdate)
        val views = listOf(importTabView, camerasTabView, settingsTabView, updateTabView)
        buttons.forEachIndexed { index, button ->
            button.setOnClickListener { selectTab(index) }
        }
        for (index in buttons.indices) {
            buttons[index].isSelected = index == currentTab
            views[index].visibility = if (index == currentTab) View.VISIBLE else View.GONE
        }
    }

    private fun selectTab(index: Int) {
        currentTab = index
        val buttons = listOf(tabImport, tabCameras, tabSettings, tabUpdate)
        val views = listOf(importTabView, camerasTabView, settingsTabView, updateTabView)
        for (i in buttons.indices) {
            buttons[i].isSelected = i == index
            views[i].visibility = if (i == index) View.VISIBLE else View.GONE
        }
        when (index) {
            TAB_SETTINGS -> refreshCacheInfo()
            TAB_UPDATE -> if (::updateManager.isInitialized) {
                renderUpdateState(updateManager.currentState())
            }
        }
    }

    private fun setupLog() {
        importLog.text = AppLog.snapshot().takeLast(400).joinToString("") { formatLogLine(it) }
        AppLog.listener = { line ->
            runOnUiThread { appendLogLine(line) }
        }
        clearLogButton.setOnClickListener {
            AppLog.clearView()
            importLog.text = ""
        }
    }

    private fun formatLogLine(line: AppLog.Line): String {
        val tag = when (line.level) {
            "step" -> "STEP"
            "warn" -> "WARN"
            "error" -> "ERR"
            "success" -> "OK"
            else -> "INFO"
        }
        return "${line.time} [$tag] ${line.message}\n"
    }

    private fun appendLogLine(line: AppLog.Line) {
        importLog.append(formatLogLine(line))
        if (importLog.length() > 60000) {
            val text = importLog.text.toString()
            importLog.text = text.substring((text.length - 50000).coerceAtLeast(0))
        }
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setupImportListeners() {
        importCameraSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressImportCameraCallback) return
                val key = importCameraKeys.getOrNull(position) ?: return
                if (key != selectedCameraKey) {
                    selectedCameraKey = key
                    selectedSnapshotName = null
                    loadSnapshots()
                    updateImportControls()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        importModeGroup.setOnCheckedChangeListener { _, checkedId ->
            modeDirect = checkedId == R.id.modeDirect
            if (modeDirect && !importRunning && snapshots.isEmpty()) {
                loadSnapshots()
            }
            updateImportControls()
        }

        snapshotSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSnapshotCallback) return
                val next = snapshots.getOrNull(position)?.timestamp
                if (next != selectedSnapshotName) {
                    selectedSnapshotName = next
                    updateImportControls()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        refreshSnapshotsButton.setOnClickListener {
            if (!importRunning) loadSnapshots()
        }

        deleteSnapshotButton.setOnClickListener {
            deleteSelectedSnapshot()
        }

        startImportButton.setOnClickListener { startImport() }
        cancelImportButton.setOnClickListener {
            importEngine.cancel()
            importStatus.text = "正在取消…"
            cancelImportButton.isEnabled = false
        }
    }

    private fun setupCameraListeners() {
        cameraSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressCameraTabCallback) return
                val key = cameraTabKeys.getOrNull(position) ?: return
                if (key != editingCameraOriginalKey) {
                    editingCameraOriginalKey = key
                    loadCameraEditor(key)
                    selectedCameraKey = key
                    selectedSnapshotName = null
                    refreshImportCameraSpinner()
                    if (!importRunning) loadSnapshots()
                    updateImportControls()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        selectSourceButton.setOnClickListener {
            if (editingCameraOriginalKey == null) {
                showCameraError("请先新建或选择一个相机")
                return@setOnClickListener
            }
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(intent, REQUEST_SOURCE_TREE)
        }

        saveCameraButton.setOnClickListener { saveCamera() }
        addCameraButton.setOnClickListener { addCamera() }
        deleteCameraButton.setOnClickListener { deleteCurrentCamera() }
    }

    private fun setupSettingsListeners() {
        saveSettingsButton.setOnClickListener {
            val parsed = readSettingsFields() ?: return@setOnClickListener
            if (!persistSettings(parsed)) return@setOnClickListener
            nasStatus.setTextColor(getColor(R.color.success))
            nasStatus.text = "设置已保存"
            AppLog.info("设置已保存")
        }

        testNasButton.setOnClickListener {
            val parsed = readSettingsFields() ?: return@setOnClickListener
            if (!persistSettings(parsed)) return@setOnClickListener
            testNasButton.isEnabled = false
            nasStatus.setTextColor(getColor(R.color.text_secondary))
            nasStatus.text = "设置已保存，正在测试 NAS 连接…"
            ioExecutor.execute {
                val result = NasService.check(applicationContext, parsed)
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    testNasButton.isEnabled = true
                    nasStatus.setTextColor(getColor(if (result.ok) R.color.success else R.color.danger))
                    nasStatus.text = result.message
                }
            }
        }
    }

    private fun persistSettings(parsed: AppConfig): Boolean {
        return try {
            config = parsed
            configStore.save(config)
            true
        } catch (e: Exception) {
            nasStatus.setTextColor(getColor(R.color.danger))
            nasStatus.text = "保存失败：${e.message ?: e.javaClass.simpleName}"
            false
        }
    }

    private fun setupUpdateListeners() {
        updateVersionText.text = "当前版本 v${BuildConfig.VERSION_NAME}"
        checkUpdateButton.setOnClickListener { updateManager.checkForUpdate() }
        installUpdateButton.setOnClickListener {
            if (importRunning) {
                Toast.makeText(this, "导入进行中，暂不能安装更新", Toast.LENGTH_SHORT).show()
                renderUpdateState(updateManager.currentState())
                return@setOnClickListener
            }
            updateManager.install()
        }
        updateManager.listener = { state -> renderUpdateState(state) }
    }

    private fun loadSettingsIntoFields() {
        nasUrlEdit.setText(config.nasRsyncUrl)
        nasPasswordEdit.setText(config.nasPassword)
        retryCountEdit.setText(config.retryCount.toString())
        timeoutEdit.setText(config.rsyncTimeoutSec.toString())
        contimeoutEdit.setText(config.rsyncContimeoutSec.toString())
    }

    private fun readSettingsFields(): AppConfig? {
        val retry = retryCountEdit.text.toString().trim().toIntOrNull()
        val timeout = timeoutEdit.text.toString().trim().toIntOrNull()
        val contimeout = contimeoutEdit.text.toString().trim().toIntOrNull()
        val url = nasUrlEdit.text.toString().trim()
        val password = nasPasswordEdit.text.toString()
        val message = when {
            retry == null || retry !in 1..5 -> "重试次数必须是 1–5 的整数"
            timeout == null || timeout < 0 -> "I/O 超时必须是大于等于 0 的整数"
            contimeout == null || contimeout < 0 -> "连接超时必须是大于等于 0 的整数"
            else -> null
        }
        if (message != null) {
            nasStatus.setTextColor(getColor(R.color.danger))
            nasStatus.text = message
            return null
        }
        return config.copy(
            nasRsyncUrl = url,
            nasPassword = password,
            retryCount = retry!!,
            rsyncTimeoutSec = timeout!!,
            rsyncContimeoutSec = contimeout!!,
        ).sanitized()
    }

    private fun refreshCacheInfo() {
        runCatching {
            val root = snapshotStore.cacheRoot()
            val stat = StatFs(root.absolutePath)
            cachePathText.text = root.absolutePath
            cacheSpaceText.text = "可用 ${Format.size(stat.availableBytes)} / 总计 ${Format.size(stat.totalBytes)}"
        }.onFailure {
            cachePathText.text = "无法访问缓存目录：${it.message ?: it.javaClass.simpleName}"
            cacheSpaceText.text = ""
        }
    }

    private fun refreshRsyncStatus() {
        rsyncStatusText.text = "正在检测…"
        ioExecutor.execute {
            val text = try {
                val runner = RsyncRunner(applicationContext)
                "可用 · ${runner.version()}"
            } catch (e: Exception) {
                "不可用 · ${e.message ?: e.javaClass.simpleName}"
            }
            runOnUiThread {
                if (!isDestroyed) rsyncStatusText.text = text
            }
        }
    }

    private fun refreshAllCameraViews(loadEditor: Boolean) {
        refreshImportCameraSpinner()
        refreshCameraTabSpinner()
        if (loadEditor) loadCameraEditor(editingCameraOriginalKey)
        loadSnapshots()
        updateImportControls()
    }

    private fun refreshImportCameraSpinner() {
        val keys = config.cameras.keys.toList()
        importCameraKeys = keys
        if (selectedCameraKey == null || !keys.contains(selectedCameraKey)) {
            selectedCameraKey = keys.firstOrNull()
        }
        val labels = if (keys.isEmpty()) {
            listOf("尚未添加相机")
        } else {
            keys.map { key -> config.cameras[key]?.label?.takeIf { it.isNotBlank() } ?: key }
        }
        suppressImportCameraCallback = true
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        importCameraSpinner.adapter = adapter
        val index = keys.indexOf(selectedCameraKey)
        if (index >= 0) importCameraSpinner.setSelection(index, false)
        suppressImportCameraCallback = false
    }

    private fun refreshCameraTabSpinner() {
        val keys = config.cameras.keys.toList()
        cameraTabKeys = keys
        if (editingCameraOriginalKey == null || !keys.contains(editingCameraOriginalKey)) {
            editingCameraOriginalKey = selectedCameraKey ?: keys.firstOrNull()
        }
        val labels = if (keys.isEmpty()) {
            listOf("尚未添加相机")
        } else {
            keys.map { key -> config.cameras[key]?.label?.takeIf { it.isNotBlank() } ?: key }
        }
        suppressCameraTabCallback = true
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        cameraSpinner.adapter = adapter
        val index = keys.indexOf(editingCameraOriginalKey)
        if (index >= 0) cameraSpinner.setSelection(index, false)
        suppressCameraTabCallback = false
    }

    private fun loadCameraEditor(key: String?) {
        val profile = key?.let { config.cameras[it] }
        if (profile == null) {
            editingCameraOriginalKey = null
            pendingSourceUri = ""
            cameraLabelEdit.setText("")
            cameraKeyEdit.setText("")
            cameraSourceName.text = "尚未选择"
            cameraSourceUri.text = ""
            renameRulesEdit.setText("")
            skipFoldersEdit.setText("")
            setCameraEditorEnabled(false)
            cameraStatus.setTextColor(getColor(R.color.text_secondary))
            cameraStatus.text = if (config.cameras.isEmpty()) "还没有相机，请点击「新建相机」" else ""
            return
        }
        editingCameraOriginalKey = key
        setCameraEditorEnabled(true)
        pendingSourceUri = profile.sourceUri
        cameraLabelEdit.setText(profile.label)
        cameraKeyEdit.setText(profile.key)
        cameraSourceName.text = if (profile.sourceUri.isBlank()) {
            "尚未选择"
        } else {
            SourceScanner.displayName(this, profile.sourceUri)
        }
        cameraSourceUri.text = profile.sourceUri
        renameRulesEdit.setText(
            profile.postProcess.renameExtensions.entries.joinToString("\n") { "${it.key}=${it.value}" },
        )
        skipFoldersEdit.setText(profile.postProcess.skipFolders.joinToString("\n"))
        cameraStatus.setTextColor(getColor(R.color.accent))
        cameraStatus.text = ""
    }

    private fun setCameraEditorEnabled(enabled: Boolean) {
        cameraLabelEdit.isEnabled = enabled
        cameraKeyEdit.isEnabled = enabled
        selectSourceButton.isEnabled = enabled
        renameRulesEdit.isEnabled = enabled
        skipFoldersEdit.isEnabled = enabled
        saveCameraButton.isEnabled = enabled
        deleteCameraButton.isEnabled = enabled
    }

    private fun saveCamera() {
        val originalKey = editingCameraOriginalKey
        if (originalKey == null) {
            showCameraError("请先新建或选择一个相机")
            return
        }
        val label = cameraLabelEdit.text.toString().trim()
        val key = cameraKeyEdit.text.toString().trim()
        if (label.isEmpty()) {
            showCameraError("显示名称不能为空")
            return
        }
        if (!ConfigStore.KEY_PATTERN.matches(key)) {
            showCameraError("Key 只能包含字母、数字、点、下划线和短横线")
            return
        }
        if (key != originalKey && config.cameras.containsKey(key)) {
            showCameraError("Key 已存在: $key")
            return
        }
        val rename = linkedMapOf<String, String>()
        for (raw in renameRulesEdit.text.toString().lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val separator = line.indexOf('=')
            if (separator <= 0 || separator == line.length - 1) {
                showCameraError("重命名规则格式不正确: $line（应为 源后缀=追加后缀）")
                return
            }
            val from = line.substring(0, separator).trim()
            val to = line.substring(separator + 1).trim()
            if (from.isEmpty() || to.isEmpty()) {
                showCameraError("重命名规则不能有空后缀: $line")
                return
            }
            rename[from] = to
        }
        val skipFolders = skipFoldersEdit.text.toString().lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val profile = CameraProfile(
            key = key,
            label = label,
            sourceUri = pendingSourceUri.trim(),
            postProcess = PostProcessConfig(rename, skipFolders),
        )
        val newCameras = linkedMapOf<String, CameraProfile>()
        for ((existingKey, existingProfile) in config.cameras) {
            if (existingKey == originalKey) {
                newCameras[key] = profile
            } else {
                newCameras[existingKey] = existingProfile
            }
        }
        if (!newCameras.containsKey(key)) newCameras[key] = profile
        config = config.copy(cameras = newCameras)
        configStore.save(config)
        editingCameraOriginalKey = key
        selectedCameraKey = key
        if (key != originalKey) selectedSnapshotName = null
        refreshImportCameraSpinner()
        refreshCameraTabSpinner()
        loadCameraEditor(key)
        loadSnapshots()
        updateImportControls()
        cameraStatus.setTextColor(getColor(R.color.success))
        cameraStatus.text = if (profile.sourceUri.isBlank()) {
            "已保存，但尚未选择来源文件夹"
        } else {
            "已保存"
        }
        AppLog.info("相机配置已保存: ${profile.label} (${profile.key})")
    }

    private fun addCamera() {
        var index = config.cameras.size + 1
        var key = "Camera$index"
        while (config.cameras.containsKey(key)) {
            index++
            key = "Camera$index"
        }
        val profile = CameraProfile(
            key = key,
            label = "新相机 $index",
        )
        val newCameras = linkedMapOf<String, CameraProfile>()
        newCameras.putAll(config.cameras)
        newCameras[key] = profile
        config = config.copy(cameras = newCameras)
        configStore.save(config)
        editingCameraOriginalKey = key
        selectedCameraKey = key
        selectedSnapshotName = null
        refreshImportCameraSpinner()
        refreshCameraTabSpinner()
        loadCameraEditor(key)
        loadSnapshots()
        updateImportControls()
        cameraStatus.setTextColor(getColor(R.color.accent))
        cameraStatus.text = "已创建新相机，请填写并保存"
    }

    private fun deleteCurrentCamera() {
        val key = editingCameraOriginalKey
        val profile = key?.let { config.cameras[it] } ?: return
        AlertDialog.Builder(this)
            .setTitle("删除相机")
            .setMessage("删除「${profile.label}」的配置？缓存快照不会自动删除。")
            .setPositiveButton("删除") { _, _ ->
                val newCameras = linkedMapOf<String, CameraProfile>()
                for ((existingKey, existingProfile) in config.cameras) {
                    if (existingKey != key) newCameras[existingKey] = existingProfile
                }
                config = config.copy(cameras = newCameras)
                configStore.save(config)
                selectedCameraKey = newCameras.keys.firstOrNull()
                editingCameraOriginalKey = selectedCameraKey
                selectedSnapshotName = null
                refreshImportCameraSpinner()
                refreshCameraTabSpinner()
                loadCameraEditor(editingCameraOriginalKey)
                loadSnapshots()
                updateImportControls()
                cameraStatus.setTextColor(getColor(R.color.accent))
                cameraStatus.text = "已删除相机配置"
                AppLog.info("已删除相机配置: ${profile.label} (${profile.key})")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showCameraError(message: String) {
        cameraStatus.setTextColor(getColor(R.color.danger))
        cameraStatus.text = message
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SOURCE_TREE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        SourceScanner.persistReadPermission(this, uri)
        pendingSourceUri = uri.toString()
        cameraSourceName.text = SourceScanner.displayName(this, pendingSourceUri)
        cameraSourceUri.text = pendingSourceUri
        cameraStatus.setTextColor(getColor(R.color.accent))
        cameraStatus.text = "已选择来源文件夹，点击「保存相机」后生效"
    }

    private fun loadSnapshots() {
        val key = selectedCameraKey
        snapshotLoadToken++
        val token = snapshotLoadToken
        if (key == null) {
            snapshots = emptyList()
            selectedSnapshotName = null
            populateSnapshotSpinner()
            updateImportControls()
            return
        }
        ioExecutor.execute {
            val list = runCatching { snapshotStore.list(key) }.getOrElse {
                AppLog.error("读取缓存快照失败: ${it.message ?: it.javaClass.simpleName}")
                emptyList()
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (token != snapshotLoadToken || key != selectedCameraKey) return@runOnUiThread
                snapshots = list
                if (selectedSnapshotName == null || list.none { it.timestamp == selectedSnapshotName }) {
                    selectedSnapshotName = list.firstOrNull()?.timestamp
                }
                populateSnapshotSpinner()
                updateImportControls()
            }
        }
    }

    private fun populateSnapshotSpinner() {
        val labels = if (snapshots.isEmpty()) {
            listOf("（没有缓存快照）")
        } else {
            snapshots.map { "${it.timestamp} · ${it.fileCount} 个文件 · ${Format.size(it.totalBytes)}" }
        }
        suppressSnapshotCallback = true
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        snapshotSpinner.adapter = adapter
        val index = snapshots.indexOfFirst { it.timestamp == selectedSnapshotName }
        if (index >= 0) snapshotSpinner.setSelection(index, false)
        suppressSnapshotCallback = false
    }

    private fun deleteSelectedSnapshot() {
        val name = selectedSnapshotName ?: return
        val snapshot = snapshots.firstOrNull { it.timestamp == name } ?: return
        AlertDialog.Builder(this)
            .setTitle("删除缓存快照")
            .setMessage("永久删除 $name（${snapshot.fileCount} 个文件，${Format.size(snapshot.totalBytes)}）？\n请确认 NAS 上已有完整副本。")
            .setPositiveButton("删除") { _, _ ->
                ioExecutor.execute {
                    val ok = runCatching { snapshotStore.delete(snapshot.path) }
                        .getOrElse {
                            AppLog.error("删除快照失败: ${it.message ?: it.javaClass.simpleName}")
                            false
                        }
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        selectedSnapshotName = null
                        loadSnapshots()
                        refreshCacheInfo()
                        if (!ok) Toast.makeText(this, "删除快照失败", Toast.LENGTH_SHORT).show()
                        else AppLog.info("已删除缓存快照: $name")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startImport() {
        if (importRunning) return
        val key = selectedCameraKey
        val profile = key?.let { config.cameras[it] }
        if (key == null || profile == null) {
            Toast.makeText(this, "请先在相机页添加相机", Toast.LENGTH_SHORT).show()
            return
        }
        if (!modeDirect && profile.sourceUri.isBlank()) {
            Toast.makeText(this, "请先在相机页为「${profile.label}」选择来源文件夹", Toast.LENGTH_SHORT).show()
            return
        }
        if (modeDirect && selectedSnapshotName == null) {
            Toast.makeText(this, "请先选择一个缓存快照", Toast.LENGTH_SHORT).show()
            return
        }
        val dryRun = dryRunCheckBox.isChecked
        if (!dryRun && NasService.parseUrl(config.nasRsyncUrl) == null) {
            Toast.makeText(this, "NAS 地址格式不正确，请先在设置页填写", Toast.LENGTH_SHORT).show()
            return
        }

        importRunning = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        importStage.text = "准备中"
        importStatus.setTextColor(getColor(R.color.text_primary))
        importStatus.text = "正在启动导入…"
        importProgress.progress = 0
        importCurrentFile.text = ""
        updateImportControls()
        AppLog.step(
            if (modeDirect) {
                "===== 开始快照直传（${if (dryRun) "预演" else "正式"}） ====="
            } else {
                "===== 开始完整导入（${if (dryRun) "预演" else "正式"}） ====="
            },
        )
        importEngine.start(
            config = config,
            cameraKey = key,
            mode = if (modeDirect) ImportMode.DIRECT else ImportMode.FULL,
            snapshotName = if (modeDirect) selectedSnapshotName else null,
            dryRun = dryRun,
        )
    }

    private fun renderImportProgress(progress: ImportProgress) {
        importStage.text = "阶段 ${progress.stageNum}/${progress.totalStages} · ${progress.stage}"
        importStatus.text = progress.message
        val percent = progress.overallPercent
            ?: progress.filePercent
            ?: progress.doneFiles?.let { done ->
                progress.totalFiles?.takeIf { it > 0 }?.let { total -> done * 100.0 / total }
            }
        if (percent != null) {
            importProgress.progress = percent.roundToInt().coerceIn(0, 100)
        }
        val parts = mutableListOf<String>()
        progress.currentFile?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        progress.filePercent?.let { parts.add("${it.roundToInt()}%") }
        if (progress.doneFiles != null && progress.totalFiles != null) {
            parts.add("${progress.doneFiles}/${progress.totalFiles}")
        }
        importCurrentFile.text = parts.joinToString("  ")
    }

    private fun renderImportFinished(finished: ImportFinished) {
        importRunning = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        importProgress.progress = 100
        if (finished.success) {
            importStage.text = "完成"
            importStatus.setTextColor(getColor(R.color.success))
            importStatus.text = "导入完成"
            if (finished.snapshotName != null) selectedSnapshotName = finished.snapshotName
            Toast.makeText(this, "导入完成", Toast.LENGTH_SHORT).show()
        } else if (finished.cancelled) {
            importStage.text = "已取消"
            importStatus.setTextColor(getColor(R.color.warning))
            importStatus.text = "任务已取消"
        } else {
            importStage.text = "失败"
            importStatus.setTextColor(getColor(R.color.danger))
            importStatus.text = "导入失败：${finished.message}"
            if (finished.snapshotName != null) selectedSnapshotName = finished.snapshotName
            Toast.makeText(this, "导入失败", Toast.LENGTH_SHORT).show()
        }
        importCurrentFile.text = ""
        updateImportControls()
        loadSnapshots()
        refreshCacheInfo()
    }

    private fun updateImportControls() {
        val hasCamera = config.cameras.isNotEmpty()
        importCameraSpinner.isEnabled = !importRunning && hasCamera
        modeFull.isEnabled = !importRunning && hasCamera
        modeDirectButton.isEnabled = !importRunning && hasCamera
        dryRunCheckBox.isEnabled = !importRunning && hasCamera
        refreshSnapshotsButton.isEnabled = !importRunning && hasCamera
        deleteSnapshotButton.isEnabled = !importRunning && selectedSnapshotName != null
        snapshotSpinner.isEnabled = !importRunning && hasCamera && snapshots.isNotEmpty()
        startImportButton.isEnabled = !importRunning && hasCamera &&
            (modeDirect || modeFull.isChecked) &&
            (!modeDirect || selectedSnapshotName != null)
        cancelImportButton.isEnabled = importRunning
        startImportButton.text = if (importRunning) "导入中…" else "开始导入"
        snapshotLabel.alpha = 1f
        snapshotSpinner.alpha = 1f
        if (::installUpdateButton.isInitialized && ::updateManager.isInitialized) {
            renderUpdateState(updateManager.currentState())
        }
    }

    private fun renderUpdateState(state: UpdateState) {
        if (!::updateStatus.isInitialized) return
        updateVersionText.text = if (state.updateVersion != null) {
            "当前版本 v${BuildConfig.VERSION_NAME} · 最新 v${state.updateVersion}"
        } else {
            "当前版本 v${BuildConfig.VERSION_NAME}"
        }
        updateStatus.text = state.status
        if (state.progressVisible && state.progress != null) {
            updateProgress.visibility = View.VISIBLE
            updateProgress.progress = state.progress
        } else {
            updateProgress.visibility = View.GONE
        }
        checkUpdateButton.isEnabled = !state.busy
        installUpdateButton.isEnabled = state.installReady && !importRunning
    }
}
