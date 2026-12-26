package com.bananalytics.services

import com.bananalytics.config.ClientIpResolver
import com.bananalytics.config.OAuthException
import com.bananalytics.config.TooManyRequestsException
import io.ktor.http.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory rate limiter and progressive failure lockout for auth and OAuth endpoints.
 *
 * Designed as an Application-scoped instance (no global state) with bounded maps so
 * high-cardinality IP or email floods cannot exhaust heap memory.
 */
class AuthRateLimiter(
    private val clock: () -> Long = System::currentTimeMillis,
    val ipResolver: ClientIpResolver = ClientIpResolver.fromEnv(),
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    private val windows = SlidingWindowStore(maxEntries)
    private val lockouts = FailureBackoffStore(
        freeAttempts = LOGIN_FREE_ATTEMPTS,
        baseLockMs = LOGIN_BASE_LOCK_MS,
        maxLockMs = LOGIN_MAX_LOCK_MS,
        resetAfterMs = LOCKOUT_RESET_MS,
        maxEntries = maxEntries
    )

    // --- Auth endpoints ---

    fun checkLoginIp(ipKey: String) {
        enforceApiWindow("login:ip:$ipKey", LOGIN_IP_LIMIT, FIVE_MINUTES_MS)
    }

    fun checkLoginEmail(normalizedEmail: String) {
        val retryAfter = lockouts.checkLocked("login:email:$normalizedEmail", clock())
        if (retryAfter != null) {
            throw TooManyRequestsException(retryAfter, retryMessage(retryAfter))
        }
    }

    fun recordLoginFailure(normalizedEmail: String): Int =
        lockouts.recordFailure("login:email:$normalizedEmail", clock())

    fun clearLoginFailures(normalizedEmail: String) {
        lockouts.clear("login:email:$normalizedEmail")
    }

    fun checkRegisterIp(ipKey: String) {
        enforceApiWindow("register:ip:$ipKey", REGISTER_IP_LIMIT, FIFTEEN_MINUTES_MS)
    }

    fun checkRegisterEmail(normalizedEmail: String) {
        enforceApiWindow("register:email:$normalizedEmail", REGISTER_EMAIL_LIMIT, FIFTEEN_MINUTES_MS)
    }

    fun checkInviteLookupIp(ipKey: String) {
        enforceApiWindow("invite:ip:$ipKey", INVITE_IP_LIMIT, FIFTEEN_MINUTES_MS)
    }

    fun checkChangePasswordIp(ipKey: String) {
        enforceApiWindow("chgpw:ip:$ipKey", CHANGE_PASSWORD_IP_LIMIT, FIFTEEN_MINUTES_MS)
    }

    fun checkChangePasswordUser(userId: String) {
        val retryAfter = lockouts.checkLocked("chgpw:user:$userId", clock())
        if (retryAfter != null) {
            throw TooManyRequestsException(retryAfter, retryMessage(retryAfter))
        }
    }

    fun recordChangePasswordFailure(userId: String): Int =
        lockouts.recordFailure("chgpw:user:$userId", clock())

    fun clearChangePasswordFailures(userId: String) {
        lockouts.clear("chgpw:user:$userId")
    }

    // --- OAuth endpoints (RFC 6749 error shape) ---

    fun checkOAuthTokenIp(ipKey: String) {
        enforceOAuthWindow("oauth:token:ip:$ipKey", OAUTH_TOKEN_IP_LIMIT, FIVE_MINUTES_MS)
    }

    fun checkOAuthTokenClient(clientId: String) {
        enforceOAuthWindow("oauth:token:client:$clientId", OAUTH_TOKEN_CLIENT_LIMIT, FIVE_MINUTES_MS)
    }

    fun checkOAuthRegisterIp(ipKey: String) {
        enforceOAuthWindow("oauth:register:ip:$ipKey", OAUTH_REGISTER_IP_LIMIT, FIFTEEN_MINUTES_MS)
    }

    fun checkOAuthAuthorize(ipKey: String, userId: String) {
        enforceOAuthWindow("oauth:authorize:ip:$ipKey", OAUTH_AUTHORIZE_IP_LIMIT, FIVE_MINUTES_MS)
        enforceOAuthWindow("oauth:authorize:user:$userId", OAUTH_AUTHORIZE_USER_LIMIT, FIVE_MINUTES_MS)
    }

    fun checkOAuthRevokeIp(ipKey: String) {
        enforceOAuthWindow("oauth:revoke:ip:$ipKey", OAUTH_REVOKE_IP_LIMIT, FIVE_MINUTES_MS)
    }

    private fun enforceApiWindow(key: String, limit: Int, windowMs: Long) {
        val retryAfter = windows.acquire(key, limit, windowMs, clock())
        if (retryAfter != null) {
            throw TooManyRequestsException(retryAfter, retryMessage(retryAfter))
        }
    }

    private fun enforceOAuthWindow(key: String, limit: Int, windowMs: Long) {
        val retryAfter = windows.acquire(key, limit, windowMs, clock())
        if (retryAfter != null) {
            throw OAuthException(
                error = "temporarily_unavailable",
                description = retryMessage(retryAfter),
                statusCode = HttpStatusCode.TooManyRequests,
                retryAfterSeconds = retryAfter
            )
        }
    }

    private fun retryMessage(seconds: Long): String =
        "Too many attempts. Try again in $seconds seconds."

    companion object {
        private const val FIVE_MINUTES_MS = 5 * 60_000L
        private const val FIFTEEN_MINUTES_MS = 15 * 60_000L
        private const val LOCKOUT_RESET_MS = 60 * 60_000L

        const val LOGIN_IP_LIMIT = 20
        const val LOGIN_FREE_ATTEMPTS = 5
        const val LOGIN_BASE_LOCK_MS = 15_000L
        const val LOGIN_MAX_LOCK_MS = 300_000L

        const val REGISTER_IP_LIMIT = 10
        const val REGISTER_EMAIL_LIMIT = 5
        const val INVITE_IP_LIMIT = 20
        const val CHANGE_PASSWORD_IP_LIMIT = 10

        const val OAUTH_TOKEN_IP_LIMIT = 30
        const val OAUTH_TOKEN_CLIENT_LIMIT = 60
        const val OAUTH_REGISTER_IP_LIMIT = 20
        const val OAUTH_AUTHORIZE_IP_LIMIT = 30
        const val OAUTH_AUTHORIZE_USER_LIMIT = 20
        const val OAUTH_REVOKE_IP_LIMIT = 30

        private const val DEFAULT_MAX_ENTRIES = 50_000
    }
}

