package com.winboot.usb.iso

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class IsoFileEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    internal val internalRef: Any
)

/**
 * Unified random-access reader for UDF 1.02 (Windows 10/11 ISOs) and ISO 9660 images.
 * Streams file contents in chunks so multi-gigabyte ISOs use minimal RAM.
 */
interface IsoReader {
    val filesystemType: String
    fun listAllEntries(): List<IsoFileEntry>
    fun streamFile(
        entry: IsoFileEntry,
        chunkSize: Int = 64 * 1024,
        onChunk: (buffer: ByteArray, offset: Int, length: Int) -> Unit
    )
    fun openFileSource(entry: IsoFileEntry): SeekableSource
}

object IsoExtractor {
    fun open(source: SeekableSource): IsoReader {
        UdfReader.tryOpen(source)?.let { return it }
        Iso9660Reader.tryOpen(source)?.let { return it }
        throw IOException("Unsupported ISO filesystem (neither UDF nor ISO 9660 could be parsed).")
    }
}

/**
 * Pure Kotlin UDF 1.02 (ECMA-167) reader for Windows 10/11 installation ISOs.
 */
class UdfReader private constructor(
    private val source: SeekableSource,
    private val blockSize: Int,
    private val partitionStartLba: Long,
    private val rootDirIcb: LongAd
) : IsoReader {

    override val filesystemType: String = "UDF"

    companion object {
        private const val SECTOR_SIZE = 2048
        private const val TAG_PRIMARY_VD = 1
        private const val TAG_ANCHOR_VDP = 2
        private const val TAG_PARTITION_DESC = 5
        private const val TAG_LOGICAL_VD = 6
        private const val TAG_TERMINATING_DESC = 8
        private const val TAG_FILE_SET_DESC = 256
        private const val TAG_FID = 257
        private const val TAG_FILE_ENTRY = 261
        private const val TAG_EXT_FILE_ENTRY = 266

        private const val FID_CHAR_DIR = 0x02
        private const val FID_CHAR_DELETED = 0x04
        private const val FID_CHAR_PARENT = 0x08

        fun tryOpen(source: SeekableSource): UdfReader? {
            val totalSectors = source.length / SECTOR_SIZE
            if (totalSectors < 260) return null

            val candidateAvdpSectors = listOf(256L, totalSectors - 257L, totalSectors - 1L)
            val avdpSector = candidateAvdpSectors.firstOrNull { sector ->
                if (sector < 0 || sector >= totalSectors) return@firstOrNull false
                val buf = ByteArray(SECTOR_SIZE)
                if (source.readAt(sector * SECTOR_SIZE, buf) < 24) return@firstOrNull false
                readTagId(buf, 0) == TAG_ANCHOR_VDP
            } ?: return null

            val avdp = source.readFullyAt(avdpSector * SECTOR_SIZE, SECTOR_SIZE)
            val avdpBuf = ByteBuffer.wrap(avdp).order(ByteOrder.LITTLE_ENDIAN)
            val mainVdsLen = avdpBuf.getInt(16).toLong() and 0xFFFF_FFFFL
            val mainVdsLoc = avdpBuf.getInt(20).toLong() and 0xFFFF_FFFFL
            val vdsCount = (mainVdsLen / SECTOR_SIZE).coerceIn(1L, 64L).toInt()

            var partitionStart = -1L
            var logicalBlockSize = SECTOR_SIZE
            var fsdLocation: LongAd? = null

            for (i in 0 until vdsCount) {
                val sec = source.readFullyAt((mainVdsLoc + i) * SECTOR_SIZE, SECTOR_SIZE)
                val tag = readTagId(sec, 0)
                if (tag == TAG_TERMINATING_DESC) break
                val buf = ByteBuffer.wrap(sec).order(ByteOrder.LITTLE_ENDIAN)
                when (tag) {
                    TAG_PARTITION_DESC -> {
                        partitionStart = buf.getInt(188).toLong() and 0xFFFF_FFFFL
                    }
                    TAG_LOGICAL_VD -> {
                        val lbs = buf.getInt(212)
                        if (lbs in 512..8192) logicalBlockSize = lbs
                        // Logical Volume Contents Use (16 bytes long_ad) at offset 248
                        fsdLocation = readLongAd(sec, 248)
                    }
                    TAG_PRIMARY_VD -> { /* informational */ }
                }
            }

            if (partitionStart < 0 || fsdLocation == null) return null

            val fsdOffset = (partitionStart + fsdLocation.lba) * logicalBlockSize
            if (fsdOffset + logicalBlockSize > source.length) return null
            val fsd = source.readFullyAt(fsdOffset, logicalBlockSize)
            if (readTagId(fsd, 0) != TAG_FILE_SET_DESC) return null

            // Root Directory ICB (long_ad) is at offset 400 in File Set Descriptor
            val rootIcb = readLongAd(fsd, 400)
            return UdfReader(source, logicalBlockSize, partitionStart, rootIcb)
        }

        private fun readTagId(buf: ByteArray, offset: Int): Int =
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or (buf[offset].toInt() and 0xFF)

        private fun readLongAd(buf: ByteArray, offset: Int): LongAd {
            val b = ByteBuffer.wrap(buf, offset, 16).slice().order(ByteOrder.LITTLE_ENDIAN)
            val rawLen = b.int
            val length = rawLen.toLong() and 0x3FFF_FFFFL
            val extentType = (rawLen ushr 30) and 0x3
            val lba = b.int.toLong() and 0xFFFF_FFFFL
            val partRef = b.short.toInt() and 0xFFFF
            return LongAd(length, lba, partRef, extentType)
        }

        internal fun decodeOstaUnicode(bytes: ByteArray, offset: Int, length: Int): String {
            if (length <= 0) return ""
            val compressionId = bytes[offset].toInt() and 0xFF
            return when (compressionId) {
                8 -> String(bytes, offset + 1, length - 1, Charsets.ISO_8859_1)
                16 -> String(bytes, offset + 1, length - 1, Charsets.UTF_16BE)
                else -> String(bytes, offset, length, Charsets.ISO_8859_1)
            }.trimEnd('\u0000')
        }
    }

    internal data class LongAd(
        val length: Long,
        val lba: Long,
        val partitionRef: Int = 0,
        val extentType: Int = 0
    )

    private data class FileEntryMeta(
        val infoLength: Long,
        val allocType: Int,
        val inlineData: ByteArray?,
        val extents: List<LongAd>
    )

    override fun listAllEntries(): List<IsoFileEntry> {
        val result = mutableListOf<IsoFileEntry>()
        walkDirectory(rootDirIcb, "", result)
        return result
    }

    override fun streamFile(
        entry: IsoFileEntry,
        chunkSize: Int,
        onChunk: (buffer: ByteArray, offset: Int, length: Int) -> Unit
    ) {
        val icb = entry.internalRef as LongAd
        val meta = readFileEntry(icb)
        streamFileMeta(meta, chunkSize, onChunk)
    }

    override fun openFileSource(entry: IsoFileEntry): SeekableSource {
        val icb = entry.internalRef as LongAd
        val meta = readFileEntry(icb)
        if (meta.allocType == 3) {
            return ByteArraySource(meta.inlineData ?: ByteArray(0))
        }
        val mappedExtents = mutableListOf<MappedExtent>()
        var logicalOffset = 0L
        var remaining = meta.infoLength
        for (ext in meta.extents) {
            if (remaining <= 0L) break
            val take = minOf(ext.length, remaining)
            mappedExtents.add(
                MappedExtent(
                    logicalStart = logicalOffset,
                    length = take,
                    physicalOffset = (partitionStartLba + ext.lba) * blockSize,
                    isSparseZero = ext.extentType == 1
                )
            )
            logicalOffset += take
            remaining -= take
        }
        return ExtentSeekableSource(source, meta.infoLength, mappedExtents)
    }

    private fun walkDirectory(dirIcb: LongAd, prefix: String, out: MutableList<IsoFileEntry>) {
        val meta = readFileEntry(dirIcb)
        val dirBytes = readAllBytes(meta)
        var pos = 0
        while (pos + 38 <= dirBytes.size) {
            val tag = readTagId(dirBytes, pos)
            if (tag != TAG_FID) break
            val b = ByteBuffer.wrap(dirBytes, pos, dirBytes.size - pos).slice().order(ByteOrder.LITTLE_ENDIAN)
            val characteristics = b.get(18).toInt() and 0xFF
            val lenFi = b.get(19).toInt() and 0xFF
            val icb = readLongAd(dirBytes, pos + 20)
            val lenIu = b.getShort(36).toInt() and 0xFFFF

            val nameOffset = pos + 38 + lenIu
            if (nameOffset + lenFi > dirBytes.size) break

            val isParent = (characteristics and FID_CHAR_PARENT) != 0
            val isDeleted = (characteristics and FID_CHAR_DELETED) != 0
            val isDir = (characteristics and FID_CHAR_DIR) != 0

            val fidSize = pad4(38 + lenIu + lenFi)
            pos += fidSize

            if (isParent || isDeleted || lenFi == 0) continue

            val name = decodeOstaUnicode(dirBytes, nameOffset, lenFi)
            if (name.isEmpty()) continue
            val fullPath = if (prefix.isEmpty()) name else "$prefix/$name"

            if (isDir) {
                out.add(IsoFileEntry(fullPath, name, true, 0L, icb))
                walkDirectory(icb, fullPath, out)
            } else {
                val childMeta = readFileEntry(icb)
                out.add(IsoFileEntry(fullPath, name, false, childMeta.infoLength, icb))
            }
        }
    }

    private fun readFileEntry(icb: LongAd): FileEntryMeta {
        val offset = (partitionStartLba + icb.lba) * blockSize
        val fe = source.readFullyAt(offset, blockSize)
        val tag = readTagId(fe, 0)
        val isExtended = tag == TAG_EXT_FILE_ENTRY
        if (tag != TAG_FILE_ENTRY && !isExtended) {
            throw IOException("Expected UDF File Entry (261/266) at LBA ${icb.lba}, got tag $tag.")
        }

        val b = ByteBuffer.wrap(fe).order(ByteOrder.LITTLE_ENDIAN)
        val icbFlags = b.getShort(34).toInt() and 0xFFFF
        val allocType = icbFlags and 0x07
        val infoLength = b.getLong(56)

        val lenEaOffset = if (isExtended) 208 else 168
        val lenAdOffset = if (isExtended) 212 else 172
        val baseAllocOffset = if (isExtended) 216 else 176

        val lenEa = b.getInt(lenEaOffset)
        val lenAd = b.getInt(lenAdOffset)
        val adStart = baseAllocOffset + lenEa

        if (adStart + lenAd > fe.size) {
            throw IOException("UDF allocation descriptor bounds exceed sector size at LBA ${icb.lba}.")
        }

        if (allocType == 3) {
            // Inline data inside the File Entry sector
            val inline = fe.copyOfRange(adStart, adStart + minOf(lenAd, infoLength.toInt()))
            return FileEntryMeta(infoLength, allocType, inline, emptyList())
        }

        val extents = mutableListOf<LongAd>()
        var pos = adStart
        val adEnd = adStart + lenAd
        when (allocType) {
            0 -> { // short_ad (8 bytes each)
                while (pos + 8 <= adEnd) {
                    val rawLen = b.getInt(pos)
                    val len = rawLen.toLong() and 0x3FFF_FFFFL
                    val type = (rawLen ushr 30) and 0x3
                    val lba = b.getInt(pos + 4).toLong() and 0xFFFF_FFFFL
                    if (len > 0) extents.add(LongAd(len, lba, 0, type))
                    pos += 8
                }
            }
            1 -> { // long_ad (16 bytes each)
                while (pos + 16 <= adEnd) {
                    val ad = readLongAd(fe, pos)
                    if (ad.length > 0) extents.add(ad)
                    pos += 16
                }
            }
            else -> throw IOException("Unsupported UDF allocation descriptor type: $allocType")
        }

        return FileEntryMeta(infoLength, allocType, null, extents)
    }

    private fun readAllBytes(meta: FileEntryMeta): ByteArray {
        val out = ByteArray(meta.infoLength.toInt())
        var cursor = 0
        streamFileMeta(meta, 32 * 1024) { buf, off, len ->
            val toCopy = minOf(len, out.size - cursor)
            if (toCopy > 0) {
                System.arraycopy(buf, off, out, cursor, toCopy)
                cursor += toCopy
            }
        }
        return out
    }

    private fun streamFileMeta(
        meta: FileEntryMeta,
        chunkSize: Int,
        onChunk: (buffer: ByteArray, offset: Int, length: Int) -> Unit
    ) {
        if (meta.allocType == 3) {
            val inline = meta.inlineData ?: return
            if (inline.isNotEmpty()) onChunk(inline, 0, inline.size)
            return
        }

        var remainingFileBytes = meta.infoLength
        val buffer = ByteArray(chunkSize)

        for (ext in meta.extents) {
            if (remainingFileBytes <= 0) break
            val toReadFromExtent = minOf(ext.length, remainingFileBytes)
            if (ext.extentType == 1) {
                // Unrecorded & allocated (sparse zeros)
                var zRem = toReadFromExtent
                buffer.fill(0)
                while (zRem > 0) {
                    val n = minOf(buffer.size.toLong(), zRem).toInt()
                    onChunk(buffer, 0, n)
                    zRem -= n
                    remainingFileBytes -= n
                }
                continue
            }

            var pos = (partitionStartLba + ext.lba) * blockSize
            var extRem = toReadFromExtent
            while (extRem > 0) {
                val want = minOf(buffer.size.toLong(), extRem).toInt()
                val read = source.readAt(pos, buffer, 0, want)
                if (read <= 0) {
                    throw IOException("Unexpected EOF while streaming UDF extent at LBA ${ext.lba}.")
                }
                onChunk(buffer, 0, read)
                pos += read
                extRem -= read
                remainingFileBytes -= read
            }
        }
    }

    private fun pad4(value: Int): Int = (value + 3) and 3.inv()
}

