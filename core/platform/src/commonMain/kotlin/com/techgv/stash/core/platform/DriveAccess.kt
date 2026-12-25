package com.techgv.stash.core.platform

import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupException

/**
 * The user's permission for the app's own hidden folder in their Google Drive (scope `drive.appdata`), and nothing else:
 * no sign-in to Stash. Access tokens are handed out for the moment only: never store or log one. The functions that ask
 * Google throw [BackupException].
 *
 * The permission is never given back from here. Google deletes that folder "when a user uninstalls your app from their My
 * Drive" (Drive's appdata guide), and taking the access away may be just that. The user can do it in their Google account.
 */
interface DriveAccess {
    suspend fun availability(): BackupAvailability

    /**
     * An access token after asking the user what is left to ask. For [account] (its e-mail) nothing shows while the
     * permission is still there. Null always lets them pick an account in Google's dialog, also one they picked before;
     * so does an [account] that is no longer on the device. Returns null when they left the dialog without agreeing.
     */
    suspend fun request(account: String?): String?

    /**
     * An access token for [account] without showing anything; null when only the user can give the access back, with
     * [request]. [rejected] is a token Google refused: it is dropped, so that a new one comes.
     */
    suspend fun token(account: String, rejected: String?): String?
}
