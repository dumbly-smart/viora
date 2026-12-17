package app.viora.assignment

import app.viora.network.DigitalAssignmentRecord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssignmentUploadPolicyTest {
    private val pending = DigitalAssignmentRecord("assessment", "TEST", "Synthetic", "Task", null, "N/A", "Pending")

    @Test fun `a successful HTTP response isn't proof if the requested row remains pending or vanishes`() {
        assertFalse(uploadConfirmed(pending, listOf(pending)))
        assertFalse(uploadConfirmed(pending, emptyList()))
        assertFalse(uploadConfirmed(pending, listOf(pending.copy(id = "another", status = "Submitted"))))
        assertFalse(uploadConfirmed(pending, listOf(pending.copy(status = "Not uploaded"))))
        assertFalse(uploadConfirmed(pending, listOf(pending.copy(status = "Upload failed"))))
    }

    @Test fun `new upload needs fresh server evidence for the same assessment`() {
        assertTrue(uploadConfirmed(pending, listOf(pending.copy(status = "Submitted"))))
        assertTrue(uploadConfirmed(pending, listOf(pending.copy(lastUpload = "answer.pdf"))))
        assertTrue(uploadConfirmed(pending, listOf(pending.copy(lastUpload = "21-May-2026 12:50 PM"))))
    }

    @Test fun `replacements need changed file evidence rather than the old Submitted flag`() {
        val old = pending.copy(status = "Submitted", lastUpload = "first.pdf")
        assertFalse(uploadConfirmed(old, listOf(old)))
        assertFalse(uploadConfirmed(old, listOf(old.copy(status = "Received"))))
        assertFalse(uploadConfirmed(old, listOf(old.copy(lastUpload = "N/A"))))
        assertTrue(uploadConfirmed(old, listOf(old.copy(lastUpload = "new.pdf"))))
    }
}
