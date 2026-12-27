package com.winboot.usb.iso

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.winboot.usb.model.BootMode
import com.winboot.usb.model.Formatters
import com.winboot.usb.model.IsoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.InputStream

/**
 * Inspects ISO 9660 / UDF headers and runs a fast metadata-only preflight scan
 * directly from a Storage Access Framework Uri without reading multi-GB payloads.
 * Supports official Windows ISOs, custom AIO ISOs (including >4 GB install.esd),
 * Linux/hybrid ISOs, and raw .img/.bin disk images.
 */
object IsoInspector {

    const val FAT32_MAX_FILE_BYTES: Long = 4L * 1024L * 1024L * 1024L - 1L
    private const val SECTOR_SIZE = 2048
    private const val PRIMARY_VD_SECTOR = 16 // Offset 0x8000

    data class PreflightResult(
        val isWindowsIso: Boolean,
        val hasEfiBoot: Boolean,
        val isLinuxOrHybrid: Boolean,
        val oversizedWimFiles: List<String>,
        val oversizedNonWimFiles: List<String>,
        val recommendedBootMode: BootMode,
        val summaryNotes: List<String>
    )

    suspend fun inspect(context: Context, uri: Uri): IsoInfo = withContext(Dispatchers.IO) {
        val (displayName, sizeBytes) = queryMeta(context, uri)
        val notes = mutableListOf<String>()

        var isIso9660 = false
        var isUdf = false
        var volumeLabel: String? = null
        var compressionFormat: String? = null

        context.contentResolver.openInputStream(uri)?.use { stream ->
            val head = ByteArray(16)
            val headRead = readFully(stream, head)
            compressionFormat = CompressedImageReader.detectFormat(head, headRead, displayName)
            if (compressionFormat == null && headRead >= 0) {
                val toSkip = PRIMARY_VD_SECTOR.toLong() * SECTOR_SIZE - headRead.toLong()
                val skipped = toSkip <= 0L || skipFully(stream, toSkip)
                if (skipped) {
                    val buffer = ByteArray(SECTOR_SIZE * 8)
                    val read = readFully(stream, buffer)
                    if (read >= SECTOR_SIZE) {
                        val result = parseHeaderBlock(buffer, read)
                        isIso9660 = result.isIso9660
                        isUdf = result.isUdf
                        volumeLabel = result.volumeLabel
                    }
                }
            }
        } ?: notes.add("Could not open ISO stream for header inspection.")

        val lowerName = displayName.lowercase()
        val isCompressed = compressionFormat != null
        val isRawDiskImage = (!isIso9660 && !isUdf &&
            (lowerName.endsWith(".img") || lowerName.endsWith(".raw") || lowerName.endsWith(".bin")) &&
            sizeBytes > 0L) || (isCompressed && sizeBytes > 0L)

        val exceedsFat32 = sizeBytes > FAT32_MAX_FILE_BYTES
        if (isUdf) {
            notes.add("UDF filesystem detected (standard for Windows 10/11 ISOs).")
        }
        if (isIso9660) {
            notes.add("ISO 9660 Primary Volume Descriptor verified.")
        }

        // Fast metadata-only preflight scan (reads directory tree, not file contents)
        var preflight: PreflightResult? = null
        if ((isIso9660 || isUdf) && !isCompressed) {
            runCatching {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@runCatching
                val input = FileInputStream(pfd.fileDescriptor)
                FileChannelSource(input.channel, closeableOwner = pfd).use { src ->
                    val reader = IsoExtractor.open(src)
                    val entries = reader.listAllEntries()
                    preflight = analyzeEntries(entries, exceedsFat32)
                }
            }.onFailure { err ->
                notes.add("Preflight scan note: ${err.message ?: "could not pre-read directory tree."}")
            }
        }

        val recommendedMode = when {
            isCompressed -> {
                notes.add("$compressionFormat compressed image detected → auto-decompresses during Raw Hybrid Write (dd).")
                BootMode.RAW_HYBRID_WRITE
            }
            isRawDiskImage -> {
                notes.add("Raw disk image detected → recommended: Raw Hybrid Write (dd).")
                BootMode.RAW_HYBRID_WRITE
            }
            preflight != null -> {
                notes.addAll(preflight!!.summaryNotes)
                preflight!!.recommendedBootMode
            }
            !isIso9660 && !isUdf -> {
                notes.add("Warning: Standard ISO9660/UDF signatures were not found at offset 32 KB.")
                BootMode.RAW_HYBRID_WRITE
            }
            exceedsFat32 -> {
                notes.add("Image exceeds 4 GB → Universal (NTFS + UEFI:NTFS) recommended.")
                BootMode.WINDOWS_UEFI_NTFS
            }
            else -> BootMode.WINDOWS_UEFI_FAT32
        }

        val suggestedLabel = suggestVolumeLabel(displayName, volumeLabel, preflight?.isWindowsIso == true)

        IsoInfo(
            uri = uri,
            displayName = displayName,
            sizeBytes = sizeBytes,
            isIso9660 = isIso9660,
            isUdf = isUdf,
            volumeLabel = volumeLabel,
            exceedsFat32Limit = exceedsFat32,
            notes = notes,
            isRawDiskImage = isRawDiskImage,
            compressionFormat = compressionFormat,
            isWindowsIso = preflight?.isWindowsIso == true,
            hasEfiBoot = preflight?.hasEfiBoot == true,
            isLinuxOrHybrid = preflight?.isLinuxOrHybrid == true,
            oversizedWimFiles = preflight?.oversizedWimFiles.orEmpty(),
            oversizedNonWimFiles = preflight?.oversizedNonWimFiles.orEmpty(),
            recommendedBootMode = recommendedMode,
            recommendedLabel = suggestedLabel
        )
    }

