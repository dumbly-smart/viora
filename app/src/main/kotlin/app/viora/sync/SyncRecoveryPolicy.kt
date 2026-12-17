package app.viora.sync

import app.viora.auth.SessionResolution
import app.viora.network.AuthenticationException
import app.viora.network.VtopHttpException
import java.io.IOException

internal const val RECOVERY_DELAY_MINUTES = 20L

internal enum class SyncRecovery(val signInNotice: String? = null) {
    NONE,
    RETRY,
    SIGN_IN("Sign in to VTOP to resume syncing. Your saved timetable is still available."),
    VERIFY("VTOP needs a CAPTCHA or account action. Tap Sign in to complete it. Your saved timetable is still available."),
}

/** One recovery per normal sync. An interactive challenge always wins over transient errors. */
internal fun syncRecovery(
    resolution: SessionResolution,
    resources: List<Result<Unit>> = emptyList(),
    isRetry: Boolean = false,
): SyncRecovery {
    val errors = resources.mapNotNull { it.exceptionOrNull() }
    return when {
        resolution == SessionResolution.VerificationRequired ||
            errors.any { it is AuthenticationException && it.verificationRequired } -> SyncRecovery.VERIFY
        resolution == SessionResolution.SignInRequired -> SyncRecovery.SIGN_IN
        isRetry -> SyncRecovery.NONE
        resolution == SessionResolution.Unavailable || resolution == SessionResolution.RecoveryPending -> SyncRecovery.RETRY
        errors.any { error ->
            when (error) {
                is VtopHttpException -> error.statusCode in setOf(404, 408, 429) || error.statusCode in 500..599
                else -> error is IOException
            }
        } -> SyncRecovery.RETRY
        else -> SyncRecovery.NONE
    }
}
