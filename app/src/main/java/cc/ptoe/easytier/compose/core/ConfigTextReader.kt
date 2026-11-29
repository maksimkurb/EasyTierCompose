package cc.ptoe.easytier.compose.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URI
import java.net.URL
import java.nio.charset.Charset

/** A configuration document read from the network or a content provider. */
internal data class ConfigText(val text: String, val tooLarge: Boolean)

internal const val MAX_CONFIG_BYTES = 1_048_576
internal const val DEFAULT_CONFIG_TIMEOUT_MILLIS = 10_000

private const val MAX_REDIRECTS = 5
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

/**
 * Fetches a configuration over HTTP(S) on the calling thread (callers run this
 * on Dispatchers.IO). Only the URL the profile carries and its redirect targets
 * are requested: no automatic retries, at most [MAX_REDIRECTS] redirects (see
 * [resolveRedirect]), and the body is capped at [MAX_CONFIG_BYTES].
 *
 * [timeoutMillis] bounds both connect and read; the automatic pre-connect
 * refresh uses a shorter value so Connect is not delayed when offline.
 */
internal fun fetchConfigText(
    uri: URI,
    timeoutMillis: Int = DEFAULT_CONFIG_TIMEOUT_MILLIS,
    open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
): ConfigText {
    var url = uri.toURL()
    repeat(MAX_REDIRECTS + 1) {
        val connection = open(url).apply {
            connectTimeout = timeoutMillis
            readTimeout = timeoutMillis
            // Redirects are followed here so the scheme rule does not depend on
            // what the platform's HttpURLConnection implementation does.
            instanceFollowRedirects = false
        }
        try {
            val code = connection.responseCode
            if (code in 200..299) return readLimitedConfigText(connection.inputStream)
            if (code !in REDIRECT_CODES) error("HTTP $code")
            url = resolveRedirect(url, connection.getHeaderField("Location"))
        } finally {
            connection.disconnect()
        }
    }
    error("Too many redirects")
}

/**
 * Target of a redirect from [from]. Only HTTP(S) targets are followed, and an
 * HTTPS request is never downgraded to HTTP. Error messages leave the URLs out:
 * they may carry credentials.
 */
internal fun resolveRedirect(from: URL, location: String?): URL {
    if (location.isNullOrBlank()) error("Redirect without a location")
    val target = try {
        URL(from, location)
    } catch (_: MalformedURLException) {
        error("Invalid redirect location")
    }
    val scheme = target.protocol.lowercase()
    if (scheme != "https" && scheme != "http") error("Invalid redirect location")
    if (from.protocol.equals("https", ignoreCase = true) && scheme != "https") {
        error("Refusing a redirect from HTTPS to HTTP")
    }
    return target
}

/**
 * Reads at most [MAX_CONFIG_BYTES] bytes, decoding the content by its byte
 * order mark. Config files saved as UTF-16 (e.g. from Windows Notepad) would
 * otherwise decode as UTF-8 with a NUL interleaved per character, which TOML
 * rejects ("Unexpected \u0000").
 */
internal fun readLimitedConfigText(stream: InputStream): ConfigText {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (bytes.size() < MAX_CONFIG_BYTES) {
        val read = stream.read(buffer)
        if (read <= 0) break
        val room = MAX_CONFIG_BYTES - bytes.size()
        bytes.write(buffer, 0, minOf(read, room))
    }
    val tooLarge = stream.read() != -1
    return ConfigText(decodeConfigBytes(bytes.toByteArray()), tooLarge)
}

private fun decodeConfigBytes(content: ByteArray): String {
    val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
    val utf16BeBom = byteArrayOf(0xFE.toByte(), 0xFF.toByte())
    val body: ByteArray
    val charset: Charset
    when {
        content.startsWith(utf16LeBom) -> {
            body = content.copyOfRange(2, content.size)
            charset = Charsets.UTF_16LE
        }

        content.startsWith(utf16BeBom) -> {
            body = content.copyOfRange(2, content.size)
            charset = Charsets.UTF_16BE
        }

        content.startsWith(utf8Bom) -> {
            body = content.copyOfRange(3, content.size)
            charset = Charsets.UTF_8
        }

        else -> {
            body = content
            charset = Charsets.UTF_8
        }
    }
    // NUL defense: stray padding, or UTF-16 misread as UTF-8 by a BOM-less path.
    return String(body, charset).replace("\u0000", "")
}

private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
    if (size < prefix.size) return false
    for (i in prefix.indices) {
        if (this[i] != prefix[i]) return false
    }
    return true
}
