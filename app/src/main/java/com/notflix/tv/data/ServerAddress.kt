package com.notflix.tv.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

// Shared verbatim (apart from the package line) by the Android TV and phone/tablet apps.

/** What the user typed, turned into a server URL, or why it can't be one. */
sealed interface ParsedAddress {
    /**
     * [url] is exactly what will be contacted first. [suggested] is true when the app filled in the
     * scheme and possibly the port ([addedPort]), so the screen can show the proposal.
     * [alternatives] are tried in order if [url] isn't a Notflix server; they only ever differ in
     * the port, never in the scheme: a secure address is never retried over plain HTTP.
     * [local]: the host is on a home network or VPN (private address, .local name…).
     */
    data class Valid(
        val url: String,
        val suggested: Boolean,
        val addedPort: Boolean = false,
        val alternatives: List<String> = emptyList(),
        val secure: Boolean = url.startsWith("https://"),
        val local: Boolean = false,
    ) : ParsedAddress {
        val candidates: List<String> get() = listOf(url) + alternatives

        /** Plain HTTP to something that doesn't look like a home-network or VPN address. */
        val cleartextWarning: Boolean get() = !secure && !local
    }
    data class Invalid(val reason: String) : ParsedAddress
}

/**
 * Parses a manually entered server address: an IPv4 or IPv6 address, a hostname, optionally with a
 * port, or a complete http:// / https:// URL.
 *
 *  - A complete URL is used as typed (its port is kept).
 *  - A bare home-network or VPN address (private or CGNAT IPv4, unique-local or link-local IPv6,
 *    .local / .lan / .home.arpa / .internal names, single-label names) gets http:// and, without a
 *    port, the Notflix web port 8420, then 4119 (older installations).
 *  - Any other bare name or address is treated as a remote server: https://, the typed port or the
 *    standard HTTPS port, then Notflix's remote HTTPS port 4469. Never plain HTTP.
 *
 * Nothing else is guessed and no other host is tried.
 */
object ServerAddress {
    /** Default web/API port of current Notflix servers (home network, plain HTTP). */
    const val DEFAULT_PORT = 8420

    /** Port of older Notflix installations. */
    const val LEGACY_PORT = 4119

    /** Default port of a Notflix server's remote HTTPS listener. */
    const val REMOTE_PORT = 4469

    private val OTHER_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val NUMERIC_HOST = Regex("^[0-9.]+$")
    private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home.arpa", ".internal", ".localdomain")

