package com.winboot.usb.fs

import com.winboot.usb.model.FormatConfig
import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.usb.BlockDeviceGeometry
import com.winboot.usb.usb.UsbMassStorageTransport
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * Formats a connected USB flash drive over USB OTG using GPT or MBR + FAT32 (quick format).
 */
object UsbFormatter {

    suspend fun format(
        usb: UsbMassStorageTransport,
        geometry: BlockDeviceGeometry,
        config: FormatConfig,
        onStage: (progressFraction: Float, detail: String) -> Unit
    ): GptWriter.GptPartition {
        val blockSize = geometry.blockSize
        val totalBlocks = geometry.blockCount
        val safeLabel = Fat32Formatter.sanitizeVolumeLabel(config.volumeLabel)

        onStage(0.15f, "Writing ${config.partitionScheme.title} partition table...")
        val partition = when (config.partitionScheme) {
            PartitionScheme.GPT -> {
                val gpt = GptWriter.buildSinglePartitionGpt(
                    totalBlocks = totalBlocks,
                    blockSize = blockSize,
                    partitionName = safeLabel
                )
                usb.writeBlocks(0L, gpt.protectiveMbr, blockSize)
                usb.writeBlocks(1L, gpt.primaryHeader, blockSize)
                usb.writeBlocks(gpt.primaryEntriesLba, gpt.primaryEntries, blockSize)
                usb.writeBlocks(gpt.backupEntriesLba, gpt.backupEntries, blockSize)
                usb.writeBlocks(gpt.backupHeaderLba, gpt.backupHeader, blockSize)
                gpt.partition
            }
            PartitionScheme.MBR -> {
                val (mbr, part) = GptWriter.buildSinglePartitionMbr(
                    totalBlocks = totalBlocks,
                    blockSize = blockSize
                )
                usb.writeBlocks(0L, mbr, blockSize)
                part
            }
        }
        coroutineContext.ensureActive()

        onStage(0.45f, "Building FAT32 filesystem (label: $safeLabel)...")
        val fat = Fat32Formatter.buildVolume(
            partitionSectorCount = partition.sectorCount,
            volumeLabel = safeLabel,
            blockSize = blockSize,
            hiddenSectors = partition.firstLba
        )

        val partStart = partition.firstLba
        val zeroSector = ByteArray(blockSize)

        // Write Boot Sector, FSInfo, and Backup Boot Sector / FSInfo
        usb.writeBlocks(partStart, fat.bootSector, blockSize)
        usb.writeBlocks(partStart + Fat32Formatter.FS_INFO_SECTOR, fat.fsInfoSector, blockSize)
        usb.writeBlocks(partStart + Fat32Formatter.BACKUP_BOOT_SECTOR, fat.bootSector, blockSize)
        usb.writeBlocks(partStart + Fat32Formatter.BACKUP_BOOT_SECTOR + 1, fat.fsInfoSector, blockSize)
        coroutineContext.ensureActive()

        // Zero ALL sectors of FAT1 and FAT2 so no stale entries remain
        onStage(0.65f, "Clearing FAT32 allocation tables...")
        val fat1Start = partStart + Fat32Formatter.RESERVED_SECTORS
        val fat2Start = fat1Start + fat.fatSizeSectors.toLong()
        val chunkSectors = 128 // 64 KB per USB write (proven safe across Android OTG)
        val zeroChunk = ByteArray(chunkSectors * blockSize)
        var offset = 0
        while (offset < fat.fatSizeSectors) {
            coroutineContext.ensureActive()
            val count = minOf(chunkSectors, fat.fatSizeSectors - offset)
            val payload = if (count == chunkSectors) zeroChunk else ByteArray(count * blockSize)
            usb.writeBlocks(fat1Start + offset, payload, blockSize)
            usb.writeBlocks(fat2Start + offset, payload, blockSize)
            offset += count
        }
        onStage(0.80f, "Initializing FAT32 root chain...")
        usb.writeBlocks(fat1Start, fat.initialFatBlock, blockSize)
        usb.writeBlocks(fat2Start, fat.initialFatBlock, blockSize)
        coroutineContext.ensureActive()

        // Clear reserved sectors 2..5 and write root directory cluster with volume label entry
        for (sec in 2L..5L) {
            usb.writeBlocks(partStart + sec, zeroSector, blockSize)
        }
        onStage(0.90f, "Writing FAT32 root directory...")
        val rootDirLba = partStart + fat.dataStartSector
        usb.writeBlocks(rootDirLba, fat.rootDirCluster, blockSize)

        onStage(1.0f, "Formatted as ${config.partitionScheme.shortLabel} + FAT32 ($safeLabel).")
        return partition
    }

