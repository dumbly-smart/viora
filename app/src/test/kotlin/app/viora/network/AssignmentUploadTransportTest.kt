package app.viora.network

import app.viora.parser.DigitalAssignmentParser
import app.viora.parser.DigitalAssignmentSubject
import app.viora.parser.ParseResult
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AssignmentUploadTransportTest {
    private val subject = DigitalAssignmentSubject("CLASS", "SYN101", "Synthetic")
    private val table = """
        <table class="customTable">
          <thead><tr><th>Title</th><th>Due Date</th><th>Last Upload</th><th>Upload</th></tr></thead>
          <tbody><tr><td>Lab</td><td>20-Dec-2099</td><td>Not uploaded</td>
          <td><form method="POST" enctype="multipart/form-data" action="/vtop/examinations/submit">
           <input type="hidden" name="code" value="task-code">
           <input type="file" name="solution" accept=".pdf" data-max-bytes="100">
          </form></td></tr></tbody>
        </table>
    """.trimIndent()
    private val id = (DigitalAssignmentParser().parseDetails(table, subject) as ParseResult.Success).value.single().id
    private var posts = 0
    private var posted = ""
    private var oneShot = false

    private fun gateway(html: String = table, responseCode: Int = 200, brokenSecondSubject: Boolean = false): HttpVtopGateway {
        var subjectCount = 0
        val interceptor = Interceptor { chain ->
            val request = chain.request()
            var code = 200
            val reply = when (request.url.encodedPath) {
                "/vtop/init/page" -> "<input name='_csrf' value='test-token'><input name='authorizedID' value='SYNTHETIC'>"
                "/vtop/examinations/doDigitalAssignment" -> {
                    val row = "<tr class='tableContent'><td>1</td><td>CLASS</td><td>SYN101</td><td>Synthetic</td><td>Lab</td></tr>"
                    "<table>" + row + (if (brokenSecondSubject) row.replace("CLASS", "SECOND") else "") + "</table>"
                }
                "/vtop/examinations/processDigitalAssignment" -> if (!brokenSecondSubject || subjectCount++ == 0) html else "<input type=password>"
                "/vtop/examinations/submit" -> {
                    posts++
                    val body = requireNotNull(request.body)
                    oneShot = body.isOneShot()
                    posted = Buffer().also(body::writeTo).readUtf8()
                    code = responseCode
                    "Acknowledged"
                }
                else -> error("Unexpected route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
                .body(reply.toResponseBody()).build()
        }
        return HttpVtopGateway(OkHttpClient.Builder().addInterceptor(interceptor).build(),
            IsolatedCookieJar(InMemoryCookieStore()), CaptchaSolver { error("Not a login test") })
    }

    @Test fun `multipart is one shot and includes one file, row fields and active CSRF token`() = runTest {
        gateway().uploadDigitalAssignment("term", id, "answer.pdf", "application/pdf", "sample file".toByteArray())
        assertEquals(1, posts)
        assertTrue(oneShot)
        assertTrue(posted.contains("name=\"code\"") && posted.contains("task-code"))
        assertTrue(posted.contains("name=\"_csrf\"") && posted.contains("test-token"))
        assertTrue(posted.contains("name=\"solution\"; filename=\"answer.pdf\""))
        assertEquals(1, posted.split("sample file").size - 1)
    }

    @Test fun `unsafe or absent current form prevents the file POST`() = runTest {
        for (action in listOf("", "//others.example/file", "http://vtop.vit.ac.in/upload", "https://vtop.vit.ac.in:9123/vtop/upload")) {
            val gateway = gateway(table.replace("/vtop/examinations/submit", action))
            assertTrue(runCatching { gateway.uploadDigitalAssignment("term", id, "answer.pdf", "application/pdf", byteArrayOf(1)) }.isFailure)
        }
        assertEquals(0, posts)
    }

    @Test fun `failure after POST is unconfirmed and never automatically retried`() = runTest {
        val error = runCatching {
            gateway(responseCode = 503).uploadDigitalAssignment("term", id, "answer.pdf", "application/pdf", byteArrayOf(1))
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(1, posts)
    }

    @Test fun `empty files and expired forms are blocked before POST`() = runTest {
        assertTrue(runCatching { gateway().uploadDigitalAssignment("term", id, "answer.pdf", "application/pdf", byteArrayOf()) }.isFailure)
        val expired = table.replace("2099", "2001")
        val expiredId = (DigitalAssignmentParser().parseDetails(expired, subject) as ParseResult.Success).value.single().id
        assertTrue(runCatching { gateway(expired).uploadDigitalAssignment("term", expiredId, "answer.pdf", "application/pdf", byteArrayOf(1)) }.isFailure)
        assertEquals(0, posts)
    }

    @Test fun `a missing subject response cannot silently clear the other cached assignments`() = runTest {
        val result = runCatching { gateway(brokenSecondSubject = true).digitalAssignments("term") }
        assertTrue(result.exceptionOrNull() is AuthenticationException)
        assertEquals(0, posts)
    }

    @Test fun `a pending submission cannot silently become a replacement`() = runTest {
        val changed = gateway(table.replace("Not uploaded", "submitted-elsewhere.pdf"))
        val result = runCatching { changed.uploadDigitalAssignment("term", id, "answer.pdf", "application/pdf", byteArrayOf(1)) }
        assertTrue(result.isFailure)
        assertEquals(0, posts)
    }

    @Test fun `only the reviewed previous file may be replaced`() = runTest {
        val existing = gateway(table.replace("Not uploaded", "previous.pdf"))
        assertTrue(runCatching {
            existing.uploadDigitalAssignment("term", id, "answer.pdf", "application/pdf", byteArrayOf(1), "different.pdf")
        }.isFailure)
        assertEquals(0, posts)
        existing.uploadDigitalAssignment("term", id, "answer.pdf", "application/pdf", byteArrayOf(1), "previous.pdf")
        assertEquals(1, posts)
    }
}
