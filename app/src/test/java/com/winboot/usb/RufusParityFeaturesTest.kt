package com.winboot.usb

import com.winboot.usb.engine.AutoUnattendGenerator
import com.winboot.usb.fs.ExfatFormatter
import com.winboot.usb.fs.ExfatVerifier
import com.winboot.usb.fs.GptWriter
import com.winboot.usb.fs.LegacyBiosBootAssets
import com.winboot.usb.fs.LegacyBiosBootCode
import com.winboot.usb.iso.CompressedImageReader
import com.winboot.usb.iso.IsoChecksum
import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.model.Win11BypassOptions
import com.winboot.usb.usb.BlockAccess
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RufusParityFeaturesTest {

    private class SparseDisk : BlockAccess {
        private val sectors = HashMap<Long, ByteArray>()
        override fun readBlocks(lba: Long, blockCount: Int, blockSize: Int): ByteArray {
            val out = ByteArray(blockCount * blockSize)
            for (i in 0 until blockCount) {
                sectors[lba + i]?.let { System.arraycopy(it, 0, out, i * blockSize, blockSize) }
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

    private fun assetFile(name: String): File {
        val candidates = listOf(File("src/main/assets/$name"), File("app/src/main/assets/$name"))
        return candidates.firstOrNull { it.exists() } ?: error("Missing asset $name")
    }

    @Test
    fun isoChecksumComputesExactSha256AndMd5AndCompares() = runBlocking {
        val payload = "hello world".toByteArray(Charsets.UTF_8)
        val res = IsoChecksum.computeStream(ByteArrayInputStream(payload), payload.size.toLong())
        assertEquals("b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9", res.sha256)
        assertEquals("5eb63bbbe01eeed093cb22bb8f5acdc3", res.md5)

        assertEquals(
            IsoChecksum.MatchStatus.MATCH_SHA256,
            IsoChecksum.compareHash("B94D27B9 934D3E08 A52E52D7 DA7DABFA C484EFE3 7A5380EE 9088F7AC E2EFCDE9", res.sha256, res.md5)
        )
        assertEquals(
            IsoChecksum.MatchStatus.MATCH_MD5,
            IsoChecksum.compareHash("5eb6-3bbb-e01e-eed0-93cb-22bb-8f5a-cdc3", res.sha256, res.md5)
        )
        assertEquals(
            IsoChecksum.MatchStatus.MISMATCH,
            IsoChecksum.compareHash("0".repeat(64), res.sha256, res.md5)
        )
        assertEquals(
            IsoChecksum.MatchStatus.INVALID_INPUT,
            IsoChecksum.compareHash("not-a-hash", res.sha256, res.md5)
        )
    }

    @Test
    fun compressedImageReaderDecompressesGzipXzAndZip() {
        val raw = "BOOTABLE_OS_IMAGE_DATA_".repeat(500).toByteArray(Charsets.UTF_8)

        // GZIP
        val gzBytes = ByteArrayOutputStream().use { out ->
            GZIPOutputStream(out).use { it.write(raw) }
            out.toByteArray()
        }
        assertEquals(CompressedImageReader.FORMAT_GZIP, CompressedImageReader.detectFormat(gzBytes, gzBytes.size, "os.img.gz"))
        val gzOut = CompressedImageReader.openDecompressed(ByteArrayInputStream(gzBytes), CompressedImageReader.FORMAT_GZIP)
            .inputStream.use { it.readBytes() }
        assertArrayEquals(raw, gzOut)

        // XZ
        val xzBytes = ByteArrayOutputStream().use { out ->
            XZOutputStream(out, LZMA2Options(1)).use { it.write(raw) }
            out.toByteArray()
        }
        assertEquals(CompressedImageReader.FORMAT_XZ, CompressedImageReader.detectFormat(xzBytes, xzBytes.size, "rpi.img.xz"))
        val xzOut = CompressedImageReader.openDecompressed(ByteArrayInputStream(xzBytes), CompressedImageReader.FORMAT_XZ)
            .inputStream.use { it.readBytes() }
        assertArrayEquals(raw, xzOut)

        // ZIP (should skip README.txt and extract os.img)
        val zipBytes = ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("README.txt"))
                zos.write("ignore me".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("disk/os.img"))
                zos.write(raw)
                zos.closeEntry()
            }
            out.toByteArray()
        }
        assertEquals(CompressedImageReader.FORMAT_ZIP, CompressedImageReader.detectFormat(zipBytes, zipBytes.size, "bundle.zip"))
        val openedZip = CompressedImageReader.openDecompressed(ByteArrayInputStream(zipBytes), CompressedImageReader.FORMAT_ZIP)
        assertEquals("disk/os.img", openedZip.innerEntryName)
        assertArrayEquals(raw, openedZip.inputStream.use { it.readBytes() })
    }

    @Test
    fun exfatFormatterAndVerifierPassAndDetectChecksumCorruption() {
        val bs = 512
        val totalBlocks = 65536L // 32 MiB
        val gpt = GptWriter.buildSinglePartitionGpt(totalBlocks, bs, "EXFAT_USB")
        val layout = ExfatFormatter.buildVolume(gpt.partition.firstLba, gpt.partition.sectorCount, "DATA_DRIVE", bs)

        val disk = SparseDisk()
        disk.writeBlocks(0L, gpt.protectiveMbr, bs)
        disk.writeBlocks(1L, gpt.primaryHeader, bs)
        disk.writeBlocks(gpt.primaryEntriesLba, gpt.primaryEntries, bs)
        disk.writeBlocks(gpt.backupEntriesLba, gpt.backupEntries, bs)
        disk.writeBlocks(gpt.backupHeaderLba, gpt.backupHeader, bs)

        val pStart = gpt.partition.firstLba
        disk.writeBlocks(pStart, layout.mainBootRegion, bs)
        disk.writeBlocks(pStart + ExfatFormatter.BACKUP_BOOT_REGION_OFFSET, layout.mainBootRegion, bs)
        disk.writeBlocks(pStart + layout.fatOffsetSectors, layout.initialFat, bs)

        fun clusterLba(c: Int) = pStart + layout.clusterHeapOffsetSectors + (c - 2).toLong() * layout.sectorsPerCluster
        disk.writeBlocks(clusterLba(layout.bitmapFirstCluster), layout.bitmapData, bs)
        val upPad = ((layout.upcaseTable.size + layout.clusterSizeBytes - 1) / layout.clusterSizeBytes) * layout.clusterSizeBytes
        disk.writeBlocks(clusterLba(layout.upcaseFirstCluster), layout.upcaseTable.copyOf(upPad), bs)
        disk.writeBlocks(clusterLba(layout.rootFirstCluster), layout.rootDirectory, bs)

        val ok = ExfatVerifier.verify(disk, PartitionScheme.GPT, pStart, layout)
        assertTrue("Expected exFAT valid, issues=${ok.issues}", ok.isValid)

        // Corrupt a byte in backup boot region -> must fail
        val bad = layout.mainBootRegion.copyOf().apply { this[50] = 0x5A }
        disk.writeBlocks(pStart + ExfatFormatter.BACKUP_BOOT_REGION_OFFSET, bad, bs)
        val fail = ExfatVerifier.verify(disk, PartitionScheme.GPT, pStart, layout)
        assertFalse(fail.isValid)
        assertFalse(fail.backupMatches)
    }

    @Test
    fun legacyBiosBootCodePreservesPartitionTableBpbAndBackupSector() {
        val assets = LegacyBiosBootAssets(
            mbrCode = assetFile("mbr_rufus.bin").readBytes(),
            ntfsPbr0x0 = assetFile("ntfs_pbr_0x0.bin").readBytes(),
            ntfsPbr0x54 = assetFile("ntfs_pbr_0x54.bin").readBytes()
        )
        val bs = 512
        val dual = GptWriter.buildDualPartitionMbrWithUefiNtfs(65536L, bs)
        val patchedMbr = LegacyBiosBootCode.patchMbr(dual.mbr, assets)
        // Boot signature, disk signature, and partition entries stay identical
        assertEquals(0x55.toByte(), patchedMbr[510])
        assertEquals(0xAA.toByte(), patchedMbr[511])
        assertArrayEquals(dual.mbr.copyOfRange(0x1B8, 0x1FE), patchedMbr.copyOfRange(0x1B8, 0x1FE))
        assertArrayEquals(assets.mbrCode, patchedMbr.copyOfRange(0, 440))

        // Build synthetic 16-sector NTFS $Boot with recognizable BPB in 0x0B..0x53
        val disk = SparseDisk()
        val boot16 = ByteArray(LegacyBiosBootCode.NTFS_BOOT_REGION_BYTES)
        "NTFS    ".toByteArray(Charsets.US_ASCII).copyInto(boot16, 3)
        ByteBuffer.wrap(boot16, 11, 2).slice().order(ByteOrder.LITTLE_ENDIAN).putShort(bs.toShort())
        for (i in 0x0B..0x53) boot16[i] = (i xor 0x3C).toByte()
        val savedBpb = boot16.copyOfRange(0x0B, 0x54)
        boot16[510] = 0x55
        boot16[511] = 0xAA.toByte()
        disk.writeBlocks(dual.mainPartition.firstLba, boot16, bs)

        LegacyBiosBootCode.applyNtfsPbr(disk, dual.mainPartition, assets, bs)
        val readPrimary = disk.readBlocks(dual.mainPartition.firstLba, 16, bs)
        val readBackup = disk.readBlocks(dual.mainPartition.lastLba, 1, bs)
        assertArrayEquals(savedBpb, readPrimary.copyOfRange(0x0B, 0x54))
        assertEquals("NTFS    ", String(readPrimary, 3, 8, Charsets.US_ASCII))
        assertArrayEquals(assets.ntfsPbr0x54, readPrimary.copyOfRange(0x54, 0x54 + assets.ntfsPbr0x54.size))
        assertArrayEquals(readPrimary.copyOf(bs), readBackup)
    }

    @Test
    fun autoUnattendSupportsBitLockerAndIndependentWifiSkip() {
        val opts = Win11BypassOptions(
            bypassTpmSecureBootRam = true,
            bypassMicrosoftAccount = false,
            disableBitLocker = true,
            skipWirelessSetup = true,
            disablePrivacyPrompts = true
        )
        assertTrue(opts.anyEnabled)
        val xml = AutoUnattendGenerator.generate(opts)
        assertTrue(xml.contains("PreventDeviceEncryption"))
        assertTrue(xml.contains("BypassNRO"))
        assertTrue(xml.contains("<HideWirelessSetupInOOBE>true</HideWirelessSetupInOOBE>"))
        assertTrue(xml.contains("<HideOnlineAccountScreens>false</HideOnlineAccountScreens>"))
        assertFalse(xml.contains("<LocalAccounts>"))
        // Order numbers in windowsPE pass must increment cleanly (1..6)
        assertTrue(xml.contains("<Order>6</Order>"))
        // Order numbers in specialize pass must be 1 and 2
        assertTrue(xml.contains("<Order>2</Order>"))
    }
}
