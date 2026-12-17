package app.viora.network

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

private const val MAX_MATERIAL_BYTES = 50L * 1024 * 1024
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
        throw IOException("VTOP provided an invalid material action")
    }
    return candidate
}

private fun HttpUrl.checkedMaterialUrl(): HttpUrl {
    if (!isHttps || host != materialRoot.host || port != materialRoot.port ||
        username.isNotEmpty() || password.isNotEmpty() ||
        !encodedPath.startsWith("/vtop/") || encodedPath == "/vtop/") {
        throw IOException("Blocked an invalid VTOP material link")
    }
    return this
}

internal fun materialLink(locator: String): HttpUrl =
    materialRoot.resolve(locator.removePrefix("vtop/"))?.checkedMaterialUrl()
        ?: throw IOException("VTOP provided an invalid material link")

internal fun OkHttpClient.fetchMaterial(initial: Request): ByteArray {
    // Check every redirect before sending a request, not just the final response.
    val transport = newBuilder().followRedirects(false).build()
    var request = initial
    repeat(4) {
        transport.newCall(request).execute().use { response ->
            if (response.isRedirect) {
                val next = response.header("Location")?.let { request.url.resolve(it) }?.checkedMaterialUrl()
                    ?: throw IOException("VTOP returned an invalid material redirect")
                request = if (response.code == 307 || response.code == 308) {
                    request.newBuilder().url(next).build()
                } else Request.Builder().url(next).get().build()
            } else {
                return response.materialBytes()
            }
        }
    }
    throw IOException("Too many course material redirects")
}

private fun Response.materialBytes(): ByteArray {
    if (code == 401) throw AuthenticationException()
    if (code != 200) throw VtopHttpException(code)
    val type = body.contentType()?.let { it.type + "/" + it.subtype }
    if (type == "text/html" || type == "application/xhtml+xml" ||
        (type == "application/json" && header("Content-Disposition") == null)) {
        throw IOException("VTOP returned a page instead of a course file")
    }
    if (body.contentLength() > MAX_MATERIAL_BYTES || body.source().request(MAX_MATERIAL_BYTES + 1)) {
        throw IOException("Course material is too large")
    }
    val bytes = body.bytes()
    if (bytes.isEmpty() || isMaterialErrorPage(bytes)) {
        throw IOException("VTOP returned an empty file or error page")
    }
    return bytes
}

private val pageStart = Regex(
    """^(?:\s|\uFEFF|<!--.*?-->|<\?xml.*?\?>)*(?:<!doctype\s+html\b|<(?:html|head|body|form|script|title|meta|noscript)\b)""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)

internal fun isMaterialErrorPage(bytes: ByteArray): Boolean {
    val prefix = String(bytes, 0, minOf(bytes.size, 8192), Charsets.UTF_8)
    return pageStart.containsMatchIn(prefix)
}
