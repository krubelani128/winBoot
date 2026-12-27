package com.winboot.usb.fs

import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.usb.BlockAccess
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Post-write read-back verifier for GPT/MBR + FAT32 bootable Windows USB drives.
 * Reads structures straight back from the USB drive to ensure the media is complete,
 * internally consistent, and boot-ready (catching any corruption before reporting success).
 */
object Fat32Verifier {

    data class DirEntryInfo(
        val name: String,
        val isDirectory: Boolean,
        val firstCluster: Int,
        val sizeBytes: Long
    )

    data class VerificationReport(
        val partitionValid: Boolean,
        val fat32Valid: Boolean,
        val fatMirrored: Boolean,
        val fsInfoUsedBytes: Long,
        val checkedFiles: Map<String, Long>,
        val swmPartsVerified: Int,
        val issues: List<String>
    ) {
        val isBootReady: Boolean
            get() = partitionValid && fat32Valid && fatMirrored && issues.isEmpty()
    }

    private val WIM_SIGNATURE = byteArrayOf(
        'M'.code.toByte(), 'S'.code.toByte(), 'W'.code.toByte(), 'I'.code.toByte(),
        'M'.code.toByte(), 0, 0, 0
    )

    fun verify(
        disk: BlockAccess,
        partitionScheme: PartitionScheme,
        partitionStartLba: Long,
        layout: Fat32Formatter.Fat32Layout,
        expectedBootFiles: Map<String, Long> = emptyMap(),
        expectedSwmParts: List<String> = emptyList(),
        minExpectedUsedBytes: Long = 0L
    ): VerificationReport {
        val issues = mutableListOf<String>()
        val blockSize = layout.blockSize

        // 1. Verify partition table
        val partitionValid = when (partitionScheme) {
            PartitionScheme.GPT -> {
                val gptHdr = disk.readBlocks(1L, 1, blockSize)
                val sig = String(gptHdr, 0, 8, Charsets.US_ASCII)
                val hdrBuf = ByteBuffer.wrap(gptHdr).order(ByteOrder.LITTLE_ENDIAN)
                val storedCrc = hdrBuf.getInt(16)
                val copy = gptHdr.copyOf()
                ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 0)
                val calcCrc = GptWriter.crc32(copy, 0, 92)
                if (sig != "EFI PART" || storedCrc != calcCrc) {
                    issues.add("GPT primary header signature or CRC32 mismatch.")
                    false
                } else {
                    true
                }
            }
            PartitionScheme.MBR -> {
                val mbr = disk.readBlocks(0L, 1, blockSize)
                val valid = mbr[510] == 0x55.toByte() && mbr[511] == 0xAA.toByte() && mbr[446 + 4] == 0x0C.toByte()
                if (!valid) issues.add("MBR boot signature or FAT32 partition type mismatch.")
                valid
            }
        }

        // 2. Verify FAT32 Boot Sector & FSInfo
        val boot = disk.readBlocks(partitionStartLba, 1, blockSize)
        val fatSig = String(boot, 82, 8, Charsets.US_ASCII)
        val fat32Valid = boot[510] == 0x55.toByte() && boot[511] == 0xAA.toByte() && fatSig == "FAT32   "
        if (!fat32Valid) issues.add("FAT32 boot sector signature check failed.")

        val fsInfo = disk.readBlocks(partitionStartLba + Fat32Formatter.FS_INFO_SECTOR, 1, blockSize)
        val fsBuf = ByteBuffer.wrap(fsInfo).order(ByteOrder.LITTLE_ENDIAN)
        val freeCount = fsBuf.getInt(488).toLong() and 0xFFFF_FFFFL
        val usedClusters = (layout.totalClusters - freeCount).coerceAtLeast(0L)
        val clusterBytes = blockSize.toLong() * layout.sectorsPerCluster.toLong()
        val fsInfoUsedBytes = usedClusters * clusterBytes

        if (minExpectedUsedBytes > 0L && fsInfoUsedBytes < minExpectedUsedBytes) {
            issues.add(
                "FAT32 FSInfo reports only $fsInfoUsedBytes bytes used, expected at least $minExpectedUsedBytes bytes."
            )
        }

        // 3. Verify FAT1 == FAT2 on the first sector
        val fat1Start = partitionStartLba + Fat32Formatter.RESERVED_SECTORS
        val fat2Start = fat1Start + layout.fatSizeSectors.toLong()
        val fat1Sec0 = disk.readBlocks(fat1Start, 1, blockSize)
        val fat2Sec0 = disk.readBlocks(fat2Start, 1, blockSize)
        val fatMirrored = fat1Sec0.contentEquals(fat2Sec0)
        if (!fatMirrored) issues.add("FAT1 and FAT2 tables do not match on sector 0.")