    internal fun analyzeEntries(entries: List<IsoFileEntry>, isoExceedsFat32: Boolean = false): PreflightResult {
        val paths = entries.map { it.path.lowercase() }
        val files = entries.filter { !it.isDirectory }

        val hasWindowsPayload = paths.any {
            it == "sources/install.wim" || it == "sources/install.esd" || it == "sources/boot.wim"
        }
        val hasSetupExe = paths.any { it == "setup.exe" }
        val isWindowsIso = hasWindowsPayload || (hasSetupExe && paths.any { it.startsWith("sources/") })

        val hasEfiBoot = paths.any {
            it == "efi/boot/bootx64.efi" || it == "efi/boot/bootaa64.efi" || it == "efi/boot/bootia32.efi"
        }

        val hasLinuxMarkers = paths.any {
            it.startsWith("isolinux/") || it.startsWith("casper/") || it.startsWith("live/") ||
                it.startsWith(".disk/") || it.startsWith("boot/grub/") || it == "isolinux.bin"
        }
        val isLinuxOrHybrid = !isWindowsIso && (hasLinuxMarkers || hasEfiBoot)

        val oversizedWim = mutableListOf<String>()
        val oversizedNonWim = mutableListOf<String>()
        for (f in files) {
            if (f.sizeBytes > FAT32_MAX_FILE_BYTES) {
                val entryLabel = "${f.path} (${Formatters.formatBytes(f.sizeBytes)})"
                if (f.name.endsWith(".wim", ignoreCase = true)) {
                    oversizedWim.add(entryLabel)
                } else {
                    oversizedNonWim.add(entryLabel)
                }
            }
        }

        val notes = mutableListOf<String>()
        val mode = when {
            isWindowsIso && oversizedNonWim.isNotEmpty() -> {
                notes.add("Windows ISO with >4 GB file(s): ${oversizedNonWim.joinToString(", ")}.")
                notes.add("Auto-selected Universal (NTFS + UEFI:NTFS) — copies untouched with no splitting.")
                BootMode.WINDOWS_UEFI_NTFS
            }
            isWindowsIso && oversizedWim.isNotEmpty() -> {
                notes.add("Windows ISO with >4 GB WIM: ${oversizedWim.joinToString(", ")}.")
                notes.add("Auto-selected Universal (NTFS + UEFI:NTFS) for faster copy & no splitting (FAT32 split also supported).")
                BootMode.WINDOWS_UEFI_NTFS
            }
            isWindowsIso -> {
                notes.add("Windows ISO detected (all files ≤ 4 GB). Ready for FAT32 or Universal NTFS.")
                if (isoExceedsFat32) BootMode.WINDOWS_UEFI_NTFS else BootMode.WINDOWS_UEFI_FAT32
            }
            isLinuxOrHybrid -> {
                notes.add("Linux / non-Windows bootable ISO detected → auto-selected Raw Hybrid Write (dd).")
                BootMode.RAW_HYBRID_WRITE
            }
            oversizedNonWim.isNotEmpty() -> {
                notes.add("Contains >4 GB file(s): ${oversizedNonWim.joinToString(", ")} → NTFS + UEFI:NTFS recommended.")
                BootMode.WINDOWS_UEFI_NTFS
            }
            else -> {
                notes.add("Non-Windows ISO detected. Raw Hybrid Write (dd) is safest for general OS images.")
                BootMode.RAW_HYBRID_WRITE
            }
        }

        return PreflightResult(
            isWindowsIso = isWindowsIso,
            hasEfiBoot = hasEfiBoot,
            isLinuxOrHybrid = isLinuxOrHybrid,
            oversizedWimFiles = oversizedWim,
            oversizedNonWimFiles = oversizedNonWim,
            recommendedBootMode = mode,
            summaryNotes = notes
        )
    }

