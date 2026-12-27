package com.winboot.usb

import com.winboot.usb.engine.AutoUnattendGenerator
import com.winboot.usb.fs.Fat32Formatter
import com.winboot.usb.fs.GptWriter
import com.winboot.usb.iso.IsoInspector
import com.winboot.usb.model.Formatters
import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.model.Win11BypassOptions
import com.winboot.usb.model.WindowsConfigPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WinBootUnitTest {

    @Test
    fun autoUnattendIncludesSelectedBypassesAndEscapesName() {
        val xml = AutoUnattendGenerator.generate(
            Win11BypassOptions(
                bypassTpmSecureBootRam = true,
                bypassMicrosoftAccount = true,
                disablePrivacyPrompts = true,
                localAccountName = "User<1>"
            )
        )
        assertTrue(xml.contains("BypassTPMCheck"))
        assertTrue(xml.contains("BypassSecureBootCheck"))
        assertTrue(xml.contains("BypassRAMCheck"))
        assertTrue(xml.contains("BypassNRO"))
        assertTrue(xml.contains("<ProtectYourPC>3</ProtectYourPC>"))
        assertTrue(xml.contains("User&lt;1&gt;"))
    }

    @Test
    fun isoHeaderParserDetectsIso9660AndUdf() {
        val block = ByteArray(2048 * 3)
        // Sector 0: ISO9660 Primary Volume Descriptor
        block[0] = 1
        "CD001".toByteArray(Charsets.US_ASCII).copyInto(block, destinationOffset = 1)
        "WIN11_X64".toByteArray(Charsets.US_ASCII).copyInto(block, destinationOffset = 40)
        // Sector 1: UDF BEA01 descriptor
        "BEA01".toByteArray(Charsets.US_ASCII).copyInto(block, destinationOffset = 2048 + 1)

        val result = IsoInspector.parseHeaderBlock(block, block.size)
        assertTrue(result.isIso9660)
        assertTrue(result.isUdf)
        assertEquals("WIN11_X64", result.volumeLabel)
    }

    @Test
    fun isoHeaderParserRejectsRandomBytes() {
        val block = ByteArray(2048) { 0x42 }
        val result = IsoInspector.parseHeaderBlock(block, block.size)
        assertFalse(result.isIso9660)
        assertFalse(result.isUdf)
    }

    @Test
    fun formatterProducesReadableSizes() {
        assertEquals("0 B", Formatters.formatBytes(0))
        assertEquals("512 B", Formatters.formatBytes(512))
        assertEquals("1.00 KB", Formatters.formatBytes(1024))
    }

    @Test
    fun gptWriterProducesValidHeaderAndProtectiveMbr() {
        val totalBlocks = 16_000_000L // ~8 GB
        val layout = GptWriter.buildSinglePartitionGpt(
            totalBlocks = totalBlocks,
            blockSize = 512,
            partitionName = "WIN11_USB"
        )

        // Protective MBR checks
        assertEquals(0xEE.toByte(), layout.protectiveMbr[446 + 4])
        assertEquals(0x55.toByte(), layout.protectiveMbr[510])
        assertEquals(0xAA.toByte(), layout.protectiveMbr[511])

        // 1 MiB alignment
        assertEquals(2048L, layout.partition.firstLba)

        // EFI PART signature & header CRC32 verification
        val sig = String(layout.primaryHeader, 0, 8, Charsets.US_ASCII)
        assertEquals("EFI PART", sig)

        val headerBuf = ByteBuffer.wrap(layout.primaryHeader).order(ByteOrder.LITTLE_ENDIAN)
        val storedHeaderCrc = headerBuf.getInt(16)
        val headerCopy = layout.primaryHeader.copyOf()
        ByteBuffer.wrap(headerCopy).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 0)
        assertEquals(storedHeaderCrc, GptWriter.crc32(headerCopy, 0, 92))
    }

    @Test
    fun mbrWriterProducesBootableFat32Entry() {
        val (mbr, part) = GptWriter.buildSinglePartitionMbr(totalBlocks = 16_000_000L, blockSize = 512)
        assertEquals(0x80.toByte(), mbr[446])
        assertEquals(0x0C.toByte(), mbr[446 + 4])
        assertEquals(0x55.toByte(), mbr[510])
        assertEquals(0xAA.toByte(), mbr[511])
        assertEquals(2048L, part.firstLba)
    }

    @Test
    fun fat32FormatterCreatesValidBpbFsInfoAndFat() {
        val vol = Fat32Formatter.buildVolume(
            partitionSectorCount = 15_990_000L,
            volumeLabel = "my win! 11 usb"
        )
        assertEquals("MY WIN 11 U", vol.volumeLabel)
        assertEquals(0x55.toByte(), vol.bootSector[510])
        assertEquals(0xAA.toByte(), vol.bootSector[511])
        assertEquals("FAT32   ", String(vol.bootSector, 82, 8, Charsets.US_ASCII))

        val fsBuf = ByteBuffer.wrap(vol.fsInfoSector).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x41615252, fsBuf.getInt(0))
        assertEquals(0x61417272, fsBuf.getInt(484))
        assertEquals(0xAA550000.toInt(), fsBuf.getInt(508))

        val fatBuf = ByteBuffer.wrap(vol.initialFatBlock).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x0FFFFFF8, fatBuf.getInt(0))
        assertEquals(0x0FFFFFFF, fatBuf.getInt(4))
        assertEquals(0x0FFFFFFF, fatBuf.getInt(8))
    }

    @Test
    fun genericWin11AndWin10PresetsUseGptUefi() {
        assertEquals(PartitionScheme.GPT, WindowsConfigPreset.GENERIC_WIN11.defaultScheme)
        assertTrue(WindowsConfigPreset.GENERIC_WIN11.defaultBypass.bypassTpmSecureBootRam)
        assertEquals(PartitionScheme.GPT, WindowsConfigPreset.GENERIC_WIN10.defaultScheme)
        assertFalse(WindowsConfigPreset.GENERIC_WIN10.defaultBypass.bypassTpmSecureBootRam)
    }

    @Test
    fun processLogLineRoundTripsAndSanitizesTabs() {
        val original = com.winboot.usb.model.LogEntry(
            timestamp = "12:34:56",
            level = com.winboot.usb.model.LogLevel.ERROR,
            message = "USB\tdisconnected\nwhile writing"
        )
        val encoded = com.winboot.usb.log.ProcessLogStore.formatLogLine(original)
        val parsed = com.winboot.usb.log.ProcessLogStore.parseLogLine(encoded)
        assertEquals("12:34:56", parsed?.timestamp)
        assertEquals(com.winboot.usb.model.LogLevel.ERROR, parsed?.level)
        assertEquals("USB disconnected while writing", parsed?.message)
    }
}
