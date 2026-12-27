package com.winboot.usb.fs

import com.winboot.usb.model.LogLevel
import com.winboot.usb.usb.BlockAccess
import java.io.Closeable
import java.io.IOException

/**
 * Callback object invoked from native libntfs-3g / mkntfs code (C) to read/write
 * 64 KB-batched blocks directly through Android's USB OTG BlockAccess transport.
 */
class NtfsBlockCallback(
    private val disk: BlockAccess,
    private val blockSize: Int,
    private val onLogMessage: ((LogLevel, String) -> Unit)? = null
) {
    @Suppress("unused") // Invoked via JNI
    fun readBlocks(lba: Long, blockCount: Int, outBuffer: ByteArray): Int {
        return try {
            val data = disk.readBlocks(lba, blockCount, blockSize)
            val copyLen = minOf(data.size, outBuffer.size)
            System.arraycopy(data, 0, outBuffer, 0, copyLen)
            0
        } catch (e: Throwable) {
            onLogMessage?.invoke(LogLevel.ERROR, "NTFS read error at LBA $lba: ${e.message}")
            -1
        }
    }

    @Suppress("unused") // Invoked via JNI
    fun writeBlocks(lba: Long, blockCount: Int, inBuffer: ByteArray): Int {
        return try {
            val expectedBytes = blockCount * blockSize
            val payload = if (inBuffer.size == expectedBytes) inBuffer else inBuffer.copyOf(expectedBytes)
            disk.writeBlocks(lba, payload, blockSize)
            0
        } catch (e: Throwable) {
            onLogMessage?.invoke(LogLevel.ERROR, "NTFS write error at LBA $lba: ${e.message}")
            -1
        }
    }

    @Suppress("unused") // Invoked via JNI
    fun onLog(level: Int, message: String) {
        val mapped = when (level) {
            2 -> LogLevel.ERROR
            1 -> LogLevel.WARN
            else -> LogLevel.INFO
        }
        onLogMessage?.invoke(mapped, "[NTFS] $message")
    }
}

/**
 * Safe JNI wrapper around embedded libntfs-3g + mkntfs (NTFS 3.1, no 4 GB file limit,
 * full B+ tree directory indexing, case-insensitive lookups, Windows-compatible $UpCase CRC).
 */
object NtfsNative {
    const val DEFAULT_CLUSTER_SIZE = 4096
    const val MAX_NTFS_LABEL_LENGTH = 32

    private val loadResult: Result<Unit> = runCatching {
        System.loadLibrary("winboot_ntfs")
    }

    val isAvailable: Boolean
        get() = loadResult.isSuccess

    fun requireAvailable() {
        loadResult.getOrElse { err ->
            throw IOException("Native NTFS engine failed to load: ${err.message}", err)
        }
    }

    fun sanitizeVolumeLabel(raw: String): String {
        val cleaned = raw.trim()
            .filter { ch -> ch.code in 0x20..0x7E && ch !in "\\/:*?\"<>|" }
            .take(MAX_NTFS_LABEL_LENGTH)
            .trim()
        return cleaned.ifBlank { "WINBOOT" }
    }

    @JvmStatic
    private external fun nativeFormat(
        callback: NtfsBlockCallback,
        partStartLba: Long,
        sectorCount: Long,
        blockSize: Int,
        volumeLabel: String,
        clusterSize: Int
    ): Int

    @JvmStatic
    private external fun nativeOpen(
        callback: NtfsBlockCallback,
        partStartLba: Long,
        sectorCount: Long,
        blockSize: Int,
        readOnly: Boolean
    ): Long

    @JvmStatic
    private external fun nativeMkdir(handle: Long, relPath: String): Int

    @JvmStatic
    private external fun nativeCreateFile(handle: Long, relPath: String): Long

    @JvmStatic
    private external fun nativeWriteFile(
        volHandle: Long,
        fileHandle: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int
    ): Long

    @JvmStatic
    private external fun nativeCloseFile(volHandle: Long, fileHandle: Long): Int

    @JvmStatic
    private external fun nativeStatFile(handle: Long, relPath: String): Long

    @JvmStatic
    private external fun nativeGetUsedBytes(handle: Long): Long

    @JvmStatic
    private external fun nativeGetLastError(handle: Long): String

    @JvmStatic
    private external fun nativeGetGlobalError(): String

