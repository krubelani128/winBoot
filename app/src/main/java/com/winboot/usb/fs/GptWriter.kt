package com.winboot.usb.fs

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32

/**
 * Pure Kotlin GPT (GUID Partition Table) and Protective MBR layout generator.
 * Produces a single Microsoft Basic Data partition aligned to 1 MiB (LBA 2048 for 512 B blocks),
 * suitable for UEFI booting Windows 10/11 from a FAT32 volume.
 */
object GptWriter {

    // Microsoft Basic Data Partition Type GUID: EBD0A0A2-B9E5-4433-87C0-68B6B72699C7
    val BASIC_DATA_TYPE_GUID: UUID = UUID.fromString("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7")
    // Prevent Windows from assigning a drive letter to the tiny UEFI:NTFS helper partition
    const val GPT_ATTR_NO_DRIVE_LETTER: Long = Long.MIN_VALUE // 0x8000000000000000ULL

    const val PARTITION_ENTRY_SIZE = 128
    const val PARTITION_ENTRY_COUNT = 128
    const val ALIGN_BYTES = 1L * 1024L * 1024L // 1 MiB alignment

    data class GptPartition(
        val firstLba: Long,
        val lastLba: Long,
        val name: String,
        val typeGuid: UUID = BASIC_DATA_TYPE_GUID,
        val uniqueGuid: UUID = UUID.randomUUID(),
        val attributes: Long = 0L
    ) {
        val sectorCount: Long
            get() = lastLba - firstLba + 1L
    }

    data class GptLayout(
        val blockSize: Int,
        val totalBlocks: Long,
        val protectiveMbr: ByteArray,
        val primaryHeader: ByteArray,
        val primaryEntries: ByteArray,
        val backupEntries: ByteArray,
        val backupHeader: ByteArray,
        val primaryEntriesLba: Long,
        val backupEntriesLba: Long,
        val backupHeaderLba: Long,
        val partition: GptPartition,
        val secondaryPartition: GptPartition? = null
    )

    data class DualMbrLayout(
        val mbr: ByteArray,
        val mainPartition: GptPartition,
        val uefiNtfsPartition: GptPartition
    )

    fun buildSinglePartitionGpt(
        totalBlocks: Long,
        blockSize: Int = 512,
        partitionName: String = "WINBOOT",
        diskGuid: UUID = UUID.randomUUID(),
        partitionGuid: UUID = UUID.randomUUID()
    ): GptLayout {
        require(blockSize >= 512 && blockSize % 512 == 0) { "Unsupported block size: $blockSize" }
        val entryArrayBytes = PARTITION_ENTRY_SIZE * PARTITION_ENTRY_COUNT
        val entryArrayBlocks = (entryArrayBytes + blockSize - 1) / blockSize

        val primaryHeaderLba = 1L
        val primaryEntriesLba = 2L
        val backupHeaderLba = totalBlocks - 1L
        val backupEntriesLba = backupHeaderLba - entryArrayBlocks

        val alignBlocks = (ALIGN_BYTES / blockSize).coerceAtLeast(1L)
        val firstUsableLba = primaryEntriesLba + entryArrayBlocks
        val lastUsableLba = backupEntriesLba - 1L

        val startLba = alignUp(firstUsableLba, alignBlocks)
        require(startLba < lastUsableLba) { "USB drive is too small for a GPT partition layout." }

        val endLba = lastUsableLba
        val partition = GptPartition(
            firstLba = startLba,
            lastLba = endLba,
            name = partitionName.take(36),
            typeGuid = BASIC_DATA_TYPE_GUID,
            uniqueGuid = partitionGuid
        )

        val entries = ByteArray(entryArrayBlocks * blockSize)
        writePartitionEntry(entries, 0, partition)
        val entriesCrc = crc32(entries, 0, entryArrayBytes)

        val protectiveMbr = buildProtectiveMbr(totalBlocks, blockSize)
        val primaryHeader = buildHeader(
            blockSize = blockSize,
            myLba = primaryHeaderLba,
            alternateLba = backupHeaderLba,
            firstUsableLba = firstUsableLba,
            lastUsableLba = lastUsableLba,
            diskGuid = diskGuid,
            partitionEntriesLba = primaryEntriesLba,
            partitionEntriesCrc = entriesCrc
        )
        val backupHeader = buildHeader(
            blockSize = blockSize,
            myLba = backupHeaderLba,
            alternateLba = primaryHeaderLba,
            firstUsableLba = firstUsableLba,
            lastUsableLba = lastUsableLba,
            diskGuid = diskGuid,
            partitionEntriesLba = backupEntriesLba,
            partitionEntriesCrc = entriesCrc
        )

        return GptLayout(
            blockSize = blockSize,
            totalBlocks = totalBlocks,
            protectiveMbr = protectiveMbr,
            primaryHeader = primaryHeader,
            primaryEntries = entries,
            backupEntries = entries.copyOf(),
            backupHeader = backupHeader,
            primaryEntriesLba = primaryEntriesLba,
            backupEntriesLba = backupEntriesLba,
            backupHeaderLba = backupHeaderLba,
            partition = partition
        )
    }

