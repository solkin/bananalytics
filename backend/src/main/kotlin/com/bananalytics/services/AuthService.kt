package com.bananalytics.services

import at.favre.lib.crypto.bcrypt.BCrypt
import com.bananalytics.config.ApiException
import com.bananalytics.config.AppConfig
import com.bananalytics.config.BadRequestException
import com.bananalytics.config.UnauthorizedException
import com.bananalytics.models.UserResponse
import com.bananalytics.repositories.AppAccessRepository
import com.bananalytics.repositories.InvitationRepository
import com.bananalytics.repositories.SessionRepository
import com.bananalytics.repositories.UserRepository
import io.ktor.http.*
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.*

/** Thrown when the current password supplied to changePassword does not match. */
class IncorrectPasswordException :
    ApiException(HttpStatusCode.BadRequest, "bad_request", "Current password is incorrect")

object AuthService {
    private const val BCRYPT_COST = 12
    private const val MAX_EMAIL_LENGTH = 254
    private const val MIN_PASSWORD_LENGTH = 6
    private const val MAX_PASSWORD_LENGTH = 128
    private val EMAIL_SHAPE = Regex("^[^@\\s]+@[^@\\s]+$")

    private val bcryptHasher = BCrypt.withDefaults()
    private val bcryptVerifier = BCrypt.verifyer()

    /**
     * Used to equalize response time when a login targets an unknown email so the
     * login endpoint cannot be used as a timing-based account-existence oracle.
     */
    private val dummyPasswordHash: String by lazy {
        bcryptHasher.hashToString(BCRYPT_COST, "bananalytics-constant-time-dummy".toCharArray())
    }

    fun normalizeEmail(email: String): String = email.trim().lowercase(Locale.ROOT)

    fun register(email: String, password: String, name: String?, inviteToken: String? = null): Pair<UserResponse, UUID> {
        val normalizedEmail = normalizeEmail(email)
        if (normalizedEmail.isEmpty() || normalizedEmail.length > MAX_EMAIL_LENGTH || !EMAIL_SHAPE.matches(normalizedEmail)) {
            throw BadRequestException("Invalid email")
        }
        if (password.length < MIN_PASSWORD_LENGTH) {
            throw BadRequestException("Password must be at least $MIN_PASSWORD_LENGTH characters")
        }
        if (password.length > MAX_PASSWORD_LENGTH) {
            throw BadRequestException("Password must be at most $MAX_PASSWORD_LENGTH characters")
        }
        if (inviteToken == null && !AppConfig.registrationEnabled) {
            throw BadRequestException("Registration is disabled")
        }

        // Reject invalid/mismatched invitations before spending CPU on BCrypt,
        // while keeping BCrypt outside the row-locking transaction below.
        if (inviteToken != null) {
            val preview = InvitationRepository.findValidByToken(inviteToken)
                ?: throw BadRequestException("Invalid or expired invitation")
            if (normalizeEmail(preview.email) != normalizedEmail) {
                throw BadRequestException("Email does not match invitation")
            }
        }

        val passwordHash = bcryptHasher.hashToString(BCRYPT_COST, password.toCharArray())
        return transaction {
            val invitation = inviteToken?.let {
                InvitationRepository.findValidByToken(it, lock = true)
                    ?: throw BadRequestException("Invalid or expired invitation")
            }
            if (invitation != null && normalizeEmail(invitation.email) != normalizedEmail) {
                throw BadRequestException("Email does not match invitation")
            }
            if (UserRepository.findByEmail(normalizedEmail) != null) {
                throw BadRequestException("Email already registered")
            }
            val user = UserRepository.create(normalizedEmail, passwordHash, name?.trim()?.takeIf { it.isNotEmpty() })
            val userId = UUID.fromString(user.id)
            if (invitation != null) {
                AppAccessRepository.grantAccess(invitation.appId, userId, invitation.role)
                InvitationRepository.delete(invitation.id)
            }
            user to SessionRepository.create(userId)
        }
    }

    fun getEmailFromInviteToken(token: String): String? =
        InvitationRepository.findValidByToken(token)?.email

    fun login(email: String, password: String): Pair<UserResponse, UUID> {
        val normalizedEmail = normalizeEmail(email)
        if (normalizedEmail.isEmpty() || password.isEmpty() || password.length > MAX_PASSWORD_LENGTH) {
            throw UnauthorizedException("Invalid email or password")
        }

        val passwordHash = UserRepository.getPasswordHash(normalizedEmail)
        if (passwordHash == null) {
            bcryptVerifier.verify(password.toCharArray(), dummyPasswordHash)
            throw UnauthorizedException("Invalid email or password")
        }

        val result = bcryptVerifier.verify(password.toCharArray(), passwordHash)
        if (!result.verified) {
            throw UnauthorizedException("Invalid email or password")
        }

        val user = UserRepository.findByEmail(normalizedEmail)
            ?: throw UnauthorizedException("Invalid email or password")

        val sessionId = SessionRepository.create(UUID.fromString(user.id))

        return user to sessionId
    }

    fun logout(sessionId: UUID) {
        SessionRepository.delete(sessionId)
    }

    fun getUserBySession(sessionId: UUID): UserResponse? {
        return SessionRepository.findUserBySessionId(sessionId)
    }

    fun extendSession(sessionId: UUID) {
        SessionRepository.extend(sessionId)
    }

    fun updateProfile(userId: UUID, name: String?): UserResponse {
        UserRepository.update(userId, name?.trim())
        return UserRepository.findById(userId)
            ?: throw UnauthorizedException("User not found")
    }

    /**
     * Changes the user's password, revokes every existing session for the account,
     * and issues a fresh session ID for the caller so stolen sessions cannot survive.
     */
    fun changePassword(userId: UUID, email: String, currentPassword: String, newPassword: String): UUID {
        if (newPassword.length < MIN_PASSWORD_LENGTH) {
            throw BadRequestException("Password must be at least $MIN_PASSWORD_LENGTH characters")
        }
        if (newPassword.length > MAX_PASSWORD_LENGTH) {
            throw BadRequestException("Password must be at most $MAX_PASSWORD_LENGTH characters")
        }
        if (currentPassword.length > MAX_PASSWORD_LENGTH) {
            throw IncorrectPasswordException()
        }
        val hash = UserRepository.getPasswordHash(normalizeEmail(email))
            ?: throw UnauthorizedException("User not found")
        if (!bcryptVerifier.verify(currentPassword.toCharArray(), hash).verified) {
            throw IncorrectPasswordException()
        }
        val newHash = bcryptHasher.hashToString(BCRYPT_COST, newPassword.toCharArray())
        return transaction {
            if (!UserRepository.updatePassword(userId, newHash)) {
                throw UnauthorizedException("User not found")
            }
            SessionRepository.deleteByUserId(userId)
            SessionRepository.create(userId)
        }
    }
}
