package com.bananalytics.services

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RetraceServiceTest {

    @Test fun `deobfuscates plain, prefixed, and inner class exception lines`() {
        val mapping = mapOf(
            "ra.c" to "com.example.MyException",
            "ra.c\$a" to "com.example.MyException\$Inner",
            "by" to "com.example.CollidingClass"
        )
        assertEquals(
            "com.example.MyException: boom",
            RetraceService.deobfuscateExceptionLine("ra.c: boom", mapping)
        )
        assertEquals(
            "Caused by: com.example.MyException: inner cause",
            RetraceService.deobfuscateExceptionLine("Caused by: ra.c: inner cause", mapping)
        )
        assertEquals(
            "com.example.MyException\$Inner: nested",
            RetraceService.deobfuscateExceptionLine("ra.c\$a: nested", mapping)
        )
        assertEquals(
            "    at ra.c.run(SourceFile:12)",
            RetraceService.deobfuscateExceptionLine("    at ra.c.run(SourceFile:12)", mapping)
        )
    }

    @Test fun `deobfuscateExceptionLine runs in linear time on adversarial long lines`() {
        val mapping = mapOf("a.b" to "com.example.Target")
        val noColon = "a.".repeat(100_000) + "a"
        val manyColons = "a.b.c:".repeat(30_000)

        val start = System.nanoTime()
        assertEquals(noColon, RetraceService.deobfuscateExceptionLine(noColon, mapping))
        assertEquals(manyColons, RetraceService.deobfuscateExceptionLine(manyColons, mapping))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertTrue(elapsedMs < 500, "Expected linear-time scan (< 500ms), took ${elapsedMs}ms")
    }
}
