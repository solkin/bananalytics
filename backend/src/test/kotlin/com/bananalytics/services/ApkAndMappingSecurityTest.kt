package com.bananalytics.services

import com.bananalytics.config.BadRequestException
import com.bananalytics.config.PayloadTooLargeException
import com.bananalytics.routes.toStoredMapping
import com.bananalytics.support.TestStorage
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class ApkAndMappingSecurityTest {

    @Test fun `crafted UTF-16 length in AndroidManifest does not trigger OOM and returns null`() {
        // Minimal AXML with a string pool whose first UTF-16 string claims length 0x7FFF_FFFF (2 billion chars).
        val poolSize = 40
        val totalSize = 8 + poolSize
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        // XML chunk header
        buf.putShort(0x0003) // CHUNK_XML
        buf.putShort(8)      // headerSize
        buf.putInt(totalSize)
        // String pool chunk
        buf.putShort(0x0001) // CHUNK_STRING_POOL
        buf.putShort(28)     // headerSize
        buf.putInt(poolSize) // size
        buf.putInt(1)        // stringCount
        buf.putInt(0)        // styleCount
        buf.putInt(0)        // flags (UTF-16)
        buf.putInt(32)       // stringsStart
        buf.putInt(0)        // stylesStart
        buf.putInt(0)        // offset[0] = 0
        // UTF-16 extended length with continuation bit set: 0xFFFF, 0xFFFF -> 0x7FFFFFFF chars
        buf.putShort(0xFFFF.toShort())
        buf.putShort(0xFFFF.toShort())
        buf.putInt(0)

        val apk = wrapManifestInApk(buf.array())
        try {
            assertNull(ApkManifestParser.read(apk))
        } finally {
            apk.delete()
        }
    }

    @Test fun `crafted UTF-8 length in AndroidManifest does not trigger OOM and returns null`() {
        val poolSize = 40
        val totalSize = 8 + poolSize
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0x0003)
        buf.putShort(8)
        buf.putInt(totalSize)
        buf.putShort(0x0001)
        buf.putShort(28)
        buf.putInt(poolSize)
        buf.putInt(1)        // stringCount
        buf.putInt(0)        // styleCount
        buf.putInt(1 shl 8)  // UTF8_FLAG
        buf.putInt(32)       // stringsStart
        buf.putInt(0)        // stylesStart
        buf.putInt(0)        // offset[0]
        // charCount = 1, byteLength = 0xFF 0xFF (32767 bytes > 8 remaining bytes)
        buf.put(1)
        buf.put(0xFF.toByte())
        buf.put(0xFF.toByte())

        val apk = wrapManifestInApk(buf.array())
        try {
            assertNull(ApkManifestParser.read(apk))
        } finally {
            apk.delete()
        }
    }

    @Test fun `toStoredMapping rejects gzip bombs and invalid gzip while deleting temp files`() = runBlocking {
        // 512 KB of zeroes compresses to < 1 KB, simulating a gzip bomb against a 64 KB cap.
        val bombFile = File.createTempFile("gzip-bomb-", ".gz")
        GZIPOutputStream(bombFile.outputStream()).use { it.write(ByteArray(512 * 1024)) }
        assertTrue(bombFile.length() < 4096)

        assertFailsWith<PayloadTooLargeException> {
            bombFile.toStoredMapping(maxUncompressedBytes = 64 * 1024)
        }
        assertFalse(bombFile.exists(), "Temp file must be deleted on rejection")

        // Corrupt bytes with gzip magic header
        val corrupt = File.createTempFile("gzip-corrupt-", ".gz")
        corrupt.writeBytes(byteArrayOf(0x1F.toByte(), 0x8B.toByte(), 0x00, 0x01, 0x02, 0x03))
        assertFailsWith<BadRequestException> {
            corrupt.toStoredMapping()
        }
        assertFalse(corrupt.exists(), "Corrupt temp file must be deleted on rejection")
    }

    @Test fun `decompressMappingBounded enforces decompressed ceiling`() {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write("a".repeat(100_000).toByteArray()) }
        val gzipped = baos.toByteArray()

        assertEquals(100_000, StorageService.decompressMappingBounded(gzipped, 100_000).length)
        assertFailsWith<PayloadTooLargeException> {
            StorageService.decompressMappingBounded(gzipped, 10_000)
        }
    }

    @Test fun `openMapping streams plain and gzipped mappings while enforcing the uncompressed ceiling`() {
        TestStorage.start()
        try {
            val plain = "com.example.App -> a.a:\n"
            TestStorage.objects["mappings/plain.txt"] = plain.toByteArray()
            assertEquals(plain, StorageService.openMapping("mappings/plain.txt")!!.use { it.readBytes().toString(Charsets.UTF_8) })

            val baos = ByteArrayOutputStream()
            GZIPOutputStream(baos).use { it.write("a".repeat(100_000).toByteArray()) }
            TestStorage.objects["mappings/large.txt.gz"] = baos.toByteArray()
            assertEquals(100_000, StorageService.openMapping("mappings/large.txt.gz", maxBytes = 100_000)!!.use { it.readBytes().size })
            assertFailsWith<PayloadTooLargeException> {
                StorageService.openMapping("mappings/large.txt.gz", maxBytes = 10_000)!!.use { it.readBytes() }
            }
            assertNull(StorageService.openMapping("mappings/missing.txt.gz"))
        } finally {
            TestStorage.stop()
        }
    }

    private fun wrapManifestInApk(manifestBytes: ByteArray): File {
        val apk = File.createTempFile("crafted-apk-", ".apk")
        ZipOutputStream(apk.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(manifestBytes)
            zip.closeEntry()
        }
        return apk
    }
}
