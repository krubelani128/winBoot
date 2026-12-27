package com.winboot.usb.model

import android.net.Uri

enum class BootMode(val title: String, val subtitle: String) {
    WINDOWS_UEFI_NTFS(
        title = "Universal (NTFS + UEFI:NTFS)",
        subtitle = "Best for ANY Windows ISO (official or custom AIO). Handles >4 GB install.esd & install.wim with no splitting."
    ),
    WINDOWS_UEFI_FAT32(
        title = "Windows UEFI (FAT32 + WIM Split)",
        subtitle = "Native FAT32. Auto-splits install.wim >4 GB (does not support >4 GB solid install.esd)."
    ),
    RAW_HYBRID_WRITE(
        title = "Raw Hybrid Image Write (dd)",
        subtitle = "Any Linux, recovery, or hybrid OS ISO / IMG (written block-for-block)."
    );

    val isWindowsMode: Boolean
        get() = this == WINDOWS_UEFI_NTFS || this == WINDOWS_UEFI_FAT32
}

enum class FormatFileSystem(val label: String, val subtitle: String) {
    FAT32("FAT32", "Best compatibility (4 GB max single file)"),
    EXFAT("exFAT", "Modern cross-platform (Windows/Mac/Android, >4 GB)"),
    NTFS("NTFS", "No 4 GB file limit (Windows / large files)")
}

enum class PartitionScheme(val title: String, val shortLabel: String, val subtitle: String) {
    GPT(
        title = "GPT (UEFI)",
        shortLabel = "GPT",
        subtitle = "Modern PCs & laptops (recommended for Windows 11 / 10)."
    ),
    MBR(
        title = "MBR (Legacy BIOS / UEFI)",
        shortLabel = "MBR",
        subtitle = "Older PCs (Legacy BIOS boot code + UEFI:NTFS helper)."
    )
}

enum class WindowsConfigPreset(
    val title: String,
    val description: String,
    val defaultScheme: PartitionScheme,
    val defaultLabel: String,
    val defaultBypass: Win11BypassOptions
) {
    GENERIC_WIN11(
        title = "Win 11 Generic",
        description = "Standard UEFI GPT setup with TPM/RAM/SecureBoot & local account bypass.",
        defaultScheme = PartitionScheme.GPT,
        defaultLabel = "WIN11_USB",
        defaultBypass = Win11BypassOptions(
            bypassTpmSecureBootRam = true,
            bypassMicrosoftAccount = true,
            disablePrivacyPrompts = true,
            localAccountName = "Admin"
        )
    ),
    GENERIC_WIN10(
        title = "Win 10 Generic",
        description = "Standard UEFI GPT clean install with privacy defaults.",
        defaultScheme = PartitionScheme.GPT,
        defaultLabel = "WIN10_USB",
        defaultBypass = Win11BypassOptions(
            bypassTpmSecureBootRam = false,
            bypassMicrosoftAccount = false,
            disablePrivacyPrompts = true,
            localAccountName = "User"
        )
    ),
    CUSTOM(
        title = "Custom",
        description = "Manually choose partition scheme, label, and autounattend.xml options.",
        defaultScheme = PartitionScheme.GPT,
        defaultLabel = "WINBOOT",
        defaultBypass = Win11BypassOptions()
    )
}

data class FormatConfig(
    val volumeLabel: String = "WINBOOT",
    val partitionScheme: PartitionScheme = PartitionScheme.GPT,
    val fileSystem: FormatFileSystem = FormatFileSystem.FAT32,
    val quickFormat: Boolean = true
)

data class IsoInfo(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val isIso9660: Boolean,
    val isUdf: Boolean,
    val volumeLabel: String?,
    val exceedsFat32Limit: Boolean,
    val notes: List<String> = emptyList(),
    val isRawDiskImage: Boolean = false,
    val compressionFormat: String? = null,
    val isWindowsIso: Boolean = false,
    val hasEfiBoot: Boolean = false,
    val isLinuxOrHybrid: Boolean = false,
    val oversizedWimFiles: List<String> = emptyList(),
    val oversizedNonWimFiles: List<String> = emptyList(),
    val recommendedBootMode: BootMode = BootMode.WINDOWS_UEFI_FAT32,
    val recommendedLabel: String? = null
) {
    val isValidImage: Boolean
        get() = isIso9660 || isUdf || isRawDiskImage

    val isCompressedImage: Boolean
        get() = !compressionFormat.isNullOrBlank()

    val hasOversizedNonWim: Boolean
        get() = oversizedNonWimFiles.isNotEmpty()
}

