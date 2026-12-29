package com.winboot.usb.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.winboot.usb.R
import com.winboot.usb.fs.ExfatFormatter
import com.winboot.usb.fs.Fat32Formatter
import com.winboot.usb.fs.NtfsNative
import com.winboot.usb.iso.IsoChecksum
import com.winboot.usb.model.BootMode
import com.winboot.usb.model.FlashPhase
import com.winboot.usb.model.FormatFileSystem
import com.winboot.usb.model.Formatters
import com.winboot.usb.model.LogLevel
import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.model.UsbDriveInfo
import com.winboot.usb.model.WindowsConfigPreset

private enum class AppTab(val label: String) {
    CREATE("Create"),
    FORMAT("Format"),
    LOGS("Logs"),
    GUIDE("Guide")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WinBootApp(viewModel: MainViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsState()
    var activeTab by rememberSaveable { mutableStateOf(AppTab.CREATE) }
    var showBackWhileRunningDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val appVersion = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        }.getOrDefault("")
    }

    LaunchedEffect(state.returnToStartTick) {
        if (state.returnToStartTick > 0) {
            activeTab = AppTab.CREATE
        }
    }

    DisposableEffect(activity, state.progress.isRunning) {
        if (state.progress.isRunning) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    BackHandler(enabled = true) {
        when {
            showBackWhileRunningDialog -> showBackWhileRunningDialog = false
            showAboutDialog -> showAboutDialog = false
            state.showCancelConfirmDialog -> viewModel.dismissCancelConfirmDialog()
            state.showXmlPreviewDialog -> viewModel.setShowXmlPreview(false)
            state.showConfirmDialog -> viewModel.dismissConfirmDialog()
            state.showFormatConfirmDialog -> viewModel.dismissFormatConfirmDialog()
            state.showDeepCleanConfirmDialog -> viewModel.dismissDeepCleanConfirmDialog()
            state.showBadBlockDialog -> viewModel.dismissBadBlockDialog()
            state.showCustomizeDialog -> viewModel.dismissCustomizeDialog()
            state.interruptMessage != null -> viewModel.dismissInterruptDialog()
            activeTab != AppTab.CREATE -> activeTab = AppTab.CREATE
            state.progress.isRunning -> showBackWhileRunningDialog = true
            // Minimize instead of finishing Activity so logs, selected ISO, and mode are preserved.
            else -> activity?.moveTaskToBack(true)
        }
    }

    val isoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.onIsoSelected(uri)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.winboot_logo),
                            contentDescription = "winBoot logo",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(8.dp))
                        )
                        Column {
                            Text(
                                text = "winBoot",
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Ad-free • No root • USB OTG",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    IconButton(
                        onClick = { viewModel.refreshUsbDrives() },
                        enabled = !state.progress.isRunning
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh USB drives")
                    }
                    Surface(
                        onClick = { showAboutDialog = true },
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .padding(end = 10.dp)
                            .size(34.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "KB",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            val isRunning = state.progress.isRunning
            val activeProcessTab = if (state.activeProcessIsFormatOnly) AppTab.FORMAT else AppTab.CREATE
            NavigationBar {
                NavigationBarItem(
                    selected = activeTab == AppTab.CREATE,
                    enabled = !isRunning || activeProcessTab == AppTab.CREATE,
                    onClick = { activeTab = AppTab.CREATE },
                    icon = { Icon(Icons.Default.Usb, contentDescription = null) },
                    label = { Text(AppTab.CREATE.label) }
                )
                NavigationBarItem(
                    selected = activeTab == AppTab.FORMAT,
                    enabled = !isRunning || activeProcessTab == AppTab.FORMAT,
                    onClick = { activeTab = AppTab.FORMAT },
                    icon = { Icon(Icons.Default.CleaningServices, contentDescription = null) },
                    label = { Text(AppTab.FORMAT.label) }
                )
                NavigationBarItem(
                    selected = activeTab == AppTab.LOGS,
                    enabled = true,
                    onClick = { activeTab = AppTab.LOGS },
                    icon = { Icon(Icons.Default.Terminal, contentDescription = null) },
                    label = { Text(AppTab.LOGS.label) }
                )
                NavigationBarItem(
                    selected = activeTab == AppTab.GUIDE,
                    enabled = !isRunning,
                    onClick = { activeTab = AppTab.GUIDE },
                    icon = { Icon(Icons.Default.Info, contentDescription = null) },
                    label = { Text(AppTab.GUIDE.label) }
                )
            }
        }
    ) { padding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            color = MaterialTheme.colorScheme.background
        ) {
            when (activeTab) {
                AppTab.CREATE -> CreateUsbScreen(
                    state = state,
                    onPickIso = { isoPicker.launch(arrayOf("*/*")) },
                    onRefreshDrives = { viewModel.refreshUsbDrives() },
                    onSelectDrive = { viewModel.selectDrive(it) },
                    onRequestPermission = { viewModel.requestUsbPermission(it) },
                    onSelectMode = { viewModel.setBootMode(it) },
                    onSchemeChange = { scheme ->
                        viewModel.updateFormatConfig { it.copy(partitionScheme = scheme) }
                    },
                    onLabelChange = { label ->
                        val maxLen = if (state.bootMode == BootMode.WINDOWS_UEFI_NTFS) NtfsNative.MAX_NTFS_LABEL_LENGTH else 11
                        viewModel.updateFormatConfig { it.copy(volumeLabel = label.take(maxLen)) }
                    },
                    onStartClick = { viewModel.onStartPressed() },
                    onCancelClick = { viewModel.requestCancelConfirmation() },
                    onResetClick = { viewModel.resetStatus() },
                    onStartChecksum = { viewModel.startIsoChecksum() },
                    onCancelChecksum = { viewModel.cancelIsoChecksum() },
                    onExpectedHashChange = { viewModel.updateExpectedHash(it) },
                    onViewLastLog = {
                        viewModel.dismissPreviousSessionBanner()
                        activeTab = AppTab.LOGS
                    },
                    onDismissPrevBanner = { viewModel.dismissPreviousSessionBanner() }
                )

                AppTab.FORMAT -> FormatDriveScreen(
                    state = state,
                    onRefreshDrives = { viewModel.refreshUsbDrives() },
                    onSelectDrive = { viewModel.selectDrive(it) },
                    onRequestPermission = { viewModel.requestUsbPermission(it) },
                    onLabelChange = { label ->
                        val maxLen = if (state.formatConfig.fileSystem == FormatFileSystem.NTFS) NtfsNative.MAX_NTFS_LABEL_LENGTH else 11
                        viewModel.updateFormatConfig { it.copy(volumeLabel = label.take(maxLen)) }
                    },
                    onSchemeChange = { scheme ->
                        viewModel.updateFormatConfig { it.copy(partitionScheme = scheme) }
                    },
                    onFileSystemChange = { fs ->
                        viewModel.updateFormatConfig { it.copy(fileSystem = fs) }
                    },
                    onFormatClick = { viewModel.openFormatConfirmDialog() },
                    onDeepCleanClick = { viewModel.openDeepCleanConfirmDialog() },
                    onBadBlockClick = { viewModel.openBadBlockDialog() },
                    onCancelClick = { viewModel.requestCancelConfirmation() },
                    onResetClick = { viewModel.resetStatus() }
                )

                AppTab.LOGS -> LogsScreen(
                    state = state,
                    onClearLogs = { viewModel.clearLogs() },
                    onClearPreviousLogs = { viewModel.clearPreviousLogs() }
                )

                AppTab.GUIDE -> BootGuideScreen(appVersion = appVersion)
            }
        }
    }

    if (showAboutDialog) {
        AlertDialog(
            onDismissRequest = { showAboutDialog = false },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.winboot_logo),
                        contentDescription = "winBoot logo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(10.dp))
                    )
                    Column {
                        Text("winBoot", fontWeight = FontWeight.Bold)
                        if (appVersion.isNotBlank()) {
                            Text(
                                text = "Version $appVersion",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "Ad-free, no-root, 100% offline USB bootable drive creator for Android.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider()
                    Text(
                        text = "About Me",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                            modifier = Modifier.size(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "KB",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                        Column {
                            Text(
                                text = "Krutarth Belani",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Creator of winBoot",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAboutDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    if (state.showCustomizeDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissCustomizeDialog() },
            title = { Text("Windows User Experience") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Optional — leave all unchecked for a standard, untouched Windows install. No lock or password is ever added to your USB drive.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    CheckboxOptionRow(
                        title = "Install Windows 11 on unsupported PCs",
                        subtitle = "Skip TPM 2.0, Secure Boot & RAM check",
                        checked = state.bypassOptions.bypassTpmSecureBootRam,
                        onCheckedChange = { checked ->
                            viewModel.updateBypassOptions { it.copy(bypassTpmSecureBootRam = checked) }
                        }
                    )
                    CheckboxOptionRow(
                        title = "Skip Microsoft account login",
                        subtitle = "Create an offline local Windows account (no password)",
                        checked = state.bypassOptions.bypassMicrosoftAccount,
                        onCheckedChange = { checked ->
                            viewModel.updateBypassOptions { it.copy(bypassMicrosoftAccount = checked) }
                        }
                    )
                    if (state.bypassOptions.bypassMicrosoftAccount) {
                        OutlinedTextField(
                            value = state.bypassOptions.localAccountName,
                            onValueChange = { name ->
                                viewModel.updateBypassOptions { it.copy(localAccountName = name) }
                            },
                            label = { Text("PC Username (local account)") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, bottom = 4.dp)
                        )
                    }
                    CheckboxOptionRow(
                        title = "Skip Wi-Fi / online check during setup",
                        subtitle = "Enable BypassNRO and hide the wireless setup prompt",
                        checked = state.bypassOptions.skipWirelessSetup,
                        onCheckedChange = { checked ->
                            viewModel.updateBypassOptions { it.copy(skipWirelessSetup = checked) }
                        }
                    )
                    CheckboxOptionRow(
                        title = "Disable BitLocker automatic encryption",
                        subtitle = "Recommended for Windows 11 24H2+ (sets PreventDeviceEncryption)",
                        checked = state.bypassOptions.disableBitLocker,
                        onCheckedChange = { checked ->
                            viewModel.updateBypassOptions { it.copy(disableBitLocker = checked) }
                        }
                    )
                    CheckboxOptionRow(
                        title = "Turn off privacy questions",
                        subtitle = "Disable data collection & telemetry prompts during setup",
                        checked = state.bypassOptions.disablePrivacyPrompts,
                        onCheckedChange = { checked ->
                            viewModel.updateBypassOptions { it.copy(disablePrivacyPrompts = checked) }
                        }
                    )
                    if (state.bypassOptions.anyEnabled) {
                        TextButton(
                            onClick = { viewModel.setShowXmlPreview(true) },
                            modifier = Modifier.align(Alignment.End)
                        ) {
                            Icon(Icons.Default.Code, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Preview autounattend.xml")
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.continueFromCustomizeDialog() }) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissCustomizeDialog() }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (state.showConfirmDialog) {
        val drive = state.selectedDrive
        AlertDialog(
            onDismissRequest = { viewModel.dismissConfirmDialog() },
            icon = {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("Erase USB Drive?") },
            text = {
                Text(
                    "All data on \"${drive?.displayTitle ?: "selected USB drive"}\" will be permanently erased " +
                        "to create a bootable drive using ${state.bootMode.title}.\n\n" +
                        "Safety notice: Use only when battery is above 50% (currently ${state.batteryPercent}%). " +
                        "Do NOT disconnect the USB drive while processing — if disconnected while processing, it can damage your USB device."
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.startFlashing() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("Erase & Start")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissConfirmDialog() }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (state.showFormatConfirmDialog) {
        val drive = state.selectedDrive
        val fs = state.formatConfig.fileSystem
        val safeLabel = when (fs) {
            FormatFileSystem.NTFS -> NtfsNative.sanitizeVolumeLabel(state.formatConfig.volumeLabel)
            FormatFileSystem.EXFAT -> ExfatFormatter.sanitizeVolumeLabel(state.formatConfig.volumeLabel)
            FormatFileSystem.FAT32 -> Fat32Formatter.sanitizeVolumeLabel(state.formatConfig.volumeLabel)
        }
        AlertDialog(
            onDismissRequest = { viewModel.dismissFormatConfirmDialog() },
            icon = {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("Format Pendrive?") },
            text = {
                Text(
                    "All files on \"${drive?.displayTitle ?: "selected USB drive"}\" will be permanently erased " +
                        "and formatted as ${state.formatConfig.partitionScheme.shortLabel} + ${fs.label} (label: $safeLabel).\n\n" +
                        "Safety notice: Use only when battery is above 50% (currently ${state.batteryPercent}%). " +
                        "Do NOT disconnect the USB drive while processing — if disconnected while processing, it can damage your USB device."
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.startFormatOnly() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("Erase & Format")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissFormatConfirmDialog() }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (state.showDeepCleanConfirmDialog) {
        val drive = state.selectedDrive
        AlertDialog(
            onDismissRequest = { viewModel.dismissDeepCleanConfirmDialog() },
            icon = {
                Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
            },
            title = { Text("Deep Clean / Reset USB?") },
            text = {
                Text(
                    "This will zero the first 8 MiB and last 8 MiB of \"${drive?.displayTitle ?: "selected USB drive"}\" " +
                        "to remove corrupted MBR, primary/backup GPT, and old filesystem headers.\n\n" +
                        "All partitions and data on the drive will be erased. You can then format it fresh."
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.startDeepClean() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Erase Headers")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissDeepCleanConfirmDialog() }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (state.showBadBlockDialog) {
        val drive = state.selectedDrive
        AlertDialog(
            onDismissRequest = { viewModel.dismissBadBlockDialog() },
            title = { Text("Check Bad Blocks (Read Test)") },
            text = {
                Text(
                    "Non-destructive read test for \"${drive?.displayTitle ?: "selected USB drive"}\" (does NOT erase files).\n\n" +
                        "• Quick Sample (~128 MB across start, middle & end — fast)\n" +
                        "• Full Scan (reads every block on the entire drive — slower)"
                )
            },
            confirmButton = {
                Button(onClick = { viewModel.startBadBlockCheck(fullScan = false) }) {
                    Text("Quick Scan")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { viewModel.startBadBlockCheck(fullScan = true) }) {
                        Text("Full Scan")
                    }
                    TextButton(onClick = { viewModel.dismissBadBlockDialog() }) {
                        Text("Cancel")
                    }
                }
            }
        )
    }

    if (state.showXmlPreviewDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.setShowXmlPreview(false) },
            title = { Text("autounattend.xml Preview") },
            text = {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                ) {
                    Text(
                        text = viewModel.buildXmlPreview(),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .padding(12.dp)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.setShowXmlPreview(false) }) {
                    Text("Close")
                }
            }
        )
    }

    val interruptMsg = state.interruptMessage
    if (interruptMsg != null) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissInterruptDialog() },
            icon = {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("Something went wrong") },
            text = {
                Text(
                    "$interruptMsg\n\nThe app has safely returned to the starting process."
                )
            },
            confirmButton = {
                Button(onClick = { viewModel.dismissInterruptDialog() }) {
                    Text("OK")
                }
            }
        )
    }

    if (showBackWhileRunningDialog) {
        AlertDialog(
            onDismissRequest = { showBackWhileRunningDialog = false },
            icon = {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = Color(0xFFF59E0B)
                )
            },
            title = { Text("Process in Progress") },
            text = {
                Text(
                    "winBoot is still working on your USB drive. Going back will NOT stop the process or clear your logs.\n\n" +
                        "Keep the USB drive connected until it reaches 100%."
                )
            },
            confirmButton = {
                Button(onClick = { showBackWhileRunningDialog = false }) {
                    Text("Keep Open")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showBackWhileRunningDialog = false
                        activity?.moveTaskToBack(true)
                    }
                ) {
                    Text("Minimize")
                }
            }
        )
    }

    if (state.showCancelConfirmDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissCancelConfirmDialog() },
            icon = {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("Cancel Active Process?") },
            text = {
                Text(
                    "Stopping now will leave your USB drive incomplete and it will need to be formatted again. " +
                        "Are you sure you want to cancel?"
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.cancelFlashing() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("Yes, Cancel")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissCancelConfirmDialog() }) {
                    Text("Continue Process")
                }
            }
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun CreateUsbScreen(
    state: MainUiState,
    onPickIso: () -> Unit,
    onRefreshDrives: () -> Unit,
    onSelectDrive: (Int) -> Unit,
    onRequestPermission: (UsbDriveInfo) -> Unit,
    onSelectMode: (BootMode) -> Unit,
    onSchemeChange: (PartitionScheme) -> Unit,
    onLabelChange: (String) -> Unit,
    onStartClick: () -> Unit,
    onCancelClick: () -> Unit,
    onResetClick: () -> Unit,
    onStartChecksum: () -> Unit,
    onCancelChecksum: () -> Unit,
    onExpectedHashChange: (String) -> Unit,
    onViewLastLog: () -> Unit,
    onDismissPrevBanner: () -> Unit
) {
    val context = LocalContext.current
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        if (state.showPreviousInterruptedBanner && !state.progress.isRunning) {
            item {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "Last Process Was Interrupted",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = state.previousSessionSummary ?: "The previous session stopped unexpectedly. Open Logs to inspect details.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = onDismissPrevBanner) {
                                Text("Dismiss")
                            }
                            TextButton(onClick = onViewLastLog) {
                                Text("View Last Log", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        item {
            SafetyNoticeBanner(
                batteryPercent = state.batteryPercent,
                isCharging = state.isCharging,
                isBatterySafe = state.isBatterySafe
            )
        }

        // 1. Device (Rufus-style)
        item {
            StepCard(
                stepLabel = "DEVICE",
                title = "USB Flash Drive",
                icon = Icons.Default.Usb
            ) {
                UsbDrivePickerContent(
                    drives = state.availableDrives,
                    selectedDriveId = state.selectedDrive?.deviceId,
                    enabled = !state.progress.isRunning,
                    onRefreshDrives = onRefreshDrives,
                    onSelectDrive = onSelectDrive,
                    onRequestPermission = onRequestPermission
                )
                if (state.isDriveTooSmallForIso && state.selectedDrive?.capacityBytes != null && state.selectedIso != null) {
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "USB drive (${Formatters.formatBytes(state.selectedDrive!!.capacityBytes!!)}) is smaller than " +
                                "this image (${Formatters.formatBytes(state.selectedIso.sizeBytes)}). Please connect a larger pendrive.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }

        // 2. Boot selection (Rufus-style)
        item {
            StepCard(
                stepLabel = "BOOT SELECTION",
                title = "ISO / OS Image",
                icon = Icons.Default.Description
            ) {
                val iso = state.selectedIso
                if (iso == null) {
                    Text(
                        text = "Select any Windows 10/11 ISO (official or custom AIO), Linux ISO, or .img / .img.gz / .img.xz / .zip image.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        text = iso.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Size: ${Formatters.formatBytes(iso.sizeBytes)}" +
                            (iso.volumeLabel?.let { " • Label: $it" } ?: "") +
                            (iso.compressionFormat?.let { " • Compressed: $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    iso.notes.forEach { note ->
                        Text(
                            text = "• $note",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (iso.isValidImage) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onPickIso,
                    enabled = !state.progress.isRunning && !state.isInspectingIso,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        when {
                            state.isInspectingIso -> "Inspecting ISO..."
                            iso == null -> "SELECT ISO / IMAGE"
                            else -> "CHANGE ISO / IMAGE"
                        }
                    )
                }

                // Compact SHA-256 / MD5 Checksum Verifier (Rufus-style)
                if (iso != null) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Checksum (SHA-256 / MD5)",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (state.isHashingIso) {
                                    TextButton(onClick = onCancelChecksum) {
                                        Text("Cancel")
                                    }
                                } else {
                                    TextButton(
                                        onClick = onStartChecksum,
                                        enabled = !state.progress.isRunning
                                    ) {
                                        Text(if (state.isoSha256 == null) "Verify" else "Re-check")
                                    }
                                }
                            }
                            if (state.isHashingIso) {
                                LinearProgressIndicator(
                                    progress = { state.isoHashProgress.coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                )
                                Text(
                                    text = "Hashing image… ${(state.isoHashProgress * 100).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            state.hashError?.let { err ->
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            val sha = state.isoSha256
                            val md5 = state.isoMd5
                            if (sha != null && md5 != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "SHA-256: ${sha.take(16)}…${sha.takeLast(12)}",
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(
                                        onClick = {
                                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            cb.setPrimaryClip(ClipData.newPlainText("SHA-256", sha))
                                            Toast.makeText(context, "SHA-256 copied", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy SHA-256", modifier = Modifier.size(15.dp))
                                    }
                                }
                                Text(
                                    text = "MD5: $md5",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(6.dp))
                                OutlinedTextField(
                                    value = state.expectedHashInput,
                                    onValueChange = onExpectedHashChange,
                                    label = { Text("Paste expected SHA-256 or MD5 (optional)") },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                when (state.hashMatchStatus) {
                                    IsoChecksum.MatchStatus.MATCH_SHA256 -> Text(
                                        "✓ SHA-256 MATCH — download is intact!",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF16A34A),
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                    IsoChecksum.MatchStatus.MATCH_MD5 -> Text(
                                        "✓ MD5 MATCH — download is intact!",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF16A34A),
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                    IsoChecksum.MatchStatus.MISMATCH -> Text(
                                        "✗ MISMATCH — image may be corrupted or modified!",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                    IsoChecksum.MatchStatus.INVALID_INPUT -> Text(
                                        "Enter a valid 32-char MD5 or 64-char SHA-256 hex hash.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                    IsoChecksum.MatchStatus.NONE -> Unit
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(6.dp))
                BootMode.entries.forEach { mode ->
                    val isRecommended = iso != null && iso.recommendedBootMode == mode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !state.progress.isRunning) { onSelectMode(mode) }
                            .padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = state.bootMode == mode,
                            onClick = { onSelectMode(mode) },
                            enabled = !state.progress.isRunning
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    mode.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (isRecommended) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer
                                    ) {
                                        Text(
                                            text = "Recommended",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                            Text(mode.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (iso?.hasOversizedNonWim == true && state.bootMode == BootMode.WINDOWS_UEFI_FAT32) {
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "This ISO contains >4 GB solid file(s) (${iso.oversizedNonWimFiles.joinToString(", ")}). Switch to Universal (NTFS + UEFI:NTFS) so it copies untouched.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }

        // 3. Format options (Rufus-style)
        if (state.bootMode.isWindowsMode) {
            val isNtfs = state.bootMode == BootMode.WINDOWS_UEFI_NTFS
            item {
                StepCard(
                    stepLabel = "FORMAT OPTIONS",
                    title = "Partition Scheme & Label",
                    icon = Icons.Default.Settings
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        PartitionScheme.entries.forEach { scheme ->
                            FilterChip(
                                selected = state.formatConfig.partitionScheme == scheme,
                                onClick = { onSchemeChange(scheme) },
                                enabled = !state.progress.isRunning,
                                label = { Text(scheme.title) }
                            )
                        }
                    }
                    Text(
                        text = state.formatConfig.partitionScheme.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)
                    )
                    OutlinedTextField(
                        value = state.formatConfig.volumeLabel,
                        onValueChange = onLabelChange,
                        label = { Text(if (isNtfs) "Volume label (max 32 chars)" else "Volume label (max 11 chars)") },
                        supportingText = {
                            if (isNtfs) {
                                Text("NTFS + UEFI:NTFS • Label: ${NtfsNative.sanitizeVolumeLabel(state.formatConfig.volumeLabel)} • Secure Boot signed • No 4 GB limit")
                            } else {
                                Text("FAT32 • Label: ${Fat32Formatter.sanitizeVolumeLabel(state.formatConfig.volumeLabel)} • Plain unencrypted USB")
                            }
                        },
                        singleLine = true,
                        enabled = !state.progress.isRunning,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // 4. START / Progress
        item {
            ActionProgressCard(
                state = state,
                idleButtonLabel = "START",
                idleEnabled = state.canStart,
                onStartClick = onStartClick,
                onCancelClick = onCancelClick,
                onResetClick = onResetClick
            )
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun CheckboxOptionRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(top = 10.dp)
        ) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun FormatDriveScreen(
    state: MainUiState,
    onRefreshDrives: () -> Unit,
    onSelectDrive: (Int) -> Unit,
    onRequestPermission: (UsbDriveInfo) -> Unit,
    onLabelChange: (String) -> Unit,
    onSchemeChange: (PartitionScheme) -> Unit,
    onFileSystemChange: (FormatFileSystem) -> Unit,
    onFormatClick: () -> Unit,
    onDeepCleanClick: () -> Unit,
    onBadBlockClick: () -> Unit,
    onCancelClick: () -> Unit,
    onResetClick: () -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item { Spacer(Modifier.height(4.dp)) }

        item {
            SafetyNoticeBanner(
                batteryPercent = state.batteryPercent,
                isCharging = state.isCharging,
                isBatterySafe = state.isBatterySafe
            )
        }

        item {
            StepCard(
                stepLabel = "FORMAT USB",
                title = "Select Pendrive",
                icon = Icons.Default.Usb
            ) {
                UsbDrivePickerContent(
                    drives = state.availableDrives,
                    selectedDriveId = state.selectedDrive?.deviceId,
                    enabled = !state.progress.isRunning,
                    onRefreshDrives = onRefreshDrives,
                    onSelectDrive = onSelectDrive,
                    onRequestPermission = onRequestPermission
                )
            }
        }

        item {
            val isNtfs = state.formatConfig.fileSystem == FormatFileSystem.NTFS
            StepCard(
                stepLabel = "FORMAT OPTIONS",
                title = "Partition Table & Filesystem",
                icon = Icons.Default.CleaningServices
            ) {
                Text(
                    text = "File System",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FormatFileSystem.entries.forEach { fs ->
                        FilterChip(
                            selected = state.formatConfig.fileSystem == fs,
                            onClick = { onFileSystemChange(fs) },
                            enabled = !state.progress.isRunning,
                            label = { Text(fs.label) }
                        )
                    }
                }
                Text(
                    text = state.formatConfig.fileSystem.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                OutlinedTextField(
                    value = state.formatConfig.volumeLabel,
                    onValueChange = onLabelChange,
                    label = { Text(if (isNtfs) "Volume Label (max 32 chars)" else "Volume Label (max 11 chars)") },
                    supportingText = {
                        val sanitized = when (state.formatConfig.fileSystem) {
                            FormatFileSystem.NTFS -> NtfsNative.sanitizeVolumeLabel(state.formatConfig.volumeLabel)
                            FormatFileSystem.EXFAT -> ExfatFormatter.sanitizeVolumeLabel(state.formatConfig.volumeLabel)
                            FormatFileSystem.FAT32 -> Fat32Formatter.sanitizeVolumeLabel(state.formatConfig.volumeLabel)
                        }
                        Text("Will be written as: $sanitized (${state.formatConfig.fileSystem.label})")
                    },
                    singleLine = true,
                    enabled = !state.progress.isRunning,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Partition Scheme",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                PartitionScheme.entries.forEach { scheme ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !state.progress.isRunning) { onSchemeChange(scheme) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = state.formatConfig.partitionScheme == scheme,
                            onClick = { onSchemeChange(scheme) },
                            enabled = !state.progress.isRunning
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(scheme.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(scheme.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Filesystem: ${state.formatConfig.fileSystem.label} (Quick Format, 1 MiB aligned) — plain unencrypted USB drive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            StepCard(
                stepLabel = "RECOVERY & HEALTH",
                title = "Drive Repair & Bad-Block Check",
                icon = Icons.Default.Warning
            ) {
                Text(
                    text = "Fix drives corrupted by interrupted writes or run a non-destructive read test before flashing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onDeepCleanClick,
                        enabled = state.canFormatOnly,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Deep Clean")
                    }
                    OutlinedButton(
                        onClick = onBadBlockClick,
                        enabled = state.canFormatOnly,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Check Blocks")
                    }
                }
            }
        }

        item {
            ActionProgressCard(
                state = state,
                idleButtonLabel = "Format Pendrive Now",
                idleEnabled = state.canFormatOnly,
                isDestructive = true,
                onStartClick = onFormatClick,
                onCancelClick = onCancelClick,
                onResetClick = onResetClick
            )
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun UsbDrivePickerContent(
    drives: List<UsbDriveInfo>,
    selectedDriveId: Int?,
    enabled: Boolean = true,
    onRefreshDrives: () -> Unit,
    onSelectDrive: (Int) -> Unit,
    onRequestPermission: (UsbDriveInfo) -> Unit
) {
    if (drives.isEmpty()) {
        Text(
            text = "No USB flash drive detected yet. Plug in a pendrive (8 GB+ recommended) via an OTG adapter and tap Refresh.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onRefreshDrives,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Scan USB OTG")
        }
    } else {
        drives.forEach { drive ->
            val selected = drive.deviceId == selectedDriveId
            Surface(
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(
                    width = 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                ),
                color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
                } else {
                    MaterialTheme.colorScheme.surface
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clickable(enabled = enabled) { onSelectDrive(drive.deviceId) }
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = selected,
                        enabled = enabled,
                        onClick = { onSelectDrive(drive.deviceId) }
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = drive.displayTitle,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = buildString {
                                drive.capacityBytes?.let {
                                    append(Formatters.formatBytes(it))
                                    append(" • ")
                                }
                                append(drive.usbIdLabel)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (drive.hasPermission) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = "Permission granted",
                            tint = Color(0xFF22C55E),
                            modifier = Modifier.size(20.dp)
                        )
                    } else {
                        TextButton(
                            onClick = { onRequestPermission(drive) },
                            enabled = enabled
                        ) {
                            Text("Grant")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionProgressCard(
    state: MainUiState,
    idleButtonLabel: String,
    idleEnabled: Boolean,
    isDestructive: Boolean = false,
    onStartClick: () -> Unit,
    onCancelClick: () -> Unit,
    onResetClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            val p = state.progress
            if (p.phase != FlashPhase.IDLE) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = p.phase.label,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${(p.fraction.coerceIn(0f, 1f) * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { p.fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = p.errorMessage ?: p.detail.ifBlank { "${(p.fraction * 100).toInt()}%" },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (p.phase == FlashPhase.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                if (p.speedBytesPerSec > 0L) {
                    Text(
                        text = "${Formatters.formatBytes(p.bytesProcessed)} / ${Formatters.formatBytes(p.totalBytes)} • ${Formatters.formatBytes(p.speedBytesPerSec)}/s",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                val etaText = p.etaSeconds?.let { "Est. left: ${Formatters.formatDuration(it)}" }
                    ?: if (p.isRunning) "Estimating time left..." else null
                if (p.elapsedSeconds > 0L || etaText != null) {
                    val timeParts = buildList {
                        if (p.elapsedSeconds > 0L) add("Elapsed: ${Formatters.formatDuration(p.elapsedSeconds)}")
                        if (etaText != null && p.isRunning) add(etaText)
                    }.joinToString(" • ")
                    if (timeParts.isNotEmpty()) {
                        Text(
                            text = timeParts,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            when {
                p.isRunning -> {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Do NOT disconnect the USB drive while processing. If disconnected while processing, it can damage your USB device.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onCancelClick,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Cancel")
                    }
                }
                p.phase == FlashPhase.COMPLETED || p.phase == FlashPhase.FAILED || p.phase == FlashPhase.CANCELLED -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onResetClick,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Reset")
                        }
                        Button(
                            onClick = onStartClick,
                            enabled = idleEnabled,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Run Again")
                        }
                    }
                }
                else -> {
                    Button(
                        onClick = onStartClick,
                        enabled = idleEnabled,
                        colors = if (isDestructive) {
                            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Text(idleButtonLabel, fontWeight = FontWeight.SemiBold)
                    }
                    if (!state.isBatterySafe) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Battery is ${state.batteryPercent}%. Charge above 50% to continue safely.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SafetyNoticeBanner(
    batteryPercent: Int,
    isCharging: Boolean,
    isBatterySafe: Boolean
) {
    val containerColor = if (isBatterySafe) {
        MaterialTheme.colorScheme.surfaceVariant
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    val borderColor = if (isBatterySafe) {
        Color(0xFFF59E0B)
    } else {
        MaterialTheme.colorScheme.error
    }
    val iconTint = if (isBatterySafe) {
        Color(0xFFF59E0B)
    } else {
        MaterialTheme.colorScheme.error
    }
    val textColor = if (isBatterySafe) {
        MaterialTheme.colorScheme.onSurfaceVariant
    } else {
        MaterialTheme.colorScheme.onErrorContainer
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = "Safety warning",
                tint = iconTint,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp)
            )
            Spacer(Modifier.width(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Important Safety Note (Battery: $batteryPercent%${if (isCharging) ", Charging" else ""})",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = if (isBatterySafe) MaterialTheme.colorScheme.onSurface else textColor
                )
                Text(
                    text = if (isBatterySafe) {
                        "• Use this app only when battery level is more than 50%."
                    } else {
                        "• Battery is too low ($batteryPercent%). Please charge your device above 50% before starting."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor,
                    fontWeight = if (isBatterySafe) FontWeight.Normal else FontWeight.SemiBold
                )
                Text(
                    text = "• Do NOT disconnect the USB drive while processing. If disconnected while processing, it can damage your USB device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor
                )
            }
        }
    }
}

@Composable
private fun StepCard(
    stepLabel: String,
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        text = stepLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}

@Composable
private fun LogsScreen(
    state: MainUiState,
    onClearLogs: () -> Unit,
    onClearPreviousLogs: () -> Unit
) {
    var showPrevious by rememberSaveable { mutableStateOf(state.previousSessionInterrupted) }
    val context = LocalContext.current

    LaunchedEffect(state.previousSessionInterrupted) {
        if (state.previousSessionInterrupted) {
            showPrevious = true
        }
    }

    val displayedLogs = if (showPrevious) state.previousLogs else state.logs
    val hasCopyableContent = displayedLogs.isNotEmpty() || (showPrevious && !state.previousSessionSummary.isNullOrBlank())

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (showPrevious) "Last Process Log" else "Operation Logs",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                val buildLogText: () -> String = {
                    buildString {
                        if (showPrevious && !state.previousSessionSummary.isNullOrBlank()) {
                            appendLine(state.previousSessionSummary)
                            if (displayedLogs.isNotEmpty()) appendLine()
                        }
                        displayedLogs.forEach { entry ->
                            appendLine("[${entry.timestamp}] ${entry.message}")
                        }
                    }.trimEnd()
                }
                TextButton(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("winBoot Logs", buildLogText()))
                        Toast.makeText(
                            context,
                            "Copied ${displayedLogs.size} log line${if (displayedLogs.size == 1) "" else "s"} to clipboard",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    enabled = hasCopyableContent
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("Copy")
                }
                IconButton(
                    onClick = {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "winBoot Logs")
                            putExtra(Intent.EXTRA_TEXT, buildLogText())
                        }
                        context.startActivity(Intent.createChooser(sendIntent, "Share winBoot Logs"))
                    },
                    enabled = hasCopyableContent
                ) {
                    Icon(
                        Icons.Default.Share,
                        contentDescription = "Share logs",
                        modifier = Modifier.size(18.dp)
                    )
                }
                TextButton(
                    onClick = { if (showPrevious) onClearPreviousLogs() else onClearLogs() },
                    enabled = !state.progress.isRunning
                ) {
                    Text("Clear")
                }
            }
        }

        if (state.previousLogs.isNotEmpty() || !state.previousSessionSummary.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !showPrevious,
                    onClick = { showPrevious = false },
                    label = { Text("Current (${state.logs.size})") }
                )
                FilterChip(
                    selected = showPrevious,
                    onClick = { showPrevious = true },
                    label = {
                        Text(
                            if (state.previousSessionInterrupted) "Last (Interrupted)" else "Last (${state.previousLogs.size})"
                        )
                    }
                )
            }
        }

        if (showPrevious && !state.previousSessionSummary.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = if (state.previousSessionInterrupted) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                border = BorderStroke(
                    1.dp,
                    if (state.previousSessionInterrupted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Text(
                    text = state.previousSessionSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.previousSessionInterrupted) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            if (displayedLogs.isEmpty()) {
                Text(
                    if (showPrevious) "No saved previous process log." else "No logs yet.",
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(displayedLogs) { entry ->
                        val color = when (entry.level) {
                            LogLevel.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
                            LogLevel.WARN -> Color(0xFFF59E0B)
                            LogLevel.ERROR -> MaterialTheme.colorScheme.error
                            LogLevel.SUCCESS -> Color(0xFF22C55E)
                        }
                        Text(
                            text = "[${entry.timestamp}] ${entry.message}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            color = color
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BootGuideScreen(appVersion: String = "") {
    val keys = listOf(
        "Dell" to "F12 (Boot Menu) / F2 (BIOS)",
        "HP" to "F9 (Boot Menu) / F10 (BIOS)",
        "Lenovo" to "F12 or Novo Button / F2 (BIOS)",
        "ASUS" to "F8 or Esc (Boot Menu) / F2 or Del (BIOS)",
        "Acer" to "F12 (Boot Menu) / F2 (BIOS)",
        "MSI" to "F11 (Boot Menu) / Del (BIOS)",
        "Gigabyte" to "F12 (Boot Menu) / Del (BIOS)"
    )

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Hardware Checklist", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    Text("• Android phone with USB OTG support (Android 8.0+)", style = MaterialTheme.typography.bodySmall)
                    Text("• Quality USB 3.0 flash drive (8 GB minimum, 16 GB+ recommended)", style = MaterialTheme.typography.bodySmall)
                    Text("• Phone battery above 50% (OTG powers the flash drive)", style = MaterialTheme.typography.bodySmall)
                    Text("• Any Windows 10/11 ISO (official or custom AIO), Linux ISO, or .img / .img.gz / .img.xz / .zip image", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("PC Boot Menu Keys", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    keys.forEach { (brand, key) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(brand, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                            Text(key, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("About Me", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "KB",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                        Column {
                            Text(
                                text = "Krutarth Belani",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = buildString {
                                    append("Creator of winBoot")
                                    if (appVersion.isNotBlank()) append(" • v$appVersion")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}