    /**
     * Builds a Rufus-style dual-partition GPT layout:
     *  - Partition 1: Main NTFS Data partition (Microsoft Basic Data, 1 MiB aligned)
     *  - Partition 2: Small FAT UEFI:NTFS bootloader partition at the end of the disk
     *    (Microsoft Basic Data + NO_DRIVE_LETTER attribute so Windows Setup never sees 2 ESPs)
     */
    fun buildDualPartitionGptWithUefiNtfs(
        totalBlocks: Long,
        blockSize: Int = 512,
        mainPartitionName: String = "Main Data Partition",
        uefiNtfsSizeBytes: Long = ALIGN_BYTES,
        diskGuid: UUID = UUID.randomUUID(),
        mainGuid: UUID = UUID.randomUUID(),
        uefiNtfsGuid: UUID = UUID.randomUUID()
    ): GptLayout {
        require(blockSize >= 512 && blockSize % 512 == 0) { "Unsupported block size: $blockSize" }
        val entryArrayBytes = PARTITION_ENTRY_SIZE * PARTITION_ENTRY_COUNT
        val entryArrayBlocks = (entryArrayBytes + blockSize - 1) / blockSize

        val primaryHeaderLba = 1L
        val primaryEntriesLba = 2L
        val backupHeaderLba = totalBlocks - 1L
        val backupEntriesLba = backupHeaderLba - entryArrayBlocks

        val alignBlocks = (ALIGN_BYTES / blockSize).coerceAtLeast(1L)
        val firstUsableLba = primaryEntriesLba + entryArrayBlocks
        val lastUsableLba = backupEntriesLba - 1L

        val uefiBlocksRaw = (uefiNtfsSizeBytes + blockSize - 1L) / blockSize
        val uefiBlocks = alignUp(uefiBlocksRaw.coerceAtLeast(alignBlocks), alignBlocks)
        // Align UEFI:NTFS start downward to a 1 MiB boundary just below lastUsableLba
        val uefiStartLba = alignDown(lastUsableLba + 1L - uefiBlocks, alignBlocks)
        val uefiLastLba = (uefiStartLba + uefiBlocks - 1L).coerceAtMost(lastUsableLba)

        val mainStartLba = alignUp(firstUsableLba, alignBlocks)
        // Align main partition length to a 4 KB NTFS cluster boundary
        val clusterBlocks = (4096 / blockSize).coerceAtLeast(1)
        val mainLastRaw = uefiStartLba - 1L
        val mainCountAligned = alignDown((mainLastRaw - mainStartLba + 1L), clusterBlocks.toLong())
        val mainLastLba = mainStartLba + mainCountAligned - 1L

        require(mainStartLba < mainLastLba && mainLastLba < uefiStartLba && uefiStartLba <= uefiLastLba) {
            "USB drive is too small for NTFS + UEFI:NTFS dual-partition GPT layout."
        }

        val mainPartition = GptPartition(
            firstLba = mainStartLba,
            lastLba = mainLastLba,
            name = mainPartitionName.take(36),
            typeGuid = BASIC_DATA_TYPE_GUID,
            uniqueGuid = mainGuid,
            attributes = 0L
        )
        val uefiNtfsPartition = GptPartition(
            firstLba = uefiStartLba,
            lastLba = uefiLastLba,
            name = "UEFI:NTFS",
            typeGuid = BASIC_DATA_TYPE_GUID,
            uniqueGuid = uefiNtfsGuid,
            attributes = GPT_ATTR_NO_DRIVE_LETTER
        )

        val entries = ByteArray(entryArrayBlocks * blockSize)
        writePartitionEntry(entries, 0, mainPartition)
        writePartitionEntry(entries, PARTITION_ENTRY_SIZE, uefiNtfsPartition)
        val entriesCrc = crc32(entries, 0, entryArrayBytes)

        val protectiveMbr = buildProtectiveMbr(totalBlocks, blockSize)
        val primaryHeader = buildHeader(
            blockSize = blockSize,
            myLba = primaryHeaderLba,
            alternateLba = backupHeaderLba,
            firstUsableLba = firstUsableLba,
            lastUsableLba = lastUsableLba,
            diskGuid = diskGuid,
            partitionEntriesLba = primaryEntriesLba,
            partitionEntriesCrc = entriesCrc
        )
        val backupHeader = buildHeader(
            blockSize = blockSize,
            myLba = backupHeaderLba,
            alternateLba = primaryHeaderLba,
            firstUsableLba = firstUsableLba,
            lastUsableLba = lastUsableLba,
            diskGuid = diskGuid,
            partitionEntriesLba = backupEntriesLba,
            partitionEntriesCrc = entriesCrc
        )

        return GptLayout(
            blockSize = blockSize,
            totalBlocks = totalBlocks,
            protectiveMbr = protectiveMbr,
            primaryHeader = primaryHeader,
            primaryEntries = entries,
            backupEntries = entries.copyOf(),
            backupHeader = backupHeader,
            primaryEntriesLba = primaryEntriesLba,
            backupEntriesLba = backupEntriesLba,
            backupHeaderLba = backupHeaderLba,
            partition = mainPartition,
            secondaryPartition = uefiNtfsPartition
        )
    }

