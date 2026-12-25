package com.techgv.stash.core.platform

import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupException

/**
 * The user's permission for the app's own hidden folder in their Google Drive (scope `drive.appdata`), and nothing else:
 * no sign-in to Stash. Access tokens are handed out for the moment only: never store or log one. The functions that ask
 * Google throw [BackupException].
 */
interface DriveAccess {
    suspend fun availability(): BackupAvailability

    /**
     * Shows Google's dialog when the user still has to pick an account or agree, and returns an access token for the
     * account they picked. Null when they left it without agreeing.
     */
    suspend fun request(): String?

    /**
     * An access token for [account] (its e-mail) without showing anything; null when only the user can give the access
     * back, with [request]. [rejected] is a token Google refused: it is dropped, so that a new one comes.
     */
    suspend fun token(account: String, rejected: String?): String?

    /** Gives the permission back. */
    suspend fun revoke(account: String)
}
