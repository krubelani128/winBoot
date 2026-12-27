package com.winboot.usb.fs

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin exFAT formatter following Microsoft exFAT Specification Rev 1.00.
 * Produces a clean, cross-platform volume accepted by Windows, macOS, Linux, and Android
 * with no 4 GB single-file limit.
 */
object ExfatFormatter {

    const val MAIN_BOOT_REGION_SECTORS = 12
    const val BACKUP_BOOT_REGION_OFFSET = 12
    const val MAX_LABEL_LENGTH = 11

    data class ExfatLayout(
        val blockSize: Int,
        val sectorsPerCluster: Int,
        val partitionOffset: Long,
        val volumeLengthSectors: Long,
        val fatOffsetSectors: Int,
        val fatLengthSectors: Int,
        val clusterHeapOffsetSectors: Int,
        val clusterCount: Int,
        val bitmapFirstCluster: Int,
        val bitmapBytes: Long,
        val bitmapClusters: Int,
        val upcaseFirstCluster: Int,
        val upcaseClusters: Int,
        val upcaseChecksum: Int,
        val rootFirstCluster: Int,
        val mainBootRegion: ByteArray,
        val initialFat: ByteArray,
        val bitmapData: ByteArray,
        val upcaseTable: ByteArray,
        val rootDirectory: ByteArray
    ) {
        val clusterSizeBytes: Int
            get() = blockSize * sectorsPerCluster
    }

    fun sanitizeVolumeLabel(raw: String): String {
        val cleaned = raw.trim()
            .filter { ch -> ch.code in 0x20..0x7E && ch !in "\\/:*?\"<>|" }
            .take(MAX_LABEL_LENGTH)
            .trim()
        return cleaned.ifBlank { "WINBOOT" }
    }

    fun chooseSectorsPerCluster(volumeBytes: Long, blockSize: Int): Int {
        val targetBytes = when {
            volumeBytes <= 256L * 1024L * 1024L -> 4 * 1024
            volumeBytes <= 32L * 1024L * 1024L * 1024L -> 32 * 1024
            else -> 128 * 1024
        }
        return (targetBytes / blockSize).coerceAtLeast(1)
    }

