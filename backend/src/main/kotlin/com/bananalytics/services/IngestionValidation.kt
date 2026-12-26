package com.bananalytics.services

import com.bananalytics.config.BadRequestException
import com.bananalytics.models.CrashData
import com.bananalytics.models.DeviceInfo
import com.bananalytics.models.EnvironmentData
import com.bananalytics.models.EventData
import java.util.UUID

internal const val MAX_SDK_BODY_BYTES = 2L * 1024 * 1024
internal const val MAX_EVENTS_PER_BATCH = 1_000
internal const val MAX_CRASHES_PER_BATCH = 100
internal const val MAX_DEVICE_ID_LENGTH = 64
internal const val MAX_DEVICE_FIELD_LENGTH = 128
internal const val MAX_VERSION_NAME_LENGTH = 50
internal const val MAX_CRASH_THREAD_LENGTH = 100
internal const val MAX_STACKTRACE_LENGTH = 256 * 1024
internal const val MAX_BREADCRUMBS_PER_CRASH = 500
internal const val MAX_BREADCRUMB_MESSAGE_LENGTH = 2_000
internal const val MAX_BREADCRUMB_CATEGORY_LENGTH = 100
internal const val MAX_EVENT_NAME_LENGTH = 255
internal const val MAX_MAP_ENTRIES = 100
internal const val MAX_MAP_KEY_LENGTH = 128
internal const val MAX_MAP_VALUE_LENGTH = 2_000

internal fun EnvironmentData.validate() {
    if (deviceId.length > MAX_DEVICE_ID_LENGTH) throw BadRequestException("device_id must be at most $MAX_DEVICE_ID_LENGTH characters")
    if (appVersionName != null && appVersionName.length > MAX_VERSION_NAME_LENGTH) {
        throw BadRequestException("app_version_name must be at most $MAX_VERSION_NAME_LENGTH characters")
    }
    if (manufacturer.length > MAX_DEVICE_FIELD_LENGTH) throw BadRequestException("manufacturer must be at most $MAX_DEVICE_FIELD_LENGTH characters")
    if (model.length > MAX_DEVICE_FIELD_LENGTH) throw BadRequestException("model must be at most $MAX_DEVICE_FIELD_LENGTH characters")
    if (country.length > MAX_DEVICE_FIELD_LENGTH) throw BadRequestException("country must be at most $MAX_DEVICE_FIELD_LENGTH characters")
    if (language.length > MAX_DEVICE_FIELD_LENGTH) throw BadRequestException("language must be at most $MAX_DEVICE_FIELD_LENGTH characters")
}

internal fun List<EventData>.validateEvents() {
    if (size > MAX_EVENTS_PER_BATCH) {
        throw BadRequestException("At most $MAX_EVENTS_PER_BATCH events are allowed per batch")
    }
    for (event in this) {
        if (event.name.isBlank() || event.name.length > MAX_EVENT_NAME_LENGTH) {
            throw BadRequestException("Event names must contain between 1 and $MAX_EVENT_NAME_LENGTH characters")
        }
        validateStringMap(event.tags, "Event tags")
        if (event.fields.size > MAX_MAP_ENTRIES) {
            throw BadRequestException("Event fields must have at most $MAX_MAP_ENTRIES entries")
        }
        for ((key, value) in event.fields) {
            if (key.length > MAX_MAP_KEY_LENGTH) {
                throw BadRequestException("Event field keys must be at most $MAX_MAP_KEY_LENGTH characters")
            }
            if (!value.isFinite()) {
                throw BadRequestException("Event field values must be finite numbers")
            }
        }
    }
}

internal fun List<CrashData>.validateCrashes() {
    if (size > MAX_CRASHES_PER_BATCH) {
        throw BadRequestException("At most $MAX_CRASHES_PER_BATCH crashes are allowed per batch")
    }
    for (crash in this) {
        if (crash.thread.length > MAX_CRASH_THREAD_LENGTH) {
            throw BadRequestException("Crash thread must be at most $MAX_CRASH_THREAD_LENGTH characters")
        }
        if (crash.stacktrace.isBlank()) {
            throw BadRequestException("Crash stacktrace must not be empty")
        }
        if (crash.stacktrace.length > MAX_STACKTRACE_LENGTH) {
            throw BadRequestException("Crash stacktrace must be at most $MAX_STACKTRACE_LENGTH characters")
        }
        crash.reportId?.parseUuid("report_id")
        validateStringMap(crash.context, "Crash context")
        if (crash.breadcrumbs.size > MAX_BREADCRUMBS_PER_CRASH) {
            throw BadRequestException("Crash must have at most $MAX_BREADCRUMBS_PER_CRASH breadcrumbs")
        }
        for (crumb in crash.breadcrumbs) {
            if (crumb.message.length > MAX_BREADCRUMB_MESSAGE_LENGTH) {
                throw BadRequestException("Breadcrumb message must be at most $MAX_BREADCRUMB_MESSAGE_LENGTH characters")
            }
            if (crumb.category.length > MAX_BREADCRUMB_CATEGORY_LENGTH) {
                throw BadRequestException("Breadcrumb category must be at most $MAX_BREADCRUMB_CATEGORY_LENGTH characters")
            }
        }
    }
}

private fun validateStringMap(map: Map<String, String>, label: String) {
    if (map.size > MAX_MAP_ENTRIES) {
        throw BadRequestException("$label must have at most $MAX_MAP_ENTRIES entries")
    }
    for ((key, value) in map) {
        if (key.length > MAX_MAP_KEY_LENGTH) {
            throw BadRequestException("$label keys must be at most $MAX_MAP_KEY_LENGTH characters")
        }
        if (value.length > MAX_MAP_VALUE_LENGTH) {
            throw BadRequestException("$label values must be at most $MAX_MAP_VALUE_LENGTH characters")
        }
    }
}

internal fun EnvironmentData.deviceInfo() = DeviceInfo(deviceId, osVersion, manufacturer, model, country, language)

internal fun String.parseUuid(field: String): UUID = try {
    UUID.fromString(this)
} catch (e: IllegalArgumentException) {
    throw BadRequestException("$field must be a UUID")
}
