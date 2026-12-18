package dev.supernova.mobile

/** Parsed host/port pair used by manual input and QR connection payloads. */
internal data class HostPort(val host: String, val port: Int)

/**
 * Normalizes user input to the socket format consumed by Rust/Tokio.
 * Examples: 100.80.0.10 -> 100.80.0.10:9099; [fd7a::1]:9099 stays bracketed.
 */
internal fun normalizeConnectionAddress(input: String, defaultPort: Int = 9099): String? {
    val raw = input.trim()
    if (raw.isEmpty() || raw.any(Char::isWhitespace)) return null

    val parsed = parseHostPort(raw, defaultPort) ?: return null
    val host = parsed.host
    if (!isValidConnectHost(host)) return null
    return if (host.contains(":")) "[$host]:${parsed.port}" else "$host:${parsed.port}"
}

internal fun parseHostPort(value: String, defaultPort: Int): HostPort? {
    val raw = value.trim()
    if (raw.startsWith("[")) {
        val closing = raw.indexOf(']')
        if (closing <= 1) return null
        val host = raw.substring(1, closing)
        val suffix = raw.substring(closing + 1)
        val port = when {
            suffix.isEmpty() -> defaultPort
            suffix.startsWith(":") -> suffix.drop(1).toIntOrNull() ?: return null
            else -> return null
        }
        return HostPort(host, port).takeIf { it.port in 1..65535 && isValidIpv6(host) }
    }

    val colonCount = raw.count { it == ':' }
    val host: String
    val port: Int
    when (colonCount) {
        0 -> { host = raw; port = defaultPort }
        1 -> {
            val split = raw.lastIndexOf(':')
            host = raw.substring(0, split)
            port = raw.substring(split + 1).toIntOrNull() ?: return null
        }
        else -> return null // IPv6 must use [address]:port notation.
    }
    if (port !in 1..65535) return null
    return HostPort(host, port)
}

internal fun isValidConnectHost(host: String): Boolean {
    if (host.isBlank() || host.length > 253 || host.any(Char::isWhitespace)) return false
    if (host.contains(':')) return isValidIpv6(host)

    val ipv4Parts = host.split('.')
    if (host.all { it.isDigit() || it == '.' }) {
        // Do not reinterpret a malformed numeric IPv4 address as a DNS name.
        return ipv4Parts.size == 4 && ipv4Parts.all { part ->
            val octet = part.toIntOrNull()
            part.isNotEmpty() && part.all(Char::isDigit) && octet != null && octet in 0..255
        }
    }

    // DNS names, including Tailscale MagicDNS names such as device.tailnet.ts.net.
    val labels = host.removeSuffix(".").split('.')
    if (labels.isEmpty()) return false
    return labels.all { label ->
        label.isNotEmpty() && label.length <= 63 &&
            label.first().isLetterOrDigit() && label.last().isLetterOrDigit() &&
            label.all { it.isLetterOrDigit() || it == '-' }
    }
}

private fun isValidIpv6(host: String): Boolean {
    if (!host.contains(':') || host.any { !(it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.') }) {
        return false
    }
    return runCatching { java.net.InetAddress.getByName(host) is java.net.Inet6Address }.getOrDefault(false)
}