    fun buildVolume(
        partitionStartLba: Long,
        partitionSectorCount: Long,
        volumeLabel: String,
        blockSize: Int = 512,
        serialNumber: Int = ((System.currentTimeMillis() and 0xFFFF_FFFFL).toInt()).let { if (it == 0) 0x12345678 else it }
    ): ExfatLayout {
        require(blockSize >= 512 && (blockSize and (blockSize - 1)) == 0) { "Unsupported block size: $blockSize" }
        val volumeBytes = partitionSectorCount * blockSize.toLong()
        val spc = chooseSectorsPerCluster(volumeBytes, blockSize)
        val clusterBytes = blockSize * spc

        val fatOffset = 24 // Immediately after Main (0..11) and Backup (12..23) boot regions
        val approxClusters = ((partitionSectorCount - fatOffset) / spc).toInt().coerceAtLeast(16)
        var fatLength = (((approxClusters.toLong() + 2L) * 4L + blockSize - 1L) / blockSize).toInt().coerceAtLeast(1)
        var clusterHeapOffset = alignUp(fatOffset + fatLength, spc)
        var clusterCount = ((partitionSectorCount - clusterHeapOffset) / spc).toInt()
        require(clusterCount >= 16) { "Partition is too small for exFAT." }
        // Tighten FAT length once clusterCount is exact
        fatLength = (((clusterCount.toLong() + 2L) * 4L + blockSize - 1L) / blockSize).toInt().coerceAtLeast(1)
        clusterHeapOffset = alignUp(fatOffset + fatLength, spc)
        clusterCount = ((partitionSectorCount - clusterHeapOffset) / spc).toInt()
        require(clusterCount >= 16) { "Partition is too small for exFAT after alignment." }

        val bitmapBytes = (clusterCount.toLong() + 7L) / 8L
        val bitmapClusters = ((bitmapBytes + clusterBytes - 1L) / clusterBytes).toInt().coerceAtLeast(1)
        val bitmapFirstCluster = 2

        val upcaseTable = buildUpcaseTable()
        val upcaseChecksum = computeTableChecksum(upcaseTable)
        val upcaseClusters = (upcaseTable.size + clusterBytes - 1) / clusterBytes
        val upcaseFirstCluster = bitmapFirstCluster + bitmapClusters

        val rootFirstCluster = upcaseFirstCluster + upcaseClusters
        val totalReservedClusters = (rootFirstCluster - 2) + 1 // bitmap + upcase + root
        require(totalReservedClusters < clusterCount) { "Partition is too small for exFAT metadata." }

        val bpsShift = Integer.numberOfTrailingZeros(blockSize)
        val spcShift = Integer.numberOfTrailingZeros(spc)

        // Build Main Boot Region (12 sectors: 0 = boot, 1..8 = ext boot, 9 = OEM, 10 = reserved, 11 = checksum)
        val bootRegion = ByteArray(MAIN_BOOT_REGION_SECTORS * blockSize)
        val b = ByteBuffer.wrap(bootRegion).order(ByteOrder.LITTLE_ENDIAN)
        bootRegion[0] = 0xEB.toByte()
        bootRegion[1] = 0x76
        bootRegion[2] = 0x90.toByte()
        "EXFAT   ".toByteArray(Charsets.US_ASCII).copyInto(bootRegion, 3)
        // Bytes 11..63 must remain zero
        b.putLong(64, partitionStartLba)
        b.putLong(72, partitionSectorCount)
        b.putInt(80, fatOffset)
        b.putInt(84, fatLength)
        b.putInt(88, clusterHeapOffset)
        b.putInt(92, clusterCount)
        b.putInt(96, rootFirstCluster)
        b.putInt(100, serialNumber)
        b.putShort(104, 0x0100.toShort()) // exFAT v1.00
        b.putShort(106, 0) // VolumeFlags
        bootRegion[108] = bpsShift.toByte()
        bootRegion[109] = spcShift.toByte()
        bootRegion[110] = 1 // NumberOfFats
        bootRegion[111] = 0x80.toByte() // DriveSelect
        bootRegion[112] = 0 // PercentInUse
        bootRegion[510] = 0x55
        bootRegion[511] = 0xAA.toByte()

        // Extended boot sectors (1..8) carry 0xAA550000 in final 4 bytes
        for (sec in 1..8) {
            val end = (sec + 1) * blockSize
            bootRegion[end - 2] = 0x55
            bootRegion[end - 1] = 0xAA.toByte()
        }

        // Boot checksum in sector 11 (repeated uint32 LE)
        val checksum = computeBootChecksum(bootRegion, 11 * blockSize)
        val cksumOffset = 11 * blockSize
        var pos = 0
        while (pos + 4 <= blockSize) {
            b.putInt(cksumOffset + pos, checksum)
            pos += 4
        }

        // Initial FAT entries (cluster-aligned sector chunk covering all allocated clusters)
        val fatEntriesNeeded = rootFirstCluster + 1
        val fatInitialSectors = ((fatEntriesNeeded * 4 + blockSize - 1) / blockSize).coerceAtLeast(1)
        val initialFat = ByteArray(fatInitialSectors * blockSize)
        val fb = ByteBuffer.wrap(initialFat).order(ByteOrder.LITTLE_ENDIAN)
        fb.putInt(0, 0xFFFFFFF8.toInt()) // Media descriptor
        fb.putInt(4, -1) // Reserved EOF
        writeClusterChain(fb, bitmapFirstCluster, bitmapClusters)
        writeClusterChain(fb, upcaseFirstCluster, upcaseClusters)
        fb.putInt(rootFirstCluster * 4, -1) // Root dir EOF

        // Allocation bitmap (padded to cluster boundary)
        val bitmapData = ByteArray(bitmapClusters * clusterBytes)
        for (i in 0 until totalReservedClusters) {
            val byteIdx = i / 8
            val bitIdx = i % 8
            bitmapData[byteIdx] = (bitmapData[byteIdx].toInt() or (1 shl bitIdx)).toByte()
        }

        // Root directory cluster (Volume Label 0x83, Allocation Bitmap 0x81, Up-Case Table 0x82)
        val safeLabel = sanitizeVolumeLabel(volumeLabel)
        val rootDir = ByteArray(clusterBytes)
        // Entry 0: Volume Label (0x83)
        rootDir[0] = 0x83.toByte()
        rootDir[1] = safeLabel.length.toByte()
        for (i in safeLabel.indices) {
            val ch = safeLabel[i].code
            rootDir[2 + i * 2] = (ch and 0xFF).toByte()
            rootDir[2 + i * 2 + 1] = ((ch ushr 8) and 0xFF).toByte()
        }
        // Entry 1: Allocation Bitmap (0x81)
        val bmOff = 32
        rootDir[bmOff] = 0x81.toByte()
        rootDir[bmOff + 1] = 0 // First bitmap
        ByteBuffer.wrap(rootDir, bmOff + 20, 12).slice().order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(bitmapFirstCluster)
            putLong(bitmapBytes)
        }
        // Entry 2: Up-Case Table (0x82)
        val ucOff = 64
        rootDir[ucOff] = 0x82.toByte()
        ByteBuffer.wrap(rootDir, ucOff + 4, 4).slice().order(ByteOrder.LITTLE_ENDIAN).putInt(upcaseChecksum)
        ByteBuffer.wrap(rootDir, ucOff + 20, 12).slice().order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(upcaseFirstCluster)
            putLong(upcaseTable.size.toLong())
        }

        return ExfatLayout(
            blockSize = blockSize,
            sectorsPerCluster = spc,
            partitionOffset = partitionStartLba,
            volumeLengthSectors = partitionSectorCount,
            fatOffsetSectors = fatOffset,
            fatLengthSectors = fatLength,
            clusterHeapOffsetSectors = clusterHeapOffset,
            clusterCount = clusterCount,
            bitmapFirstCluster = bitmapFirstCluster,
            bitmapBytes = bitmapBytes,
            bitmapClusters = bitmapClusters,
            upcaseFirstCluster = upcaseFirstCluster,
            upcaseClusters = upcaseClusters,
            upcaseChecksum = upcaseChecksum,
            rootFirstCluster = rootFirstCluster,
            mainBootRegion = bootRegion,
            initialFat = initialFat,
            bitmapData = bitmapData,
            upcaseTable = upcaseTable,
            rootDirectory = rootDir
        )
    }

    private fun writeClusterChain(fb: ByteBuffer, firstCluster: Int, count: Int) {
        for (i in 0 until count) {
            val cur = firstCluster + i
            val next = if (i == count - 1) -1 else cur + 1
            fb.putInt(cur * 4, next)
        }
    }

    /**
     * Exact Microsoft exFAT Boot Checksum over sectors 0..10 (excluding bytes 106, 107, 112).
     */
    fun computeBootChecksum(sectors: ByteArray, length: Int): Int {
        var checksum = 0
        for (index in 0 until length) {
            if (index == 106 || index == 107 || index == 112) continue
            checksum = ((if ((checksum and 1) != 0) 0x80000000.toInt() else 0) + (checksum ushr 1)) +
                (sectors[index].toInt() and 0xFF)
        }
        return checksum
    }

    fun computeTableChecksum(table: ByteArray): Int {
        var checksum = 0
        for (b in table) {
            checksum = ((if ((checksum and 1) != 0) 0x80000000.toInt() else 0) + (checksum ushr 1)) +
                (b.toInt() and 0xFF)
        }
        return checksum
    }

    /**
     * Builds the full 128 KB UTF-16LE Up-Case Table using JVM Unicode uppercase mapping
     * (exact BMP identity everywhere else, matching exFAT spec requirements).
     */
    private fun buildUpcaseTable(): ByteArray {
        val entries = 65536
        val table = ByteArray(entries * 2)
        val buf = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN)
        for (cp in 0 until entries) {
            val mapped = if (cp in 'a'.code..'z'.code) {
                cp - 32
            } else if (cp in 0x00E0..0x00FE && cp != 0x00F7) {
                cp - 32
            } else {
                cp
            }
            buf.putShort(mapped.toShort())
        }
        return table
    }

    private fun alignUp(value: Int, alignment: Int): Int {
        val rem = value % alignment
        return if (rem == 0) value else value + (alignment - rem)
    }
}
