package cc.ptoe.easytier.compose

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The profiles DataStore holds the config-server token, network secrets, the
 * cached configuration and the machine id: it must stay out of every backup path.
 */
class BackupRulesTest {

    private val mainDir: File = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }

    /** Where `preferencesDataStore(name = "easytier_profiles")` stores its data, relative to `filesDir`. */
    private val profilesStore = "datastore/easytier_profiles.preferences_pb"
    private val expected = setOf("file" to profilesStore, "file" to "$profilesStore.tmp")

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
    fun `legacy backup rules exclude only the profiles store`() {
        assertEquals(expected, root("backup_rules.xml").exclusions())
    }

    @Test
    fun `cloud backup and device transfer exclude only the profiles store`() {
        val rules = root("data_extraction_rules.xml")
        listOf("cloud-backup", "device-transfer").forEach { section ->
            assertEquals(section, expected, rules.children(section).single().exclusions())
        }
    }

    @Test
    fun `the excluded file matches the repository's DataStore name`() {
        val repository = File(mainDir, "java/cc/ptoe/easytier/compose/data/ProfileRepository.kt").readText()
        val name = Regex("""easyTierProfilesDataStore by preferencesDataStore\(name = "([^"]+)"\)""")
            .find(repository)?.groupValues?.get(1)
        assertEquals(profilesStore, "datastore/$name.preferences_pb")
    }
}
