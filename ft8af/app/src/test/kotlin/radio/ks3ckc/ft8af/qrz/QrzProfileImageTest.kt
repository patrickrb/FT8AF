package radio.ks3ckc.ft8af.qrz

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Where a callsign's photo comes from ([resolveQrzProfileImage]) and what
 * counts as an HTTP refusal from QRZ ([qrzRefusalReason]). Plain logic: the
 * lookups are passed in, so no network and no runner.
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

        val image = resolveQrzProfileImage("K1ABC", xmlConfigured = true, xmlLookup = xml.fn, webLookup = web.fn)

        assertThat(image).isEqualTo("https://cdn-bio.qrz.com/xml.jpg")
        assertThat(xml.asked).containsExactly("K1ABC")
        assertThat(web.asked).isEmpty()
    }

    @Test
    fun `no photo from the XML API falls back to the page`() = runBlocking<Unit> {
        for (xmlAnswer in listOf(null, "")) {
            val xml = Lookup(xmlAnswer)
            val web = Lookup("https://cdn-bio.qrz.com/web.jpg")

            val image = resolveQrzProfileImage("K1ABC", xmlConfigured = true, xmlLookup = xml.fn, webLookup = web.fn)

            assertThat(image).isEqualTo("https://cdn-bio.qrz.com/web.jpg")
            assertThat(web.asked).containsExactly("K1ABC")
        }
    }

    @Test
    fun `without a QRZ login only the page is asked`() = runBlocking<Unit> {
        val xml = Lookup("https://cdn-bio.qrz.com/xml.jpg")
        val web = Lookup("https://cdn-bio.qrz.com/web.jpg")

        val image = resolveQrzProfileImage("K1ABC", xmlConfigured = false, xmlLookup = xml.fn, webLookup = web.fn)

        assertThat(image).isEqualTo("https://cdn-bio.qrz.com/web.jpg")
        assertThat(xml.asked).isEmpty()
    }

    @Test
    fun `no photo anywhere is null, so the avatar shows initials`() = runBlocking<Unit> {
        assertThat(
            resolveQrzProfileImage("K1ABC", xmlConfigured = true, xmlLookup = Lookup(null).fn, webLookup = Lookup(null).fn),
        ).isNull()
        // The refused-page case for an operator with no login.
        assertThat(
            resolveQrzProfileImage("K1ABC", xmlConfigured = false, xmlLookup = Lookup(null).fn, webLookup = Lookup(null).fn),
        ).isNull()
        assertThat(
            resolveQrzProfileImage("K1ABC", xmlConfigured = false, xmlLookup = Lookup(null).fn, webLookup = Lookup("").fn),
        ).isNull()
    }

    @Test
    fun `a QRZ login needs both a username and a password`() {
        assertThat(qrzXmlConfigured("k1abc", "secret")).isTrue()
        assertThat(qrzXmlConfigured("k1abc", "")).isFalse()
        assertThat(qrzXmlConfigured("", "secret")).isFalse()
        assertThat(qrzXmlConfigured(null, null)).isFalse()
    }

    // --- qrzRefusalReason ---------------------------------------------------

    @Test
    fun `the cf-mitigated header marks a bot check`() {
        // What QRZ sends today: 403 with the header.
        assertThat(qrzRefusalReason(403, "challenge", null))
            .isEqualTo("bot check (HTTP 403, cf-mitigated: challenge)")
        // The header decides, whatever the status.
        assertThat(qrzRefusalReason(200, "challenge", null)).isNotNull()
        assertThat(qrzRefusalReason(503, " challenge ", null)).contains("cf-mitigated: challenge)")
    }

    @Test
    fun `a challenge page without the header is still recognised`() {
        assertThat(qrzRefusalReason(503, null, "<title>Just a moment...</title>"))
            .isEqualTo("bot check page (HTTP 503)")
        assertThat(qrzRefusalReason(403, "", """<script src="/cdn-cgi/challenge-platform/h/b/x"></script>"""))
            .isEqualTo("bot check page (HTTP 403)")
    }

    @Test
    fun `403 and 429 are refusals on their own`() {
        assertThat(qrzRefusalReason(403, null, null)).isEqualTo("HTTP 403 Forbidden")
        assertThat(qrzRefusalReason(403, null, "Forbidden")).isEqualTo("HTTP 403 Forbidden")
        assertThat(qrzRefusalReason(429, null, null)).isEqualTo("HTTP 429 Too Many Requests")
    }

    @Test
    fun `ordinary answers are not refusals`() {
        assertThat(qrzRefusalReason(200, null, null)).isNull()
        assertThat(qrzRefusalReason(404, null, "Not found")).isNull()
        assertThat(qrzRefusalReason(500, null, "Internal error")).isNull()
        assertThat(qrzRefusalReason(503, null, "Service unavailable")).isNull()
        // A real profile page that happens to say the words is a 200: never read as a refusal.
        assertThat(qrzRefusalReason(200, null, "Just a moment")).isNull()
    }
}