/**
 * Pure Kotlin ISO 9660 reader fallback for non-UDF ISOs.
 */
class Iso9660Reader private constructor(
    private val source: SeekableSource,
    private val blockSize: Int,
    private val rootDirLba: Long,
    private val rootDirSize: Long
) : IsoReader {

    override val filesystemType: String = "ISO9660"

    companion object {
        private const val SECTOR_SIZE = 2048

        fun tryOpen(source: SeekableSource): Iso9660Reader? {
            if (source.length < 17L * SECTOR_SIZE) return null
            val pvd = source.readFullyAt(16L * SECTOR_SIZE, SECTOR_SIZE)
            if (pvd[0].toInt() != 1) return null
            if (String(pvd, 1, 5, Charsets.US_ASCII) != "CD001") return null

            val b = ByteBuffer.wrap(pvd).order(ByteOrder.LITTLE_ENDIAN)
            val blockSize = (b.getShort(128).toInt() and 0xFFFF).takeIf { it > 0 } ?: SECTOR_SIZE
            // Root directory record starts at offset 156
            val rootLba = b.getInt(156 + 2).toLong() and 0xFFFF_FFFFL
            val rootSize = b.getInt(156 + 10).toLong() and 0xFFFF_FFFFL
            return Iso9660Reader(source, blockSize, rootLba, rootSize)
        }
    }

    private data class IsoExtent(val lba: Long, val size: Long)

    override fun listAllEntries(): List<IsoFileEntry> {
        val result = mutableListOf<IsoFileEntry>()
        walkDirectory(IsoExtent(rootDirLba, rootDirSize), "", result)
        return result
    }

    override fun streamFile(
        entry: IsoFileEntry,
        chunkSize: Int,
        onChunk: (buffer: ByteArray, offset: Int, length: Int) -> Unit
    ) {
        val ext = entry.internalRef as IsoExtent
        val buffer = ByteArray(chunkSize)
        var pos = ext.lba * blockSize
        var remaining = ext.size
        while (remaining > 0) {
            val want = minOf(buffer.size.toLong(), remaining).toInt()
            val read = source.readAt(pos, buffer, 0, want)
            if (read <= 0) throw IOException("Unexpected EOF streaming ISO9660 file '${entry.path}'.")
            onChunk(buffer, 0, read)
            pos += read
            remaining -= read
        }
    }

    override fun openFileSource(entry: IsoFileEntry): SeekableSource {
        val ext = entry.internalRef as IsoExtent
        return ExtentSeekableSource(
            backing = source,
            length = ext.size,
            extents = listOf(
                MappedExtent(
                    logicalStart = 0L,
                    length = ext.size,
                    physicalOffset = ext.lba * blockSize,
                    isSparseZero = false
                )
            )
        )
    }

    private fun walkDirectory(dir: IsoExtent, prefix: String, out: MutableList<IsoFileEntry>) {
        val data = source.readFullyAt(dir.lba * blockSize, dir.size.toInt())
        var pos = 0
        while (pos < data.size) {
            val recLen = data[pos].toInt() and 0xFF
            if (recLen == 0) {
                // Skip to next sector boundary
                val nextSector = ((pos / blockSize) + 1) * blockSize
                if (nextSector <= pos) break
                pos = nextSector
                continue
            }
            if (pos + recLen > data.size || recLen < 33) break
            val b = ByteBuffer.wrap(data, pos, recLen).slice().order(ByteOrder.LITTLE_ENDIAN)
            val extentLba = b.getInt(2).toLong() and 0xFFFF_FFFFL
            val extentSize = b.getInt(10).toLong() and 0xFFFF_FFFFL
            val flags = data[pos + 25].toInt() and 0xFF
            val idLen = data[pos + 32].toInt() and 0xFF
            val isDir = (flags and 0x02) != 0

            val rawId = if (idLen > 0 && pos + 33 + idLen <= data.size) {
                String(data, pos + 33, idLen, Charsets.ISO_8859_1)
            } else ""

            pos += recLen

            // Skip "." (0x00) and ".." (0x01)
            if (idLen == 1 && (rawId[0].code == 0 || rawId[0].code == 1)) continue
            val cleanName = rawId.substringBefore(';').trimEnd('.')
            if (cleanName.isEmpty()) continue
            val fullPath = if (prefix.isEmpty()) cleanName else "$prefix/$cleanName"
            val extent = IsoExtent(extentLba, extentSize)

            if (isDir) {
                out.add(IsoFileEntry(fullPath, cleanName, true, 0L, extent))
                walkDirectory(extent, fullPath, out)
            } else {
                out.add(IsoFileEntry(fullPath, cleanName, false, extentSize, extent))
            }
        }
    }
}

