package com.winboot.usb.iso

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

data class IsoChecksumResult(
    val sha256: String,
    val md5: String,
    val bytesRead: Long
)

/**
 * Computes SHA-256 and MD5 checksums for an ISO/IMG file in a single streaming pass.
 */
object IsoChecksum {

    enum class MatchStatus { NONE, MATCH_SHA256, MATCH_MD5, MISMATCH, INVALID_INPUT }

    suspend fun compute(
        context: Context,
        uri: Uri,
        totalBytesHint: Long,
        onProgress: (fraction: Float, bytesRead: Long) -> Unit
    ): IsoChecksumResult = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open image file for checksum calculation.")
        input.use { stream ->
            computeStream(stream, totalBytesHint, onProgress)
        }
    }

    internal suspend fun computeStream(
        stream: InputStream,
        totalBytesHint: Long,
        onProgress: (fraction: Float, bytesRead: Long) -> Unit = { _, _ -> }
    ): IsoChecksumResult {
        val sha256 = MessageDigest.getInstance("SHA-256")
        val md5 = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(512 * 1024)
        var readTotal = 0L
        var lastReportMs = 0L
        val safeTotal = totalBytesHint.coerceAtLeast(1L)

        while (true) {
            coroutineContext.ensureActive()
            val n = stream.read(buffer)
            if (n <= 0) break
            sha256.update(buffer, 0, n)
            md5.update(buffer, 0, n)
            readTotal += n.toLong()
            val now = System.currentTimeMillis()
            if (now - lastReportMs >= 200L) {
                lastReportMs = now
                onProgress((readTotal.toFloat() / safeTotal.toFloat()).coerceIn(0f, 0.99f), readTotal)
            }
        }
        onProgress(1f, readTotal)
        return IsoChecksumResult(
            sha256 = sha256.digest().toHex(),
            md5 = md5.digest().toHex(),
            bytesRead = readTotal
        )
    }

    fun compareHash(expectedRaw: String, actualSha256: String, actualMd5: String): MatchStatus {
        val cleaned = expectedRaw.trim().lowercase().replace(Regex("[\\s:-]"), "")
        if (cleaned.isEmpty()) return MatchStatus.NONE
        if (!cleaned.matches(Regex("^[0-9a-f]+$"))) return MatchStatus.INVALID_INPUT
        return when (cleaned.length) {
            64 -> if (cleaned == actualSha256.lowercase()) MatchStatus.MATCH_SHA256 else MatchStatus.MISMATCH
            32 -> if (cleaned == actualMd5.lowercase()) MatchStatus.MATCH_MD5 else MatchStatus.MISMATCH
            else -> MatchStatus.INVALID_INPUT
        }
    }

    internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
