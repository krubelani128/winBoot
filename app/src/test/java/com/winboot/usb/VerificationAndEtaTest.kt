package com.winboot.usb

import com.winboot.usb.engine.SpeedEtaTracker
import com.winboot.usb.fs.Fat32Formatter
import com.winboot.usb.fs.Fat32Verifier
import com.winboot.usb.fs.Fat32Writer
import com.winboot.usb.fs.GptWriter
import com.winboot.usb.model.Formatters
import com.winboot.usb.model.PartitionScheme
import com.winboot.usb.usb.BlockAccess
import com.winboot.usb.wim.WimSplitter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VerificationAndEtaTest {

    private class CountingMemoryDisk(val totalBlocks: Int, val blockSize: Int = 512) : BlockAccess {
        val data = ByteArray(totalBlocks * blockSize)
        var writeCalls = 0

        override fun readBlocks(lba: Long, blockCount: Int, blockSize: Int): ByteArray {
            val start = lba.toInt() * blockSize
            return data.copyOfRange(start, start + blockCount * blockSize)
        }

        override fun writeBlocks(lba: Long, data: ByteArray, blockSize: Int) {
            writeCalls++
            val start = lba.toInt() * blockSize
            System.arraycopy(data, 0, this.data, start, data.size)
        }
    }

    @Test
    fun formatDurationProducesReadableStrings() {
        assertEquals("0s", Formatters.formatDuration(0))
        assertEquals("45s", Formatters.formatDuration(45))
        assertEquals("4m 05s", Formatters.formatDuration(245))
        assertEquals("1h 02m 03s", Formatters.formatDuration(3723))
    }

    @Test
    fun speedEtaTrackerComputesSteadyRemainingTime() {
        val start = 1_000L
        val tracker = SpeedEtaTracker(start)
        // 10 MB written in 2 seconds -> ~5 MB/s; 90 MB left -> ~18s ETA
        val stats = tracker.update(nowMs = start + 2_000L, bytesDone = 10L * 1024 * 1024, totalBytes = 100L * 1024 * 1024)
        assertEquals(2L, stats.elapsedSeconds)
        assertNotNull(stats.etaSeconds)
        assertTrue("Expected ~18s ETA, got ${stats.etaSeconds}", stats.etaSeconds in 15L..21L)
    }

    @Test
    fun batchedWritesProduceExactDataAndPassFullBootVerification() {
        val totalBlocks = 72_000
        val blockSize = 512
        val disk = CountingMemoryDisk(totalBlocks, blockSize)

        val gpt = GptWriter.buildSinglePartitionGpt(
            totalBlocks = totalBlocks.toLong(),
            blockSize = blockSize,
            partitionName = "WIN11_USB"
        )
        disk.writeBlocks(0L, gpt.protectiveMbr, blockSize)
        disk.writeBlocks(1L, gpt.primaryHeader, blockSize)
        disk.writeBlocks(gpt.primaryEntriesLba, gpt.primaryEntries, blockSize)
        disk.writeBlocks(gpt.backupEntriesLba, gpt.backupEntries, blockSize)
        disk.writeBlocks(gpt.backupHeaderLba, gpt.backupHeader, blockSize)

        val partStart = gpt.partition.firstLba
        val fat = Fat32Formatter.buildVolume(
            partitionSectorCount = gpt.partition.sectorCount,
            volumeLabel = "WIN11_USB",
            blockSize = blockSize,
            hiddenSectors = partStart
        )
        disk.writeBlocks(partStart, fat.bootSector, blockSize)
        disk.writeBlocks(partStart + Fat32Formatter.FS_INFO_SECTOR, fat.fsInfoSector, blockSize)
        disk.writeBlocks(partStart + Fat32Formatter.BACKUP_BOOT_SECTOR, fat.bootSector, blockSize)
        disk.writeBlocks(partStart + Fat32Formatter.BACKUP_BOOT_SECTOR + 1, fat.fsInfoSector, blockSize)
        val fat1 = partStart + Fat32Formatter.RESERVED_SECTORS
        val fat2 = fat1 + fat.fatSizeSectors.toLong()
        disk.writeBlocks(fat1, fat.initialFatBlock, blockSize)
        disk.writeBlocks(fat2, fat.initialFatBlock, blockSize)
        disk.writeBlocks(partStart + fat.dataStartSector, fat.rootDirCluster, blockSize)

        // Build a synthetic 1.2 MB payload (spans >2 batches of 512 KB!)
        val largePayload = ByteArray(1_250_000) { ((it * 31) and 0xFF).toByte() }
        val bootEfi = ByteArray(12_345) { ((it * 7) and 0xFF).toByte() }

        // Build synthetic 2-part SWM headers
        val swm1 = ByteArray(256)
        val swm2 = ByteArray(256)
        "MSWIM".toByteArray(Charsets.US_ASCII).copyInto(swm1, 0)
        "MSWIM".toByteArray(Charsets.US_ASCII).copyInto(swm2, 0)
        val guid = ByteArray(16) { (it + 10).toByte() }
        guid.copyInto(swm1, 24)
        guid.copyInto(swm2, 24)
        ByteBuffer.wrap(swm1).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(8, WimSplitter.HEADER_SIZE)
            putInt(16, 0x08) // SPANNED
            putShort(40, 1)
            putShort(42, 2)
        }
        ByteBuffer.wrap(swm2).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(8, WimSplitter.HEADER_SIZE)
            putInt(16, 0x08) // SPANNED
            putShort(40, 2)
            putShort(42, 2)
        }

        val writesBeforeLarge = disk.writeCalls
        Fat32Writer(disk, partStart, fat).use { writer ->
            writer.writeFile("efi/boot/bootx64.efi", bootEfi)
            writer.writeFile("sources/boot.wim", largePayload)
            writer.writeFile("sources/install.swm", swm1)
            writer.writeFile("sources/install2.swm", swm2)
        }
        val writesUsed = disk.writeCalls - writesBeforeLarge
        // Without batching, 1.25 MB at 4 KB/cluster would be 310+ writes; with 512 KB batching it's way below 60!
        assertTrue("Expected batched writes (< 60), got $writesUsed", writesUsed < 60)

        // Verify full payload read back byte-for-byte via FAT32 chain
        val sourcesDir = Fat32Verifier.readDirectory(disk, partStart, fat, Fat32Formatter.ROOT_CLUSTER)
            .first { it.name.equals("sources", ignoreCase = true) }
        val bootWimEntry = Fat32Verifier.readDirectory(disk, partStart, fat, sourcesDir.firstCluster)
            .first { it.name.equals("boot.wim", ignoreCase = true) }
        assertEquals(largePayload.size.toLong(), bootWimEntry.sizeBytes)

        val readBack = readEntireFile(disk, partStart, fat, bootWimEntry.firstCluster, bootWimEntry.sizeBytes.toInt())
        assertArrayEquals(largePayload, readBack)

        // Run full Fat32Verifier — should pass cleanly
        val report = Fat32Verifier.verify(
            disk = disk,
            partitionScheme = PartitionScheme.GPT,
            partitionStartLba = partStart,
            layout = fat,
            expectedBootFiles = mapOf(
                "efi/boot/bootx64.efi" to bootEfi.size.toLong(),
                "sources/boot.wim" to largePayload.size.toLong(),
                "sources/install.swm" to swm1.size.toLong(),
                "sources/install2.swm" to swm2.size.toLong()
            ),
            expectedSwmParts = listOf("sources/install.swm", "sources/install2.swm"),
            minExpectedUsedBytes = 1_000_000L
        )
        assertTrue("Expected boot-ready, got issues: ${report.issues}", report.isBootReady)
        assertEquals(2, report.swmPartsVerified)
        assertTrue(report.fsInfoUsedBytes >= largePayload.size.toLong())

        // Verify Fat32Verifier catches a too-high minExpectedUsedBytes (simulating FSInfo mismatch)
        val badReport = Fat32Verifier.verify(
            disk = disk,
            partitionScheme = PartitionScheme.GPT,
            partitionStartLba = partStart,
            layout = fat,
            minExpectedUsedBytes = 10_000_000L
        )
        assertFalse(badReport.isBootReady)

        // Verify Fat32Verifier catches corrupted '.' pointer inside 'sources'
        val sourcesLba = partStart + fat.dataStartSector + (sourcesDir.firstCluster - 2).toLong() * fat.sectorsPerCluster
        val corrupted = disk.readBlocks(sourcesLba, fat.sectorsPerCluster, blockSize)
        corrupted[26] = 0; corrupted[27] = 0 // wipe '.' low cluster
        disk.writeBlocks(sourcesLba, corrupted, blockSize)

        val dotCorruptReport = Fat32Verifier.verify(
            disk = disk,
            partitionScheme = PartitionScheme.GPT,
            partitionStartLba = partStart,
            layout = fat,
            expectedBootFiles = mapOf("sources/boot.wim" to largePayload.size.toLong())
        )
        assertFalse(dotCorruptReport.isBootReady)
        assertTrue(dotCorruptReport.issues.any { it.contains("'.'") })
    }

    private fun readEntireFile(
        disk: BlockAccess,
        partStart: Long,
        layout: Fat32Formatter.Fat32Layout,
        firstCluster: Int,
        fileSize: Int
    ): ByteArray {
        val out = ByteArrayOutputStream(fileSize)
        val fat1Start = partStart + Fat32Formatter.RESERVED_SECTORS
        var cluster = firstCluster
        var remaining = fileSize
        while (remaining > 0 && cluster in 2..0x0FFF_FFF6) {
            val lba = partStart + layout.dataStartSector + (cluster - 2).toLong() * layout.sectorsPerCluster
            val data = disk.readBlocks(lba, layout.sectorsPerCluster, layout.blockSize)
            val take = minOf(remaining, data.size)
            out.write(data, 0, take)
            remaining -= take
            val byteOff = cluster.toLong() * 4L
            val secIdx = byteOff / layout.blockSize
            val inSec = (byteOff % layout.blockSize).toInt()
            val fatSec = disk.readBlocks(fat1Start + secIdx, 1, layout.blockSize)
            cluster = ByteBuffer.wrap(fatSec, inSec, 4).slice().order(ByteOrder.LITTLE_ENDIAN).int and 0x0FFF_FFFF
        }
        return out.toByteArray()
    }
}
