package com.winboot.usb.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.winboot.usb.engine.AutoUnattendGenerator
import com.winboot.usb.engine.BootMediaEngine
import com.winboot.usb.engine.FlashRequest
import com.winboot.usb.iso.IsoChecksum
import com.winboot.usb.iso.IsoInspector
import com.winboot.usb.log.ProcessLogStore
import com.winboot.usb.model.BootMode
import com.winboot.usb.model.FlashPhase
import com.winboot.usb.model.FlashProgress
import com.winboot.usb.model.FormatConfig
import com.winboot.usb.model.Formatters
import com.winboot.usb.model.IsoInfo
import com.winboot.usb.model.LogEntry
import com.winboot.usb.model.LogLevel
import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.model.UsbDriveInfo
import com.winboot.usb.model.Win11BypassOptions
import com.winboot.usb.model.WindowsConfigPreset
import com.winboot.usb.service.FlashForegroundService
import com.winboot.usb.usb.UsbDriveMonitor
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class MainUiState(
    val selectedIso: IsoInfo? = null,
    val isInspectingIso: Boolean = false,
    val isHashingIso: Boolean = false,
    val isoHashProgress: Float = 0f,
    val isoSha256: String? = null,
    val isoMd5: String? = null,
    val expectedHashInput: String = "",
    val hashError: String? = null,
    val availableDrives: List<UsbDriveInfo> = emptyList(),
    val selectedDriveId: Int? = null,
    val bootMode: BootMode = BootMode.WINDOWS_UEFI_FAT32,
    val selectedPreset: WindowsConfigPreset = WindowsConfigPreset.CUSTOM,
    val formatConfig: FormatConfig = FormatConfig(
        volumeLabel = "WINBOOT",
        partitionScheme = PartitionScheme.GPT
    ),
    val bypassOptions: Win11BypassOptions = Win11BypassOptions(),
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val progress: FlashProgress = FlashProgress(),
    val activeProcessIsFormatOnly: Boolean = false,
    val logs: List<LogEntry> = emptyList(),
    val previousLogs: List<LogEntry> = emptyList(),
    val previousSessionInterrupted: Boolean = false,
    val previousSessionSummary: String? = null,
    val showPreviousInterruptedBanner: Boolean = false,
    val showCustomizeDialog: Boolean = false,
    val showConfirmDialog: Boolean = false,
    val showFormatConfirmDialog: Boolean = false,
    val showDeepCleanConfirmDialog: Boolean = false,
    val showBadBlockDialog: Boolean = false,
    val showCancelConfirmDialog: Boolean = false,
    val showXmlPreviewDialog: Boolean = false,
    val interruptMessage: String? = null,
    val returnToStartTick: Int = 0
) {
    val isBatterySafe: Boolean
        get() = batteryPercent > MIN_BATTERY_PERCENT

    val selectedDrive: UsbDriveInfo?
        get() = availableDrives.firstOrNull { it.deviceId == selectedDriveId }
            ?: availableDrives.firstOrNull()

    val isDriveTooSmallForIso: Boolean
        get() {
            val cap = selectedDrive?.capacityBytes ?: return false
            val iso = selectedIso ?: return false
            return !iso.isCompressedImage && cap < iso.sizeBytes
        }

    val hashMatchStatus: IsoChecksum.MatchStatus
        get() {
            val sha = isoSha256 ?: return IsoChecksum.MatchStatus.NONE
            val md5 = isoMd5 ?: return IsoChecksum.MatchStatus.NONE
            return IsoChecksum.compareHash(expectedHashInput, sha, md5)
        }

    val canStart: Boolean
        get() = selectedIso != null &&
            selectedIso.isValidImage &&
            selectedDrive != null &&
            selectedDrive?.hasPermission == true &&
            !isDriveTooSmallForIso &&
            isBatterySafe &&
            !progress.isRunning

    val canFormatOnly: Boolean
        get() = selectedDrive != null &&
            selectedDrive?.hasPermission == true &&
            isBatterySafe &&
            !progress.isRunning

    companion object {
        const val MIN_BATTERY_PERCENT = 50
    }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val usbMonitor = UsbDriveMonitor(application)
    private val engine = BootMediaEngine(application)
    private val logStore = ProcessLogStore(application)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private var flashJob: Job? = null
    private var checksumJob: Job? = null
    private val probedCapacityIds = mutableSetOf<Int>()
    private var activeDriveId: Int? = null
    private var isPersistingSession = false
    private var lastNotifMs: Long = 0L
    private var lastNotifPercent: Int = -1
    private var lastNotifPhase: FlashPhase? = null

    private val safeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        handleInterruption(
            reason = "Something went wrong (${throwable.message ?: throwable.javaClass.simpleName}). " +
                "The app safely stopped the process and returned to the starting screen."
        )
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            updateBatteryFromIntent(intent)
        }
    }

    init {
        installCrashRecorder(logStore)

        val previous = logStore.loadPreviousSession()
        if (previous.logs.isNotEmpty() || previous.wasInterrupted) {
            _uiState.update {
                it.copy(
                    previousLogs = previous.logs,
                    previousSessionInterrupted = previous.wasInterrupted,
                    previousSessionSummary = previous.summary,
                    showPreviousInterruptedBanner = previous.wasInterrupted
                )
            }
            if (previous.wasInterrupted) {
                logStore.clearPreviousCrashFlag()
            }
        }

        val initialBattery = application.registerReceiver(
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        if (initialBattery != null) {
            updateBatteryFromIntent(initialBattery)
        }

        usbMonitor.start { device, granted ->
            if (granted) {
                addLog(LogLevel.SUCCESS, "USB permission granted for ${device.productName ?: device.deviceName}")
            } else {
                addLog(LogLevel.WARN, "USB permission denied for ${device.productName ?: device.deviceName}")
            }
        }
        viewModelScope.launch {
            usbMonitor.drives.collect { list ->
                val targetId = activeDriveId
                val disconnectedMidProcess = targetId != null &&
                    flashJob?.isActive == true &&
                    list.none { it.deviceId == targetId }

                val currentIds = list.map { it.deviceId }.toSet()
                probedCapacityIds.retainAll(currentIds)

                _uiState.update { current ->
                    val nextSelected = current.selectedDriveId?.takeIf { id ->
                        list.any { it.deviceId == id }
                    } ?: list.firstOrNull()?.deviceId
                    current.copy(availableDrives = list, selectedDriveId = nextSelected)
                }

                // Safely read capacity in the background as soon as permission is granted (never while flashing).
                if (!_uiState.value.progress.isRunning) {
                    list.filter { it.hasPermission && it.capacityBytes == null && it.deviceId !in probedCapacityIds }
                        .forEach { drive ->
                            probedCapacityIds.add(drive.deviceId)
                            viewModelScope.launch {
                                val cap = withContext(Dispatchers.IO) { usbMonitor.probeCapacity(drive) }
                                if (cap != null) {
                                    addLog(LogLevel.INFO, "Detected ${drive.displayTitle} capacity: ${Formatters.formatBytes(cap)}")
                                }
                            }
                        }
                }

                if (disconnectedMidProcess) {
                    handleInterruption(
                        reason = "Something went wrong. The USB drive was disconnected while processing. " +
                            "Please reconnect it and try again."
                    )
                }
            }
        }
        addLog(LogLevel.INFO, "winBoot initialized. Connect a USB flash drive via OTG.")
        if (previous.wasInterrupted && !previous.summary.isNullOrBlank()) {
            addLog(LogLevel.WARN, previous.summary)
        }
    }

    private fun updateBatteryFromIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        if (level >= 0 && scale > 0) {
            val pct = ((level * 100f) / scale.toFloat()).toInt().coerceIn(0, 100)
            _uiState.update { it.copy(batteryPercent = pct, isCharging = charging) }
        }
    }

    override fun onCleared() {
        runCatching { getApplication<Application>().unregisterReceiver(batteryReceiver) }
        usbMonitor.stop()
        super.onCleared()
    }

    fun onIsoSelected(uri: Uri) {
        if (_uiState.value.progress.isRunning) return
        checksumJob?.cancel()
        checksumJob = null
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isInspectingIso = true,
                    isHashingIso = false,
                    isoHashProgress = 0f,
                    isoSha256 = null,
                    isoMd5 = null,
                    expectedHashInput = "",
                    hashError = null
                )
            }
            addLog(LogLevel.INFO, "Inspecting selected ISO image...")
            val info = runCatching { IsoInspector.inspect(getApplication(), uri) }
                .onFailure { addLog(LogLevel.ERROR, "Failed to inspect ISO: ${it.message}") }
                .getOrNull()
            _uiState.update { current ->
                if (info == null) {
                    current.copy(selectedIso = null, isInspectingIso = false)
                } else {
                    val nextLabel = info.recommendedLabel?.takeIf { it.isNotBlank() }
                        ?: current.formatConfig.volumeLabel
                    current.copy(
                        selectedIso = info,
                        isInspectingIso = false,
                        bootMode = info.recommendedBootMode,
                        formatConfig = current.formatConfig.copy(volumeLabel = nextLabel)
                    )
                }
            }
            if (info != null) {
                addLog(
                    if (info.isValidImage) LogLevel.SUCCESS else LogLevel.WARN,
                    "Loaded ${info.displayName} (${Formatters.formatBytes(info.sizeBytes)})"
                )
                addLog(LogLevel.INFO, "Auto-selected mode: ${info.recommendedBootMode.title}")
                if (info.oversizedNonWimFiles.isNotEmpty()) {
                    addLog(
                        LogLevel.INFO,
                        "Detected >4 GB image(s): ${info.oversizedNonWimFiles.joinToString(", ")} — NTFS + UEFI:NTFS will copy untouched with no splitting."
                    )
                } else if (info.oversizedWimFiles.isNotEmpty()) {
                    addLog(
                        LogLevel.INFO,
                        "Detected >4 GB WIM: ${info.oversizedWimFiles.joinToString(", ")} — NTFS + UEFI:NTFS copies untouched (faster); FAT32 split also available."
                    )
                }
            }
        }
    }

    fun updateExpectedHash(input: String) {
        _uiState.update { it.copy(expectedHashInput = input) }
    }

    fun startIsoChecksum() {
        val iso = _uiState.value.selectedIso ?: return
        if (_uiState.value.isHashingIso || _uiState.value.progress.isRunning) return
        checksumJob?.cancel()
        _uiState.update {
            it.copy(
                isHashingIso = true,
                isoHashProgress = 0f,
                isoSha256 = null,
                isoMd5 = null,
                hashError = null
            )
        }
        addLog(LogLevel.INFO, "Computing SHA-256 & MD5 checksum for ${iso.displayName}...")
        checksumJob = viewModelScope.launch {
            runCatching {
                IsoChecksum.compute(getApplication(), iso.uri, iso.sizeBytes) { frac, _ ->
                    _uiState.update { it.copy(isoHashProgress = frac) }
                }
            }.onSuccess { res ->
                _uiState.update {
                    it.copy(
                        isHashingIso = false,
                        isoHashProgress = 1f,
                        isoSha256 = res.sha256,
                        isoMd5 = res.md5
                    )
                }
                addLog(LogLevel.SUCCESS, "SHA-256: ${res.sha256}")
                addLog(LogLevel.INFO, "MD5: ${res.md5}")
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) return@onFailure
                _uiState.update {
                    it.copy(
                        isHashingIso = false,
                        hashError = err.message ?: "Checksum calculation failed."
                    )
                }
                addLog(LogLevel.ERROR, "Checksum failed: ${err.message}")
            }
        }
    }

    fun cancelIsoChecksum() {
        checksumJob?.cancel()
        checksumJob = null
        _uiState.update { it.copy(isHashingIso = false, isoHashProgress = 0f) }
        addLog(LogLevel.INFO, "Checksum calculation cancelled.")
    }

    fun refreshUsbDrives() {
        if (_uiState.value.progress.isRunning) return
        usbMonitor.refreshDevices()
        addLog(LogLevel.INFO, "Refreshed USB OTG devices (${_uiState.value.availableDrives.size} found).")
    }

    fun selectDrive(deviceId: Int) {
        if (_uiState.value.progress.isRunning) return
        _uiState.update { it.copy(selectedDriveId = deviceId) }
    }

    fun requestUsbPermission(drive: UsbDriveInfo) {
        if (_uiState.value.progress.isRunning) return
        val device = usbMonitor.findDeviceById(drive.deviceId)
        if (device != null) {
            addLog(LogLevel.INFO, "Requesting USB permission for ${drive.displayTitle}...")
            usbMonitor.requestPermission(device)
        } else {
            addLog(LogLevel.WARN, "USB device is no longer connected.")
            usbMonitor.refreshDevices()
        }
    }

    fun setBootMode(mode: BootMode) {
        if (_uiState.value.progress.isRunning) return
        _uiState.update { it.copy(bootMode = mode) }
    }

    fun applyPreset(preset: WindowsConfigPreset) {
        if (_uiState.value.progress.isRunning) return
        _uiState.update { current ->
            val mode = if (current.selectedIso?.hasOversizedNonWim == true) {
                BootMode.WINDOWS_UEFI_NTFS
            } else {
                current.bootMode.takeIf { it.isWindowsMode } ?: BootMode.WINDOWS_UEFI_NTFS
            }
            current.copy(
                selectedPreset = preset,
                bootMode = mode,
                formatConfig = current.formatConfig.copy(
                    volumeLabel = preset.defaultLabel,
                    partitionScheme = preset.defaultScheme
                ),
                bypassOptions = preset.defaultBypass
            )
        }
        addLog(LogLevel.INFO, "Applied preset: ${preset.title} (${preset.defaultScheme.shortLabel}, label ${preset.defaultLabel})")
    }

    fun updateFormatConfig(transform: (FormatConfig) -> FormatConfig) {
        if (_uiState.value.progress.isRunning) return
        _uiState.update { current ->
            current.copy(formatConfig = transform(current.formatConfig))
        }
    }

    fun updateBypassOptions(transform: (Win11BypassOptions) -> Win11BypassOptions) {
        if (_uiState.value.progress.isRunning) return
        _uiState.update {
            it.copy(
                selectedPreset = WindowsConfigPreset.CUSTOM,
                bypassOptions = transform(it.bypassOptions)
            )
        }
    }

    fun onStartPressed() {
        val state = _uiState.value
        if (!state.canStart) return
        if (state.bootMode.isWindowsMode) {
            _uiState.update { it.copy(showCustomizeDialog = true) }
        } else {
            _uiState.update { it.copy(showConfirmDialog = true) }
        }
    }

    fun dismissCustomizeDialog() {
        _uiState.update { it.copy(showCustomizeDialog = false) }
    }

    fun continueFromCustomizeDialog() {
        if (_uiState.value.progress.isRunning) return
        _uiState.update {
            it.copy(
                showCustomizeDialog = false,
                showConfirmDialog = true
            )
        }
    }

    fun openConfirmDialog() {
        if (_uiState.value.canStart) {
            _uiState.update { it.copy(showConfirmDialog = true) }
        }
    }

    fun dismissConfirmDialog() {
        _uiState.update { it.copy(showConfirmDialog = false) }
    }

    fun openFormatConfirmDialog() {
        if (_uiState.value.canFormatOnly) {
            _uiState.update { it.copy(showFormatConfirmDialog = true) }
        }
    }

    fun dismissFormatConfirmDialog() {
        _uiState.update { it.copy(showFormatConfirmDialog = false) }
    }

    fun openDeepCleanConfirmDialog() {
        if (_uiState.value.canFormatOnly) {
            _uiState.update { it.copy(showDeepCleanConfirmDialog = true) }
        }
    }

    fun dismissDeepCleanConfirmDialog() {
        _uiState.update { it.copy(showDeepCleanConfirmDialog = false) }
    }

    fun openBadBlockDialog() {
        if (_uiState.value.canFormatOnly) {
            _uiState.update { it.copy(showBadBlockDialog = true) }
        }
    }

    fun dismissBadBlockDialog() {
        _uiState.update { it.copy(showBadBlockDialog = false) }
    }

    fun startDeepClean() {
        val state = _uiState.value
        if (state.progress.isRunning) return
        val drive = state.selectedDrive ?: return
        val usbDevice = usbMonitor.findDeviceById(drive.deviceId) ?: run {
            handleInterruption("Something went wrong. Target USB drive disconnected.")
            return
        }
        beginSession("Deep Clean USB (${drive.displayTitle})", isFormatOnly = true, driveId = drive.deviceId)
        _uiState.update { it.copy(showDeepCleanConfirmDialog = false) }
        FlashForegroundService.start(getApplication(), "Deep Cleaning USB", "Clearing stale headers on ${drive.displayTitle}...")

        flashJob = viewModelScope.launch(safeExceptionHandler) {
            var completedCleanly = false
            try {
                engine.deepCleanDrive(
                    usbDevice = usbDevice,
                    interfaceIndex = drive.interfaceIndex,
                    onProgress = { progress ->
                        if (progress.phase == FlashPhase.FAILED) {
                            handleInterruption(progress.errorMessage ?: "Something went wrong during deep clean.")
                        } else {
                            if (progress.phase == FlashPhase.COMPLETED) {
                                completedCleanly = true
                                logStore.finishSession(progress.phase.label, 100, progress.detail)
                                isPersistingSession = false
                                FlashForegroundService.showResultNotification(
                                    context = getApplication(),
                                    title = "Deep Clean Complete",
                                    text = progress.detail,
                                    isError = false
                                )
                            }
                            onEngineProgress(progress)
                        }
                    },
                    onLog = { level, message -> addLog(level, message) }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                logStore.finishSession("Cancelled", lastNotifPercent.coerceAtLeast(0), "Deep clean cancelled.")
                isPersistingSession = false
                throw e
            } finally {
                if (!completedCleanly && isPersistingSession) {
                    logStore.finishSession("Stopped", lastNotifPercent.coerceAtLeast(0), "Deep clean stopped.")
                    isPersistingSession = false
                }
                activeDriveId = null
                FlashForegroundService.stop(getApplication())
            }
        }
    }

    fun startBadBlockCheck(fullScan: Boolean) {
        val state = _uiState.value
        if (state.progress.isRunning) return
        val drive = state.selectedDrive ?: return
        val usbDevice = usbMonitor.findDeviceById(drive.deviceId) ?: run {
            handleInterruption("Something went wrong. Target USB drive disconnected.")
            return
        }
        val modeLabel = if (fullScan) "Full" else "Quick"
        beginSession("Bad-Block Check ($modeLabel)", isFormatOnly = true, driveId = drive.deviceId)
        _uiState.update { it.copy(showBadBlockDialog = false) }
        FlashForegroundService.start(getApplication(), "Checking USB Health", "Running $modeLabel read test on ${drive.displayTitle}...")

        flashJob = viewModelScope.launch(safeExceptionHandler) {
            var completedCleanly = false
            try {
                engine.checkBadBlocks(
                    usbDevice = usbDevice,
                    interfaceIndex = drive.interfaceIndex,
                    fullScan = fullScan,
                    onProgress = { progress ->
                        if (progress.phase == FlashPhase.FAILED) {
                            handleInterruption(progress.errorMessage ?: "Bad-block check detected errors.")
                        } else {
                            if (progress.phase == FlashPhase.COMPLETED) {
                                completedCleanly = true
                                logStore.finishSession(progress.phase.label, 100, progress.detail)
                                isPersistingSession = false
                                FlashForegroundService.showResultNotification(
                                    context = getApplication(),
                                    title = "USB Health Check Passed",
                                    text = progress.detail,
                                    isError = false
                                )
                            }
                            onEngineProgress(progress)
                        }
                    },
                    onLog = { level, message -> addLog(level, message) }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                logStore.finishSession("Cancelled", lastNotifPercent.coerceAtLeast(0), "Bad-block check cancelled.")
                isPersistingSession = false
                throw e
            } finally {
                if (!completedCleanly && isPersistingSession) {
                    logStore.finishSession("Stopped", lastNotifPercent.coerceAtLeast(0), "Bad-block check stopped.")
                    isPersistingSession = false
                }
                activeDriveId = null
                FlashForegroundService.stop(getApplication())
            }
        }
    }

    fun requestCancelConfirmation() {
        if (_uiState.value.progress.isRunning) {
            _uiState.update { it.copy(showCancelConfirmDialog = true) }
        }
    }

    fun dismissCancelConfirmDialog() {
        _uiState.update { it.copy(showCancelConfirmDialog = false) }
    }

    fun setShowXmlPreview(show: Boolean) {
        if (_uiState.value.progress.isRunning) return
        _uiState.update { it.copy(showXmlPreviewDialog = show) }
    }

    fun dismissPreviousSessionBanner() {
        _uiState.update { it.copy(showPreviousInterruptedBanner = false) }
    }

    fun clearPreviousLogs() {
        if (_uiState.value.progress.isRunning) return
        logStore.clearSavedLogs()
        _uiState.update {
            it.copy(
                previousLogs = emptyList(),
                previousSessionInterrupted = false,
                previousSessionSummary = null,
                showPreviousInterruptedBanner = false
            )
        }
    }

    fun buildXmlPreview(): String = AutoUnattendGenerator.generate(_uiState.value.bypassOptions)

    fun startFormatOnly() {
        val state = _uiState.value
        if (state.progress.isRunning) return
        val drive = state.selectedDrive ?: return
        val usbDevice = usbMonitor.findDeviceById(drive.deviceId) ?: run {
            handleInterruption("Something went wrong. Target USB drive disconnected.")
            return
        }

        beginSession("Format USB (${state.formatConfig.partitionScheme.shortLabel} + ${state.formatConfig.fileSystem.label})", isFormatOnly = true, driveId = drive.deviceId)
        _uiState.update { it.copy(showFormatConfirmDialog = false) }
        FlashForegroundService.start(
            context = getApplication(),
            title = "Formatting USB Drive",
            text = "Formatting ${drive.displayTitle}..."
        )

        flashJob = viewModelScope.launch(safeExceptionHandler) {
            var completedCleanly = false
            try {
                engine.formatDriveOnly(
                    usbDevice = usbDevice,
                    interfaceIndex = drive.interfaceIndex,
                    config = state.formatConfig,
                    onProgress = { progress ->
                        if (progress.phase == FlashPhase.FAILED) {
                            handleInterruption(
                                progress.errorMessage ?: "Something went wrong while formatting the USB drive."
                            )
                        } else {
                            if (progress.phase == FlashPhase.COMPLETED) {
                                completedCleanly = true
                                logStore.finishSession(progress.phase.label, 100, progress.detail)
                                isPersistingSession = false
                                FlashForegroundService.showResultNotification(
                                    context = getApplication(),
                                    title = "Format Complete",
                                    text = progress.detail.ifBlank { "USB formatted & verified." },
                                    isError = false
                                )
                            }
                            onEngineProgress(progress)
                        }
                    },
                    onLog = { level, message -> addLog(level, message) }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                logStore.finishSession("Cancelled", lastNotifPercent.coerceAtLeast(0), "Format cancelled by user.")
                isPersistingSession = false
                throw e
            } catch (e: Throwable) {
                handleInterruption(
                    "Something went wrong (${e.message ?: e.javaClass.simpleName})."
                )
            } finally {
                if (!completedCleanly && isPersistingSession) {
                    logStore.finishSession("Stopped", lastNotifPercent.coerceAtLeast(0), "Format stopped.")
                    isPersistingSession = false
                }
                activeDriveId = null
                FlashForegroundService.stop(getApplication())
            }
        }
    }

    fun startFlashing() {
        val state = _uiState.value
        if (state.progress.isRunning) return
        val iso = state.selectedIso ?: return
        val drive = state.selectedDrive ?: return
        val usbDevice = usbMonitor.findDeviceById(drive.deviceId) ?: run {
            handleInterruption("Something went wrong. Target USB drive disconnected.")
            return
        }

        beginSession("Create Bootable USB (${iso.displayName})", isFormatOnly = false, driveId = drive.deviceId)
        _uiState.update { it.copy(showConfirmDialog = false) }
        FlashForegroundService.start(
            context = getApplication(),
            title = "winBoot",
            text = "Preparing ${drive.displayTitle}..."
        )

        flashJob = viewModelScope.launch(safeExceptionHandler) {
            var completedCleanly = false
            try {
                engine.run(
                    request = FlashRequest(
                        isoInfo = iso,
                        usbDevice = usbDevice,
                        interfaceIndex = drive.interfaceIndex,
                        bootMode = state.bootMode,
                        formatConfig = state.formatConfig,
                        bypassOptions = state.bypassOptions
                    ),
                    onProgress = { progress ->
                        if (progress.phase == FlashPhase.FAILED) {
                            handleInterruption(
                                progress.errorMessage ?: "Something went wrong while preparing the USB drive."
                            )
                        } else {
                            if (progress.phase == FlashPhase.COMPLETED) {
                                completedCleanly = true
                                logStore.finishSession(progress.phase.label, 100, progress.detail)
                                isPersistingSession = false
                                FlashForegroundService.showResultNotification(
                                    context = getApplication(),
                                    title = "Bootable USB Ready",
                                    text = progress.detail.ifBlank { "Ready to safely eject and boot on your PC." },
                                    isError = false
                                )
                            }
                            onEngineProgress(progress)
                        }
                    },
                    onLog = { level, message -> addLog(level, message) }
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                logStore.finishSession("Cancelled", lastNotifPercent.coerceAtLeast(0), "Process cancelled by user.")
                isPersistingSession = false
                throw e
            } catch (e: Throwable) {
                handleInterruption(
                    "Something went wrong (${e.message ?: e.javaClass.simpleName})."
                )
            } finally {
                if (!completedCleanly && isPersistingSession) {
                    logStore.finishSession("Stopped", lastNotifPercent.coerceAtLeast(0), "Process stopped.")
                    isPersistingSession = false
                }
                activeDriveId = null
                FlashForegroundService.stop(getApplication())
            }
        }
    }

    private fun beginSession(label: String, isFormatOnly: Boolean, driveId: Int) {
        activeDriveId = driveId
        isPersistingSession = true
        lastNotifMs = 0L
        lastNotifPercent = -1
        lastNotifPhase = null

        val seedLogs = _uiState.value.logs
        logStore.startSession(label, seedLogs)
        _uiState.update {
            it.copy(
                activeProcessIsFormatOnly = isFormatOnly,
                showPreviousInterruptedBanner = false,
                showCancelConfirmDialog = false,
                progress = FlashProgress(
                    phase = FlashPhase.OPEN_USB,
                    fraction = 0.01f,
                    detail = "Starting..."
                )
            )
        }
    }

    private fun onEngineProgress(progress: FlashProgress) {
        _uiState.update { it.copy(progress = progress) }
        val pct = (progress.fraction.coerceIn(0f, 1f) * 100).toInt()
        val now = System.currentTimeMillis()
        val shouldUpdate = progress.phase != lastNotifPhase ||
            pct != lastNotifPercent ||
            (now - lastNotifMs) >= 400L

        if (shouldUpdate) {
            lastNotifMs = now
            lastNotifPercent = pct
            lastNotifPhase = progress.phase
            logStore.updateStatus(progress.phase.label, pct, progress.detail)

            if (progress.isRunning) {
                val notifText = buildString {
                    append("$pct%")
                    if (progress.speedBytesPerSec > 0L) {
                        append(" • ${Formatters.formatBytes(progress.speedBytesPerSec)}/s")
                    }
                    progress.etaSeconds?.let { append(" • Left: ${Formatters.formatDuration(it)}") }
                    if (progress.detail.isNotBlank()) append("\n${progress.detail}")
                }
                val isIndeterminate = pct <= 0 || progress.phase == FlashPhase.OPEN_USB || progress.phase == FlashPhase.VALIDATE_ISO
                FlashForegroundService.update(
                    context = getApplication(),
                    title = progress.phase.label,
                    text = notifText,
                    progressPercent = pct,
                    indeterminate = isIndeterminate
                )
            }
        }
    }

    fun cancelFlashing() {
        activeDriveId = null
        val job = flashJob
        flashJob = null
        if (isPersistingSession) {
            logStore.finishSession("Cancelled", lastNotifPercent.coerceAtLeast(0), "Process cancelled by user.")
            isPersistingSession = false
        }
        job?.cancel()
        FlashForegroundService.stop(getApplication())
        addLog(LogLevel.WARN, "Process cancelled by user.")
        _uiState.update {
            it.copy(
                showCancelConfirmDialog = false,
                progress = FlashProgress(phase = FlashPhase.CANCELLED, detail = "Cancelled by user.")
            )
        }
    }

    fun dismissInterruptDialog() {
        _uiState.update {
            it.copy(
                interruptMessage = null,
                progress = FlashProgress(phase = FlashPhase.IDLE)
            )
        }
    }

    private fun handleInterruption(reason: String) {
        activeDriveId = null
        val job = flashJob
        flashJob = null
        job?.cancel()
        runCatching { FlashForegroundService.stop(getApplication()) }
        addLog(LogLevel.ERROR, reason)
        logStore.finishSession("Interrupted", lastNotifPercent.coerceAtLeast(0), reason)
        isPersistingSession = false
        FlashForegroundService.showResultNotification(
            context = getApplication(),
            title = "winBoot — Interrupted",
            text = reason,
            isError = true
        )
        _uiState.update {
            it.copy(
                progress = FlashProgress(phase = FlashPhase.IDLE),
                showCustomizeDialog = false,
                showConfirmDialog = false,
                showFormatConfirmDialog = false,
                showCancelConfirmDialog = false,
                interruptMessage = reason,
                returnToStartTick = it.returnToStartTick + 1
            )
        }
    }

    fun resetStatus() {
        if (_uiState.value.progress.isRunning) return
        _uiState.update { it.copy(progress = FlashProgress(phase = FlashPhase.IDLE)) }
    }

    fun clearLogs() {
        if (_uiState.value.progress.isRunning) return
        _uiState.update { it.copy(logs = emptyList()) }
    }

    private fun addLog(level: LogLevel, message: String) {
        val entry = LogEntry(
            timestamp = timeFormat.format(Date()),
            level = level,
            message = message
        )
        if (isPersistingSession) {
            logStore.append(entry)
        }
        _uiState.update { it.copy(logs = (it.logs + entry).takeLast(180)) }
    }

    companion object {
        private val crashHandlerInstalled = AtomicBoolean(false)

        private fun installCrashRecorder(store: ProcessLogStore) {
            if (!crashHandlerInstalled.compareAndSet(false, true)) return
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching { store.recordCrash(throwable) }
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}
