package com.winboot.usb

import com.winboot.usb.fs.GptWriter
import com.winboot.usb.fs.NtfsNative
import com.winboot.usb.fs.NtfsVerifier
import com.winboot.usb.fs.UefiNtfsImage
import com.winboot.usb.iso.IsoFileEntry
import com.winboot.usb.iso.IsoInspector
import com.winboot.usb.model.BootMode
import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.usb.BlockAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RufusDualPartitionAndPreflightTest {

    private class SparseMemoryDisk(private val blockSize: Int = 512) : BlockAccess {
        private val sectors = HashMap<Long, ByteArray>()

        override fun readBlocks(lba: Long, blockCount: Int, blockSize: Int): ByteArray {
            val out = ByteArray(blockCount * blockSize)
            for (i in 0 until blockCount) {
                val sec = sectors[lba + i]
                if (sec != null) {
                    System.arraycopy(sec, 0, out, i * blockSize, blockSize)
                }
            }
            return out
        }

        override fun writeBlocks(lba: Long, data: ByteArray, blockSize: Int) {
            val count = data.size / blockSize
            for (i in 0 until count) {
                val sec = ByteArray(blockSize)
                System.arraycopy(data, i * blockSize, sec, 0, blockSize)
                sectors[lba + i] = sec
            }
        }
    }

    private fun fakeNtfsBootSector(blockSize: Int = 512): ByteArray {
        val boot = ByteArray(blockSize)
        "NTFS    ".toByteArray(Charsets.US_ASCII).copyInto(boot, 3)
        ByteBuffer.wrap(boot, 11, 2).slice().order(ByteOrder.LITTLE_ENDIAN).putShort(blockSize.toShort())
        boot[13] = 8 // 4 KB clusters
        boot[510] = 0x55
        boot[511] = 0xAA.toByte()
        return boot
    }

    private fun loadBundledUefiNtfsImage(): ByteArray {
        val candidates = listOf(
            File("src/main/assets/uefi-ntfs.img"),
            File("app/src/main/assets/uefi-ntfs.img")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Bundled uefi-ntfs.img not found from ${File(".").absolutePath}")
        return file.readBytes()
    }

    @Test
    fun bundledUefiNtfsImageHasValidFatHeader() {
        val img = loadBundledUefiNtfsImage()
        assertEquals(1024 * 1024, img.size)
        assertTrue(UefiNtfsImage.isValidImageHeader(img))
    }

    @Test
    fun dualPartitionGptMatchesRufusSpecAndPassesVerifier() {
        val blockSize = 512
        val totalBlocks = 65536L // 32 MiB test layout
        val uefiImg = loadBundledUefiNtfsImage()

        val gpt = GptWriter.buildDualPartitionGptWithUefiNtfs(
            totalBlocks = totalBlocks,
            blockSize = blockSize,
            mainPartitionName = "Main Data Partition",
            uefiNtfsSizeBytes = uefiImg.size.toLong()
        )
        val helper = gpt.secondaryPartition
        assertNotNull(helper)
        helper!!

        // Alignment & non-overlap checks
        assertEquals(0L, gpt.partition.firstLba % 2048L)
        assertEquals(0L, gpt.partition.sectorCount % 8L) // 4 KB cluster aligned
        assertTrue(gpt.partition.lastLba < helper.firstLba)
        assertEquals(0L, helper.firstLba % 2048L)
        assertEquals(GptWriter.BASIC_DATA_TYPE_GUID, helper.typeGuid) // Must NOT be ESP
        assertTrue((helper.attributes and GptWriter.GPT_ATTR_NO_DRIVE_LETTER) != 0L)

        // Write to sparse disk + fake NTFS boot/backup + real uefi-ntfs.img
        val disk = SparseMemoryDisk(blockSize)
        disk.writeBlocks(0L, gpt.protectiveMbr, blockSize)
        disk.writeBlocks(1L, gpt.primaryHeader, blockSize)
        disk.writeBlocks(gpt.primaryEntriesLba, gpt.primaryEntries, blockSize)
        disk.writeBlocks(gpt.backupEntriesLba, gpt.backupEntries, blockSize)
        disk.writeBlocks(gpt.backupHeaderLba, gpt.backupHeader, blockSize)

        val ntfsBoot = fakeNtfsBootSector(blockSize)
        disk.writeBlocks(gpt.partition.firstLba, ntfsBoot, blockSize)
        disk.writeBlocks(gpt.partition.lastLba, ntfsBoot, blockSize)
        UefiNtfsImage.writeToPartition(disk, helper, uefiImg, blockSize)

        assertNull(UefiNtfsImage.verifyPartition(disk, helper, uefiImg, blockSize))

        val okReport = NtfsVerifier.verify(
            disk = disk,
            partitionScheme = PartitionScheme.GPT,
            mainPartition = gpt.partition,
            uefiNtfsPartition = helper,
            uefiNtfsImage = uefiImg,
            blockSize = blockSize,
            mountAndVerifyFiles = false
        )
        assertTrue("Expected GPT NTFS+UEFI:NTFS valid, issues=${okReport.issues}", okReport.isBootReady)

        // Corrupt backup NTFS boot sector -> verifier must reject
        val badBoot = ntfsBoot.copyOf().apply { this[10] = 0x7F }
        disk.writeBlocks(gpt.partition.lastLba, badBoot, blockSize)
        val badReport = NtfsVerifier.verify(
            disk = disk,
            partitionScheme = PartitionScheme.GPT,
            mainPartition = gpt.partition,
            uefiNtfsPartition = helper,
            uefiNtfsImage = uefiImg,
            blockSize = blockSize,
            mountAndVerifyFiles = false
        )
        assertFalse(badReport.isBootReady)
        assertTrue(badReport.issues.any { it.contains("backup boot sector", ignoreCase = true) })
    }

    @Test
    fun dualPartitionMbrMatchesRufusSpecAndPassesVerifier() {
        val blockSize = 512
        val totalBlocks = 65536L
        val uefiImg = loadBundledUefiNtfsImage()

        val dual = GptWriter.buildDualPartitionMbrWithUefiNtfs(
            totalBlocks = totalBlocks,
            blockSize = blockSize,
            uefiNtfsSizeBytes = uefiImg.size.toLong()
        )
        assertEquals(0x07.toByte(), dual.mbr[446 + 4])
        assertEquals(0x80.toByte(), dual.mbr[446])
        assertEquals(0xEF.toByte(), dual.mbr[446 + 16 + 4])
        assertTrue(dual.mainPartition.lastLba < dual.uefiNtfsPartition.firstLba)

        val disk = SparseMemoryDisk(blockSize)
        disk.writeBlocks(0L, dual.mbr, blockSize)
        val ntfsBoot = fakeNtfsBootSector(blockSize)
        disk.writeBlocks(dual.mainPartition.firstLba, ntfsBoot, blockSize)
        disk.writeBlocks(dual.mainPartition.lastLba, ntfsBoot, blockSize)
        UefiNtfsImage.writeToPartition(disk, dual.uefiNtfsPartition, uefiImg, blockSize)

        val report = NtfsVerifier.verify(
            disk = disk,
            partitionScheme = PartitionScheme.MBR,
            mainPartition = dual.mainPartition,
            uefiNtfsPartition = dual.uefiNtfsPartition,
            uefiNtfsImage = uefiImg,
            blockSize = blockSize,
            mountAndVerifyFiles = false
        )
        assertTrue("Expected MBR NTFS+UEFI:NTFS valid, issues=${report.issues}", report.isBootReady)
    }

    @Test
    fun preflightDetectsCustomWin10EsdAndRoutesToNtfsUefiNtfs() {
        val entries = listOf(
            IsoFileEntry("sources", "sources", true, 0L, Unit),
            IsoFileEntry("efi/boot/bootx64.efi", "bootx64.efi", false, 1_500_000L, Unit),
            IsoFileEntry("setup.exe", "setup.exe", false, 90_000L, Unit),
            IsoFileEntry("sources/boot.wim", "boot.wim", false, 520_000_000L, Unit),
            IsoFileEntry("sources/install.esd", "install.esd", false, 5_240_000_000L, Unit) // 4.88 GB
        )
        val preflight = IsoInspector.analyzeEntries(entries, isoExceedsFat32 = true)
        assertTrue(preflight.isWindowsIso)
        assertTrue(preflight.hasEfiBoot)
        assertEquals(1, preflight.oversizedNonWimFiles.size)
        assertTrue(preflight.oversizedNonWimFiles.first().contains("install.esd"))
        assertEquals(BootMode.WINDOWS_UEFI_NTFS, preflight.recommendedBootMode)
    }

    @Test
    fun preflightDetectsOfficialWin11WimAndLinuxAndSmallWin10() {
        val win11Wim = listOf(
            IsoFileEntry("efi/boot/bootx64.efi", "bootx64.efi", false, 1_500_000L, Unit),
            IsoFileEntry("sources/install.wim", "install.wim", false, 7_600_000_000L, Unit)
        )
        val p11 = IsoInspector.analyzeEntries(win11Wim, isoExceedsFat32 = true)
        assertEquals(BootMode.WINDOWS_UEFI_NTFS, p11.recommendedBootMode)
        assertEquals(1, p11.oversizedWimFiles.size)
        assertTrue(p11.oversizedNonWimFiles.isEmpty())

        val smallWin10 = listOf(
            IsoFileEntry("efi/boot/bootx64.efi", "bootx64.efi", false, 1_500_000L, Unit),
            IsoFileEntry("sources/install.esd", "install.esd", false, 3_600_000_000L, Unit)
        )
        val pSmall = IsoInspector.analyzeEntries(smallWin10, isoExceedsFat32 = false)
        assertEquals(BootMode.WINDOWS_UEFI_FAT32, pSmall.recommendedBootMode)

        val ubuntu = listOf(
            IsoFileEntry("casper/filesystem.squashfs", "filesystem.squashfs", false, 2_500_000_000L, Unit),
            IsoFileEntry("isolinux/isolinux.bin", "isolinux.bin", false, 40_000L, Unit),
            IsoFileEntry("EFI/BOOT/BOOTX64.EFI", "BOOTX64.EFI", false, 900_000L, Unit)
        )
        val pLinux = IsoInspector.analyzeEntries(ubuntu, isoExceedsFat32 = false)
        assertTrue(pLinux.isLinuxOrHybrid)
        assertFalse(pLinux.isWindowsIso)
        assertEquals(BootMode.RAW_HYBRID_WRITE, pLinux.recommendedBootMode)
    }

    @Test
    fun labelSanitizersWorkForWindowsAndNtfs() {
        assertEquals("WIN_10", IsoInspector.suggestVolumeLabel("Windows 10 22H2 16in1.iso", null, true))
        assertEquals("WIN_11", IsoInspector.suggestVolumeLabel("Windows11_Client_x64.iso", null, true))
        assertEquals("Win 10 AIO 16in1", NtfsNative.sanitizeVolumeLabel("  Win 10: AIO * 16in1?  ").replace("  ", " "))
        assertEquals("WINBOOT", NtfsNative.sanitizeVolumeLabel("///:::***"))
    }
}