internal data class MappedExtent(
    val logicalStart: Long,
    val length: Long,
    val physicalOffset: Long,
    val isSparseZero: Boolean
)

/**
 * Zero-copy random-access view over a file spanning one or more extents inside an ISO.
 * Does NOT close [backing] when closed, because the caller owns the ISO source.
 */
internal class ExtentSeekableSource(
    private val backing: SeekableSource,
    override val length: Long,
    private val extents: List<MappedExtent>
) : SeekableSource {

    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
        if (count <= 0) return 0
        if (offset < 0L || offset >= length) return -1

        var totalRead = 0
        var curOffset = offset
        var curDst = dstOffset
        var remaining = minOf(count.toLong(), length - offset).toInt()

        while (remaining > 0) {
            val ext = extents.firstOrNull { curOffset >= it.logicalStart && curOffset < it.logicalStart + it.length }
                ?: break
            val inExt = curOffset - ext.logicalStart
            val avail = (ext.length - inExt).toInt()
            val want = minOf(remaining, avail)

            if (ext.isSparseZero) {
                buffer.fill(0, curDst, curDst + want)
                totalRead += want
                curOffset += want
                curDst += want
                remaining -= want
            } else {
                val read = backing.readAt(ext.physicalOffset + inExt, buffer, curDst, want)
                if (read <= 0) break
                totalRead += read
                curOffset += read
                curDst += read
                remaining -= read
            }
        }

        return if (totalRead == 0) -1 else totalRead
    }

    override fun close() {
        // Backing ISO source lifecycle is owned by caller.
    }
}
