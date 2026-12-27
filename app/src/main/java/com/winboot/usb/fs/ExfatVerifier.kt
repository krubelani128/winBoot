package com.winboot.usb.fs

import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.usb.BlockAccess
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Post-write read-back verifier for exFAT formatted USB drives.
 */
object ExfatVerifier {

    data class VerificationReport(
        val partitionValid: Boolean,
        val bootValid: Boolean,
        val backupMatches: Boolean,
        val rootEntriesValid: Boolean,
        val issues: List<String>
    ) {
        val isValid: Boolean
            get() = partitionValid && bootValid && backupMatches && rootEntriesValid && issues.isEmpty()
    }

    fun verify(
        disk: BlockAccess,
        partitionScheme: PartitionScheme,
        partitionStartLba: Long,
        layout: ExfatFormatter.ExfatLayout
    ): VerificationReport {
        val issues = mutableListOf<String>()
        val bs = layout.blockSize

        val partitionValid = when (partitionScheme) {
            PartitionScheme.GPT -> {
                val hdr = disk.readBlocks(1L, 1, bs)
                val sig = String(hdr, 0, 8, Charsets.US_ASCII)
                val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                val storedCrc = hb.getInt(16)
                val copy = hdr.copyOf()
                ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 0)
                val ok = sig == "EFI PART" && storedCrc == GptWriter.crc32(copy, 0, 92)
                if (!ok) issues.add("GPT primary header signature or CRC32 mismatch.")
                ok
            }
            PartitionScheme.MBR -> {
                val mbr = disk.readBlocks(0L, 1, bs)
                val ok = mbr[510] == 0x55.toByte() && mbr[511] == 0xAA.toByte() && mbr[446 + 4] == 0x07.toByte()
                if (!ok) issues.add("MBR boot signature or exFAT partition type (0x07) mismatch.")
                ok
            }
        }

        val mainRegion = disk.readBlocks(partitionStartLba, ExfatFormatter.MAIN_BOOT_REGION_SECTORS, bs)
        val backupRegion = disk.readBlocks(
            partitionStartLba + ExfatFormatter.BACKUP_BOOT_REGION_OFFSET,
            ExfatFormatter.MAIN_BOOT_REGION_SECTORS,
            bs
        )

        val oem = String(mainRegion, 3, 8, Charsets.US_ASCII)
        val sigOk = mainRegion[510] == 0x55.toByte() && mainRegion[511] == 0xAA.toByte()
        val expectedChecksum = ExfatFormatter.computeBootChecksum(mainRegion, 11 * bs)
        val storedChecksum = ByteBuffer.wrap(mainRegion, 11 * bs, 4).slice().order(ByteOrder.LITTLE_ENDIAN).int
        val bootValid = sigOk && oem == "EXFAT   " && storedChecksum == expectedChecksum
        if (!bootValid) {
            issues.add("exFAT boot sector or boot checksum mismatch (oem='$oem').")
        }

        val backupMatches = mainRegion.contentEquals(backupRegion)
        if (!backupMatches) {
            issues.add("exFAT backup boot region does not match main boot region.")
        }

        val rootLba = partitionStartLba +
            layout.clusterHeapOffsetSectors.toLong() +
            (layout.rootFirstCluster - 2).toLong() * layout.sectorsPerCluster.toLong()
        val root = disk.readBlocks(rootLba, layout.sectorsPerCluster, bs)
        val hasLabel = root[0] == 0x83.toByte()
        val hasBitmap = root[32] == 0x81.toByte()
        val hasUpcase = root[64] == 0x82.toByte()
        val upcaseSumStored = ByteBuffer.wrap(root, 64 + 4, 4).slice().order(ByteOrder.LITTLE_ENDIAN).int
        val rootEntriesValid = hasLabel && hasBitmap && hasUpcase && upcaseSumStored == layout.upcaseChecksum
        if (!rootEntriesValid) {
            issues.add("exFAT root directory entries (label/bitmap/up-case) validation failed.")
        }

        return VerificationReport(
            partitionValid = partitionValid,
            bootValid = bootValid,
            backupMatches = backupMatches,
            rootEntriesValid = rootEntriesValid,
            issues = issues
        )
    }
}
