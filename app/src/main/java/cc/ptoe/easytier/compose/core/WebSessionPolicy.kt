package cc.ptoe.easytier.compose.core

import androidx.annotation.StringRes
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.data.ConnectionStage
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.ProfileKind
import cc.ptoe.easytier.compose.data.WebServerState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Pure decision logic of a config-server (web-managed) session: how the core's
 * client status is classified, how long Connect waits for the server before it
 * starts the cached configuration, which stage is shown, and how server events
 * map onto the tunneled ("primary") instance. [WebManagedSession] drives these;
 * everything here is unit-tested without JNI.
 */

/** Timings of a web-managed session. Defaults are the production values. */
internal data class WebSessionTiming(
    /** Not registered (unreachable, failing, rejected): start the cache after this long. */
    val unregisteredCacheAfterMillis: Long = 12_000L,
    /**
     * Heartbeats accepted but no configuration yet: start the cache after this long.
     * EasyPlane pushes already-approved devices from its 15 s reconcile loop, plus up
     * to ~6 s for the push itself, so this must stay well above 21 s.
     */
    val registeredCacheAfterMillis: Long = 40_000L,
    /** Status refresh / wait-policy cadence while no network runs yet. */
    val waitTickMillis: Long = 1_000L,
    /** Poll cadence while a network is starting (resolving its address). */
    val startingPollMillis: Long = 2_000L,
    /** Poll cadence while a network runs. */
    val runningPollMillis: Long = 5_000L,
    /** A replaced instance (delete + run with the same id) is not judged dead for this long. */
    val replaceGraceMillis: Long = 20_000L,
    /** Delay before the single retry of an unreadable delivered configuration. */
    val tomlRetryDelayMillis: Long = 1_000L,
    /** While live, the instance configuration is re-read and re-cached this often. */
    val configRefreshMillis: Long = 30_000L,
    /** A heartbeat older than this no longer counts as "registered". */
    val heartbeatFreshMillis: Long = 15_000L,
)

// --- configServerClientStatus() --------------------------------------------

/** Parsed `EasyTierJni.configServerClientStatus()` JSON (patches/0003, shape in patches/README.md). */
internal data class ConfigServerClientStatus(
    val connected: Boolean,
    val secure: Boolean,
    val encrypted: Boolean,
    val lastHeartbeatOkMillis: Long?,
    val lastError: String?,
)

