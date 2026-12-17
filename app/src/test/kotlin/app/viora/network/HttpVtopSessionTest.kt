package app.viora.network

import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpVtopSessionTest {
    private val url = "https://vtop.vit.ac.in/vtop/init/page".toHttpUrl()
    private val jar = IsolatedCookieJar(InMemoryCookieStore()).apply {
        replace(listOf(Cookie.Builder().name("TEST").value("synthetic").hostOnlyDomain(url.host).path("/vtop").secure().build()))
    }
    private val home = "<input name=authorizedID value=SYNTHETIC><input name=_csrf value=token>"

    private fun gateway(reply: (String) -> Pair<Int, String>): HttpVtopGateway {
        val client = OkHttpClient.Builder().cookieJar(jar).addInterceptor { chain ->
            val request = chain.request()
            val (code, html) = reply(request.url.encodedPath)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("Synthetic").body(html.toResponseBody()).build()
        }.build()
        return HttpVtopGateway(client, jar, CaptchaSolver { error("Must not log in") })
    }

    @Test fun `missing academic page preserves session and tokens for the next resource`() = runTest {
        var calls = 0
        val gateway = gateway { path ->
            when {
                path == url.encodedPath -> 200 to home
                ++calls == 1 -> 404 to "Page unavailable"
                else -> 200 to "<select id=semesterSubId><option value=WIN>Winter</option></select>"
            }
        }
        assertEquals(SessionState.Active, gateway.sessionState())
        val failure = runCatching { gateway.semesters() }.exceptionOrNull()
        assertEquals(404, (failure as? VtopHttpException)?.statusCode)
        assertEquals(1, jar.loadForRequest(url).size)
        assertEquals("WIN", gateway.semesters().single().id)
    }

    @Test fun `unknown outage pages never imply expired credentials or grant access`() = runTest {
        for (status in listOf(200, 404, 503)) {
            val failure = runCatching { gateway { status to "<h1>Maintenance</h1>" }.sessionState() }.exceptionOrNull()
            assertTrue(failure is IOException && failure !is AuthenticationException)
            assertEquals(1, jar.loadForRequest(url).size)
        }
    }

    @Test fun `known session timeout is not accepted as a valid session`() = runTest {
        assertEquals(SessionState.Missing, gateway { 200 to "Session timed out" }.sessionState())
    }

    @Test fun `explicit verification is not missing credentials`() = runTest {
        for (page in listOf("<div class=g-recaptcha></div>", "<input name=captchaStr>", "<form action='/mandatory/data/off'></form>")) {
            assertEquals(SessionState.VerificationRequired, gateway { 200 to page }.sessionState())
        }
    }

    @Test fun `academic challenge stops before being parsed as academic data`() = runTest {
        val gateway = gateway { path ->
            200 to if (path == url.encodedPath) home else "<div class=g-recaptcha></div>"
        }
        assertEquals(SessionState.Active, gateway.sessionState())
        val failure = runCatching { gateway.semesters() }.exceptionOrNull()
        assertTrue(failure is AuthenticationException && failure.verificationRequired)
        assertEquals(1, jar.loadForRequest(url).size)
    }

    @Test fun `session with a feedback menu link is not a mandatory challenge`() = runTest {
        assertEquals(SessionState.Active, gateway { 200 to "$home<a href='/feedback'>Feedback</a>" }.sessionState())
    }
}
