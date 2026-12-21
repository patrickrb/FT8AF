package radio.ks3ckc.ft8af

import com.google.common.truth.Truth.assertThat
import com.k1af.ft8af.handoff.RigHandoffProtocol
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the manifest's `<queries>` against drifting from the rig-handoff family list.
 *
 * Android 11+ hides other packages from an app and silently drops a broadcast addressed
 * to one it cannot see. So a sibling on [RigHandoffProtocol.FAMILY_PACKAGES] but missing
 * from `<queries>` would never hear FT8AF's takeover, nor FT8AF's answer to its own: the
 * handoff would fail with nothing in the log to say why.
 */
class ManifestRigHandoffQueriesTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"

    /** The packages named under the manifest's top-level `<queries>`. */
    private fun queriedPackages(): List<String> {
        // Unit tests run with the module directory (ft8af/app) as the working directory.
        val manifest = File("src/main/AndroidManifest.xml")
        check(manifest.isFile) { "manifest not found at ${manifest.absolutePath}" }
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val root = factory.newDocumentBuilder().parse(manifest).documentElement
        val packages = mutableListOf<String>()
        val queries = root.getElementsByTagName("queries")
        for (q in 0 until queries.length) {
            val entries = (queries.item(q) as Element).getElementsByTagName("package")
            for (p in 0 until entries.length) {
                packages += (entries.item(p) as Element).getAttributeNS(androidNs, "name")
            }
        }
        return packages
    }

    @Test
    fun queries_declareEverySiblingTheHandoffAddresses() {
        val siblings = RigHandoffProtocol.siblingsOf("radio.ks3ckc.ft8af")

        // Sanity: the list is the family minus FT8AF itself, CWAF among them.
        assertThat(siblings).contains("radio.ks3ckc.cwaf")
        assertThat(siblings).doesNotContain("radio.ks3ckc.ft8af")
        assertThat(queriedPackages()).containsAtLeastElementsIn(siblings)
    }
}
