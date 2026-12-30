package com.bananalytics.repositories

import com.bananalytics.models.AppVersionResponse
import com.bananalytics.models.AppVersions
import com.bananalytics.models.Crashes
import com.bananalytics.models.DownloadTokens
import com.bananalytics.models.Events
import com.bananalytics.models.AppSessions
import com.bananalytics.services.StorageService
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.time.OffsetDateTime
import java.util.*

object VersionRepository {
    private val logger = LoggerFactory.getLogger(VersionRepository::class.java)

    fun findByAppId(appId: UUID): List<AppVersionResponse> = transaction {
        AppVersions.selectAll()
            .where { AppVersions.appId eq appId }
            .orderBy(AppVersions.versionCode, SortOrder.DESC)
            .map { it.toVersionResponse() }
    }

    fun findById(appId: UUID, id: UUID): AppVersionResponse? = transaction {
        AppVersions.selectAll()
            .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
            .singleOrNull()
            ?.toVersionResponse()
    }

    fun findByAppAndVersionCode(appId: UUID, versionCode: Long): AppVersionResponse? = transaction {
        AppVersions.selectAll()
            .where { (AppVersions.appId eq appId) and (AppVersions.versionCode eq versionCode) }
            .singleOrNull()
            ?.toVersionResponse()
    }

    fun findOrCreate(
        appId: UUID,
        versionCode: Long,
        versionName: String?
    ): AppVersionResponse = transaction {
        val existing = AppVersions.selectAll()
            .where { (AppVersions.appId eq appId) and (AppVersions.versionCode eq versionCode) }
            .singleOrNull()
            ?.toVersionResponse()

        existing ?: run {
            AppVersions.insertIgnore {
                it[AppVersions.appId] = appId
                it[AppVersions.versionCode] = versionCode
                it[AppVersions.versionName] = versionName
                it[AppVersions.createdAt] = OffsetDateTime.now()
            }
            AppVersions.selectAll()
                .where { (AppVersions.appId eq appId) and (AppVersions.versionCode eq versionCode) }
                .single().toVersionResponse()
        }
    }

    fun findPublishedForTesters(appId: UUID): List<AppVersionResponse> = transaction {
        AppVersions.selectAll()
            .where { (AppVersions.appId eq appId) and (AppVersions.publishedForTesters eq true) and (AppVersions.apkPath.isNotNull()) }
            .orderBy(AppVersions.versionCode, SortOrder.DESC)
            .map { it.toVersionResponse() }
    }

    fun getMappingPath(appId: UUID, versionCode: Long): String? = transaction {
        AppVersions.select(AppVersions.mappingPath)
            .where { (AppVersions.appId eq appId) and (AppVersions.versionCode eq versionCode) }
            .singleOrNull()?.get(AppVersions.mappingPath)
    }

    fun getMappingInfo(appId: UUID, id: UUID): Pair<Long, String?>? = transaction {
        AppVersions.select(AppVersions.versionCode, AppVersions.mappingPath)
            .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
            .singleOrNull()
            ?.let { it[AppVersions.versionCode] to it[AppVersions.mappingPath] }
    }

    /** Opens the stored mapping as plain UTF-8 text for streaming; the caller must close the stream. */
    fun openMapping(mappingPath: String): InputStream? = StorageService.openMapping(mappingPath)

    /** A version created by hand in the UI; its APK, if any, is uploaded after. */
    fun create(
        appId: UUID,
        versionCode: Long,
        versionName: String?,
        mappingFile: File?
    ): AppVersionResponse {
        val mappingPath = mappingFile?.let { StorageService.uploadMapping(appId.toString(), versionCode, it) }
        return try {
            transaction {
                val id = AppVersions.insertAndGetId {
                    it[AppVersions.appId] = appId
                    it[AppVersions.versionCode] = versionCode
                    it[AppVersions.versionName] = versionName
                    it[AppVersions.mappingPath] = mappingPath
                    it[AppVersions.createdAt] = OffsetDateTime.now()
                }
                AppVersions.selectAll().where { AppVersions.id eq id }.single().toVersionResponse()
            }
        } catch (e: Exception) {
            mappingPath?.let { StorageService.deleteFiles(listOf(it)) }
            throw e
        }
    }

