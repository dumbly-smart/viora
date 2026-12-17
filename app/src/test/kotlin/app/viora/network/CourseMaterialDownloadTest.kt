package app.viora.network

import app.viora.parser.CourseMaterialParser
import app.viora.parser.ParseResult
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CourseMaterialDownloadTest {
    private val pdf = "%PDF-1.7\nsynthetic\n%%EOF".toByteArray()
    private val page = "\uFEFF<!-- VTOP -->\n<html><form><input type=password></form></html>".padEnd(24 * 1024).toByteArray()

    private fun gateway(
        data: ByteArray = pdf,
        type: String = "application/octet-stream",
        disposition: String? = null,
        status: Int = 200,
        onDownload: (Request) -> Unit = {},
    ): HttpVtopGateway {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val response = Response.Builder().request(request).code(200).protocol(Protocol.HTTP_1_1).message("OK")
            if (request.url.encodedPath == "/vtop/init/page") {
                val session = """<input name="_csrf" value="token"><input name="authorizedID" value="student">"""
                response.body(session.toResponseBody("text/html".toMediaType()))
            } else {
                onDownload(request)
                response.code(status)
                if (disposition != null) response.header("Content-Disposition", disposition)
                response.body(data.toResponseBody(type.toMediaType()))
            }
            response.build()
        }.build()
        return HttpVtopGateway(client, IsolatedCookieJar(InMemoryCookieStore()), CaptchaSolver { error("No login expected") })
    }

    @Test fun scopedRelativeLinkAndQuotedUrlUseVtopContext() = runTest {
        for (action in listOf("downloadFile?code=42", "vtopDownload('/vtop/downloadFile?code=42')")) {
            val result = gateway { request ->
                assertEquals("https://vtop.vit.ac.in/vtop/downloadFile?code=42", request.url.toString())
                assertEquals("GET", request.method)
            }.downloadCourseMaterial(action)
            assertArrayEquals(pdf, result)
        }
    }

    @Test fun buttonActionPostsTheSelectedFileIdInsteadOfGettingJavascript() = runTest {
        val html = """<table><tr><td>Notes</td><td><a href="#" onclick="downloadcoursematerial('42')">Download</a></td></tr></table>"""
        val material = (CourseMaterialParser().parse(html, "ABC") as ParseResult.Success).value.single()
        val result = gateway { request ->
            assertEquals("POST", request.method)
            assertEquals("/vtop/downloadCourseMaterialFacultyPdf", request.url.encodedPath)
            val form = request.body as FormBody
            val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
            assertEquals("42", fields["fileId"])
            assertEquals("token", fields["_csrf"])
            assertEquals("student", fields["authorizedID"])
        }.downloadCourseMaterial(material.downloadPath)
        assertArrayEquals(pdf, result)
    }

    @Test fun legacyRowsWithoutDownloadActionsAreNotMaterials() {
        val html = checkNotNull(javaClass.getResource("/fixtures/materials_actions.html")).readText()
        val materials = (CourseMaterialParser().parse(html, "ABC") as ParseResult.Success).value
        assertEquals(listOf("downloadcoursematerial('42')", "downloadFile?fileId=43", "fileId:44"), materials.map { it.downloadPath })
        assertEquals(ParseResult.AuthenticationRequired, CourseMaterialParser().parse("<input type=password>", "ABC"))
    }

    @Test fun portalLoginPageIsAnAuthenticationErrorEvenIfDisguised() = runTest {
        val failure = runCatching { gateway(page).downloadCourseFile("fileId:42") }.exceptionOrNull()
        assertTrue(failure is AuthenticationException && !failure.verificationRequired)
    }

    @Test fun interactiveVerificationPageIsDistinctFromBadFiles() = runTest {
        val challenge = """<div class="g-recaptcha" data-sitekey="synthetic"></div>""".toByteArray()
        val failure = runCatching {
            gateway(challenge, "text/html", status = 403).downloadCourseFile("fileId:42")
        }.exceptionOrNull()
        assertTrue(failure is AuthenticationException && failure.verificationRequired)
    }

    @Test fun unknownHtmlIsNotTreatedAsExpiredAuthentication() = runTest {
        val badResponse = """<html><div>Temporarily unavailable</div></html>""".toByteArray()
        val failure = runCatching { gateway(badResponse, "text/html").downloadCourseFile("fileId:42") }.exceptionOrNull()
        assertTrue(failure is IOException && failure !is AuthenticationException)
    }

    @Test fun postRejectsDisguisedLoginPage() = runTest {
        val error = runCatching { gateway(page).downloadCourseMaterial("fileId:42") }.exceptionOrNull()
        assertTrue(error is IOException)
    }

    @Test fun legacyGetRejectsHtmlJsonAndEmptyBodies() = runTest {
        for ((bytes, type) in listOf(
            page to "application/octet-stream", "<div>Access expired</div>".toByteArray() to "text/html",
            """{"error":"not available"}""".toByteArray() to "application/json",
            byteArrayOf() to "application/octet-stream",
        )) {
            val error = runCatching { gateway(bytes, type).downloadCourseMaterial("/vtop/downloadFile") }.exceptionOrNull()
            assertTrue("Expected invalid $type response to fail", error is IOException)
        }
    }

    @Test fun blockedAndEmptyLocatorsNeverMakeRequests() = runTest {
        for (action in listOf("", "#", "javascript:void(0)", "https://invalid.example/download", "http://vtop.vit.ac.in/vtop/download")) {
            val error = runCatching { gateway { error("Unexpected request") }.downloadCourseMaterial(action) }.exceptionOrNull()
            assertTrue("Expected rejection for $action", error is IOException)
        }
    }

    @Test fun legitimateBinaryOfAnySizeKeepsItsOriginalBytes() = runTest {
        val binary = ByteArray(24 * 1024) { it.toByte() }
        assertArrayEquals(binary, gateway(binary).downloadCourseMaterial("fileId:42"))
    }

    @Test fun cachedErrorPageDetectionOnlyRejectsPortalFailures() {
        assertTrue(isMaterialErrorPage(page))
        assertTrue(isMaterialErrorPage(" ".repeat(4000).plus("<html>VTOP</html>").toByteArray()))
        assertTrue(!isMaterialErrorPage(pdf))
        assertTrue(!isMaterialErrorPage(ByteArray(24 * 1024) { it.toByte() }))
        assertTrue(!isMaterialErrorPage("<h1>HTML examples</h1>".toByteArray()))
    }

    @Test fun useServerFilenameForOfficeDocumentAndDoNotTreatItAsZip() = runTest {
        val zip = "PK\u0003\u0004synthetic".toByteArray()
        val download = gateway(zip, disposition = "attachment; filename*=UTF-8''..%2FWeek%201.pptx")
            .downloadCourseFile("fileId:101")
        assertEquals("Week 1.pptx", download.nameFor("Topic"))
        assertArrayEquals(zip, download.bytes)
    }

    @Test fun pdfSignatureAndSafeExtensionSurviveMisleadingNamesAndLengthLimit() = runTest {
        val download = gateway(pdf, disposition = """attachment; filename="notes.bin"""")
            .downloadCourseFile("fileId:102")
        assertEquals("notes.pdf", download.nameFor("Week 2"))
        val longName = gateway(pdf).downloadCourseFile("fileId:103").nameFor("A".repeat(150))
        assertTrue(longName.endsWith(".pdf") && longName.length <= 120)
    }

    @Test fun invalidDocumentDoesNotEraseTheMaterialList() {
        assertTrue(CourseMaterialParser().parse("<div>Maintenance</div>", "ABC") is ParseResult.InvalidDocument)
    }
}
