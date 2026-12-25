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
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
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

    override suspend fun request(): String? = try {
        failuresAsProblems {
            val result = client.authorize(authorization(account = null)).await()
            val dialog = result.dialog ?: return@failuresAsProblems result.token
            val answer = showActivityDialog(KEY, ActivityResultContracts.StartIntentSenderForResult(), IntentSenderRequest.Builder(dialog.intentSender).build())
            answer?.data?.let { client.getAuthorizationResultFromIntent(it).token }
        }
    } catch (e: BackupException) {
        if ((e.cause as? ApiException)?.statusCode == CommonStatusCodes.CANCELED) null else throw e
    }

    override suspend fun token(account: String, rejected: String?): String? = failuresAsProblems {
        // Play services would hand out the cached one again.
        if (rejected != null) client.clearToken(ClearTokenRequest.builder().setToken(rejected).build()).await()
        val result = client.authorize(authorization(Account(account, GoogleAuthUtil.GOOGLE_ACCOUNT_TYPE))).await()
        result.token.takeIf { result.dialog == null }
    }

    override suspend fun revoke(account: String) {
        failuresAsProblems {
            val request = RevokeAccessRequest.builder().setAccount(Account(account, GoogleAuthUtil.GOOGLE_ACCOUNT_TYPE)).setScopes(listOf(APP_FOLDER))
            client.revokeAccess(request.build()).await()
        }
    }

    private fun authorization(account: Account?): AuthorizationRequest =
        AuthorizationRequest.builder().setRequestedScopes(listOf(APP_FOLDER)).apply { account?.let(::setAccount) }.build()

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
                CommonStatusCodes.SIGN_IN_REQUIRED, CommonStatusCodes.INVALID_ACCOUNT, CommonStatusCodes.RESOLUTION_REQUIRED -> BackupProblem.AccessLost
                else -> BackupProblem.Other
            },
            e,
        )
    }

    private companion object {
        const val KEY = "stash.driveAccess"
        val APP_FOLDER = Scope("https://www.googleapis.com/auth/drive.appdata")
    }
}
