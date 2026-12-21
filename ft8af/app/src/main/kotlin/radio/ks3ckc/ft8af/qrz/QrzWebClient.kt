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
 * welcome on that page. Instead it notices the refusal ([qrzRefusal]) and
 * leaves the page alone for a while ([QrzRefusal.backoffMs]), so a list of
 * avatars costs one refused request, not one per row on every recomposition.
 * While refused, photos come only from the QRZ XML API ([QrzXmlClient], needs
 * the operator's QRZ login and an XML subscription); see
 * [resolveQrzProfileImage].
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

    @VisibleForTesting
    @JvmField
    internal var baseUrl: String = DEFAULT_BASE_URL

    /** Monotonic ms; injected so tests can step past the back-off. */
    @VisibleForTesting
    @JvmField
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

    private val cache = LruCache<String, String>(CACHE_MAX)

    // 0 = never refused. Compared against [clock], which only moves forward.
    // Written only under this object's monitor (noteRefused).
    @Volatile private var blockedUntilMs = 0L

    // Whether the page has answered (anything but a refusal) since the last
    // refusal. Until it has, one request goes ahead and the rest wait for its
    // verdict (see fetchGated). Written only under this object's monitor.
    @Volatile private var knownOpen = false
    private val probeMutex = Mutex()

    // Probes that ended with no HTTP answer at all. Bumped under probeMutex.
    @Volatile private var inconclusiveProbes = 0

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
        class Refused(val refusal: QrzRefusal) : Fetched()

        /** An HTTP answer that is neither the page nor a refusal (404, 5xx). */
        object NoPage : Fetched()

        /** No HTTP answer at all: no network, a timeout. */
        object Failed : Fetched()
    }

    fun clearCache() {
        cache.clear()
    }

    /** Whether QRZ turned the app away recently and the page is being left alone. */
    fun isBlocked(): Boolean = clock() < blockedUntilMs

    /** A photo URL already found for [callsign] on the profile page, without any request. */
    fun cachedProfileImage(callsign: String): String? {
        val key = callsign.trim().uppercase()
        return if (key.isEmpty()) null else cache.get(key)
    }

    /** Returns the profile image URL for [callsign], or null on any failure. */
    suspend fun fetchProfileImage(callsign: String): String? = withContext(Dispatchers.IO) {
        val key = callsign.trim().uppercase()
        if (key.isEmpty()) return@withContext null

        cache.get(key)?.let { return@withContext it }

        // QRZ said no. Asking again gets the same answer and adds one more
        // refused request from the operator's address.
        if (isBlocked()) return@withContext null

        val url = baseUrl + URLEncoder.encode(key, StandardCharsets.UTF_8.name())
        val html = (fetchGated(url) as? Fetched.Page)?.html ?: return@withContext null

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

    /**
     * [fetch], with one request sent ahead of the rest while it is unknown
     * whether QRZ answers. A screen full of avatars asks for them all at once:
     * if QRZ is refusing, that must cost one refused request, not one per row.
     *
     * So until the page is known to answer, the first caller probes and the
     * others wait for its verdict. Refused: they send nothing. Answered: they
     * all go ahead together. No verdict (no network): they also go ahead
     * together, since queuing a dozen timeouts one behind the other would be
     * far slower than the failure it guards against.
     */
    private suspend fun fetchGated(url: String): Fetched {
        if (knownOpen) return fetchAndNote(url)
        val inconclusiveBefore = inconclusiveProbes
        val probed = probeMutex.withLock {
            when {
                isBlocked() -> Fetched.Failed
                knownOpen || inconclusiveProbes != inconclusiveBefore -> null
                else -> fetchAndNote(url).also { if (it is Fetched.Failed) inconclusiveProbes++ }
            }
        }
        return probed ?: fetchAndNote(url)
    }

    /** [fetch], recording what the answer says about whether QRZ is taking requests. */
    private fun fetchAndNote(url: String): Fetched = fetch(url).also {
        when (it) {
            is Fetched.Refused -> noteRefused(it.refusal)
            is Fetched.Page, Fetched.NoPage -> noteAnswered()
            Fetched.Failed -> Unit
        }
    }

    /** Start (or extend) the back-off, and say so once per refusal rather than per callsign. */
    @Synchronized
    private fun noteRefused(refusal: QrzRefusal) {
        val alreadyBlocked = isBlocked()
        knownOpen = false
        // Never shortened: a brief 429 must not cut a bot check's back-off.
        blockedUntilMs = maxOf(blockedUntilMs, clock() + refusal.backoffMs)
        if (alreadyBlocked) return // a request that was already in flight; one line is enough
        log(
            "QRZ profile page turned the app away: ${refusal.reason}. Not asking again for " +
                "${refusal.backoffMs / 60_000} min; until then photos need the QRZ XML login " +
                "(Settings > Logging & Awards > QRZ Profile Lookup)",
        )
    }

    /**
     * QRZ answered a request. Under the same lock as [noteRefused], and never
     * while blocked: an answer that was in flight when another request was
     * refused must not reopen parallel requests for when the back-off ends.
     */
    @Synchronized
    private fun noteAnswered() {
        if (!isBlocked()) knownOpen = true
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
            val refusal = qrzRefusal(code, cfMitigated, errorHead, conn.getHeaderField("Retry-After"))
            if (refusal != null) {
                Fetched.Refused(refusal)
            } else {
                log("http $code from QRZ for $url")
                Fetched.NoPage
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
    @Synchronized
    internal fun resetForTests() {
        cache.clear()
        blockedUntilMs = 0L
        knownOpen = false
        inconclusiveProbes = 0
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

/** Why QRZ turned a request away, and how long to leave the profile page alone for. */
internal data class QrzRefusal(val reason: String, val backoffMs: Long)

/** Back-off after a confirmed bot check: it is site-wide and does not clear in minutes. */
internal const val QRZ_BOT_CHECK_BACKOFF_MS = 60 * 60 * 1000L

/** Back-off after a bare 403, or a 429 that names no retry time: may well be brief. */
internal const val QRZ_REFUSED_BACKOFF_MS = 5 * 60 * 1000L

/** Bounds on a server-supplied `Retry-After`. */
internal const val QRZ_MIN_BACKOFF_MS = 60 * 1000L
internal const val QRZ_MAX_BACKOFF_MS = QRZ_BOT_CHECK_BACKOFF_MS

// Only what a Cloudflare challenge page has and an ordinary page behind
// Cloudflare does not. Not "/cdn-cgi/challenge-platform/": Cloudflare's
// JavaScript detection injects a script from that path into normal HTML, error
// pages included, so it would turn a plain 404 into an hour's block.
private val CHALLENGE_PAGE_MARKERS = listOf("<title>Just a moment", "_cf_chl_opt", "chl_page")

/**
 * Why an HTTP answer from the QRZ profile page means "automated clients are
 * turned away", or null for an ordinary answer (the page itself, no such
 * callsign, a passing server error).
 *
 * @param code        HTTP status
 * @param cfMitigated the `cf-mitigated` response header; Cloudflare sets it
 *                    (to `challenge`) on a response it replaced with a bot check
 * @param body        the start of the response body of a non-200 answer, if read
 * @param retryAfter  the `Retry-After` response header, honoured for a 429
 */
internal fun qrzRefusal(code: Int, cfMitigated: String?, body: String?, retryAfter: String? = null): QrzRefusal? =
    when {
        !cfMitigated.isNullOrBlank() ->
            QrzRefusal("bot check (HTTP $code, cf-mitigated: ${cfMitigated.trim()})", QRZ_BOT_CHECK_BACKOFF_MS)
        code != HttpURLConnection.HTTP_OK && body != null &&
            CHALLENGE_PAGE_MARKERS.any { body.contains(it, ignoreCase = true) } ->
            QrzRefusal("bot check page (HTTP $code)", QRZ_BOT_CHECK_BACKOFF_MS)
        code == HttpURLConnection.HTTP_FORBIDDEN -> QrzRefusal("HTTP 403 Forbidden", QRZ_REFUSED_BACKOFF_MS)
        code == 429 ->
            QrzRefusal("HTTP 429 Too Many Requests", retryAfterMs(retryAfter) ?: QRZ_REFUSED_BACKOFF_MS)
        else -> null
    }

/**
 * A `Retry-After` header given in seconds, as a back-off in ms within
 * [QRZ_MIN_BACKOFF_MS]..[QRZ_MAX_BACKOFF_MS]. Null for a missing header or the
 * HTTP-date form, which the caller answers with its default.
 */
internal fun retryAfterMs(header: String?): Long? {
    val seconds = header?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
    return (seconds.coerceAtMost(QRZ_MAX_BACKOFF_MS / 1000) * 1000).coerceAtLeast(QRZ_MIN_BACKOFF_MS)
}
