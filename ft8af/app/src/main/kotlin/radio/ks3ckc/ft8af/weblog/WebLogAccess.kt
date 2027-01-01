package radio.ks3ckc.ft8af.weblog

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Who may use the web log: a browser in which the code shown in the app was typed.
 * Everyone on the same network can reach the server, and it can delete contacts.
 */
class WebLogAccess(random: java.util.Random = SecureRandom()) {
    val code: String = "%06d".format(java.util.Locale.ROOT, random.nextInt(1_000_000))
    private val token = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    private var wrong = 0

    /** Too many wrong codes. Turning the web log off and on makes a new code. */
    @get:Synchronized
    val locked: Boolean get() = wrong >= MAX_WRONG

    /** What the browser must send from now on, or null when the code is not right. */
    @Synchronized
    fun signIn(entered: String?): String? {
        if (locked) return null
        if (same(entered.orEmpty().filterNot { it.isWhitespace() }, code)) return token
        wrong++
        return null
    }

    fun isSignedIn(cookie: String?): Boolean = same(cookie.orEmpty(), token)

    private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    companion object {
        const val COOKIE = "ft8af_log"
        const val MAX_WRONG = 10
    }
}
