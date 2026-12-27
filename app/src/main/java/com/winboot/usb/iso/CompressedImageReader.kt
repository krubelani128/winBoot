package com.winboot.usb.iso

import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Detects and transparently decompresses `.gz`, `.xz`, and `.zip` OS/disk images
 * (e.g., Raspberry Pi OS `.img.xz`, recovery `.img.gz`, zipped `.iso`/`.img`) during Raw `dd` write.
 */
object CompressedImageReader {

    const val FORMAT_GZIP = "GZIP"
    const val FORMAT_XZ = "XZ"
    const val FORMAT_ZIP = "ZIP"

    private val GZIP_MAGIC = byteArrayOf(0x1F.toByte(), 0x8B.toByte())
    private val XZ_MAGIC = byteArrayOf(0xFD.toByte(), 0x37.toByte(), 0x7A.toByte(), 0x58.toByte(), 0x5A.toByte(), 0x00.toByte())
    private val ZIP_MAGIC = byteArrayOf(0x50.toByte(), 0x4B.toByte(), 0x03.toByte(), 0x04.toByte())

    fun detectFormat(header: ByteArray, length: Int, fileName: String = ""): String? {
        if (length >= GZIP_MAGIC.size && header[0] == GZIP_MAGIC[0] && header[1] == GZIP_MAGIC[1]) {
            return FORMAT_GZIP
        }
        if (length >= XZ_MAGIC.size && XZ_MAGIC.indices.all { header[it] == XZ_MAGIC[it] }) {
            return FORMAT_XZ
        }
        if (length >= ZIP_MAGIC.size && ZIP_MAGIC.indices.all { header[it] == ZIP_MAGIC[it] }) {
            return FORMAT_ZIP
        }
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".gz") || lower.endsWith(".gzip") -> FORMAT_GZIP
            lower.endsWith(".xz") -> FORMAT_XZ
            lower.endsWith(".zip") -> FORMAT_ZIP
            else -> null
        }
    }

    data class OpenedImageStream(
        val inputStream: InputStream,
        val format: String?,
        val innerEntryName: String? = null,
        val knownUncompressedSize: Long = -1L
    )

    /**
     * Wraps a raw InputStream in the matching decompression stream if it is GZIP/XZ/ZIP.
     * For ZIP archives, automatically selects the first disk-image entry (`.img`, `.iso`, `.raw`, `.bin`),
     * falling back to the first non-directory entry.
     */
    fun openDecompressed(rawStream: InputStream, format: String?): OpenedImageStream {
        val buffered = if (rawStream is BufferedInputStream) rawStream else BufferedInputStream(rawStream, 64 * 1024)
        return when (format) {
            FORMAT_GZIP -> OpenedImageStream(GZIPInputStream(buffered, 64 * 1024), FORMAT_GZIP)
            FORMAT_XZ -> OpenedImageStream(XZInputStream(buffered), FORMAT_XZ)
            FORMAT_ZIP -> {
                val zis = ZipInputStream(buffered)
                var chosenName: String? = null
                var chosenSize = -1L
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val lower = entry.name.lowercase()
                    val isImageExt = lower.endsWith(".img") || lower.endsWith(".iso") ||
                        lower.endsWith(".raw") || lower.endsWith(".bin")
                    if (isImageExt || chosenName == null) {
                        chosenName = entry.name
                        chosenSize = entry.size
                        if (isImageExt) break
                    }
                }
                if (chosenName == null) {
                    runCatching { zis.close() }
                    throw IOException("ZIP archive does not contain any bootable image file.")
                }
                OpenedImageStream(zis, FORMAT_ZIP, innerEntryName = chosenName, knownUncompressedSize = chosenSize)
            }
            else -> OpenedImageStream(buffered, null)
        }
    }
}
