package app.viora.assignment

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import app.viora.data.DigitalAssignmentRepository
import app.viora.domain.isAssignmentSubmitted
import app.viora.network.VtopGateway
import app.viora.network.accepts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

class AssignmentUploadRepository(
    private val contentResolver: ContentResolver,
    private val gateway: VtopGateway,
    private val assignments: DigitalAssignmentRepository,
) {
    suspend fun reviewName(uri: Uri): String = withContext(Dispatchers.IO) { sanitizeFileName(displayName(uri)) }

    suspend fun upload(
        semesterId: String,
        assignmentId: String,
        uri: Uri,
        fileName: String,
        approvedLastUpload: String?,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val before = gateway.digitalAssignments(semesterId).singleOrNull { it.id == assignmentId }
                ?: throw UploadFormUnavailable()
            val locator = before.uploadLocator ?: throw UploadFormUnavailable()
            val existing = before.lastUpload.takeIf { isAssignmentSubmitted(before.status, it) }
            if (existing != approvedLastUpload) throw UploadFormUnavailable()
            val mimeType = contentResolver.getType(uri)?.trim().orEmpty().ifBlank { "application/octet-stream" }
            require(locator.accepts(mimeType, fileName)) { "VTOP does not accept this file type for the assessment" }
            val upload = contentResolver.openInputStream(uri)?.use { input ->
                AssignmentUploadFile.read(input, fileName, mimeType, locator.maxBytes)
            } ?: throw IOException("The selected assessment file could not be opened")
            require(upload.bytes.isNotEmpty()) { "An empty file cannot be submitted" }
            try {
                gateway.uploadDigitalAssignment(semesterId, assignmentId, upload.fileName, upload.mimeType, upload.bytes, approvedLastUpload)
                assignments.refresh(semesterId, uploaded = before).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A dropped reply does not tell us whether VTOP accepted the write.
                throw UploadNotConfirmed()
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    private fun displayName(uri: Uri): String {
        val queried = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return queried?.takeIf(String::isNotBlank) ?: uri.lastPathSegment.orEmpty().ifBlank { "assignment" }
    }
}
