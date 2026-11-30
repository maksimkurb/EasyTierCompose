package cc.ptoe.easytier.compose.core

import androidx.annotation.StringRes
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.data.ConnectionStage
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.RuntimePeer
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.data.WebConfigOrigin
import cc.ptoe.easytier.compose.data.WebServerState
import cc.ptoe.easytier.compose.data.WebSessionStatus
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Device-level TUN options of the delivered configuration. */
internal data class WebTunConfig(
    val enableMagicDns: Boolean = false,
    val mtu: Int = DEFAULT_WEB_MTU,
    /** null = route peer proxy_cidrs, otherwise exactly these routes (possibly none). */
    val manualRoutes: List<String>? = null,
) {
    companion object {
        /** Matches the TOML builder's default MTU, used until a delivered config is readable. */
        const val DEFAULT_WEB_MTU = 1380
    }
}

/** Outcome of starting the cached configuration as a local instance. */
internal sealed interface CachedStartResult {
    /** [status] is what the transport reported (RUNNING with a static address, else STARTING). */
    data class Started(val status: RuntimeStatus) : CachedStartResult

    data class Failed(val message: String) : CachedStartResult
}

/**
 * Everything a [WebManagedSession] needs from the outside world. The coordinator
 * implements it with JNI, the VPN transport and the profile repository; tests
 * use fakes.
 */
internal interface WebSessionPorts {
    val bridge: WebConfigServerBridge

    /** Wall-clock milliseconds (the core's heartbeat time is wall-clock too). */
    fun now(): Long

    suspend fun machineId(): String

    /** collectNetworkInfos for one instance; null when it is not listed. May throw. */
    fun networkInfo(instanceName: String): NetworkInfo?

    /** Stores a delivered configuration in the profile's offline cache. */
    suspend fun persistCache(toml: String, syncedAt: Long)

    /** Deletes the stored cache: the server no longer allows this device to use it. */
    suspend fun revokeCache(revokedAt: Long)

    fun publish(status: RuntimeStatus)

    /** Starts the cached configuration as a local instance named after the profile id. */
    suspend fun startCachedInstance(): CachedStartResult

    /** VPN only: points the TUN session at a core-managed instance (new transport session). */
    fun attachTun(instanceName: String, tun: WebTunConfig)

    /** VPN only: forces the next [establishTun] to recreate the interface. */
    fun resetTun()

    /** VPN only: establishes (or keeps) the interface for the current instance. */
    fun establishTun(ipv4Cidr: String, peerRoutes: List<String>): RuntimeStatus

    /** VPN only: closes the interface so Android's VPN state matches the app. */
    suspend fun stopTun()

    /** Diagnostic log line; must never contain the URL or token. */
    fun log(message: String)
}

/** Why a web-managed session ended by itself. The client keeps running until the coordinator stops it. */
internal data class WebSessionEnd(@param:StringRes val messageRes: Int? = null, val message: String? = null)

/**
 * One Connect of a config-server profile, from client start until it is
 * cancelled (Disconnect) or ends with a [WebSessionEnd].
 *
 * The core's client connects, heartbeats and runs the server's networks; this
 * driver decides what the device does around it, in one coroutine so that
 * every transition is sequential (no "config arrived while the cache was
 * starting" races):
 *
 *  * WAITING: no network yet. Each tick classifies the client status and asks
 *    [webWaitDecision] whether to start the cache. Without a usable cache it
 *    waits until the user cancels.
 *  * CACHED: the cached TOML runs as a local instance (named after the profile id).
 *  * LIVE: the server's primary instance runs; the TUN is attached to it. A
 *    configuration delivered while CACHED always replaces the cache instance,
 *    which is dropped as soon as the live one reports running.
 *  * LOST: the live instance disappeared without a delete event (after the
 *    replacement grace); the TUN is down and the session waits for it.
 *  * REMOVED: the server deleted the primary; the TUN is down and the session
 *    waits for a new configuration.
 */
