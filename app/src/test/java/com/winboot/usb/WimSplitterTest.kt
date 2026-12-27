package com.winboot.usb

import com.winboot.usb.iso.ByteArraySource
import com.winboot.usb.wim.WimSplitter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WimSplitterTest {

    @Test
    fun partFileNameMatchesWindowsSetupConvention() {
        assertEquals("install.swm", WimSplitter.partFileName("install.wim", 1))
        assertEquals("install2.swm", WimSplitter.partFileName("install.wim", 2))
        assertEquals("install3.swm", WimSplitter.partFileName("install.wim", 3))
    }

    @Test
    fun splitsSyntheticWimIntoMultipleSpannedPartsWithValidLookupTable() {
        val metaData = ByteArray(100) { 0x11 }
        val dataRes1 = ByteArray(800) { 0x22 }
        val dataRes2 = ByteArray(800) { 0x33 }
        val xmlData = "<WIM><IMAGE INDEX=\"1\"/></WIM>".toByteArray(Charsets.UTF_16LE)

        val metaOffset = WimSplitter.HEADER_SIZE.toLong()
        val res1Offset = metaOffset + metaData.size
        val res2Offset = res1Offset + dataRes1.size
        val tableOffset = res2Offset + dataRes2.size

        val lookupTable = ByteArray(3 * WimSplitter.RES_ENTRY_SIZE)
        // Entry 0: metadata resource (flags = 0x02)
        WimSplitter.writeResHdr(lookupTable, 0, metaData.size.toLong(), 0x02, metaOffset, metaData.size.toLong())
        ByteBuffer.wrap(lookupTable, 24, 6).slice().order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(1)
            putInt(1)
        }
        // Entry 1: data resource 1
        WimSplitter.writeResHdr(lookupTable, 50, dataRes1.size.toLong(), 0x00, res1Offset, dataRes1.size.toLong())
        ByteBuffer.wrap(lookupTable, 74, 6).slice().order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(1)
            putInt(1)
        }
        // Entry 2: data resource 2
        WimSplitter.writeResHdr(lookupTable, 100, dataRes2.size.toLong(), 0x00, res2Offset, dataRes2.size.toLong())
        ByteBuffer.wrap(lookupTable, 124, 6).slice().order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(1)
            putInt(1)
        }

        val xmlOffset = tableOffset + lookupTable.size
        val header = ByteArray(WimSplitter.HEADER_SIZE)
        val hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        "MSWIM".toByteArray(Charsets.US_ASCII).copyInto(header, 0)
        hb.putInt(8, WimSplitter.HEADER_SIZE)
        hb.putInt(12, 0x00010D00)
        hb.putInt(16, 0x00020000) // XPRESS flag example
        hb.putInt(20, 32768)
        for (i in 0 until 16) header[24 + i] = (i + 1).toByte() // GUID
        hb.putShort(40, 1)
        hb.putShort(42, 1)
        hb.putInt(44, 1)
        WimSplitter.writeResHdr(header, 48, lookupTable.size.toLong(), 0x00, tableOffset, lookupTable.size.toLong())
        WimSplitter.writeResHdr(header, 72, xmlData.size.toLong(), 0x00, xmlOffset, xmlData.size.toLong())

        val wimOut = ByteArrayOutputStream()
        wimOut.write(header)
        wimOut.write(metaData)
        wimOut.write(dataRes1)
        wimOut.write(dataRes2)
        wimOut.write(lookupTable)
        wimOut.write(xmlData)
        val fullWim = ByteArraySource(wimOut.toByteArray())

        assertTrue(WimSplitter.isValidWim(fullWim))

        val emittedParts = linkedMapOf<String, ByteArray>()
        val summary = WimSplitter.split(
            source = fullWim,
            baseFileName = "install.wim",
            maxPartBytes = 1400L // Forces dataRes2 into install2.swm
        ) { name, expectedSize, producer ->
            val baos = ByteArrayOutputStream()
            producer { buf, off, len -> baos.write(buf, off, len) }
            val bytes = baos.toByteArray()
            assertEquals(expectedSize, bytes.size.toLong())
            emittedParts[name] = bytes
        }

        assertEquals(2, summary.totalParts)
        assertEquals(listOf("install.swm", "install2.swm"), summary.partNames)

        val part1 = emittedParts["install.swm"]!!
        val part2 = emittedParts["install2.swm"]!!

        // Verify spanned flag, GUID match, part numbers, totalParts
        val p1b = ByteBuffer.wrap(part1).order(ByteOrder.LITTLE_ENDIAN)
        val p2b = ByteBuffer.wrap(part2).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue((p1b.getInt(16) and 0x08) != 0)
        assertTrue((p2b.getInt(16) and 0x08) != 0)
        assertEquals(1, p1b.getShort(40).toInt())
        assertEquals(2, p1b.getShort(42).toInt())
        assertEquals(2, p2b.getShort(40).toInt())
        assertEquals(2, p2b.getShort(42).toInt())
        assertArrayEquals(part1.copyOfRange(24, 40), part2.copyOfRange(24, 40))

        // Verify lookup table entry 2 points to part 2 and matches dataRes2 payload inside install2.swm
        val newTableHdr = WimSplitter.readResHdr(part1, 48)
        val newTable = part1.copyOfRange(newTableHdr.offset.toInt(), (newTableHdr.offset + newTableHdr.size).toInt())
        val e2Hdr = WimSplitter.readResHdr(newTable, 100)
        val e2Part = ByteBuffer.wrap(newTable, 124, 2).slice().order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        assertEquals(2, e2Part)
        assertArrayEquals(dataRes2, part2.copyOfRange(e2Hdr.offset.toInt(), (e2Hdr.offset + e2Hdr.size).toInt()))

        // Verify XML preserved in Part 1
        val newXmlHdr = WimSplitter.readResHdr(part1, 72)
        assertArrayEquals(xmlData, part1.copyOfRange(newXmlHdr.offset.toInt(), (newXmlHdr.offset + newXmlHdr.size).toInt()))

        // Verify Part 2 leaves lookup/xml headers zeroed
        assertEquals(0L, WimSplitter.readResHdr(part2, 48).size)
        assertEquals(0L, WimSplitter.readResHdr(part2, 72).size)
    }
}
