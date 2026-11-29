package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.core.MAX_CONFIG_BYTES
import cc.ptoe.easytier.compose.core.fetchConfigText
import cc.ptoe.easytier.compose.core.readLimitedConfigText
import cc.ptoe.easytier.compose.core.resolveRedirect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

class ConfigTextReaderTest {

    @Test
    fun `decodes utf 16 little endian with bom`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "hello".toByteArray(Charsets.UTF_16LE)
        val result = readLimitedConfigText(ByteArrayInputStream(bytes))
        assertEquals("hello", result.text)
        assertFalse(result.tooLarge)
    }

    @Test
    fun `decodes utf 8 with bom and strips nul bytes`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "a\u0000b".toByteArray(Charsets.UTF_8)
        val result = readLimitedConfigText(ByteArrayInputStream(bytes))
        assertEquals("ab", result.text)
        assertFalse(result.tooLarge)
    }

    @Test
    fun `follows redirects itself and keeps https`() {
        val server = FakeServer(
            "https://example.com/a" to Reply(302, location = "/b"),
            "https://example.com/b" to Reply(308, location = "https://other.example/c"),
            "https://other.example/c" to Reply(200, body = "dhcp = true"),
        )

        val result = fetchConfigText(URI("https://example.com/a"), open = server::open)

        assertEquals("dhcp = true", result.text)
        assertEquals(
            listOf("https://example.com/a", "https://example.com/b", "https://other.example/c"),
            server.requested,
        )
        assertTrue(server.connections.all { !it.instanceFollowRedirects && it.disconnected })
    }

    @Test
    fun `never requests an http target of an https redirect`() {
        listOf(301, 302, 303, 307, 308).forEach { code ->
            val server = FakeServer(
                "https://example.com/token" to Reply(code, location = "http://example.com/token"),
            )

            val error = assertThrows(IllegalStateException::class.java) {
                fetchConfigText(URI("https://example.com/token"), open = server::open)
            }

            assertEquals("Refusing a redirect from HTTPS to HTTP", error.message)
            assertEquals(listOf("https://example.com/token"), server.requested)
        }
    }

    @Test
    fun `an upgraded request cannot be downgraded again`() {
        val server = FakeServer(
            "http://example.com/a" to Reply(302, location = "https://example.com/b"),
            "https://example.com/b" to Reply(302, location = "HTTP://example.com/c"),
        )

        assertThrows(IllegalStateException::class.java) {
            fetchConfigText(URI("http://example.com/a"), open = server::open)
        }
        assertEquals(listOf("http://example.com/a", "https://example.com/b"), server.requested)
    }

    @Test
    fun `rejects unusable redirect locations without echoing them`() {
        val from = URL("https://example.com/secret-token")
        listOf(null, "", "ws://example.com/secret-token", "wss://example.com/secret-token", "file:///etc/hosts")
            .forEach { location ->
                val error = assertThrows(IllegalStateException::class.java) { resolveRedirect(from, location) }
                assertFalse(error.message.orEmpty().contains("secret-token"))
            }
    }

    @Test
    fun `stops after too many redirects`() {
        val server = FakeServer("https://example.com/loop" to Reply(302, location = "/loop"))

        val error = assertThrows(IllegalStateException::class.java) {
            fetchConfigText(URI("https://example.com/loop"), open = server::open)
        }

        assertEquals("Too many redirects", error.message)
        assertEquals(6, server.requested.size)
    }

    @Test
    fun `reports an http error status`() {
        val server = FakeServer("https://example.com/missing" to Reply(404))

        val error = assertThrows(IllegalStateException::class.java) {
            fetchConfigText(URI("https://example.com/missing"), open = server::open)
        }

        assertEquals("HTTP 404", error.message)
    }

    private data class Reply(val code: Int, val location: String? = null, val body: String = "")

    private class FakeServer(vararg replies: Pair<String, Reply>) {
        private val replies = replies.toMap()
        val connections = mutableListOf<FakeConnection>()
        val requested: List<String> get() = connections.map { it.url.toString() }

        fun open(url: URL): HttpURLConnection =
            FakeConnection(url, replies.getValue(url.toString())).also(connections::add)
    }

    private class FakeConnection(url: URL, private val reply: Reply) : HttpURLConnection(url) {
        var disconnected = false

        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() {
            disconnected = true
        }

        override fun getResponseCode() = reply.code
        override fun getHeaderField(name: String?) = reply.location.takeIf { name == "Location" }
        override fun getInputStream() = ByteArrayInputStream(reply.body.toByteArray())
    }

    @Test
    fun `reports documents above the size limit`() {
        val result = readLimitedConfigText(ByteArrayInputStream(ByteArray(MAX_CONFIG_BYTES + 1) { 'a'.code.toByte() }))
        assertTrue(result.tooLarge)
        assertEquals(MAX_CONFIG_BYTES, result.text.length)
    }
}
