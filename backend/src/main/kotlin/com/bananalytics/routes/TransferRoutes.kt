package com.bananalytics.routes

import com.bananalytics.config.AppConfig
import com.bananalytics.config.AppPermissions
import com.bananalytics.config.BadRequestException
import com.bananalytics.config.NotFoundException
import com.bananalytics.config.UnauthorizedException
import com.bananalytics.config.bearerToken
import com.bananalytics.config.dbIO
import com.bananalytics.models.AppVersionResponse
import com.bananalytics.repositories.AppRepository
import com.bananalytics.repositories.TransferDirection
import com.bananalytics.repositories.TransferGrant
import com.bananalytics.repositories.TransferKind
import com.bananalytics.repositories.TransferTokenRepository
import com.bananalytics.repositories.VersionRepository
import com.bananalytics.services.ApkManifestParser
import io.ktor.http.HttpHeaders
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

/**
 * Where agents upload and download files. An agent gets a one-time transfer
 * token over MCP and transfers one file directly (`curl -T` / `curl -o`), so
 * the file never passes through the model. The token rides in `Authorization`
 * rather than in the URL, which keeps it out of access logs. Every transfer
 * acts with the current role of the person who created the token.
 */
fun Route.transferRoutes() {
    put("/uploads") {
        val token = call.request.bearerToken() ?: throw UnauthorizedException("Upload token required")
        val grant = dbIO { TransferTokenRepository.claim(token, TransferDirection.UPLOAD) }
            ?: throw UnauthorizedException("Upload token is invalid, expired or already used; request a new one")
        // A token outlives nothing: its maker must still be an admin when it is used.
        AppPermissions.requireAdmin(grant.appId, grant.createdBy)

        val version = when (grant.kind) {
            TransferKind.MAPPING -> call.uploadMapping(grant)
            TransferKind.APK -> call.uploadApk(grant)
        }
        call.respond(version)
    }

    get("/downloads") {
        val token = call.request.bearerToken() ?: throw UnauthorizedException("Download token required")
        val grant = dbIO { TransferTokenRepository.claim(token, TransferDirection.DOWNLOAD) }
            ?: throw UnauthorizedException("Download token is invalid, expired or already used; request a new one")

        when (grant.kind) {
            TransferKind.MAPPING -> {
                AppPermissions.requireAnalytics(grant.appId, grant.createdBy)
                call.respondMapping(grant.appId, grant.versionId)
            }
            TransferKind.APK -> {
                val role = AppPermissions.requireAccess(grant.appId, grant.createdBy)
                if (role == "tester") {
                    val version = dbIO { VersionRepository.findById(grant.appId, grant.versionId) }
                        ?: throw NotFoundException("Version not found")
                    if (!version.publishedForTesters) throw NotFoundException("Version not found")
                }
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondApk(grant.appId, grant.versionId)
            }
        }
    }
}

private suspend fun ApplicationCall.uploadMapping(grant: TransferGrant): AppVersionResponse {
    val mapping = receiveBodyFile(AppConfig.maxApkBytes, "Mapping file", ".tmp").toStoredMapping()
        ?: throw BadRequestException("Mapping file is empty")
    try {
        if (!dbIO { VersionRepository.updateMapping(grant.appId, grant.versionId, mapping) }) {
            throw NotFoundException("Version not found")
        }
    } finally {
        mapping.delete()
    }
    return dbIO { VersionRepository.findById(grant.appId, grant.versionId) } ?: throw NotFoundException("Version not found")
}

/** The APK must be a build of this app and, when its manifest says, of this version. */
private suspend fun ApplicationCall.uploadApk(grant: TransferGrant): AppVersionResponse {
    val apk = receiveBodyFile(AppConfig.maxApkBytes, "APK", ".apk")
    try {
        if (apk.length() == 0L) throw BadRequestException("APK file is empty")
        val app = dbIO { AppRepository.findById(grant.appId) } ?: throw NotFoundException("App not found")
        val version = dbIO { VersionRepository.findById(grant.appId, grant.versionId) }
            ?: throw NotFoundException("Version not found")

        val manifest = dbIO { ApkManifestParser.read(apk) }
            ?: throw BadRequestException("Could not read AndroidManifest.xml — is this a valid APK?")
        if (manifest.packageName != app.packageName) {
            throw BadRequestException("Package name mismatch: APK is ${manifest.packageName}, app is ${app.packageName}")
        }
        if (manifest.versionCode != null && manifest.versionCode != version.versionCode) {
            throw BadRequestException("Version code mismatch: APK is ${manifest.versionCode}, the token is for ${version.versionCode}")
        }

        val filename = "${app.packageName}-${version.versionCode}.apk"
        if (!dbIO { VersionRepository.uploadApk(grant.appId, grant.versionId, apk, filename) }) {
            throw NotFoundException("Version not found")
        }
    } finally {
        apk.delete()
    }
    return dbIO { VersionRepository.findById(grant.appId, grant.versionId) } ?: throw NotFoundException("Version not found")
}
