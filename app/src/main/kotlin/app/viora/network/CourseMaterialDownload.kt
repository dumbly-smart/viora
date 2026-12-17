package app.viora.network

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

private const val MAX_MATERIAL_BYTES = 50L * 1024 * 1024
private const val MATERIAL_SNIFF_BYTES = 8192L

internal enum class MaterialFileIssue { INVALID_LINK, NON_FILE, TOO_LARGE }

internal class MaterialFileException(val issue: MaterialFileIssue) : IOException(issue.name)
private val materialRoot = "https://vtop.vit.ac.in/vtop/".toHttpUrl()

// Older rows can contain the original onclick action rather than a link.
private val materialAction = Regex(
    """^(?:javascript:\s*)?(?:return\s+)?(downloadCourseMaterial(?:FacultyPdf)?|vtopDownload|downloadMaterial)\s*\(\s*['"]([^'"]+)['"]\s*\)\s*;?(?:\s*return false;?)?$""",
    RegexOption.IGNORE_CASE,
)

internal fun materialLocator(raw: String): String {
    val candidate = raw.trim()
    val action = materialAction.matchEntire(candidate)
    if (action != null) {
        val value = action.groupValues[2].trim()
        if (!action.groupValues[1].equals("vtopDownload", true) &&
            !value.contains('/') && !value.contains('?') && !value.contains(':')) {
            return "fileId:$value"
        }
        return value
    }
    if (candidate.isEmpty() || candidate.startsWith('#') || candidate.contains('(') && !candidate.contains('/')) {
        throw MaterialFileException(MaterialFileIssue.INVALID_LINK)
    }
    return candidate
}

private fun HttpUrl.checkedMaterialUrl(): HttpUrl {
    if (!isHttps || host != materialRoot.host || port != materialRoot.port ||
        username.isNotEmpty() || password.isNotEmpty() ||
        !encodedPath.startsWith("/vtop/") || encodedPath == "/vtop/") {
        throw MaterialFileException(MaterialFileIssue.INVALID_LINK)
    }
    return this
}

internal fun materialLink(locator: String): HttpUrl =
    materialRoot.resolve(locator.removePrefix("vtop/"))?.checkedMaterialUrl()
        ?: throw MaterialFileException(MaterialFileIssue.INVALID_LINK)

internal fun OkHttpClient.fetchMaterial(
    initial: Request,
    authenticationError: (html: String, url: HttpUrl) -> AuthenticationException?,
): CourseMaterialDownload {
    // Check every redirect before sending a request, not just the final response.
    val transport = newBuilder().followRedirects(false).build()
    var request = initial
    repeat(4) {
        transport.newCall(request).execute().use { response ->
            if (response.isRedirect) {
                val next = response.header("Location")?.let { request.url.resolve(it) }?.checkedMaterialUrl()
                    ?: throw MaterialFileException(MaterialFileIssue.INVALID_LINK)
                request = if (response.code == 307 || response.code == 308) {
                    request.newBuilder().url(next).build()
                } else Request.Builder().url(next).get().build()
            } else {
                return response.materialFile(authenticationError)
            }
        }
    }
    throw MaterialFileException(MaterialFileIssue.INVALID_LINK)
}

private fun Response.materialFile(
    authenticationError: (html: String, url: HttpUrl) -> AuthenticationException?,
): CourseMaterialDownload {
    val type = body.contentType()?.let { it.type + "/" + it.subtype }
    val declaredHtml = type == "text/html" || type == "application/xhtml+xml"
    val prefix = peekBody(MATERIAL_SNIFF_BYTES).string()
    if (declaredHtml || prefix.trimStart { it.isWhitespace() || it == '\uFEFF' }.startsWith('<')) {
        authenticationError(prefix, request.url)?.let { throw it }
    }
    if (code == 401) throw AuthenticationException()
    if (code != 200) throw VtopHttpException(code)
    if (declaredHtml || pageStart.containsMatchIn(prefix) ||
        (type == "application/json" && header("Content-Disposition") == null)) {
        throw MaterialFileException(MaterialFileIssue.NON_FILE)
    }
    if (body.contentLength() > MAX_MATERIAL_BYTES || body.source().request(MAX_MATERIAL_BYTES + 1)) {
        throw MaterialFileException(MaterialFileIssue.TOO_LARGE)
    }
    val bytes = body.bytes()
    if (bytes.isEmpty()) throw MaterialFileException(MaterialFileIssue.NON_FILE)
    return CourseMaterialDownload(bytes, header("Content-Disposition")?.dispositionName(), type)
}

private val pageStart = Regex(
    """^(?:[\s\uFEFF]++|<!--.*?-->|<\?xml.*?\?>)*+(?:<!doctype\s+html\b|<(?:html|head|body|form|script|title|meta|noscript)\b)""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)

internal fun isMaterialErrorPage(bytes: ByteArray): Boolean {
    val prefix = String(bytes, 0, minOf(bytes.size, MATERIAL_SNIFF_BYTES.toInt()), Charsets.UTF_8)
    return pageStart.containsMatchIn(prefix)
}

private val fileTypes = mapOf(
    "pdf" to "application/pdf",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "doc" to "application/msword",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "zip" to "application/zip",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "png" to "image/png",
    "mp4" to "video/mp4",
    "txt" to "text/plain",
    "csv" to "text/csv",
    "json" to "application/json",
)

internal fun materialMime(name: String) =
    fileTypes[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

private fun String.dispositionName(): String? {
    val encoded = Regex("""(?:^|;)\s*filename\*\s*=\s*UTF-8'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)
        .find(this)?.groupValues?.get(1)
    val name = encoded?.let { runCatching { java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrNull() }
        ?: Regex("""(?:^|;)\s*filename\s*=\s*("[^"]*"|[^;]+)""", RegexOption.IGNORE_CASE)
            .find(this)?.groupValues?.get(1)?.trim()?.removeSurrounding("\"")
    return name?.substringAfterLast('/')?.substringAfterLast('\\')?.trim()?.trim('.')?.takeIf(String::isNotBlank)
}

internal fun CourseMaterialDownload.nameFor(fallback: String): String {
    val name = fileName ?: fallback
    val suffix = name.substringAfterLast('.', "").lowercase()
    val knownExtension = suffix.takeIf { it in fileTypes }
        ?: fileTypes.entries.firstOrNull { it.value == contentType }?.key
    val signature = String(bytes, 0, minOf(bytes.size, 8), Charsets.ISO_8859_1)
    val extension = when {
        signature.startsWith("%PDF-") -> "pdf"
        signature.startsWith("\u0089PNG\r\n\u001a\n") -> "png"
        signature.startsWith("\u00ff\u00d8\u00ff") -> "jpg"
        signature.startsWith("PK\u0003\u0004") -> knownExtension?.takeIf { it in setOf("pptx", "docx", "xlsx") } ?: "zip"
        else -> knownExtension ?: "bin"
    }
    val stem = if (suffix in fileTypes || suffix == "bin") name.substringBeforeLast('.') else name
    return stem.take(119 - extension.length) + "." + extension
}