    data class DualPartitionResult(
        val mainPartition: GptWriter.GptPartition,
        val uefiNtfsPartition: GptWriter.GptPartition?
    )

    /**
     * Formats the USB drive using Rufus's exact NTFS + UEFI:NTFS dual-partition layout:
     *  - Partition 1: Main NTFS Data partition (Microsoft Basic Data / MBR 0x07 active)
     *  - Partition 2: 1 MiB FAT UEFI:NTFS bootloader partition (Microsoft Basic Data + NO_DRIVE_LETTER / MBR 0xEF)
     */
    suspend fun formatNtfsWithUefiNtfs(
        usb: UsbMassStorageTransport,
        geometry: BlockDeviceGeometry,
        config: FormatConfig,
        uefiNtfsImage: ByteArray,
        legacyBiosAssets: LegacyBiosBootAssets? = null,
        onStage: (progressFraction: Float, detail: String) -> Unit,
        onLog: ((com.winboot.usb.model.LogLevel, String) -> Unit)? = null
    ): DualPartitionResult {
        val blockSize = geometry.blockSize
        val totalBlocks = geometry.blockCount
        val safeLabel = NtfsNative.sanitizeVolumeLabel(config.volumeLabel)

        onStage(0.15f, "Writing ${config.partitionScheme.shortLabel} dual-partition table (NTFS + UEFI:NTFS)...")
        val result = when (config.partitionScheme) {
            PartitionScheme.GPT -> {
                val gpt = GptWriter.buildDualPartitionGptWithUefiNtfs(
                    totalBlocks = totalBlocks,
                    blockSize = blockSize,
                    mainPartitionName = "Main Data Partition",
                    uefiNtfsSizeBytes = uefiNtfsImage.size.toLong().coerceAtLeast(UefiNtfsImage.DEFAULT_SIZE_BYTES)
                )
                usb.writeBlocks(0L, gpt.protectiveMbr, blockSize)
                usb.writeBlocks(1L, gpt.primaryHeader, blockSize)
                usb.writeBlocks(gpt.primaryEntriesLba, gpt.primaryEntries, blockSize)
                usb.writeBlocks(gpt.backupEntriesLba, gpt.backupEntries, blockSize)
                usb.writeBlocks(gpt.backupHeaderLba, gpt.backupHeader, blockSize)
                DualPartitionResult(gpt.partition, gpt.secondaryPartition)
            }
            PartitionScheme.MBR -> {
                val dual = GptWriter.buildDualPartitionMbrWithUefiNtfs(
                    totalBlocks = totalBlocks,
                    blockSize = blockSize,
                    uefiNtfsSizeBytes = uefiNtfsImage.size.toLong().coerceAtLeast(UefiNtfsImage.DEFAULT_SIZE_BYTES)
                )
                val mbrSector = if (legacyBiosAssets != null) {
                    LegacyBiosBootCode.patchMbr(dual.mbr, legacyBiosAssets)
                } else {
                    dual.mbr
                }
                usb.writeBlocks(0L, mbrSector, blockSize)
                DualPartitionResult(dual.mainPartition, dual.uefiNtfsPartition)
            }
        }
        coroutineContext.ensureActive()

        val helperPart = requireNotNull(result.uefiNtfsPartition) {
            "Internal error: missing UEFI:NTFS partition entry."
        }
        onStage(0.35f, "Writing Microsoft-signed UEFI:NTFS bootloader partition...")
        UefiNtfsImage.writeToPartition(usb, helperPart, uefiNtfsImage, blockSize)
        coroutineContext.ensureActive()

        onStage(0.60f, "Formatting main partition as NTFS 3.1 (label: $safeLabel)...")
        NtfsNative.format(
            disk = usb,
            partitionStartLba = result.mainPartition.firstLba,
            sectorCount = result.mainPartition.sectorCount,
            blockSize = blockSize,
            volumeLabel = safeLabel,
            clusterSize = NtfsNative.DEFAULT_CLUSTER_SIZE,
            onLog = onLog
        )
        coroutineContext.ensureActive()

        if (config.partitionScheme == PartitionScheme.MBR && legacyBiosAssets != null) {
            onStage(0.85f, "Installing Legacy BIOS bootmgr PBR on NTFS partition...")
            LegacyBiosBootCode.applyNtfsPbr(usb, result.mainPartition, legacyBiosAssets, blockSize)
        }

        val bootLabel = if (config.partitionScheme == PartitionScheme.MBR && legacyBiosAssets != null) {
            "Legacy BIOS + UEFI:NTFS"
        } else {
            "UEFI:NTFS"
        }
        onStage(1.0f, "Formatted as ${config.partitionScheme.shortLabel} + NTFS ($safeLabel) with $bootLabel bootloader.")
        return result
    }

