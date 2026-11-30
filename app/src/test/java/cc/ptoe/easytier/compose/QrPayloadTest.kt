package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.core.QrPayload
import cc.ptoe.easytier.compose.core.classifyQrPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrPayloadTest {

    @Test
    fun `an EasyPlane invite is a config server`() {
        assertEquals(
            QrPayload.ConfigServer("wss://panel.example/token1234"),
            classifyQrPayload("  wss://panel.example/token1234\n"),
        )
        assertTrue(classifyQrPayload("udp://panel.example:22020/user") is QrPayload.ConfigServer)
    }

    @Test
    fun `a web url with a path is ambiguous and offers the websocket form`() {
        assertEquals(
            QrPayload.WebUrl("https://panel.example/token1234", "wss://panel.example/token1234"),
            classifyQrPayload("https://panel.example/token1234"),
        )
        assertEquals(
            "ws://panel.example/t",
            (classifyQrPayload("HTTP://panel.example/t") as QrPayload.WebUrl).configServerUrl,
        )
    }

    @Test
    fun `a web url without a token is a toml link`() {
        assertTrue(classifyQrPayload("https://example.com") is QrPayload.TomlLink)
        assertTrue(classifyQrPayload("https://example.com/") is QrPayload.TomlLink)
    }

    @Test
    fun `a share link is imported as such`() {
        assertTrue(classifyQrPayload("https://easytier.cn/comp_cfg?cfg=abc") is QrPayload.ShareLink)
    }

    @Test
    fun `other content is not recognized`() {
        listOf("", "hello", "wss://panel.example", "mailto:a@b.c", "WIFI:S:home;T:WPA;P:pw;;", "https:///x")
            .forEach { assertEquals(it, QrPayload.Unrecognized, classifyQrPayload(it)) }
    }
}