    /**
     * One-shot release publish for CI: stores the APK (and mapping, if sent) and
     * creates or refreshes the row for that version code. Re-uploading the same
     * version code overwrites it rather than failing, so a retried pipeline is
     * safe. `versionName`, `mappingFile` and `releaseNotes` left null keep
     * whatever the version already had.
     */
    fun upsertRelease(
        appId: UUID,
        versionCode: Long,
        versionName: String?,
        apkFile: File,
        apkFilename: String,
        mappingFile: File?,
        releaseNotes: String?,
        publishForTesters: Boolean
    ): AppVersionResponse {
        // Upload before opening the database transaction.
        val apkPath = StorageService.uploadApk(appId.toString(), versionCode, apkFile)
        val mappingPath = mappingFile?.let {
            StorageService.uploadMapping(appId.toString(), versionCode, it)
        }

        val (published, replacedMapping) = try {
            transaction {
                val now = OffsetDateTime.now()
                val existing = AppVersions.selectAll()
                    .where { (AppVersions.appId eq appId) and (AppVersions.versionCode eq versionCode) }
                    .forUpdate().singleOrNull()
                val existingId = existing?.get(AppVersions.id)?.value

                if (existingId == null) {
                    AppVersions.insert {
                        it[AppVersions.appId] = appId
                        it[AppVersions.versionCode] = versionCode
                        it[AppVersions.versionName] = versionName
                        it[AppVersions.mappingPath] = mappingPath
                        it[AppVersions.apkPath] = apkPath
                        it[AppVersions.apkSize] = apkFile.length()
                        it[AppVersions.apkFilename] = apkFilename
                        it[AppVersions.apkUploadedAt] = now
                        it[AppVersions.releaseNotes] = releaseNotes
                        it[AppVersions.publishedForTesters] = publishForTesters
                        it[AppVersions.createdAt] = now
                    }
                } else {
                    AppVersions.update({ (AppVersions.id eq existingId) and (AppVersions.appId eq appId) }) {
                        versionName?.let { value -> it[AppVersions.versionName] = value }
                        mappingPath?.let { value -> it[AppVersions.mappingPath] = value }
                        releaseNotes?.let { value -> it[AppVersions.releaseNotes] = value }
                        it[AppVersions.apkPath] = apkPath
                        it[AppVersions.apkSize] = apkFile.length()
                        it[AppVersions.apkFilename] = apkFilename
                        it[AppVersions.apkUploadedAt] = now
                        it[AppVersions.publishedForTesters] = publishForTesters
                    }
                }

                AppVersions.selectAll()
                    .where { (AppVersions.appId eq appId) and (AppVersions.versionCode eq versionCode) }
                    .single()
                    .toVersionResponse() to if (mappingPath != null) existing?.get(AppVersions.mappingPath) else null
            }
        } catch (e: Exception) {
            mappingPath?.let { StorageService.deleteFiles(listOf(it)) }
            throw e
        }
        replacedMapping?.let { StorageService.deleteFiles(listOf(it)) }
        return published
    }

    fun updateMapping(appId: UUID, id: UUID, mappingFile: File): Boolean {
        // Check ownership before accessing storage.
        val version = transaction {
            AppVersions.selectAll()
                .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
                .singleOrNull()
        } ?: return false

        val versionCode = version[AppVersions.versionCode]

        // Upload to S3
        val mappingPath = StorageService.uploadMapping(appId.toString(), versionCode, mappingFile)

        // Update path in database
        val (updated, previousPath) = try {
            transaction {
                val previousPath = AppVersions.select(AppVersions.mappingPath)
                    .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
                    .forUpdate().singleOrNull()?.get(AppVersions.mappingPath)
                AppVersions.update({ (AppVersions.id eq id) and (AppVersions.appId eq appId) }) {
                    it[AppVersions.mappingPath] = mappingPath
                }.let { (it > 0) to previousPath }
            }
        } catch (e: Exception) {
            StorageService.deleteFiles(listOf(mappingPath))
            throw e
        }
        if (updated) previousPath?.let { StorageService.deleteFiles(listOf(it)) }
        else StorageService.deleteFiles(listOf(mappingPath))
        return updated
    }

    fun delete(appId: UUID, id: UUID): Boolean {
        // First get the version info
        val version = transaction {
            AppVersions.selectAll()
                .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
                .singleOrNull()
        } ?: return false

        val versionCode = version[AppVersions.versionCode]
        val storageKeys = listOfNotNull(
            version[AppVersions.mappingPath],
            version[AppVersions.apkPath]
        )

        val storageStartedAt = System.nanoTime()
        StorageService.deleteFiles(storageKeys)
        val storageDurationMs = (System.nanoTime() - storageStartedAt) / 1_000_000

        val databaseStartedAt = System.nanoTime()
        val deleted = transaction {
            // Delete download tokens for this version
            DownloadTokens.deleteWhere { DownloadTokens.versionId eq id }

            // Delete crashes and recalculate affected crash groups
            CrashRepository.deleteCrashesByVersionId(id)

            // Delete events for this app and version_code
            Events.deleteWhere { (Events.appId eq appId) and (Events.versionCode eq versionCode) }

            exec("DELETE FROM event_stats_daily WHERE app_id = '$appId'::uuid AND version_code = $versionCode")

            // Keep pre-aggregated device statistics consistent with raw events.
            exec(
                "DELETE FROM device_stats_daily " +
                    "WHERE app_id = '$appId'::uuid AND version_code = $versionCode"
            )

            // Delete app sessions for this app and version_code
            AppSessions.deleteWhere { (AppSessions.appId eq appId) and (AppSessions.versionCode eq versionCode) }
            exec("DELETE FROM session_device_stats_daily WHERE app_id = '$appId'::uuid AND version_code = $versionCode")

            // Delete the version record
            AppVersions.deleteWhere { (AppVersions.id eq id) and (AppVersions.appId eq appId) } > 0
        }
        val databaseDurationMs = (System.nanoTime() - databaseStartedAt) / 1_000_000

        logger.info(
            "Deleted version {} (app={}, code={}): storage={}ms, database={}ms",
            id, appId, versionCode, storageDurationMs, databaseDurationMs
        )
        return deleted
    }