internal class WebManagedSession(
    private val profile: EasyTierProfile,
    private val ports: WebSessionPorts,
    private val timing: WebSessionTiming = WebSessionTiming(),
) {
    private enum class Phase { WAITING, CACHED, LIVE, LOST, REMOVED }

    private val events = Channel<String>(Channel.UNLIMITED)
    private val tracker = WebInstanceTracker()
    private val detector = CoreExitDetector()
    private val useTun = profile.tunMode == TunMode.VPN_SERVICE
    private val bridge get() = ports.bridge

    private var phase = Phase.WAITING
    private var startedAt = 0L
    private var clientStarted = false
    private var clientFailed = false
    private var cacheUsable = !profile.cachedToml.isNullOrBlank()
    private var health = ConfigServerHealth(WebServerState.CONNECTING)
    private var lastSyncedAt: Long? = profile.cachedAt
    private var liveToml: String? = null
    private var tun = WebTunConfig()
    private var configVersion = 0
    private var attachedVersion = -1
    private var needsCacheRemoval = false
    private var nextConfigRefreshAt = Long.MAX_VALUE
    private var pollSoon = false

    private var state = RuntimeState.STARTING
    private var stage: ConnectionStage? = ConnectionStage.CONNECTING_TO_SERVER
    private var virtualIpv4: String? = null
    private var tunDevice: String? = null
    private var peers: List<RuntimePeer> = emptyList()
    private var hostname: String? = null
    private var natType: String? = null
    private var sessionError: String? = null

    /**
     * Runs the session until it is cancelled or ends by itself. The caller owns
     * the teardown in both cases (client stop, TUN stop, instances).
     */
    suspend fun run(): WebSessionEnd {
        startedAt = ports.now()
        publishWaiting()
        clientStarted = startClient()
        if (!clientStarted) {
            clientFailed = true
            // Nothing can ever be delivered; only a cache can still help.
            if (!cacheUsable) return WebSessionEnd(R.string.error_web_start_failed)
        }
        var nextTickAt = ports.now()
        while (true) {
            val wait = nextTickAt - ports.now()
            val json = if (wait > 0) {
                withTimeoutOrNull(wait) { events.receiveCatching().getOrNull() }
            } else {
                events.tryReceive().getOrNull()
            }
            if (json != null) {
                handleEvent(json)
                if (pollSoon) {
                    pollSoon = false
                    nextTickAt = ports.now()
                }
                continue
            }
            tick()?.let { return it }
            nextTickAt = ports.now() + tickInterval()
        }
    }

    /**
     * Called by the coordinator after cancelling [run] and before stopping the
     * client (which deletes the server's instances): keeps the latest effective
     * configuration, since a server can patch a running instance without an event.
     */
    suspend fun captureOnStop() {
        if (phase != Phase.LIVE) return
        val name = tracker.primaryName ?: return
        val applied = webAppliedConfig(runCatching { bridge.configToml(name) }.getOrNull()) ?: return
        ports.persistCache(applied.toml, ports.now())
    }

    private suspend fun startClient(): Boolean {
        val machineId = ports.machineId()
        val result = runCatching {
            bridge.start(url = profile.configServerUrl.orEmpty(), hostname = profile.hostname, machineId = machineId) { json ->
                // Core thread: hand off and return; JNI calls are rejected here.
                events.trySend(json)
            }
        }
        if (result.isFailure || result.getOrDefault(-1) != 0) {
            // The exception message is the FFI error and may echo the URL: log the type only.
            ports.log("config-server client failed to start: ${result.exceptionOrNull()?.javaClass?.simpleName ?: "result"}")
            return false
        }
        return true
    }

    private fun tickInterval(): Long = when (phase) {
        Phase.WAITING, Phase.REMOVED -> timing.waitTickMillis
        Phase.LOST -> timing.startingPollMillis
        Phase.CACHED, Phase.LIVE -> if (state == RuntimeState.RUNNING) timing.runningPollMillis else timing.startingPollMillis
    }

    private suspend fun tick(): WebSessionEnd? {
        refreshHealth()
        if (health.state == WebServerState.DEVICE_BLOCKED) {
            ports.log("config server blocked this device; deleting the cached configuration")
            revokeCache()
            // Leaving LIVE also keeps captureOnStop() from storing the configuration again.
            phase = Phase.REMOVED
            return WebSessionEnd(R.string.error_web_device_blocked)
        }
        return when (phase) {
            Phase.WAITING -> {
                val elapsed = ports.now() - startedAt
                if (webWaitDecision(elapsed, health, cacheUsable, timing) == WebWaitDecision.START_CACHE) {
                    startCache()
                } else {
                    publishWaiting()
                }
                null
            }

            Phase.CACHED -> pollCached()
            Phase.LIVE -> {
                pollLive()
                null
            }

            Phase.LOST -> {
                pollLost()
                null
            }

            Phase.REMOVED -> {
                publishWaiting()
                null
            }
        }
    }

    private fun refreshHealth() {
        val raw = if (clientStarted) runCatching { bridge.status() }.getOrNull() else null
        val legacyConnected = clientStarted && runCatching { bridge.isConnected() }.getOrDefault(false)
        health = classifyConfigServerHealth(
            status = parseConfigServerClientStatus(raw),
            legacyConnected = legacyConnected,
            nowMillis = ports.now(),
            clientFailed = clientFailed,
            url = profile.configServerUrl,
            heartbeatFreshMillis = timing.heartbeatFreshMillis,
        )
    }

    // --- Cache ---------------------------------------------------------------

    private suspend fun startCache() {
        state = RuntimeState.STARTING
        stage = ConnectionStage.STARTING_CACHED
        publish()
        when (val result = ports.startCachedInstance()) {
            is CachedStartResult.Started -> {
                phase = Phase.CACHED
                detector.reset()
                sessionError = null
                virtualIpv4 = result.status.virtualIpv4
                tunDevice = result.status.tunDevice
                state = if (result.status.state == RuntimeState.RUNNING) RuntimeState.RUNNING else RuntimeState.STARTING
                stage = cachedStage()
                ports.log("started the cached configuration (server state ${health.state})")
                publish()
            }

            is CachedStartResult.Failed -> {
                // An unusable cache is the same as no cache: keep waiting for the server.
                cacheUsable = false
                sessionError = result.message
                runCatching { bridge.retainOnly(tracker.liveNames.toTypedArray()) }
                ports.log("the cached configuration could not be started; waiting for the server")
                publishWaiting()
            }
        }
    }

    private fun cachedStage(): ConnectionStage = when {
        state == RuntimeState.RUNNING -> ConnectionStage.USING_CACHED
        useTun -> ConnectionStage.CREATING_VPN
        else -> ConnectionStage.STARTING_CACHED
    }

    private fun pollCached(): WebSessionEnd? {
        val info = collect(profile.id)
        if (detector.onPoll(info)) return WebSessionEnd(R.string.error_core_stopped)
        if (info != null) {
            info.error?.takeIf { it.isNotBlank() }?.let { return WebSessionEnd(message = it) }
            applyInfo(info, cached = true)
        }
        stage = cachedStage()
        publish()
        return null
    }

    // --- Live ----------------------------------------------------------------

    private suspend fun pollLive() {
        val name = tracker.primaryName ?: return
        val now = ports.now()
        val info = collect(name)
        val dead = detector.onPoll(info, now)
        val error = info?.error?.takeIf { it.isNotBlank() }
        if (dead || error != null && !inGrace(now)) {
            loseLive(error)
            return
        }
        if (needsCacheRemoval && info?.running == true) {
            // The live network is up: the cached fallback must not linger next to it
            // (the panel would also report it as an unmanaged instance).
            runCatching { bridge.retainOnly(tracker.liveNames.toTypedArray()) }
            needsCacheRemoval = false
        }
        if (info != null) applyInfo(info, cached = false)
        stage = when {
            state == RuntimeState.RUNNING -> null
            useTun && !virtualIpv4.isNullOrBlank() -> ConnectionStage.CREATING_VPN
            useTun && info?.running == true -> ConnectionStage.CREATING_VPN
            else -> ConnectionStage.APPLYING_CONFIG
        }
        if (now >= nextConfigRefreshAt) refreshLiveCache(name, now)
        publish()
    }

    private var graceUntil = Long.MIN_VALUE

    private fun inGrace(now: Long) = now < graceUntil

    private suspend fun loseLive(error: String?) {
        ports.log("config-server network is not running; waiting for the server")
        if (useTun) ports.stopTun()
        clearRuntime()
        phase = Phase.LOST
        state = RuntimeState.STARTING
        stage = ConnectionStage.NETWORK_RESTARTING
        sessionError = error
        detector.reset()
        publish()
    }

    private fun pollLost() {
        val name = tracker.primaryName ?: return publish()
        val info = collect(name)
        if (info?.running == true && info.error.isNullOrBlank()) {
            // The instance came back without a new apply event (e.g. restarted by the core).
            ports.log("config-server network is running again")
            if (useTun) ports.attachTun(name, tun)
            configVersion++
            phase = Phase.LIVE
            sessionError = null
            detector.reset()
            applyInfo(info, cached = false)
            stage = when {
                state == RuntimeState.RUNNING -> null
                useTun -> ConnectionStage.CREATING_VPN
                else -> ConnectionStage.APPLYING_CONFIG
            }
        }
        publish()
    }

    /** Re-reads the live configuration and re-caches it when the server changed it in place. */
    private suspend fun refreshLiveCache(name: String, now: Long) {
        nextConfigRefreshAt = now + timing.configRefreshMillis
        val applied = webAppliedConfig(runCatching { bridge.configToml(name) }.getOrNull()) ?: return
        if (applied.toml == liveToml) return
        liveToml = applied.toml
        ports.persistCache(applied.toml, now)
        lastSyncedAt = now
        ports.log("config-server configuration changed in place; cache updated")
    }

    // --- Events --------------------------------------------------------------

    private suspend fun handleEvent(json: String) {
        when (val event = parseConfigServerEvent(json)) {
            is ConfigServerEvent.Applied -> onApplied(event)
            is ConfigServerEvent.Removed -> onRemoved(event)
            ConfigServerEvent.Other -> Unit
        }
    }

    private suspend fun onApplied(event: ConfigServerEvent.Applied) {
        val applied = readApplied(event.instanceName)
        val role = tracker.onApplied(event.instanceId, event.instanceName)
        if (role == WebInstanceRole.EXTRA) {
            ports.log("config server delivered an additional network; only the first one is tunneled")
            publish()
            return
        }
        val now = ports.now()
        if (applied != null) {
            tun = WebTunConfig(applied.enableMagicDns, applied.mtu, applied.manualRoutes)
            liveToml = applied.toml
            ports.persistCache(applied.toml, now)
            lastSyncedAt = now
        } else {
            // The TUN still follows the new instance; only the cache stays as it was.
            ports.log("delivered configuration could not be read; cache not updated")
        }
        configVersion++
        // delete + run under the same id: the new instance starts as not-running.
        graceUntil = now + timing.replaceGraceMillis
        detector.startGrace(graceUntil)
        if (phase == Phase.CACHED) needsCacheRemoval = true
        if (useTun) ports.attachTun(event.instanceName, tun)
        phase = Phase.LIVE
        sessionError = null
        clearRuntime()
        state = RuntimeState.STARTING
        stage = ConnectionStage.APPLYING_CONFIG
        nextConfigRefreshAt = now + timing.configRefreshMillis
        pollSoon = true
        publish()
    }

    private suspend fun onRemoved(event: ConfigServerEvent.Removed) {
        if (tracker.onRemoved(event.instanceId, event.instanceName) != WebInstanceRole.PRIMARY_REMOVED) {
            publish()
            return
        }
        ports.log("config server removed the tunneled network")
        if (useTun && (phase == Phase.LIVE || phase == Phase.LOST)) ports.stopTun()
        if (needsCacheRemoval) {
            runCatching { bridge.retainOnly(tracker.liveNames.toTypedArray()) }
            needsCacheRemoval = false
        }
        clearRuntime()
        phase = Phase.REMOVED
        sessionError = null
        // The server deletes a network only to take it away (block, removal):
        // it must not come back from the cache on the next Connect.
        revokeCache()
        // The next client status (e.g. "device is blocked") is due now, not in 5 s.
        pollSoon = true
        publishWaiting()
    }

    private suspend fun revokeCache() {
        cacheUsable = false
        liveToml = null
        lastSyncedAt = null
        // A Disconnect arriving right now must not leave the revoked secrets behind.
        withContext(NonCancellable) { ports.revokeCache(ports.now()) }
    }

    /** Reads and parses the delivered configuration, retrying once (the instance may still be starting). */
    private suspend fun readApplied(instanceName: String): WebAppliedConfig? {
        repeat(2) { attempt ->
            webAppliedConfig(runCatching { bridge.configToml(instanceName) }.getOrNull())?.let { return it }
            if (attempt == 0) delay(timing.tomlRetryDelayMillis)
        }
        return null
    }

    // --- Runtime info --------------------------------------------------------

    private fun collect(name: String): NetworkInfo? = runCatching { ports.networkInfo(name) }
        .onFailure { ports.log("collectNetworkInfos failed: ${it.javaClass.simpleName}") }
        .getOrNull()

    private fun applyInfo(info: NetworkInfo, cached: Boolean) {
        peers = info.peers
        hostname = info.hostname
        natType = info.natType
        val ip = info.virtualIpv4?.takeIf { it.isNotBlank() }
        if (useTun) {
            if (ip == null) return
            if (!cached && attachedVersion != configVersion) {
                // A re-applied config replaced the core instance; its old fd is gone.
                ports.resetTun()
                attachedVersion = configVersion
            }
            val status = ports.establishTun(ip, info.routes)
            virtualIpv4 = status.virtualIpv4 ?: ip
            tunDevice = status.tunDevice
            state = if (status.state == RuntimeState.RUNNING) RuntimeState.RUNNING else RuntimeState.STARTING
        } else {
            if (ip != null) virtualIpv4 = ip
            if (info.running == true) state = RuntimeState.RUNNING
        }
    }

    private fun clearRuntime() {
        virtualIpv4 = null
        tunDevice = null
        peers = emptyList()
    }

    // --- Status --------------------------------------------------------------

    private fun publishWaiting() {
        state = RuntimeState.STARTING
        stage = webWaitingStage(health, ports.now() - startedAt, phase == Phase.REMOVED, timing)
        publish()
    }

    private fun publish() {
        ports.publish(
            RuntimeStatus(
                state = state,
                profileId = profile.id,
                tunMode = profile.tunMode,
                virtualIpv4 = virtualIpv4,
                tunDevice = tunDevice,
                error = sessionError,
                peers = peers,
                hostname = hostname,
                natType = natType,
                web = WebSessionStatus(
                    serverState = health.state,
                    origin = when (phase) {
                        Phase.CACHED -> WebConfigOrigin.CACHED
                        Phase.LIVE, Phase.LOST -> WebConfigOrigin.LIVE
                        Phase.WAITING, Phase.REMOVED -> null
                    },
                    lastSyncedAt = lastSyncedAt,
                    extraNetworks = tracker.extraCount,
                    serverMessage = health.message,
                    primaryRemoved = phase == Phase.REMOVED,
                ),
                stage = stage,
            ),
        )
    }
}

