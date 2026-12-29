package me.rerere.rikkahub.data.st.runtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress

class TavernProxySecurityTest {

    private fun assertBlocked(url: String) {
        val result = runCatching { TavernProxySecurity.validateProxyTargetUrl(url, resolveDns = false) }
        assertTrue("Expected blocked URL: $url", result.isFailure)
    }

    @Test
    fun `blocks private, loopback, metadata, obfuscated IP, credentials, and non-http schemes`() {
        listOf(
            "",
            "file:///etc/passwd",
            "ftp://example.com/file",
            "https://user:pass@example.com/api",
            "http://localhost/admin",
            "http://foo.localhost:8080/x",
            "http://metadata.google.internal/computeMetadata/v1/",
            "http://service.internal/",
            "http://127.0.0.1/",
            "http://10.0.0.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://172.16.5.4/",
            "http://192.168.1.1/",
            "http://100.64.0.1/",
            "http://2130706433/",
            "http://0177.0.0.1/",
            "http://0x7f.0.0.1/",
        ).forEach(::assertBlocked)
    }

    @Test
    fun `allows public http and https URLs`() {
        val uri = TavernProxySecurity.validateProxyTargetUrl("https://api.openai.com/v1/models", resolveDns = false)
        assertEquals("api.openai.com", uri.host)
        assertEquals("https", uri.scheme)
    }

    @Test
    fun `blocks IPv6 ULA, link-local, IPv4-mapped loopback, and NAT64 metadata addresses`() {
        val v4MappedLoopback = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff.toByte(), 0xff.toByte(), 127, 0, 0, 1))
        val nat64Metadata = InetAddress.getByAddress(byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()))
        val ula = InetAddress.getByAddress(byteArrayOf(0xfd.toByte(), 0x12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1))
        val publicV4 = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))

        assertTrue(TavernProxySecurity.isBlockedProxyInetAddress(v4MappedLoopback))
        assertTrue(TavernProxySecurity.isBlockedProxyInetAddress(nat64Metadata))
        assertTrue(TavernProxySecurity.isBlockedProxyInetAddress(ula))
        assertFalse(TavernProxySecurity.isBlockedProxyInetAddress(publicV4))
    }

    @Test
    fun `readBoundedProxyBytes enforces maxBytes and handles null stream`() {
        assertArrayEquals(ByteArray(0), TavernProxySecurity.readBoundedProxyBytes(null, 10))
        val ok = ByteArrayInputStream("hello".toByteArray())
        assertArrayEquals("hello".toByteArray(), TavernProxySecurity.readBoundedProxyBytes(ok, 5))
        val tooBig = ByteArrayInputStream(ByteArray(11))
        assertTrue(runCatching { TavernProxySecurity.readBoundedProxyBytes(tooBig, 10) }.isFailure)
    }
}
