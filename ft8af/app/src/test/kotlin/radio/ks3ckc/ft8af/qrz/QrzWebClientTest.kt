package radio.ks3ckc.ft8af.qrz

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Drives the QrzWebClient singleton against a MockWebServer through its
 * `baseUrl` seam, with a hand-stepped clock for the back-off.
 *
 * The case that matters is QRZ answering the public profile page with a bot
 * check (Discord report, December 2026): the client must notice, stop asking,
 * and start again by itself later. Robolectric is needed for android.util.Log.
 */
@RunWith(RobolectricTestRunner::class)
class QrzWebClientTest {

    private lateinit var server: MockWebServer
    private var nowMs = 1_000_000L

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        QrzWebClient.resetForTests()
        QrzWebClient.baseUrl = server.url("/db/").toString()
        QrzWebClient.clock = { nowMs }
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() } // one test shuts it down itself
        QrzWebClient.resetForTests()
    }

    // What QRZ answers a plain HTTP client with since the bot check went up.
    private fun botCheck(): MockResponse = MockResponse()
        .setResponseCode(403)
        .setHeader("cf-mitigated", "challenge")
        .setHeader("Content-Type", "text/html; charset=UTF-8")
        .setBody(CHALLENGE_PAGE)

    private fun profilePage(image: String): MockResponse = MockResponse().setBody(
        """<html><head><meta property="og:image" content="$image"></head><body></body></html>""",
    )

    @Test
    fun `og image on the profile page is the photo`() = runBlocking<Unit> {
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1abc/photo.jpg"))

        assertThat(QrzWebClient.fetchProfileImage("k1abc "))
            .isEqualTo("https://cdn-bio.qrz.com/c/k1abc/photo.jpg")
        assertThat(server.takeRequest().path).isEqualTo("/db/K1ABC")
        assertThat(QrzWebClient.isBlocked()).isFalse()
    }

    @Test
    fun `a found photo is cached`() = runBlocking<Unit> {
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1abc/photo.jpg"))

        QrzWebClient.fetchProfileImage("K1ABC")
        val again = QrzWebClient.fetchProfileImage("K1ABC")

        assertThat(again).isEqualTo("https://cdn-bio.qrz.com/c/k1abc/photo.jpg")
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `the mypic image is used when there is no og image`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setBody("""<img id="mypic" src="https://cdn-bio.qrz.com/a.jpg">"""))
        server.enqueue(MockResponse().setBody("""<img src="https://cdn-bio.qrz.com/b.jpg" id="mypic">"""))

        assertThat(QrzWebClient.fetchProfileImage("K1AAA")).isEqualTo("https://cdn-bio.qrz.com/a.jpg")
        assertThat(QrzWebClient.fetchProfileImage("K1BBB")).isEqualTo("https://cdn-bio.qrz.com/b.jpg")
    }

    @Test
    fun `the QRZ placeholder is not a photo`() = runBlocking<Unit> {
        server.enqueue(profilePage("https://s3.amazonaws.com/files.qrz.com/static/qrz/qrz_com.svgz"))

        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNull()
        assertThat(QrzWebClient.isBlocked()).isFalse()
    }

    @Test
    fun `a page with no photo is not a refusal`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setBody("<html><body>no such callsign</body></html>"))
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1abc/photo.jpg"))

        assertThat(QrzWebClient.fetchProfileImage("K1NOPE")).isNull()
        assertThat(QrzWebClient.isBlocked()).isFalse()
        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNotNull()
    }

    @Test
    fun `a bot check gives no photo and starts the back-off`() = runBlocking<Unit> {
        server.enqueue(botCheck())

        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNull()

        assertThat(QrzWebClient.isBlocked()).isTrue()
    }

    @Test
    fun `while refused the page is not asked again`() = runBlocking<Unit> {
        server.enqueue(botCheck())
        QrzWebClient.fetchProfileImage("K1ABC")

        // A screen of other callsigns, and the same one again.
        assertThat(QrzWebClient.fetchProfileImage("W1AW")).isNull()
        assertThat(QrzWebClient.fetchProfileImage("JA1XYZ")).isNull()
        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNull()

        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `a screen of avatars costs one refused request`() = runBlocking<Unit> {
        repeat(12) { server.enqueue(botCheck()) }

        val results = (1..12).map { n ->
            async(Dispatchers.IO) { QrzWebClient.fetchProfileImage("K1A$n") }
        }.awaitAll()

        assertThat(results.filterNotNull()).isEmpty()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `the page is asked again once the back-off has passed`() = runBlocking<Unit> {
        server.enqueue(botCheck())
        QrzWebClient.fetchProfileImage("K1ABC")

        nowMs += QrzWebClient.BLOCK_BACKOFF_MS - 1
        assertThat(QrzWebClient.isBlocked()).isTrue()
        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNull()
        assertThat(server.requestCount).isEqualTo(1)

        nowMs += 1
        assertThat(QrzWebClient.isBlocked()).isFalse()
        // QRZ has lifted the check: photos come back with no app update.
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1abc/photo.jpg"))
        assertThat(QrzWebClient.fetchProfileImage("K1ABC"))
            .isEqualTo("https://cdn-bio.qrz.com/c/k1abc/photo.jpg")
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `still refused after the back-off means another full back-off`() = runBlocking<Unit> {
        server.enqueue(botCheck())
        QrzWebClient.fetchProfileImage("K1ABC")

        nowMs += QrzWebClient.BLOCK_BACKOFF_MS
        server.enqueue(botCheck())
        assertThat(QrzWebClient.fetchProfileImage("W1AW")).isNull()
        assertThat(server.requestCount).isEqualTo(2)

        nowMs += QrzWebClient.BLOCK_BACKOFF_MS - 1
        assertThat(QrzWebClient.isBlocked()).isTrue()
        assertThat(QrzWebClient.fetchProfileImage("JA1XYZ")).isNull()
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `photos found before the refusal still show`() = runBlocking<Unit> {
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1abc/photo.jpg"))
        QrzWebClient.fetchProfileImage("K1ABC")
        server.enqueue(botCheck())
        QrzWebClient.fetchProfileImage("W1AW")

        assertThat(QrzWebClient.isBlocked()).isTrue()
        assertThat(QrzWebClient.fetchProfileImage("K1ABC"))
            .isEqualTo("https://cdn-bio.qrz.com/c/k1abc/photo.jpg")
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `a plain 403 and a 429 are refusals too`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden"))
        QrzWebClient.fetchProfileImage("K1ABC")
        assertThat(QrzWebClient.isBlocked()).isTrue()

        QrzWebClient.resetForTests()
        QrzWebClient.baseUrl = server.url("/db/").toString()
        QrzWebClient.clock = { nowMs }
        server.enqueue(MockResponse().setResponseCode(429))
        QrzWebClient.fetchProfileImage("K1ABC")
        assertThat(QrzWebClient.isBlocked()).isTrue()
    }

    @Test
    fun `a bot check served with 200 is still a refusal`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setHeader("cf-mitigated", "challenge").setBody(CHALLENGE_PAGE))

        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNull()
        assertThat(QrzWebClient.isBlocked()).isTrue()
    }

    @Test
    fun `a missing page or a server error does not start the back-off`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(404).setBody("Not found"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("Internal error"))
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1abc/photo.jpg"))

        assertThat(QrzWebClient.fetchProfileImage("K1NOPE")).isNull()
        assertThat(QrzWebClient.fetchProfileImage("K1OOPS")).isNull()
        assertThat(QrzWebClient.isBlocked()).isFalse()
        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNotNull()
        assertThat(server.requestCount).isEqualTo(3)
    }

    @Test
    fun `no network does not start the back-off`() = runBlocking<Unit> {
        server.shutdown()

        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNull()
        assertThat(QrzWebClient.isBlocked()).isFalse()
    }

    @Test
    fun `a blank callsign asks nothing`() = runBlocking<Unit> {
        assertThat(QrzWebClient.fetchProfileImage("  ")).isNull()
        assertThat(server.requestCount).isEqualTo(0)
    }

    private companion object {
        // Shape of the interstitial QRZ serves; the ids are made up.
        const val CHALLENGE_PAGE = """<!DOCTYPE html><html lang="en-US"><head><title>Just a moment...</title>
<meta name="robots" content="noindex,nofollow"></head><body>
<noscript>Enable JavaScript and cookies to continue</noscript>
<script src="/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1?ray=0000000000000000"></script>
</body></html>"""
    }
}
