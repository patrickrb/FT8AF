package radio.ks3ckc.ft8af

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.k1af.ft8af.GeneralVariables
import com.k1af.ft8af.R
import com.k1af.ft8af.ft8transmit.TuneController
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast

/**
 * What the operator sees about a tune (issue #982): [tuneStopMessage] and
 * [showTuneToast]. The toast must be a real Android toast, because the old
 * `ToastMessage.show` stream is invisible in the Compose launcher.
 */
@RunWith(RobolectricTestRunner::class)
class TuneFeedbackTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var savedContext: Context? = null

    @Before
    fun setUp() {
        savedContext = GeneralVariables.getMainContext()
        GeneralVariables.getInstance().setMainContext(app)
    }

    @After
    fun tearDown() {
        GeneralVariables.getInstance().setMainContext(savedContext)
    }

    @Test
    fun `a timeout names the configured tune time`() {
        assertThat(tuneStopMessage(TuneController.STOP_TIMEOUT, 5))
            .isEqualTo(app.getString(R.string.tune_stopped_timeout, 5))
        assertThat(tuneStopMessage(TuneController.STOP_TIMEOUT, 5)).contains("5 s")
    }

    @Test
    fun `no carrier is not reported as a timeout`() {
        val setupSeconds = (TuneController.SETUP_TIMEOUT_MS / 1000).toInt()
        val message = tuneStopMessage(TuneController.STOP_NO_CARRIER, 30)

        assertThat(message).isEqualTo(app.getString(R.string.tune_stopped_no_carrier, setupSeconds))
        // The setup bound, not the 30 s the operator set for the carrier.
        assertThat(message).contains("$setupSeconds s")
        assertThat(message).doesNotContain("30")
    }

    @Test
    fun `an audio error has its own message`() {
        assertThat(tuneStopMessage(TuneController.STOP_ERROR, 5))
            .isEqualTo(app.getString(R.string.tune_stopped_error))
    }

    @Test
    fun `the operator's stop and an FT8 over say nothing`() {
        assertThat(tuneStopMessage(TuneController.STOP_USER, 5)).isNull()
        assertThat(tuneStopMessage(TuneController.STOP_TX, 5)).isNull()
        assertThat(tuneStopMessage(null, 5)).isNull()
    }

    @Test
    fun `a message is shown as a real toast`() {
        val text = app.getString(R.string.tune_atu_started)

        assertThat(showTuneToast(text)).isTrue()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(ShadowToast.getTextOfLatestToast()).isEqualTo(text)
    }

    @Test
    fun `a timeout reaches the screen`() {
        assertThat(showTuneToast(tuneStopMessage(TuneController.STOP_TIMEOUT, 10))).isTrue()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(ShadowToast.getTextOfLatestToast())
            .isEqualTo(app.getString(R.string.tune_stopped_timeout, 10))
    }

    @Test
    fun `nothing to say shows no toast`() {
        assertThat(showTuneToast(tuneStopMessage(TuneController.STOP_USER, 5))).isFalse()
        assertThat(showTuneToast(null)).isFalse()
        assertThat(showTuneToast("  ")).isFalse()
        shadowOf(Looper.getMainLooper()).idle()

        assertThat(ShadowToast.shownToastCount()).isEqualTo(0)
    }

    @Test
    fun `no toast before the app context exists`() {
        GeneralVariables.getInstance().setMainContext(null)

        assertThat(showTuneToast("Tune stopped after 5 s")).isFalse()
        // getStringFromResource is "" with no context, so there is no message either.
        assertThat(showTuneToast(tuneStopMessage(TuneController.STOP_TIMEOUT, 5))).isFalse()
    }
}