        // 4. Verify directory tree ('.' and '..' pointers) & expected boot files
        val checkedFiles = linkedMapOf<String, Long>()
        for ((relPath, expectedSize) in expectedBootFiles) {
            val found = findEntry(disk, partitionStartLba, layout, relPath, issues)
            if (found == null) {
                issues.add("Missing required file on USB: $relPath")
            } else if (found.isDirectory) {
                issues.add("Expected file but found directory: $relPath")
            } else {
                checkedFiles[relPath] = found.sizeBytes
                if (expectedSize >= 0L && found.sizeBytes != expectedSize) {
                    issues.add("Size mismatch for $relPath: USB has ${found.sizeBytes} bytes, expected $expectedSize bytes.")
                }
            }
        }

        // 5. Verify split .swm headers match [MS-WIM] spanned set rules
        var swmPartsVerified = 0
        if (expectedSwmParts.isNotEmpty()) {
            val totalParts = expectedSwmParts.size
            var masterGuid: ByteArray? = null
            for ((idx, relPath) in expectedSwmParts.withIndex()) {
                val expectedPartNum = idx + 1
                val entry = findEntry(disk, partitionStartLba, layout, relPath, issues)
                if (entry == null || entry.firstCluster < 2) {
                    issues.add("Missing split WIM part on USB: $relPath")
                    continue
                }
                val hdr = readFileHead(disk, partitionStartLba, layout, entry.firstCluster, 208)
                if (!hdr.copyOfRange(0, 8).contentEquals(WIM_SIGNATURE)) {
                    issues.add("Invalid MSWIM signature in $relPath.")
                    continue
                }
                val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val flags = hb.getInt(16)
                val guid = hdr.copyOfRange(24, 40)
                val partNum = hb.getShort(40).toInt() and 0xFFFF
                val total = hb.getShort(42).toInt() and 0xFFFF

                if ((flags and 0x08) == 0) {
                    issues.add("$relPath is missing WIM_HDR_FLAG_SPANNED flag.")
                } else if (partNum != expectedPartNum || total != totalParts) {
                    issues.add("$relPath header part mismatch ($partNum/$total, expected $expectedPartNum/$totalParts).")
                } else if (masterGuid != null && !masterGuid.contentEquals(guid)) {
                    issues.add("$relPath GUID does not match install.swm.")
                } else {
                    if (masterGuid == null) masterGuid = guid
                    swmPartsVerified++
                }
            }
        }

