package local.oss.chronicle.data.sources.plex

import com.google.common.truth.Truth.assertThat
import okhttp3.Dns
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class PlexDirectDnsTest {
    private val systemReturnedAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5))

    private fun dnsThrowing(): Dns =
        Dns { host ->
            throw UnknownHostException("Blocked by DNS rebinding protection: $host")
        }

    private fun dnsEmpty(): Dns = Dns { emptyList() }

    private fun dnsReturning(addresses: List<InetAddress>): Dns = Dns { addresses }

    @Test
    fun `returns system DNS result when delegate succeeds`() {
        val dns = PlexDirectDns(delegate = dnsReturning(listOf(systemReturnedAddress)))
        val host = "192-168-1-98.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct"

        val result = dns.lookup(host)

        assertThat(result).containsExactly(systemReturnedAddress)
    }

    @Test
    fun `falls back to parsed IPv4 when system DNS throws UnknownHostException`() {
        val dns = PlexDirectDns(delegate = dnsThrowing())
        val host = "192-168-1-98.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct"

        val result = dns.lookup(host)

        assertThat(result).hasSize(1)
        assertThat(result.first().hostAddress).isEqualTo("192.168.1.98")
        // Preserve original hostname on InetAddress for TLS SNI and certificate verification.
        assertThat(result.first().hostName).isEqualTo(host)
    }

    @Test
    fun `falls back to parsed IPv4 when system DNS returns empty list`() {
        val dns = PlexDirectDns(delegate = dnsEmpty())
        val host = "192-168-1-98.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct"

        val result = dns.lookup(host)

        assertThat(result).hasSize(1)
        assertThat(result.first().hostAddress).isEqualTo("192.168.1.98")
    }

    @Test
    fun `falls back to parsed compressed IPv6 when system DNS throws`() {
        val dns = PlexDirectDns(delegate = dnsThrowing())
        val host = "2600-1700-f20-b50--1.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct"

        val result = dns.lookup(host)

        assertThat(result).hasSize(1)
        assertThat(result.first().address).isEqualTo(InetAddress.getByName("2600:1700:f20:b50::1").address)
        assertThat(result.first().hostName).isEqualTo(host)
    }

    @Test
    fun `falls back to parsed full 8-group IPv6 when system DNS throws`() {
        val dns = PlexDirectDns(delegate = dnsThrowing())
        val host = "2001-0db8-0000-0000-0000-0000-0000-0001.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct"

        val result = dns.lookup(host)

        assertThat(result).hasSize(1)
        assertThat(result.first().address).isEqualTo(InetAddress.getByName("2001:db8::1").address)
    }

    @Test
    fun `handles uppercase hostname and trailing dot`() {
        val dns = PlexDirectDns(delegate = dnsThrowing())
        val host = "192-168-1-98.71FE30375EEC4E9A9BB83A79F5D766B7.PLEX.DIRECT."

        val result = dns.lookup(host)

        assertThat(result).hasSize(1)
        assertThat(result.first().hostAddress).isEqualTo("192.168.1.98")
    }

    @Test
    fun `rethrows UnknownHostException for non plex direct hostnames`() {
        val dns = PlexDirectDns(delegate = dnsThrowing())

        assertThrows(UnknownHostException::class.java) {
            dns.lookup("192-168-1-98.71fe30375eec4e9a9bb83a79f5d766b7.example.com")
        }
    }

    @Test
    fun `rethrows UnknownHostException for malformed IPv4 octets`() {
        val dns = PlexDirectDns(delegate = dnsThrowing())

        assertThrows(UnknownHostException::class.java) {
            dns.lookup("256-0-0-1.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct")
        }
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("01-2-3-4.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct")
        }
    }

    @Test
    fun `rethrows UnknownHostException for malformed IPv6`() {
        val dns = PlexDirectDns(delegate = dnsThrowing())

        assertThrows(UnknownHostException::class.java) {
            dns.lookup("2600--1700--1.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct")
        }
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("2600---1.71fe30375eec4e9a9bb83a79f5d766b7.plex.direct")
        }
    }

    @Test
    fun `rethrows UnknownHostException for wrong label count or non-hex server hash`() {
        val dns = PlexDirectDns(delegate = dnsThrowing())

        assertThrows(UnknownHostException::class.java) {
            dns.lookup("192-168-1-98.plex.direct")
        }
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("192-168-1-98.not-a-hex-hash!.plex.direct")
        }
    }
}
