package cc.ptoe.easytier.compose.core

import java.net.URI

/**
 * What a scanned QR code asks the app to do. The text may carry a config-server
 * token or a network secret, so it is never logged or echoed in error messages.
 */
internal sealed interface QrPayload {
    /** An EasyTier configuration share link, decoded on-device. */
    data class ShareLink(val link: String) : QrPayload

    /** An unambiguous config-server endpoint, e.g. EasyPlane's `wss://host/<token>`. */
    data class ConfigServer(val url: String) : QrPayload

    /**
     * A web URL with a path: it can be a TOML link or a config-server invite
     * written as `https://host/<token>`, and nothing in it tells which, so the
     * user picks. [configServerUrl] is the WebSocket form, the same rewrite
     * EasyPlane applies to its public URL.
     */
    data class WebUrl(val url: String, val configServerUrl: String) : QrPayload

    /** A web URL that cannot carry a config-server token: a TOML link. */
    data class TomlLink(val url: String) : QrPayload

    data object Unrecognized : QrPayload
}

internal fun classifyQrPayload(text: String): QrPayload {
    val value = text.trim()
    if (value.isEmpty()) return QrPayload.Unrecognized
    if (EasyTierWebLink.parse(value) != WebLinkResult.NotShareLink) return QrPayload.ShareLink(value)
    val uri = runCatching { URI(value) }.getOrNull() ?: return QrPayload.Unrecognized
    val scheme = uri.scheme?.lowercase() ?: return QrPayload.Unrecognized
    val socketScheme = when (scheme) {
        "https" -> "wss"
        "http" -> "ws"
        else -> null
    }
    if (socketScheme == null) {
        return if (configServerUrlProblem(value) == null) QrPayload.ConfigServer(value) else QrPayload.Unrecognized
    }
    if (uri.host.isNullOrBlank()) return QrPayload.Unrecognized
    return if (configServerUrlProblem(value) == null) {
        QrPayload.WebUrl(value, socketScheme + value.substring(scheme.length))
    } else {
        QrPayload.TomlLink(value)
    }
}
