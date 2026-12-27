package com.winboot.usb.wim

import com.winboot.usb.iso.SeekableSource
import com.winboot.usb.iso.readFullyAt
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin Microsoft WIM ([MS-WIM]) streaming splitter.
 * Splits a >4 GB `install.wim` into FAT32-compatible `install.swm`, `install2.swm`, ...
 * without decompressing resource payloads or using temporary phone storage.
 */
object WimSplitter {

    const val HEADER_SIZE = 208
    const val RES_ENTRY_SIZE = 50
    const val DEFAULT_MAX_PART_BYTES: Long = 3800L * 1024L * 1024L // 3800 MB (safely < 4 GB FAT32 limit)

    private const val WIM_HDR_FLAG_SPANNED = 0x00000008
    private const val RESHDR_FLAG_METADATA = 0x02

    private val WIM_SIGNATURE = byteArrayOf(
        'M'.code.toByte(), 'S'.code.toByte(), 'W'.code.toByte(), 'I'.code.toByte(),
        'M'.code.toByte(), 0, 0, 0
    )

    internal data class ResHdrDiskShort(
        val size: Long,
        val flags: Int,
        val offset: Long,
        val originalSize: Long
    )

    internal data class LookupEntry(
        val origOffset: Long,
        val size: Long,
        val flags: Int,
        val originalSize: Long,
        val refCount: Int,
        val hash: ByteArray,
        var assignedPart: Int = 1,
        var assignedOffset: Long = 0L
    )

    data class SplitSummary(
        val totalParts: Int,
        val partNames: List<String>,
        val totalBytesWritten: Long
    )

    fun partFileName(baseFileName: String, partNumber: Int): String {
        val base = baseFileName.substringBeforeLast('.')
        return if (partNumber == 1) "$base.swm" else "$base$partNumber.swm"
    }

    /**
     * Checks if [source] begins with a valid MSWIM header.
     */
    fun isValidWim(source: SeekableSource): Boolean {
        if (source.length < HEADER_SIZE) return false
        val sig = ByteArray(8)
        if (source.readAt(0L, sig, 0, 8) != 8) return false
        return sig.contentEquals(WIM_SIGNATURE)
    }