    /**
     * Formats the USB drive as a single exFAT partition (no 4 GB limit, cross-platform).
     */
    suspend fun formatExfatOnly(
        usb: UsbMassStorageTransport,
        geometry: BlockDeviceGeometry,
        config: FormatConfig,
        onStage: (progressFraction: Float, detail: String) -> Unit
    ): Pair<GptWriter.GptPartition, ExfatFormatter.ExfatLayout> {
        val blockSize = geometry.blockSize
        val totalBlocks = geometry.blockCount
        val safeLabel = ExfatFormatter.sanitizeVolumeLabel(config.volumeLabel)

        onStage(0.18f, "Writing ${config.partitionScheme.title} partition table...")
        val partition = when (config.partitionScheme) {
            PartitionScheme.GPT -> {
                val gpt = GptWriter.buildSinglePartitionGpt(
                    totalBlocks = totalBlocks,
                    blockSize = blockSize,
                    partitionName = safeLabel
                )
                usb.writeBlocks(0L, gpt.protectiveMbr, blockSize)
                usb.writeBlocks(1L, gpt.primaryHeader, blockSize)
                usb.writeBlocks(gpt.primaryEntriesLba, gpt.primaryEntries, blockSize)
                usb.writeBlocks(gpt.backupEntriesLba, gpt.backupEntries, blockSize)
                usb.writeBlocks(gpt.backupHeaderLba, gpt.backupHeader, blockSize)
                gpt.partition
            }
            PartitionScheme.MBR -> {
                val (mbr, part) = GptWriter.buildSinglePartitionMbr(
                    totalBlocks = totalBlocks,
                    blockSize = blockSize,
                    partitionType = 0x07.toByte()
                )
                usb.writeBlocks(0L, mbr, blockSize)
                part
            }
        }
        coroutineContext.ensureActive()

        onStage(0.45f, "Building exFAT filesystem (label: $safeLabel)...")
        val layout = ExfatFormatter.buildVolume(
            partitionStartLba = partition.firstLba,
            partitionSectorCount = partition.sectorCount,
            volumeLabel = safeLabel,
            blockSize = blockSize
        )

        val pStart = partition.firstLba
        // Write Main & Backup Boot Regions (24 sectors total)
        usb.writeBlocks(pStart, layout.mainBootRegion, blockSize)
        usb.writeBlocks(pStart + ExfatFormatter.BACKUP_BOOT_REGION_OFFSET, layout.mainBootRegion, blockSize)
        coroutineContext.ensureActive()

        // Zero FAT area in safe 64 KB chunks
        onStage(0.65f, "Clearing exFAT allocation table...")
        val fatStartLba = pStart + layout.fatOffsetSectors.toLong()
        val chunkSectors = (64 * 1024 / blockSize).coerceAtLeast(1)
        val zeroChunk = ByteArray(chunkSectors * blockSize)
        var fatDone = 0
        while (fatDone < layout.fatLengthSectors) {
            coroutineContext.ensureActive()
            val count = minOf(chunkSectors, layout.fatLengthSectors - fatDone)
            val payload = if (count == chunkSectors) zeroChunk else ByteArray(count * blockSize)
            usb.writeBlocks(fatStartLba + fatDone, payload, blockSize)
            fatDone += count
        }
        usb.writeBlocks(fatStartLba, layout.initialFat, blockSize)
        coroutineContext.ensureActive()

        // Write Allocation Bitmap, Up-Case Table, and Root Directory (all in 64 KB-safe slices)
        onStage(0.85f, "Writing exFAT bitmap, up-case table & root directory...")
        fun clusterLba(cluster: Int): Long =
            pStart + layout.clusterHeapOffsetSectors.toLong() +
                (cluster - 2).toLong() * layout.sectorsPerCluster.toLong()

        writeChunked(usb, clusterLba(layout.bitmapFirstCluster), layout.bitmapData, blockSize)
        val paddedUpcaseLen = ((layout.upcaseTable.size + layout.clusterSizeBytes - 1) / layout.clusterSizeBytes) * layout.clusterSizeBytes
        val upcaseAligned = if (layout.upcaseTable.size == paddedUpcaseLen) layout.upcaseTable else layout.upcaseTable.copyOf(paddedUpcaseLen)
        writeChunked(usb, clusterLba(layout.upcaseFirstCluster), upcaseAligned, blockSize)
        writeChunked(usb, clusterLba(layout.rootFirstCluster), layout.rootDirectory, blockSize)

        onStage(1.0f, "Formatted as ${config.partitionScheme.shortLabel} + exFAT ($safeLabel).")
        return partition to layout
    }