data class UsbDriveInfo(
    val deviceId: Int,
    val deviceName: String,
    val productName: String,
    val manufacturerName: String?,
    val vendorId: Int,
    val productId: Int,
    val interfaceIndex: Int,
    val hasPermission: Boolean,
    val capacityBytes: Long? = null
) {
    val displayTitle: String
        get() = buildString {
            if (!manufacturerName.isNullOrBlank()) {
                append(manufacturerName.trim())
                append(" ")
            }
            append(productName.ifBlank { "USB Mass Storage" })
        }

    val usbIdLabel: String
        get() = "VID:${vendorId.toString(16).uppercase().padStart(4, '0')} PID:${productId.toString(16).uppercase().padStart(4, '0')}"
}

data class Win11BypassOptions(
    val bypassTpmSecureBootRam: Boolean = false,
    val bypassMicrosoftAccount: Boolean = false,
    val disableBitLocker: Boolean = false,
    val skipWirelessSetup: Boolean = false,
    val disablePrivacyPrompts: Boolean = false,
    val localAccountName: String = "User"
) {
    val anyEnabled: Boolean
        get() = bypassTpmSecureBootRam ||
            bypassMicrosoftAccount ||
            disableBitLocker ||
            skipWirelessSetup ||
            disablePrivacyPrompts
}

enum class FlashPhase(val label: String) {
    IDLE("Ready"),
    VALIDATE_ISO("Validating ISO image"),
    OPEN_USB("Opening USB drive via OTG"),
    PARTITION_GPT("Writing partition table"),
    FORMAT_FAT32("Formatting FAT32 filesystem"),
    FORMAT_EXFAT("Formatting exFAT filesystem"),
    FORMAT_NTFS("Formatting NTFS filesystem"),
    WRITE_UEFI_NTFS("Writing UEFI:NTFS bootloader"),
    EXTRACT_ISO("Extracting Windows setup files"),
    SPLIT_WIM("Splitting install.wim (> 4 GB)"),
    WRITE_AUTOUNATTEND("Writing autounattend.xml"),
    VERIFY_FLUSH("Verifying & flushing buffers"),
    RECOVERY_WIPE("Deep cleaning USB headers"),
    BAD_BLOCK_CHECK("Checking USB blocks"),
    COMPLETED("Bootable USB ready"),
    CANCELLED("Cancelled"),
    FAILED("Failed")
}

data class FlashProgress(
    val phase: FlashPhase = FlashPhase.IDLE,
    val fraction: Float = 0f,
    val bytesProcessed: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val elapsedSeconds: Long = 0L,
    val etaSeconds: Long? = null,
    val detail: String = "",
    val errorMessage: String? = null
) {
    val isRunning: Boolean
        get() = phase != FlashPhase.IDLE &&
            phase != FlashPhase.COMPLETED &&
            phase != FlashPhase.CANCELLED &&
            phase != FlashPhase.FAILED
}

data class LogEntry(
    val timestamp: String,
    val level: LogLevel,
    val message: String
)

enum class LogLevel { INFO, WARN, ERROR, SUCCESS }

object Formatters {
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unitIndex = 0
        while (value >= 1024.0 && unitIndex < units.lastIndex) {
            value /= 1024.0
            unitIndex++
        }
        return if (unitIndex == 0) {
            "${value.toLong()} ${units[unitIndex]}"
        } else {
            String.format("%.2f %s", value, units[unitIndex])
        }
    }

    fun formatDuration(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val hrs = safe / 3600L
        val mins = (safe % 3600L) / 60L
        val secs = safe % 60L
        return when {
            hrs > 0L -> String.format("%dh %02dm %02ds", hrs, mins, secs)
            mins > 0L -> String.format("%dm %02ds", mins, secs)
            else -> "${secs}s"
        }
    }
}
