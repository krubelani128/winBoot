package com.winboot.usb.fs

import android.content.Context
import com.winboot.usb.usb.BlockAccess
import java.io.IOException

/**
 * Applies genuine open-source Rufus Legacy BIOS MBR (`mbr_rufus.bin`, 440 bytes)
 * and NTFS multi-sector `bootmgr` PBR boot code (`ntfs_pbr_0x0.bin` + `ntfs_pbr_0x54.bin`)
 * so MBR-formatted Windows NTFS drives boot on BOTH older Legacy BIOS PCs AND modern UEFI PCs (via UEFI:NTFS).
 */
data class LegacyBiosBootAssets(
    val mbrCode: ByteArray,
    val ntfsPbr0x0: ByteArray,
    val ntfsPbr0x54: ByteArray
)

object LegacyBiosBootCode {
    private const val ASSET_MBR = "mbr_rufus.bin"
    private const val ASSET_NTFS_0X0 = "ntfs_pbr_0x0.bin"
    private const val ASSET_NTFS_0X54 = "ntfs_pbr_0x54.bin"
    const val NTFS_BOOT_REGION_BYTES = 8192 // 16 × 512 B sectors

    fun load(context: Context): LegacyBiosBootAssets {
        val mbr = context.assets.open(ASSET_MBR).use { it.readBytes() }
        val pbr0 = context.assets.open(ASSET_NTFS_0X0).use { it.readBytes() }
        val pbr54 = context.assets.open(ASSET_NTFS_0X54).use { it.readBytes() }
        if (mbr.size != 440 || pbr0.size != 11 || 0x54 + pbr54.size > NTFS_BOOT_REGION_BYTES) {
            throw IOException("Invalid bundled Legacy BIOS boot assets.")
        }
        return LegacyBiosBootAssets(mbrCode = mbr, ntfsPbr0x0 = pbr0, ntfsPbr0x54 = pbr54)
    }

    /**
     * Patches the first 440 bytes of an MBR sector while preserving disk signature (0x1B8..0x1BB),
     * partition table (0x1BE..0x1FD), and boot signature (0x1FE..0x1FF).
     */
    fun patchMbr(mbr: ByteArray, assets: LegacyBiosBootAssets): ByteArray {
        require(mbr.size >= 512) { "MBR must be at least 512 bytes" }
        val out = mbr.copyOf()
        System.arraycopy(assets.mbrCode, 0, out, 0, minOf(440, assets.mbrCode.size))
        out[510] = 0x55
        out[511] = 0xAA.toByte()
        return out
    }

    /**
     * Patches the NTFS $Boot region (16 sectors = 8 KB) with Legacy BIOS bootmgr bootstrap code,
     * preserving the BPB (0x0B..0x53), ensuring 0x55AA at 510..511, and mirroring sector 0
     * to the NTFS backup boot sector at partition.lastLba so chkdsk/NtfsVerifier stay valid.
     */
    fun applyNtfsPbr(
        disk: BlockAccess,
        mainPartition: GptWriter.GptPartition,
        assets: LegacyBiosBootAssets,
        blockSize: Int
    ) {
        val bootSectors = ((NTFS_BOOT_REGION_BYTES + blockSize - 1) / blockSize).coerceAtLeast(1)
        val region = disk.readBlocks(mainPartition.firstLba, bootSectors, blockSize)
        if (String(region, 3, 8, Charsets.US_ASCII) != "NTFS    ") {
            throw IOException("Cannot install NTFS Legacy BIOS boot code: missing NTFS boot signature.")
        }
        System.arraycopy(assets.ntfsPbr0x0, 0, region, 0x00, assets.ntfsPbr0x0.size)
        System.arraycopy(assets.ntfsPbr0x54, 0, region, 0x54, assets.ntfsPbr0x54.size)
        region[510] = 0x55
        region[511] = 0xAA.toByte()

        disk.writeBlocks(mainPartition.firstLba, region, blockSize)
        // Keep backup NTFS boot sector identical to primary sector 0
        val primaryBootSector = region.copyOf(blockSize)
        disk.writeBlocks(mainPartition.lastLba, primaryBootSector, blockSize)
    }
}
