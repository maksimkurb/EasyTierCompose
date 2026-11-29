package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.core.MAGIC_DNS_ROUTE
import cc.ptoe.easytier.compose.core.TomlConfigBuilder
import cc.ptoe.easytier.compose.core.TomlImportResult
import cc.ptoe.easytier.compose.core.TomlProfileImporter
import cc.ptoe.easytier.compose.core.WebConfigReplay
import cc.ptoe.easytier.compose.core.ipv4NetworkCidr
import cc.ptoe.easytier.compose.core.manualRoutesOrNull
import cc.ptoe.easytier.compose.core.replayWebConfig
import cc.ptoe.easytier.compose.core.selectVpnRoutes
import cc.ptoe.easytier.compose.core.webAppliedConfig
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.ProfileKind
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.transport.vpn.VpnSessionLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnRoutesTest {

    private val peers = listOf("192.168.0.0/16", "10.0.0.1/32")

    // --- selectVpnRoutes --------------------------------------------------

    @Test
    fun `manual routes off routes every peer proxy cidr plus the own subnet`() {
        assertEquals(
            listOf("10.0.0.1/32", "10.144.144.0/24", "192.168.0.0/16"),
            selectVpnRoutes("10.144.144.7/24", peers, manualRoutes = null, magicDns = false),
        )
    }

    @Test
    fun `manual routes replace peer proxy cidrs`() {
        assertEquals(
            listOf("10.144.144.0/24", "172.16.0.0/12"),
            selectVpnRoutes("10.144.144.7/24", peers, manualRoutes = listOf("172.16.0.0/12"), magicDns = false),
        )
    }

    @Test
    fun `empty manual routes install only the own subnet`() {
        assertEquals(
            listOf("10.144.144.0/24"),
            selectVpnRoutes("10.144.144.7/24", peers, manualRoutes = emptyList(), magicDns = false),
        )
    }

    @Test
    fun `magic dns adds the resolver host route in both modes`() {
        assertEquals(
            listOf("10.144.144.0/24", MAGIC_DNS_ROUTE),
            selectVpnRoutes("10.144.144.7/24", peers, manualRoutes = emptyList(), magicDns = true),
        )
        assertTrue(MAGIC_DNS_ROUTE in selectVpnRoutes("10.144.144.7/24", peers, null, magicDns = true))
        assertEquals("100.100.100.101/32", MAGIC_DNS_ROUTE)
    }

    @Test
    fun `routes are normalized, deduplicated and invalid entries dropped`() {
        assertEquals(
            listOf("10.144.144.0/24", "10.20.0.0/16", "192.168.1.5/32"),
            selectVpnRoutes(
                "10.144.144.7/24",
                emptyList(),
                manualRoutes = listOf(" 10.20.3.4/16 ", "10.20.0.0/16", "192.168.1.5", "fd00::/8", "garbage", "10.144.144.0/24"),
                magicDns = false,
            ),
        )
    }

    @Test
    fun `missing virtual ip yields no subnet route`() {
        assertEquals(listOf("192.168.0.0/16"), selectVpnRoutes(null, listOf("192.168.0.0/16"), null, false))
    }

    @Test
    fun `network cidr masks host bits`() {
        assertEquals("10.126.126.0/24", ipv4NetworkCidr("10.126.126.1/24"))
        assertEquals("0.0.0.0/0", ipv4NetworkCidr("8.8.8.8/0"))
        assertEquals("8.8.8.8/32", ipv4NetworkCidr("8.8.8.8/32"))
        assertNull(ipv4NetworkCidr("256.1.1.1/24"))
        assertNull(ipv4NetworkCidr("1.1.1.1/33"))
        assertNull(ipv4NetworkCidr("1.1.1.1"))
    }

    // --- absent vs empty manual routes ------------------------------------

    private fun profile(manualRoutes: List<String> = emptyList(), enableManualRoutes: Boolean = false) = EasyTierProfile(
        id = "p",
        name = "p",
        networkName = "n",
        networkSecret = "s",
        virtualIpv4 = "10.144.144.7/24",
        dhcp = false,
        manualRoutes = manualRoutes,
        enableManualRoutes = enableManualRoutes,
        enableMagicDns = false,
        tunMode = TunMode.VPN_SERVICE,
    )

    @Test
    fun `local profile manual routes are on only when listed or explicitly enabled`() {
        assertNull(profile().manualRoutesOrNull)
        assertEquals(listOf("172.16.0.0/12"), profile(listOf("172.16.0.0/12")).manualRoutesOrNull)
        assertEquals(emptyList<String>(), profile(enableManualRoutes = true).manualRoutesOrNull)
    }

    @Test
    fun `builder omits routes when off and keeps an explicit empty list`() {
        assertFalse(TomlConfigBuilder.build(profile()).contains("routes ="))
        assertTrue(TomlConfigBuilder.build(profile(enableManualRoutes = true)).contains("routes = []\n"))
        assertTrue(TomlConfigBuilder.build(profile(listOf("172.16.0.0/12"))).contains("routes = [\"172.16.0.0/12\"]"))
    }

    private fun imported(toml: String): EasyTierProfile =
        (TomlProfileImporter.import(toml) as TomlImportResult.Success).profile

    private fun delivered(routesLine: String) = """
        instance_name = "lab"
        dhcp = false
        ipv4 = "10.144.144.7/24"
        $routesLine

        [network_identity]
        network_name = "lab"
        network_secret = "s3cret"
    """.trimIndent()

    @Test
    fun `importer distinguishes absent routes from an empty list`() {
        assertNull(imported(delivered("")).manualRoutesOrNull)
        assertEquals(emptyList<String>(), imported(delivered("routes = []")).manualRoutesOrNull)
        assertEquals(listOf("172.16.0.0/12"), imported(delivered("routes = [\"172.16.0.0/12\"]")).manualRoutesOrNull)
    }

    @Test
    fun `empty manual routes survive a build and re-import round trip`() {
        val once = imported(delivered("routes = []"))
        val again = imported(TomlConfigBuilder.build(once))
        assertEquals(emptyList<String>(), again.manualRoutesOrNull)
    }

    @Test
    fun `live delivered config exposes its manual routes`() {
        assertNull(webAppliedConfig(delivered(""))!!.manualRoutes)
        assertEquals(emptyList<String>(), webAppliedConfig(delivered("routes = []"))!!.manualRoutes)
    }

    @Test
    fun `cached replay keeps install-nothing routes`() {
        val web = EasyTierProfile(
            id = "profile-1",
            name = "Office",
            networkName = "",
            networkSecret = "",
            virtualIpv4 = null,
            dhcp = false,
            enableMagicDns = false,
            tunMode = TunMode.VPN_SERVICE,
            kind = ProfileKind.WEB_MANAGED,
            configServerUrl = "udp://example.com:22020/team",
            cachedToml = delivered("routes = []"),
            cachedAt = 1L,
        )
        val replay = replayWebConfig(web, GlobalSettings()) as WebConfigReplay.Success
        assertEquals(emptyList<String>(), replay.profile.manualRoutesOrNull)
        assertTrue(replay.toml.contains("routes = []\n"))
        assertEquals(
            listOf("10.144.144.0/24"),
            selectVpnRoutes("10.144.144.7/24", peers, replay.profile.manualRoutesOrNull, magicDns = false),
        )
    }

    // --- VpnSessionLedger ---------------------------------------------------

    @Test
    fun `stop covers every issued session but not later ones`() {
        val ledger = VpnSessionLedger()
        val first = ledger.newSession()
        ledger.markStopped(ledger.lastIssued())
        assertTrue(ledger.isStopped(first))
        // A pending START of the stopped session must not open a tunnel.
        assertTrue(ledger.shouldClose(first, ledger.lastIssued()))
        // stop followed immediately by a new start: the old stop leaves it alone.
        val second = ledger.newSession()
        assertFalse(ledger.isStopped(second))
        assertFalse(ledger.shouldClose(second, first))
    }

    @Test
    fun `stop without any session and stale marks are harmless`() {
        val ledger = VpnSessionLedger()
        ledger.markStopped(ledger.lastIssued())
        assertFalse(ledger.shouldClose(null, Long.MAX_VALUE))
        val s1 = ledger.newSession()
        val s2 = ledger.newSession()
        ledger.markStopped(s2)
        ledger.markStopped(s1) // never moves backwards
        assertTrue(ledger.isStopped(s2))
    }
}
