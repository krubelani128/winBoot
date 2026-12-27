package com.winboot.usb.engine

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.winboot.usb.fs.ExfatFormatter
import com.winboot.usb.fs.ExfatVerifier
import com.winboot.usb.fs.Fat32Formatter
import com.winboot.usb.fs.Fat32Verifier
import com.winboot.usb.fs.Fat32Writer
import com.winboot.usb.fs.LegacyBiosBootCode
import com.winboot.usb.fs.NtfsNative
import com.winboot.usb.fs.NtfsVerifier
import com.winboot.usb.fs.UefiNtfsImage
import com.winboot.usb.fs.UsbFormatter
import com.winboot.usb.iso.CompressedImageReader
import com.winboot.usb.iso.FileChannelSource
import com.winboot.usb.iso.IsoExtractor
import com.winboot.usb.iso.IsoInspector
import com.winboot.usb.model.BootMode
import com.winboot.usb.model.FlashPhase
import com.winboot.usb.model.FlashProgress
import com.winboot.usb.model.FormatConfig
import com.winboot.usb.model.FormatFileSystem
import com.winboot.usb.model.Formatters
import com.winboot.usb.model.IsoInfo
import com.winboot.usb.model.LogLevel
import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.model.Win11BypassOptions
import com.winboot.usb.usb.BlockDeviceGeometry
import com.winboot.usb.usb.UsbMassStorageTransport
import com.winboot.usb.wim.WimSplitter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

data class FlashRequest(
    val isoInfo: IsoInfo,
    val usbDevice: UsbDevice,
    val interfaceIndex: Int,
    val bootMode: BootMode,
    val formatConfig: FormatConfig,
    val bypassOptions: Win11BypassOptions
)

/**
 * Coordinates Rufus-style bootable USB creation, drive formatting, recovery, and health checks over USB OTG.
 */
