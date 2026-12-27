package com.winboot.usb.fs

import com.winboot.usb.usb.BlockAccess
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin FAT32 file & directory writer with full VFAT Long File Name (LFN) support.
 * Operates directly on a formatted FAT32 partition over BlockAccess (USB OTG or in-memory test disk).
 */
class Fat32Writer(
    private val disk: BlockAccess,
    private val partitionStartLba: Long,
    private val layout: Fat32Formatter.Fat32Layout
) : Closeable {

    companion object {
        const val FAT_ENTRY_EOC = 0x0FFFFFFF
        const val FAT_ENTRY_FREE = 0x00000000
        const val ATTR_DIRECTORY: Byte = 0x10
        const val ATTR_ARCHIVE: Byte = 0x20
        const val ATTR_LFN: Byte = 0x0F
        private const val DIR_ENTRY_SIZE = 32
        private const val LFN_CHARS_PER_ENTRY = 13
        private const val WRITE_BATCH_TARGET_BYTES = 512 * 1024 // 512 KB per SCSI WRITE(10)
        private const val FAT_CACHE_SECTORS = 32 // 16 KB = 4,096 FAT32 entries per flush
    }

    private val blockSize = layout.blockSize
    private val sectorsPerCluster = layout.sectorsPerCluster
    private val clusterBytes = blockSize * sectorsPerCluster
    private val entriesPerCluster = clusterBytes / DIR_ENTRY_SIZE
    private val batchMaxClusters = (WRITE_BATCH_TARGET_BYTES / clusterBytes).coerceAtLeast(1)
    private val batchBuffer = ByteArray(batchMaxClusters * clusterBytes)
    private val fat1StartLba = partitionStartLba + Fat32Formatter.RESERVED_SECTORS
    private val fat2StartLba = fat1StartLba + layout.fatSizeSectors.toLong()
    private val dataStartLba = partitionStartLba + layout.dataStartSector
    private val maxCluster = (layout.totalClusters + 1L).toInt()

    private var nextFreeCluster = 3 // Cluster 2 is the root directory
    private var freeClusterCount = (layout.totalClusters - 1L).coerceAtLeast(0L)

    // Multi-sector FAT write-back cache (up to 16 KB) for fast sequential writes
    private var cachedFatWindowStart: Long = -1L
    private var cachedFatWindowCount: Int = 0
    private var cachedFatWindow: ByteArray? = null
    private var cachedFatDirty = false

    // Cache directory paths -> cluster numbers so repeated nested file writes are O(1)
    private val dirCache = mutableMapOf<String, Int>("" to Fat32Formatter.ROOT_CLUSTER)
    // Cache directory cluster -> list of short names already used (for unique 8.3 aliases)
    private val usedShortNames = mutableMapOf<Int, MutableSet<String>>()
    // Cache directory cluster -> current entry slot count
    private val dirSlotCache = mutableMapOf<Int, MutableList<Int>>()

    fun ensureDirectory(pathSegments: List<String>): Int {
        var currentCluster = Fat32Formatter.ROOT_CLUSTER
        var key = ""
        for (raw in pathSegments) {
            val segment = raw.trim()
            if (segment.isEmpty() || segment == ".") continue
            key = if (key.isEmpty()) segment.uppercase() else "$key/${segment.uppercase()}"
            val cached = dirCache[key]
            if (cached != null) {
                currentCluster = cached
                continue
            }
            val newCluster = allocateCluster()
            setFatEntry(newCluster, FAT_ENTRY_EOC)
            val dotEntries = ByteArray(clusterBytes)
            writeDotEntry(dotEntries, 0, ".", newCluster)
            writeDotEntry(dotEntries, DIR_ENTRY_SIZE, "..", if (currentCluster == Fat32Formatter.ROOT_CLUSTER) 0 else currentCluster)
            writeCluster(newCluster, dotEntries)

            appendEntry(
                dirCluster = currentCluster,
                name = segment,
                attr = ATTR_DIRECTORY,
                firstCluster = newCluster,
                fileSize = 0L
            )
            dirCache[key] = newCluster
            currentCluster = newCluster
        }
        return currentCluster
    }

    fun writeFile(relativePath: String, data: ByteArray) {
        val parts = relativePath.split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return
        val fileName = parts.last()
        val dirCluster = ensureDirectory(parts.dropLast(1))
        writeFileStream(dirCluster, fileName, data.size.toLong()) { writeChunk ->
            writeChunk(data, 0, data.size)
        }
    }

    /**
     * Streams a file into [dirCluster] batching contiguous clusters (up to 512 KB per USB write)
     * so multi-gigabyte Windows files transfer rapidly with minimal RAM and verify exact size.
     */
    fun writeFileStream(
        dirCluster: Int,
        fileName: String,
        expectedSize: Long,
        producer: (writeChunk: (ByteArray, Int, Int) -> Unit) -> Unit
    ): Int {
        require(expectedSize in 0L..0xFFFF_FFFFL) {
            "File '$fileName' exceeds FAT32 4 GB single-file limit ($expectedSize bytes)."
        }

        var bufPos = 0
        var firstCluster = 0
        var prevCluster = 0
        var totalWritten = 0L

        fun flushBatch() {
            if (bufPos == 0) return
            val clustersNeeded = (bufPos + clusterBytes - 1) / clusterBytes
            val alignedBytes = clustersNeeded * clusterBytes
            if (bufPos < alignedBytes) {
                batchBuffer.fill(0, bufPos, alignedBytes)
            }

            val startCluster = allocateContiguousClusters(clustersNeeded)
            for (i in 0 until clustersNeeded) {
                val c = startCluster + i
                if (firstCluster == 0) {
                    firstCluster = c
                } else {
                    setFatEntry(prevCluster, c)
                }
                prevCluster = c
            }
            setFatEntry(prevCluster, FAT_ENTRY_EOC)

            val payload = if (alignedBytes == batchBuffer.size) {
                batchBuffer
            } else {
                batchBuffer.copyOf(alignedBytes)
            }
            disk.writeBlocks(clusterToLba(startCluster), payload, blockSize)
            bufPos = 0
        }

        producer { src, offset, length ->
            var srcPos = offset
            var remaining = length
            while (remaining > 0) {
                val space = batchBuffer.size - bufPos
                val toCopy = minOf(space, remaining)
                System.arraycopy(src, srcPos, batchBuffer, bufPos, toCopy)
                bufPos += toCopy
                srcPos += toCopy
                remaining -= toCopy
                totalWritten += toCopy
                if (bufPos == batchBuffer.size) {
                    flushBatch()
                }
            }
        }

        if (bufPos > 0) {
            flushBatch()
        }

        if (totalWritten != expectedSize) {
            throw IOException(
                "Incomplete write for '$fileName': wrote $totalWritten bytes, expected $expectedSize bytes."
            )
        }

        appendEntry(
            dirCluster = dirCluster,
            name = fileName,
            attr = ATTR_ARCHIVE,
            firstCluster = firstCluster,
            fileSize = totalWritten
        )
        return firstCluster
    }

    fun getUsedClusterCount(): Long = (nextFreeCluster - 2).toLong().coerceAtLeast(1L)

    fun flush() {
        flushFatCache()
        updateFsInfo()
    }

    override fun close() {
        flush()
    }

    private fun clusterToLba(cluster: Int): Long =
        dataStartLba + (cluster - 2).toLong() * sectorsPerCluster.toLong()

    private fun writeCluster(cluster: Int, data: ByteArray) {
        disk.writeBlocks(clusterToLba(cluster), data, blockSize)
    }

    private fun readCluster(cluster: Int): ByteArray =
        disk.readBlocks(clusterToLba(cluster), sectorsPerCluster, blockSize)

    private fun allocateCluster(): Int = allocateContiguousClusters(1)

    private fun allocateContiguousClusters(count: Int): Int {
        if (nextFreeCluster.toLong() + count - 1L > maxCluster.toLong()) {
            throw IOException("Not enough free space on FAT32 USB drive.")
        }
        val start = nextFreeCluster
        nextFreeCluster += count
        freeClusterCount = (freeClusterCount - count).coerceAtLeast(0L)
        return start
    }

    private fun setFatEntry(cluster: Int, value: Int) {
        val byteOffset = cluster.toLong() * 4L
        val sectorIndex = byteOffset / blockSize
        val offsetInSector = (byteOffset % blockSize).toInt()

        val inWindow = cachedFatWindow != null &&
            sectorIndex >= cachedFatWindowStart &&
            sectorIndex < cachedFatWindowStart + cachedFatWindowCount

        if (!inWindow) {
            flushFatCache()
            val windowStart = (sectorIndex / FAT_CACHE_SECTORS) * FAT_CACHE_SECTORS
            val remainingSectors = (layout.fatSizeSectors.toLong() - windowStart).coerceAtLeast(1L)
            val count = minOf(FAT_CACHE_SECTORS.toLong(), remainingSectors).toInt()
            cachedFatWindow = disk.readBlocks(fat1StartLba + windowStart, count, blockSize)
            cachedFatWindowStart = windowStart
            cachedFatWindowCount = count
            cachedFatDirty = false
        }

        val window = cachedFatWindow!!
        val bytePosInWindow = ((sectorIndex - cachedFatWindowStart) * blockSize).toInt() + offsetInSector
        val buf = ByteBuffer.wrap(window, bytePosInWindow, 4).slice().order(ByteOrder.LITTLE_ENDIAN)
        val existing = buf.getInt(0)
        val updated = (existing and 0xF000_0000.toInt()) or (value and 0x0FFF_FFFF)
        buf.putInt(0, updated)
        cachedFatDirty = true
    }

    private fun flushFatCache() {
        val window = cachedFatWindow ?: return
        if (!cachedFatDirty || cachedFatWindowStart < 0L) return
        disk.writeBlocks(fat1StartLba + cachedFatWindowStart, window, blockSize)
        disk.writeBlocks(fat2StartLba + cachedFatWindowStart, window, blockSize)
        cachedFatDirty = false
    }

    private fun updateFsInfo() {
        val fsInfo = disk.readBlocks(partitionStartLba + Fat32Formatter.FS_INFO_SECTOR, 1, blockSize)
        val buf = ByteBuffer.wrap(fsInfo).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(488, freeClusterCount.coerceIn(0L, 0xFFFF_FFFFL).toInt())
        buf.putInt(492, nextFreeCluster)
        disk.writeBlocks(partitionStartLba + Fat32Formatter.FS_INFO_SECTOR, fsInfo, blockSize)
        disk.writeBlocks(partitionStartLba + Fat32Formatter.BACKUP_BOOT_SECTOR + 1, fsInfo, blockSize)
    }

    private fun appendEntry(
        dirCluster: Int,
        name: String,
        attr: Byte,
        firstCluster: Int,
        fileSize: Long
    ) {
        val shortName = generateUniqueShortName(dirCluster, name)
        val checksum = lfnChecksum(shortName)
        val needsLfn = needsLongName(name, shortName)
        val lfnEntries = if (needsLfn) buildLfnEntries(name, checksum) else emptyList()
        val shortEntry = buildShortEntry(shortName, attr, firstCluster, fileSize)
        val totalSlotsNeeded = lfnEntries.size + 1

        val chain = getDirChain(dirCluster)
        var lastCluster = chain.last()
        var clusterData = readCluster(lastCluster)
        var freeStart = findFreeSlotRun(clusterData, totalSlotsNeeded)

        if (freeStart < 0) {
            val newCluster = allocateCluster()
            setFatEntry(lastCluster, newCluster)
            setFatEntry(newCluster, FAT_ENTRY_EOC)
            chain.add(newCluster)
            lastCluster = newCluster
            clusterData = ByteArray(clusterBytes)
            freeStart = 0
        }

        var slot = freeStart
        for (lfn in lfnEntries) {
            System.arraycopy(lfn, 0, clusterData, slot * DIR_ENTRY_SIZE, DIR_ENTRY_SIZE)
            slot++
        }
        System.arraycopy(shortEntry, 0, clusterData, slot * DIR_ENTRY_SIZE, DIR_ENTRY_SIZE)
        writeCluster(lastCluster, clusterData)
    }

    private fun getDirChain(startCluster: Int): MutableList<Int> =
        dirSlotCache.getOrPut(startCluster) { mutableListOf(startCluster) }

    private fun findFreeSlotRun(clusterData: ByteArray, count: Int): Int {
        var i = 0
        while (i <= entriesPerCluster - count) {
            var allFree = true
            for (j in 0 until count) {
                val marker = clusterData[(i + j) * DIR_ENTRY_SIZE].toInt() and 0xFF
                if (marker != 0x00 && marker != 0xE5) {
                    allFree = false
                    i += j + 1
                    break
                }
            }
            if (allFree) return i
        }
        return -1
    }

    private fun writeDotEntry(target: ByteArray, offset: Int, name: String, cluster: Int) {
        val padded = name.padEnd(11, ' ').toByteArray(Charsets.US_ASCII)
        System.arraycopy(padded, 0, target, offset, 11)
        target[offset + 11] = ATTR_DIRECTORY
        val buf = ByteBuffer.wrap(target, offset, DIR_ENTRY_SIZE).slice().order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(20, ((cluster ushr 16) and 0xFFFF).toShort())
        buf.putShort(26, (cluster and 0xFFFF).toShort())
    }

    private fun buildShortEntry(shortName: ByteArray, attr: Byte, firstCluster: Int, fileSize: Long): ByteArray {
        val entry = ByteArray(DIR_ENTRY_SIZE)
        System.arraycopy(shortName, 0, entry, 0, 11)
        entry[11] = attr
        val buf = ByteBuffer.wrap(entry).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(20, ((firstCluster ushr 16) and 0xFFFF).toShort()) // FstClusHI
        buf.putShort(26, (firstCluster and 0xFFFF).toShort()) // FstClusLO
        buf.putInt(28, (fileSize and 0xFFFF_FFFFL).toInt())
        return entry
    }

    private fun buildLfnEntries(longName: String, checksum: Byte): List<ByteArray> {
        val chars = longName.toCharArray()
        val count = (chars.size + LFN_CHARS_PER_ENTRY - 1) / LFN_CHARS_PER_ENTRY
        val entries = mutableListOf<ByteArray>()
        for (seq in count downTo 1) {
            val e = ByteArray(DIR_ENTRY_SIZE)
            e[0] = (seq or if (seq == count) 0x40 else 0x00).toByte()
            e[11] = ATTR_LFN
            e[12] = 0
            e[13] = checksum
            val startIdx = (seq - 1) * LFN_CHARS_PER_ENTRY
            val positions = intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)
            for (k in 0 until LFN_CHARS_PER_ENTRY) {
                val charIdx = startIdx + k
                val chVal = when {
                    charIdx < chars.size -> chars[charIdx].code
                    charIdx == chars.size -> 0x0000
                    else -> 0xFFFF
                }
                e[positions[k]] = (chVal and 0xFF).toByte()
                e[positions[k] + 1] = ((chVal ushr 8) and 0xFF).toByte()
            }
            entries.add(e)
        }
        return entries
    }

    internal fun lfnChecksum(shortName: ByteArray): Byte {
        var sum = 0
        for (i in 0 until 11) {
            sum = ((if ((sum and 1) != 0) 0x80 else 0) + (sum ushr 1) + (shortName[i].toInt() and 0xFF)) and 0xFF
        }
        return sum.toByte()
    }

    private fun needsLongName(name: String, shortName: ByteArray): Boolean {
        val upperShort = String(shortName, 0, 8, Charsets.US_ASCII).trimEnd()
        val upperExt = String(shortName, 8, 3, Charsets.US_ASCII).trimEnd()
        val reconstructed = if (upperExt.isEmpty()) upperShort else "$upperShort.$upperExt"
        return reconstructed != name
    }

    private fun generateUniqueShortName(dirCluster: Int, rawName: String): ByteArray {
        val used = usedShortNames.getOrPut(dirCluster) { mutableSetOf() }
        val dotIdx = rawName.lastIndexOf('.')
        val baseRaw = if (dotIdx > 0) rawName.substring(0, dotIdx) else rawName
        val extRaw = if (dotIdx > 0) rawName.substring(dotIdx + 1) else ""

        val base = sanitize83(baseRaw).ifEmpty { "FILE" }
        val ext = sanitize83(extRaw).take(3)

        var candidate = "${base.take(8).padEnd(8, ' ')}${ext.padEnd(3, ' ')}"
        if (base.length <= 8 && ext.length <= 3 && candidate !in used && !rawName.contains(' ')) {
            used.add(candidate)
            return candidate.toByteArray(Charsets.US_ASCII)
        }

        var n = 1
        while (true) {
            val suffix = "~$n"
            val stem = base.take(8 - suffix.length) + suffix
            candidate = "${stem.padEnd(8, ' ')}${ext.padEnd(3, ' ')}"
            if (candidate !in used) {
                used.add(candidate)
                return candidate.toByteArray(Charsets.US_ASCII)
            }
            n++
        }
    }

    private fun sanitize83(s: String): String =
        s.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }
}
