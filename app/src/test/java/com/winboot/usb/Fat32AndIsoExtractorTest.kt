package com.winboot.usb

import com.winboot.usb.fs.Fat32Formatter
import com.winboot.usb.fs.Fat32Writer
import com.winboot.usb.iso.ByteArraySource
import com.winboot.usb.iso.Iso9660Reader
import com.winboot.usb.iso.IsoExtractor
import com.winboot.usb.iso.UdfReader
import com.winboot.usb.usb.BlockAccess
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Fat32AndIsoExtractorTest {

    private class InMemoryDisk(val totalBlocks: Int, val blockSize: Int = 512) : BlockAccess {
        val data = ByteArray(totalBlocks * blockSize)

        override fun readBlocks(lba: Long, blockCount: Int, blockSize: Int): ByteArray {
            val start = lba.toInt() * blockSize
            val len = blockCount * blockSize
            return data.copyOfRange(start, start + len)
        }

        override fun writeBlocks(lba: Long, data: ByteArray, blockSize: Int) {
            val start = lba.toInt() * blockSize
            System.arraycopy(data, 0, this.data, start, data.size)
        }
    }

    @Test
    fun fat32WriterCreatesNestedDirectoriesLfnFilesAndMirrorsFat() {
        val partStart = 0L
        val partSectors = 65_600L // ~32 MB minimum FAT32-ish layout for test
        val disk = InMemoryDisk(totalBlocks = partSectors.toInt(), blockSize = 512)
        val layout = Fat32Formatter.buildVolume(
            partitionSectorCount = partSectors,
            volumeLabel = "WINBOOT",
            blockSize = 512,
            hiddenSectors = 0L
        )

        // Write formatted volume structures to in-memory disk
        disk.writeBlocks(0, layout.bootSector, 512)
        disk.writeBlocks(1, layout.fsInfoSector, 512)
        disk.writeBlocks(6, layout.bootSector, 512)
        disk.writeBlocks(7, layout.fsInfoSector, 512)
        val fat1 = Fat32Formatter.RESERVED_SECTORS.toLong()
        val fat2 = fat1 + layout.fatSizeSectors
        disk.writeBlocks(fat1, layout.initialFatBlock, 512)
        disk.writeBlocks(fat2, layout.initialFatBlock, 512)
        disk.writeBlocks(layout.dataStartSector, layout.rootDirCluster, 512)

        val payload = "hello from winboot fat32!".toByteArray(Charsets.UTF_8)
        Fat32Writer(disk, partStart, layout).use { writer ->
            writer.writeFile("autounattend.xml", payload)
            writer.writeFile("efi/boot/bootx64.efi", ByteArray(6000) { (it % 251).toByte() })
        }

        // Verify FAT1 and FAT2 first sector match after flush
        val fat1Sector = disk.readBlocks(fat1, 1, 512)
        val fat2Sector = disk.readBlocks(fat2, 1, 512)
        assertArrayEquals(fat1Sector, fat2Sector)

        // Verify root directory contains volume label + autounattend.xml LFN + short entry
        val rootCluster = disk.readBlocks(layout.dataStartSector, layout.sectorsPerCluster, 512)
        assertEquals(0x08.toByte(), rootCluster[11]) // Volume ID entry
        // Second entry should be LFN (attr = 0x0F) for "autounattend.xml"
        assertEquals(Fat32Writer.ATTR_LFN, rootCluster[32 + 11])

        // Verify FSInfo free count decreased and next free > 3
        val fsInfo = disk.readBlocks(1, 1, 512)
        val fsBuf = ByteBuffer.wrap(fsInfo).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(fsBuf.getInt(492) > 3)

        // Verify 'efi' directory '.' points to itself (NOT 0!) and '..' points to 0 (root)
        val efiCluster = readShortEntryFirstCluster(rootCluster, "EFI")
        assertTrue("Expected efi cluster >= 3, got $efiCluster", efiCluster >= 3)
        val efiData = disk.readBlocks(
            layout.dataStartSector + (efiCluster - 2).toLong() * layout.sectorsPerCluster,
            layout.sectorsPerCluster,
            512
        )
        assertEquals(efiCluster, readFirstCluster(efiData, 0)) // '.'
        assertEquals(0, readFirstCluster(efiData, 32)) // '..' -> root

        // Verify 'efi/boot' directory '.' points to itself and '..' points to efiCluster
        val bootCluster = readShortEntryFirstCluster(efiData, "BOOT")
        assertTrue("Expected boot cluster >= 3, got $bootCluster", bootCluster >= 3)
        val bootData = disk.readBlocks(
            layout.dataStartSector + (bootCluster - 2).toLong() * layout.sectorsPerCluster,
            layout.sectorsPerCluster,
            512
        )
        assertEquals(bootCluster, readFirstCluster(bootData, 0)) // '.'
        assertEquals(efiCluster, readFirstCluster(bootData, 32)) // '..' -> efi
    }

    private fun readFirstCluster(dirCluster: ByteArray, offset: Int): Int {
        val b = ByteBuffer.wrap(dirCluster, offset, 32).slice().order(ByteOrder.LITTLE_ENDIAN)
        val hi = b.getShort(20).toInt() and 0xFFFF
        val lo = b.getShort(26).toInt() and 0xFFFF
        return (hi shl 16) or lo
    }

    private fun readShortEntryFirstCluster(dirCluster: ByteArray, namePrefix: String): Int {
        var off = 0
        while (off + 32 <= dirCluster.size) {
            val attr = dirCluster[off + 11].toInt() and 0xFF
            if (dirCluster[off].toInt() == 0) break
            if (attr != 0x0F && attr != 0x08) {
                val base = String(dirCluster, off, 8, Charsets.US_ASCII).trimEnd()
                if (base == namePrefix) return readFirstCluster(dirCluster, off)
            }
            off += 32
        }
        return -1
    }

    @Test
    fun udfOstaUnicodeDecodesLatin1AndUtf16Be() {
        val latin = byteArrayOf(8) + "bootmgfw.efi".toByteArray(Charsets.ISO_8859_1)
        assertEquals("bootmgfw.efi", UdfReader.decodeOstaUnicode(latin, 0, latin.size))

        val utf16 = byteArrayOf(16) + "setup.exe".toByteArray(Charsets.UTF_16BE)
        assertEquals("setup.exe", UdfReader.decodeOstaUnicode(utf16, 0, utf16.size))
    }

    @Test
    fun iso9660ReaderListsAndStreamsSyntheticImage() {
        val sectorSize = 2048
        val image = ByteArray(20 * sectorSize)
        val fileBytes = "WINDOWS_BOOT_TEST".toByteArray(Charsets.US_ASCII)

        // Sector 16: PVD
        val pvdOff = 16 * sectorSize
        image[pvdOff] = 1
        "CD001".toByteArray(Charsets.US_ASCII).copyInto(image, pvdOff + 1)
        ByteBuffer.wrap(image, pvdOff, sectorSize).slice().order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(128, sectorSize.toShort())
            // Root directory record at offset 156 -> sector 18, size 2048
            put(156, 34)
            putInt(156 + 2, 18)
            putInt(156 + 10, sectorSize)
            put(156 + 25, 0x02)
            put(156 + 32, 1)
            put(156 + 33, 0)
        }

        // Sector 18: Root directory containing TEST.TXT;1 at sector 19
        val dirOff = 18 * sectorSize
        val nameBytes = "TEST.TXT;1".toByteArray(Charsets.ISO_8859_1)
        val recLen = 33 + nameBytes.size + 1
        ByteBuffer.wrap(image, dirOff, sectorSize).slice().order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0, recLen.toByte())
            putInt(2, 19)
            putInt(10, fileBytes.size)
            put(25, 0x00)
            put(32, nameBytes.size.toByte())
        }
        nameBytes.copyInto(image, dirOff + 33)

        // Sector 19: File content
        fileBytes.copyInto(image, 19 * sectorSize)

        val reader = IsoExtractor.open(ByteArraySource(image))
        assertTrue(reader is Iso9660Reader)
        val entries = reader.listAllEntries()
        assertEquals(1, entries.size)
        assertEquals("TEST.TXT", entries[0].name)

        val collected = java.io.ByteArrayOutputStream()
        reader.streamFile(entries[0]) { buf, off, len -> collected.write(buf, off, len) }
        assertArrayEquals(fileBytes, collected.toByteArray())
    }
}
