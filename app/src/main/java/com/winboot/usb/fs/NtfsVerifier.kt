package com.winboot.usb.fs

import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.usb.BlockAccess
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Post-write read-back verifier for Rufus-style NTFS + UEFI:NTFS dual-partition bootable USB drives
 * (and single-partition NTFS formatted drives).
 */
object NtfsVerifier {

    data class VerificationReport(
        val partitionValid: Boolean,
        val ntfsBootValid: Boolean,
        val uefiNtfsValid: Boolean,
        val usedBytes: Long,
        val checkedFiles: Map<String, Long>,
        val issues: List<String>
    ) {
        val isBootReady: Boolean
            get() = partitionValid && ntfsBootValid && uefiNtfsValid && issues.isEmpty()
    }

    fun verify(
        disk: BlockAccess,
        partitionScheme: PartitionScheme,
        mainPartition: GptWriter.GptPartition,
        uefiNtfsPartition: GptWriter.GptPartition?,
        uefiNtfsImage: ByteArray?,
        blockSize: Int,
        expectedBootFiles: Map<String, Long> = emptyMap(),
        minExpectedUsedBytes: Long = 0L,
        mountAndVerifyFiles: Boolean = true
    ): VerificationReport {
        val issues = mutableListOf<String>()

        // 1. Verify GPT or MBR partition table (and dual entries when UEFI:NTFS is present)
        val partitionValid = when (partitionScheme) {
            PartitionScheme.GPT -> verifyGpt(disk, uefiNtfsPartition != null, blockSize, issues)
            PartitionScheme.MBR -> verifyMbr(disk, uefiNtfsPartition != null, blockSize, issues)
        }

        // 2. Verify NTFS primary & backup boot sectors
        val ntfsBootValid = verifyNtfsBootSector(disk, mainPartition, blockSize, issues)

        // 3. Verify UEFI:NTFS helper partition when present
        val uefiNtfsValid = if (uefiNtfsPartition != null && uefiNtfsImage != null) {
            val err = UefiNtfsImage.verifyPartition(disk, uefiNtfsPartition, uefiNtfsImage, blockSize)
            if (err != null) {
                issues.add(err)
                false
            } else {
                true
            }
        } else {
            true
        }

        // 4. Mount NTFS read-only via libntfs-3g to verify exact boot file sizes & $Bitmap used space
        var usedBytes = 0L
        val checkedFiles = linkedMapOf<String, Long>()
        if (mountAndVerifyFiles && ntfsBootValid) {
            try {
                NtfsNative.openVolume(
                    disk = disk,
                    partitionStartLba = mainPartition.firstLba,
                    sectorCount = mainPartition.sectorCount,
                    blockSize = blockSize,
                    readOnly = true
                ).use { vol ->
                    usedBytes = vol.getUsedBytes().coerceAtLeast(0L)
                    if (minExpectedUsedBytes > 0L && usedBytes < minExpectedUsedBytes) {
                        issues.add(
                            "NTFS \$Bitmap reports only $usedBytes bytes used, expected at least $minExpectedUsedBytes bytes."
                        )
                    }
                    for ((relPath, expectedSize) in expectedBootFiles) {
                        val actualSize = vol.statFile(relPath)
                        if (actualSize < 0L) {
                            issues.add("Missing required file on NTFS USB: $relPath")
                        } else {
                            checkedFiles[relPath] = actualSize
                            if (expectedSize >= 0L && actualSize != expectedSize) {
                                issues.add(
                                    "Size mismatch for $relPath: USB has $actualSize bytes, expected $expectedSize bytes."
                                )
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                issues.add("NTFS read-back mount/verification failed: ${e.message}")
            }
        }

        return VerificationReport(
            partitionValid = partitionValid,
            ntfsBootValid = ntfsBootValid,
            uefiNtfsValid = uefiNtfsValid,
            usedBytes = usedBytes,
            checkedFiles = checkedFiles,
            issues = issues
        )
    }

    private fun verifyGpt(
        disk: BlockAccess,
        expectUefiNtfs: Boolean,
        blockSize: Int,
        issues: MutableList<String>
    ): Boolean {
        val hdr = disk.readBlocks(1L, 1, blockSize)
        val sig = String(hdr, 0, 8, Charsets.US_ASCII)
        val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val storedCrc = hb.getInt(16)
        val copy = hdr.copyOf()
        ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 0)
        val calcCrc = GptWriter.crc32(copy, 0, 92)
        if (sig != "EFI PART" || storedCrc != calcCrc) {
            issues.add("GPT primary header signature or CRC32 mismatch.")
            return false
        }
        val entriesLba = hb.getLong(72)
        val entryBytes = disk.readBlocks(entriesLba, 1, blockSize)
        val mainType = readGuidMixedEndian(entryBytes, 0)
        if (mainType != GptWriter.BASIC_DATA_TYPE_GUID) {
            issues.add("GPT partition 1 is not Microsoft Basic Data type.")
            return false
        }
        if (expectUefiNtfs) {
            val secondType = readGuidMixedEndian(entryBytes, GptWriter.PARTITION_ENTRY_SIZE)
            val secondAttrs = ByteBuffer.wrap(entryBytes, GptWriter.PARTITION_ENTRY_SIZE + 48, 8)
                .slice().order(ByteOrder.LITTLE_ENDIAN).long
            if (secondType != GptWriter.BASIC_DATA_TYPE_GUID) {
                issues.add("GPT UEFI:NTFS partition must use Microsoft Basic Data GUID (not ESP) for Windows Setup compatibility.")
                return false
            }
            if ((secondAttrs and GptWriter.GPT_ATTR_NO_DRIVE_LETTER) == 0L) {
                issues.add("GPT UEFI:NTFS partition is missing NO_DRIVE_LETTER attribute.")
                return false
            }
        }
        return true
    }

    private fun verifyMbr(
        disk: BlockAccess,
        expectUefiNtfs: Boolean,
        blockSize: Int,
        issues: MutableList<String>
    ): Boolean {
        val mbr = disk.readBlocks(0L, 1, blockSize)
        val sigOk = mbr[510] == 0x55.toByte() && mbr[511] == 0xAA.toByte()
        val p1Type = mbr[446 + 4]
        if (!sigOk || p1Type != 0x07.toByte()) {
            issues.add("MBR boot signature or NTFS partition type (0x07) mismatch.")
            return false
        }
        if (expectUefiNtfs) {
            val p2Type = mbr[446 + 16 + 4]
            if (p2Type != 0xEF.toByte()) {
                issues.add("MBR UEFI:NTFS partition type (0xEF) mismatch.")
                return false
            }
        }
        return true
    }

    private fun verifyNtfsBootSector(
        disk: BlockAccess,
        partition: GptWriter.GptPartition,
        blockSize: Int,
        issues: MutableList<String>
    ): Boolean {
        val boot = disk.readBlocks(partition.firstLba, 1, blockSize)
        val oem = String(boot, 3, 8, Charsets.US_ASCII)
        val sigOk = boot[510] == 0x55.toByte() && boot[511] == 0xAA.toByte()
        val bps = ByteBuffer.wrap(boot, 11, 2).slice().order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        if (!sigOk || oem != "NTFS    " || bps != blockSize) {
            issues.add("NTFS boot sector signature/OEM check failed (oem='$oem', bps=$bps).")
            return false
        }
        val backup = disk.readBlocks(partition.lastLba, 1, blockSize)
        if (!boot.contentEquals(backup)) {
            issues.add("NTFS backup boot sector does not match primary boot sector.")
            return false
        }
        return true
    }

    internal fun readGuidMixedEndian(data: ByteArray, offset: Int): UUID {
        val b = ByteBuffer.wrap(data, offset, 16).slice().order(ByteOrder.LITTLE_ENDIAN)
        val timeLow = b.int.toLong() and 0xFFFF_FFFFL
        val timeMid = b.short.toLong() and 0xFFFFL
        val timeHi = b.short.toLong() and 0xFFFFL
        val msb = (timeLow shl 32) or (timeMid shl 16) or timeHi
        var lsb = 0L
        for (i in 0 until 8) {
            lsb = (lsb shl 8) or (b.get().toLong() and 0xFFL)
        }
        return UUID(msb, lsb)
    }
}
