package com.techgv.stash.core.model

import kotlin.time.Instant

/**
 * Backups to the user's own cloud storage: their three choices, and what the last runs did. All of it describes this
 * installation (another device has not been given the permission), so an export leaves it out.
 */
data class BackupPreferences(
    val on: Boolean = false,
    val frequency: BackupFrequency = BackupFrequency.Daily,
    /** Scheduled backups wait for an unmetered network. */
    val wifiOnly: Boolean = true,
    /** The connected account's e-mail; it stays while the backup is only switched off. */
    val account: String? = null,
    /** Random and made once: with the device, it tells this installation's backups from the others in the same storage. */
    val installationId: String? = null,
    val lastSuccess: BackupSuccess? = null,
    /** Null again after the next success. */
    val lastFailure: BackupFailure? = null,
)

/** [days] from one scheduled backup to the next; null: only when the user asks for one. */
enum class BackupFrequency(val days: Int?) { Daily(1), Weekly(7), ByHand(null) }

/** [stamp] identifies what the shelf held, to see whether anything changed since. */
data class BackupSuccess(val at: Instant, val links: Int, val bytes: Long, val stamp: String)

/** [since] is the first failure after the last success, [at] the latest one. */
data class BackupFailure(val problem: BackupProblem, val since: Instant, val at: Instant)

enum class BackupProblem {
    /** The permission is gone, or the account left the device: the user has to connect again. */
    AccessLost,

    /** The user's storage has no space left. */
    StorageFull,

    /** No connection, or it broke off. */
    Offline,

    /** A backup is due, but only Wi-Fi is allowed and there was none. */
    NoWifi,

    /** The backup asked for is not in the storage any more. */
    Missing,

    /** Anything else, such as a busy service. */
    Other,
}

/** Thrown by whatever reaches the storage. */
class BackupException(val problem: BackupProblem, cause: Throwable? = null) : Exception(problem.name, cause)

/** Whether this device can back up at all. */
enum class BackupAvailability {
    Available,

    /** Google Play services are missing or out of date. */
    NoPlayServices,

    /** Not built for this platform. */
    Unsupported,
}

/** What a backup says about itself, readable without downloading it. */
data class BackupFacts(
    val installationId: String,
    val deviceName: String,
    /** Links in it, not counting deleted ones. */
    val links: Int,
    val exportedAt: Instant,
    /** The version of the export file inside. */
    val formatVersion: Int,
)

data class StoredBackup(val id: String, val facts: BackupFacts)
