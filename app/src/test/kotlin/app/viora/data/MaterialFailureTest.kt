package app.viora.data

import app.viora.network.AuthenticationException
import app.viora.network.MaterialFileException
import app.viora.network.MaterialFileIssue
import app.viora.network.VtopHttpException
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaterialFailureTest {
    @Test fun verificationAndMissingFileFailWithoutRetryAndGiveDifferentActions() = runTest {
        val verification = AuthenticationException(verificationRequired = true)
        val missing = MaterialFileException(MaterialFileIssue.NON_FILE)
        assertFalse(verification.shouldRetryMaterial())
        assertFalse(missing.shouldRetryMaterial())
        assertTrue(verification.materialMessage().contains("verification"))
        assertTrue(missing.materialMessage().contains("this course"))
    }

    @Test fun retriesTransientTransportButNotPermissionsOrBadFiles() {
        assertTrue(IOException().shouldRetryMaterial())
        assertTrue(VtopHttpException(503).shouldRetryMaterial())
        assertFalse(VtopHttpException(403).shouldRetryMaterial())
        assertFalse(VtopHttpException(404).shouldRetryMaterial())
        assertFalse(MaterialFileException(MaterialFileIssue.TOO_LARGE).shouldRetryMaterial())
    }

    @Test fun messagesNeverEchoPrivateTransportErrorText() {
        val failure = IOException("private test payload")
        assertFalse(failure.materialMessage().contains("private test"))
        assertTrue(MaterialAccessException(MaterialAccessIssue.NO_READER).materialMessage().startsWith("The file is downloaded"))
        assertTrue(MaterialAccessException(MaterialAccessIssue.OPEN_BLOCKED).materialMessage().startsWith("The file is downloaded"))
        assertTrue(MaterialAccessException(MaterialAccessIssue.SHARE_BLOCKED).materialMessage().startsWith("The file is downloaded"))
    }
}
