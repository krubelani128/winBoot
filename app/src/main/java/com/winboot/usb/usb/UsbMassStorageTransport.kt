package com.winboot.usb.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class BlockDeviceGeometry(
    val blockCount: Long,
    val blockSize: Int
) {
    val totalCapacityBytes: Long
        get() = blockCount * blockSize.toLong()
}

interface BlockAccess {
    fun readBlocks(lba: Long, blockCount: Int, blockSize: Int): ByteArray
    fun writeBlocks(lba: Long, data: ByteArray, blockSize: Int)
}

/**
 * Low-level USB Mass Storage Bulk-Only Transport (BOT) + SCSI transparent command wrapper.
 * Allows direct sector read/write over Android USB Host API without root.
 */
class UsbMassStorageTransport(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val interfaceIndex: Int
) : Closeable, BlockAccess {

    companion object {
        private const val CBW_SIGNATURE = 0x43425355 // "USBC" little-endian
        private const val CSW_SIGNATURE = 0x53425355 // "USBS" little-endian
        private const val CBW_LENGTH = 31
        private const val CSW_LENGTH = 13

        private const val DIR_OUT: Byte = 0x00
        private const val DIR_IN: Byte = 0x80.toByte()

        private const val CMD_TEST_UNIT_READY: Byte = 0x00
        private const val CMD_READ_CAPACITY_10: Byte = 0x25
        private const val CMD_READ_10: Byte = 0x28
        private const val CMD_WRITE_10: Byte = 0x2A
        private const val CMD_SYNCHRONIZE_CACHE_10: Byte = 0x35

        private const val MAX_SCSI_TRANSFER_BYTES = 64 * 1024 // 64 KB per SCSI READ/WRITE(10) (proven reliable)
        private const val MAX_BULK_CHUNK_BYTES = 64 * 1024 // 64 KB per bulkTransfer call
        private const val FALLBACK_BULK_CHUNK_BYTES = 16 * 1024 // 16 KB fallback for strict Android usbfs limits
        private const val TRANSFER_TIMEOUT_MS = 15_000
        private const val RESET_TIMEOUT_MS = 5_000
        private const val FAST_FAIL_THRESHOLD_MS = 1_500L

        // USB Mass Storage BOT Spec §5.3.4 recovery requests
        private const val REQ_TYPE_BOT_RESET = 0x21 // Host-to-device | Class | Interface
        private const val REQ_BOT_RESET = 0xFF
        private const val REQ_TYPE_CLEAR_FEATURE_EP = 0x02 // Host-to-device | Standard | Endpoint
        private const val REQ_CLEAR_FEATURE = 0x01
        private const val FEATURE_ENDPOINT_HALT = 0x00
    }

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var endpointIn: UsbEndpoint? = null
    private var endpointOut: UsbEndpoint? = null
    private var tagCounter: Int = 1
    private var effectiveBulkChunkBytes: Int = MAX_BULK_CHUNK_BYTES
    private var writeScratch: ByteArray? = null

    fun open() {
        val intf = device.getInterface(interfaceIndex)
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null

        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep
            }
        }

        if (inEp == null || outEp == null) {
            throw IOException("USB device does not expose bulk IN/OUT endpoints.")
        }

        val conn = usbManager.openDevice(device)
            ?: throw IOException("Unable to open USB device. Permission may have been revoked.")

        if (!conn.claimInterface(intf, true)) {
            conn.close()
            throw IOException("Could not claim USB Mass Storage interface.")
        }

        connection = conn
        usbInterface = intf
        endpointIn = inEp
        endpointOut = outEp
    }

    fun testUnitReady(): Boolean {
        val cdb = byteArrayOf(CMD_TEST_UNIT_READY, 0, 0, 0, 0, 0)
        return executeScsi(cdb, dataOut = null, expectedInLength = 0) != null
    }

    fun readCapacity(): BlockDeviceGeometry {
        val cdb = ByteArray(10).apply { this[0] = CMD_READ_CAPACITY_10 }
        val response = executeScsi(cdb, dataOut = null, expectedInLength = 8)
            ?: throw IOException("SCSI READ CAPACITY(10) failed.")
        val buffer = ByteBuffer.wrap(response).order(ByteOrder.BIG_ENDIAN)
        val lastLba = buffer.int.toLong() and 0xFFFF_FFFFL
        val blockSize = buffer.int
        return BlockDeviceGeometry(blockCount = lastLba + 1L, blockSize = blockSize)
    }

    /**
     * Executes the USB Mass Storage Bulk-Only Transport (BOT) Reset Recovery sequence
     * (spec §5.3.4): Mass Storage Reset (0xFF), then CLEAR_FEATURE(ENDPOINT_HALT) on IN and OUT.
     * Prevents a single stalled READ/WRITE from poisoning all subsequent CBWs with sent=-1.
     */
    fun resetRecovery(): Boolean {
        val conn = connection ?: return false
        val intf = usbInterface ?: return false
        val epIn = endpointIn ?: return false
        val epOut = endpointOut ?: return false

        val resetRc = conn.controlTransfer(
            REQ_TYPE_BOT_RESET,
            REQ_BOT_RESET,
            0,
            intf.id,
            null,
            0,
            RESET_TIMEOUT_MS
        )
        runCatching { Thread.sleep(50L) }
        val clearInRc = conn.controlTransfer(
            REQ_TYPE_CLEAR_FEATURE_EP,
            REQ_CLEAR_FEATURE,
            FEATURE_ENDPOINT_HALT,
            epIn.address,
            null,
            0,
            RESET_TIMEOUT_MS
        )
        val clearOutRc = conn.controlTransfer(
            REQ_TYPE_CLEAR_FEATURE_EP,
            REQ_CLEAR_FEATURE,
            FEATURE_ENDPOINT_HALT,
            epOut.address,
            null,
            0,
            RESET_TIMEOUT_MS
        )
        runCatching { Thread.sleep(50L) }
        return resetRc >= 0 || (clearInRc >= 0 && clearOutRc >= 0)
    }

    override fun readBlocks(lba: Long, blockCount: Int, blockSize: Int): ByteArray {
        require(blockCount in 1..0xFFFF) { "Invalid blockCount: $blockCount" }
        val maxBlocksPerCmd = (MAX_SCSI_TRANSFER_BYTES / blockSize).coerceAtLeast(1)
        if (blockCount <= maxBlocksPerCmd) {
            return readBlocksSingle(lba, blockCount, blockSize)
        }
        val result = ByteArray(blockCount * blockSize)
        var doneBlocks = 0
        while (doneBlocks < blockCount) {
            val count = minOf(maxBlocksPerCmd, blockCount - doneBlocks)
            val part = readBlocksSingle(lba + doneBlocks, count, blockSize)
            System.arraycopy(part, 0, result, doneBlocks * blockSize, part.size)
            doneBlocks += count
        }
        return result
    }

    private fun readBlocksSingle(lba: Long, blockCount: Int, blockSize: Int): ByteArray {
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).apply {
            put(CMD_READ_10)
            put(0)
            putInt(lba.toInt())
            put(0)
            putShort(blockCount.toShort())
            put(0)
        }.array()
        return executeScsi(cdb, dataOut = null, expectedInLength = blockCount * blockSize)
            ?: throw IOException("SCSI READ(10) failed at LBA $lba.")
    }

    override fun writeBlocks(lba: Long, data: ByteArray, blockSize: Int) {
        require(data.size % blockSize == 0) { "Data size must be a multiple of blockSize ($blockSize)" }
        val totalBlocks = data.size / blockSize
        require(totalBlocks in 1..0xFFFF) { "Invalid blockCount: $totalBlocks" }
        val maxBlocksPerCmd = (MAX_SCSI_TRANSFER_BYTES / blockSize).coerceAtLeast(1)
        if (totalBlocks <= maxBlocksPerCmd) {
            writeBlocksSingle(lba, data, totalBlocks, blockSize)
            return
        }
        val scratchSize = maxBlocksPerCmd * blockSize
        val scratch = writeScratch?.takeIf { it.size == scratchSize }
            ?: ByteArray(scratchSize).also { writeScratch = it }
        var doneBlocks = 0
        while (doneBlocks < totalBlocks) {
            val count = minOf(maxBlocksPerCmd, totalBlocks - doneBlocks)
            val byteLen = count * blockSize
            val payload = if (byteLen == scratch.size) {
                System.arraycopy(data, doneBlocks * blockSize, scratch, 0, byteLen)
                scratch
            } else {
                data.copyOfRange(doneBlocks * blockSize, doneBlocks * blockSize + byteLen)
            }
            writeBlocksSingle(lba + doneBlocks, payload, count, blockSize)
            doneBlocks += count
        }
    }

    private fun writeBlocksSingle(lba: Long, data: ByteArray, blockCount: Int, blockSize: Int) {
        require(data.size == blockCount * blockSize)
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).apply {
            put(CMD_WRITE_10)
            put(0)
            putInt(lba.toInt())
            put(0)
            putShort(blockCount.toShort())
            put(0)
        }.array()
        executeScsi(cdb, dataOut = data, expectedInLength = 0)
            ?: throw IOException("SCSI WRITE(10) failed at LBA $lba.")
    }

    /**
     * Asks the USB drive controller to flush any volatile write cache to NAND flash.
     * Returns false if the drive reports an error or does not implement SYNCHRONIZE CACHE(10).
     */
    fun synchronizeCache(): Boolean {
        val cdb = ByteArray(10).apply { this[0] = CMD_SYNCHRONIZE_CACHE_10 }
        return runCatching {
            executeScsi(cdb, dataOut = null, expectedInLength = 0) != null
        }.getOrDefault(false)
    }

    private fun executeScsi(
        cdb: ByteArray,
        dataOut: ByteArray?,
        expectedInLength: Int,
        lun: Byte = 0
    ): ByteArray? {
        val conn = connection ?: throw IOException("USB connection is not open.")
        val epOut = endpointOut ?: throw IOException("Bulk OUT endpoint missing.")
        val epIn = endpointIn ?: throw IOException("Bulk IN endpoint missing.")

        val tag = tagCounter++
        val isRead = dataOut == null && expectedInLength > 0
        val transferLength = dataOut?.size ?: expectedInLength
        val flags: Byte = if (isRead) DIR_IN else DIR_OUT

        val cbw = ByteBuffer.allocate(CBW_LENGTH).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(CBW_SIGNATURE)
            putInt(tag)
            putInt(transferLength)
            put(flags)
            put(lun)
            put(cdb.size.toByte())
            put(cdb)
            while (position() < CBW_LENGTH) put(0)
        }.array()

        val cbwSent = conn.bulkTransfer(epOut, cbw, cbw.size, TRANSFER_TIMEOUT_MS)
        if (cbwSent != cbw.size) {
            runCatching { resetRecovery() }
            throw UsbCbwException("Failed to send USB CBW header (sent=$cbwSent).")
        }

        val dataIn = if (isRead) ByteArray(expectedInLength) else null
        try {
            if (dataOut != null && dataOut.isNotEmpty()) {
                transferBulkWithFallback(conn, epOut, dataOut, isOut = true)
            } else if (dataIn != null && dataIn.isNotEmpty()) {
                transferBulkWithFallback(conn, epIn, dataIn, isOut = false)
            }
        } catch (e: IOException) {
            // Device is still expecting data/CSW phase; reset pipe so subsequent commands don't hang.
            runCatching { resetRecovery() }
            throw e
        }

        val csw = ByteArray(CSW_LENGTH)
        val cswRead = conn.bulkTransfer(epIn, csw, csw.size, TRANSFER_TIMEOUT_MS)
        if (cswRead != CSW_LENGTH) {
            runCatching { resetRecovery() }
            throw IOException("Failed to read USB CSW status (read=$cswRead).")
        }

        val cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        val sig = cswBuf.int
        val respTag = cswBuf.int
        val residue = cswBuf.int
        val status = cswBuf.get().toInt() and 0xFF

        if (sig != CSW_SIGNATURE || respTag != tag) {
            runCatching { resetRecovery() }
            throw IOException("Invalid CSW signature or tag mismatch.")
        }

        return if (status == 0 && residue >= 0) {
            dataIn ?: ByteArray(0)
        } else {
            null
        }
    }

    private fun transferBulkWithFallback(
        conn: UsbDeviceConnection,
        ep: UsbEndpoint,
        buffer: ByteArray,
        isOut: Boolean
    ) {
        var offset = 0
        while (offset < buffer.size) {
            val slice = minOf(effectiveBulkChunkBytes, buffer.size - offset)
            val callStartMs = System.currentTimeMillis()
            val transferred = if (offset == 0 && slice == buffer.size) {
                conn.bulkTransfer(ep, buffer, slice, TRANSFER_TIMEOUT_MS)
            } else {
                conn.bulkTransfer(ep, buffer, offset, slice, TRANSFER_TIMEOUT_MS)
            }
            val callElapsedMs = System.currentTimeMillis() - callStartMs
            if (transferred <= 0) {
                // Only fall back from 64 KB -> 16 KB on a FAST failure (usbfs buffer limit),
                // NOT on a full timeout/stall where retrying immediately would waste another 15s.
                if (offset == 0 && effectiveBulkChunkBytes > FALLBACK_BULK_CHUNK_BYTES && callElapsedMs < FAST_FAIL_THRESHOLD_MS) {
                    effectiveBulkChunkBytes = FALLBACK_BULK_CHUNK_BYTES
                    continue
                }
                val verb = if (isOut) "send" else "read"
                throw IOException(
                    "Failed to $verb USB payload (done=$offset/${buffer.size}, ret=$transferred, " +
                        "chunk=$effectiveBulkChunkBytes, waited=${callElapsedMs}ms)."
                )
            }
            offset += transferred
        }
    }

    class UsbCbwException(message: String) : IOException(message)

    override fun close() {
        val conn = connection
        val intf = usbInterface
        if (conn != null) {
            if (intf != null) {
                runCatching { conn.releaseInterface(intf) }
            }
            runCatching { conn.close() }
        }
        connection = null
        usbInterface = null
        endpointIn = null
        endpointOut = null
    }
}