    fun updateMuteSettings(appId: UUID, id: UUID, muteCrashes: Boolean?, muteEvents: Boolean?): Boolean = transaction {
        AppVersions.update({ (AppVersions.id eq id) and (AppVersions.appId eq appId) }) {
            muteCrashes?.let { value -> it[AppVersions.muteCrashes] = value }
            muteEvents?.let { value -> it[AppVersions.muteEvents] = value }
        } > 0
    }

    fun update(
        appId: UUID,
        id: UUID,
        releaseNotes: String? = null,
        publishedForTesters: Boolean? = null,
        muteCrashes: Boolean? = null,
        muteEvents: Boolean? = null
    ): Boolean = transaction {
        AppVersions.update({ (AppVersions.id eq id) and (AppVersions.appId eq appId) }) {
            releaseNotes?.let { value -> it[AppVersions.releaseNotes] = value }
            publishedForTesters?.let { value -> it[AppVersions.publishedForTesters] = value }
            muteCrashes?.let { value -> it[AppVersions.muteCrashes] = value }
            muteEvents?.let { value -> it[AppVersions.muteEvents] = value }
        } > 0
    }

    fun uploadApk(appId: UUID, id: UUID, apkFile: File, apkFilename: String): Boolean {
        val version = transaction {
            AppVersions.selectAll()
                .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
                .singleOrNull()
        } ?: return false

        val versionCode = version[AppVersions.versionCode]

        val apkPath = StorageService.uploadApk(appId.toString(), versionCode, apkFile)

        return transaction {
            AppVersions.update({ (AppVersions.id eq id) and (AppVersions.appId eq appId) }) {
                it[AppVersions.apkPath] = apkPath
                it[AppVersions.apkSize] = apkFile.length()
                it[AppVersions.apkFilename] = apkFilename
                it[AppVersions.apkUploadedAt] = OffsetDateTime.now()
            } > 0
        }
    }

    /** Opens the stored APK for streaming; the caller must close the stream. */
    fun openApk(appId: UUID, id: UUID): InputStream? {
        val apkPath = transaction {
            AppVersions.select(AppVersions.apkPath)
                .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
                .singleOrNull()
                ?.get(AppVersions.apkPath)
        }
        return apkPath?.let { StorageService.openApk(it) }
    }

    fun getApkInfo(appId: UUID, id: UUID): Triple<String?, Long?, String?>? = transaction {
        AppVersions.select(AppVersions.apkPath, AppVersions.apkSize, AppVersions.apkFilename)
            .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
            .singleOrNull()
            ?.let {
                Triple(it[AppVersions.apkPath], it[AppVersions.apkSize], it[AppVersions.apkFilename])
            }
    }

    fun deleteApk(appId: UUID, id: UUID): Boolean {
        val version = transaction {
            AppVersions.selectAll()
                .where { (AppVersions.id eq id) and (AppVersions.appId eq appId) }
                .singleOrNull()
        } ?: return false

        val versionCode = version[AppVersions.versionCode]
        StorageService.deleteApk(appId.toString(), versionCode)

        return transaction {
            AppVersions.update({ (AppVersions.id eq id) and (AppVersions.appId eq appId) }) {
                it[AppVersions.apkPath] = null
                it[AppVersions.apkSize] = null
                it[AppVersions.apkFilename] = null
                it[AppVersions.apkUploadedAt] = null
            } > 0
        }
    }

    private fun ResultRow.toVersionResponse() = AppVersionResponse(
        id = this[AppVersions.id].value.toString(),
        appId = this[AppVersions.appId].value.toString(),
        versionCode = this[AppVersions.versionCode],
        versionName = this[AppVersions.versionName],
        hasMapping = this[AppVersions.mappingPath] != null,
        hasApk = this[AppVersions.apkPath] != null,
        apkSize = this[AppVersions.apkSize],
        apkFilename = this[AppVersions.apkFilename],
        apkUploadedAt = this[AppVersions.apkUploadedAt]?.toString(),
        releaseNotes = this[AppVersions.releaseNotes],
        publishedForTesters = this[AppVersions.publishedForTesters],
        muteCrashes = this[AppVersions.muteCrashes],
        muteEvents = this[AppVersions.muteEvents],
        createdAt = this[AppVersions.createdAt].toString()
    )
}
