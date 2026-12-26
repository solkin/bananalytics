package com.bananalytics.routes

import com.bananalytics.config.ApiJson
import com.bananalytics.config.BadRequestException
import com.bananalytics.config.PayloadTooLargeException
import com.bananalytics.config.UnauthorizedException
import com.bananalytics.config.dbIO
import com.bananalytics.models.CrashesSubmitRequest
import com.bananalytics.models.EventsSubmitRequest
import com.bananalytics.models.SubmitResponse
import com.bananalytics.repositories.ApiKeyRepository
import com.bananalytics.services.CrashService
import com.bananalytics.services.EventService
import com.bananalytics.services.MAX_SDK_BODY_BYTES
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.util.*

private val logger = LoggerFactory.getLogger("SdkRoutes")
private val CONTROL_CHARACTERS = Regex("\\p{Cntrl}")
private const val MAX_LOGGED_PACKAGE_LENGTH = 255
private const val READ_BUFFER_SIZE = 16 * 1024

fun Route.sdkRoutes() {
    route("/events") {
        post("/submit") {
            val app = call.authenticateByApiKey()
            val request = call.receiveLimitedJson<EventsSubmitRequest>(MAX_SDK_BODY_BYTES)
            requireMatchingPackage(request.environment.packageName, app)

            val appId = UUID.fromString(app.id)
            
            dbIO { EventService.processEvents(
                appId = appId,
                environment = request.environment,
                events = request.events,
                sessionId = request.sessionId
            ) }

            call.respond(SubmitResponse(status = 200))
        }
    }

    route("/crashes") {
        post("/submit") {
            val app = call.authenticateByApiKey()
            val request = call.receiveLimitedJson<CrashesSubmitRequest>(MAX_SDK_BODY_BYTES)
            requireMatchingPackage(request.environment.packageName, app)

            val appId = UUID.fromString(app.id)
            
            dbIO { CrashService.processCrashes(
                appId = appId,
                environment = request.environment,
                crashes = request.crashes,
                sessionId = request.sessionId
            ) }

            call.respond(SubmitResponse(status = 200))
        }
    }
}

/**
 * Reads a bounded JSON request body before deserialization so an SDK client
 * holding a public APK key cannot exhaust JVM heap with a multi-hundred-MB payload.
 */
private suspend inline fun <reified T> ApplicationCall.receiveLimitedJson(maxBytes: Long): T {
    request.header(HttpHeaders.ContentLength)?.toLongOrNull()?.let { declared ->
        if (declared > maxBytes) {
            throw PayloadTooLargeException("Request body exceeds the ${mb(maxBytes)} MB limit")
        }
    }
    val channel = receiveChannel()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(READ_BUFFER_SIZE)
    var total = 0L
    while (!channel.isClosedForRead) {
        val read = channel.readAvailable(buffer)
        if (read <= 0) break
        total += read
        if (total > maxBytes) {
            throw PayloadTooLargeException("Request body exceeds the ${mb(maxBytes)} MB limit")
        }
        out.write(buffer, 0, read)
    }
    return try {
        ApiJson.decodeFromString<T>(out.toString(Charsets.UTF_8))
    } catch (e: SerializationException) {
        throw BadRequestException("Malformed request body")
    } catch (e: IllegalArgumentException) {
        throw BadRequestException("Malformed request body")
    }
}

private fun requireMatchingPackage(received: String, app: com.bananalytics.models.AppResponse) {
    if (received == app.packageName) return
    /* The client supplies this value, so it stays on one short log line. */
    val shown = received.take(MAX_LOGGED_PACKAGE_LENGTH).replace(CONTROL_CHARACTERS, "?")
    logger.warn("Rejected SDK submission for ${app.packageName}: client package is $shown")
    throw BadRequestException("Package name mismatch")
}

private suspend fun ApplicationCall.authenticateByApiKey(): com.bananalytics.models.AppResponse {
    val apiKey = request.header("X-API-Key")
        ?: throw UnauthorizedException("Missing X-API-Key header")

    return dbIO { ApiKeyRepository.authenticate(apiKey) }
        ?: throw UnauthorizedException("Invalid API key")
}
