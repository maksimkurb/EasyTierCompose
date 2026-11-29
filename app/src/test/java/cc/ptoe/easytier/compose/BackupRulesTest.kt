package cc.ptoe.easytier.compose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The profiles DataStore holds the config-server token, network secrets, the
 * cached configuration and the machine id; the global settings DataStore can hold
 * secrets as overrides (network secret, secure-mode private key, peers, WireGuard
 * portal). Both must stay out of every backup path.
 */
class BackupRulesTest {

    private val mainDir: File = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }

    /** Where `preferencesDataStore(name = "easytier_profiles")` stores its data, relative to `filesDir`. */
    private val profilesStore = "datastore/easytier_profiles.preferences_pb"

    /** Where `preferencesDataStore(name = "easytier_global_settings")` stores its data. */
    private val settingsStore = "datastore/easytier_global_settings.preferences_pb"
    private val expected = setOf(
        "file" to profilesStore,
        "file" to "$profilesStore.tmp",
        "file" to settingsStore,
        "file" to "$settingsStore.tmp",
    )

    private fun root(name: String): Element = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File(mainDir, "res/xml/$name")).documentElement

    private fun Element.children(tag: String): List<Element> = getElementsByTagName(tag).let { nodes ->
        (0 until nodes.length).map { nodes.item(it) as Element }
    }

    /** Excluded entries; there must be no include, which would stop everything else being backed up. */
    private fun Element.exclusions(): Set<Pair<String, String>> {
        assertEquals(emptyList<Element>(), children("include"))
        return children("exclude").map { it.getAttribute("domain") to it.getAttribute("path") }.toSet()
    }

    @Test
    fun `legacy backup rules exclude only the two stores`() {
        assertEquals(expected, root("backup_rules.xml").exclusions())
    }

    @Test
    fun `cloud backup and device transfer exclude only the two stores`() {
        val rules = root("data_extraction_rules.xml")
        listOf("cloud-backup", "device-transfer").forEach { section ->
            assertEquals(section, expected, rules.children(section).single().exclusions())
        }
    }

    @Test
    fun `the excluded files match the repository's DataStore names`() {
        val repository = File(mainDir, "java/cc/ptoe/easytier/compose/data/ProfileRepository.kt").readText()
        fun storeOf(property: String) = Regex("""$property by preferencesDataStore\(name = "([^"]+)"\)""")
            .find(repository)?.groupValues?.get(1)?.let { "datastore/$it.preferences_pb" }
        assertEquals(profilesStore, storeOf("easyTierProfilesDataStore"))
        assertEquals(settingsStore, storeOf("easyTierGlobalSettingsDataStore"))
    }

    @Test
    fun `global settings can carry network secrets`() {
        // If these override fields ever disappear the exclusion can be revisited.
        val models = File(mainDir, "java/cc/ptoe/easytier/compose/data/EasyTierModels.kt").readText()
        val settings = models.substringAfter("data class GlobalSettings(").substringBefore("\n)")
        listOf("networkSecret", "secureMode", "vpnPortal", "peers").forEach { field ->
            assertTrue(field, Regex("""val $field:""").containsMatchIn(settings))
        }
    }
}
