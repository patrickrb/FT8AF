package radio.ks3ckc.ft8af.pota

import com.google.common.truth.Truth.assertThat
import com.k1af.ft8af.Ft8Message
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The [Ft8Message] overloads: the display filter wants CQs only, Hunt has already gated. */
@RunWith(RobolectricTestRunner::class)
class PotaTargetTest {

    private fun message(to: String, extra: String, mod: String? = null) =
        Ft8Message(1, 0, to, "W9XYZ", extra).apply { modifier = mod }

    @Test
    fun `POTA CQ is both a POTA CQ and a POTA target`() {
        val cq = message("CQ", "EN37", "POTA")
        assertThat(PotaCqClassifier.isPotaCq(cq)).isTrue()
        assertThat(PotaCqClassifier.isPotaTarget(cq)).isTrue()
    }

    @Test
    fun `sign-off is never a POTA CQ and needs a spot to be a target`() {
        val signOff = message("N2JFD", "RR73")
        assertThat(PotaCqClassifier.isPotaCq(signOff)).isFalse()
        assertThat(PotaCqClassifier.isPotaTarget(signOff)).isFalse()
        // The modifier stands in for the spot: the CQ gate must not veto a target.
        val activator = message("N2JFD", "RR73", "POTA")
        assertThat(PotaCqClassifier.isPotaCq(activator)).isFalse()
        assertThat(PotaCqClassifier.isPotaTarget(activator)).isTrue()
    }
}
