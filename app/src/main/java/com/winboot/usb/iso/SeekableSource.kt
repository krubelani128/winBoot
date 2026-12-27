package com.winboot.usb.iso

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Random-access read interface for streaming large (5-7 GB) ISO files
 * without loading them into memory.
 */
interface SeekableSource : Closeable {
    val length: Long
    fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int = 0, count: Int = buffer.size - dstOffset): Int
}

class FileChannelSource(
    private val channel: FileChannel,
    private val closeableOwner: Closeable? = null
) : SeekableSource {

    override val length: Long
        get() = channel.size()

    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
        if (count <= 0) return 0
        if (offset < 0 || offset >= length) return -1
        val bb = ByteBuffer.wrap(buffer, dstOffset, count)
        var total = 0
        var pos = offset
        while (bb.hasRemaining() && pos < length) {
            val read = channel.read(bb, pos)
            if (read <= 0) break
            total += read
            pos += read
        }
        return if (total == 0) -1 else total
    }

    override fun close() {
        runCatching { channel.close() }
        runCatching { closeableOwner?.close() }
    }
}

class ByteArraySource(private val data: ByteArray) : SeekableSource {
    override val length: Long
        get() = data.size.toLong()

    override fun readAt(offset: Long, buffer: ByteArray, dstOffset: Int, count: Int): Int {
        if (count <= 0) return 0
        if (offset < 0 || offset >= data.size) return -1
        val available = (data.size - offset.toInt()).coerceAtLeast(0)
        val toCopy = minOf(count, available)
        if (toCopy == 0) return -1
        System.arraycopy(data, offset.toInt(), buffer, dstOffset, toCopy)
        return toCopy
    }

    override fun close() {}
}

fun SeekableSource.readFullyAt(offset: Long, count: Int): ByteArray {
    val out = ByteArray(count)
    val read = readAt(offset, out, 0, count)
    if (read != count) {
        throw IOException("Unexpected EOF reading $count bytes at offset $offset (got $read).")
    }
    return out
}
