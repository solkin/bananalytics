package com.bananalytics.routes

import com.bananalytics.config.*
import com.bananalytics.models.*
import com.bananalytics.repositories.UserRepository
import com.bananalytics.services.AuthRateLimiter
import com.bananalytics.services.AuthService
import com.bananalytics.services.EmailService
import com.bananalytics.services.IncorrectPasswordException
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.slf4j.LoggerFactory
import java.io.File
import java.util.*

private val logger = LoggerFactory.getLogger("AuthRoutes")

/** An avatar is a small square image; anything bigger arrived by mistake. */
private const val MAX_AVATAR_BYTES = 1L * 1024 * 1024

/**
 * These routes sit outside the authenticated block — login and registration
 * live here too — so the ones that act on the signed-in person resolve the
 * session themselves.
 */
private suspend fun ApplicationCall.requireSessionUser(): UserResponse {
    val sessionId = getSessionId()
        ?: throw UnauthorizedException("Not authenticated")
    return dbIO { AuthService.getUserBySession(sessionId) }
        ?: throw UnauthorizedException("Session expired")
}

private inline fun runRateLimited(endpoint: String, clientIp: String, detail: String = "", check: () -> Unit) {
    try {
        check()
    } catch (e: TooManyRequestsException) {
        if (detail.isEmpty()) {
            logger.warn("Rate limited {} ip={} retryAfter={}s", endpoint, clientIp, e.retryAfterSeconds)
        } else {
            logger.warn("Rate limited {} {} ip={} retryAfter={}s", endpoint, detail, clientIp, e.retryAfterSeconds)
        }
        throw e
    }
}

fun Route.authRoutes(rateLimiter: AuthRateLimiter) {
    route("/auth") {
        // Get config (registration enabled, etc.)
        get("/config") {
            call.respond(ConfigResponse(
                registrationEnabled = AppConfig.registrationEnabled,
                smtpConfigured = EmailService.isConfigured
            ))
        }

        // Get invitation info by token
        get("/invite/{token}") {
            val client = rateLimiter.ipResolver.resolve(call)
            runRateLimited("invite-lookup", client.ip) {
                rateLimiter.checkInviteLookupIp(client.rateLimitKey)
            }

            val token = call.parameters["token"]
                ?: throw BadRequestException("Token is required")

            val email = dbIO { AuthService.getEmailFromInviteToken(token) }
                ?: throw NotFoundException("Invalid or expired invitation")

            call.respond(mapOf("email" to email))
        }

        // Register
        post("/register") {
            val client = rateLimiter.ipResolver.resolve(call)
            runRateLimited("register", client.ip) {
                rateLimiter.checkRegisterIp(client.rateLimitKey)
            }

            val request = call.receive<RegisterRequest>()
            val email = AuthService.normalizeEmail(request.email)
            runRateLimited("register", client.ip, "email=${sanitizeForLog(email)}") {
                rateLimiter.checkRegisterEmail(email)
            }

            val (user, sessionId) = dbIO { AuthService.register(
                email = email,
                password = request.password,
                name = request.name,
                inviteToken = request.inviteToken
            ) }

            call.setSessionCookie(sessionId)
            call.respond(HttpStatusCode.Created, AuthResponse(user = user))
        }

        // Login
        post("/login") {
            val client = rateLimiter.ipResolver.resolve(call)
            runRateLimited("login", client.ip) {
                rateLimiter.checkLoginIp(client.rateLimitKey)
            }

            val request = call.receive<LoginRequest>()
            val email = AuthService.normalizeEmail(request.email)
            val safeEmail = sanitizeForLog(email)
            runRateLimited("login", client.ip, "email=$safeEmail") {
                rateLimiter.checkLoginEmail(email)
            }

            val (user, sessionId) = try {
                dbIO { AuthService.login(email = email, password = request.password) }
            } catch (e: UnauthorizedException) {
                val failures = rateLimiter.recordLoginFailure(email)
                logger.warn("Failed login attempt email={} ip={} failures={}", safeEmail, client.ip, failures)
                throw e
            }

            rateLimiter.clearLoginFailures(email)
            call.setSessionCookie(sessionId)
            call.respond(AuthResponse(user = user))
        }

        // Logout
        post("/logout") {
            val sessionId = call.getSessionId()
            if (sessionId != null) {
                dbIO { AuthService.logout(sessionId) }
            }
            call.clearSessionCookie()
            call.respond(HttpStatusCode.NoContent)
        }

        // Get current user
        get("/me") {
            call.respond(AuthResponse(user = call.requireSessionUser()))
        }

        // Update current user's profile (name)
        put("/me") {
            val user = call.requireSessionUser()

            val request = call.receive<UpdateProfileRequest>()
            val updated = dbIO { AuthService.updateProfile(UUID.fromString(user.id), request.name) }
            call.respond(AuthResponse(user = updated))
        }

        // Upload or replace the current user's avatar
        put("/me/avatar") {
            val user = call.requireSessionUser()

            var received: Pair<File, String>? = null

            try {
                val multipart = call.receiveMultipart()
                multipart.forEachPart { part ->
                    try {
                        when (part) {
                            is PartData.FileItem -> {
                                // Only the first avatar part counts; a second one
                                // would otherwise leave its temp file behind.
                                if (part.name == "avatar" && received == null) {
                                    received = part.receiveImage(MAX_AVATAR_BYTES, "Avatar")
                                }
                            }
                            else -> {}
                        }
                    } finally {
                        part.release()
                    }
                }

                val (file, contentType) = received
                    ?: throw BadRequestException("Avatar file is required")

                val userId = UUID.fromString(user.id)
                if (!dbIO { UserRepository.updateAvatar(userId, file, contentType) }) {
                    throw UnauthorizedException("User not found")
                }

                call.respond(AuthResponse(user = dbIO { UserRepository.findById(userId) }!!))
            } finally {
                received?.first?.delete()
            }
        }

        // Remove the avatar — the UI falls back to the generated initial
        delete("/me/avatar") {
            val user = call.requireSessionUser()
            val userId = UUID.fromString(user.id)

            if (!dbIO { UserRepository.deleteAvatar(userId) }) {
                throw NotFoundException("Avatar not found")
            }

            call.respond(AuthResponse(user = dbIO { UserRepository.findById(userId) }!!))
        }

        // Change current user's password
        post("/change-password") {
            val user = call.requireSessionUser()
            val client = rateLimiter.ipResolver.resolve(call)
            runRateLimited("change-password", client.ip, "user=${user.id}") {
                rateLimiter.checkChangePasswordIp(client.rateLimitKey)
                rateLimiter.checkChangePasswordUser(user.id)
            }

            val request = call.receive<ChangePasswordRequest>()
            val newSessionId = try {
                dbIO { AuthService.changePassword(
                    UUID.fromString(user.id),
                    user.email,
                    request.currentPassword,
                    request.newPassword,
                ) }
            } catch (e: IncorrectPasswordException) {
                val failures = rateLimiter.recordChangePasswordFailure(user.id)
                logger.warn("Failed password change user={} ip={} failures={}", user.id, client.ip, failures)
                throw e
            }

            rateLimiter.clearChangePasswordFailures(user.id)
            call.setSessionCookie(newSessionId)
            call.respond(HttpStatusCode.NoContent)
        }
    }
}