        return VerificationReport(
            partitionValid = partitionValid,
            fat32Valid = fat32Valid,
            fatMirrored = fatMirrored,
            fsInfoUsedBytes = fsInfoUsedBytes,
            checkedFiles = checkedFiles,
            swmPartsVerified = swmPartsVerified,
            issues = issues
        )
    }

    private fun readFileHead(
        disk: BlockAccess,
        partitionStartLba: Long,
        layout: Fat32Formatter.Fat32Layout,
        firstCluster: Int,
        bytesNeeded: Int
    ): ByteArray {
        val lba = clusterToLba(partitionStartLba, layout, firstCluster)
        val sectors = ((bytesNeeded + layout.blockSize - 1) / layout.blockSize).coerceAtLeast(1)
        val raw = disk.readBlocks(lba, sectors, layout.blockSize)
        return raw.copyOf(bytesNeeded)
    }

    private fun findEntry(
        disk: BlockAccess,
        partitionStartLba: Long,
        layout: Fat32Formatter.Fat32Layout,
        relativePath: String,
        issues: MutableList<String>
    ): DirEntryInfo? {
        val segments = relativePath.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return null

        var currentCluster = Fat32Formatter.ROOT_CLUSTER
        var parentCluster = 0

        for ((idx, seg) in segments.withIndex()) {
            val entries = readDirectory(disk, partitionStartLba, layout, currentCluster)

            // Validate '.' and '..' pointers on every non-root directory
            if (currentCluster != Fat32Formatter.ROOT_CLUSTER) {
                val dot = entries.firstOrNull { it.name == "." }
                val dotDot = entries.firstOrNull { it.name == ".." }
                if (dot == null || dot.firstCluster != currentCluster) {
                    issues.add("Corrupted '.' entry in directory leading to $relativePath.")
                }
                if (dotDot == null || dotDot.firstCluster != parentCluster) {
                    issues.add("Corrupted '..' entry in directory leading to $relativePath.")
                }
            }

            val match = entries.firstOrNull { it.name.equals(seg, ignoreCase = true) } ?: return null
            if (idx == segments.lastIndex) {
                return match
            }
            if (!match.isDirectory) return null
            parentCluster = if (currentCluster == Fat32Formatter.ROOT_CLUSTER) 0 else currentCluster
            currentCluster = match.firstCluster
        }
        return null
    }

    internal fun readDirectory(
        disk: BlockAccess,
        partitionStartLba: Long,
        layout: Fat32Formatter.Fat32Layout,
        startCluster: Int
    ): List<DirEntryInfo> {
        val result = mutableListOf<DirEntryInfo>()
        var cluster = startCluster
        var safetyCount = 0
        val lfnParts = mutableMapOf<Int, String>()

        while (cluster in 2..0x0FFF_FFF6 && safetyCount++ < 512) {
            val data = disk.readBlocks(
                clusterToLba(partitionStartLba, layout, cluster),
                layout.sectorsPerCluster,
                layout.blockSize
            )
            var off = 0
            while (off + 32 <= data.size) {
                val firstByte = data[off].toInt() and 0xFF
                if (firstByte == 0x00) return result
                if (firstByte == 0xE5) {
                    lfnParts.clear()
                    off += 32
                    continue
                }
                val attr = data[off + 11].toInt() and 0xFF
                if (attr == 0x0F) {
                    val seq = firstByte and 0x1F
                    lfnParts[seq] = decodeLfnChunk(data, off)
                } else if ((attr and 0x08) == 0) { // Skip volume label
                    val name = if (lfnParts.isNotEmpty()) {
                        val assembled = lfnParts.keys.sorted().joinToString("") { lfnParts[it].orEmpty() }
                            .substringBefore('\u0000')
                        lfnParts.clear()
                        assembled
                    } else {
                        decodeShortName(data, off)
                    }
                    val b = ByteBuffer.wrap(data, off, 32).slice().order(ByteOrder.LITTLE_ENDIAN)
                    val hi = b.getShort(20).toInt() and 0xFFFF
                    val lo = b.getShort(26).toInt() and 0xFFFF
                    val firstClus = (hi shl 16) or lo
                    val size = b.getInt(28).toLong() and 0xFFFF_FFFFL
                    val isDir = (attr and 0x10) != 0
                    result.add(DirEntryInfo(name, isDir, firstClus, size))
                } else {
                    lfnParts.clear()
                }
                off += 32
            }
            cluster = readFatEntry(disk, partitionStartLba, layout, cluster)
        }
        return result
    }

    private fun decodeShortName(data: ByteArray, off: Int): String {
        val base = String(data, off, 8, Charsets.US_ASCII).trimEnd()
        val ext = String(data, off + 8, 3, Charsets.US_ASCII).trimEnd()
        return if (ext.isEmpty()) base else "$base.$ext"
    }

    private fun decodeLfnChunk(data: ByteArray, off: Int): String {
        val positions = intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)
        val sb = StringBuilder(13)
        for (p in positions) {
            val ch = ((data[off + p + 1].toInt() and 0xFF) shl 8) or (data[off + p].toInt() and 0xFF)
            if (ch == 0x0000 || ch == 0xFFFF) break
            sb.append(ch.toChar())
        }
        return sb.toString()
    }

    private fun readFatEntry(
        disk: BlockAccess,
        partitionStartLba: Long,
        layout: Fat32Formatter.Fat32Layout,
        cluster: Int
    ): Int {
        val byteOffset = cluster.toLong() * 4L
        val sectorIndex = byteOffset / layout.blockSize
        val offsetInSector = (byteOffset % layout.blockSize).toInt()
        val fat1Start = partitionStartLba + Fat32Formatter.RESERVED_SECTORS
        val sec = disk.readBlocks(fat1Start + sectorIndex, 1, layout.blockSize)
        return ByteBuffer.wrap(sec, offsetInSector, 4).slice().order(ByteOrder.LITTLE_ENDIAN).int and 0x0FFF_FFFF
    }

    private fun clusterToLba(
        partitionStartLba: Long,
        layout: Fat32Formatter.Fat32Layout,
        cluster: Int
    ): Long = partitionStartLba + layout.dataStartSector + (cluster - 2).toLong() * layout.sectorsPerCluster.toLong()
}