    private suspend fun writeChunked(usb: UsbMassStorageTransport, startLba: Long, data: ByteArray, blockSize: Int) {
        val chunkBytes = (64 * 1024 / blockSize).coerceAtLeast(1) * blockSize
        var off = 0
        var lba = startLba
        while (off < data.size) {
            coroutineContext.ensureActive()
            val len = minOf(chunkBytes, data.size - off)
            val slice = if (off == 0 && len == data.size) data else data.copyOfRange(off, off + len)
            usb.writeBlocks(lba, slice, blockSize)
            off += len
            lba += (len / blockSize).toLong()
        }
    }

    /**
     * Formats the USB drive as a single NTFS partition (for the standalone Format tab).
     */
    suspend fun formatNtfsOnly(
        usb: UsbMassStorageTransport,
        geometry: BlockDeviceGeometry,
        config: FormatConfig,
        onStage: (progressFraction: Float, detail: String) -> Unit,
        onLog: ((com.winboot.usb.model.LogLevel, String) -> Unit)? = null
    ): GptWriter.GptPartition {
        val blockSize = geometry.blockSize
        val totalBlocks = geometry.blockCount
        val safeLabel = NtfsNative.sanitizeVolumeLabel(config.volumeLabel)

        onStage(0.20f, "Writing ${config.partitionScheme.title} partition table...")
        val partition = when (config.partitionScheme) {
            PartitionScheme.GPT -> {
                val gpt = GptWriter.buildSinglePartitionGpt(
                    totalBlocks = totalBlocks,
                    blockSize = blockSize,
                    partitionName = safeLabel
                )
                usb.writeBlocks(0L, gpt.protectiveMbr, blockSize)
                usb.writeBlocks(1L, gpt.primaryHeader, blockSize)
                usb.writeBlocks(gpt.primaryEntriesLba, gpt.primaryEntries, blockSize)
                usb.writeBlocks(gpt.backupEntriesLba, gpt.backupEntries, blockSize)
                usb.writeBlocks(gpt.backupHeaderLba, gpt.backupHeader, blockSize)
                gpt.partition
            }
            PartitionScheme.MBR -> {
                val (mbr, part) = GptWriter.buildSinglePartitionMbr(
                    totalBlocks = totalBlocks,
                    blockSize = blockSize,
                    partitionType = 0x07.toByte()
                )
                usb.writeBlocks(0L, mbr, blockSize)
                part
            }
        }
        coroutineContext.ensureActive()

        onStage(0.55f, "Formatting NTFS 3.1 filesystem (label: $safeLabel)...")
        NtfsNative.format(
            disk = usb,
            partitionStartLba = partition.firstLba,
            sectorCount = partition.sectorCount,
            blockSize = blockSize,
            volumeLabel = safeLabel,
            clusterSize = NtfsNative.DEFAULT_CLUSTER_SIZE,
            onLog = onLog
        )
        coroutineContext.ensureActive()

        onStage(1.0f, "Formatted as ${config.partitionScheme.shortLabel} + NTFS ($safeLabel).")
        return partition
    }
}
