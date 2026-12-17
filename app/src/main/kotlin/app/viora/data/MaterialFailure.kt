package app.viora.data

import app.viora.network.AuthenticationException
import app.viora.network.MaterialFileException
import app.viora.network.MaterialFileIssue
import app.viora.network.VtopHttpException
import java.io.IOException

internal enum class MaterialAccessIssue { NO_READER, OPEN_BLOCKED, SHARE_BLOCKED, SAVE_BLOCKED }

internal class MaterialAccessException(val issue: MaterialAccessIssue, cause: Throwable? = null) : IOException(null, cause)

internal fun Throwable.materialMessage(): String = when (this) {
    is AuthenticationException -> if (verificationRequired) {
        "VTOP needs verification. Tap Sign in to finish it, then retry the download."
    } else "Your VTOP session expired. Tap Sync, then retry the download."
    is MaterialFileException -> when (issue) {
        MaterialFileIssue.INVALID_LINK -> "This material link is no longer available. Sync and try again."
        MaterialFileIssue.NON_FILE -> "VTOP did not return the file. Check the material under this course in VTOP."
        MaterialFileIssue.TOO_LARGE -> "This file exceeds Viora’s 50 MB limit. Download it directly from VTOP."
    }
    is VtopHttpException -> when (statusCode) {
        403 -> "VTOP did not allow this download. Check the material under this course in VTOP."
        404, 410 -> "This material link is no longer available. Sync and try again."
        else -> "VTOP couldn’t provide the file right now. Try again later."
    }
    is MaterialAccessException -> when (issue) {
        MaterialAccessIssue.NO_READER -> "The file is downloaded. Install a compatible reader or use Share."
        MaterialAccessIssue.OPEN_BLOCKED -> "The file is downloaded, but Android couldn’t open it. Try Share."
        MaterialAccessIssue.SHARE_BLOCKED -> "The file is downloaded, but Android couldn’t share it."
        MaterialAccessIssue.SAVE_BLOCKED -> "Couldn’t save the material. Check the available storage and try again."
    }
    else -> "Couldn’t download the material. Check your connection and try again."
}

internal fun Throwable.shouldRetryMaterial() = when (this) {
    is AuthenticationException, is MaterialFileException, is MaterialAccessException -> false
    is VtopHttpException -> statusCode in setOf(408, 429) || statusCode in 500..599
    is IOException -> true
    else -> false
}
