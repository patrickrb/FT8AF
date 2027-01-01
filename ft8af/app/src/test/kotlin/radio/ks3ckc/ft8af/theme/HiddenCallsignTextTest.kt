package radio.ks3ckc.ft8af.theme

import android.graphics.Paint
import android.graphics.text.TextRunShaper
import com.google.common.truth.Truth.assertThat
import com.k1af.ft8af.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** `<...>` is drawn as five characters, not with the font's misplaced "..." ligature. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class HiddenCallsignTextTest {
    private fun glyphs(features: String): Int {
        val paint = Paint().apply {
            typeface = RuntimeEnvironment.getApplication().resources.getFont(R.font.geist_mono_bold)
            fontFeatureSettings = features
            textSize = 40f
        }
        val text = "<...>"
        return TextRunShaper.shapeTextRun(text, 0, text.length, 0, text.length, 0f, 0f, false, paint).glyphCount()
    }

    @Test
    fun theHiddenCallsign_isNotScrambled() {
        assertThat(glyphs("zero")).isLessThan(5) // what the font does when left alone
        assertThat(glyphs(SLASHED_ZERO_FEATURE)).isEqualTo(5)
    }
}
