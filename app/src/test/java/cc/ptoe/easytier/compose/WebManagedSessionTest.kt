package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.core.CachedStartResult
import cc.ptoe.easytier.compose.core.NetworkInfo
import cc.ptoe.easytier.compose.core.WebConfigServerBridge
import cc.ptoe.easytier.compose.core.WebManagedSession
import cc.ptoe.easytier.compose.core.WebSessionEnd
import cc.ptoe.easytier.compose.core.WebSessionPorts
import cc.ptoe.easytier.compose.core.WebSyncResult
import cc.ptoe.easytier.compose.core.WebTunConfig
import cc.ptoe.easytier.compose.core.preserveNewerWebCache
import cc.ptoe.easytier.compose.core.runWebConfigSync
import cc.ptoe.easytier.compose.data.ConnectionStage
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.ProfileKind
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.data.WebConfigOrigin
import cc.ptoe.easytier.compose.data.WebServerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Session-level tests of the config-server driver with a fake bridge and fake
 * ports, on virtual time: the wait policy, late configurations, replacements,
 * removals, unreadable configurations and the editor's one-shot sync.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WebManagedSessionTest {

    private val epoch = 1_764_500_000_000L

    private fun toml(network: String = "lab", mtu: Int = 1420) = """
        instance_name = "$network"
        hostname = "phone"
        ipv4 = "10.0.0.2/24"
        dhcp = false

        [network_identity]
        network_name = "$network"
        network_secret = "s3cret"

        [flags]
        mtu = $mtu
    """.trimIndent()

    private fun profile(cached: String? = null, tunMode: TunMode = TunMode.VPN_SERVICE) = EasyTierProfile(
        id = "profile-1", name = "Office", networkName = "", networkSecret = "", virtualIpv4 = null,
        dhcp = false, enableMagicDns = false, tunMode = tunMode, kind = ProfileKind.WEB_MANAGED,
        configServerUrl = "wss://panel.example/token1234", cachedToml = cached, cachedAt = cached?.let { 1L },
    )

    private fun applied(id: String = "id-1", name: String = "lab") =
        """{"event":"run_network_instance","success":true,"instance_id":"$id","instance_name":"$name","network_name":"$name"}"""

    private fun removed(id: String = "id-1", name: String = "lab") =
        """{"event":"delete_network_instance","success":true,"instance_id":"$id","instance_name":"$name","network_name":"$name"}"""

    private fun info(running: Boolean? = true, ip: String? = "10.0.0.2/24", error: String? = null) = NetworkInfo(
        virtualIpv4 = ip, routes = emptyList(), error = error, peers = emptyList(), hostname = "phone",
        natType = null, running = running,
    )

    private class FakeBridge(private val clock: () -> Long) : WebConfigServerBridge {
        var startResult = 0
        var starts = 0
        var stops = 0
        var connected = false
        var heartbeatAgo: Long? = null
        var lastError: String? = null
        val configs = mutableMapOf<String, ArrayDeque<String?>>()
        val retained = mutableListOf<List<String>>()
        private var onEvent: ((String) -> Unit)? = null

        override fun start(url: String, hostname: String?, machineId: String, onEvent: (String) -> Unit): Int {
            starts++
            this.onEvent = onEvent
            return startResult
        }

        override fun stop(): Int {
            stops++
            return 0
        }

        override fun isConnected(): Boolean = connected

        override fun status(): String {
            val heartbeat = heartbeatAgo?.let { clock() - it }
            val error = lastError?.let { "\"$it\"" } ?: "null"
            return """{"connected":$connected,"secure":$connected,"encrypted":$connected,""" +
                """"last_heartbeat_ok_ms":${heartbeat ?: "null"},"last_error":$error}"""
        }

        /** Serves queued answers first, then repeats the last one. */
        override fun configToml(instanceName: String): String? {
            val queue = configs[instanceName] ?: return null
            return if (queue.size > 1) queue.removeFirst() else queue.firstOrNull()
        }

        override fun retainOnly(instanceNames: Array<String>): Int {
            retained += instanceNames.toList()
            return 0
        }

        fun emit(json: String) = onEvent!!.invoke(json)

        fun registered() {
            connected = true
            heartbeatAgo = 500
            lastError = null
        }
    }

    private inner class FakePorts(
        private val scope: TestScope,
        override val bridge: FakeBridge,
    ) : WebSessionPorts {
        val published = mutableListOf<RuntimeStatus>()
        val persisted = mutableListOf<String>()
        val attached = mutableListOf<String>()
        val infos = mutableMapOf<String, NetworkInfo?>()
        var cachedStarts = 0
        var cachedResult: () -> CachedStartResult = {
            infos["profile-1"] = info()
            CachedStartResult.Started(RuntimeStatus(RuntimeState.RUNNING, "profile-1", TunMode.VPN_SERVICE, "10.0.0.2/24", "tun", null))
        }
        var resets = 0
        var establishes = 0
        var tunStops = 0
        var tunUp = false

        val last get() = published.last()

        override fun now(): Long = epoch + scope.testScheduler.currentTime
        override suspend fun machineId(): String = "machine"
        override fun networkInfo(instanceName: String): NetworkInfo? = infos[instanceName]
        override suspend fun persistCache(toml: String, syncedAt: Long) {
            persisted += toml
        }

        var revocations = 0
        override suspend fun revokeCache(revokedAt: Long) {
            revocations++
        }

        override fun publish(status: RuntimeStatus) {
            published += status
        }

        override suspend fun startCachedInstance(): CachedStartResult {
            cachedStarts++
            return cachedResult()
        }

        override fun attachTun(instanceName: String, tun: WebTunConfig) {
            attached += instanceName
            tunUp = false
        }

        override fun resetTun() {
            resets++
        }

        override fun establishTun(ipv4Cidr: String, peerRoutes: List<String>): RuntimeStatus {
            establishes++
            tunUp = true
            return RuntimeStatus(RuntimeState.RUNNING, "profile-1", TunMode.VPN_SERVICE, ipv4Cidr, "tun", null)
        }

        override suspend fun stopTun() {
            tunStops++
            tunUp = false
        }

        override fun log(message: String) {
            // Tokens must never reach logs.
            assertFalse(message, message.contains("token1234"))
        }
    }

    private class Harness(val bridge: FakeBridge, val ports: FakePorts, val job: Job, val end: () -> WebSessionEnd?)

    private fun TestScope.startSession(profile: EasyTierProfile, setup: (FakeBridge) -> Unit = {}): Harness {
        val bridge = FakeBridge { epoch + testScheduler.currentTime }
        setup(bridge)
        val ports = FakePorts(this, bridge)
        var end: WebSessionEnd? = null
        val job = launch { end = WebManagedSession(profile, ports).run() }
        runCurrent()
        return Harness(bridge, ports, job, { end })
    }

    @Test
    fun `connect publishes the server stage at once and uses the live configuration`() = runTest {
        val h = startSession(profile())
        assertEquals(RuntimeState.STARTING, h.ports.published.first().state)
        assertEquals(ConnectionStage.CONNECTING_TO_SERVER, h.ports.published.first().stage)
        assertEquals(1, h.bridge.starts)

        h.bridge.registered()
        advanceTimeBy(2_000); runCurrent()
        assertEquals(ConnectionStage.WAITING_FOR_CONFIG, h.ports.last.stage)
        assertEquals(WebServerState.REGISTERED, h.ports.last.web?.serverState)

        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        assertEquals(listOf("lab"), h.ports.attached)
        assertEquals(listOf(toml()), h.ports.persisted)
        assertEquals(RuntimeState.RUNNING, h.ports.last.state)
        assertNull(h.ports.last.stage)
        assertEquals(WebConfigOrigin.LIVE, h.ports.last.web?.origin)
        assertEquals(0, h.ports.cachedStarts)
        assertNull(h.end())
        h.job.cancel()
    }

    @Test
    fun `unreachable server falls back to the cache after 12 s and a late config replaces it`() = runTest {
        val h = startSession(profile(cached = toml()))
        h.bridge.lastError = "connection to config server closed"
        advanceTimeBy(11_000); runCurrent()
        assertEquals(0, h.ports.cachedStarts)
        assertEquals(WebServerState.DISCONNECTED, h.ports.last.web?.serverState)
        advanceTimeBy(1_500); runCurrent()
        assertEquals(1, h.ports.cachedStarts)
        assertEquals(WebConfigOrigin.CACHED, h.ports.last.web?.origin)
        assertEquals(ConnectionStage.USING_CACHED, h.ports.last.stage)
        assertEquals(RuntimeState.RUNNING, h.ports.last.state)
        assertTrue(h.bridge.stops == 0)

        // The server comes back much later; the client was kept running.
        advanceTimeBy(60_000); runCurrent()
        h.bridge.registered()
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info(running = false, ip = null)
        h.bridge.emit(applied())
        runCurrent()
        assertEquals(listOf("lab"), h.ports.attached)
        assertEquals(WebConfigOrigin.LIVE, h.ports.last.web?.origin)
        // The cached instance stays until the live one runs, then goes at once.
        assertTrue(h.bridge.retained.isEmpty())
        h.ports.infos["lab"] = info(running = true, ip = null)
        advanceTimeBy(2_500); runCurrent()
        assertEquals(listOf(listOf("lab")), h.bridge.retained)
        h.job.cancel()
    }

    @Test
    fun `a registered server gets 40 s before the cache is used`() = runTest {
        val h = startSession(profile(cached = toml())) { it.registered() }
        advanceTimeBy(30_000); runCurrent()
        assertEquals(0, h.ports.cachedStarts)
        assertEquals(ConnectionStage.WAITING_FOR_CONFIG, h.ports.last.stage)
        advanceTimeBy(11_000); runCurrent()
        assertEquals(1, h.ports.cachedStarts)
        h.job.cancel()
    }

    @Test
    fun `without a cache a rejected device keeps waiting with the client running`() = runTest {
        val h = startSession(profile(cached = null)) {
            it.connected = true
            it.lastError = "config-server heartbeat failed: unknown config-server token"
        }
        advanceTimeBy(5 * 60_000L); runCurrent()
        assertTrue(h.job.isActive)
        assertNull(h.end())
        assertEquals(0, h.bridge.stops)
        assertEquals(0, h.ports.cachedStarts)
        assertEquals(RuntimeState.STARTING, h.ports.last.state)
        assertEquals(WebServerState.TOKEN_REJECTED, h.ports.last.web?.serverState)
        // The device gets approved / a new invite: the config still arrives.
        h.bridge.registered()
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        assertEquals(RuntimeState.RUNNING, h.ports.last.state)
        h.job.cancel()
    }

    @Test
    fun `a tls rejection is visible while the cache runs`() = runTest {
        val h = startSession(profile(cached = toml())) {
            it.lastError = "TLS certificate verification failed: invalid peer certificate: Expired"
        }
        advanceTimeBy(13_000); runCurrent()
        assertEquals(1, h.ports.cachedStarts)
        assertEquals(WebServerState.TLS_REJECTED, h.ports.last.web?.serverState)
        assertTrue(h.ports.last.web?.serverMessage!!.contains("Expired"))
        h.job.cancel()
    }

    @Test
    fun `a config arriving while the cache is being started still wins`() = runTest {
        lateinit var h: Harness
        h = startSession(profile(cached = toml()))
        h.ports.cachedResult = {
            // Delivered between the timeout decision and the end of the cache start.
            h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
            h.ports.infos["lab"] = info()
            h.bridge.emit(applied())
            h.ports.infos["profile-1"] = info()
            CachedStartResult.Started(RuntimeStatus(RuntimeState.RUNNING, "profile-1", TunMode.VPN_SERVICE, "10.0.0.2/24", "tun", null))
        }
        advanceTimeBy(12_500); runCurrent()
        assertEquals(1, h.ports.cachedStarts)
        assertEquals(listOf("lab"), h.ports.attached)
        assertEquals(WebConfigOrigin.LIVE, h.ports.last.web?.origin)
        assertEquals(listOf(listOf("lab")), h.bridge.retained)
        h.job.cancel()
    }

    @Test
    fun `an unreadable configuration still moves the tun but leaves the cache alone`() = runTest {
        val h = startSession(profile(cached = toml(network = "old")))
        h.bridge.registered()
        h.bridge.configs["lab"] = ArrayDeque(listOf(null, null))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        // First read failed: retried after 1 s.
        assertTrue(h.ports.attached.isEmpty())
        advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf("lab"), h.ports.attached)
        assertTrue(h.ports.persisted.isEmpty())
        assertEquals(WebConfigOrigin.LIVE, h.ports.last.web?.origin)

        // Retry succeeds on a later apply.
        h.bridge.configs["lab"] = ArrayDeque(listOf(null, toml()))
        h.bridge.emit(applied())
        advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf(toml()), h.ports.persisted)
        h.job.cancel()
    }

    @Test
    fun `a replacement under the same id is not taken for a dead network`() = runTest {
        val h = startSession(profile())
        h.bridge.registered()
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        assertEquals(RuntimeState.RUNNING, h.ports.last.state)
        val resetsBefore = h.ports.resets

        // delete + run with the same id: no delete event, the new instance starts as not running.
        h.ports.infos["lab"] = info(running = false, ip = null)
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml(mtu = 1300)))
        h.bridge.emit(applied())
        runCurrent()
        advanceTimeBy(15_000); runCurrent()
        assertEquals(0, h.ports.tunStops)
        assertEquals(0, h.bridge.stops)
        assertEquals(RuntimeState.STARTING, h.ports.last.state)
        assertEquals(listOf("lab", "lab"), h.ports.attached)

        h.ports.infos["lab"] = info()
        advanceTimeBy(2_500); runCurrent()
        assertEquals(RuntimeState.RUNNING, h.ports.last.state)
        // The new instance needs a new fd.
        assertTrue(h.ports.resets > resetsBefore)
        assertEquals(listOf(toml(), toml(mtu = 1300)), h.ports.persisted)
        h.job.cancel()
    }

    @Test
    fun `removal of the primary takes the tun down and a successor becomes primary`() = runTest {
        val h = startSession(profile())
        h.bridge.registered()
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        assertTrue(h.ports.tunUp)

        h.bridge.emit(removed())
        runCurrent()
        assertEquals(1, h.ports.tunStops)
        assertFalse(h.ports.tunUp)
        assertEquals(RuntimeState.STARTING, h.ports.last.state)
        assertEquals(ConnectionStage.REMOVED_BY_SERVER, h.ports.last.stage)
        assertTrue(h.ports.last.web!!.primaryRemoved)
        assertEquals(0, h.bridge.stops)

        h.bridge.configs["lab2"] = ArrayDeque(listOf(toml(network = "lab2")))
        h.ports.infos["lab2"] = info()
        h.bridge.emit(applied(id = "id-2", name = "lab2"))
        runCurrent()
        assertEquals(listOf("lab", "lab2"), h.ports.attached)
        assertEquals(0, h.ports.last.web!!.extraNetworks)
        assertFalse(h.ports.last.web!!.primaryRemoved)
        assertEquals(RuntimeState.RUNNING, h.ports.last.state)
        h.job.cancel()
    }

    @Test
    fun `a second network is an extra and does not take over the tun`() = runTest {
        val h = startSession(profile())
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.bridge.configs["home"] = ArrayDeque(listOf(toml(network = "home")))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        h.bridge.emit(applied(id = "id-2", name = "home"))
        runCurrent()
        assertEquals(listOf("lab"), h.ports.attached)
        assertEquals(1, h.ports.last.web!!.extraNetworks)
        h.job.cancel()
    }

    @Test
    fun `server-side changes reach the cache while live`() = runTest {
        val h = startSession(profile())
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        assertEquals(1, h.ports.persisted.size)
        advanceTimeBy(31_000); runCurrent()
        // Unchanged: nothing rewritten.
        assertEquals(1, h.ports.persisted.size)
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml(mtu = 1280)))
        advanceTimeBy(31_000); runCurrent()
        assertEquals(listOf(toml(), toml(mtu = 1280)), h.ports.persisted)
        h.job.cancel()
    }

    @Test
    fun `stop captures the live configuration`() = runTest {
        val bridge = FakeBridge { epoch + testScheduler.currentTime }
        val ports = FakePorts(this, bridge)
        val session = WebManagedSession(profile(), ports)
        val job = launch { session.run() }
        runCurrent()
        bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        ports.infos["lab"] = info()
        bridge.emit(applied())
        runCurrent()
        job.cancel()
        runCurrent()
        session.captureOnStop()
        assertEquals(listOf(toml(), toml()), ports.persisted)
    }

    @Test
    fun `a dead live network is waited for instead of killing the session`() = runTest {
        val h = startSession(profile())
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        advanceTimeBy(25_000); runCurrent() // past the replacement grace
        h.ports.infos["lab"] = null
        advanceTimeBy(20_000); runCurrent()
        assertEquals(1, h.ports.tunStops)
        assertEquals(ConnectionStage.NETWORK_RESTARTING, h.ports.last.stage)
        assertTrue(h.job.isActive)
        assertEquals(0, h.bridge.stops)
        // Back without an event: re-attached.
        h.ports.infos["lab"] = info()
        advanceTimeBy(2_500); runCurrent()
        assertEquals(listOf("lab", "lab"), h.ports.attached)
        assertEquals(RuntimeState.RUNNING, h.ports.last.state)
        h.job.cancel()
    }

    @Test
    fun `an unusable cache means waiting, not failing`() = runTest {
        val h = startSession(profile(cached = toml()))
        h.ports.cachedResult = { CachedStartResult.Failed("bad cache") }
        advanceTimeBy(13_000); runCurrent()
        assertEquals(1, h.ports.cachedStarts)
        assertEquals("bad cache", h.ports.last.error)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, h.ports.cachedStarts)
        assertTrue(h.job.isActive)
        h.job.cancel()
    }

    @Test
    fun `a client that cannot start ends the session without a cache and uses it otherwise`() = runTest {
        val failed = startSession(profile(cached = null)) { it.startResult = -1 }
        runCurrent()
        assertEquals(R.string.error_web_start_failed, failed.end()?.messageRes)

        val cached = startSession(profile(cached = toml())) { it.startResult = -1 }
        advanceTimeBy(500); runCurrent()
        assertEquals(1, cached.ports.cachedStarts)
        assertEquals(WebServerState.CLIENT_FAILED, cached.ports.last.web?.serverState)
        cached.job.cancel()
    }

    @Test
    fun `no-tun sessions never touch the vpn`() = runTest {
        val h = startSession(profile(tunMode = TunMode.NO_TUN))
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        h.bridge.emit(removed())
        runCurrent()
        assertTrue(h.ports.attached.isEmpty())
        assertEquals(0, h.ports.establishes)
        assertEquals(0, h.ports.tunStops)
        h.job.cancel()
    }

    // --- Sync now ---------------------------------------------------------------

    @Test
    fun `a blocked device deletes the cache and ends instead of using it`() = runTest {
        val h = startSession(profile(cached = toml())) {
            it.connected = true
            it.lastError = "config-server heartbeat failed: device is blocked"
        }
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, h.ports.revocations)
        assertEquals(0, h.ports.cachedStarts)
        assertEquals(R.string.error_web_device_blocked, h.end()?.messageRes)
    }

    @Test
    fun `blocking a live device revokes the cache and nothing is captured on stop`() = runTest {
        val h = startSession(profile(cached = toml())) { it.registered() }
        h.bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        h.ports.infos["lab"] = info()
        h.bridge.emit(applied())
        runCurrent()
        val persistedBefore = h.ports.persisted.size
        h.bridge.emit(removed())
        runCurrent()
        assertEquals(1, h.ports.revocations)
        assertEquals(1, h.ports.tunStops)
        h.bridge.connected = true
        h.bridge.lastError = "config-server heartbeat failed: device is blocked"
        advanceTimeBy(2_000); runCurrent()
        assertEquals(R.string.error_web_device_blocked, h.end()?.messageRes)
        assertEquals(persistedBefore, h.ports.persisted.size)
    }

    @Test
    fun `an unknown token keeps the cache`() = runTest {
        val h = startSession(profile(cached = toml())) {
            it.connected = true
            it.lastError = "config-server heartbeat failed: unknown config-server token"
        }
        advanceTimeBy(13_000); runCurrent()
        assertEquals(0, h.ports.revocations)
        assertEquals(1, h.ports.cachedStarts)
        h.job.cancel()
    }

    @Test
    fun `an older editor draft cannot restore a revoked cache`() {
        val draft = profile(cached = toml()).copy(cachedAt = 100L)
        val revoked = draft.copy(cachedToml = null, cachedAt = null, cacheRevokedAt = 200L)
        val saved = preserveNewerWebCache(draft, revoked)
        assertNull(saved.cachedToml)
        assertEquals(200L, saved.cacheRevokedAt)
        // A configuration delivered after the revocation is accepted again.
        val resynced = draft.copy(cachedAt = 300L)
        assertEquals(toml(), preserveNewerWebCache(resynced, revoked).cachedToml)
    }

    @Test
    fun `sync returns the delivered configuration and stops the client`() = runTest {
        val bridge = FakeBridge { epoch + testScheduler.currentTime }
        bridge.configs["lab"] = ArrayDeque(listOf(toml()))
        var result: WebSyncResult? = null
        launch { result = runWebConfigSync(bridge, "wss://h/token1234", null, "m", { epoch + testScheduler.currentTime }) }
        runCurrent()
        bridge.registered()
        advanceTimeBy(20_000); runCurrent()
        assertNull(result)
        bridge.emit(applied())
        runCurrent()
        assertEquals(toml(), (result as WebSyncResult.Success).toml)
        assertEquals(1, bridge.stops)
    }

    @Test
    fun `sync reports a tls rejection with its detail`() = runTest {
        val bridge = FakeBridge { epoch + testScheduler.currentTime }
        bridge.lastError = "TLS certificate verification failed: invalid peer certificate: NotValidForName"
        var result: WebSyncResult? = null
        launch { result = runWebConfigSync(bridge, "wss://h/token1234", null, "m", { epoch + testScheduler.currentTime }) }
        advanceTimeBy(13_000); runCurrent()
        val failure = result as WebSyncResult.Failure
        assertEquals(R.string.error_web_tls_rejected, failure.messageRes)
        assertTrue(failure.detail!!.contains("NotValidForName"))
        assertEquals(1, bridge.stops)
    }

    @Test
    fun `sync of a pending device gives up after the long wait`() = runTest {
        val bridge = FakeBridge { epoch + testScheduler.currentTime }
        bridge.registered()
        var result: WebSyncResult? = null
        launch { result = runWebConfigSync(bridge, "wss://h/token1234", null, "m", { epoch + testScheduler.currentTime }) }
        advanceTimeBy(30_000); runCurrent()
        assertNull(result)
        advanceTimeBy(11_000); runCurrent()
        assertEquals(R.string.error_web_sync_no_config, (result as WebSyncResult.Failure).messageRes)
    }
}