    @JvmStatic
    private external fun nativeClose(handle: Long): Int

    fun format(
        disk: BlockAccess,
        partitionStartLba: Long,
        sectorCount: Long,
        blockSize: Int,
        volumeLabel: String,
        clusterSize: Int = DEFAULT_CLUSTER_SIZE,
        onLog: ((LogLevel, String) -> Unit)? = null
    ) {
        requireAvailable()
        val label = sanitizeVolumeLabel(volumeLabel)
        val callback = NtfsBlockCallback(disk, blockSize, onLog)
        val rc = nativeFormat(callback, partitionStartLba, sectorCount, blockSize, label, clusterSize)
        if (rc != 0) {
            val detail = runCatching { nativeGetGlobalError() }.getOrDefault("")
            throw IOException("NTFS format failed (rc=$rc)${if (detail.isNotBlank()) ": $detail" else "."}")
        }
    }

    fun openVolume(
        disk: BlockAccess,
        partitionStartLba: Long,
        sectorCount: Long,
        blockSize: Int,
        readOnly: Boolean,
        onLog: ((LogLevel, String) -> Unit)? = null
    ): NtfsVolume {
        requireAvailable()
        val callback = NtfsBlockCallback(disk, blockSize, onLog)
        val handle = nativeOpen(callback, partitionStartLba, sectorCount, blockSize, readOnly)
        if (handle == 0L) {
            val detail = runCatching { nativeGetGlobalError() }.getOrDefault("Failed to mount NTFS volume.")
            throw IOException("Failed to mount NTFS volume: $detail")
        }
        return NtfsVolume(handle)
    }

    class NtfsVolume internal constructor(private var handle: Long) : Closeable {

        private fun ensureOpen(): Long {
            if (handle == 0L) throw IOException("NTFS volume handle is already closed.")
            return handle
        }

        fun mkdir(relativePath: String) {
            val h = ensureOpen()
            if (nativeMkdir(h, relativePath) != 0) {
                throw IOException("Failed to create NTFS directory '$relativePath': ${nativeGetLastError(h)}")
            }
        }

        fun writeFile(relativePath: String, bytes: ByteArray) {
            writeFileStream(relativePath, bytes.size.toLong()) { writer ->
                if (bytes.isNotEmpty()) writer(bytes, 0, bytes.size)
            }
        }

        fun writeFileStream(
            relativePath: String,
            expectedSize: Long,
            producer: (writeChunk: (ByteArray, Int, Int) -> Unit) -> Unit
        ) {
            val h = ensureOpen()
            val fileHandle = nativeCreateFile(h, relativePath)
            if (fileHandle == 0L) {
                throw IOException("Failed to create NTFS file '$relativePath': ${nativeGetLastError(h)}")
            }
            var totalWritten = 0L
            var closeNeeded = true
            try {
                producer { buf, off, len ->
                    if (len <= 0) return@producer
                    val bw = nativeWriteFile(h, fileHandle, buf, off, len)
                    if (bw != len.toLong()) {
                        throw IOException("NTFS write failed for '$relativePath' (wrote $bw/$len): ${nativeGetLastError(h)}")
                    }
                    totalWritten += bw
                }
                closeNeeded = false
                if (nativeCloseFile(h, fileHandle) != 0) {
                    throw IOException("Failed to finalize NTFS file '$relativePath': ${nativeGetLastError(h)}")
                }
                if (expectedSize >= 0L && totalWritten != expectedSize) {
                    throw IOException(
                        "Incomplete NTFS write for '$relativePath': wrote $totalWritten bytes, expected $expectedSize bytes."
                    )
                }
            } finally {
                if (closeNeeded) {
                    runCatching { nativeCloseFile(h, fileHandle) }
                }
            }
        }

        fun statFile(relativePath: String): Long = nativeStatFile(ensureOpen(), relativePath)

        fun getUsedBytes(): Long = nativeGetUsedBytes(ensureOpen())

        override fun close() {
            val h = handle
            if (h != 0L) {
                handle = 0L
                val rc = nativeClose(h)
                if (rc != 0) {
                    val detail = runCatching { nativeGetGlobalError() }.getOrDefault("")
                    throw IOException("Failed to flush/unmount NTFS volume (rc=$rc)${if (detail.isNotBlank()) ": $detail" else "."}")
                }
            }
        }
    }
}
