package radio.ks3ckc.ft8af.weblog

import android.database.MatrixCursor
import com.google.common.truth.Truth.assertThat
import com.k1af.ft8af.GeneralVariables
import com.k1af.ft8af.html.LogHttpServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/** The web log over a real connection: no page is served without the code. */
@RunWith(RobolectricTestRunner::class)
class WebLogAccessTest {
    private val access = WebLogAccess()
    private lateinit var server: LogHttpServer

    @Before
    fun setUp() {
        GeneralVariables.getInstance().setMainContext(RuntimeEnvironment.getApplication())
        // No view model: a request that got past the gate to the database would fail, not pass.
        server = LogHttpServer(null, 0, WebLogSignIn(access))
        server.start()
    }

    @After
    fun tearDown() = server.stop()

    private class Answer(val status: Int, val body: String, val cookie: String?)

    private fun request(
        path: String,
        post: String? = null,
        cookie: String? = null,
    ): Answer {
        val c = URL("http://127.0.0.1:${server.listeningPort}$path").openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 5_000
        c.readTimeout = 5_000
        cookie?.let { c.setRequestProperty("Cookie", it) }
        post?.let {
            c.doOutput = true
            c.outputStream.use { o -> o.write(it.toByteArray()) }
        }
        val status = c.responseCode
        val body = (if (status >= 400) c.errorStream else c.inputStream)?.bufferedReader()?.readText().orEmpty()
        return Answer(status, body, c.getHeaderField("Set-Cookie"))
    }

    @Test
    fun withoutTheCode_everyAddressAsksForIt() {
        val paths =
            listOf(
                "/", "/config", "/CONFIG", "//config", "/debug", "/allTable", "/QSOLogs", "/DOWNALLQSL", "/DOWNQSL/202701",
                "/DELQSL/202701", "/DELQSLCALLSIGN/K1AF", "/DELFOLLOW/K1AF", "/IMPORTLOGDATA", "/signin",
            )
        for (path in paths) {
            val answer = request(path)
            assertThat(answer.status).isEqualTo(401)
            assertThat(answer.body).contains("name=\"code\"")
            assertThat(answer.body).doesNotContain(access.code)
            assertThat(answer.cookie).isNull()
        }
        assertThat(request("/config", cookie = "${WebLogAccess.COOKIE}=").status).isEqualTo(401)
        assertThat(request("/config", cookie = "${WebLogAccess.COOKIE}=${access.code}").status).isEqualTo(401)
    }

    @Test
    fun theCode_opensTheLogInThatBrowser() {
        val answer = request("/signin", post = "code=${access.code}")
        assertThat(answer.status).isEqualTo(303)
        assertThat(answer.cookie).contains("HttpOnly")
        assertThat(answer.cookie).contains("SameSite=Strict")
        val home = request("/", cookie = answer.cookie!!.substringBefore(';'))
        assertThat(home.status).isEqualTo(200)
        assertThat(home.body).contains("/config")
    }

    @Test
    fun tooManyWrongCodes_lockOutEvenTheRightOne() {
        val wrong = if (access.code == "000000") "000001" else "000000"
        repeat(WebLogAccess.MAX_WRONG) { assertThat(request("/signin", post = "code=$wrong").status).isEqualTo(401) }
        val answer = request("/signin", post = "code=${access.code}")
        assertThat(answer.status).isEqualTo(401)
        assertThat(answer.cookie).isNull()
        assertThat(answer.body).doesNotContain("name=\"code\"")
    }

    @Test
    fun anOversizedSignIn_isRefused() {
        val answer = request("/signin", post = "code=${access.code}&x=" + "y".repeat(2_000))
        assertThat(answer.status).isEqualTo(401)
        assertThat(answer.cookie).isNull()
    }

    @Test
    fun theSettingsPage_hidesEverySecret() {
        val secrets =
            listOf("qrzApiKey", "qrzXmlPassword", "icomPassword", "cloudlogApiKey", "wrlApiKey", "cloudlogServerAddress")
        val stored = MatrixCursor(arrayOf("KeyName", "Value"))
        secrets.forEach { stored.addRow(arrayOf(it, "hunter2")) }
        stored.addRow(arrayOf("callsign", "K1AF"))
        stored.addRow(arrayOf("blockedKeywords", "TEST"))
        stored.addRow(arrayOf("wrlApiKey", ""))

        val shown = LogHttpServer.withoutSecrets(stored)
        val rows = buildList { while (shown.moveToNext()) add(shown.getString(0) to shown.getString(1)) }
        assertThat(rows).containsExactlyElementsIn(
            secrets.map { it to "******" } +
                listOf("callsign" to "K1AF", "blockedKeywords" to "TEST", "wrlApiKey" to ""),
        ).inOrder()
    }

    @Test
    fun theWebLog_isOffByDefault() {
        assertThat(GeneralVariables.enableWebLog).isFalse()
    }

    @Test
    fun theAddressShown_isTheLocalNetworkOne() {
        fun ip(text: String) = InetAddress.getByName(text)
        assertThat(WebLog.pickAddress(listOf("rmnet0" to ip("10.1.2.3"), "wlan0" to ip("192.168.1.20")))).isEqualTo("192.168.1.20")
        assertThat(WebLog.pickAddress(listOf("rmnet0" to ip("10.1.2.3")))).isNull()
        assertThat(WebLog.pickAddress(emptyList())).isNull()
    }
}
