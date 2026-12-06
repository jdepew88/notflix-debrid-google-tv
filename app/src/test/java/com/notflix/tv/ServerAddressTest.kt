package com.notflix.tv

import com.notflix.tv.data.ConnectionState
import com.notflix.tv.data.ParsedAddress
import com.notflix.tv.data.ServerAddress
import com.notflix.tv.data.ServerOrigin
import com.notflix.tv.data.ServerProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Shared verbatim (apart from the package names) by the Android TV and phone/tablet apps.
class ServerAddressTest {
    private fun valid(input: String) = ServerAddress.parse(input) as? ParsedAddress.Valid
        ?: throw AssertionError("expected $input to be valid, got ${ServerAddress.parse(input)}")

    private fun invalid(input: String): String = (ServerAddress.parse(input) as? ParsedAddress.Invalid)?.reason
        ?: throw AssertionError("expected $input to be invalid, got ${ServerAddress.parse(input)}")

    // --- The address forms the setup screen promises to accept ----------------------------------

    @Test fun homeNetworkAddressesUsePlainHttpOnTheNotflixPorts() {
        assertEquals(listOf("http://10.10.0.11:8420", "http://10.10.0.11:4119"), valid("10.10.0.11").candidates)
        assertEquals(listOf("http://10.10.0.11:8420"), valid("10.10.0.11:8420").candidates)
        assertEquals(listOf("http://192.168.1.100:8420", "http://192.168.1.100:4119"), valid("192.168.1.100").candidates)
        assertTrue(valid("192.168.1.100").local)
        assertFalse(valid("192.168.1.100").cleartextWarning)
    }

    @Test fun remoteNamesAndAddressesDefaultToHttpsAndNeverToHttp() {
        assertEquals(listOf("https://example.com", "https://example.com:4469"), valid("example.com").candidates)
        assertEquals(listOf("https://notflix.example.com:4469"), valid("notflix.example.com:4469").candidates)
        assertEquals(listOf("https://notflix.example.com:4469"), valid("https://notflix.example.com:4469").candidates)
        assertEquals(listOf("https://203.0.113.10:4469"), valid("https://203.0.113.10:4469").candidates)
        assertEquals(listOf("https://203.0.113.10:4469"), valid("203.0.113.10:4469").candidates)
        listOf("example.com", "notflix.example.com:4469", "203.0.113.10", "[2001:db8::10]").forEach { input ->
            val v = valid(input)
            assertTrue(input, v.secure)
            assertTrue(input, v.candidates.all { it.startsWith("https://") })
        }
    }

    @Test fun bracketedIpv6WithAndWithoutPorts() {
        assertEquals(listOf("https://[2001:db8::10]", "https://[2001:db8::10]:4469"), valid("[2001:db8::10]").candidates)
        assertEquals("https://[2001:db8::10]:4469", valid("[2001:db8::10]:4469").url)
        assertEquals("https://[2001:db8::10]:4469", valid("https://[2001:db8::10]:4469").url)
        assertEquals(listOf("http://[fd00::12]:8420", "http://[fd00::12]:4119"), valid("[fd00::12]").candidates)
        assertEquals("http://[fd00::12]:8080", valid("[fd00::12]:8080").url)
        assertEquals("http://[fd00::12]:8420", valid("fd00::12").url)
        assertTrue(invalid("fe80::1%wlan0").contains("zone"))
        assertTrue(invalid("[2001:db8::10").isNotEmpty())
    }

    @Test fun nonstandardPortsArePreservedAndNoPortIsAddedToACompleteUrl() {
        assertEquals("https://notflix.example.com:8443", valid("notflix.example.com:8443").url)
        assertEquals(ParsedAddress.Valid("https://notflix.example.com", suggested = false, local = false), ServerAddress.parse("https://notflix.example.com"))
        assertEquals(ParsedAddress.Valid("http://192.168.1.33:4119", suggested = false, local = true), ServerAddress.parse("http://192.168.1.33:4119"))
        assertEquals("https://proxy.example.com/notflix", valid("https://proxy.example.com/notflix/").url)
    }

    @Test fun vpnAndLocalNamesCountAsHomeNetwork() {
        listOf("100.64.0.7", "notflix.local", "media-pc", "nas.home.arpa", "box.lan", "172.20.5.9", "169.254.3.4").forEach {
            assertTrue(it, valid(it).url.startsWith("http://"))
        }
    }

    @Test fun explicitPlainHttpToAPublicNameIsAllowedButFlagged() {
        // A VPN name (for example a MagicDNS name) may look public; the user chose http:// explicitly.
        val v = valid("http://notflix.example.com:8420")
        assertFalse(v.secure)
        assertTrue(v.cleartextWarning)
        assertEquals(listOf("http://notflix.example.com:8420"), v.candidates)
    }

    @Test fun malformedInputIsRefusedNotCrashed() {
        assertTrue(invalid("").isNotEmpty())
        assertTrue(invalid("https://https://notflix.example.com").contains("repeated"))
        assertTrue(invalid("http://http://10.0.0.5").contains("repeated"))
        assertTrue(invalid("https:///notflix.example.com").contains("repeated"))
        assertTrue(invalid("192.168.1.33:99999").contains("port"))
        assertTrue(invalid("192.168.1.33:0").contains("port"))
        assertTrue(invalid("192.168.1.33:abc").contains("port"))
        assertTrue(invalid("http://192.168.1.33:70000").contains("port"))
        assertTrue(invalid("999.1.1.1").contains("IPv4"))
        assertTrue(invalid("192.168.1").contains("IPv4"))
        assertTrue(invalid("my server").contains("spaces"))
        assertTrue(invalid("ftp://192.168.1.33").contains("http"))
        assertTrue(invalid("http://user:pw@192.168.1.33").contains("password"))
        assertTrue(invalid("notflix.example.com/api?x=1").isNotEmpty())
        assertTrue(invalid("http://192.168.1.33:4119/#x").isNotEmpty())
        assertTrue(invalid("notflix.example.com/../admin").contains(".."))
        assertTrue(invalid("0.0.0.0").isNotEmpty())
        assertTrue(invalid("http://").isNotEmpty())
        // Arbitrary junk never throws.
        listOf("[", "]", ":", "::::", "http://[::1", "a:b:c:d:e:f:g:h:i", "\u0000", "https://exa mple.com", "…").forEach { ServerAddress.parse(it) }
    }

    @Test fun originsRoundTrip() {
        val o = ServerOrigin.of("https://[2001:db8::10]:4469")!!
        assertEquals("https://[2001:db8::10]:4469", o.toString())
        assertEquals(o, ServerOrigin.of(o.toString()))
        assertEquals(ServerOrigin("https", "notflix.example.com", 443), ServerOrigin.of("https://notflix.example.com"))
    }

    @Test fun connectionStatesFromProblems() {
        assertEquals(ConnectionState.TlsFailure, ConnectionState.of(ServerProblem.Tls))
        assertEquals(ConnectionState.AuthenticationRequired, ConnectionState.of(ServerProblem.AuthRequired))
        assertEquals(ConnectionState.Incompatible, ConnectionState.of(ServerProblem.Unsupported))
        assertEquals(ConnectionState.Incompatible, ConnectionState.of(ServerProblem.NotNotflix))
        assertEquals(ConnectionState.Unreachable, ConnectionState.of(ServerProblem.Timeout))
        assertEquals(ConnectionState.Unreachable, ConnectionState.of(ServerProblem.Refused))
    }
}
