package cc.ptoe.easytier.compose.transport.vpn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import cc.ptoe.easytier.compose.MainActivity
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.core.EasyTierJni
import cc.ptoe.easytier.compose.core.MAGIC_DNS_ADDRESS

/**
 * Holds the VpnService interface for one transport session at a time.
 *
 * While a tunnel is established the system keeps this service bound, so
 * `stopService()` alone never reaches onDestroy and the fd stays open. The
 * tunnel is therefore always closed from inside the service: [ACTION_STOP]
 * (delivered with startService, i.e. ordered after any pending START) or the
 * in-process [stopFromApp] fallback. All of it runs on the main thread.
 */
class EasyTierVpnService : VpnService() {
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunnelSession: Long? = null
    private var lastStartId: Int = 0

    override fun onCreate() {
        super.onCreate()
        VpnSessions.service = this
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.vpn_notification_channel), NotificationManager.IMPORTANCE_LOW))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_STOP -> handleStop(intent.getLongExtra(EXTRA_SESSION, Long.MAX_VALUE), startId)
            ACTION_START -> handleStart(intent, startId)
            else -> {
                // Null intent or the system's SERVICE_INTERFACE (always-on): sessions
                // are only started by the app, never on the system's behalf.
                Log.w(TAG, "onStartCommand: ignoring action=${intent?.action}")
                finishIfIdle(startId)
            }
        }
        return Service.START_NOT_STICKY
    }

    private fun handleStart(command: Intent, startId: Int) {
        // Every START was posted with startForegroundService: satisfy the contract
        // first, even when the session is already stopped, so the system never
        // raises ForegroundServiceDidNotStartInTime.
        startForegroundCompat()
        val session = command.getLongExtra(EXTRA_SESSION, NO_SESSION)
        if (session == NO_SESSION) return fail(session, "missing session", startId)
        if (VpnSessions.ledger.isStopped(session)) {
            Log.i(TAG, "handleStart: session $session already stopped, skipping")
            return finishIfIdle(startId)
        }
        val instanceName = command.getStringExtra(EXTRA_INSTANCE_NAME) ?: return fail(session, "missing instance name", startId)
        val ipv4Cidr = command.getStringExtra(EXTRA_IPV4_CIDR) ?: return fail(session, "missing ipv4 cidr", startId)
        val routes: Array<String> = command.getStringArrayExtra(EXTRA_ROUTES)?.map { it }.orEmpty().toTypedArray()
        val dns = command.getBooleanExtra(EXTRA_DNS, false)
        val mtu = command.getIntExtra(EXTRA_MTU, 1380)
        Log.i(TAG, "handleStart: session=$session instance=$instanceName cidr=$ipv4Cidr routes=${routes.size} dns=$dns mtu=$mtu")
        // Replacing a tunnel (address/routes changed, or a new session took over).
        // The open-tunnel flow is only updated once the outcome is known, so a
        // concurrent stop() never sees a transient "closed" for a tunnel about to reopen.
        closeInterface()
        val pfd = try {
            createInterface(ipv4Cidr, routes, dns, mtu)
        } catch (e: Exception) {
            Log.e(TAG, "createInterface failed: ${e.message}", e)
            return fail(session, "createInterface: ${e.message}", startId)
        }
        val result = runCatching { EasyTierJni.setTunFd(instanceName, pfd.fd) }.getOrElse { -1 }
        if (result != 0) {
            Log.e(TAG, "setTunFd failed: result=$result")
            runCatching { pfd.close() }
            return fail(session, "setTunFd=$result", startId)
        }
        vpnInterface = pfd
        tunnelSession = session
        // A stop() may have marked this session while the interface was being built:
        // honour it now rather than leaving a tunnel nobody owns.
        if (VpnSessions.ledger.isStopped(session)) {
            Log.i(TAG, "handleStart: session $session stopped while establishing")
            closeTunnel()
            return finishIfIdle(startId)
        }
        VpnSessions.openTunnel.value = session
        Log.i(TAG, "handleStart: success, session=$session fd=${pfd.fd}")
    }

    private fun handleStop(stopThrough: Long, startId: Int) {
        VpnSessions.ledger.markStopped(stopThrough)
        if (VpnSessions.ledger.shouldClose(tunnelSession, stopThrough)) {
            Log.i(TAG, "handleStop: closing session $tunnelSession (stop through $stopThrough)")
            closeTunnel()
        }
        finishIfIdle(startId)
    }

    /** In-process fallback for when startService(STOP) is refused. Main thread only. */
    internal fun stopFromApp(stopThrough: Long) = handleStop(stopThrough, lastStartId)

    /** A failure on the service side: clean up fully and tell the app. */
    private fun fail(session: Long, reason: String, startId: Int) {
        Log.w(TAG, "fail: session=$session $reason")
        closeTunnel()
        if (session != NO_SESSION) VpnSessions.events.tryEmit(VpnServiceEvent.Failed(session, reason))
        finishIfIdle(startId)
    }

    /**
     * Drops the foreground notification and stops the service unless it still
     * holds a tunnel. stopSelf(startId) is a no-op when a newer start request
     * (a new session) is already queued, so that one is never killed.
     */
    private fun finishIfIdle(startId: Int) {
        if (vpnInterface != null) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun startForegroundCompat() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), type)
    }

    // The default implementation calls stopSelf(), which could also drop a start
    // request of a newer session; finishIfIdle(lastStartId) is equivalent otherwise.
    @Suppress("MissingSuperCall")
    override fun onRevoke() {
        val session = tunnelSession
        Log.w(TAG, "onRevoke: session=$session")
        closeTunnel()
        if (session != null) {
            // Ignore any START still in flight for the revoked session.
            VpnSessions.ledger.markStopped(session)
            VpnSessions.events.tryEmit(VpnServiceEvent.Revoked(session))
        }
        finishIfIdle(lastStartId)
    }

    override fun onDestroy() {
        closeTunnel()
        if (VpnSessions.service === this) VpnSessions.service = null
        super.onDestroy()
    }

    private fun createInterface(ipv4Cidr: String, routes: Array<String>, dns: Boolean, mtu: Int): ParcelFileDescriptor {
        val (address, prefix) = ipv4Cidr.parseCidr()
        val builder = Builder()
            .setSession(getString(R.string.vpn_session_name))
            .setBlocking(false)
            .setMtu(mtu)
            .addAddress(address, prefix)
            .addAddress("fd00::1", 128)
        // Add routes defensively: a single malformed/unexpected CIDR must not abort
        // the whole VPN establishment — that would leave the user with a connected
        // EasyTier but no TUN interface, manifesting as silent timeouts.
        var added = 0
        for (route in routes) {
            try {
                val (routeAddress, routePrefix) = route.parseCidr()
                builder.addRoute(routeAddress, routePrefix)
                added++
            } catch (e: Exception) {
                Log.w(TAG, "createInterface: skipping invalid route '$route': ${e.message}")
            }
        }
        // The resolver route (MAGIC_DNS_ROUTE) is part of [routes] when dns is on.
        if (dns) builder.addDnsServer(MAGIC_DNS_ADDRESS)
        builder.addDisallowedApplication(packageName)
        Log.i(TAG, "createInterface: cidr=$ipv4Cidr mtu=$mtu routes=${routes.size} added=$added dns=$dns")
        return builder.establish() ?: error(getString(R.string.error_vpn_establish_failed))
    }

    /** Closes the fd without publishing (used right before a replacement). */
    private fun closeInterface() {
        vpnInterface?.let { runCatching { it.close() } }
        vpnInterface = null
        tunnelSession = null
    }

    private fun closeTunnel() {
        closeInterface()
        VpnSessions.openTunnel.value = null
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(getString(R.string.vpn_notification_title))
        .setContentText(getString(R.string.vpn_notification_text))
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    private fun String.parseCidr(): Pair<String, Int> {
        val values = split('/', limit = 2)
        require(values.size == 2) { "Invalid CIDR: $this" }
        return values[0] to values[1].toInt()
    }

    companion object {
        private const val TAG = "EasyTierVpnService"
        const val ACTION_START = "cc.ptoe.easytier.compose.VPN_START"
        const val ACTION_STOP = "cc.ptoe.easytier.compose.VPN_STOP"
        const val EXTRA_SESSION = "cc.ptoe.easytier.compose.SESSION"
        const val EXTRA_INSTANCE_NAME = "cc.ptoe.easytier.compose.INSTANCE_NAME"
        const val EXTRA_IPV4_CIDR = "cc.ptoe.easytier.compose.IPV4_CIDR"
        const val EXTRA_ROUTES = "cc.ptoe.easytier.compose.ROUTES"
        const val EXTRA_DNS = "cc.ptoe.easytier.compose.DNS"
        const val EXTRA_MTU = "cc.ptoe.easytier.compose.MTU"
        private const val NO_SESSION = -1L
        private const val CHANNEL_ID = "easytier_vpn"
        private const val NOTIFICATION_ID = 1001

        fun intent(
            context: Context,
            session: Long,
            instanceName: String,
            ipv4Cidr: String,
            routes: List<String>,
            dns: Boolean,
            mtu: Int,
        ) = Intent(context, EasyTierVpnService::class.java)
            .setAction(ACTION_START)
            .putExtra(EXTRA_SESSION, session)
            .putExtra(EXTRA_INSTANCE_NAME, instanceName)
            .putExtra(EXTRA_IPV4_CIDR, ipv4Cidr)
            .putExtra(EXTRA_ROUTES, routes.toTypedArray())
            .putExtra(EXTRA_DNS, dns)
            .putExtra(EXTRA_MTU, mtu)

        /** Closes every tunnel of a session up to [stopThrough]; newer sessions are untouched. */
        fun stopIntent(context: Context, stopThrough: Long) = Intent(context, EasyTierVpnService::class.java)
            .setAction(ACTION_STOP)
            .putExtra(EXTRA_SESSION, stopThrough)
    }
}
