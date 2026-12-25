package com.techgv.stash.core.platform

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.techgv.stash.core.model.BackupAvailability
import com.techgv.stash.core.model.BackupException
import com.techgv.stash.core.model.BackupProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/**
 * Google Play services' `AuthorizationClient`. It recognises the app by package name and signing certificate, so there is
 * no client id here; until both are registered with Google (docs/BACKUP_SETUP.md) every request fails.
 */
class GoogleDriveAccess(private val context: Context) : DriveAccess {
    private val client by lazy { Identity.getAuthorizationClient(context) }

    override suspend fun availability(): BackupAvailability = withContext(Dispatchers.IO) {
        val status = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
        if (status == ConnectionResult.SUCCESS) BackupAvailability.Available else BackupAvailability.NoPlayServices
    }

    override suspend fun request(account: String?): String? = failuresAsProblems {
        val result = try {
            client.authorize(authorization(account)).await()
        } catch (e: ApiException) {
            if (account == null || e.statusCode != ACCOUNT_NOT_HERE) throw e
            client.authorize(authorization(null)).await()
        }
        val dialog = result.dialog ?: return@failuresAsProblems result.token
        val answer = showActivityDialog(KEY, ActivityResultContracts.StartIntentSenderForResult(), IntentSenderRequest.Builder(dialog.intentSender).build())
        try {
            answer?.data?.let { client.getAuthorizationResultFromIntent(it).token }
        } catch (e: ApiException) {
            if (e.statusCode == CommonStatusCodes.CANCELED) null else throw e
        }
    }

    override suspend fun token(account: String, rejected: String?): String? = failuresAsProblems {
        // Play services would hand out the cached one again.
        if (rejected != null) client.clearToken(ClearTokenRequest.builder().setToken(rejected).build()).await()
        val result = client.authorize(authorization(account)).await()
        result.token.takeIf { result.dialog == null }
    }

    private fun authorization(account: String?): AuthorizationRequest {
        val request = AuthorizationRequest.builder().setRequestedScopes(listOf(APP_FOLDER))
        // Play services remember the account picked last and would take it again without a word.
        if (account == null) request.setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT)
        else request.setAccount(Account(account, GoogleAuthUtil.GOOGLE_ACCOUNT_TYPE))
        return request.build()
    }

    private val AuthorizationResult.dialog: PendingIntent? get() = if (hasResolution()) pendingIntent else null

    /** Null when the user agreed to something else than the folder. */
    private val AuthorizationResult.token: String? get() = accessToken?.takeIf { APP_FOLDER.scopeUri in grantedScopes }

    private suspend fun <T> failuresAsProblems(block: suspend () -> T): T = try {
        block()
    } catch (e: Exception) {
        // A task that Play services cancelled is a failure; only this caller's own cancellation passes through.
        currentCoroutineContext().ensureActive()
        throw BackupException(
            when ((e as? ApiException)?.statusCode) {
                CommonStatusCodes.NETWORK_ERROR, CommonStatusCodes.TIMEOUT -> BackupProblem.Offline
                // The account left the device, or its password changed.
                ACCOUNT_NOT_HERE, CommonStatusCodes.SIGN_IN_REQUIRED, CommonStatusCodes.INVALID_ACCOUNT, CommonStatusCodes.RESOLUTION_REQUIRED -> BackupProblem.AccessLost
                else -> BackupProblem.Other
            },
            e,
        )
    }

    private companion object {
        const val KEY = "stash.driveAccess"

        /** What `authorize` says for an account that is not on the device: "16: [28433] Cannot find a matching credential." */
        const val ACCOUNT_NOT_HERE = CommonStatusCodes.CANCELED
        val APP_FOLDER = Scope("https://www.googleapis.com/auth/drive.appdata")
    }
}
