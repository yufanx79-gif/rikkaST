package me.rerere.rikkahub.data.st.runtime

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.URI

/**
 * Stateless SSRF guard and bounded response reader for `TavernRuntimeManager` proxy HTTP calls.
 */
internal object TavernProxySecurity {

    fun isBlockedIpv4Bytes(b0: Int, b1: Int, b2: Int, b3: Int): Boolean {
        if (b0 == 0) return true // 0.0.0.0/8
        if (b0 == 10) return true // 10.0.0.0/8
        if (b0 == 100 && b1 in 64..127) return true // 100.64.0.0/10 CGNAT
        if (b0 == 127) return true // 127.0.0.0/8 loopback
        if (b0 == 169 && b1 == 254) return true // 169.254.0.0/16 link-local & cloud metadata
        if (b0 == 172 && b1 in 16..31) return true // 172.16.0.0/12
        if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return true
        if (b0 == 192 && b1 == 168) return true // 192.168.0.0/16
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
        if (b0 == 198 && b1 == 51 && b2 == 100) return true
        if (b0 == 203 && b1 == 0 && b2 == 113) return true
        if (b0 >= 224) return true // multicast / reserved
        return false
    }

    fun isBlockedProxyInetAddress(addr: InetAddress): Boolean {
        if (
            addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val raw = addr.address ?: return true
        if (raw.size == 4) {
            return isBlockedIpv4Bytes(
                raw[0].toInt() and 0xff,
                raw[1].toInt() and 0xff,
                raw[2].toInt() and 0xff,
                raw[3].toInt() and 0xff,
            )
        }
        if (raw.size == 16) {
            val b0 = raw[0].toInt() and 0xff
            val b1 = raw[1].toInt() and 0xff
            // fc00::/7 Unique Local Address (ULA) or fe80::/10 Link-Local or ff00::/8 Multicast
            if ((b0 and 0xfe) == 0xfc || (b0 == 0xfe && (b1 and 0xc0) == 0x80) || b0 == 0xff) {
                return true
            }
            // IPv4-mapped (::ffff:a.b.c.d), IPv4-compatible (::a.b.c.d), or NAT64 (64:ff9b::a.b.c.d)
            val isV4Mapped = (0 until 10).all { raw[it].toInt() == 0 } &&
                ((raw[10].toInt() == 0 && raw[11].toInt() == 0) ||
                    ((raw[10].toInt() and 0xff) == 0xff && (raw[11].toInt() and 0xff) == 0xff))
            val isNat64 = (raw[0].toInt() and 0xff) == 0x00 && (raw[1].toInt() and 0xff) == 0x64 &&
                (raw[2].toInt() and 0xff) == 0xff && (raw[3].toInt() and 0xff) == 0x9b &&
                (4 until 12).all { raw[it].toInt() == 0 }
            if (isV4Mapped || isNat64) {
                return isBlockedIpv4Bytes(
                    raw[12].toInt() and 0xff,
                    raw[13].toInt() and 0xff,
                    raw[14].toInt() and 0xff,
                    raw[15].toInt() and 0xff,
                )
            }
        }
        return false
    }

    fun validateProxyTargetUrl(rawUrl: String, resolveDns: Boolean = true): URI {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "Proxy target URL cannot be empty" }
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase().orEmpty()
        require(scheme == "http" || scheme == "https") { "Unsupported proxy protocol: $scheme" }
        require(uri.rawUserInfo.isNullOrEmpty() && uri.userInfo.isNullOrEmpty()) {
            "Embedded credentials in proxy URL are forbidden"
        }
        val rawHost = uri.host?.trim()?.lowercase()?.trimEnd('.')?.removePrefix("[")?.removeSuffix("]").orEmpty()
        require(rawHost.isNotEmpty()) { "Proxy target URL is missing host" }
        require(
            rawHost != "localhost" &&
                !rawHost.endsWith(".localhost") &&
                rawHost != "local" &&
                !rawHost.endsWith(".local") &&
                !rawHost.endsWith(".internal") &&
                rawHost != "metadata" &&
                rawHost != "metadata.google.internal" &&
                rawHost != "instance-data"
        ) {
            "Proxy target host is forbidden: $rawHost"
        }
        if (Regex("""^(?:0x[0-9a-f]+|\d+)(?:\.(?:0x[0-9a-f]+|\d+))*$""", RegexOption.IGNORE_CASE).matches(rawHost)) {
            val parts = rawHost.split('.')
            require(parts.size == 4 && parts.none { it.startsWith("0x", ignoreCase = true) || (it.length > 1 && it.startsWith("0")) }) {
                "Non-standard IPv4 literal encoding is forbidden: $rawHost"
            }
            val nums = parts.map { it.toIntOrNull() ?: -1 }
            require(nums.all { it in 0..255 } && !isBlockedIpv4Bytes(nums[0], nums[1], nums[2], nums[3])) {
                "Private, loopback, or reserved IPv4 address is forbidden: $rawHost"
            }
        }
        if (resolveDns) {
            val addresses = InetAddress.getAllByName(rawHost)
            require(addresses.isNotEmpty()) { "Unable to resolve proxy target host: $rawHost" }
            for (addr in addresses) {
                require(!isBlockedProxyInetAddress(addr)) {
                    "Proxy target resolved to forbidden private/loopback/link-local address: $rawHost"
                }
            }
        }
        return uri
    }

    fun readBoundedProxyBytes(stream: InputStream?, maxBytes: Int): ByteArray {
        if (stream == null) return ByteArray(0)
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("Proxy response exceeds maximum allowed size ($maxBytes bytes)")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