    /**
     * Builds a simple MBR partition table with one FAT32 LBA (0x0C) active partition.
     */
    fun buildSinglePartitionMbr(
        totalBlocks: Long,
        blockSize: Int = 512,
        partitionType: Byte = 0x0C // FAT32 LBA
    ): Pair<ByteArray, GptPartition> {
        val alignBlocks = (ALIGN_BYTES / blockSize).coerceAtLeast(1L)
        val startLba = alignBlocks
        val maxMbrBlocks = 0xFFFF_FFFFL
        val lastLba = (totalBlocks - 1L).coerceAtMost(maxMbrBlocks)
        require(startLba < lastLba) { "USB drive is too small for an MBR partition." }

        val sectorCount = lastLba - startLba + 1L
        val mbr = ByteArray(blockSize)
        val buf = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)

        // Disk signature (non-zero, required by Windows)
        buf.putInt(0x1B8, 0x57425553) // "WBUS"

        // Partition entry 0 at offset 446
        buf.position(446)
        buf.put(0x80.toByte()) // Bootable / active
        buf.put(0xFE.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte()) // CHS start
        buf.put(partitionType)
        buf.put(0xFE.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte()) // CHS end
        buf.putInt(startLba.toInt())
        buf.putInt(sectorCount.toInt())

        // Boot signature 0x55AA at 510..511
        mbr[510] = 0x55
        mbr[511] = 0xAA.toByte()

