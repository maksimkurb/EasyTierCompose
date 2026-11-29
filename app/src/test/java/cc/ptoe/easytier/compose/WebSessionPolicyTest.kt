package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.core.ConfigServerHealth
import cc.ptoe.easytier.compose.core.WebInstanceRole
import cc.ptoe.easytier.compose.core.WebInstanceTracker
import cc.ptoe.easytier.compose.core.WebSessionTiming
import cc.ptoe.easytier.compose.core.WebSyncWait
import cc.ptoe.easytier.compose.core.WebWaitDecision
import cc.ptoe.easytier.compose.core.classifyConfigServerHealth
import cc.ptoe.easytier.compose.core.parseConfigServerClientStatus
import cc.ptoe.easytier.compose.core.preserveNewerWebCache
import cc.ptoe.easytier.compose.core.redactConfigServerToken
import cc.ptoe.easytier.compose.core.webServerProblemMessage
import cc.ptoe.easytier.compose.core.webSyncWaitDecision
import cc.ptoe.easytier.compose.core.webWaitDecision
import cc.ptoe.easytier.compose.core.webWaitingStage
import cc.ptoe.easytier.compose.data.ConnectionStage
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.ProfileKind
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.data.WebServerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSessionPolicyTest {

    private val now = 1_764_500_000_000L
    private val url = "wss://panel.example/aB3dE5fG7h"

    private fun status(
        connected: Boolean = true,
        heartbeat: Long? = now - 1_000,
        error: String? = null,
    ) = """{"connected":$connected,"secure":true,"encrypted":true,"last_heartbeat_ok_ms":${heartbeat ?: "null"},""" +
        """"last_error":${error?.let { "\"$it\"" } ?: "null"}}"""

    private fun health(json: String?, legacyConnected: Boolean = false) =
        classifyConfigServerHealth(parseConfigServerClientStatus(json), legacyConnected, now, url = url)

    // --- Status JSON ----------------------------------------------------------

    @Test
    fun `parses the documented status shape`() {
        val parsed = parseConfigServerClientStatus(status(heartbeat = 42, error = "boom"))!!
        assertTrue(parsed.connected)
        assertTrue(parsed.secure)
        assertTrue(parsed.encrypted)
        assertEquals(42L, parsed.lastHeartbeatOkMillis)
        assertEquals("boom", parsed.lastError)
    }

    @Test
    fun `null, blank and malformed status mean no status`() {
        assertNull(parseConfigServerClientStatus(null))
        assertNull(parseConfigServerClientStatus(""))
        assertNull(parseConfigServerClientStatus("not json"))
        assertNull(parseConfigServerClientStatus("[1]"))
    }

    // --- Classification -------------------------------------------------------

    @Test
    fun `accepted recent heartbeat means registered`() {
        val h = health(status())
        assertEquals(WebServerState.REGISTERED, h.state)
        assertTrue(h.heartbeatsAccepted)
        assertNull(h.message)
    }

    @Test
    fun `a transport without heartbeat is not reported as connected and registered`() {
        val h = health(status(heartbeat = null))
        assertEquals(WebServerState.CONNECTED, h.state)
        assertFalse(h.heartbeatsAccepted)
    }

    @Test
    fun `a stale heartbeat does not count as registered`() {
        assertEquals(WebServerState.CONNECTED, health(status(heartbeat = now - 60_000)).state)
    }

    @Test
    fun `not connected without error is still connecting`() {
        assertEquals(WebServerState.CONNECTING, health(status(connected = false, heartbeat = null)).state)
    }

    @Test
    fun `tls verification failure is a certificate rejection even while disconnected`() {
        val h = health(status(connected = false, heartbeat = null, error = "TLS certificate verification failed: invalid peer certificate: UnknownIssuer"))
        assertEquals(WebServerState.TLS_REJECTED, h.state)
        assertTrue(h.isRefusal)
        assertTrue(h.message!!.contains("UnknownIssuer"))
    }

    @Test
    fun `a refused https discovery downgrade is a tls rejection`() {
        val h = health(status(connected = false, heartbeat = null, error = "refusing insecure ws:// endpoint resolved from https:// discovery; only https:// and wss:// are allowed"))
        assertEquals(WebServerState.TLS_REJECTED, h.state)
    }

    @Test
    fun `heartbeat refusals are classified by the server message`() {
        assertEquals(WebServerState.DEVICE_BLOCKED, health(status(error = "config-server heartbeat failed: device is blocked")).state)
        assertEquals(WebServerState.TOKEN_REJECTED, health(status(error = "config-server heartbeat failed: unknown config-server token")).state)
        assertEquals(WebServerState.TOKEN_REJECTED, health(status(error = "config-server heartbeat failed: invite is expired")).state)
        assertEquals(WebServerState.TOKEN_REJECTED, health(status(error = "config-server heartbeat failed: invite network no longer exists")).state)
        assertEquals(WebServerState.REJECTED, health(status(error = "config-server heartbeat failed: pending device limit reached for this network")).state)
    }

    @Test
    fun `other errors are a failing connection, not a refusal`() {
        val down = health(status(connected = false, heartbeat = null, error = "connection to config server closed"))
        assertEquals(WebServerState.DISCONNECTED, down.state)
        assertFalse(down.isRefusal)
        assertEquals("connection to config server closed", down.message)
        // Reconnected after a closed link, no heartbeat accepted yet.
        assertEquals(WebServerState.CONNECTED, health(status(error = "connection to config server closed")).state)
    }

    @Test
    fun `an old native library without status falls back to the transport flag`() {
        val connected = health(null, legacyConnected = true)
        assertEquals(WebServerState.CONNECTED, connected.state)
        assertFalse(connected.detailed)
        // Best signal available: treated as accepted for the wait policy.
        assertTrue(connected.heartbeatsAccepted)
        assertEquals(WebServerState.CONNECTING, health(null, legacyConnected = false).state)
    }

    @Test
    fun `a client that failed to start is reported as such`() {
        val h = classifyConfigServerHealth(null, legacyConnected = false, nowMillis = now, clientFailed = true)
        assertEquals(WebServerState.CLIENT_FAILED, h.state)
    }

    @Test
    fun `the token is scrubbed from messages`() {
        val h = health(status(connected = false, heartbeat = null, error = "dial wss://panel.example/aB3dE5fG7h failed"))
        assertFalse(h.message!!.contains("aB3dE5fG7h"))
        assertEquals("x <redacted> y", redactConfigServerToken("x aB3dE5fG7h y", url))
        assertEquals("short", redactConfigServerToken("short", "wss://h/ab"))
    }

    // --- Wait policy ----------------------------------------------------------

    private val timing = WebSessionTiming()
    private val registered = ConfigServerHealth(WebServerState.REGISTERED)
    private val unreachable = ConfigServerHealth(WebServerState.DISCONNECTED, "closed")
    private val tls = ConfigServerHealth(WebServerState.TLS_REJECTED, "TLS certificate verification failed")

    @Test
    fun `without a cache the session never gives up`() {
        listOf(registered, unreachable, tls, ConfigServerHealth(WebServerState.CLIENT_FAILED)).forEach { h ->
            assertEquals(WebWaitDecision.KEEP_WAITING, webWaitDecision(10 * 60_000L, h, hasCache = false, timing = timing))
        }
    }

    @Test
    fun `unreachable or refused servers fall back to the cache after the short wait`() {
        listOf(unreachable, tls, ConfigServerHealth(WebServerState.CONNECTING)).forEach { h ->
            assertEquals(WebWaitDecision.KEEP_WAITING, webWaitDecision(11_999, h, hasCache = true, timing = timing))
            assertEquals(WebWaitDecision.START_CACHE, webWaitDecision(12_000, h, hasCache = true, timing = timing))
        }
    }

    @Test
    fun `a registered server gets the long wait, above the panel reconcile interval`() {
        assertTrue(timing.registeredCacheAfterMillis > 15_000 + 6_000)
        assertEquals(WebWaitDecision.KEEP_WAITING, webWaitDecision(30_000, registered, hasCache = true, timing = timing))
        assertEquals(WebWaitDecision.START_CACHE, webWaitDecision(40_000, registered, hasCache = true, timing = timing))
    }

    @Test
    fun `a client that cannot start uses the cache at once`() {
        assertEquals(
            WebWaitDecision.START_CACHE,
            webWaitDecision(0, ConfigServerHealth(WebServerState.CLIENT_FAILED), hasCache = true, timing = timing),
        )
    }

    @Test
    fun `waiting stages follow the server state`() {
        assertEquals(ConnectionStage.CONNECTING_TO_SERVER, webWaitingStage(unreachable, 5_000))
        assertEquals(ConnectionStage.CONNECTING_TO_SERVER, webWaitingStage(ConfigServerHealth(WebServerState.CONNECTED), 5_000))
        assertEquals(ConnectionStage.WAITING_FOR_CONFIG, webWaitingStage(registered, 5_000))
        assertEquals(ConnectionStage.WAITING_FOR_APPROVAL, webWaitingStage(registered, 45_000))
        assertEquals(ConnectionStage.REMOVED_BY_SERVER, webWaitingStage(registered, 5_000, primaryRemoved = true))
    }

    @Test
    fun `sync gives up with the real reason`() {
        assertEquals(WebSyncWait.KeepWaiting, webSyncWaitDecision(5_000, tls, timing))
        val tlsGiveUp = webSyncWaitDecision(12_000, tls, timing) as WebSyncWait.GiveUp
        assertEquals(R.string.error_web_tls_rejected, tlsGiveUp.messageRes)
        assertEquals("TLS certificate verification failed", tlsGiveUp.detail)
        assertEquals(WebSyncWait.KeepWaiting, webSyncWaitDecision(20_000, registered, timing))
        val pending = webSyncWaitDecision(40_000, registered, timing) as WebSyncWait.GiveUp
        assertEquals(R.string.error_web_sync_no_config, pending.messageRes)
        assertEquals(R.string.error_web_sync_unreachable, webServerProblemMessage(unreachable))
        assertEquals(R.string.error_web_token_rejected, webServerProblemMessage(ConfigServerHealth(WebServerState.TOKEN_REJECTED)))
        assertEquals(R.string.error_web_device_blocked, webServerProblemMessage(ConfigServerHealth(WebServerState.DEVICE_BLOCKED)))
    }

    // --- Instance tracking ----------------------------------------------------

    @Test
    fun `the primary is keyed by instance id, so a rename keeps it`() {
        val tracker = WebInstanceTracker()
        assertEquals(WebInstanceRole.PRIMARY, tracker.onApplied("id-1", "lab"))
        assertEquals(WebInstanceRole.PRIMARY, tracker.onApplied("id-1", "lab-renamed"))
        assertEquals("lab-renamed", tracker.primaryName)
        assertEquals(0, tracker.extraCount)
    }

    @Test
    fun `another id is an extra network`() {
        val tracker = WebInstanceTracker()
        tracker.onApplied("id-1", "lab")
        assertEquals(WebInstanceRole.EXTRA, tracker.onApplied("id-2", "home"))
        assertEquals(1, tracker.extraCount)
        assertEquals(listOf("lab", "home"), tracker.liveNames)
        assertEquals(WebInstanceRole.OTHER_REMOVED, tracker.onRemoved("id-2", "home"))
        assertEquals(0, tracker.extraCount)
    }

    @Test
    fun `a replacement after the primary was removed becomes the primary`() {
        val tracker = WebInstanceTracker()
        tracker.onApplied("id-1", "lab")
        assertEquals(WebInstanceRole.PRIMARY_REMOVED, tracker.onRemoved("id-1", "lab"))
        assertTrue(tracker.primaryRemoved)
        assertEquals(emptyList<String>(), tracker.liveNames)
        assertEquals(WebInstanceRole.PRIMARY, tracker.onApplied("id-9", "lab2"))
        assertFalse(tracker.primaryRemoved)
        assertEquals("lab2", tracker.primaryName)
        assertEquals(0, tracker.extraCount)
    }

    @Test
    fun `events without an id fall back to the name`() {
        val tracker = WebInstanceTracker()
        tracker.onApplied("", "lab")
        assertEquals(WebInstanceRole.PRIMARY, tracker.onApplied("", "lab"))
        assertEquals(WebInstanceRole.PRIMARY_REMOVED, tracker.onRemoved("", "lab"))
    }

    // --- Saving a draft vs. a newer cache ---------------------------------------

    private fun web(url: String? = "wss://h/t", toml: String? = "old", at: Long? = 1) = EasyTierProfile(
        id = "p", name = "P", networkName = "", networkSecret = "", virtualIpv4 = null, dhcp = false,
        enableMagicDns = false, tunMode = TunMode.VPN_SERVICE, kind = ProfileKind.WEB_MANAGED,
        configServerUrl = url, cachedToml = toml, cachedAt = at,
    )

    @Test
    fun `a stale draft does not overwrite a newer cache of the same server`() {
        val saved = preserveNewerWebCache(web(toml = "old", at = 1).copy(name = "Renamed"), web(toml = "new", at = 5))
        assertEquals("Renamed", saved.name)
        assertEquals("new", saved.cachedToml)
        assertEquals(5L, saved.cachedAt)
        // Draft that never had a cache.
        assertEquals("new", preserveNewerWebCache(web(toml = null, at = null), web(toml = "new", at = 5)).cachedToml)
    }

    @Test
    fun `a newer draft cache, a changed url or a new profile wins`() {
        assertEquals("sync", preserveNewerWebCache(web(toml = "sync", at = 9), web(toml = "new", at = 5)).cachedToml)
        val moved = preserveNewerWebCache(web(url = "wss://other/t", toml = null, at = null), web(toml = "new", at = 5))
        assertNull(moved.cachedToml)
        assertEquals("old", preserveNewerWebCache(web(), null).cachedToml)
        val static = web().copy(kind = ProfileKind.STATIC, cachedToml = null, cachedAt = null)
        assertNull(preserveNewerWebCache(static, web(toml = "new", at = 5)).cachedToml)
    }
}
