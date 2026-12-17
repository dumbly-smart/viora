package app.viora.data

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import app.viora.database.CourseMaterialEntity
import app.viora.network.VtopGateway
import app.viora.network.isMaterialErrorPage
import app.viora.network.materialMime
import app.viora.network.nameFor
import app.viora.storage.VioraFileStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class MaterialDownloadState(val materialId: String, val status: String, val attempt: Int = 0, val localBytes: Long = 0, val error: String? = null)
private data class DownloadedMaterial(val uri: Uri, val name: String, val bytes: Long)

class CourseMaterialManager(private val context: Context, private val gateway: VtopGateway) {
    private val mutableStates = MutableStateFlow<Map<String, MaterialDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, MaterialDownloadState>> = mutableStates.asStateFlow()
    private val downloads = context.getSharedPreferences("viora_material_downloads", Context.MODE_PRIVATE)
    private val fileStore = VioraFileStore(context.filesDir)

    suspend fun open(material: CourseMaterialEntity, courseName: String, share: Boolean): Result<Unit> = runCatching {
        val downloaded = downloadInternal(material, courseName).getOrThrow()
        launchCourseMaterial(context, downloaded.uri, downloaded.name, share)
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun download(material: CourseMaterialEntity, courseName: String): Result<Long> =
        downloadInternal(material, courseName).map(DownloadedMaterial::bytes)

    private suspend fun downloadInternal(material: CourseMaterialEntity, courseName: String): Result<DownloadedMaterial> = runCatching {
        withContext(Dispatchers.IO) {
            val safeCourse = safeName(courseName, material.courseCode.ifBlank { "Course" }, 80)
            existing(material.id, safeCourse)?.let {
                update(MaterialDownloadState(material.id, "READY", localBytes = it.bytes))
                return@withContext it
            }
            for (attempt in 1..3) {
                update(MaterialDownloadState(material.id, "DOWNLOADING", attempt))
                try {
                    val file = gateway.downloadCourseFile(material.downloadPath)
                    val fallback = material.fileName.ifBlank { material.title }.ifBlank { "material-" + material.id }
                    val saved = try {
                        save(material.id, safeCourse, file.nameFor(fallback), file.bytes)
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        throw MaterialAccessException(MaterialAccessIssue.SAVE_BLOCKED, error)
                    }
                    update(MaterialDownloadState(material.id, "READY", attempt, saved.bytes))
                    return@withContext saved
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (attempt == 3 || !error.shouldRetryMaterial()) {
                        update(MaterialDownloadState(material.id, "ERROR", attempt, error = error.materialMessage()))
                        throw error
                    }
                    delay(500L * attempt)
                }
            }
            error("Course material download did not complete")
        }
    }.onFailure { if (it is CancellationException) throw it }

    private fun save(materialId: String, course: String, fileName: String, bytes: ByteArray): DownloadedMaterial {
        val saved = fileStore.writeMaterial(course, fileName, bytes)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", saved.file)
        remember(materialId, "file:${saved.file.absolutePath}", saved.file.name, saved.bytes, course)
        return DownloadedMaterial(uri, saved.file.name, saved.bytes)
    }

    private fun existing(materialId: String, course: String): DownloadedMaterial? {
        val stored = downloads.getString("$materialId.uri", null) ?: return null
        val name = downloads.getString("$materialId.name", null) ?: return null
        return if (stored.startsWith("file:")) {
            val file = File(stored.removePrefix("file:"))
            // Old builds cached VTOP pages as READY. Never throw away a real .bin by size alone.
            if (!file.isFile || !file.hasMaterialContent()) null
            else if (file.canonicalPath.startsWith(fileStore.root.canonicalPath + File.separator)) downloaded(file)
            else fileStore.migrateLegacyMaterial(file, course, name).getOrNull()?.also { migrated ->
                remember(materialId, "file:${migrated.file.absolutePath}", migrated.file.name, migrated.bytes, course)
            }?.let { downloaded(it.file) }
        } else {
            val uri = Uri.parse(stored)
            val bytes = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                ?: return null
            if (bytes.isEmpty() || isMaterialErrorPage(bytes)) return null
            fileStore.migrateLegacyMaterial(bytes, course, name) {
                context.contentResolver.delete(uri, null, null) > 0
            }.getOrNull()?.also { migrated ->
                remember(materialId, "file:${migrated.file.absolutePath}", migrated.file.name, migrated.bytes, course)
            }?.let { downloaded(it.file) } ?: DownloadedMaterial(uri, name, bytes.size.toLong())
        }
    }

    suspend fun organizeLegacyDownloads() = withContext(Dispatchers.IO) {
        materialIds().forEach { id ->
            existing(id, downloads.getString("$id.course", null).orEmpty().ifBlank { LEGACY_COURSE })
        }
    }

    suspend fun clearDownloads(): Long = withContext(Dispatchers.IO) {
        val ids = materialIds()
        var removed = 0L
        ids.forEach { id ->
            removed += downloads.getLong("$id.bytes", 0L)
            val stored = downloads.getString("$id.uri", null).orEmpty()
            if (stored.startsWith("file:")) File(stored.removePrefix("file:")).delete()
            else if (stored.isNotBlank()) context.contentResolver.delete(Uri.parse(stored), null, null)
        }
        downloads.edit().clear().apply()
        mutableStates.value = emptyMap()
        removed
    }

    fun storageBytes(): Long = downloads.all.keys.asSequence()
        .filter { it.endsWith(".bytes") }
        .sumOf { downloads.getLong(it, 0L) }

    private fun remember(id: String, uri: String, name: String, bytes: Long, course: String) {
        downloads.edit()
            .putString("$id.uri", uri)
            .putString("$id.name", name)
            .putLong("$id.bytes", bytes)
            .putString("$id.course", course)
            .apply()
    }
    private fun downloaded(file: File) = DownloadedMaterial(
        FileProvider.getUriForFile(context, "${context.packageName}.files", file),
        file.name,
        file.length(),
    )
    private fun materialIds(): List<String> = downloads.all.keys
        .filter { it.endsWith(".uri") }
        .map { it.substringBeforeLast('.') }
        .distinct()
    private fun update(state: MaterialDownloadState) { mutableStates.value = mutableStates.value + (state.materialId to state) }
    private fun safeName(value: String, fallback: String, limit: Int): String = value
        .replace(Regex("[\\x00-\\x1f\\x7f/\\\\:*?\"<>|]"), "_").trim().trim('.').take(limit).ifBlank { fallback }
    private fun File.hasMaterialContent(): Boolean = try {
        inputStream().use { stream ->
            val header = ByteArray(8192)
            val count = stream.read(header)
            count > 0 && !isMaterialErrorPage(header.copyOf(count))
        }
    } catch (_: IOException) {
        false
    }

    private companion object {
        const val LEGACY_COURSE = "Legacy materials"
    }
}

internal fun launchCourseMaterial(context: Context, uri: Uri, name: String, share: Boolean) {
    val intent = Intent(if (share) Intent.ACTION_SEND else Intent.ACTION_VIEW).apply {
        val mimeType = materialMime(name)
        if (share) {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
        } else setDataAndType(uri, mimeType)
        clipData = ClipData.newRawUri(name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val target = if (share) Intent.createChooser(intent, "Share course material").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    } else intent
    try {
        context.startActivity(target)
    } catch (error: ActivityNotFoundException) {
        throw MaterialAccessException(if (share) MaterialAccessIssue.SHARE_BLOCKED else MaterialAccessIssue.NO_READER, error)
    } catch (error: SecurityException) {
        throw MaterialAccessException(if (share) MaterialAccessIssue.SHARE_BLOCKED else MaterialAccessIssue.OPEN_BLOCKED, error)
    }
}
