package app.viora.assignment

import app.viora.domain.isAssignmentSubmitted
import app.viora.network.DigitalAssignmentRecord
import app.viora.parser.VtopDateParser
import java.io.IOException

/** A 200 response or a previously submitted row is not a receipt for this file. */
internal fun uploadConfirmed(before: DigitalAssignmentRecord, after: List<DigitalAssignmentRecord>): Boolean {
    val current = after.singleOrNull { it.id == before.id && it.courseCode == before.courseCode } ?: return false
    val status = current.status.trim().lowercase()
    if (listOf("failed", "rejected", "error", "invalid").any { it in status }) return false
    val lastUpload = current.lastUpload.trim()
    val changedFile = lastUpload != before.lastUpload.trim() &&
        (VtopDateParser.dateTime(lastUpload) != null || fileName.matches(lastUpload))
    val newlySubmitted = !isAssignmentSubmitted(before.status, before.lastUpload) &&
        status in setOf("submitted", "uploaded", "upload successful", "completed", "received", "yes")
    return changedFile || newlySubmitted
}

private val fileName = Regex("""[^/\\]+\.[a-zA-Z0-9]{1,16}""")

internal class UploadNotConfirmed : IOException("VTOP did not confirm this submission")
internal class UploadFormUnavailable : IOException("No matching VTOP upload form")