private class SlidingWindowStore(private val maxEntries: Int) {
    private class Entry(val timestamps: ArrayDeque<Long>, @Volatile var expiresAtMs: Long)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val lastSweepMs = AtomicLong(0L)

    /** Returns null if allowed, or Retry-After seconds (>= 1) if the limit is exceeded. */
    fun acquire(key: String, limit: Int, windowMs: Long, nowMs: Long): Long? {
        maybeSweep(nowMs)
        var retryAfterSeconds: Long? = null

        entries.compute(key) { _, existing ->
            val entry = existing ?: Entry(ArrayDeque(limit.coerceAtMost(32)), nowMs + windowMs)
            val cutoff = nowMs - windowMs
            while (entry.timestamps.isNotEmpty() && entry.timestamps.first() <= cutoff) {
                entry.timestamps.removeFirst()
            }
            if (entry.timestamps.size >= limit) {
                val oldest = entry.timestamps.first()
                val waitMs = (oldest + windowMs) - nowMs
                retryAfterSeconds = ceilSeconds(waitMs)
            } else {
                entry.timestamps.addLast(nowMs)
            }
            entry.expiresAtMs = nowMs + windowMs
            entry
        }

        return retryAfterSeconds
    }

    private fun maybeSweep(nowMs: Long) {
        if (entries.size < maxEntries) return
        val previous = lastSweepMs.get()
        if (nowMs - previous < SWEEP_COOLDOWN_MS && entries.size < maxEntries * 2) return
        if (!lastSweepMs.compareAndSet(previous, nowMs)) return

        entries.entries.removeIf { it.value.expiresAtMs <= nowMs }
        if (entries.size >= maxEntries) {
            val toDrop = entries.size - (maxEntries * 3 / 4)
            entries.entries
                .map { Triple(it.key, it.value, it.value.expiresAtMs) }
                .sortedBy { it.third }
                .take(toDrop)
                .forEach { (key, value, _) -> entries.remove(key, value) }
        }
    }
}