    /**
     * Splits [source] into `.swm` parts of at most [maxPartBytes] each, streaming each part
     * directly to [emitPart] so no temporary file is needed on Android storage.
     */
    fun split(
        source: SeekableSource,
        baseFileName: String = "install.wim",
        maxPartBytes: Long = DEFAULT_MAX_PART_BYTES,
        chunkSize: Int = 256 * 1024,
        onBytes: ((Long) -> Unit)? = null,
        emitPart: (fileName: String, expectedSize: Long, producer: (writeChunk: (ByteArray, Int, Int) -> Unit) -> Unit) -> Unit
    ): SplitSummary {
        require(maxPartBytes > HEADER_SIZE + 1024L) { "maxPartBytes too small: $maxPartBytes" }
        val header = source.readFullyAt(0L, HEADER_SIZE)
        if (!header.copyOfRange(0, 8).contentEquals(WIM_SIGNATURE)) {
            throw IOException("Not a valid MSWIM image (signature mismatch).")
        }

        val hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val flags = hb.getInt(16)
        val origOffsetTableHdr = readResHdr(header, 48)
        val origXmlHdr = readResHdr(header, 72)
        val origBootMetaHdr = readResHdr(header, 96)

        if (origOffsetTableHdr.size <= 0L || origOffsetTableHdr.size % RES_ENTRY_SIZE != 0L) {
            throw IOException("Invalid WIM offset table size: ${origOffsetTableHdr.size}")
        }

        val rawOffsetTable = source.readFullyAt(origOffsetTableHdr.offset, origOffsetTableHdr.size.toInt())
        val xmlBytes = if (origXmlHdr.size > 0L) {
            source.readFullyAt(origXmlHdr.offset, origXmlHdr.size.toInt())
        } else {
            ByteArray(0)
        }

        // Parse every lookup table entry
        val entryCount = rawOffsetTable.size / RES_ENTRY_SIZE
        val entries = ArrayList<LookupEntry>(entryCount)
        for (i in 0 until entryCount) {
            val base = i * RES_ENTRY_SIZE
            val rh = readResHdr(rawOffsetTable, base)
            val refCount = ByteBuffer.wrap(rawOffsetTable, base + 26, 4)
                .slice().order(ByteOrder.LITTLE_ENDIAN).int
            val hash = rawOffsetTable.copyOfRange(base + 30, base + 50)
            entries.add(
                LookupEntry(
                    origOffset = rh.offset,
                    size = rh.size,
                    flags = rh.flags,
                    originalSize = rh.originalSize,
                    refCount = refCount,
                    hash = hash
                )
            )
        }

        // Plan resource placement: keep metadata entries in Part 1 so Windows Setup reads them from install.swm
        val partResources = mutableMapOf<Int, MutableList<LookupEntry>>()
        val partSizes = mutableMapOf<Int, Long>()
        var currentPart = 1
        val reservedForPart1Tail = rawOffsetTable.size.toLong() + xmlBytes.size.toLong()

        // Pass A: Metadata entries always go into Part 1
        var part1Pos = HEADER_SIZE.toLong()
        val metadataEntries = entries.filter { (it.flags and RESHDR_FLAG_METADATA) != 0 }
        val dataEntries = entries.filter { (it.flags and RESHDR_FLAG_METADATA) == 0 }

        val part1List = partResources.getOrPut(1) { mutableListOf() }
        for (entry in metadataEntries) {
            entry.assignedPart = 1
            entry.assignedOffset = part1Pos
            part1Pos += entry.size
            part1List.add(entry)
        }

        // Pass B: Data entries fill Part 1 up to maxPartBytes (leaving room for OffsetTable + XML), then Part 2..N
        var cursor = part1Pos
        for (entry in dataEntries) {
            val tailReserve = if (currentPart == 1) reservedForPart1Tail else 0L
            val currentList = partResources.getOrPut(currentPart) { mutableListOf() }
            if (cursor + entry.size + tailReserve > maxPartBytes && currentList.isNotEmpty()) {
                partSizes[currentPart] = cursor
                currentPart++
                cursor = HEADER_SIZE.toLong()
            }
            val listForPart = partResources.getOrPut(currentPart) { mutableListOf() }
            entry.assignedPart = currentPart
            entry.assignedOffset = cursor
            cursor += entry.size
            listForPart.add(entry)
        }
        partSizes[currentPart] = cursor
        val totalParts = currentPart

        // Compute new Part 1 OffsetTable and XML positions
        val newOffsetTableOffset = partSizes[1] ?: HEADER_SIZE.toLong()
        val newXmlOffset = newOffsetTableOffset + rawOffsetTable.size.toLong()
        val part1TotalSize = newXmlOffset + xmlBytes.size.toLong()

        // Locate new BootMetadata offset if the original WIM had one
        val newBootMetaHdr = if (origBootMetaHdr.size > 0L) {
            val matched = entries.firstOrNull {
                it.origOffset == origBootMetaHdr.offset && it.size == origBootMetaHdr.size
            }
            if (matched != null) {
                origBootMetaHdr.copy(offset = matched.assignedOffset)
            } else {
                ResHdrDiskShort(0L, 0, 0L, 0L)
            }
        } else {
            ResHdrDiskShort(0L, 0, 0L, 0L)
        }

        // Rebuild updated OffsetTable with assignedPart & assignedOffset
        val updatedOffsetTable = ByteArray(rawOffsetTable.size)
        for ((idx, entry) in entries.withIndex()) {
            val base = idx * RES_ENTRY_SIZE
            writeResHdr(updatedOffsetTable, base, entry.size, entry.flags, entry.assignedOffset, entry.originalSize)
            val eb = ByteBuffer.wrap(updatedOffsetTable, base + 24, 6).slice().order(ByteOrder.LITTLE_ENDIAN)
            eb.putShort(entry.assignedPart.toShort())
            eb.putInt(entry.refCount)
            System.arraycopy(entry.hash, 0, updatedOffsetTable, base + 30, 20)
        }

        val partNames = mutableListOf<String>()
        var totalWrittenAll = 0L
        val buffer = ByteArray(chunkSize)

        for (partNum in 1..totalParts) {
            val name = partFileName(baseFileName, partNum)
            partNames.add(name)
            val partList = partResources[partNum].orEmpty()
            val expectedPartSize = if (partNum == 1) part1TotalSize else (partSizes[partNum] ?: HEADER_SIZE.toLong())

            val partHeader = header.copyOf()
            val ph = ByteBuffer.wrap(partHeader).order(ByteOrder.LITTLE_ENDIAN)
            ph.putInt(16, flags or WIM_HDR_FLAG_SPANNED)
            ph.putShort(40, partNum.toShort())
            ph.putShort(42, totalParts.toShort())
            // Zero out Integrity table (offset 124..147) since split parts invalidate original table
            partHeader.fill(0, 124, 148)

            if (partNum == 1) {
                writeResHdr(partHeader, 48, updatedOffsetTable.size.toLong(), origOffsetTableHdr.flags, newOffsetTableOffset, origOffsetTableHdr.originalSize)
                writeResHdr(partHeader, 72, xmlBytes.size.toLong(), origXmlHdr.flags, newXmlOffset, origXmlHdr.originalSize)
                writeResHdr(partHeader, 96, newBootMetaHdr.size, newBootMetaHdr.flags, newBootMetaHdr.offset, newBootMetaHdr.originalSize)
            } else {
                // Non-primary split parts leave lookup/xml/boot metadata headers and boot index zeroed
                partHeader.fill(0, 48, 124)
            }

            emitPart(name, expectedPartSize) { writeChunk ->
                writeChunk(partHeader, 0, partHeader.size)
                totalWrittenAll += partHeader.size
                onBytes?.invoke(partHeader.size.toLong())

                for (entry in partList) {
                    var pos = entry.origOffset
                    var rem = entry.size
                    while (rem > 0L) {
                        val want = minOf(buffer.size.toLong(), rem).toInt()
                        val read = source.readAt(pos, buffer, 0, want)
                        if (read <= 0) {
                            throw IOException("Unexpected EOF while splitting $baseFileName at offset $pos.")
                        }
                        writeChunk(buffer, 0, read)
                        pos += read
                        rem -= read
                        totalWrittenAll += read
                        onBytes?.invoke(read.toLong())
                    }
                }

                if (partNum == 1) {
                    writeChunk(updatedOffsetTable, 0, updatedOffsetTable.size)
                    totalWrittenAll += updatedOffsetTable.size
                    onBytes?.invoke(updatedOffsetTable.size.toLong())
                    if (xmlBytes.isNotEmpty()) {
                        writeChunk(xmlBytes, 0, xmlBytes.size)
                        totalWrittenAll += xmlBytes.size
                        onBytes?.invoke(xmlBytes.size.toLong())
                    }
                }
            }
        }

        return SplitSummary(
            totalParts = totalParts,
            partNames = partNames,
            totalBytesWritten = totalWrittenAll
        )
    }

    internal fun readResHdr(buf: ByteArray, offset: Int): ResHdrDiskShort {
        val b = ByteBuffer.wrap(buf, offset, 24).slice().order(ByteOrder.LITTLE_ENDIAN)
        val sizeAndFlags = b.long
        val size = sizeAndFlags and 0x00FF_FFFF_FFFF_FFFFL
        val flags = ((sizeAndFlags ushr 56) and 0xFFL).toInt()
        val fileOffset = b.long
        val originalSize = b.long
        return ResHdrDiskShort(size, flags, fileOffset, originalSize)
    }

    internal fun writeResHdr(buf: ByteArray, offset: Int, size: Long, flags: Int, fileOffset: Long, originalSize: Long) {
        val b = ByteBuffer.wrap(buf, offset, 24).slice().order(ByteOrder.LITTLE_ENDIAN)
        val sizeAndFlags = (size and 0x00FF_FFFF_FFFF_FFFFL) or ((flags.toLong() and 0xFFL) shl 56)
        b.putLong(sizeAndFlags)
        b.putLong(fileOffset)
        b.putLong(originalSize)
    }
}
