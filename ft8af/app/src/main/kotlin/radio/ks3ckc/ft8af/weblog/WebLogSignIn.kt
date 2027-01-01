package radio.ks3ckc.ft8af.weblog

import android.content.Context
import com.k1af.ft8af.GeneralVariables
import com.k1af.ft8af.R
import com.k1af.ft8af.html.HtmlContext
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response

/**
 * Stands in front of every page of the web log. A browser gets nothing but the sign-in
 * form until the code shown in the app was typed in it.
 */
class WebLogSignIn(private val access: WebLogAccess) {
    private val context: Context get() = GeneralVariables.getMainContext()

    private fun s(id: Int) = HtmlContext.htmlEscape(context.getString(id))

    /** The answer for a browser that is not signed in, or null when it may have the page. */
    fun gate(session: NanoHTTPD.IHTTPSession): Response? {
        if (access.isSignedIn(session.cookies.read(WebLogAccess.COOKIE))) return null
        var message = R.string.web_log_enter_code
        if (session.method == NanoHTTPD.Method.POST && session.uri == "/signin") {
            access.signIn(postedCode(session))?.let(::signedIn)?.let { return it }
            message = R.string.web_log_wrong_code
        }
        return form(message)
    }

    private fun signedIn(token: String): Response =
        NanoHTTPD.newFixedLengthResponse(SeeOther, NanoHTTPD.MIME_PLAINTEXT, "").apply {
            addHeader("Location", "/")
            // Strict: some pages delete with a plain link, so a link or picture on another
            // website must not be sent with the cookie.
            addHeader("Set-Cookie", "${WebLogAccess.COOKIE}=$token; Path=/; HttpOnly; SameSite=Strict")
        }

    private fun form(message: Int): Response {
        val locked = access.locked
        val text = s(if (locked) R.string.web_log_locked else message)
        val form =
            if (locked) {
                ""
            } else {
                "<form method=\"post\" action=\"/signin\"><input name=\"code\" inputmode=\"numeric\" " +
                    "autocomplete=\"off\" autofocus><button>${s(R.string.web_log_open)}</button></form>"
            }
        val html =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><title>FT8AF</title></head>" +
                "<body><h1>FT8AF</h1><p>$text</p>$form</body></html>"
        return NanoHTTPD.newFixedLengthResponse(Response.Status.UNAUTHORIZED, "text/html; charset=utf-8", html)
            .apply {
                addHeader("Cache-Control", "no-store")
                // What was posted may be unread, and would be taken for the next request.
                addHeader("Connection", "close")
            }
    }

    private fun postedCode(session: NanoHTTPD.IHTTPSession): String? {
        // Nobody needs more than a few bytes to send a code.
        val length = session.headers["content-length"]?.toIntOrNull() ?: return null
        if (length > MAX_FORM_BYTES) return null
        return runCatching {
            session.parseBody(HashMap())
            session.parms["code"]
        }.getOrNull()
    }

    /** 303 makes the browser load the next page with GET, so reloading it repeats nothing. */
    private object SeeOther : Response.IStatus {
        override fun getDescription() = "303 See Other"

        override fun getRequestStatus() = 303
    }

    private companion object {
        const val MAX_FORM_BYTES = 1000
    }
}
