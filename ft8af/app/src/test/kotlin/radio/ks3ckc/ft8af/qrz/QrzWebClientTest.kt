package radio.ks3ckc.ft8af.qrz

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

    /**
     * Serves [respond] for every request and records the most requests it ever
     * had in hand at once. Every request but the first is held for [holdMs], so
     * requests sent together overlap and requests sent one by one do not.
     */
    private class OverlapDispatcher(
        private val holdMs: Long = 300,
        private val respond: (RecordedRequest) -> MockResponse,
    ) : Dispatcher() {
        private val first = AtomicBoolean(true)
        private val inHand = AtomicInteger(0)
        val mostAtOnce = AtomicInteger(0)
        val requests = AtomicInteger(0)

        override fun dispatch(request: RecordedRequest): MockResponse {
            requests.incrementAndGet()
            val now = inHand.incrementAndGet()
            mostAtOnce.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            try {
                if (!first.getAndSet(false)) Thread.sleep(holdMs)
                return respond(request)
            } finally {
                inHand.decrementAndGet()
            }
        }
    }

    private suspend fun lookUpTogether(calls: List<String>): List<String?> = coroutineScope {
        calls.map { call -> async(Dispatchers.IO) { QrzWebClient.fetchProfileImage(call) } }.awaitAll()
    }

    private suspend fun lookUpTogether(count: Int): List<String?> = lookUpTogether((1..count).map { "K1A$it" })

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

        val results = lookUpTogether(12)

        assertThat(results.filterNotNull()).isEmpty()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `the page is asked again once the back-off has passed`() = runBlocking<Unit> {
        server.enqueue(botCheck())
        QrzWebClient.fetchProfileImage("K1ABC")

        nowMs += QRZ_BOT_CHECK_BACKOFF_MS - 1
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

        nowMs += QRZ_BOT_CHECK_BACKOFF_MS
        server.enqueue(botCheck())
        assertThat(QrzWebClient.fetchProfileImage("W1AW")).isNull()
        assertThat(server.requestCount).isEqualTo(2)

        nowMs += QRZ_BOT_CHECK_BACKOFF_MS - 1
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
    fun `a bare 403 pauses the page for minutes, not the bot check's hour`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(403).setBody("Forbidden"))

        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNull()
        assertThat(QrzWebClient.isBlocked()).isTrue()
        assertThat(QrzWebClient.fetchProfileImage("W1AW")).isNull()
        assertThat(server.requestCount).isEqualTo(1)

        nowMs += QRZ_REFUSED_BACKOFF_MS
        assertThat(QrzWebClient.isBlocked()).isFalse()
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1abc/photo.jpg"))
        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNotNull()
    }

    @Test
    fun `a 429 pauses the page for as long as Retry-After says`() = runBlocking<Unit> {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))

        assertThat(QrzWebClient.fetchProfileImage("K1ABC")).isNull()

        nowMs += 120_000 - 1
        assertThat(QrzWebClient.isBlocked()).isTrue()
        nowMs += 1
        assertThat(QrzWebClient.isBlocked()).isFalse()
    }

    @Test
    fun `a short refusal never shortens a bot check's back-off`() = runBlocking<Unit> {
        // Open the page first, so the next two requests go out together.
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1open/photo.jpg"))
        QrzWebClient.fetchProfileImage("K1OPEN")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/db/K1SLOW") {
                    Thread.sleep(300) // lands after the bot check
                    MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
                } else {
                    botCheck()
                }
        }

        lookUpTogether(listOf("K1SLOW", "K1FAST"))

        nowMs += QRZ_BOT_CHECK_BACKOFF_MS - 1
        assertThat(QrzWebClient.isBlocked()).isTrue()
    }

    @Test
    fun `once the page has answered the rest of the screen loads together`() = runBlocking<Unit> {
        // Code review of #1014: lookups queued behind the first one stayed one
        // at a time after it succeeded, so a first screen loaded serially.
        val dispatcher = OverlapDispatcher { profilePage("https://cdn-bio.qrz.com${it.path}.jpg") }
        server.dispatcher = dispatcher

        val results = lookUpTogether(6)

        assertThat(results.filterNotNull()).hasSize(6)
        assertThat(dispatcher.mostAtOnce.get()).isGreaterThan(1)
    }

    @Test
    fun `an answer with no page also lets the rest go together`() = runBlocking<Unit> {
        // A 404 is QRZ answering, not QRZ refusing.
        val dispatcher = OverlapDispatcher { MockResponse().setResponseCode(404).setBody("Not found") }
        server.dispatcher = dispatcher

        assertThat(lookUpTogether(6).filterNotNull()).isEmpty()

        assertThat(QrzWebClient.isBlocked()).isFalse()
        assertThat(dispatcher.mostAtOnce.get()).isGreaterThan(1)
    }

    @Test
    fun `with no answer at all the lookups do not queue up behind each other`() = runBlocking<Unit> {
        // A dead link: the request goes out and the connection drops with no
        // answer. A dozen timeouts one after another would take minutes.
        val dispatcher = OverlapDispatcher { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        server.dispatcher = dispatcher

        assertThat(lookUpTogether(6).filterNotNull()).isEmpty()

        assertThat(dispatcher.requests.get()).isAtLeast(6)
        assertThat(QrzWebClient.isBlocked()).isFalse()
        assertThat(dispatcher.mostAtOnce.get()).isGreaterThan(1)
        // Nothing was learned: the next lookup still goes ahead of the rest.
        val refusing = OverlapDispatcher(holdMs = 0) { botCheck() }
        server.dispatcher = refusing
        assertThat(lookUpTogether(8).filterNotNull()).isEmpty()
        assertThat(refusing.requests.get()).isEqualTo(1)
    }

    @Test
    fun `a late answer does not reopen the page while it is refusing`() = runBlocking<Unit> {
        // Code review of #1014. The page is open, then two requests go out
        // together: one is refused at once, the other gets its page later.
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1open/photo.jpg"))
        QrzWebClient.fetchProfileImage("K1OPEN")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path == "/db/K1SLOW") {
                    Thread.sleep(300)
                    profilePage("https://cdn-bio.qrz.com/c/k1slow/photo.jpg")
                } else {
                    botCheck()
                }
        }
        lookUpTogether(listOf("K1SLOW", "K1FAST"))
        assertThat(QrzWebClient.isBlocked()).isTrue()

        // The back-off ends and QRZ is still refusing: a screen of avatars
        // must again cost one request, not one each.
        nowMs += QRZ_BOT_CHECK_BACKOFF_MS
        val refusing = OverlapDispatcher(holdMs = 0) { botCheck() }
        server.dispatcher = refusing

        assertThat(lookUpTogether(8).filterNotNull()).isEmpty()

        assertThat(refusing.requests.get()).isEqualTo(1)
    }

    @Test
    fun `a photo already found can be read back with no request`() = runBlocking<Unit> {
        assertThat(QrzWebClient.cachedProfileImage("K1ABC")).isNull()
        server.enqueue(profilePage("https://cdn-bio.qrz.com/c/k1abc/photo.jpg"))
        QrzWebClient.fetchProfileImage("K1ABC")

        assertThat(QrzWebClient.cachedProfileImage(" k1abc ")).isEqualTo("https://cdn-bio.qrz.com/c/k1abc/photo.jpg")
        assertThat(QrzWebClient.cachedProfileImage("W1AW")).isNull()
        assertThat(QrzWebClient.cachedProfileImage("  ")).isNull()
        assertThat(server.requestCount).isEqualTo(1)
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
