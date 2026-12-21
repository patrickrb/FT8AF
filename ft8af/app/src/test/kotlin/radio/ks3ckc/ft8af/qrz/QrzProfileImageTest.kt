package radio.ks3ckc.ft8af.qrz

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Where a callsign's photo comes from ([resolveQrzProfileImage]) and what
 * counts as an HTTP refusal from QRZ ([qrzRefusal]). Plain logic: the lookups
 * are passed in, so no network and no runner.
 */
class QrzProfileImageTest {

    private class Lookup(private val answer: String?) {
        val asked = mutableListOf<String>()
        val fn: suspend (String) -> String? = { callsign ->
            asked += callsign
            answer
        }
    }

    // --- resolveQrzProfileImage ---------------------------------------------

    @Test
    fun `with a QRZ login the XML API answers and the page is left alone`() = runBlocking<Unit> {
        val xml = Lookup("https://cdn-bio.qrz.com/xml.jpg")
        val web = Lookup("https://cdn-bio.qrz.com/web.jpg")

        val image = resolveQrzProfileImage("K1ABC", xmlConfigured = true, xmlLookup = xml.fn, webLookup = web.fn, webCached = NOT_CACHED)

        assertThat(image).isEqualTo("https://cdn-bio.qrz.com/xml.jpg")
        assertThat(xml.asked).containsExactly("K1ABC")
        assertThat(web.asked).isEmpty()
    }

    @Test
    fun `no photo from the XML API falls back to the page`() = runBlocking<Unit> {
        for (xmlAnswer in listOf(null, "")) {
            val xml = Lookup(xmlAnswer)
            val web = Lookup("https://cdn-bio.qrz.com/web.jpg")

            val image = resolveQrzProfileImage("K1ABC", xmlConfigured = true, xmlLookup = xml.fn, webLookup = web.fn, webCached = NOT_CACHED)

            assertThat(image).isEqualTo("https://cdn-bio.qrz.com/web.jpg")
            assertThat(web.asked).containsExactly("K1ABC")
        }
    }

    @Test
    fun `without a QRZ login only the page is asked`() = runBlocking<Unit> {
        val xml = Lookup("https://cdn-bio.qrz.com/xml.jpg")
        val web = Lookup("https://cdn-bio.qrz.com/web.jpg")

        val image = resolveQrzProfileImage("K1ABC", xmlConfigured = false, xmlLookup = xml.fn, webLookup = web.fn, webCached = NOT_CACHED)

        assertThat(image).isEqualTo("https://cdn-bio.qrz.com/web.jpg")
        assertThat(xml.asked).isEmpty()
    }

    @Test
    fun `no photo anywhere is null, so the avatar shows initials`() = runBlocking<Unit> {
        assertThat(
            resolveQrzProfileImage("K1ABC", xmlConfigured = true, xmlLookup = Lookup(null).fn, webLookup = Lookup(null).fn, webCached = NOT_CACHED),
        ).isNull()
        // The refused-page case for an operator with no login.
        assertThat(
            resolveQrzProfileImage("K1ABC", xmlConfigured = false, xmlLookup = Lookup(null).fn, webLookup = Lookup(null).fn, webCached = NOT_CACHED),
        ).isNull()
        assertThat(
            resolveQrzProfileImage("K1ABC", xmlConfigured = false, xmlLookup = Lookup(null).fn, webLookup = Lookup("").fn, webCached = NOT_CACHED),
        ).isNull()
    }

    @Test
    fun `a QRZ login needs both a username and a password`() {
        assertThat(qrzXmlConfigured("k1abc", "secret")).isTrue()
        assertThat(qrzXmlConfigured("k1abc", "")).isFalse()
        assertThat(qrzXmlConfigured("", "secret")).isFalse()
        assertThat(qrzXmlConfigured(null, null)).isFalse()
    }

    @Test
    fun `a photo the page already gave is shown again with no request`() = runBlocking<Unit> {
        // Code review of #1014: XML-first made a login that can't return photos
        // (no XML subscription, a wrong password) pay a request per avatar.
        for (configured in listOf(true, false)) {
            val xml = Lookup(null)
            val web = Lookup(null)

            val image = resolveQrzProfileImage(
                "K1ABC",
                xmlConfigured = configured,
                xmlLookup = xml.fn,
                webLookup = web.fn,
                webCached = { call -> "https://cdn-bio.qrz.com/cached.jpg".takeIf { call == "K1ABC" } },
            )

            assertThat(image).isEqualTo("https://cdn-bio.qrz.com/cached.jpg")
            assertThat(xml.asked).isEmpty()
            assertThat(web.asked).isEmpty()
        }
    }

    // --- qrzRefusal ----------------------------------------------------------

