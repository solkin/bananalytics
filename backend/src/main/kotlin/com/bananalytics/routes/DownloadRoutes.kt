package com.bananalytics.routes

import com.bananalytics.config.dbIO
import com.bananalytics.config.NotFoundException
import com.bananalytics.repositories.DownloadTokenRepository
import com.bananalytics.repositories.VersionRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.*

private val APK_CONTENT_TYPE = ContentType.parse("application/vnd.android.package-archive")

fun Route.downloadRoutes() {
    // Public download via token (no authentication required)
    get("/download/{token}") {
        val token = call.parameters["token"]
            ?: throw NotFoundException("Invalid token")

        val tokenInfo = dbIO { DownloadTokenRepository.findValidByToken(token) }
            ?: throw NotFoundException("Invalid or expired download link")

        call.respondApk(tokenInfo.appId, tokenInfo.versionId)
    }
}

/**
 * Serves a version's APK straight from storage. A build runs to tens of
 * megabytes, so it is streamed rather than read into memory — otherwise every
 * concurrent tester download would cost another copy of it in heap.
 */
internal suspend fun ApplicationCall.respondApk(appId: UUID, versionId: UUID) {
    val apkInfo = dbIO { VersionRepository.getApkInfo(appId, versionId) }
        ?: throw NotFoundException("Version not found")
    if (apkInfo.first == null) {
        throw NotFoundException("APK not found")
    }

    val stream = dbIO { VersionRepository.openApk(appId, versionId) }
        ?: throw NotFoundException("APK not found")

    var handedOff = false
    try {
        response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(
                ContentDisposition.Parameters.FileName,
                apkInfo.third ?: "app.apk"
            ).toString()
        )
        respondOutputStream(APK_CONTENT_TYPE, contentLength = apkInfo.second) {
            handedOff = true
            val out = this
            withContext(Dispatchers.IO) { stream.use { it.copyTo(out) } }
        }
    } catch (e: Throwable) {
        if (!handedOff) withContext(NonCancellable + Dispatchers.IO) { stream.close() }
        throw e
    }
}

/**
 * Serves a version's R8/ProGuard mapping as plain UTF-8 text, streaming and
 * decompressing on the fly so large mappings never sit in heap.
 */
internal suspend fun ApplicationCall.respondMapping(appId: UUID, versionId: UUID) {
    val (versionCode, mappingPath) = dbIO { VersionRepository.getMappingInfo(appId, versionId) }
        ?: throw NotFoundException("Version not found")
    if (mappingPath == null) {
        throw NotFoundException("Mapping not found")
    }

    val stream = dbIO { VersionRepository.openMapping(mappingPath) }
        ?: throw NotFoundException("Mapping not found")

    var handedOff = false
    try {
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(
                ContentDisposition.Parameters.FileName,
                "mapping-$versionCode.txt"
            ).toString()
        )
        respondOutputStream(ContentType.Text.Plain.withCharset(Charsets.UTF_8)) {
            handedOff = true
            val out = this
            withContext(Dispatchers.IO) { stream.use { it.copyTo(out) } }
        }
    } catch (e: Throwable) {
        if (!handedOff) withContext(NonCancellable + Dispatchers.IO) { stream.close() }
        throw e
    }
}
