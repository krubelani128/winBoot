package com.winboot.usb.fs

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin FAT32 volume formatter.
 * Generates the Boot Sector (BPB), FSInfo, Backup Boot Sector, initial FAT tables,
 * and root directory cluster (with optional volume label entry).
 */
object Fat32Formatter {

    const val RESERVED_SECTORS = 32
    const val NUM_FATS = 2
    const val ROOT_CLUSTER = 2
    const val FS_INFO_SECTOR = 1
    const val BACKUP_BOOT_SECTOR = 6

    data class Fat32Layout(
        val blockSize: Int,
        val partitionSectorCount: Long,
        val sectorsPerCluster: Int,
        val fatSizeSectors: Int,
        val dataStartSector: Long,
        val totalClusters: Long,
        val volumeLabel: String,
        val bootSector: ByteArray,
        val fsInfoSector: ByteArray,
        val initialFatBlock: ByteArray,
        val rootDirCluster: ByteArray
    )

    fun sanitizeVolumeLabel(raw: String): String {
        val cleaned = raw
            .uppercase()
            .filter { it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' || it == ' ' }
            .trim()
            .take(11)
        return cleaned.ifBlank { "WINBOOT" }
    }

    fun chooseSectorsPerCluster(partitionBytes: Long, blockSize: Int = 512): Int {
        val gb = 1024L * 1024L * 1024L
        val targetClusterBytes = when {
            partitionBytes <= 512L * 1024L * 1024L -> 4 * 1024
            partitionBytes <= 8L * gb -> 4 * 1024
            partitionBytes <= 16L * gb -> 8 * 1024
            partitionBytes <= 32L * gb -> 16 * 1024
            else -> 32 * 1024
        }
        return (targetClusterBytes / blockSize).coerceIn(1, 128)
    }

    fun buildVolume(
        partitionSectorCount: Long,
        volumeLabel: String = "WINBOOT",
        blockSize: Int = 512,
        hiddenSectors: Long = 2048L,
        volumeSerial: Int = 0x5742_4F54 // "WBOT"
    ): Fat32Layout {
        require(blockSize >= 512 && blockSize % 512 == 0) { "Unsupported block size: $blockSize" }
        val safeLabel = sanitizeVolumeLabel(volumeLabel)
        val paddedLabel = safeLabel.padEnd(11, ' ').toByteArray(Charsets.US_ASCII)

        val partitionBytes = partitionSectorCount * blockSize.toLong()
        val sectorsPerCluster = chooseSectorsPerCluster(partitionBytes, blockSize)

        // Microsoft FAT32 formula for sectors per FAT
        val tmpVal1 = partitionSectorCount - RESERVED_SECTORS
        val tmpVal2 = (256L * sectorsPerCluster + NUM_FATS) / 2L
        val fatSizeSectors = ((tmpVal1 + tmpVal2 - 1L) / tmpVal2).toInt().coerceAtLeast(1)

        val dataStartSector = RESERVED_SECTORS.toLong() + NUM_FATS.toLong() * fatSizeSectors.toLong()
        val dataSectors = (partitionSectorCount - dataStartSector).coerceAtLeast(0L)
        val totalClusters = dataSectors / sectorsPerCluster

        // 1. Boot Sector (BPB)
        val boot = ByteArray(blockSize)
        val b = ByteBuffer.wrap(boot).order(ByteOrder.LITTLE_ENDIAN)
        // Jump instruction (EB 58 90)
        b.put(0xEB.toByte()); b.put(0x58); b.put(0x90.toByte())
        // OEM Name (offset 3..10)
        b.put("MSDOS5.0".toByteArray(Charsets.US_ASCII))
        b.putShort(blockSize.toShort()) // BytesPerSec (11)
        b.put(sectorsPerCluster.toByte()) // SecPerClus (13)
        b.putShort(RESERVED_SECTORS.toShort()) // RsvdSecCnt (14)
        b.put(NUM_FATS.toByte()) // NumFATs (16)
        b.putShort(0) // RootEntCnt = 0 for FAT32 (17)
        b.putShort(0) // TotSec16 = 0 for FAT32 (19)
        b.put(0xF8.toByte()) // Media = fixed/removable disk (21)
        b.putShort(0) // FATSz16 = 0 (22)
        b.putShort(63) // SecPerTrk (24)
        b.putShort(255) // NumHeads (26)
        b.putInt(hiddenSectors.toInt()) // HiddSec (28)
        b.putInt(partitionSectorCount.toInt()) // TotSec32 (32)

        // FAT32 Extended BPB
        b.putInt(fatSizeSectors) // FATSz32 (36)
        b.putShort(0) // ExtFlags (40)
        b.putShort(0) // FSVer (42)
        b.putInt(ROOT_CLUSTER) // RootClus (44)
        b.putShort(FS_INFO_SECTOR.toShort()) // FSInfo (48)
        b.putShort(BACKUP_BOOT_SECTOR.toShort()) // BkBootSec (50)
        // Reserved 12 bytes (52..63) already zero
        b.position(64)
        b.put(0x80.toByte()) // DrvNum (64)
        b.put(0) // Reserved1 (65)
        b.put(0x29) // BootSig (66)
        b.putInt(volumeSerial) // VolID (67)
        b.put(paddedLabel) // VolLab 11 bytes (71..81)
        b.put("FAT32   ".toByteArray(Charsets.US_ASCII)) // FilSysType (82..89)
        boot[510] = 0x55
        boot[511] = 0xAA.toByte()

        // 2. FSInfo sector
        val fsInfo = ByteArray(blockSize)
        val f = ByteBuffer.wrap(fsInfo).order(ByteOrder.LITTLE_ENDIAN)
        f.putInt(0x41615252) // LeadSig (0)
        f.position(484)
        f.putInt(0x61417272) // StrucSig (484)
        f.putInt((totalClusters - 1L).coerceAtLeast(0L).toInt()) // Free_Count (488)
        f.putInt(3) // Nxt_Free cluster (492)
        f.position(508)
        f.putInt(0xAA550000.toInt()) // TrailSig (508)

        // 3. First sector of each FAT table
        val initialFat = ByteArray(blockSize)
        val fatBuf = ByteBuffer.wrap(initialFat).order(ByteOrder.LITTLE_ENDIAN)
        fatBuf.putInt(0x0FFFFFF8) // Entry 0: media descriptor
        fatBuf.putInt(0x0FFFFFFF) // Entry 1: EOC / clean shutdown
        fatBuf.putInt(0x0FFFFFFF) // Entry 2: Root directory EOC

        // 4. Root directory cluster containing a volume label entry (attr = 0x08)
        val rootDir = ByteArray(sectorsPerCluster * blockSize)
        paddedLabel.copyInto(rootDir, destinationOffset = 0)
        rootDir[11] = 0x08 // ATTR_VOLUME_ID

        return Fat32Layout(
            blockSize = blockSize,
            partitionSectorCount = partitionSectorCount,
            sectorsPerCluster = sectorsPerCluster,
            fatSizeSectors = fatSizeSectors,
            dataStartSector = dataStartSector,
            totalClusters = totalClusters,
            volumeLabel = safeLabel,
            bootSector = boot,
            fsInfoSector = fsInfo,
            initialFatBlock = initialFat,
            rootDirCluster = rootDir
        )
    }
}
