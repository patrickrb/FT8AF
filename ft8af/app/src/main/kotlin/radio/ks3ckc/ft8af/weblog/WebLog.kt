package radio.ks3ckc.ft8af.weblog

import android.util.Log
import com.k1af.ft8af.GeneralVariables
import com.k1af.ft8af.MainViewModel
import com.k1af.ft8af.html.LogHttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** The log as a web page for a computer on the same network. It runs only while it is switched on. */
class WebLog(private val viewModel: MainViewModel) {
    sealed interface State {
        data object Off : State
        data object Failed : State
        data class On(val code: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state
    private var server: LogHttpServer? = null

    /** Starts or stops the server to match the setting. */
    @Synchronized
    fun apply() {
        if (!GeneralVariables.enableWebLog) {
            stop()
        } else if (server == null) {
            val access = WebLogAccess()
            val starting = LogHttpServer(viewModel, LogHttpServer.DEFAULT_PORT, WebLogSignIn(access))
            _state.value = try {
                starting.start()
                server = starting
                State.On(access.code)
            } catch (e: IOException) {
                Log.e("WebLog", "could not start", e)
                State.Failed
            }
        }
    }

    /** For when the app goes away; the setting stays as it is. */
    @Synchronized
    fun stop() {
        server?.stop()
        server = null
        _state.value = State.Off
    }

    companion object {
        /** Where a browser finds the phone, or null when it is on no network. Also right for its own hotspot. */
        fun address(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { net -> net.inetAddresses.toList().map { net.name to it } }
        }.getOrDefault(emptyList()).let(::pickAddress)?.let { "http://$it:${LogHttpServer.DEFAULT_PORT}" }

        /** The address on the local network: Wi-Fi or a cable before anything else, never mobile data. */
        internal fun pickAddress(found: List<Pair<String, InetAddress>>): String? = found
            .filter { (name, ip) ->
                ip is Inet4Address && !ip.isLoopbackAddress && !ip.isLinkLocalAddress &&
                    // Campus and 44.x amateur radio networks hand out public addresses.
                    (LOCAL.containsMatchIn(name) || (ip.isSiteLocalAddress && !MOBILE.containsMatchIn(name)))
            }
            .minByOrNull { (name, _) -> if (LOCAL.containsMatchIn(name)) 0 else 1 }
            ?.second?.hostAddress

        private val MOBILE = Regex("^(rmnet|ccmni|pdp|v4-|tun|dummy)")
        private val LOCAL = Regex("^(wlan|swlan|ap|eth|softap)")
    }
}
