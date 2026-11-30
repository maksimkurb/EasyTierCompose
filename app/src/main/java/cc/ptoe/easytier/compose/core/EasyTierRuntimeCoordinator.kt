package cc.ptoe.easytier.compose.core

import android.content.Context
import android.net.VpnService
import android.util.Log
import androidx.annotation.StringRes
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.data.ConnectionStage
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.ProfileRepository
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.data.WebConfigOrigin
import cc.ptoe.easytier.compose.data.WebServerState
import cc.ptoe.easytier.compose.data.WebSessionStatus
import cc.ptoe.easytier.compose.data.isWebManaged
import cc.ptoe.easytier.compose.data.mergeInto
import cc.ptoe.easytier.compose.transport.root.RootTunTransport
import cc.ptoe.easytier.compose.transport.vpn.VpnPermissionRequester
import cc.ptoe.easytier.compose.transport.vpn.VpnTransportEvent
import cc.ptoe.easytier.compose.transport.vpn.VpnTunTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EasyTierRuntimeCoordinator private constructor(
    private val context: Context,
    permissionRequester: VpnPermissionRequester,
) {
    // Every start/stop/attach/sync body runs here (IO), never on the caller's
    // dispatcher: they make blocking JNI calls. Only the VPN consent dialog is
    // launched on Main (inside VpnTunTransport).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val vpn = VpnTunTransport(context, permissionRequester)
    private val root = RootTunTransport(context)
    // Shares the process-wide DataStore with the ViewModel/boot receiver; used
    // to persist a profile refreshed from its import URL before a start.
    private val profileRepository = ProfileRepository(context)
    private val mutableStatus = MutableStateFlow(RuntimeStatus.Stopped)
    val status: StateFlow<RuntimeStatus> = mutableStatus.asStateFlow()
    private var activeProfile: EasyTierProfile? = null
    private var pollJob: Job? = null
    private val webBridge: WebConfigServerBridge = JniWebConfigServerBridge

    /** Driver of the running config-server session; see [WebManagedSession]. */
    @Volatile private var webSession: WebManagedSession? = null
    private var webJob: Job? = null

    /** Web status shown for an instance adopted by [attachRunningInstance] (no client runs). */
    private var adoptedWeb: WebSessionStatus? = null

    /** The pending start (refresh + start). [stop] cancels it instead of waiting for it. */
    private val startLock = Any()
    private var startJob: Deferred<RuntimeStatus>? = null

    init {
        // System revoke / service-side TUN failure of the running VPN session.
        scope.launch { vpn.events.collect(::onVpnTransportEvent) }
    }

    private suspend fun onVpnTransportEvent(event: VpnTransportEvent) = mutex.withLock {
        if (!vpn.isCurrent(event)) return@withLock
        val profile = activeProfile?.takeIf { it.tunMode == TunMode.VPN_SERVICE } ?: return@withLock
        Log.w(TAG, "VPN session ended by the system/service: ${event.javaClass.simpleName}")
        stopLocked()
        if (event is VpnTransportEvent.Failed) failure(profile, event.message)
    }

    /**
     * Swaps the VPN permission requester. BootCompletedReceiver binds a no-op requester
     * (background context can't launch the consent dialog); when MainActivity comes up it
     * swaps in the real activity-backed requester so a foreground connect() can prompt.
     */
    fun updatePermissionRequester(requester: VpnPermissionRequester) {
        vpn.updatePermissionRequester(requester)
    }

    companion object {
        private const val TAG = "EasyTierCoordinator"

        /** Upper bound for a whole pre-connect refresh, including validation. */
        private const val AUTO_REFRESH_BUDGET_MILLIS = 12_000L

        // Process-wide singleton: BootCompletedReceiver and MainActivity must share one
        // coordinator. Two instances would each run their own poll loops and transports
        // against the same global native instance / root daemon, so a stop() from the
        // activity would be overridden by the boot receiver's still-polling loop, leaving
        // the VPN service running with no way to disconnect it.
        @Volatile private var instance: EasyTierRuntimeCoordinator? = null

        @Synchronized
        fun getInstance(context: Context, permissionRequester: VpnPermissionRequester): EasyTierRuntimeCoordinator {
            val current = instance
            if (current != null) {
                // Adopt the caller's requester so a boot-created singleton can prompt
                // once the activity is foregrounded.
                current.updatePermissionRequester(permissionRequester)
                return current
            }
            return EasyTierRuntimeCoordinator(context.applicationContext, permissionRequester).also { instance = it }
        }
    }

    /**
     * Starts [profile], which is also the single start path used by the
     * ViewModel's Connect action and by [cc.ptoe.easytier.compose.boot.BootCompletedReceiver].
     *
     * A STARTING status with its first [ConnectionStage] is published before this
     * suspends, so the UI reacts at once. The work runs as a job in the
     * coordinator's scope (IO); [stop] cancels it instead of waiting for it.
     * Cancelling the caller only stops waiting, not the start.
     *
     * A profile imported from a URL is first re-read when its stored copy is
     * stale ([shouldAutoRefresh]); any refresh failure is silent and the stored
     * configuration is started as-is.
     */
    suspend fun start(profile: EasyTierProfile, globalSettings: GlobalSettings = GlobalSettings()): RuntimeStatus {
        val job = launchStart(profile, globalSettings)
        job.join()
        return if (job.isCancelled) mutableStatus.value else job.await()
    }

    /**
     * Same as [start] without waiting. Used by BootCompletedReceiver, whose 8 s
     * budget only abandons *waiting* for the result, never the start itself.
     */
    fun startDetached(profile: EasyTierProfile, globalSettings: GlobalSettings = GlobalSettings()): Job =
        launchStart(profile, globalSettings)

    private fun launchStart(profile: EasyTierProfile, globalSettings: GlobalSettings): Deferred<RuntimeStatus> {
        val refreshing = shouldAutoRefresh(profile, System.currentTimeMillis())
        // Immediate feedback, before any I/O or lock.
        publish(
            RuntimeStatus(
                RuntimeState.STARTING, profile.id, profile.tunMode, null, null, null,
                stage = if (refreshing) ConnectionStage.REFRESHING_FROM_LINK else ConnectionStage.PREPARING,
            ),
        )
        synchronized(startLock) {
            val previous = startJob
            val job = scope.async(start = CoroutineStart.LAZY) {
                previous?.cancelAndJoin()
                val refreshed = autoRefreshBeforeStart(profile, globalSettings)
                mutex.withLock { startLocked(refreshed, globalSettings) }
            }
            job.invokeOnCompletion {
                synchronized(startLock) { if (startJob === job) startJob = null }
            }
            startJob = job
            job.start()
            return job
        }
    }

    private suspend fun startLocked(profile: EasyTierProfile, globalSettings: GlobalSettings): RuntimeStatus {
        if (profile.isWebManaged) return startWebManagedLocked(profile, globalSettings)
        // Auto-fill hostname from the Android device name when the profile leaves it blank,
        // so peers see a recognizable identity without forcing the user to configure it.
        // Global overrides are merged on top afterwards; build/validate merge again
        // internally, which is idempotent.
        val effectiveProfile = globalSettings.mergeInto(profile.withDeviceHostnameIfBlank(context))
        val errors = ProfileValidator().validate(effectiveProfile, globalSettings)
        if (errors.isNotEmpty()) return failure(effectiveProfile, errors.values.first().resolve(context))
        val toml = TomlConfigBuilder.build(effectiveProfile, globalSettings)
        stopLocked(final = false)
        activeProfile = effectiveProfile
        publish(starting(effectiveProfile, ConnectionStage.STARTING_NETWORK))
        return when (effectiveProfile.tunMode) {
            // No TUN mode: run the EasyTier core with no TUN device at all, in
            // the app process. VpnService and RootTun are both skipped.
            TunMode.NO_TUN -> startNoTun(effectiveProfile, toml)
            TunMode.VPN_SERVICE -> startVpn(effectiveProfile, toml, globalSettings)
            TunMode.ROOT_TUN -> startRoot(effectiveProfile, toml, globalSettings)
        }
    }

    private fun starting(profile: EasyTierProfile, stage: ConnectionStage) =
        RuntimeStatus(RuntimeState.STARTING, profile.id, profile.tunMode, null, null, null, stage = stage)

    /** Publishes the "waiting for VPN permission" stage when the consent dialog is about to show. */
    private fun publishPermissionStageIfNeeded(profile: EasyTierProfile) {
        if (VpnService.prepare(context) != null) publish(starting(profile, ConnectionStage.REQUESTING_VPN_PERMISSION))
    }

    // --- Config-server (web-managed) sessions ------------------------------
    //
    // The core's config-server client owns connecting, reconnecting (1 s retry),
    // the heartbeat and applying the server's configs: it starts and stops the
    // network instances itself. Everything the app decides around it (wait
    // policy, offline cache, TUN attach, replacement and removal handling) lives
    // in WebManagedSession, which runs as webJob until Disconnect.

    private suspend fun startWebManagedLocked(profile: EasyTierProfile, globalSettings: GlobalSettings): RuntimeStatus {
        val effective = globalSettings.mergeInto(profile.withDeviceHostnameIfBlank(context))
        configServerUrlProblem(effective.configServerUrl)?.let { problem ->
            return failure(effective, context.getString(configServerUrlMessage(problem)))
        }
        // The core runs the config-server client in the app process; ROOT_TUN
        // runs EasyTier in the root daemon, which the client cannot manage.
        if (effective.tunMode == TunMode.ROOT_TUN) {
            return failure(effective, context.getString(R.string.error_web_managed_root_unsupported))
        }
        stopLocked(final = false)
        publish(starting(effective, ConnectionStage.PREPARING))
        if (effective.tunMode == TunMode.VPN_SERVICE) {
            // Consent first: the instance name is unknown until the server delivers one.
            publishPermissionStageIfNeeded(effective)
            vpn.preparePermission(effective)?.let { denied ->
                return failure(effective, denied.error ?: context.getString(R.string.error_vpn_permission_denied))
            }
        }
        activeProfile = effective
        val ports = SessionPorts(effective, globalSettings)
        val session = WebManagedSession(effective, ports)
        ports.owner = session
        webSession = session
        webJob = scope.launch {
            val end = session.run()
            // Tear down outside this job: stopLocked() joins it.
            scope.launch { onWebSessionEnded(session, effective, end) }
        }
        return mutableStatus.value
    }

    /** A session that ended by itself (no cache and no client, cached instance died): stop and report. */
    private suspend fun onWebSessionEnded(session: WebManagedSession, profile: EasyTierProfile, end: WebSessionEnd) =
        mutex.withLock {
            if (webSession !== session) return@withLock
            stopLocked(final = false)
            failure(profile, end.message ?: context.getString(end.messageRes ?: R.string.error_core_stopped))
        }

    /** The coordinator side of [WebSessionPorts]: JNI, the VPN transport and the profile cache. */
    private inner class SessionPorts(
        private val profile: EasyTierProfile,
        private val globalSettings: GlobalSettings,
    ) : WebSessionPorts {
        @Volatile var owner: WebManagedSession? = null

        override val bridge: WebConfigServerBridge get() = webBridge

        override fun now(): Long = System.currentTimeMillis()

        override suspend fun machineId(): String = profileRepository.machineId()

        override fun networkInfo(instanceName: String): NetworkInfo? =
            EasyTierJni.collectNetworkInfos(1)?.networkInfo(instanceName)

        override suspend fun persistCache(toml: String, syncedAt: Long) = persistWebCache(profile.id, toml, syncedAt)

        override suspend fun revokeCache(revokedAt: Long) = revokeWebCache(profile, revokedAt)

        override fun publish(status: RuntimeStatus) {
            // A stopped/replaced session must not overwrite STOPPING/STOPPED.
            val session = owner ?: return
            if (webSession !== session || mutableStatus.value.state == RuntimeState.STOPPING) return
            this@EasyTierRuntimeCoordinator.publish(status)
        }

        override suspend fun startCachedInstance(): CachedStartResult {
            val replay = when (val result = replayWebConfig(profile, globalSettings)) {
                is WebConfigReplay.Success -> result
                is WebConfigReplay.Failure -> return CachedStartResult.Failed(context.getString(result.messageRes))
            }
            val errors = ProfileValidator().validate(replay.profile, globalSettings)
            if (errors.isNotEmpty()) return CachedStartResult.Failed(errors.values.first().resolve(context))
            return try {
                if (EasyTierJni.runNetworkInstance(replay.toml) != 0) {
                    return CachedStartResult.Failed(nativeError(R.string.error_easytier_start_failed))
                }
                val status = when (profile.tunMode) {
                    TunMode.VPN_SERVICE -> vpn.start(replay.profile, replay.toml, globalSettings)
                    else -> RuntimeStatus(RuntimeState.RUNNING, profile.id, profile.tunMode, null, null, null)
                }
                if (status.state == RuntimeState.ERROR) {
                    CachedStartResult.Failed(status.error ?: context.getString(R.string.error_easytier_start_failed))
                } else {
                    CachedStartResult.Started(status)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                CachedStartResult.Failed(error.message ?: context.getString(R.string.error_easytier_start_failed))
            }
        }

        override fun attachTun(instanceName: String, tun: WebTunConfig) {
            vpn.startManaged(profile, instanceName, tun.enableMagicDns, tun.mtu, tun.manualRoutes)
        }

        override fun resetTun() = vpn.resetEstablishState()

        override fun establishTun(ipv4Cidr: String, peerRoutes: List<String>): RuntimeStatus =
            vpn.establishWhenResolved(profile, ipv4Cidr, peerRoutes)

        override suspend fun stopTun() = vpn.stop()

        override fun log(message: String) {
            Log.i(TAG, message)
        }
    }

    /**
     * One-shot config-server sync for the editor's "Sync now" action.
     *
     * Refused while a session is running; otherwise starts the core client, waits
     * with the same deadlines as Connect ([runWebConfigSync]), stops the client
     * again and returns the TOML or the reason it failed. Nothing is persisted
     * here: the caller decides whether the profile it belongs to is already stored.
     */
    suspend fun syncWebManagedConfig(profile: EasyTierProfile): WebSyncResult = scope.async {
        mutex.withLock {
            if (activeProfile != null) return@withLock WebSyncResult.Failure(R.string.error_web_sync_while_running)
            val effective = profile.withDeviceHostnameIfBlank(context)
            configServerUrlProblem(effective.configServerUrl)?.let { problem ->
                return@withLock WebSyncResult.Failure(configServerUrlMessage(problem))
            }
            runWebConfigSync(
                bridge = webBridge,
                url = effective.configServerUrl.orEmpty(),
                hostname = effective.hostname,
                machineId = profileRepository.machineId(),
                now = System::currentTimeMillis,
            ).also { result ->
                if (result is WebSyncResult.Failure && result.messageRes == R.string.error_web_device_blocked) {
                    revokeWebCache(profile, System.currentTimeMillis())
                }
            }
        }
    }.await()

    private suspend fun revokeWebCache(profile: EasyTierProfile, revokedAt: Long) {
        runCatching { profileRepository.revokeWebCache(profile.id, profile.configServerUrl, revokedAt) }
            .onFailure { Log.w(TAG, "could not delete the config-server cache: ${it.javaClass.simpleName}") }
    }

    /** Persists a successful sync; the cache is only ever written on success. */
    private suspend fun persistWebCache(profileId: String, toml: String, syncedAt: Long) {
        runCatching { profileRepository.saveWebCache(profileId, toml, syncedAt) }
            .onFailure { Log.w(TAG, "could not store the config-server cache: ${it.javaClass.simpleName}") }
    }

    /**
     * Publishes [status]. A stage only survives while STARTING (or RUNNING on a
     * cached configuration); an adopted web-managed instance keeps its web fields.
     */
    private fun publish(status: RuntimeStatus) {
        var value = status
        val adopted = adoptedWeb
        if (adopted != null && value.web == null && value.profileId == activeProfile?.id) value = value.copy(web = adopted)
        val keepStage = value.state == RuntimeState.STARTING ||
            (value.state == RuntimeState.RUNNING && value.stage == ConnectionStage.USING_CACHED)
        if (!keepStage && value.stage != null) value = value.copy(stage = null)
        mutableStatus.value = value
    }

    /**
     * Re-reads a stale URL-backed profile right before it is started and stores
     * the result. Returns [profile] unchanged on every failure (offline, HTTP
     * or parse error, config-server URL, invalid configuration), so a broken
     * source can never overwrite the stored configuration.
     */
    private suspend fun autoRefreshBeforeStart(profile: EasyTierProfile, globalSettings: GlobalSettings): EasyTierProfile {
        if (!shouldAutoRefresh(profile, System.currentTimeMillis())) return profile
        val now = System.currentTimeMillis()
        // The fetch blocks in HttpURLConnection, which cancellation cannot
        // interrupt: run it as its own job and only *await* it here, so a
        // Disconnect during the refresh returns at once (the result is dropped).
        val fetch = scope.async {
            autoRefreshProfile(
                profile = profile,
                nowMillis = now,
                load = { url ->
                    ProfileLinkSource.load(url, fetch = { uri ->
                        fetchConfigText(uri, AUTO_REFRESH_TIMEOUT_MILLIS.toInt())
                    })
                },
                // Same validation a normal start performs, on the effective
                // profile (global overrides + hostname auto-fill).
                validate = { candidate ->
                    ProfileValidator()
                        .validate(globalSettings.mergeInto(candidate.withDeviceHostnameIfBlank(context)), globalSettings)
                        .isEmpty()
                },
            )
        }
        // The budget only covers a hung DNS/parse; the HTTP timeouts above are
        // what normally bound a dead link. It is generous enough that a slow
        // but successful fetch is still applied.
        val result = try {
            withTimeoutOrNull(AUTO_REFRESH_BUDGET_MILLIS) { fetch.await() }
        } finally {
            if (!fetch.isCompleted) fetch.cancel()
        }
        return when (result) {
            null -> {
                Log.w(TAG, "auto-refresh timed out for ${sourceHost(profile.sourceUrl.orEmpty())}")
                profile
            }

            is AutoRefreshResult.Failure -> {
                Log.w(TAG, "auto-refresh failed for ${result.host}: ${result.reason}")
                profile
            }

            is AutoRefreshResult.Success -> {
                val refreshed = result.profile
                // A successful sync always moves sourceSyncedAt forward.
                if (refreshed != profile) {
                    runCatching { profileRepository.save(refreshed) }
                        .onFailure { Log.w(TAG, "could not store refreshed profile: ${it.javaClass.simpleName}") }
                }
                Log.i(TAG, "auto-refreshed profile from ${sourceHost(profile.sourceUrl.orEmpty())}")
                refreshed
            }
        }
    }

    /**
     * Disconnect. Cancels a pending start (refresh, waiting for the server)
     * instead of waiting for it, shows STOPPING at once and tears the session
     * down in the coordinator's scope, so cancelling the caller cannot leave it
     * half-stopped. Android's VPN is closed before this returns.
     */
    suspend fun stop(): RuntimeStatus {
        val pending = synchronized(startLock) { startJob.also { startJob = null } }
        pending?.cancel()
        val current = mutableStatus.value
        if (current.state == RuntimeState.STARTING || current.state == RuntimeState.RUNNING) {
            publish(current.copy(state = RuntimeState.STOPPING))
        }
        return scope.async {
            pending?.join()
            mutex.withLock { stopLocked() }
        }.await()
    }

    /**
     * Attempts to reconnect to a root daemon left running by a previous app process
     * (orphan process). If the daemon reports a running EasyTier instance, matches
     * its [profileId] against [profileLookup] and, on a match, takes over: sets the
     * active profile, publishes the daemon's status, and resumes polling. If the
     * profile no longer exists, stops the orphan so it doesn't linger.
     *
     * Safe to call on every app launch: it is a no-op when no daemon is running
     * (state STOPPED) and when the active transport is VPN_SERVICE.
     */
    suspend fun attachOrphanRoot(profileLookup: suspend (String) -> EasyTierProfile?) = scope.async {
        mutex.withLock { attachOrphanRootLocked(profileLookup) }
    }.await()

    private suspend fun attachOrphanRootLocked(profileLookup: suspend (String) -> EasyTierProfile?) {
        // Skip if a session is already active in this process.
        if (activeProfile != null) return
        val rootStatus = root.attach() ?: return
        val profileId = rootStatus.profileId
        val profile = if (profileId != null) profileLookup(profileId) else null
        if (profile == null) {
            // Profile was deleted while the app was gone — stop the orphan.
            root.stop()
            return
        }
        activeProfile = profile
        val status = root.adopt(rootStatus, profile)
        publish(status)
        if (status.state == RuntimeState.RUNNING || status.state == RuntimeState.STARTING) pollRoot()
    }

    /**
     * Attempts to adopt an EasyTier instance already running in-process (started by
     * BootCompletedReceiver in VPN_SERVICE or no_tun mode). Detects a running instance
     * via collectNetworkInfos, matches its profileId via [profileLookup], and resumes
     * polling without re-establishing the TUN/VPN interface.
     *
     * Safe to call on every app launch: it is a no-op when no in-process instance is
     * running (collectNetworkInfos returns null/empty) and when the active transport
     * is ROOT_TUN (handled by [attachOrphanRoot] instead, since the EasyTier core in
     * ROOT_TUN mode lives in the root daemon process, not in the app process).
     */
    suspend fun attachRunningInstance(
        globalSettings: GlobalSettings,
        profileLookup: suspend (String) -> EasyTierProfile?,
    ) = scope.async {
        mutex.withLock { attachRunningInstanceLocked(profileLookup) }
    }.await()

    private suspend fun attachRunningInstanceLocked(profileLookup: suspend (String) -> EasyTierProfile?) {
        if (activeProfile != null) return
        val raw = runCatching { EasyTierJni.collectNetworkInfos(1) }.getOrNull() ?: return
        val map = runCatching {
            Json.parseToJsonElement(raw).jsonObject["map"]?.jsonObject
        }.getOrNull() ?: return
        if (map.isEmpty()) return
        // Find the first running instance without an error.
        val entry = map.entries.firstOrNull { (_, value) ->
            val obj = value.jsonObject
            obj["error_msg"]?.jsonPrimitive?.content.isNullOrBlank()
        } ?: return
        val profileId = entry.key
        val profile = profileLookup(profileId) ?: run {
            // Instance running but profile deleted — release it so it doesn't linger.
            runCatching { EasyTierJni.retainNetworkInstance(null) }
            return
        }
        activeProfile = profile
        if (profile.isWebManaged) {
            // A web-managed instance found by profile id is the cached replay; no
            // config-server client runs for it.
            adoptedWeb = WebSessionStatus(
                serverState = WebServerState.DISCONNECTED,
                origin = WebConfigOrigin.CACHED,
                lastSyncedAt = profile.cachedAt,
            )
        }
        val info = raw.networkInfo(profileId)
        when (profile.tunMode) {
            // In-process no_tun adoption only applies to NO_TUN sessions.
            TunMode.NO_TUN -> {
                publish(
                    RuntimeStatus(
                        state = RuntimeState.RUNNING,
                        profileId = profile.id,
                        tunMode = profile.tunMode,
                        virtualIpv4 = info?.virtualIpv4,
                        tunDevice = null,
                        error = null,
                        peers = info?.peers.orEmpty(),
                        hostname = info?.hostname,
                        natType = info?.natType,
                    ),
                )
                pollNoTun()
            }
            TunMode.VPN_SERVICE -> {
                val status = vpn.adopt(profile, info?.virtualIpv4, info?.routes.orEmpty())
                publish(status)
                if (status.state == RuntimeState.RUNNING || status.state == RuntimeState.STARTING) pollVpn()
            }
            else -> {
                // ROOT_TUN should not reach here (EasyTier runs in the root daemon
                // process, not in-process). Clear state so attachOrphanRoot can handle it.
                activeProfile = null
                adoptedWeb = null
            }
        }
    }

    private suspend fun startVpn(
        profile: EasyTierProfile,
        toml: String,
        globalSettings: GlobalSettings,
    ): RuntimeStatus = try {
        EasyTierJni.retainNetworkInstance(null)
        require(EasyTierJni.runNetworkInstance(toml) == 0) { nativeError(R.string.error_easytier_start_failed) }
        publishPermissionStageIfNeeded(profile)
        vpn.start(profile, toml, globalSettings).also {
            publish(if (it.state == RuntimeState.STARTING) it.copy(stage = ConnectionStage.CREATING_VPN) else it)
            if (it.state == RuntimeState.STARTING || it.state == RuntimeState.RUNNING) pollVpn()
        }
    } catch (cancellation: CancellationException) {
        // Cancelled by stop() (or a newer start): activeProfile is already set, so
        // the stopLocked() that follows tears down whatever was started.
        throw cancellation
    } catch (error: Throwable) {
        vpn.stop()
        runCatching { EasyTierJni.retainNetworkInstance(null) }
        failure(profile, error.message ?: nativeError(R.string.error_easytier_start_failed))
    }

    private suspend fun startRoot(profile: EasyTierProfile, toml: String, globalSettings: GlobalSettings): RuntimeStatus {
        val status = root.start(profile, toml, globalSettings)
        publish(if (status.state == RuntimeState.STARTING) status.copy(stage = ConnectionStage.STARTING_NETWORK) else status)
        if (status.state == RuntimeState.RUNNING || status.state == RuntimeState.STARTING) pollRoot()
        return status
    }

    /**
     * no_tun path: start the EasyTier core only, with no VpnService/RootTun attached.
     * The core still publishes virtual_ipv4 / peers / hostname / natType via
     * collectNetworkInfos, so we poll those for UI updates — but never call
     * establishWhenResolved() or root.setTunFd(), leaving the system without a TUN.
     */
    private fun startNoTun(
        profile: EasyTierProfile,
        toml: String,
    ): RuntimeStatus = try {
        EasyTierJni.retainNetworkInstance(null)
        require(EasyTierJni.runNetworkInstance(toml) == 0) { nativeError(R.string.error_easytier_start_failed) }
        publish(RuntimeStatus(RuntimeState.RUNNING, profile.id, profile.tunMode, null, null, null))
        pollNoTun()
        mutableStatus.value
    } catch (error: Throwable) {
        runCatching { EasyTierJni.retainNetworkInstance(null) }
        failure(profile, error.message ?: nativeError(R.string.error_easytier_start_failed))
    }

    /**
     * Tears the current session down: poll loop, config-server session (its
     * latest configuration is cached first, then the client deletes the server's
     * instances), local instances, and Android's VPN. With [final] the result is
     * published as STOPPED; a start passes false and publishes its own stage.
     */
    private suspend fun stopLocked(final: Boolean = true): RuntimeStatus {
        // cancelAndJoin (instead of cancel) ensures the poll coroutine has fully
        // terminated before the VPN is stopped. Otherwise a late establishWhenResolved()
        // call could post a startForegroundService intent AFTER the stop, causing
        // EasyTierVpnService to be re-activated and leaving the system VPN up.
        pollJob?.cancelAndJoin()
        pollJob = null
        val session = webSession
        if (session != null) {
            webSession = null // drops the session's late publishes
            webJob?.cancelAndJoin()
            runCatching { session.captureOnStop() }
                .onFailure { Log.w(TAG, "could not capture the config-server configuration: ${it.javaClass.simpleName}") }
            runCatching { webBridge.stop() }
        }
        webJob = null
        adoptedWeb = null
        val profile = activeProfile
        when (profile?.tunMode) {
            // no_tun sessions started in-process (NO_TUN mode) release the
            // EasyTier instance here; ROOT_TUN sessions always live in the root
            // daemon and are stopped via root.stop() below.
            TunMode.NO_TUN -> {
                if (final) publish(mutableStatus.value.copy(state = RuntimeState.STOPPING))
                runCatching { EasyTierJni.retainNetworkInstance(null) }
            }
            TunMode.VPN_SERVICE -> {
                if (final) publish(mutableStatus.value.copy(state = RuntimeState.STOPPING))
                // Core first: the core does not own the fd (close_fd_on_drop(false)),
                // so it must be gone before the fd number is closed and reused.
                runCatching { EasyTierJni.retainNetworkInstance(null) }
                vpn.stop()
            }
            TunMode.ROOT_TUN -> root.stop()
            null -> Unit
        }
        activeProfile = null
        if (final) mutableStatus.value = RuntimeStatus.Stopped
        return RuntimeStatus.Stopped
    }

    private fun pollVpn() {
        pollJob?.cancel()
        val profile = activeProfile ?: return
        pollJob = scope.launch {
            val exitDetector = CoreExitDetector()
            while (mutableStatus.value.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING)) {
                // A null collect result (JNI threw) feeds the exit detector too:
                // silently skipping it previously left the VPN up forever when the
                // core was gone.
                val info = runCatching { EasyTierJni.collectNetworkInfos(1)?.networkInfo(profile.id) }
                    .onFailure { Log.w(TAG, "collectNetworkInfos failed: ${it.message}") }
                    .getOrNull()
                if (exitDetector.onPoll(info)) {
                    Log.w(TAG, "core for profile ${profile.id} is gone; tearing down VPN")
                    failure(profile, context.getString(R.string.error_core_stopped))
                    vpn.stop()
                    runCatching { EasyTierJni.retainNetworkInstance(null) }
                    return@launch
                }
                if (info != null) {
                    if (!info.error.isNullOrBlank()) {
                        failure(profile, info.error)
                        vpn.stop()
                        EasyTierJni.retainNetworkInstance(null)
                        return@launch
                    }
                    if (!info.virtualIpv4.isNullOrBlank()) {
                        val status = vpn.establishWhenResolved(profile, info.virtualIpv4, info.routes)
                        val stage = if (status.state == RuntimeState.STARTING) ConnectionStage.CREATING_VPN else null
                        publish(status.copy(peers = info.peers, hostname = info.hostname, natType = info.natType, stage = stage))
                    } else {
                        publish(mutableStatus.value.copy(hostname = info.hostname, natType = info.natType))
                    }
                    refreshWireGuardPortal(profile)
                }
                // STARTING polls faster to resolve the virtual IPv4 quickly; steady-state
                // peers/latency change slowly, so 5s is enough and cuts JNI + JSON overhead.
                delay(if (mutableStatus.value.state == RuntimeState.RUNNING) 5_000 else 2_000)
            }
        }
    }

    private fun pollRoot() {
        pollJob?.cancel()
        pollJob = scope.launch { root.status.collect { publish(it) } }
    }

    /**
     * Refreshes the WireGuard VPN portal info for profiles that configured one.
     * collectNetworkInfos does not include the portal client config, so it is
     * queried via VpnPortalRpc and attached to the current status. No-op when
     * the portal is not configured or not started yet (fetch returns null).
     */
    private fun refreshWireGuardPortal(profile: EasyTierProfile) {
        if (profile.vpnPortal == null) return
        if (mutableStatus.value.state != RuntimeState.RUNNING) return
        WireGuardPortalClient.fetch(profile.id)?.let { portal ->
            publish(mutableStatus.value.copy(wireguardPortal = portal))
        }
    }

    private fun pollNoTun() {
        pollJob?.cancel()
        val profile = activeProfile ?: return
        pollJob = scope.launch {
            val exitDetector = CoreExitDetector()
            while (mutableStatus.value.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING)) {
                val info = runCatching { EasyTierJni.collectNetworkInfos(1)?.networkInfo(profile.id) }
                    .onFailure { Log.w(TAG, "collectNetworkInfos failed: ${it.message}") }
                    .getOrNull()
                if (exitDetector.onPoll(info)) {
                    Log.w(TAG, "core for profile ${profile.id} is gone; clearing no-tun session")
                    failure(profile, context.getString(R.string.error_core_stopped))
                    runCatching { EasyTierJni.retainNetworkInstance(null) }
                    return@launch
                }
                // No TUN to establish: just surface runtime metadata for the UI.
                // EasyTier still assigns a virtual IPv4 even without a TUN device,
                // so propagate it (the poll only sets it when resolved, preserving
                // the previous value when collectNetworkInfos returns null).
                info?.let {
                    it.virtualIpv4?.let { ipv4 ->
                        publish(mutableStatus.value.copy(virtualIpv4 = ipv4))
                    }
                    publish(
                        mutableStatus.value.copy(
                            peers = it.peers,
                            hostname = it.hostname,
                            natType = it.natType,
                        ),
                    )
                    refreshWireGuardPortal(profile)
                }
                delay(5_000)
            }
        }
    }

    private fun failure(profile: EasyTierProfile, error: String): RuntimeStatus =
        RuntimeStatus(RuntimeState.ERROR, profile.id, profile.tunMode, null, null, error).also { publish(it) }

    private fun nativeError(@StringRes fallbackRes: Int) = EasyTierJni.getLastError() ?: context.getString(fallbackRes)
}
