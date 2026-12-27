package com.winboot.usb.fs

import android.content.Context
import com.winboot.usb.usb.BlockAccess
import java.io.IOException

/**
 * Helper for loading, writing, and verifying Rufus's Microsoft-signed (Secure Boot compatible)
 * UEFI:NTFS bootloader partition image (`assets/uefi-ntfs.img`).
 */
object UefiNtfsImage {
    const val ASSET_NAME = "uefi-ntfs.img"
    const val DEFAULT_SIZE_BYTES = 1L * 1024L * 1024L // 1 MiB
    private const val WRITE_CHUNK_BYTES = 64 * 1024 // Safe 64 KB USB OTG batch

    fun load(context: Context): ByteArray {
        val bytes = context.assets.open(ASSET_NAME).use { it.readBytes() }
        if (!isValidImageHeader(bytes)) {
            throw IOException("Bundled $ASSET_NAME image is missing a valid UEFI:NTFS FAT boot sector.")
        }
        return bytes
    }

    fun isValidImageHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 512) return false
        if (bytes[510] != 0x55.toByte() || bytes[511] != 0xAA.toByte()) return false
        val label = String(bytes, 0x2B, 11, Charsets.US_ASCII)
        val fs = String(bytes, 0x36, 8, Charsets.US_ASCII)
        val hasExpectedLabel = label.startsWith("RUFUS_BOOT") || label.startsWith("UEFI_NTFS")
        val hasFatSig = fs.startsWith("FAT12") || fs.startsWith("FAT16") || fs.startsWith("FAT32")
        return hasExpectedLabel && hasFatSig
    }

    fun writeToPartition(
        disk: BlockAccess,
        partition: GptWriter.GptPartition,
        imageBytes: ByteArray,
        blockSize: Int
    ) {
        val capacityBytes = partition.sectorCount * blockSize.toLong()
        if (imageBytes.size.toLong() > capacityBytes) {
            throw IOException("UEFI:NTFS partition ($capacityBytes bytes) is smaller than $ASSET_NAME (${imageBytes.size} bytes).")
        }
        val chunkSize = (WRITE_CHUNK_BYTES / blockSize).coerceAtLeast(1) * blockSize
        var offset = 0
        var lba = partition.firstLba
        while (offset < imageBytes.size) {
            val remaining = imageBytes.size - offset
            val rawLen = minOf(chunkSize, remaining)
            val alignedLen = ((rawLen + blockSize - 1) / blockSize) * blockSize
            val chunk = ByteArray(alignedLen)
            System.arraycopy(imageBytes, offset, chunk, 0, rawLen)
            disk.writeBlocks(lba, chunk, blockSize)
            offset += rawLen
            lba += (alignedLen / blockSize).toLong()
        }
    }

    fun verifyPartition(
        disk: BlockAccess,
        partition: GptWriter.GptPartition,
        expectedImage: ByteArray,
        blockSize: Int
    ): String? {
        val boot = disk.readBlocks(partition.firstLba, 1, blockSize)
        if (!isValidImageHeader(boot)) {
            return "UEFI:NTFS partition boot sector signature/label check failed."
        }
        val expectedBoot = expectedImage.copyOf(blockSize)
        if (!boot.contentEquals(expectedBoot)) {
            return "UEFI:NTFS partition boot sector does not match bundled $ASSET_NAME."
        }
        // Check first 64 KB matches byte-for-byte
        val checkBytes = minOf(64 * 1024, expectedImage.size)
        val checkBlocks = checkBytes / blockSize
        if (checkBlocks > 0) {
            val readBack = disk.readBlocks(partition.firstLba, checkBlocks, blockSize)
            val expectedSlice = expectedImage.copyOf(checkBlocks * blockSize)
            if (!readBack.contentEquals(expectedSlice)) {
                return "UEFI:NTFS partition header data mismatch."
            }
        }
        return null
    }
}
