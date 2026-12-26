package com.bananalytics.services

import com.android.tools.r8.Diagnostic
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.retrace.ProguardMappingSupplier
import com.android.tools.r8.retrace.RetraceOptions
import com.android.tools.r8.retrace.RetraceStackTraceContext
import com.android.tools.r8.retrace.StringRetrace
import org.slf4j.LoggerFactory

object RetraceService {
    private val logger = LoggerFactory.getLogger(RetraceService::class.java)

    data class RetraceResult(
        val decodedStacktrace: String?,
        val error: String?
    )

    private const val MAX_CACHED_MAPPING_CHARS = 32L * 1024 * 1024
    private const val MAX_CACHED_MAPPINGS = 8
    private val cache = MappingCache<PreparedMapping>(MAX_CACHED_MAPPING_CHARS, MAX_CACHED_MAPPINGS) { it.sourceChars }

    private class PreparedMapping(
        val retracer: StringRetrace,
        val classes: Map<String, String>,
        val sourceChars: Long
    )

    fun retraceBatch(mappingPath: String, stacktraces: List<String>): List<RetraceResult> {
        val prepared = cache.get(mappingPath) {
            val content = StorageService.getMappingByKey(mappingPath)
                ?: throw com.bananalytics.config.NotFoundException("Mapping not found")
            prepare(content)
        }
        // R8's supplier lazily fills internal maps; serialize access to a shared instance.
        return synchronized(prepared) {
            stacktraces.map { stacktrace ->
                try {
                    val lines = mutableListOf<String>()
                    prepared.retracer.retrace(stacktrace.lines(), RetraceStackTraceContext.empty())
                        .forEach { line: String -> lines.add(deobfuscateExceptionLine(line, prepared.classes)) }
                    RetraceResult(lines.joinToString("\n"), null)
                } catch (e: Exception) {
                    logger.error("Failed to retrace stacktrace", e)
                    RetraceResult(null, e.message ?: "Unknown retrace error")
                }
            }
        }
    }

    private fun prepare(content: String): PreparedMapping {
        val diagnostics = object : DiagnosticsHandler {
            override fun error(error: Diagnostic) { logger.error("Retrace error: {}", error.diagnosticMessage) }
            override fun warning(warning: Diagnostic) { logger.warn("Retrace warning: {}", warning.diagnosticMessage) }
        }
        val supplier = ProguardMappingSupplier.builder()
            .setProguardMapProducer { content.byteInputStream() }
            .setAllowExperimental(true).build()
        val retracer = StringRetrace.create(RetraceOptions.builder(diagnostics)
            .setMappingSupplier(supplier).setVerbose(true).build())
        return PreparedMapping(retracer, buildClassMapping(content), content.length.toLong())
    }

    /**
     * Build a mapping from obfuscated class names to original class names
     * Format in mapping file: "com.example.OriginalClass -> a.b:"
     */
    private fun buildClassMapping(mappingContent: String): Map<String, String> {
        val mapping = mutableMapOf<String, String>()
        val classLineRegex = Regex("""^(\S+)\s*->\s*(\S+):$""")
        
        for (line in mappingContent.lineSequence()) {
            val match = classLineRegex.find(line)
            if (match != null) {
                val originalClass = match.groupValues[1]
                val obfuscatedClass = match.groupValues[2]
                mapping[obfuscatedClass] = originalClass
            }
        }
        
        return mapping
    }

    /**
     * Try to deobfuscate class names in exception-style lines in strict O(N) time
     * (no backtracking regex on untrusted stacktrace input), e.g.,
     * "ra.c: Some error message" or "Caused by: ra.c: Some error message".
     */
    internal fun deobfuscateExceptionLine(line: String, classMapping: Map<String, String>): String {
        // Skip lines that look like stack frames
        if (line.trimStart().startsWith("at ")) {
            return line
        }

        var searchFrom = 0
        while (searchFrom < line.length) {
            val colonIdx = line.indexOf(':', searchFrom)
            if (colonIdx < 0) return line
            searchFrom = colonIdx + 1

            var start = colonIdx
            while (start > 0 && isClassNameChar(line[start - 1])) {
                start--
            }
            if (start == colonIdx) continue

            val candidate = line.substring(start, colonIdx)
            if (!isQualifiedIdentifier(candidate)) continue
            if (candidate == "by" && line.substring(0, start).trimStart() == "Caused ") continue

            val deobfuscatedClass = classMapping[candidate] ?: continue
            logger.debug("Deobfuscated class: {} -> {}", candidate, deobfuscatedClass)
            val prefix = line.substring(0, start)
            val message = line.substring(colonIdx + 1).trimStart()
            return "$prefix$deobfuscatedClass: $message"
        }

        return line
    }

    private fun isClassNameChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '.' || c == '$'

    private fun isQualifiedIdentifier(value: String): Boolean {
        if (value.isEmpty()) return false
        var segmentStart = true
        for (c in value) {
            if (c == '.') {
                if (segmentStart) return false
                segmentStart = true
            } else if (segmentStart) {
                if (c !in 'a'..'z' && c !in 'A'..'Z' && c != '_' && c != '$') return false
                segmentStart = false
            }
        }
        return !segmentStart
    }
}
