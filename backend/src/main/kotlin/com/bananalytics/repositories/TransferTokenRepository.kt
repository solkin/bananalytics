package com.bananalytics.repositories

import com.bananalytics.models.TransferTokens
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNull
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.Duration
import java.time.OffsetDateTime
import java.util.*

/** The file a transfer token grants access to. */
enum class TransferKind(val wire: String) {
    MAPPING("mapping"),
    APK("apk");

    companion object {
        val WIRE = entries.map { it.wire }
        fun fromWire(value: String): TransferKind? = entries.firstOrNull { it.wire == value }
    }
}

/** Whether a transfer token sends a file to Bananalytics or fetches one from it. */
enum class TransferDirection(val wire: String, val tokenPrefix: String) {
    UPLOAD("upload", "bnu_"),
    DOWNLOAD("download", "bnd_");
}

/** What a claimed token lets its bearer transfer, on behalf of [createdBy]. */
data class TransferGrant(
    val appId: UUID,
    val versionId: UUID,
    val kind: TransferKind,
    val createdBy: UUID
)

data class CreatedTransferToken(val token: String, val expiresAt: OffsetDateTime)

object TransferTokenRepository {

    /** Long enough to run the transfer, short enough not to linger in a transcript. */
    val LIFETIME: Duration = Duration.ofHours(1)

    /** Returns the plaintext token, which exists nowhere else afterwards. */
    fun create(
        appId: UUID,
        versionId: UUID,
        kind: TransferKind,
        direction: TransferDirection,
        createdBy: UUID
    ): CreatedTransferToken = transaction {
        val now = OffsetDateTime.now()
        // Tokens are short-lived and one-off, so this is all the cleanup they need.
        TransferTokens.deleteWhere { TransferTokens.expiresAt less now }

        val rawToken = Secrets.generate(direction.tokenPrefix)
        val expiresAt = now.plus(LIFETIME)
        TransferTokens.insert {
            it[tokenHash] = Secrets.sha256(rawToken)
            it[TransferTokens.appId] = appId
            it[TransferTokens.versionId] = versionId
            it[TransferTokens.kind] = kind.wire
            it[TransferTokens.direction] = direction.wire
            it[TransferTokens.createdBy] = createdBy
            it[TransferTokens.expiresAt] = expiresAt
            it[createdAt] = now
        }
        CreatedTransferToken(rawToken, expiresAt)
    }

    /**
     * Marks the token used and returns what it grants, or null when it is unknown,
     * for the wrong direction, expired or already used. The update is the claim,
     * so two concurrent transfers with one token can never both pass.
     */
    fun claim(rawToken: String, expectedDirection: TransferDirection): TransferGrant? = transaction {
        val now = OffsetDateTime.now()
        val hash = Secrets.sha256(rawToken)
        val claimed = TransferTokens.update({
            (TransferTokens.tokenHash eq hash) and
                (TransferTokens.direction eq expectedDirection.wire) and
                TransferTokens.usedAt.isNull() and
                (TransferTokens.expiresAt greater now)
        }) {
            it[usedAt] = now
        }
        if (claimed == 0) return@transaction null

        TransferTokens.selectAll().where { TransferTokens.tokenHash eq hash }.single().let { row ->
            TransferGrant(
                appId = row[TransferTokens.appId].value,
                versionId = row[TransferTokens.versionId].value,
                kind = TransferKind.fromWire(row[TransferTokens.kind])
                    ?: error("Unknown transfer kind ${row[TransferTokens.kind]}"),
                createdBy = row[TransferTokens.createdBy].value
            )
        }
    }
}
