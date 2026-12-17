package app.viora.sync

import app.viora.auth.SessionResolution
import app.viora.network.AuthenticationException
import app.viora.network.VtopHttpException
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SyncRecoveryPolicyTest {
    @Test fun `temporary outages keep the dashboard and allow only one delayed retry`() {
        assertEquals(20L, RECOVERY_DELAY_MINUTES)
        for (state in listOf(SessionResolution.Unavailable, SessionResolution.RecoveryPending)) {
            val first = syncRecovery(state)
            assertEquals(SyncRecovery.RETRY, first)
            assertNull(first.signInNotice)
            assertEquals(SyncRecovery.NONE, syncRecovery(state, isRetry = true))
        }
    }

    @Test fun `partial network failures schedule recovery but bad data and success do not`() {
        for (error in listOf(IOException(), VtopHttpException(404), VtopHttpException(503))) {
            val resources = listOf(Result.success(Unit), Result.failure(error))
            assertEquals(SyncRecovery.RETRY, syncRecovery(SessionResolution.Ready, resources))
            assertEquals(SyncRecovery.NONE, syncRecovery(SessionResolution.Ready, resources, isRetry = true))
        }
        assertEquals(SyncRecovery.NONE, syncRecovery(SessionResolution.Ready, listOf(Result.failure(IllegalArgumentException()))))
        assertEquals(SyncRecovery.NONE, syncRecovery(SessionResolution.Ready, listOf(Result.success(Unit))))
    }

    @Test fun `interactive checks and account actions never enter an automatic retry loop`() {
        val failures = listOf(Result.failure<Unit>(IOException()), Result.failure(AuthenticationException(verificationRequired = true)))
        for (retry in listOf(false, true)) {
            assertEquals(SyncRecovery.VERIFY, syncRecovery(SessionResolution.Ready, failures, retry))
            assertEquals(SyncRecovery.VERIFY, syncRecovery(SessionResolution.VerificationRequired, isRetry = retry))
            assertEquals(SyncRecovery.SIGN_IN, syncRecovery(SessionResolution.SignInRequired, isRetry = retry))
        }
        assertTrue(SyncRecovery.VERIFY.signInNotice!!.contains("CAPTCHA"))
    }
}