    internal fun suggestVolumeLabel(displayName: String, isoLabel: String?, isWindowsIso: Boolean): String {
        val lower = displayName.lowercase()
        return when {
            isWindowsIso && (lower.contains("win11") || lower.contains("windows11") || lower.contains("windows 11")) -> "WIN_11"
            isWindowsIso && (lower.contains("win10") || lower.contains("windows10") || lower.contains("windows 10")) -> "WIN_10"
            !isoLabel.isNullOrBlank() -> isoLabel.trim().take(11)
            else -> displayName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"), "_").take(11).ifBlank { "WINBOOT" }
        }
    }

    internal data class HeaderParseResult(
        val isIso9660: Boolean,
        val isUdf: Boolean,
        val volumeLabel: String?
    )

    internal fun parseHeaderBlock(buffer: ByteArray, length: Int): HeaderParseResult {
        var isIso9660 = false
        var isUdf = false
        var volumeLabel: String? = null

        var offset = 0
        while (offset + 6 <= length) {
            val id = String(buffer, offset + 1, 5, Charsets.US_ASCII)
            when (id) {
                "CD001" -> {
                    val vdType = buffer[offset].toInt() and 0xFF
                    if (vdType == 1 && offset + 72 <= length) {
                        isIso9660 = true
                        val rawLabel = String(buffer, offset + 40, 32, Charsets.US_ASCII)
                            .trim { it <= ' ' }
                        if (rawLabel.isNotBlank()) {
                            volumeLabel = rawLabel
                        }
                    }
                }
                "BEA01", "NSR02", "NSR03" -> {
                    isUdf = true
                }
            }
            offset += SECTOR_SIZE
        }

        return HeaderParseResult(
            isIso9660 = isIso9660,
            isUdf = isUdf,
            volumeLabel = volumeLabel
        )
    }

    private fun queryMeta(context: Context, uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment ?: "selected.iso"
        var size = 0L
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    name = cursor.getString(nameIdx)
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }

    private fun skipFully(stream: InputStream, bytesToSkip: Long): Boolean {
        var remaining = bytesToSkip
        val scratch = ByteArray(8192)
        while (remaining > 0) {
            val skipped = stream.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val read = stream.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (read < 0) return false
                remaining -= read
            }
        }
        return true
    }

    private fun readFully(stream: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val read = stream.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return total
    }
}