    fun parse(raw: String): ParsedAddress {
        val input = raw.trim()
        if (input.isEmpty()) return ParsedAddress.Invalid("Enter the server's IP address, hostname or URL.")
        if (input.any { it.isWhitespace() || it.isISOControl() }) return ParsedAddress.Invalid("An address can't contain spaces.")
        val lower = input.lowercase()
        val hasScheme = lower.startsWith("http://") || lower.startsWith("https://")
        if (!hasScheme && OTHER_SCHEME.containsMatchIn(input)) {
            return ParsedAddress.Invalid("Only http:// and https:// addresses are supported.")
        }
        val afterScheme = if (hasScheme) input.substringAfter("://") else input
        val afterLower = afterScheme.lowercase()
        if (OTHER_SCHEME.containsMatchIn(afterScheme) || afterLower.startsWith("http:") || afterLower.startsWith("https:") || afterScheme.startsWith("/")) {
            return ParsedAddress.Invalid("Remove the repeated http:// or https:// from the address.")
        }
        if (input.contains('%')) {
            return ParsedAddress.Invalid("IPv6 addresses with a zone (%) aren't supported. Use the server's IPv4 address, a routable IPv6 address or its hostname.")
        }
        if (input.contains('@')) return ParsedAddress.Invalid("Addresses with a user name or password aren't supported.")
        if (input.contains('?') || input.contains('#')) return ParsedAddress.Invalid("Enter only the server address, without ? or # parts.")
        val rawPath = afterScheme.substringAfter('/', missingDelimiterValue = "")
        if (rawPath.split('/').any { it == "." || it == ".." }) return ParsedAddress.Invalid("Enter only the server address, without . or .. in the path.")

        val candidate: String
        val suggested: Boolean
        var addedPort = false
        val alternatives = mutableListOf<String>()
        if (hasScheme) {
            candidate = input
            suggested = false
        } else {
            val authority = input.substringBefore('/')
            val path = input.removePrefix(authority).trimEnd('/')
            val (host, port) = splitAuthority(authority) ?: return ParsedAddress.Invalid("That isn't a valid address.")
            if (host.isEmpty()) return ParsedAddress.Invalid("Enter the server's IP address or hostname.")
            if (port != null) portProblem(port)?.let { return ParsedAddress.Invalid(it) }
            suggested = true
            addedPort = port == null
            if (isLocalHost(host.removePrefix("[").removeSuffix("]").lowercase())) {
                candidate = "http://$host:${port ?: DEFAULT_PORT}$path"
                if (addedPort) alternatives += "http://$host:$LEGACY_PORT$path"
            } else {
                candidate = if (port != null) "https://$host:$port$path" else "https://$host$path"
                if (addedPort) alternatives += "https://$host:$REMOTE_PORT$path"
            }
        }

        val url = try {
            candidate.toHttpUrl()
        } catch (e: IllegalArgumentException) {
            val message = e.message.orEmpty()
            return ParsedAddress.Invalid(
                when {
                    message.contains("port", ignoreCase = true) -> "The port must be a number from 1 to 65535."
                    message.contains("host", ignoreCase = true) -> "That host name isn't valid."
                    else -> "That isn't a valid address."
                }
            )
        }
        hostProblem(url)?.let { return ParsedAddress.Invalid(it) }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            return ParsedAddress.Invalid("Addresses with a user name or password aren't supported.")
        }
        if (url.query != null || url.fragment != null) {
            return ParsedAddress.Invalid("Enter only the server address, without ? or # parts.")
        }
        val first = canonical(url)
        val alts = alternatives.map { canonical(it.toHttpUrl()) }.filter { it != first }
        return ParsedAddress.Valid(first, suggested, addedPort, alts, secure = url.isHttps, local = isLocalHost(url.host))
    }

    /** scheme://host[:port][/path] without a trailing slash; the default port for the scheme is omitted. */
    fun canonical(url: HttpUrl): String = url.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')

    /**
     * Home-network and VPN hosts: RFC 1918, loopback, link-local, CGNAT 100.64.0.0/10 (used by many
     * VPNs), unique-local and link-local IPv6, and names that only resolve locally. [host] is
     * lower-case, IPv6 without brackets.
     */
    fun isLocalHost(host: String): Boolean {
        ipv4(host)?.let { (a, b) ->
            return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) || (a == 100 && b in 64..127)
        }
        if (host.contains(':')) return host == "::1" || host.startsWith("fd") || host.startsWith("fc") || host.startsWith("fe80")
        return LOCAL_SUFFIXES.any { host.endsWith(it) } || !host.contains('.') || host == "localhost"
    }

    private fun ipv4(host: String): Pair<Int, Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val n = parts.map { it.toIntOrNull() ?: return null }
        if (n.any { it !in 0..255 }) return null
        return n[0] to n[1]
    }

    /** Host and optional port of "host", "host:port", "[v6]", "[v6]:port" or a bare IPv6 address. */
    private fun splitAuthority(authority: String): Pair<String, String?>? {
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end < 0) return null
            val host = authority.substring(0, end + 1)
            val rest = authority.substring(end + 1)
            return when {
                rest.isEmpty() -> host to null
                rest.startsWith(":") -> host to rest.substring(1)
                else -> null
            }
        }
        // Two or more colons without brackets can only be an IPv6 address (which then has no port).
        if (authority.count { it == ':' } >= 2) return "[$authority]" to null
        if (authority.contains(':')) return authority.substringBefore(':') to authority.substringAfter(':')
        return authority to null
    }

    private fun portProblem(port: String): String? {
        val n = port.toIntOrNull()
        return if (port.isEmpty() || port.any { !it.isDigit() } || n == null || n !in 1..65535) "The port must be a number from 1 to 65535." else null
    }

    /** OkHttp accepts "999.1.1.1" as a host name; an all-numeric host has to be a real IPv4 address. */
    private fun hostProblem(url: HttpUrl): String? {
        val host = url.host
        if (NUMERIC_HOST.matches(host)) {
            val parts = host.split('.')
            val valid = parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.toInt() in 0..255 }
            if (!valid) return "$host isn't a valid IPv4 address."
        }
        if (host == "0.0.0.0" || host == "::") return "$host isn't a server address. Use the server PC's IP address."
        return null
    }
}

/** scheme + host + port: the unit the session cookie and plain-HTTP access are scoped to. */
data class ServerOrigin(val scheme: String, val host: String, val port: Int) {
    fun matches(url: HttpUrl): Boolean = url.scheme == scheme && url.host == host && url.port == port

    /** Round-trips through [of] (IPv6 hosts get their brackets back). */
    override fun toString(): String = "$scheme://${if (host.contains(':')) "[$host]" else host}:$port"

    companion object {
        fun of(url: HttpUrl) = ServerOrigin(url.scheme, url.host, url.port)

        fun of(url: String?): ServerOrigin? = url?.let { runCatching { of(it.toHttpUrl()) }.getOrNull() }
    }
}

/**
 * The connection's state, in the words the screens use. One model for both apps; how each one
 * reaches it (a single saved server on TV, several routes on phones and tablets) differs.
 */
enum class ConnectionState(val title: String) {
    NotConfigured("No server selected"),
    Discovering("Searching for servers"),
    Connecting("Connecting"),
    Connected("Connected"),
    AuthenticationRequired("Sign-in required"),
    Unreachable("Can't reach your Notflix server"),
    TlsFailure("The server's certificate isn't trusted"),
    Incompatible("This isn't a compatible Notflix server");

    companion object {
        fun of(problem: ServerProblem): ConnectionState = when (problem) {
            ServerProblem.Tls -> TlsFailure
            ServerProblem.AuthRequired -> AuthenticationRequired
            ServerProblem.NotNotflix, ServerProblem.Unsupported, ServerProblem.Redirected -> Incompatible
            else -> Unreachable
        }
    }
}