class BootMediaEngine(private val context: Context) {

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    suspend fun formatDriveOnly(
        usbDevice: UsbDevice,
        interfaceIndex: Int,
        config: FormatConfig,
        onProgress: (FlashProgress) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ) = withContext(Dispatchers.IO) {
        try {
            onProgress(
                FlashProgress(
                    phase = FlashPhase.OPEN_USB,
                    fraction = 0.08f,
                    detail = "Opening USB drive via OTG..."
                )
            )
            val transport = UsbMassStorageTransport(usbManager, usbDevice, interfaceIndex)
            transport.use { usb ->
                usb.open()
                val ready = usb.testUnitReady()
                onLog(LogLevel.INFO, "SCSI TEST UNIT READY -> $ready")

                val geometry = usb.readCapacity()
                onLog(
                    LogLevel.INFO,
                    "USB geometry: ${geometry.blockCount} blocks × ${geometry.blockSize} B = ${Formatters.formatBytes(geometry.totalCapacityBytes)}"
                )

                when (config.fileSystem) {
                    FormatFileSystem.FAT32 -> {
                        val partition = UsbFormatter.format(
                            usb = usb,
                            geometry = geometry,
                            config = config
                        ) { fraction, detail ->
                            val phase = if (fraction < 0.40f) FlashPhase.PARTITION_GPT else FlashPhase.FORMAT_FAT32
                            onProgress(
                                FlashProgress(
                                    phase = phase,
                                    fraction = fraction * 0.92f,
                                    detail = detail
                                )
                            )
                            onLog(LogLevel.INFO, detail)
                        }

                        onProgress(
                            FlashProgress(
                                phase = FlashPhase.VERIFY_FLUSH,
                                fraction = 0.96f,
                                detail = "Flushing cache & verifying formatted USB..."
                            )
                        )
                        usb.synchronizeCache()
                        val safeLabel = Fat32Formatter.sanitizeVolumeLabel(config.volumeLabel)
                        val fatLayout = Fat32Formatter.buildVolume(
                            partitionSectorCount = partition.sectorCount,
                            volumeLabel = safeLabel,
                            blockSize = geometry.blockSize,
                            hiddenSectors = partition.firstLba
                        )
                        val report = Fat32Verifier.verify(
                            disk = usb,
                            partitionScheme = config.partitionScheme,
                            partitionStartLba = partition.firstLba,
                            layout = fatLayout
                        )
                        if (!report.isBootReady) {
                            throw IOException("Format verification failed: ${report.issues.joinToString("; ")}")
                        }

                        onProgress(
                            FlashProgress(
                                phase = FlashPhase.COMPLETED,
                                fraction = 1f,
                                detail = "USB formatted & verified (${config.partitionScheme.shortLabel} + FAT32, ${Formatters.formatBytes(partition.sectorCount * geometry.blockSize)})."
                            )
                        )
                        onLog(LogLevel.SUCCESS, "Pendrive format complete & verified. Safe to use or copy files.")
                    }
                    FormatFileSystem.EXFAT -> {
                        val (partition, exfatLayout) = UsbFormatter.formatExfatOnly(
                            usb = usb,
                            geometry = geometry,
                            config = config
                        ) { fraction, detail ->
                            val phase = if (fraction < 0.35f) FlashPhase.PARTITION_GPT else FlashPhase.FORMAT_EXFAT
                            onProgress(
                                FlashProgress(
                                    phase = phase,
                                    fraction = fraction * 0.92f,
                                    detail = detail
                                )
                            )
                            onLog(LogLevel.INFO, detail)
                        }
                        onProgress(
                            FlashProgress(
                                phase = FlashPhase.VERIFY_FLUSH,
                                fraction = 0.96f,
                                detail = "Flushing cache & verifying exFAT volume..."
                            )
                        )
                        usb.synchronizeCache()
                        val report = ExfatVerifier.verify(
                            disk = usb,
                            partitionScheme = config.partitionScheme,
                            partitionStartLba = partition.firstLba,
                            layout = exfatLayout
                        )
                        if (!report.isValid) {
                            throw IOException("exFAT format verification failed: ${report.issues.joinToString("; ")}")
                        }
                        onProgress(
                            FlashProgress(
                                phase = FlashPhase.COMPLETED,
                                fraction = 1f,
                                detail = "USB formatted & verified (${config.partitionScheme.shortLabel} + exFAT, ${Formatters.formatBytes(partition.sectorCount * geometry.blockSize)})."
                            )
                        )
                        onLog(LogLevel.SUCCESS, "Pendrive exFAT format complete & verified. Cross-platform & no 4 GB file limit.")
                    }
                    FormatFileSystem.NTFS -> {
                        val partition = UsbFormatter.formatNtfsOnly(
                            usb = usb,
                            geometry = geometry,
                            config = config,
                            onStage = { fraction, detail ->
                                val phase = if (fraction < 0.40f) FlashPhase.PARTITION_GPT else FlashPhase.FORMAT_NTFS
                                onProgress(
                                    FlashProgress(
                                        phase = phase,
                                        fraction = fraction * 0.92f,
                                        detail = detail
                                    )
                                )
                                onLog(LogLevel.INFO, detail)
                            },
                            onLog = onLog
                        )
                        onProgress(
                            FlashProgress(
                                phase = FlashPhase.VERIFY_FLUSH,
                                fraction = 0.96f,
                                detail = "Flushing cache & verifying NTFS volume..."
                            )
                        )
                        usb.synchronizeCache()
                        val report = NtfsVerifier.verify(
                            disk = usb,
                            partitionScheme = config.partitionScheme,
                            mainPartition = partition,
                            uefiNtfsPartition = null,
                            uefiNtfsImage = null,
                            blockSize = geometry.blockSize
                        )
                        if (!report.isBootReady) {
                            throw IOException("NTFS format verification failed: ${report.issues.joinToString("; ")}")
                        }
                        onProgress(
                            FlashProgress(
                                phase = FlashPhase.COMPLETED,
                                fraction = 1f,
                                detail = "USB formatted & verified (${config.partitionScheme.shortLabel} + NTFS, ${Formatters.formatBytes(partition.sectorCount * geometry.blockSize)})."
                            )
                        )
                        onLog(LogLevel.SUCCESS, "Pendrive NTFS format complete & verified. No 4 GB file limit.")
                    }
                }
            }
        } catch (cancel: CancellationException) {
            onProgress(FlashProgress(phase = FlashPhase.CANCELLED, detail = "Format interrupted or cancelled."))
            onLog(LogLevel.WARN, "Format interrupted or cancelled.")
            throw cancel
        } catch (e: Throwable) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            onProgress(
                FlashProgress(
                    phase = FlashPhase.FAILED,
                    errorMessage = "Something went wrong. $detail",
                    detail = "Something went wrong while formatting the USB drive."
                )
            )
            onLog(LogLevel.ERROR, "Format interrupted: $detail")
        }
    }

    /**
     * Deep-cleans a corrupted or unreadable USB drive by zeroing the first 8 MiB and last 8 MiB
     * (removing stale MBR, primary/backup GPT, and old filesystem headers).
     */
    suspend fun deepCleanDrive(
        usbDevice: UsbDevice,
        interfaceIndex: Int,
        onProgress: (FlashProgress) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ) = withContext(Dispatchers.IO) {
        try {
            onProgress(FlashProgress(phase = FlashPhase.OPEN_USB, fraction = 0.05f, detail = "Opening USB drive..."))
            UsbMassStorageTransport(usbManager, usbDevice, interfaceIndex).use { usb ->
                usb.open()
                val geometry = usb.readCapacity()
                val bs = geometry.blockSize
                val wipeBytes = minOf(8L * 1024L * 1024L, geometry.totalCapacityBytes / 2L)
                val wipeBlocks = (wipeBytes / bs).coerceAtLeast(1L)
                val chunkBlocks = (64 * 1024 / bs).coerceAtLeast(1)
                val zeroChunk = ByteArray(chunkBlocks * bs)

                onLog(LogLevel.INFO, "Deep clean: zeroing first & last ${Formatters.formatBytes(wipeBlocks * bs)} on drive...")
                val totalBlocksToWipe = wipeBlocks * 2L
                var done = 0L

                var cur = 0L
                while (cur < wipeBlocks) {
                    coroutineContext.ensureActive()
                    val count = minOf(chunkBlocks.toLong(), wipeBlocks - cur).toInt()
                    val payload = if (count == chunkBlocks) zeroChunk else ByteArray(count * bs)
                    usb.writeBlocks(cur, payload, bs)
                    cur += count
                    done += count
                    onProgress(
                        FlashProgress(
                            phase = FlashPhase.RECOVERY_WIPE,
                            fraction = 0.05f + 0.85f * (done.toFloat() / totalBlocksToWipe.toFloat()),
                            bytesProcessed = done * bs,
                            totalBytes = totalBlocksToWipe * bs,
                            detail = "Clearing start headers (LBA $cur)..."
                        )
                    )
                }

                val tailStart = (geometry.blockCount - wipeBlocks).coerceAtLeast(wipeBlocks)
                var tailCur = tailStart
                while (tailCur < geometry.blockCount) {
                    coroutineContext.ensureActive()
                    val count = minOf(chunkBlocks.toLong(), geometry.blockCount - tailCur).toInt()
                    val payload = if (count == chunkBlocks) zeroChunk else ByteArray(count * bs)
                    usb.writeBlocks(tailCur, payload, bs)
                    tailCur += count
                    done += count
                    onProgress(
                        FlashProgress(
                            phase = FlashPhase.RECOVERY_WIPE,
                            fraction = 0.05f + 0.85f * (done.toFloat() / totalBlocksToWipe.toFloat()),
                            bytesProcessed = done * bs,
                            totalBytes = totalBlocksToWipe * bs,
                            detail = "Clearing tail/backup GPT headers (LBA $tailCur)..."
                        )
                    )
                }

                usb.synchronizeCache()
                onProgress(
                    FlashProgress(
                        phase = FlashPhase.COMPLETED,
                        fraction = 1f,
                        detail = "Deep clean complete! You can now format the USB drive fresh."
                    )
                )
                onLog(LogLevel.SUCCESS, "Deep clean finished. Stale MBR/GPT/filesystem headers cleared.")
            }
        } catch (cancel: CancellationException) {
            onProgress(FlashProgress(phase = FlashPhase.CANCELLED, detail = "Deep clean cancelled."))
            throw cancel
        } catch (e: Throwable) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            onProgress(
                FlashProgress(
                    phase = FlashPhase.FAILED,
                    errorMessage = "Something went wrong. $detail",
                    detail = "Deep clean failed."
                )
            )
            onLog(LogLevel.ERROR, "Deep clean failed: $detail")
        }
    }

    /**
     * Non-destructive USB read-health check (Quick Sample reads ~128 MB spread across start/mid/end,
     * Full Scan reads every 64 KB block on the entire drive).
     */
    suspend fun checkBadBlocks(
        usbDevice: UsbDevice,
        interfaceIndex: Int,
        fullScan: Boolean,
        onProgress: (FlashProgress) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ) = withContext(Dispatchers.IO) {
        try {
            onProgress(FlashProgress(phase = FlashPhase.OPEN_USB, fraction = 0.04f, detail = "Opening USB drive for read test..."))
            UsbMassStorageTransport(usbManager, usbDevice, interfaceIndex).use { usb ->
                usb.open()
                val geometry = usb.readCapacity()
                val bs = geometry.blockSize
                val chunkBlocks = (64 * 1024 / bs).coerceAtLeast(1)

                val ranges: List<LongRange> = if (fullScan) {
                    listOf(0L until geometry.blockCount)
                } else {
                    val sampleBlocks = (4L * 1024L * 1024L / bs).coerceAtLeast(chunkBlocks.toLong())
                    val stepCount = 32
                    (0 until stepCount).map { i ->
                        val start = ((geometry.blockCount - sampleBlocks).coerceAtLeast(0L) * i) / (stepCount - 1)
                        val end = (start + sampleBlocks).coerceAtMost(geometry.blockCount)
                        start until end
                    }
                }

                val totalBlocksToRead = ranges.sumOf { (it.last - it.first + 1L).coerceAtLeast(0L) }.coerceAtLeast(1L)
                val totalBytesToRead = totalBlocksToRead * bs
                var readBlocksDone = 0L
                val badLbas = mutableListOf<Long>()
                var consecutiveCbwErrors = 0
                val startMs = System.currentTimeMillis()
                val tracker = SpeedEtaTracker(startMs)
                var lastUiMs = 0L

                onLog(
                    LogLevel.INFO,
                    "Starting ${if (fullScan) "Full" else "Quick"} read-only bad-block scan (${Formatters.formatBytes(totalBytesToRead)})..."
                )

                for (range in ranges) {
                    var lba = range.first
                    while (lba <= range.last) {
                        coroutineContext.ensureActive()
                        val count = minOf(chunkBlocks.toLong(), range.last - lba + 1L).toInt()
                        try {
                            usb.readBlocks(lba, count, bs)
                            consecutiveCbwErrors = 0
                        } catch (firstErr: IOException) {
                            val isCbw = firstErr is UsbMassStorageTransport.UsbCbwException
                            // Attempt USB BOT recovery + single retry to separate a transient OTG glitch from a real bad block.
                            val recovered = runCatching { usb.resetRecovery() }.getOrDefault(false)
                            val retrySucceeded = if (recovered) {
                                runCatching {
                                    usb.readBlocks(lba, count, bs)
                                    true
                                }.getOrDefault(false)
                            } else {
                                false
                            }

                            if (retrySucceeded) {
                                consecutiveCbwErrors = 0
                                onLog(LogLevel.INFO, "Recovered transient USB stall at LBA $lba (retry succeeded).")
                            } else if (isCbw) {
                                consecutiveCbwErrors++
                                onLog(LogLevel.WARN, "USB transport stall at LBA $lba: ${firstErr.message}")
                                if (consecutiveCbwErrors >= 2 || !recovered) {
                                    throw IOException(
                                        "USB communication stalled at LBA $lba (${firstErr.message}). " +
                                            "This is usually a loose/low-power OTG adapter or controller timeout — replug the drive and retry."
                                    )
                                }
                            } else {
                                consecutiveCbwErrors = 0
                                badLbas.add(lba)
                                onLog(LogLevel.WARN, "Unreadable block at LBA $lba: ${firstErr.message}")
                                if (!recovered) {
                                    throw IOException(
                                        "USB drive stopped responding at LBA $lba after read error (${firstErr.message}). " +
                                            "Replug the drive before retrying."
                                    )
                                }
                                if (badLbas.size >= 25) {
                                    throw IOException("Found 25+ unreadable blocks (first at LBA ${badLbas.first()}). Drive may be failing.")
                                }
                            }
                        }
                        lba += count
                        readBlocksDone += count
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 250L) {
                            lastUiMs = now
                            val bytesDone = readBlocksDone * bs
                            val stats = tracker.update(now, bytesDone, totalBytesToRead)
                            onProgress(
                                FlashProgress(
                                    phase = FlashPhase.BAD_BLOCK_CHECK,
                                    fraction = (0.05f + 0.94f * (readBlocksDone.toFloat() / totalBlocksToRead.toFloat())).coerceIn(0.05f, 0.99f),
                                    bytesProcessed = bytesDone,
                                    totalBytes = totalBytesToRead,
                                    speedBytesPerSec = stats.speedBytesPerSec,
                                    elapsedSeconds = stats.elapsedSeconds,
                                    etaSeconds = stats.etaSeconds,
                                    detail = "Reading LBA $lba (${badLbas.size} errors)"
                                )
                            )
                        }
                    }
                }

                if (badLbas.isNotEmpty()) {
                    throw IOException("Detected ${badLbas.size} unreadable block range(s), starting at LBA ${badLbas.first()}.")
                }

                val elapsed = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
                onProgress(
                    FlashProgress(
                        phase = FlashPhase.COMPLETED,
                        fraction = 1f,
                        bytesProcessed = totalBytesToRead,
                        totalBytes = totalBytesToRead,
                        elapsedSeconds = elapsed,
                        detail = "USB health check passed! 0 bad blocks (${Formatters.formatBytes(totalBytesToRead)} read)."
                    )
                )
                onLog(LogLevel.SUCCESS, "Bad-block check PASSED in ${Formatters.formatDuration(elapsed)}: 0 unreadable blocks.")
            }
        } catch (cancel: CancellationException) {
            onProgress(FlashProgress(phase = FlashPhase.CANCELLED, detail = "Bad-block check cancelled."))
            throw cancel
        } catch (e: Throwable) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            onProgress(
                FlashProgress(
                    phase = FlashPhase.FAILED,
                    errorMessage = "Something went wrong. $detail",
                    detail = "Bad-block check reported an error."
                )
            )
            onLog(LogLevel.ERROR, "Bad-block check failed: $detail")
        }
    }

    suspend fun run(
        request: FlashRequest,
        onProgress: (FlashProgress) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ) = withContext(Dispatchers.IO) {
        try {
            // Phase 1: Validate ISO
            onProgress(
                FlashProgress(
                    phase = FlashPhase.VALIDATE_ISO,
                    fraction = 0.05f,
                    totalBytes = request.isoInfo.sizeBytes,
                    detail = request.isoInfo.displayName
                )
            )
            onLog(LogLevel.INFO, "Validating image: ${request.isoInfo.displayName} (${Formatters.formatBytes(request.isoInfo.sizeBytes)})")
            if (!request.isoInfo.isValidImage) {
                throw IOException("Selected file does not contain valid ISO9660/UDF headers or recognized raw disk image.")
            }
            coroutineContext.ensureActive()

            // Phase 2: Open USB Mass Storage device via BOT/SCSI
            onProgress(
                FlashProgress(
                    phase = FlashPhase.OPEN_USB,
                    fraction = 0.12f,
                    totalBytes = request.isoInfo.sizeBytes,
                    detail = "Connecting over USB OTG..."
                )
            )
            val transport = UsbMassStorageTransport(
                usbManager = usbManager,
                device = request.usbDevice,
                interfaceIndex = request.interfaceIndex
            )
            transport.use { usb ->
                usb.open()
                val ready = usb.testUnitReady()
                onLog(LogLevel.INFO, "SCSI TEST UNIT READY -> $ready")

                val geometry = usb.readCapacity()
                onLog(
                    LogLevel.INFO,
                    "USB geometry: ${geometry.blockCount} blocks × ${geometry.blockSize} B = ${Formatters.formatBytes(geometry.totalCapacityBytes)}"
                )
                if (geometry.totalCapacityBytes < request.isoInfo.sizeBytes) {
                    throw IOException(
                        "USB drive (${Formatters.formatBytes(geometry.totalCapacityBytes)}) is smaller than ISO (${Formatters.formatBytes(request.isoInfo.sizeBytes)})."
                    )
                }

                when (request.bootMode) {
                    BootMode.RAW_HYBRID_WRITE -> {
                        writeRawImage(request, usb, geometry.blockSize, onProgress, onLog)
                    }
                    BootMode.WINDOWS_UEFI_NTFS -> {
                        prepareWindowsNtfsPipeline(request, usb, geometry, onProgress, onLog)
                    }
                    BootMode.WINDOWS_UEFI_FAT32 -> {
                        prepareWindowsUefiPipeline(request, usb, geometry, onProgress, onLog)
                    }
                }
            }

            // Completed
            onProgress(
                FlashProgress(
                    phase = FlashPhase.COMPLETED,
                    fraction = 1f,
                    bytesProcessed = request.isoInfo.sizeBytes,
                    totalBytes = request.isoInfo.sizeBytes,
                    detail = "Ready to safely eject and boot on your PC."
                )
            )
            onLog(LogLevel.SUCCESS, "Pipeline completed successfully.")
        } catch (cancel: CancellationException) {
            onProgress(
                FlashProgress(
                    phase = FlashPhase.CANCELLED,
                    detail = "Process interrupted or cancelled."
                )
            )
            onLog(LogLevel.WARN, "Process interrupted or cancelled.")
            throw cancel
        } catch (e: Throwable) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            onProgress(
                FlashProgress(
                    phase = FlashPhase.FAILED,
                    errorMessage = "Something went wrong. $detail",
                    detail = "Something went wrong while preparing the USB drive."
                )
            )
            onLog(LogLevel.ERROR, "Process interrupted: $detail")
        }
    }

    private suspend fun writeRawImage(
        request: FlashRequest,
        usb: UsbMassStorageTransport,
        blockSize: Int,
        onProgress: (FlashProgress) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ) {
        val capacityBytes = usb.readCapacity().totalCapacityBytes
        val format = request.isoInfo.compressionFormat
        if (format != null) {
            onLog(LogLevel.INFO, "Detected $format compressed image — decompressing directly to USB...")
        } else {
            onLog(LogLevel.INFO, "Starting raw block-level write (dd mode, 64 KB aligned + SHA-256 verify)...")
        }

        val chunkSize = ((64 * 1024) / blockSize).coerceAtLeast(1) * blockSize
        val buffer = ByteArray(chunkSize)
        val writeDigest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var currentLba = 0L
        val startMs = System.currentTimeMillis()
        var lastUiUpdateMs = 0L
        val speedTracker = SpeedEtaTracker(startMs)
        var progressTotal = request.isoInfo.sizeBytes.coerceAtLeast(1L)

        context.contentResolver.openInputStream(request.isoInfo.uri)?.use { rawIn ->
            val opened = CompressedImageReader.openDecompressed(rawIn, format)
            if (opened.innerEntryName != null) {
                onLog(LogLevel.INFO, "Extracting ZIP image entry: ${opened.innerEntryName}")
            }
            if (opened.knownUncompressedSize > 0L) {
                progressTotal = opened.knownUncompressedSize
            }
            opened.inputStream.use { input ->
                while (true) {
                    coroutineContext.ensureActive()
                    // Fill full 64 KB block so compressed streams never misalign sectors mid-write
                    var filled = 0
                    while (filled < chunkSize) {
                        val n = input.read(buffer, filled, chunkSize - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (filled <= 0) break

                    if (written + filled.toLong() > capacityBytes) {
                        throw IOException(
                            "Decompressed image exceeds USB drive capacity (${Formatters.formatBytes(capacityBytes)})."
                        )
                    }

                    writeDigest.update(buffer, 0, filled)
                    val alignedLength = ((filled + blockSize - 1) / blockSize) * blockSize
                    val payload = if (alignedLength == buffer.size && filled == alignedLength) {
                        buffer
                    } else {
                        buffer.copyOf(alignedLength).also {
                            if (filled < alignedLength) it.fill(0, filled, alignedLength)
                        }
                    }

                    usb.writeBlocks(currentLba, payload, blockSize)
                    currentLba += (alignedLength / blockSize)
                    written += filled.toLong()

                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdateMs >= 250L) {
                        lastUiUpdateMs = now
                        val denom = maxOf(progressTotal, written)
                        val stats = speedTracker.update(now, written, denom)
                        onProgress(
                            FlashProgress(
                                phase = FlashPhase.EXTRACT_ISO,
                                fraction = if (format != null && opened.knownUncompressedSize <= 0L) {
                                    0.45f
                                } else {
                                    (0.12f + 0.62f * (written.toFloat() / denom.toFloat())).coerceIn(0.12f, 0.74f)
                                },
                                bytesProcessed = written,
                                totalBytes = denom,
                                speedBytesPerSec = stats.speedBytesPerSec,
                                elapsedSeconds = stats.elapsedSeconds,
                                etaSeconds = if (format != null && opened.knownUncompressedSize <= 0L) null else stats.etaSeconds,
                                detail = "Writing LBA $currentLba..."
                            )
                        )
                    }
                }
            }
        } ?: throw IOException("Unable to open selected image file.")

        if (written <= 0L) {
            throw IOException("Selected image produced 0 bytes.")
        }

        val expectedHash = writeDigest.digest().joinToString("") { "%02x".format(it) }
        onProgress(
            FlashProgress(
                phase = FlashPhase.VERIFY_FLUSH,
                fraction = 0.76f,
                bytesProcessed = written,
                totalBytes = written,
                elapsedSeconds = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L),
                detail = "Flushing USB write buffers..."
            )
        )
        val synced = usb.synchronizeCache()
        onLog(LogLevel.INFO, "SCSI SYNCHRONIZE CACHE(10) -> $synced")

        // Read-back SHA-256 verification over exact written bytes
        onLog(LogLevel.INFO, "Verifying raw write (${Formatters.formatBytes(written)}) via read-back SHA-256...")
        val readDigest = MessageDigest.getInstance("SHA-256")
        val verifyStartMs = System.currentTimeMillis()
        val verifyTracker = SpeedEtaTracker(verifyStartMs)
        var verified = 0L
        var vLba = 0L
        var lastVerifyUi = 0L
        val maxReadBlocks = (chunkSize / blockSize).coerceAtLeast(1)

        while (verified < written) {
            coroutineContext.ensureActive()
            val remainingBytes = written - verified
            val needBlocks = minOf(maxReadBlocks.toLong(), (remainingBytes + blockSize - 1L) / blockSize).toInt()
            val data = usb.readBlocks(vLba, needBlocks, blockSize)
            val take = minOf(data.size.toLong(), remainingBytes).toInt()
            readDigest.update(data, 0, take)
            verified += take.toLong()
            vLba += needBlocks.toLong()

            val now = System.currentTimeMillis()
            if (now - lastVerifyUi >= 250L) {
                lastVerifyUi = now
                val stats = verifyTracker.update(now, verified, written)
                onProgress(
                    FlashProgress(
                        phase = FlashPhase.VERIFY_FLUSH,
                        fraction = (0.76f + 0.23f * (verified.toFloat() / written.toFloat())).coerceIn(0.76f, 0.99f),
                        bytesProcessed = verified,
                        totalBytes = written,
                        speedBytesPerSec = stats.speedBytesPerSec,
                        elapsedSeconds = ((now - startMs) / 1000L).coerceAtLeast(0L),
                        etaSeconds = stats.etaSeconds,
                        detail = "Verifying SHA-256 read-back..."
                    )
                )
            }
        }

        val actualHash = readDigest.digest().joinToString("") { "%02x".format(it) }
        if (actualHash != expectedHash) {
            throw IOException(
                "Raw write verification FAILED — USB read-back SHA-256 mismatch! " +
                    "Expected ${expectedHash.take(12)}…, got ${actualHash.take(12)}…."
            )
        }
        val totalSecs = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
        onLog(
            LogLevel.SUCCESS,
            "Verified raw image write in ${Formatters.formatDuration(totalSecs)}! " +
                "SHA-256 matched (${actualHash.take(12)}…${actualHash.takeLast(8)}) across ${Formatters.formatBytes(written)}."
        )
    }

    /**
     * Rufus Universal mode: dual-partition NTFS + Microsoft-signed UEFI:NTFS bootloader.
     * Supports ANY Windows ISO (official or custom AIO) with >4 GB install.esd or install.wim
     * copied straight through with zero splitting and full read-back verification.
     */
    private suspend fun prepareWindowsNtfsPipeline(
        request: FlashRequest,
        usb: UsbMassStorageTransport,
        geometry: BlockDeviceGeometry,
        onProgress: (FlashProgress) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ) {
        val pipelineStartMs = System.currentTimeMillis()
        NtfsNative.requireAvailable()

        val uefiNtfsImage = UefiNtfsImage.load(context)
        val legacyBiosAssets = if (request.formatConfig.partitionScheme == PartitionScheme.MBR) {
            LegacyBiosBootCode.load(context).also {
                onLog(LogLevel.INFO, "Loaded Legacy BIOS MBR + NTFS bootmgr bootstrap assets.")
            }
        } else {
            null
        }
        onLog(LogLevel.INFO, "Loaded Microsoft-signed UEFI:NTFS image (${Formatters.formatBytes(uefiNtfsImage.size.toLong())}).")

        val pfd = context.contentResolver.openFileDescriptor(request.isoInfo.uri, "r")
            ?: throw IOException("Unable to open ISO file descriptor for extraction.")
        val inputStream = FileInputStream(pfd.fileDescriptor)
        val expectedVerifyFiles = linkedMapOf<String, Long>()
        var totalWrittenBytes = 0L

        // Open ISO first to verify it is readable before wiping the USB drive
        FileChannelSource(inputStream.channel, closeableOwner = pfd).use { isoSource ->
            val reader = IsoExtractor.open(isoSource)
            onLog(LogLevel.INFO, "Opened ISO with ${reader.filesystemType} reader.")

            val entries = reader.listAllEntries()
            val directories = entries.filter { it.isDirectory }
            val files = entries.filter { !it.isDirectory }
            val totalCopyBytes = files.sumOf { it.sizeBytes }.coerceAtLeast(1L)

            if (geometry.totalCapacityBytes < totalCopyBytes + (64L * 1024L * 1024L)) {
                throw IOException(
                    "USB drive (${Formatters.formatBytes(geometry.totalCapacityBytes)}) needs more space for extracted files (${Formatters.formatBytes(totalCopyBytes)}) + NTFS metadata & UEFI:NTFS."
                )
            }

            onLog(
                LogLevel.INFO,
                "Found ${directories.size} folders and ${files.size} files (${Formatters.formatBytes(totalCopyBytes)} total). Creating Universal NTFS + UEFI:NTFS drive..."
            )
            coroutineContext.ensureActive()

            // 1. Write dual-partition GPT/MBR + UEFI:NTFS helper + real mkntfs NTFS 3.1 (+ Legacy BIOS MBR/PBR on MBR)
            val dual = UsbFormatter.formatNtfsWithUefiNtfs(
                usb = usb,
                geometry = geometry,
                config = request.formatConfig,
                uefiNtfsImage = uefiNtfsImage,
                legacyBiosAssets = legacyBiosAssets,
                onStage = { frac, detail ->
                    val phase = when {
                        frac < 0.30f -> FlashPhase.PARTITION_GPT
                        frac < 0.55f -> FlashPhase.WRITE_UEFI_NTFS
                        else -> FlashPhase.FORMAT_NTFS
                    }
                    onProgress(
                        FlashProgress(
                            phase = phase,
                            fraction = 0.12f + (frac * 0.12f),
                            totalBytes = totalCopyBytes,
                            elapsedSeconds = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(0L),
                            detail = detail
                        )
                    )
                    onLog(LogLevel.INFO, detail)
                },
                onLog = onLog
            )
            coroutineContext.ensureActive()

            // 2. Mount NTFS read-write via libntfs-3g and stream all ISO files untouched (no 4 GB limit!)
            val copyStartMs = System.currentTimeMillis()
            var copiedBytes = 0L
            var lastUiUpdateMs = 0L
            val speedTracker = SpeedEtaTracker(copyStartMs)

            fun reportCopyProgress(phase: FlashPhase, detail: String, addedBytes: Long, force: Boolean = false) {
                copiedBytes += addedBytes
                val now = System.currentTimeMillis()
                if (force || now - lastUiUpdateMs >= 250L) {
                    lastUiUpdateMs = now
                    val stats = speedTracker.update(now, copiedBytes, totalCopyBytes)
                    val totalElapsed = ((now - pipelineStartMs) / 1000L).coerceAtLeast(0L)
                    onProgress(
                        FlashProgress(
                            phase = phase,
                            fraction = (0.24f + 0.68f * (copiedBytes.toFloat() / totalCopyBytes.toFloat()))
                                .coerceIn(0.24f, 0.92f),
                            bytesProcessed = copiedBytes,
                            totalBytes = totalCopyBytes,
                            speedBytesPerSec = stats.speedBytesPerSec,
                            elapsedSeconds = totalElapsed,
                            etaSeconds = stats.etaSeconds,
                            detail = detail
                        )
                    )
                }
            }

            NtfsNative.openVolume(
                disk = usb,
                partitionStartLba = dual.mainPartition.firstLba,
                sectorCount = dual.mainPartition.sectorCount,
                blockSize = geometry.blockSize,
                readOnly = false,
                onLog = onLog
            ).use { ntfs ->
                // Create directory tree
                for (dir in directories) {
                    coroutineContext.ensureActive()
                    val cleanPath = dir.path.trim('/')
                    if (cleanPath.isNotEmpty()) {
                        ntfs.mkdir(cleanPath)
                    }
                }

                // Copy every file straight through (including >4 GB install.esd / install.wim!)
                for (file in files) {
                    coroutineContext.ensureActive()
                    val cleanPath = file.path.trim('/')
                    if (file.sizeBytes > IsoInspector.FAT32_MAX_FILE_BYTES) {
                        onLog(
                            LogLevel.INFO,
                            "Copying >4 GB file untouched to NTFS: $cleanPath (${Formatters.formatBytes(file.sizeBytes)})..."
                        )
                        reportCopyProgress(
                            phase = FlashPhase.EXTRACT_ISO,
                            detail = "Copying >4 GB $cleanPath...",
                            addedBytes = 0L,
                            force = true
                        )
                    }

                    ntfs.writeFileStream(cleanPath, file.sizeBytes) { writeChunk ->
                        reader.streamFile(file, chunkSize = 256 * 1024) { buf, off, len ->
                            writeChunk(buf, off, len)
                            reportCopyProgress(
                                phase = FlashPhase.EXTRACT_ISO,
                                detail = "Copying $cleanPath",
                                addedBytes = len.toLong()
                            )
                        }
                    }

                    if (isCriticalBootFile(cleanPath.lowercase()) || file.sizeBytes > IsoInspector.FAT32_MAX_FILE_BYTES) {
                        expectedVerifyFiles[cleanPath] = file.sizeBytes
                    }
                }

                // Write autounattend.xml only if user enabled optional tweaks
                if (request.bypassOptions.anyEnabled) {
                    val xml = AutoUnattendGenerator.generate(request.bypassOptions)
                    val xmlBytes = xml.toByteArray(Charsets.UTF_8)
                    ntfs.writeFile("autounattend.xml", xmlBytes)
                    expectedVerifyFiles["autounattend.xml"] = xmlBytes.size.toLong()
                    onProgress(
                        FlashProgress(
                            phase = FlashPhase.WRITE_AUTOUNATTEND,
                            fraction = 0.94f,
                            bytesProcessed = copiedBytes,
                            totalBytes = totalCopyBytes,
                            elapsedSeconds = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(0L),
                            etaSeconds = 5L,
                            detail = "Wrote autounattend.xml (${xmlBytes.size} bytes)"
                        )
                    )
                    onLog(LogLevel.SUCCESS, "Wrote autounattend.xml (${xmlBytes.size} bytes) to NTFS USB root.")
                }

                totalWrittenBytes = copiedBytes
                onProgress(
                    FlashProgress(
                        phase = FlashPhase.VERIFY_FLUSH,
                        fraction = 0.96f,
                        bytesProcessed = copiedBytes,
                        totalBytes = totalCopyBytes,
                        elapsedSeconds = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(0L),
                        etaSeconds = 3L,
                        detail = "Flushing NTFS journal & metadata buffers..."
                    )
                )
            } // ntfs.close() flushes & cleanly unmounts

            // 3. Hardware cache flush & strict read-back verification
            onProgress(
                FlashProgress(
                    phase = FlashPhase.VERIFY_FLUSH,
                    fraction = 0.98f,
                    bytesProcessed = totalWrittenBytes,
                    totalBytes = totalWrittenBytes.coerceAtLeast(1L),
                    elapsedSeconds = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(0L),
                    etaSeconds = 1L,
                    detail = "Verifying NTFS volume, UEFI:NTFS bootloader & boot files..."
                )
            )
            val synced = usb.synchronizeCache()
            onLog(LogLevel.INFO, "SCSI SYNCHRONIZE CACHE(10) -> $synced")

            val minUsedBytes = (totalWrittenBytes * 85L) / 100L
            val report = NtfsVerifier.verify(
                disk = usb,
                partitionScheme = request.formatConfig.partitionScheme,
                mainPartition = dual.mainPartition,
                uefiNtfsPartition = dual.uefiNtfsPartition,
                uefiNtfsImage = uefiNtfsImage,
                blockSize = geometry.blockSize,
                expectedBootFiles = expectedVerifyFiles,
                minExpectedUsedBytes = minUsedBytes
            )
            if (!report.isBootReady) {
                throw IOException(
                    "NTFS + UEFI:NTFS verification failed — USB may not boot: ${report.issues.joinToString(" | ")}"
                )
            }

            val totalSecs = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(1L)
            onLog(
                LogLevel.SUCCESS,
                "Verified Universal (NTFS + UEFI:NTFS) USB in ${Formatters.formatDuration(totalSecs)}! " +
                    "Space used: ${Formatters.formatBytes(report.usedBytes)} • " +
                    "Checked ${report.checkedFiles.size} key files • UEFI:NTFS bootloader valid."
            )
        }
    }

    private suspend fun prepareWindowsUefiPipeline(
        request: FlashRequest,
        usb: UsbMassStorageTransport,
        geometry: BlockDeviceGeometry,
        onProgress: (FlashProgress) -> Unit,
        onLog: (LogLevel, String) -> Unit
    ) {
        val pipelineStartMs = System.currentTimeMillis()

        // Preflight scan BEFORE wiping the USB drive so oversized non-WIM files (e.g. install.esd > 4 GB)
        // fail instantly with an actionable recommendation instead of wasting minutes after format.
        val preflightPfd = context.contentResolver.openFileDescriptor(request.isoInfo.uri, "r")
            ?: throw IOException("Unable to open ISO file descriptor for preflight scan.")
        val preflightStream = FileInputStream(preflightPfd.fileDescriptor)
        FileChannelSource(preflightStream.channel, closeableOwner = preflightPfd).use { src ->
            val reader = IsoExtractor.open(src)
            val preflight = IsoInspector.analyzeEntries(reader.listAllEntries(), request.isoInfo.exceedsFat32Limit)
            if (preflight.oversizedNonWimFiles.isNotEmpty()) {
                throw IOException(
                    "FAT32 cannot store >4 GB non-WIM file(s): ${preflight.oversizedNonWimFiles.joinToString(", ")}. " +
                        "Solid .esd images cannot be split into .swm parts. Please switch to 'Universal (NTFS + UEFI:NTFS)' mode (your USB was NOT erased)."
                )
            }
        }

        // 1. Real GPT/MBR + FAT32 format over USB OTG
        val partition = UsbFormatter.format(
            usb = usb,
            geometry = geometry,
            config = request.formatConfig
        ) { frac, detail ->
            val phase = if (frac < 0.45f) FlashPhase.PARTITION_GPT else FlashPhase.FORMAT_FAT32
            onProgress(
                FlashProgress(
                    phase = phase,
                    fraction = 0.10f + (frac * 0.12f),
                    totalBytes = request.isoInfo.sizeBytes,
                    elapsedSeconds = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(0L),
                    detail = detail
                )
            )
            onLog(LogLevel.INFO, detail)
        }
        coroutineContext.ensureActive()

        // 2. Open FAT32 writer on the freshly formatted partition (batched 512 KB writes)
        val safeLabel = Fat32Formatter.sanitizeVolumeLabel(request.formatConfig.volumeLabel)
        val fatLayout = Fat32Formatter.buildVolume(
            partitionSectorCount = partition.sectorCount,
            volumeLabel = safeLabel,
            blockSize = geometry.blockSize,
            hiddenSectors = partition.firstLba
        )

        val pfd = context.contentResolver.openFileDescriptor(request.isoInfo.uri, "r")
            ?: throw IOException("Unable to open ISO file descriptor for extraction.")
        val inputStream = FileInputStream(pfd.fileDescriptor)
        val skippedOversized = mutableListOf<String>()
        val expectedVerifyFiles = linkedMapOf<String, Long>()
        val expectedSwmParts = mutableListOf<String>()
        var totalWrittenBytes = 0L

        FileChannelSource(inputStream.channel, closeableOwner = pfd).use { isoSource ->
            val reader = IsoExtractor.open(isoSource)
            onLog(LogLevel.INFO, "Opened ISO with ${reader.filesystemType} reader.")

            val entries = reader.listAllEntries()
            val directories = entries.filter { it.isDirectory }
            val files = entries.filter { !it.isDirectory }
            val totalCopyBytes = files.sumOf { it.sizeBytes }.coerceAtLeast(1L)

            onLog(
                LogLevel.INFO,
                "Found ${directories.size} folders and ${files.size} files (${Formatters.formatBytes(totalCopyBytes)} total). Writing in 512 KB batches..."
            )

            Fat32Writer(usb, partition.firstLba, fatLayout).use { fat32 ->
                // Create directory tree
                for (dir in directories) {
                    coroutineContext.ensureActive()
                    val segments = dir.path.split('/').filter { it.isNotBlank() }
                    fat32.ensureDirectory(segments)
                }

                // Stream files directly from ISO to FAT32 USB (splitting >4 GB .wim into .swm parts)
                var copiedBytes = 0L
                val copyStartMs = System.currentTimeMillis()
                var lastUiUpdateMs = 0L
                val speedTracker = SpeedEtaTracker(copyStartMs)

                fun reportCopyProgress(phase: FlashPhase, detail: String, addedBytes: Long, force: Boolean = false) {
                    copiedBytes += addedBytes
                    val now = System.currentTimeMillis()
                    if (force || now - lastUiUpdateMs >= 250L) {
                        lastUiUpdateMs = now
                        val stats = speedTracker.update(now, copiedBytes, totalCopyBytes)
                        val totalElapsed = ((now - pipelineStartMs) / 1000L).coerceAtLeast(0L)
                        onProgress(
                            FlashProgress(
                                phase = phase,
                                fraction = (0.22f + 0.70f * (copiedBytes.toFloat() / totalCopyBytes.toFloat()))
                                    .coerceIn(0.22f, 0.92f),
                                bytesProcessed = copiedBytes,
                                totalBytes = totalCopyBytes,
                                speedBytesPerSec = stats.speedBytesPerSec,
                                elapsedSeconds = totalElapsed,
                                etaSeconds = stats.etaSeconds,
                                detail = detail
                            )
                        )
                    }
                }

                for (file in files) {
                    coroutineContext.ensureActive()
                    val segments = file.path.split('/').filter { it.isNotBlank() }
                    val fileName = segments.last()
                    val parentSegments = segments.dropLast(1)
                    val dirCluster = fat32.ensureDirectory(parentSegments)
                    val normalizedPath = file.path.lowercase()

                    if (file.sizeBytes > IsoInspector.FAT32_MAX_FILE_BYTES) {
                        if (fileName.endsWith(".wim", ignoreCase = true)) {
                            onLog(
                                LogLevel.INFO,
                                "Splitting >4 GB image ${file.path} (${Formatters.formatBytes(file.sizeBytes)}) into FAT32-compatible .swm parts..."
                            )
                            reportCopyProgress(
                                phase = FlashPhase.SPLIT_WIM,
                                detail = "Splitting ${file.path} into .swm parts...",
                                addedBytes = 0L,
                                force = true
                            )
                            reader.openFileSource(file).use { wimSource ->
                                if (!WimSplitter.isValidWim(wimSource)) {
                                    skippedOversized.add(file.path)
                                    onLog(LogLevel.WARN, "Oversized file ${file.path} is not a valid MSWIM image; skipped.")
                                } else {
                                    val parentPrefix = if (parentSegments.isEmpty()) "" else parentSegments.joinToString("/") + "/"
                                    val summary = WimSplitter.split(
                                        source = wimSource,
                                        baseFileName = fileName,
                                        maxPartBytes = WimSplitter.DEFAULT_MAX_PART_BYTES,
                                        chunkSize = 256 * 1024,
                                        onBytes = { added ->
                                            reportCopyProgress(
                                                phase = FlashPhase.SPLIT_WIM,
                                                detail = "Writing split ${file.path}...",
                                                addedBytes = added
                                            )
                                        }
                                    ) { partName, expectedSize, producer ->
                                        onLog(
                                            LogLevel.INFO,
                                            "Writing split part $partName (${Formatters.formatBytes(expectedSize)})..."
                                        )
                                        fat32.writeFileStream(dirCluster, partName, expectedSize, producer)
                                        val relPartPath = "$parentPrefix$partName"
                                        expectedVerifyFiles[relPartPath] = expectedSize
                                        if (fileName.equals("install.wim", ignoreCase = true)) {
                                            expectedSwmParts.add(relPartPath)
                                        }
                                    }
                                    onLog(
                                        LogLevel.SUCCESS,
                                        "Split ${file.path} into ${summary.totalParts} parts: ${summary.partNames.joinToString(", ")}"
                                    )
                                }
                            }
                            continue
                        } else {
                            skippedOversized.add(file.path)
                            onLog(
                                LogLevel.WARN,
                                "Skipped oversized non-WIM file (>4 GB FAT32 limit): ${file.path} (${Formatters.formatBytes(file.sizeBytes)})."
                            )
                            continue
                        }
                    }

                    fat32.writeFileStream(dirCluster, fileName, file.sizeBytes) { writeChunk ->
                        reader.streamFile(file, chunkSize = 256 * 1024) { buf, off, len ->
                            writeChunk(buf, off, len)
                            reportCopyProgress(
                                phase = FlashPhase.EXTRACT_ISO,
                                detail = "Copying ${file.path}",
                                addedBytes = len.toLong()
                            )
                        }
                    }

                    if (isCriticalBootFile(normalizedPath)) {
                        expectedVerifyFiles[file.path] = file.sizeBytes
                    }
                }

                // Write autounattend.xml only if user enabled optional tweaks
                if (request.bypassOptions.anyEnabled) {
                    val xml = AutoUnattendGenerator.generate(request.bypassOptions)
                    val xmlBytes = xml.toByteArray(Charsets.UTF_8)
                    fat32.writeFile("autounattend.xml", xmlBytes)
                    expectedVerifyFiles["autounattend.xml"] = xmlBytes.size.toLong()
                    onProgress(
                        FlashProgress(
                            phase = FlashPhase.WRITE_AUTOUNATTEND,
                            fraction = 0.94f,
                            bytesProcessed = copiedBytes,
                            totalBytes = totalCopyBytes,
                            elapsedSeconds = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(0L),
                            etaSeconds = 5L,
                            detail = "Wrote autounattend.xml (${xmlBytes.size} bytes)"
                        )
                    )
                    onLog(LogLevel.SUCCESS, "Wrote autounattend.xml (${xmlBytes.size} bytes) to USB root.")
                }

                totalWrittenBytes = copiedBytes
                onProgress(
                    FlashProgress(
                        phase = FlashPhase.VERIFY_FLUSH,
                        fraction = 0.96f,
                        bytesProcessed = copiedBytes,
                        totalBytes = totalCopyBytes,
                        elapsedSeconds = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(0L),
                        etaSeconds = 3L,
                        detail = "Flushing FAT32 allocation tables & FSInfo..."
                    )
                )
                fat32.flush()
            }
        }

        // 3. Hardware cache flush & strict read-back bootability verification
        onProgress(
            FlashProgress(
                phase = FlashPhase.VERIFY_FLUSH,
                fraction = 0.98f,
                bytesProcessed = totalWrittenBytes,
                totalBytes = totalWrittenBytes.coerceAtLeast(1L),
                elapsedSeconds = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(0L),
                etaSeconds = 1L,
                detail = "Verifying partition, FAT32 tree, boot files & SWM headers..."
            )
        )
        val synced = usb.synchronizeCache()
        onLog(LogLevel.INFO, "SCSI SYNCHRONIZE CACHE(10) -> $synced")

        if (skippedOversized.isNotEmpty()) {
            throw IOException(
                "Incomplete bootable USB: skipped oversized non-WIM file(s) ${skippedOversized.joinToString(", ")}."
            )
        }

        // Require at least 85% of written bytes reflected in FAT32 FSInfo (catches truncation / lost chains)
        val minUsedBytes = (totalWrittenBytes * 85L) / 100L
        val report = Fat32Verifier.verify(
            disk = usb,
            partitionScheme = request.formatConfig.partitionScheme,
            partitionStartLba = partition.firstLba,
            layout = fatLayout,
            expectedBootFiles = expectedVerifyFiles,
            expectedSwmParts = expectedSwmParts,
            minExpectedUsedBytes = minUsedBytes
        )
        if (!report.isBootReady) {
            throw IOException(
                "Boot verification failed — USB may not boot: ${report.issues.joinToString(" | ")}"
            )
        }

        val totalSecs = ((System.currentTimeMillis() - pipelineStartMs) / 1000L).coerceAtLeast(1L)
        onLog(
            LogLevel.SUCCESS,
            "Verified bootable USB in ${Formatters.formatDuration(totalSecs)}! " +
                "Space used: ${Formatters.formatBytes(report.fsInfoUsedBytes)} • " +
                "Checked ${report.checkedFiles.size} boot files" +
                (if (report.swmPartsVerified > 0) " • ${report.swmPartsVerified} SWM parts valid" else "") +
                "."
        )
    }

    private fun isCriticalBootFile(lowerPath: String): Boolean =
        lowerPath == "efi/boot/bootx64.efi" ||
            lowerPath == "efi/boot/bootaa64.efi" ||
            lowerPath == "bootmgr" ||
            lowerPath == "bootmgr.efi" ||
            lowerPath == "setup.exe" ||
            lowerPath == "sources/boot.wim" ||
            lowerPath == "sources/install.wim" ||
            lowerPath == "sources/install.esd"
}