/** Null for null/blank/invalid input (no client, or a native library without patch 0003). */
internal fun parseConfigServerClientStatus(json: String?): ConfigServerClientStatus? {
    if (json.isNullOrBlank()) return null
    val obj = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
    fun bool(key: String) = (obj[key] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false
    val heartbeat = obj["last_heartbeat_ok_ms"]?.takeIf { it !is JsonNull }?.let {
        runCatching { it.jsonPrimitive.longOrNull }.getOrNull()
    }
    val error = obj["last_error"]?.takeIf { it !is JsonNull }?.let {
        runCatching { it.jsonPrimitive.content }.getOrNull()
    }?.takeIf { it.isNotBlank() }
    return ConfigServerClientStatus(
        connected = bool("connected"),
        secure = bool("secure"),
        encrypted = bool("encrypted"),
        lastHeartbeatOkMillis = heartbeat,
        lastError = error,
    )
}

/** Classified server state plus the (token-free) message to show next to it. */
internal data class ConfigServerHealth(
    val state: WebServerState,
    val message: String? = null,
    /** False when the native library has no status API: only "transport up" is known. */
    val detailed: Boolean = true,
) {
    /**
     * The server accepts this device. Without the status API a connected
     * transport is the best available signal and is treated the same way.
     */
    val heartbeatsAccepted: Boolean
        get() = state == WebServerState.REGISTERED || (!detailed && state == WebServerState.CONNECTED)

    /** The server or the TLS layer refused this device; retrying alone will not help. */
    val isRefusal: Boolean
        get() = state in REFUSALS

    private companion object {
        val REFUSALS = setOf(
            WebServerState.TLS_REJECTED,
            WebServerState.TOKEN_REJECTED,
            WebServerState.DEVICE_BLOCKED,
            WebServerState.REJECTED,
        )
    }
}

private const val HEARTBEAT_FAILED_PREFIX = "config-server heartbeat failed:"

/**
 * Classifies the core's client status.
 *
 * [status] null with a started client means an old native library (no
 * `configServerClientStatus`): fall back to the transport flag [legacyConnected].
 * [url] is used only to scrub the token from the message once more (the core
 * already removes it).
 */
internal fun classifyConfigServerHealth(
    status: ConfigServerClientStatus?,
    legacyConnected: Boolean,
    nowMillis: Long,
    clientFailed: Boolean = false,
    url: String? = null,
    heartbeatFreshMillis: Long = WebSessionTiming().heartbeatFreshMillis,
): ConfigServerHealth {
    if (clientFailed) return ConfigServerHealth(WebServerState.CLIENT_FAILED)
    if (status == null) {
        return ConfigServerHealth(
            if (legacyConnected) WebServerState.CONNECTED else WebServerState.CONNECTING,
            detailed = false,
        )
    }
    val error = status.lastError?.let { redactConfigServerToken(it, url) }
    if (error != null) {
        val lower = error.lowercase()
        val state = when {
            "tls certificate verification failed" in lower || "refusing insecure" in lower ->
                WebServerState.TLS_REJECTED
            lower.startsWith(HEARTBEAT_FAILED_PREFIX) -> when {
                "blocked" in lower -> WebServerState.DEVICE_BLOCKED
                "token" in lower || "invite" in lower || "machine_id" in lower -> WebServerState.TOKEN_REJECTED
                else -> WebServerState.REJECTED
            }
            "secure mode requires" in lower -> WebServerState.REJECTED
            status.connected -> WebServerState.CONNECTED
            else -> WebServerState.DISCONNECTED
        }
        return ConfigServerHealth(state, message = error)
    }
    val heartbeat = status.lastHeartbeatOkMillis
    val fresh = heartbeat != null && nowMillis - heartbeat <= heartbeatFreshMillis
    val state = when {
        status.connected && fresh -> WebServerState.REGISTERED
        status.connected -> WebServerState.CONNECTED
        else -> WebServerState.CONNECTING
    }
    return ConfigServerHealth(state)
}

/**
 * Removes the config-server token (last path segment of [url]) from [message].
 * Belt and braces: patch 0002/0003 already strip it in the core.
 */
internal fun redactConfigServerToken(message: String, url: String?): String {
    val token = url?.trim()?.substringAfterLast('/')?.substringBefore('?')?.substringBefore('#').orEmpty()
    if (token.length < 4) return message
    val decoded = runCatching { java.net.URLDecoder.decode(token, "UTF-8") }.getOrDefault(token)
    return message.replace(token, "<redacted>").replace(decoded, "<redacted>")
}

// --- Wait policy ------------------------------------------------------------

internal enum class WebWaitDecision { KEEP_WAITING, START_CACHE }

/**
 * Whether a session that has no configuration yet should keep waiting for the
 * server or start the cached configuration.
 *
 * * No usable cache: always keep waiting (the client keeps running, e.g. for a
 *   device that still needs approval) until the user cancels.
 * * Heartbeats accepted: the server is there and will push; wait
 *   [WebSessionTiming.registeredCacheAfterMillis].
 * * Anything else (connecting, unreachable, refused): wait
 *   [WebSessionTiming.unregisteredCacheAfterMillis].
 *
 * A configuration that arrives after the cache started still replaces it.
 */
internal fun webWaitDecision(
    elapsedMillis: Long,
    health: ConfigServerHealth,
    hasCache: Boolean,
    timing: WebSessionTiming = WebSessionTiming(),
): WebWaitDecision {
    if (!hasCache) return WebWaitDecision.KEEP_WAITING
    if (health.state == WebServerState.CLIENT_FAILED) return WebWaitDecision.START_CACHE
    val deadline = if (health.heartbeatsAccepted) timing.registeredCacheAfterMillis else timing.unregisteredCacheAfterMillis
    return if (elapsedMillis >= deadline) WebWaitDecision.START_CACHE else WebWaitDecision.KEEP_WAITING
}

/** Stage shown while a session waits for its first (or next) configuration. */
internal fun webWaitingStage(
    health: ConfigServerHealth,
    elapsedMillis: Long,
    primaryRemoved: Boolean = false,
    timing: WebSessionTiming = WebSessionTiming(),
): ConnectionStage = when {
    primaryRemoved -> ConnectionStage.REMOVED_BY_SERVER
    health.state == WebServerState.REGISTERED ->
        if (elapsedMillis >= timing.registeredCacheAfterMillis) ConnectionStage.WAITING_FOR_APPROVAL
        else ConnectionStage.WAITING_FOR_CONFIG
    else -> ConnectionStage.CONNECTING_TO_SERVER
}

/** Outcome of the editor's "Sync now" wait, evaluated on every tick. */
internal sealed interface WebSyncWait {
    data object KeepWaiting : WebSyncWait

    data class GiveUp(@param:StringRes val messageRes: Int, val detail: String?) : WebSyncWait
}

/**
 * "Sync now" uses the same deadlines as Connect with a cache: a refusing or
 * unreachable server gives up after the short wait, a registered one gets the
 * long wait, and the reason is reported.
 */
internal fun webSyncWaitDecision(
    elapsedMillis: Long,
    health: ConfigServerHealth,
    timing: WebSessionTiming = WebSessionTiming(),
): WebSyncWait = when (webWaitDecision(elapsedMillis, health, hasCache = true, timing)) {
    WebWaitDecision.KEEP_WAITING -> WebSyncWait.KeepWaiting
    WebWaitDecision.START_CACHE -> WebSyncWait.GiveUp(webServerProblemMessage(health), health.message)
}

/** User-facing reason for a config-server attempt that produced no configuration. */
@StringRes
internal fun webServerProblemMessage(health: ConfigServerHealth): Int = when (health.state) {
    WebServerState.TLS_REJECTED -> R.string.error_web_tls_rejected
    WebServerState.TOKEN_REJECTED -> R.string.error_web_token_rejected
    WebServerState.DEVICE_BLOCKED -> R.string.error_web_device_blocked
    WebServerState.REJECTED -> R.string.error_web_rejected
    WebServerState.CLIENT_FAILED -> R.string.error_web_start_failed
    WebServerState.REGISTERED -> R.string.error_web_sync_no_config
    WebServerState.CONNECTED ->
        if (health.detailed) R.string.error_web_sync_unreachable else R.string.error_web_sync_no_config
    WebServerState.CONNECTING, WebServerState.DISCONNECTED -> R.string.error_web_sync_unreachable
}

// --- Server instances --------------------------------------------------------

/** What an event meant for the tunneled network. */
internal enum class WebInstanceRole {
    /** First configuration, a replacement of the primary, or a successor after the primary was removed. */
    PRIMARY,

    /** Another network delivered by the same server (not tunneled). */
    EXTRA,

    /** The server deleted the tunneled network. */
    PRIMARY_REMOVED,

    /** A removal of something that is not the primary. */
    OTHER_REMOVED,
}

/**
 * Tracks which server instance the device tunnels. Instances are keyed by the
 * core's `instance_id` (deterministic per network and device in EasyPlane), so
 * a rename keeps the primary; the name is only used for JNI calls. Events
 * without an id fall back to the name.
 */
internal class WebInstanceTracker {
    var primaryKey: String? = null
        private set
    var primaryName: String? = null
        private set
    var primaryRemoved: Boolean = false
        private set
    private val extras = linkedMapOf<String, String>()

    val extraCount: Int get() = extras.size

    /** Names of every live server instance (primary first), for retainOnly. */
    val liveNames: List<String>
        get() = listOfNotNull(primaryName.takeIf { !primaryRemoved }) + extras.values

    fun onApplied(instanceId: String, instanceName: String): WebInstanceRole {
        val key = instanceId.ifEmpty { instanceName }
        val primary = primaryKey
        return if (primary == null || primary == key || primaryRemoved) {
            extras.remove(key)
            primaryKey = key
            primaryName = instanceName
            primaryRemoved = false
            WebInstanceRole.PRIMARY
        } else {
            extras[key] = instanceName
            WebInstanceRole.EXTRA
        }
    }

    fun onRemoved(instanceId: String, instanceName: String): WebInstanceRole {
        val key = instanceId.ifEmpty { instanceName }
        return if (key == primaryKey && !primaryRemoved) {
            primaryRemoved = true
            WebInstanceRole.PRIMARY_REMOVED
        } else {
            extras.remove(key)
            WebInstanceRole.OTHER_REMOVED
        }
    }
}

// --- Cache vs. editor saves -------------------------------------------------

/**
 * The profile to store when [incoming] (e.g. an editor draft opened earlier)
 * replaces [stored]. A config-server cache written meanwhile by a session or a
 * sync is newer than the draft's copy: it is kept as long as both still point
 * at the same server URL. A changed URL takes the draft's cache (normally none).
 */
internal fun preserveNewerWebCache(incoming: EasyTierProfile, stored: EasyTierProfile?): EasyTierProfile {
    if (stored == null || stored.id != incoming.id) return incoming
    if (incoming.kind != ProfileKind.WEB_MANAGED || stored.kind != ProfileKind.WEB_MANAGED) return incoming
    if (incoming.configServerUrl?.trim() != stored.configServerUrl?.trim()) return incoming
    val revokedAt = stored.cacheRevokedAt
    if (revokedAt != null) {
        val incomingIsOlder = (incoming.cachedAt ?: 0L) <= revokedAt
        if (incomingIsOlder && stored.cachedToml.isNullOrBlank()) {
            return incoming.copy(cachedToml = null, cachedAt = null, cacheRevokedAt = revokedAt)
        }
    }
    val storedAt = stored.cachedAt ?: return incoming
    if (stored.cachedToml.isNullOrBlank()) return incoming
    val incomingAt = incoming.cachedAt
    return if (incomingAt == null || incoming.cachedToml.isNullOrBlank() || storedAt > incomingAt) {
        incoming.copy(cachedToml = stored.cachedToml, cachedAt = storedAt)
    } else {
        incoming
    }
}
