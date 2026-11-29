package cc.ptoe.easytier.compose.transport.vpn

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Session bookkeeping shared by [VpnTunTransport] and [EasyTierVpnService].
 *
 * Every transport session (start / startManaged / adopt) gets an increasing id
 * and every START intent carries it. A stop marks all sessions up to the last
 * issued id as stopped *before* anything is sent to the service, so:
 * - a START that is still queued for a stopped session only satisfies the
 *   startForeground contract and exits (no ForegroundServiceDidNotStartInTime,
 *   no tunnel);
 * - a later session (higher id) is never affected by an older stop.
 *
 * Pure and synchronized so it can be unit-tested without Android.
 */
internal class VpnSessionLedger {
    private var lastIssued = 0L
    private var stoppedThrough = 0L

    @Synchronized
    fun newSession(): Long = ++lastIssued

    @Synchronized
    fun lastIssued(): Long = lastIssued

    /** Marks every session up to and including [session] as stopped. */
    @Synchronized
    fun markStopped(session: Long) {
        if (session > stoppedThrough) stoppedThrough = session
    }

    @Synchronized
    fun isStopped(session: Long): Boolean = session <= stoppedThrough

    /** Whether a STOP covering sessions up to [stopThrough] must close the tunnel of [openSession]. */
    fun shouldClose(openSession: Long?, stopThrough: Long): Boolean =
        openSession != null && openSession <= stopThrough
}

/** Service-side signals for one transport session. */
internal sealed interface VpnServiceEvent {
    val session: Long

    /** The system revoked the VPN (Settings, another VPN app took over). */
    data class Revoked(override val session: Long) : VpnServiceEvent

    /** The service could not establish the interface or attach it to the core. */
    data class Failed(override val session: Long, val reason: String) : VpnServiceEvent
}

/** Process-wide state: the service and the transport always share the app process. */
internal object VpnSessions {
    val ledger = VpnSessionLedger()

    /** Session id of the tunnel that is currently open, null when no fd is held. */
    val openTunnel = MutableStateFlow<Long?>(null)

    val events = MutableSharedFlow<VpnServiceEvent>(extraBufferCapacity = 16)

    /** The live service instance (between onCreate and onDestroy), for the in-process stop fallback. */
    @Volatile var service: EasyTierVpnService? = null
}