        val partition = GptPartition(firstLba = startLba, lastLba = lastLba, name = "MBR_FAT32")
        return mbr to partition
    }

    /**
     * Builds a Rufus-style dual-partition MBR layout:
     *  - Partition 1: Active NTFS (0x07), 1 MiB aligned
     *  - Partition 2: UEFI:NTFS FAT partition (0xEF) at the end of the disk
     */
    fun buildDualPartitionMbrWithUefiNtfs(
        totalBlocks: Long,
        blockSize: Int = 512,
        uefiNtfsSizeBytes: Long = ALIGN_BYTES,
        diskSignature: Int = 0x57425553 // "WBUS"
    ): DualMbrLayout {
        val alignBlocks = (ALIGN_BYTES / blockSize).coerceAtLeast(1L)
        val maxMbrBlocks = 0xFFFF_FFFFL
        val usableEnd = (totalBlocks - 1L).coerceAtMost(maxMbrBlocks)

        val uefiBlocksRaw = (uefiNtfsSizeBytes + blockSize - 1L) / blockSize
        val uefiBlocks = alignUp(uefiBlocksRaw.coerceAtLeast(alignBlocks), alignBlocks)
        val uefiStartLba = alignDown(usableEnd + 1L - uefiBlocks, alignBlocks)
        val uefiLastLba = (uefiStartLba + uefiBlocks - 1L).coerceAtMost(usableEnd)

        val mainStartLba = alignBlocks
        val clusterBlocks = (4096 / blockSize).coerceAtLeast(1)
        val mainCountAligned = alignDown((uefiStartLba - mainStartLba), clusterBlocks.toLong())
        val mainLastLba = mainStartLba + mainCountAligned - 1L

        require(mainStartLba < mainLastLba && mainLastLba < uefiStartLba && uefiStartLba <= uefiLastLba) {
            "USB drive is too small for NTFS + UEFI:NTFS dual-partition MBR layout."
        }

        val mbr = ByteArray(blockSize)
        val buf = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x1B8, diskSignature)

        // Entry 0: NTFS (0x07), active
        buf.position(446)
        buf.put(0x80.toByte())
        buf.put(0xFE.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte())
        buf.put(0x07.toByte()) // HPFS/NTFS/exFAT
        buf.put(0xFE.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte())
        buf.putInt(mainStartLba.toInt())
        buf.putInt((mainLastLba - mainStartLba + 1L).toInt())

        // Entry 1: UEFI:NTFS (0xEF, matching Rufus)
        buf.position(446 + 16)
        buf.put(0x00.toByte())
        buf.put(0xFE.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte())
        buf.put(0xEF.toByte()) // EFI / UEFI:NTFS
        buf.put(0xFE.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte())
        buf.putInt(uefiStartLba.toInt())
        buf.putInt((uefiLastLba - uefiStartLba + 1L).toInt())

        mbr[510] = 0x55
        mbr[511] = 0xAA.toByte()

        return DualMbrLayout(
            mbr = mbr,
            mainPartition = GptPartition(firstLba = mainStartLba, lastLba = mainLastLba, name = "MBR_NTFS"),
            uefiNtfsPartition = GptPartition(firstLba = uefiStartLba, lastLba = uefiLastLba, name = "UEFI:NTFS")
        )
    }

    private fun buildProtectiveMbr(totalBlocks: Long, blockSize: Int): ByteArray {
        val mbr = ByteArray(blockSize)
        val buf = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        val protectedSectors = (totalBlocks - 1L).coerceAtMost(0xFFFF_FFFFL)

        buf.position(446)
        buf.put(0x00) // Non-bootable
        buf.put(0x00); buf.put(0x02); buf.put(0x00) // Start CHS
        buf.put(0xEE.toByte()) // Protective GPT type
        buf.put(0xFF.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte()) // End CHS
        buf.putInt(1) // Start LBA = 1
        buf.putInt(protectedSectors.toInt())

        mbr[510] = 0x55
        mbr[511] = 0xAA.toByte()
        return mbr
    }

    private fun buildHeader(
        blockSize: Int,
        myLba: Long,
        alternateLba: Long,
        firstUsableLba: Long,
        lastUsableLba: Long,
        diskGuid: UUID,
        partitionEntriesLba: Long,
        partitionEntriesCrc: Int
    ): ByteArray {
        val header = ByteArray(blockSize)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)

        buf.put("EFI PART".toByteArray(Charsets.US_ASCII)) // Offset 0
        buf.putInt(0x00010000) // Revision 1.0 (offset 8)
        buf.putInt(92) // Header size (offset 12)
        buf.putInt(0) // Header CRC32 placeholder (offset 16)
        buf.putInt(0) // Reserved (offset 20)
        buf.putLong(myLba) // CurrentLBA (offset 24)
        buf.putLong(alternateLba) // BackupLBA (offset 32)
        buf.putLong(firstUsableLba) // FirstUsableLBA (offset 40)
        buf.putLong(lastUsableLba) // LastUsableLBA (offset 48)
        putGuidMixedEndian(buf, diskGuid) // DiskGUID (offset 56)
        buf.putLong(partitionEntriesLba) // PartitionEntryLBA (offset 72)
        buf.putInt(PARTITION_ENTRY_COUNT) // NumberOfPartitionEntries (offset 80)
        buf.putInt(PARTITION_ENTRY_SIZE) // SizeOfPartitionEntry (offset 84)
        buf.putInt(partitionEntriesCrc) // PartitionEntryArrayCRC32 (offset 88)

        val headerCrc = crc32(header, 0, 92)
        buf.putInt(16, headerCrc)
        return header
    }

    private fun writePartitionEntry(target: ByteArray, offset: Int, partition: GptPartition) {
        val buf = ByteBuffer.wrap(target, offset, PARTITION_ENTRY_SIZE).slice().order(ByteOrder.LITTLE_ENDIAN)
        putGuidMixedEndian(buf, partition.typeGuid) // Offset 0..15
        putGuidMixedEndian(buf, partition.uniqueGuid) // Offset 16..31
        buf.putLong(partition.firstLba) // Offset 32..39
        buf.putLong(partition.lastLba) // Offset 40..47
        buf.putLong(partition.attributes) // Attributes (offset 48..55)
        // UTF-16LE partition name (max 36 chars = 72 bytes, offset 56..127)
        val nameChars = partition.name.take(36).toCharArray()
        for (ch in nameChars) {
            buf.putShort(ch.code.toShort())
        }
    }

    /**
     * UEFI/GPT stores the first three GUID components in little-endian order
     * and the final eight bytes in big-endian order.
     */
    internal fun putGuidMixedEndian(buf: ByteBuffer, guid: UUID) {
        val msb = guid.mostSignificantBits
        val lsb = guid.leastSignificantBits
        val timeLow = ((msb ushr 32) and 0xFFFF_FFFFL).toInt()
        val timeMid = ((msb ushr 16) and 0xFFFFL).toShort()
        val timeHiAndVer = (msb and 0xFFFFL).toShort()
        buf.putInt(timeLow)
        buf.putShort(timeMid)
        buf.putShort(timeHiAndVer)
        for (shift in 56 downTo 0 step 8) {
            buf.put(((lsb ushr shift) and 0xFFL).toByte())
        }
    }

    internal fun crc32(data: ByteArray, offset: Int, length: Int): Int {
        val crc = CRC32()
        crc.update(data, offset, length)
        return crc.value.toInt()
    }

    private fun alignUp(value: Long, alignment: Long): Long {
        val rem = value % alignment
        return if (rem == 0L) value else value + (alignment - rem)
    }

    private fun alignDown(value: Long, alignment: Long): Long {
        val rem = value % alignment
        return if (rem == 0L) value else value - rem
    }
}