    @Test
    fun `the cf-mitigated header marks a bot check`() {
        // What QRZ sends today: 403 with the header.
        assertThat(qrzRefusal(403, "challenge", null))
            .isEqualTo(QrzRefusal("bot check (HTTP 403, cf-mitigated: challenge)", QRZ_BOT_CHECK_BACKOFF_MS))
        // The header decides, whatever the status.
        assertThat(qrzRefusal(200, "challenge", null)?.backoffMs).isEqualTo(QRZ_BOT_CHECK_BACKOFF_MS)
        assertThat(qrzRefusal(503, " challenge ", null)?.reason).contains("cf-mitigated: challenge)")
    }

    @Test
    fun `a challenge page without the header is still recognised`() {
        assertThat(qrzRefusal(503, null, "<html><head><title>Just a moment...</title>"))
            .isEqualTo(QrzRefusal("bot check page (HTTP 503)", QRZ_BOT_CHECK_BACKOFF_MS))
        assertThat(qrzRefusal(403, "", "<script>window._cf_chl_opt = {cvId: '3'};</script>")?.reason)
            .isEqualTo("bot check page (HTTP 403)")
        assertThat(
            qrzRefusal(403, null, """<script src="/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1"></script>""")
                ?.backoffMs,
        ).isEqualTo(QRZ_BOT_CHECK_BACKOFF_MS)
    }

    @Test
    fun `Cloudflare's detection script on an ordinary error page is not a bot check`() {
        // Cloudflare injects this into normal HTML it proxies, error pages
        // included. It must not turn a missing callsign into a block.
        val page = """<html><head><title>QRZ - Not Found</title></head><body>No such callsign
<script src="/cdn-cgi/challenge-platform/scripts/jsd/main.js"></script></body></html>"""

        assertThat(qrzRefusal(404, null, page)).isNull()
        assertThat(qrzRefusal(500, null, page)).isNull()
        // The words in running text are not the challenge page's title either.
        assertThat(qrzRefusal(503, null, "<p>Just a moment, the server is busy</p>")).isNull()
    }

    @Test
    fun `a bare 403 or 429 is a refusal with a short back-off`() {
        assertThat(qrzRefusal(403, null, null)).isEqualTo(QrzRefusal("HTTP 403 Forbidden", QRZ_REFUSED_BACKOFF_MS))
        assertThat(qrzRefusal(403, null, "Forbidden")?.backoffMs).isEqualTo(QRZ_REFUSED_BACKOFF_MS)
        assertThat(qrzRefusal(429, null, null))
            .isEqualTo(QrzRefusal("HTTP 429 Too Many Requests", QRZ_REFUSED_BACKOFF_MS))
        assertThat(QRZ_REFUSED_BACKOFF_MS).isLessThan(QRZ_BOT_CHECK_BACKOFF_MS)
    }

    @Test
    fun `a 429 waits as long as Retry-After says`() {
        assertThat(qrzRefusal(429, null, null, retryAfter = "120")?.backoffMs).isEqualTo(120_000L)
        // Not for a bot check: the header there is no promise the check lifts.
        assertThat(qrzRefusal(429, "challenge", null, retryAfter = "120")?.backoffMs)
            .isEqualTo(QRZ_BOT_CHECK_BACKOFF_MS)
        assertThat(qrzRefusal(403, null, null, retryAfter = "120")?.backoffMs).isEqualTo(QRZ_REFUSED_BACKOFF_MS)
    }

    @Test
    fun `Retry-After is read in seconds and kept within bounds`() {
        assertThat(retryAfterMs("120")).isEqualTo(120_000L)
        assertThat(retryAfterMs(" 300 ")).isEqualTo(300_000L)
        assertThat(retryAfterMs("0")).isEqualTo(QRZ_MIN_BACKOFF_MS)
        assertThat(retryAfterMs("5")).isEqualTo(QRZ_MIN_BACKOFF_MS)
        assertThat(retryAfterMs("86400")).isEqualTo(QRZ_MAX_BACKOFF_MS)
        assertThat(retryAfterMs(Long.MAX_VALUE.toString())).isEqualTo(QRZ_MAX_BACKOFF_MS)
        // Missing, negative, or the HTTP-date form: the caller's default applies.
        assertThat(retryAfterMs(null)).isNull()
        assertThat(retryAfterMs("")).isNull()
        assertThat(retryAfterMs("-5")).isNull()
        assertThat(retryAfterMs("Wed, 21 Oct 2026 07:28:00 GMT")).isNull()
    }

    @Test
    fun `ordinary answers are not refusals`() {
        assertThat(qrzRefusal(200, null, null)).isNull()
        assertThat(qrzRefusal(404, null, "Not found")).isNull()
        assertThat(qrzRefusal(500, null, "Internal error")).isNull()
        assertThat(qrzRefusal(503, null, "Service unavailable")).isNull()
        // A real profile page that happens to say the words is a 200: never read as a refusal.
        assertThat(qrzRefusal(200, null, "<title>Just a moment")).isNull()
    }

    private companion object {
        val NOT_CACHED: (String) -> String? = { null }
    }
}