/**
 * Progressive exponential lockout per account/user.
 * Rejected checks during an active lock do not extend [lockedUntilMs], preventing self-DoS.
 */
private class FailureBackoffStore(
    private val freeAttempts: Int,
    private val baseLockMs: Long,
    private val maxLockMs: Long,
    private val resetAfterMs: Long,
    private val maxEntries: Int
) {
    private class Entry(
        var failures: Int,
        @Volatile var lockedUntilMs: Long,
        @Volatile var lastFailureMs: Long
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val lastSweepMs = AtomicLong(0L)

    fun checkLocked(key: String, nowMs: Long): Long? {
        var retryAfterSeconds: Long? = null
        entries.computeIfPresent(key) { _, entry ->
            if (nowMs - entry.lastFailureMs >= resetAfterMs && nowMs >= entry.lockedUntilMs) {
                null
            } else {
                if (nowMs < entry.lockedUntilMs) {
                    retryAfterSeconds = ceilSeconds(entry.lockedUntilMs - nowMs)
                }
                entry
            }
        }
        return retryAfterSeconds
    }

    fun recordFailure(key: String, nowMs: Long): Int {
        maybeSweep(nowMs)
        var count = 0
        entries.compute(key) { _, existing ->
            val entry = if (existing == null || nowMs - existing.lastFailureMs >= resetAfterMs) {
                Entry(failures = 0, lockedUntilMs = 0L, lastFailureMs = nowMs)
            } else {
                existing
            }
            entry.failures += 1
            entry.lastFailureMs = nowMs
            if (entry.failures >= freeAttempts) {
                val exponent = (entry.failures - freeAttempts).coerceAtMost(10)
                val lockMs = (baseLockMs shl exponent).coerceAtMost(maxLockMs)
                entry.lockedUntilMs = nowMs + lockMs
            }
            count = entry.failures
            entry
        }
        return count
    }

    fun clear(key: String) {
        entries.remove(key)
    }

    private fun maybeSweep(nowMs: Long) {
        if (entries.size < maxEntries) return
        val previous = lastSweepMs.get()
        if (nowMs - previous < SWEEP_COOLDOWN_MS && entries.size < maxEntries * 2) return
        if (!lastSweepMs.compareAndSet(previous, nowMs)) return

        entries.entries.removeIf { (_, e) ->
            nowMs - e.lastFailureMs >= resetAfterMs && nowMs >= e.lockedUntilMs
        }
        if (entries.size >= maxEntries) {
            val toDrop = entries.size - (maxEntries * 3 / 4)
            entries.entries
                .map { Triple(it.key, it.value, it.value.lastFailureMs) }
                .sortedBy { it.third }
                .take(toDrop)
                .forEach { (key, value, _) -> entries.remove(key, value) }
        }
    }
}

private const val SWEEP_COOLDOWN_MS = 1_000L

private fun ceilSeconds(millis: Long): Long =
    ((millis.coerceAtLeast(1L) + 999L) / 1000L).coerceAtLeast(1L)
