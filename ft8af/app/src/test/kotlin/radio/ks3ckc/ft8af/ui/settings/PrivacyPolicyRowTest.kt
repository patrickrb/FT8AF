package radio.ks3ckc.ft8af.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Google Play requires a privacy policy link inside the app, so it must stay and must work. */
@RunWith(RobolectricTestRunner::class)
class PrivacyPolicyRowTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun tapWith(open: (String) -> Unit) {
        val handler = object : UriHandler {
            override fun openUri(uri: String) = open(uri)
        }
        composeRule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) { PrivacyPolicyRow() }
        }
        composeRule.onNodeWithText("Privacy policy").performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun tap_opensThisAppsPolicy() {
        val opened = mutableListOf<String>()
        tapWith { opened += it }
        assertThat(opened).containsExactly("https://k1afsoftware.com/ft8af/privacy.html")
    }

    @Test
    fun tap_withNoBrowserInstalled_doesNotCrash() {
        tapWith { throw IllegalArgumentException("no browser") }
    }
}
