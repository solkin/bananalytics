package com.bananalytics.routes

import com.bananalytics.config.BadRequestException
import com.bananalytics.config.PayloadTooLargeException
import com.bananalytics.services.StorageService
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.utils.io.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val COPY_BUFFER_SIZE = 64 * 1024

/**
 * Taking a file off a multipart request is the same job wherever it happens:
 * APKs and mappings run to tens of megabytes, so nothing here goes through the
 * heap on its way to storage.
 */

/**
 * Receives a part into a temp file, refusing it the moment it outgrows the
 * limit. The caller owns the file and must delete it.
 */
internal suspend fun PartData.FileItem.receiveFile(limit: Long, what: String, suffix: String): File =
    provider().receiveToTempFile(limit, what, suffix)

/**
 * Receives a mapping part as the gzipped file that storage wants. Callers are
 * expected to compress before sending — a mapping shrinks about tenfold — but a
 * plain file is accepted and compressed here. Returns null for an empty part;
 * the caller owns the file and must delete it.
 */
internal suspend fun PartData.FileItem.receiveMapping(limit: Long): File? =
    receiveFile(limit, "Mapping file", ".tmp").toStoredMapping()

/**
 * Receives a whole request body into a temp file, for clients that PUT a file
 * as is (`curl -T`). The caller owns the file and must delete it.
 */
internal suspend fun ApplicationCall.receiveBodyFile(limit: Long, what: String, suffix: String): File {
    request.header(HttpHeaders.ContentLength)?.toLongOrNull()?.let { declared ->
        if (declared > limit) throw PayloadTooLargeException("$what exceeds the ${mb(limit)} MB limit")
    }
    return receiveChannel().receiveToTempFile(limit, what, suffix)
}

/**
 * Turns a received mapping into the gzipped file that storage wants, taking
 * ownership of this file. Returns null for an empty one.
 */
internal suspend fun File.toStoredMapping(
    maxUncompressedBytes: Long = StorageService.MAX_UNCOMPRESSED_MAPPING_BYTES
): File? {
    if (length() == 0L) {
        delete()
        return null
    }
    if (isGzip()) {
        val uncompressedBytes = try {
            measureGzipUncompressedSize(maxUncompressedBytes)
        } catch (e: Throwable) {
            delete()
            throw e
        }
        if (uncompressedBytes == 0L) {
            delete()
            return null
        }
        return this
    }

    if (length() > maxUncompressedBytes) {
        delete()
        throw PayloadTooLargeException("Mapping file exceeds the ${mb(maxUncompressedBytes)} MB limit")
    }

    // Arrived as plain text, so it is compressed here and the original dropped.
    return try {
        gzipToTempFile()
    } finally {
        delete()
    }
}

private suspend fun File.measureGzipUncompressedSize(maxUncompressedBytes: Long): Long = withContext(Dispatchers.IO) {
    val buffer = ByteArray(COPY_BUFFER_SIZE)
    var total = 0L
    try {
        GZIPInputStream(inputStream().buffered()).use { gzip ->
            while (true) {
                val read = gzip.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxUncompressedBytes) {
                    throw PayloadTooLargeException(
                        "Decompressed mapping file exceeds the ${mb(maxUncompressedBytes)} MB limit"
                    )
                }
            }
        }
    } catch (e: IOException) {
        throw BadRequestException("Mapping file is not valid gzip")
    }
    total
}

/**
 * Receives an image — an app icon or a user avatar — together with the content
 * type it will be served as. That type is read from the bytes, never from the
 * part headers: the download endpoint hands it straight to the browser, so a
 * mislabelled upload must not be what decides how the response is interpreted.
 * The caller owns the file.
 */
internal suspend fun PartData.FileItem.receiveImage(limit: Long, what: String): Pair<File, String> {
    val received = receiveFile(limit, what, ".tmp")

    val contentType = received.imageContentType()
    if (contentType == null) {
        received.delete()
        throw BadRequestException("$what must be a PNG, JPEG or WebP image")
    }

    return received to contentType
}

/** Magic bytes of the three formats every browser renders. */
private fun File.imageContentType(): String? {
    val header = inputStream().use { it.readNBytes(12) }
    if (header.size < 12) return null

    return when {
        header.startsWith(0x89, 0x50, 0x4E, 0x47) -> "image/png"
        header.startsWith(0xFF, 0xD8, 0xFF) -> "image/jpeg"
        header.startsWith(0x52, 0x49, 0x46, 0x46) &&
            header.copyOfRange(8, 12).contentEquals("WEBP".toByteArray()) -> "image/webp"
        else -> null
    }
}

private fun ByteArray.startsWith(vararg prefix: Int): Boolean =
    prefix.withIndex().all { (i, byte) -> this[i] == byte.toByte() }

private suspend fun ByteReadChannel.receiveToTempFile(limit: Long, what: String, suffix: String): File {
    val target = File.createTempFile("bananalytics-", suffix)
    try {
        copyToFile(target, limit, what)
    } catch (e: Throwable) {
        // Nothing owns it yet, and half an upload must not stay on the disk.
        target.delete()
        throw e
    }
    return target
}

private suspend fun ByteReadChannel.copyToFile(target: File, limit: Long, what: String): Long =
    withContext(Dispatchers.IO) {
        var total = 0L
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        target.outputStream().buffered().use { out ->
            while (!isClosedForRead) {
                val read = readAvailable(buffer)
                if (read <= 0) break
                total += read
                if (total > limit) {
                    throw PayloadTooLargeException("$what exceeds the ${mb(limit)} MB limit")
                }
                out.write(buffer, 0, read)
            }
        }
        total
    }

private suspend fun File.gzipToTempFile(): File = withContext(Dispatchers.IO) {
    val gzipped = File.createTempFile("bananalytics-mapping-", ".gz")
    try {
        inputStream().buffered().use { input ->
            GZIPOutputStream(gzipped.outputStream().buffered()).use { input.copyTo(it) }
        }
    } catch (e: Throwable) {
        gzipped.delete()
        throw e
    }
    gzipped
}

/** gzip's two magic bytes are all that tells a compressed mapping from a plain one. */
private fun File.isGzip(): Boolean = inputStream().use { stream ->
    val header = ByteArray(2)
    stream.read(header) == 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()
}

internal fun mb(bytes: Long): Long = bytes / (1024 * 1024)

/**
 * The filename an uploader sends is echoed back in `Content-Disposition` when
 * a tester downloads the build, so it is reduced to a plain basename first.
 */
internal fun String?.toSafeFilename(): String {
    val basename = this?.substringAfterLast('/')?.substringAfterLast('\\').orEmpty()
    val cleaned = basename.filter { it.isLetterOrDigit() || it in "._- " }.trim().take(200)
    return cleaned.ifBlank { "app.apk" }
}