internal data class TransferStats(
    val speedBytesPerSec: Long,
    val elapsedSeconds: Long,
    val etaSeconds: Long?
)

/**
 * Computes a smoothed EWMA transfer speed and remaining time estimate (ETA)
 * so the countdown stays steady across small and large files.
 */
internal class SpeedEtaTracker(private val startMs: Long) {
    private var lastMs: Long = startMs
    private var lastBytes: Long = 0L
    private var smoothedSpeed: Double = 0.0

    fun update(nowMs: Long, bytesDone: Long, totalBytes: Long): TransferStats {
        val elapsedMs = (nowMs - startMs).coerceAtLeast(1L)
        val deltaMs = (nowMs - lastMs).coerceAtLeast(1L)
        val deltaBytes = (bytesDone - lastBytes).coerceAtLeast(0L)

        val avgSpeed = (bytesDone.toDouble() * 1000.0) / elapsedMs.toDouble()
        if (deltaMs >= 200L && deltaBytes > 0L) {
            val instantSpeed = (deltaBytes.toDouble() * 1000.0) / deltaMs.toDouble()
            smoothedSpeed = if (smoothedSpeed <= 0.0) {
                instantSpeed
            } else {
                0.3 * instantSpeed + 0.7 * smoothedSpeed
            }
            lastMs = nowMs
            lastBytes = bytesDone
        }

        val effectiveSpeed = if (smoothedSpeed > 0.0) smoothedSpeed else avgSpeed
        val remaining = (totalBytes - bytesDone).coerceAtLeast(0L)
        val eta = if (effectiveSpeed > 1024.0 && elapsedMs >= 1000L && bytesDone > 0L) {
            (remaining.toDouble() / effectiveSpeed).toLong().coerceAtLeast(0L)
        } else {
            null
        }

        return TransferStats(
            speedBytesPerSec = effectiveSpeed.toLong(),
            elapsedSeconds = elapsedMs / 1000L,
            etaSeconds = eta
        )
    }
}
