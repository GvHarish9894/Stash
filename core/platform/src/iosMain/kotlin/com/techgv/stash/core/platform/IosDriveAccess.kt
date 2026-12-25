package com.techgv.stash.core.platform

import com.techgv.stash.core.model.BackupAvailability

/** There is no backup on iOS yet, so nothing here is ever asked for access. */
object IosDriveAccess : DriveAccess {
    override suspend fun availability() = BackupAvailability.Unsupported
    override suspend fun request(): String? = null
    override suspend fun token(account: String, rejected: String?): String? = null
    override suspend fun revoke(account: String) = Unit
}
