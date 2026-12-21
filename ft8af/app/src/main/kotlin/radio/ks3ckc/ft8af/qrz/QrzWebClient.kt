package radio.ks3ckc.ft8af.qrz

import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.k1af.ft8af.GeneralVariables
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Reads a callsign's profile photo URL from the public QRZ profile page
 * (https://www.qrz.com/db/CALLSIGN). The page needs no QRZ account, which is
 * why it used to serve every operator, free tier included.
 *
 * The page is HTML; we look for the OpenGraph `og:image` meta tag first
 * (QRZ sets this consistently for sharing), and fall back to the
 * `<img id="mypic">` pattern used in the page body.
 *
 * **QRZ can turn this client away.** In December 2026 it put the profile pages
 * behind a Cloudflare bot check: every request from a plain HTTP client gets
 * `403` with `cf-mitigated: challenge` and a "Just a moment..." page, whatever
 * the User-Agent. Only a browser that runs the challenge script gets through,
 * and this client does not try to: the check is QRZ saying apps are not
 * welcome on that page. Instead it notices the refusal ([qrzRefusalReason]) and
 * leaves the page alone for [BLOCK_BACKOFF_MS], so a list of avatars costs one
 * refused request, not one per row on every recomposition. While refused,
 * photos come only from the QRZ XML API ([QrzXmlClient], needs the operator's
 * QRZ login and an XML subscription); see [resolveQrzProfileImage].
 *
 * Results are cached in-memory (LRU, 200 entries). Failures (callsign
 * not found, no photo, network error) return null but aren't cached so
 * a retry can succeed if QRZ later adds a photo.
 */
object QrzWebClient {
    private const val TAG = "QrzWebClient"
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android) ft8af/1.0"
    private const val CACHE_MAX = 200
    private const val DEFAULT_BASE_URL = "https://www.qrz.com/db/"

    /** Enough of an error page to recognise a bot check; the page itself is ~5 kB. */
    private const val ERROR_BODY_HEAD_CHARS = 8192

    /** How long the profile page is left alone after QRZ turns the app away. */
    internal const val BLOCK_BACKOFF_MS = 60 * 60 * 1000L

    @VisibleForTesting
    @JvmField
    internal var baseUrl: String = DEFAULT_BASE_URL

    /** Monotonic ms; injected so tests can step past the back-off. */
    @VisibleForTesting
    @JvmField
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    private val cache = LruCache<String, String>(CACHE_MAX)

    // 0 = never refused. Compared against [clock], which only moves forward.
    @Volatile private var blockedUntilMs = 0L

    // Whether the page has answered normally since the last refusal. Until it
    // has, requests go one at a time (see fetchProfileImage).
    @Volatile private var knownOpen = false
    private val probeMutex = Mutex()

    private val ogImageRegex = Regex(
        """<meta\s+property=["']og:image["']\s+content=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val mypicRegex = Regex(
        """<img[^>]*id=["']mypic["'][^>]*src=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val mypicRegexReversed = Regex(
        """<img[^>]*src=["']([^"']+)["'][^>]*id=["']mypic["']""",
        RegexOption.IGNORE_CASE,
    )

    private sealed class Fetched {
        class Page(val html: String) : Fetched()
        class Refused(val reason: String) : Fetched()
        object Failed : Fetched()
    }

    fun clearCache() {
        cache.clear()
    }

    /** Whether QRZ turned the app away recently and the page is being left alone. */
    fun isBlocked(): Boolean = clock() < blockedUntilMs

    /** Returns the profile image URL for [callsign], or null on any failure. */
    suspend fun fetchProfileImage(callsign: String): String? = withContext(Dispatchers.IO) {
        val key = callsign.trim().uppercase()
        if (key.isEmpty()) return@withContext null

        cache.get(key)?.let { return@withContext it }

        // QRZ said no. Asking again gets the same answer and adds one more
        // refused request from the operator's address.
        if (isBlocked()) return@withContext null

        val url = baseUrl + URLEncoder.encode(key, StandardCharsets.UTF_8.name())
        // A screen full of avatars asks for them all at once. Until the page is
        // known to answer, go one at a time: if the first is refused, the rest
        // see the block and send nothing.
        val fetched = if (knownOpen) {
            fetch(url).also { if (it is Fetched.Refused) noteRefused(it.reason) }
        } else {
            probeMutex.withLock {
                if (isBlocked()) return@withContext null
                fetch(url).also {
                    // Recorded before the lock is released, so the next in
                    // line sees the block instead of sending its own request.
                    if (it is Fetched.Refused) noteRefused(it.reason) else knownOpen = it is Fetched.Page
                }
            }
        }
        val html = (fetched as? Fetched.Page)?.html ?: return@withContext null

        val image = ogImageRegex.find(html)?.groupValues?.getOrNull(1)
            ?: mypicRegex.find(html)?.groupValues?.getOrNull(1)
            ?: mypicRegexReversed.find(html)?.groupValues?.getOrNull(1)

        if (image.isNullOrEmpty()) {
            log("$key: no profile image found in HTML (page may be empty or callsign unlisted)")
            return@withContext null
        }

        // QRZ also serves a default placeholder when no photo is set —
        // detect and skip it so we fall through to the initials avatar.
        val isPlaceholder = image.contains("noimage", ignoreCase = true) ||
            image.contains("default_avatar", ignoreCase = true) ||
            image.endsWith("/qrz_com.svgz", ignoreCase = true)
        if (isPlaceholder) {
            log("$key: og:image is a QRZ placeholder, skipping")
            return@withContext null
        }

        log("$key -> $image")
        cache.put(key, image)
        image
    }

    /** Start (or extend) the back-off, and say so once per refusal rather than per callsign. */
    @Synchronized
    private fun noteRefused(reason: String) {
        val alreadyBlocked = isBlocked()
        knownOpen = false
        blockedUntilMs = clock() + BLOCK_BACKOFF_MS
        if (alreadyBlocked) return // a request that was already in flight; one line is enough
        log(
            "QRZ profile page turned the app away: $reason. Not asking again for " +
                "${BLOCK_BACKOFF_MS / 60_000} min; until then photos need the QRZ XML login " +
                "(Settings > Logging & Awards > QRZ Profile Lookup)",
        )
    }

    private fun fetch(url: String): Fetched {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "text/html")
            }
            val code = conn.responseCode
            val cfMitigated = conn.getHeaderField("cf-mitigated")
            if (code == HttpURLConnection.HTTP_OK && cfMitigated.isNullOrBlank()) {
                return Fetched.Page(
                    conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() },
                )
            }
            val errorHead = if (code == HttpURLConnection.HTTP_OK) null else readHead(conn.errorStream)
            val refusal = qrzRefusalReason(code, cfMitigated, errorHead)
            if (refusal != null) {
                Fetched.Refused(refusal)
            } else {
                log("http $code from QRZ for $url")
                Fetched.Failed
            }
        } catch (e: Exception) {
            log("transport error fetching $url: ${e.javaClass.simpleName}: ${e.message ?: "?"}")
            Fetched.Failed
        } finally {
            conn?.disconnect()
        }
    }

    /** The first [ERROR_BODY_HEAD_CHARS] of an error body, or null when there is none. */
    private fun readHead(stream: InputStream?): String? {
        if (stream == null) return null
        return try {
            stream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(ERROR_BODY_HEAD_CHARS)
                var filled = 0
                while (filled < buf.size) {
                    val n = reader.read(buf, filled, buf.size - filled)
                    if (n < 0) break
                    filled += n
                }
                String(buf, 0, filled)
            }
        } catch (_: Exception) {
            null
        }
    }

    @VisibleForTesting
    internal fun resetForTests() {
        cache.clear()
        blockedUntilMs = 0L
        knownOpen = false
        baseUrl = DEFAULT_BASE_URL
        clock = { SystemClock.elapsedRealtime() }
    }

    private fun log(msg: String) {
        Log.d(TAG, msg)
        try {
            val ctx = GeneralVariables.getMainContext() ?: return
            val dir = ctx.getExternalFilesDir(null) ?: return
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            FileWriter(File(dir, "debug.log"), true).use {
                it.append("$ts QrzWeb: $msg\n")
            }
        } catch (_: Exception) {
        }
    }
}

private val CHALLENGE_PAGE_MARKERS = listOf("challenge-platform", "Just a moment")

/**
 * Why an HTTP answer from the QRZ profile page means "automated clients are
 * turned away", or null for an ordinary answer (the page itself, no such
 * callsign, a passing server error).
 *
 * @param code        HTTP status
 * @param cfMitigated the `cf-mitigated` response header; Cloudflare sets it
 *                    (to `challenge`) on a response it replaced with a bot check
 * @param body        the start of the response body of a non-200 answer, if read
 */
internal fun qrzRefusalReason(code: Int, cfMitigated: String?, body: String?): String? = when {
    !cfMitigated.isNullOrBlank() -> "bot check (HTTP $code, cf-mitigated: ${cfMitigated.trim()})"
    code != HttpURLConnection.HTTP_OK && body != null &&
        CHALLENGE_PAGE_MARKERS.any { body.contains(it, ignoreCase = true) } -> "bot check page (HTTP $code)"
    code == HttpURLConnection.HTTP_FORBIDDEN -> "HTTP 403 Forbidden"
    code == 429 -> "HTTP 429 Too Many Requests"
    else -> null
}