/**
 * The editor's one-shot "Sync now": starts the client, waits for the first
 * readable configuration with the same deadlines and reasons as Connect
 * ([webSyncWaitDecision]), and always stops the client again. Nothing is
 * persisted here.
 */
internal suspend fun runWebConfigSync(
    bridge: WebConfigServerBridge,
    url: String,
    hostname: String?,
    machineId: String,
    now: () -> Long,
    timing: WebSessionTiming = WebSessionTiming(),
): WebSyncResult {
    val events = Channel<String>(Channel.UNLIMITED)
    val started = runCatching { bridge.start(url, hostname, machineId) { json -> events.trySend(json) } }
    if (started.isFailure || started.getOrDefault(-1) != 0) {
        runCatching { bridge.stop() }
        return WebSyncResult.Failure(R.string.error_web_start_failed)
    }
    try {
        val startedAt = now()
        var unreadable = false
        while (true) {
            val json = withTimeoutOrNull(timing.waitTickMillis) { events.receiveCatching().getOrNull() }
            if (json != null) {
                val event = parseConfigServerEvent(json) as? ConfigServerEvent.Applied ?: continue
                var applied: WebAppliedConfig? = null
                for (attempt in 0..1) {
                    applied = webAppliedConfig(runCatching { bridge.configToml(event.instanceName) }.getOrNull())
                    if (applied != null) break
                    if (attempt == 0) delay(timing.tomlRetryDelayMillis)
                }
                if (applied != null) return WebSyncResult.Success(applied.toml, event.instanceName, now())
                unreadable = true
                continue
            }
            val health = classifyConfigServerHealth(
                status = parseConfigServerClientStatus(runCatching { bridge.status() }.getOrNull()),
                legacyConnected = runCatching { bridge.isConnected() }.getOrDefault(false),
                nowMillis = now(),
                url = url,
                heartbeatFreshMillis = timing.heartbeatFreshMillis,
            )
            when (val decision = webSyncWaitDecision(now() - startedAt, health, timing)) {
                WebSyncWait.KeepWaiting -> Unit
                is WebSyncWait.GiveUp -> return if (unreadable) {
                    WebSyncResult.Failure(R.string.error_web_config_unreadable)
                } else {
                    WebSyncResult.Failure(decision.messageRes, decision.detail)
                }
            }
        }
    } finally {
        runCatching { bridge.stop() }
    }
}
