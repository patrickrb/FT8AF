package radio.ks3ckc.ft8af

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.k1af.ft8af.GeneralVariables
import com.k1af.ft8af.R
import com.k1af.ft8af.ft8transmit.TuneController

/**
 * What the operator is told about a tune (issue #982).
 *
 * The tune messages used to go through `ToastMessage.show`, whose debug-message
 * stream only the legacy activities observe, so the Compose launcher showed none
 * of them. Two of them matter for "why did my tune not last the time I set":
 * "Rig antenna tuner started (the rig controls how long it runs)" when the tune
 * method hands the tap to the rig's own tuner, and the reason a carrier ended on
 * its own.
 */

/**
 * The message for a tune that ended with [reason] (a `TuneController.STOP_*`
 * value), or null when there is nothing to say: the operator stopped it, or an
 * FT8 over took the rig.
 *
 * @param maxOnSeconds the tune timeout the carrier ran against
 */
fun tuneStopMessage(reason: String?, maxOnSeconds: Int): String? = when (reason) {
    TuneController.STOP_TIMEOUT ->
        GeneralVariables.getStringFromResource(R.string.tune_stopped_timeout).format(maxOnSeconds)
    TuneController.STOP_NO_CARRIER ->
        GeneralVariables.getStringFromResource(R.string.tune_stopped_no_carrier)
            .format(TuneController.SETUP_TIMEOUT_MS / 1000)
    TuneController.STOP_ERROR ->
        GeneralVariables.getStringFromResource(R.string.tune_stopped_error)
    else -> null
}

/**
 * Shows [text] as a real Android toast, from any thread (the tune worker has no
 * Looper). Returns whether a toast was posted: nothing is shown for a null or
 * blank text, or before the app context exists.
 */
fun showTuneToast(text: String?): Boolean {
    if (text.isNullOrBlank()) return false
    val ctx = GeneralVariables.getMainContext()?.applicationContext ?: return false
    Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() }
    return true
}
