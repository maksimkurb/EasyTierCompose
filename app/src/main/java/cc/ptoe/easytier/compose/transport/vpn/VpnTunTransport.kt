package cc.ptoe.easytier.compose.transport.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.util.Log
import cc.ptoe.easytier.compose.R
import androidx.core.content.ContextCompat
import cc.ptoe.easytier.compose.core.manualRoutesOrNull
import cc.ptoe.easytier.compose.core.selectVpnRoutes
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.transport.RuntimeTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Something the system or the VPN service did to a running VPN session. */
sealed interface VpnTransportEvent {
    /** Transport session the event belongs to; see [VpnTunTransport.isCurrent]. */
    val session: Long

    /** The user disconnected in Android settings, or another VPN app took over. */
    data class Revoked(override val session: Long) : VpnTransportEvent

    /** The service could not establish the interface or attach it to the core. */
    data class Failed(override val session: Long, val message: String) : VpnTransportEvent
}

class VpnTunTransport(
    private val context: Context,
    permissionRequester: VpnPermissionRequester,
) : RuntimeTransport {
    // @Volatile: the requester is swapped at runtime when the app moves from a
    // background (boot, no-op) to a foreground (MainActivity, consent dialog)
    // context, so a late start() from the boot receiver must see the latest one.
    @Volatile private var permissionRequester: VpnPermissionRequester = permissionRequester
    private val mutableStatus = MutableStateFlow(RuntimeStatus.Stopped)
    override val status: StateFlow<RuntimeStatus> = mutableStatus.asStateFlow()

    /** Replaces the permission requester (e.g. swap boot no-op for the activity one). */
    fun updatePermissionRequester(requester: VpnPermissionRequester) {
        permissionRequester = requester
    }

    // Guards against establishWhenResolved racing with stop(): once running flips to
    // false, no further startForegroundService intents are posted.
    @Volatile private var running: Boolean = false
    // Tracks the last established VPN state so we only re-establish when the address
    // or routes actually change, instead of re-calling startForegroundService every
    // 2 seconds from the poll loop.
    private var establishedIpv4Cidr: String? = null
    private var establishedRoutes: List<String> = emptyList()
    // MTU lives on the (effective) profile; cached at start() so the poll loop's
    // establishWhenResolved() calls can reuse it without threading settings through.
    private var activeMtu: Int = DEFAULT_MTU
    // EasyTier instance the TUN fd is attached to. Normally the profile id (the
    // app starts the instance itself); in config-server mode the core starts the
    // instance and its name comes from the server configuration.
    private var activeInstanceName: String? = null
    // Magic DNS is a device setting too: in config-server mode it comes from the
    // delivered configuration rather than from the local profile.
    @Volatile private var activeDns: Boolean = false
    // Manual routes of the active session: null = route peer proxy_cidrs,
    // otherwise exactly this list (possibly empty). See selectVpnRoutes.
    @Volatile private var activeManualRoutes: List<String>? = null
    // Transport session id (see VpnSessionLedger); 0 = none yet.
    @Volatile private var activeSession: Long = 0L

    /**
     * Revocations and service-side failures of the *current* session. Events of
     * an older session are dropped; a collector that may act late (e.g. after
     * waiting for a lock) must re-check [isCurrent] first.
     */
    val events: Flow<VpnTransportEvent> = VpnSessions.events.mapNotNull { event ->
        if (!running || event.session != activeSession) return@mapNotNull null
        when (event) {
            is VpnServiceEvent.Revoked -> VpnTransportEvent.Revoked(event.session)
            is VpnServiceEvent.Failed -> VpnTransportEvent.Failed(
                event.session,
                "${context.getString(R.string.error_vpn_establish_failed)}: ${event.reason}",
            )
        }
    }

    /** True while [event] still refers to the running session. */
    fun isCurrent(event: VpnTransportEvent): Boolean = running && event.session == activeSession

    override suspend fun start(profile: EasyTierProfile, toml: String, globalSettings: GlobalSettings): RuntimeStatus {
        running = true
        activeSession = VpnSessions.ledger.newSession()
        activeInstanceName = profile.id
        activeDns = profile.enableMagicDns
        activeManualRoutes = profile.manualRoutesOrNull
        activeMtu = profile.mtu
        establishedIpv4Cidr = null
        establishedRoutes = emptyList()
        val ipv4Cidr = profile.virtualIpv4?.takeIf { !profile.dhcp }
        val prepared = VpnService.prepare(context)
        if (prepared != null) {
            // Synchronously request VPN permission. In the foreground this launches
            // the system consent dialog via the injected requester; from a background
            // context (e.g. boot) the no-op requester returns false and we surface
            // an ERROR — the user must open the app once to grant permission.
            mutableStatus.value = RuntimeStatus(RuntimeState.STARTING, profile.id, profile.tunMode, null, null, null)
            val granted = requestPermission(prepared)
            if (!granted) {
                return RuntimeStatus(RuntimeState.ERROR, profile.id, profile.tunMode, null, null, context.getString(R.string.error_vpn_permission_denied))
                    .also { running = false; mutableStatus.value = it }
            }
        }
        return startPrepared(profile, ipv4Cidr)
    }

    /**
     * Adopts an already-running VPN session started by another coordinator instance
     * (e.g. BootCompletedReceiver). EasyTierVpnService FGS is already running with the
     * VPN interface established, so we restore [running] and the established address/
     * routes to prevent establishWhenResolved() from redundantly re-launching the FGS
     * with the same parameters. [routes] are the peer proxy_cidrs, as for
     * [establishWhenResolved].
     */
    fun adopt(profile: EasyTierProfile, ipv4Cidr: String?, routes: List<String>): RuntimeStatus {
        running = true
        // The service shares this process: take over the session of its open
        // tunnel so revocations of that tunnel reach us (stop() covers it anyway).
        activeSession = VpnSessions.openTunnel.value ?: VpnSessions.ledger.newSession()
        activeInstanceName = profile.id
        activeDns = profile.enableMagicDns
        activeManualRoutes = profile.manualRoutesOrNull
        activeMtu = profile.mtu
        establishedIpv4Cidr = ipv4Cidr
        establishedRoutes = selectVpnRoutes(ipv4Cidr, routes, activeManualRoutes, activeDns)
        val state = if (ipv4Cidr.isNullOrBlank()) RuntimeState.STARTING else RuntimeState.RUNNING
        val tunDevice = if (ipv4Cidr.isNullOrBlank()) null else context.getString(R.string.vpn_device_name)
        return RuntimeStatus(state, profile.id, profile.tunMode, ipv4Cidr, tunDevice, null)
            .also { mutableStatus.value = it }
    }

    /**
     * Requests VPN consent ahead of a config-server session, where the instance
     * name is unknown until the server delivers a configuration. Returns null
     * when consent is already granted, or an ERROR status when it was refused
     * (a background caller cannot show the system dialog).
     */
    suspend fun preparePermission(profile: EasyTierProfile): RuntimeStatus? {
        val prepared = VpnService.prepare(context) ?: return null
        mutableStatus.value = RuntimeStatus(RuntimeState.STARTING, profile.id, profile.tunMode, null, null, null)
        if (requestPermission(prepared)) return null
        running = false
        return RuntimeStatus(
            RuntimeState.ERROR,
            profile.id,
            profile.tunMode,
            null,
            null,
            context.getString(R.string.error_vpn_permission_denied),
        ).also { mutableStatus.value = it }
    }

    /**
     * Starts a TUN session for a core-managed instance (config-server mode).
     * The fd is attached once the instance's virtual IPv4 is resolved through
     * [establishWhenResolved]; [instanceName] is the core's instance name.
     * [manualRoutes] are the delivered manual routes (null = off, empty = none).
     */
    fun startManaged(
        profile: EasyTierProfile,
        instanceName: String,
        enableMagicDns: Boolean,
        mtu: Int,
        manualRoutes: List<String>? = null,
    ): RuntimeStatus {
        running = true
        activeSession = VpnSessions.ledger.newSession()
        activeInstanceName = instanceName
        activeDns = enableMagicDns
        activeManualRoutes = manualRoutes
        activeMtu = mtu
        establishedIpv4Cidr = null
        establishedRoutes = emptyList()
        return RuntimeStatus(RuntimeState.STARTING, profile.id, profile.tunMode, null, null, null)
            .also { mutableStatus.value = it }
    }

    /**
     * Forces the next [establishWhenResolved] call to recreate the TUN. Used
     * when the config-server replaces the managed instance (address or routes
     * may be unchanged, but the old fd belongs to the removed instance).
     */
    fun resetEstablishState() {
        establishedIpv4Cidr = null
        establishedRoutes = emptyList()
    }

    /**
     * Establishes (or re-establishes) the VPN once the virtual IPv4 is known.
     * [peerRoutes] are the peer-advertised proxy_cidrs; the installed set is
     * chosen by [selectVpnRoutes] (manual routes, own subnet, Magic DNS).
     */
    fun establishWhenResolved(profile: EasyTierProfile, ipv4Cidr: String, peerRoutes: List<String>): RuntimeStatus {
        if (!running) return mutableStatus.value
        val routes = selectVpnRoutes(ipv4Cidr, peerRoutes, activeManualRoutes, activeDns)
        // Only re-establish the VPN interface when the address or routes actually change,
        // avoiding redundant startForegroundService calls.
        if (ipv4Cidr == establishedIpv4Cidr && routes == establishedRoutes) {
            return mutableStatus.value
        }
        establishedIpv4Cidr = ipv4Cidr
        establishedRoutes = routes
        ContextCompat.startForegroundService(
            context,
            EasyTierVpnService.intent(
                context,
                session = activeSession,
                instanceName = activeInstanceName ?: profile.id,
                ipv4Cidr = ipv4Cidr,
                routes = routes,
                dns = activeDns,
                mtu = activeMtu,
            ),
        )
        return RuntimeStatus(RuntimeState.RUNNING, profile.id, profile.tunMode, ipv4Cidr, context.getString(R.string.vpn_device_name), null)
            .also { mutableStatus.value = it }
    }

    /**
     * Closes the tunnel of every session started so far and returns once the
     * service has released the fd (bounded by [STOP_TIMEOUT_MILLIS]).
     *
     * stopService() alone is not enough: the system keeps an established
     * VpnService bound, so onDestroy never runs and the fd stays open. The
     * service closes it itself on ACTION_STOP, which startService delivers after
     * any pending START. A START that has not been delivered yet finds its
     * session marked stopped and exits without establishing anything; a later
     * start() gets a newer session that this stop never touches.
     */
    override suspend fun stop() {
        running = false
        establishedIpv4Cidr = null
        establishedRoutes = emptyList()
        val stopThrough = VpnSessions.ledger.lastIssued()
        // Mark first: whatever the service processes from now on is already stale.
        VpnSessions.ledger.markStopped(stopThrough)
        // No live service instance: nothing is open, and a START still in flight
        // will see the mark (onCreate publishes the instance before any START runs).
        if (VpnSessions.service != null || VpnSessions.openTunnel.value != null) {
            requestServiceStop(stopThrough)
            val closed = withTimeoutOrNull(STOP_TIMEOUT_MILLIS) {
                VpnSessions.openTunnel.first { it == null || it > stopThrough }
            }
            if (closed == null) Log.w(TAG, "stop: the VPN service did not close the tunnel in time")
        }
        mutableStatus.value = RuntimeStatus.Stopped
    }

    private fun requestServiceStop(stopThrough: Long) {
        val delivered = try {
            context.startService(EasyTierVpnService.stopIntent(context, stopThrough)) != null
        } catch (e: IllegalStateException) {
            // Background start restrictions.
            Log.w(TAG, "stop: startService refused: ${e.message}")
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "stop: startService refused: ${e.message}")
            false
        }
        if (!delivered) {
            // Same process: stop the running instance directly on its main thread.
            mainHandler.post { VpnSessions.service?.stopFromApp(stopThrough) }
        }
    }

    /** The consent dialog is launched through an activity result launcher: always from Main. */
    private suspend fun requestPermission(intent: Intent): Boolean =
        withContext(Dispatchers.Main.immediate) { permissionRequester.request(intent) }

    private fun startPrepared(profile: EasyTierProfile, ipv4Cidr: String?): RuntimeStatus {
        if (ipv4Cidr == null) return RuntimeStatus(RuntimeState.STARTING, profile.id, profile.tunMode, null, null, null)
            .also { mutableStatus.value = it }
        return establishWhenResolved(profile, ipv4Cidr, emptyList())
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private companion object {
        const val TAG = "VpnTunTransport"
        const val DEFAULT_MTU = 1380
        const val STOP_TIMEOUT_MILLIS = 3_000L
    }
}
