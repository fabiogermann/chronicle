package local.oss.chronicle.data.sources.plex

import okhttp3.Dns
import timber.log.Timber
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * OkHttp [Dns] wrapper that falls back to parsing the IP address directly from
 * `*.plex.direct` hostnames when system DNS fails.
 *
 * Some ISP gateways (e.g. AT&T Fiber) strip DNS answers that map public domains to private
 * RFC 1918 addresses (DNS rebinding protection), which breaks LAN `*.plex.direct` lookups such
 * as `192-168-1-98.<serverHash>.plex.direct`. Falling back to `InetAddress.getByAddress(hostname, bytes)`
 * preserves the original hostname on the returned [InetAddress] so TLS SNI and full certificate
 * verification remain intact.
 */
@Singleton
class PlexDirectDns(
    private val delegate: Dns = Dns.SYSTEM,
) : Dns {
    @Inject
    constructor() : this(Dns.SYSTEM)

    override fun lookup(hostname: String): List<InetAddress> {
        val originalException =
            try {
                val results = delegate.lookup(hostname)
                if (results.isNotEmpty()) {
                    return results
                }
                UnknownHostException("System DNS returned no addresses for $hostname")
            } catch (e: UnknownHostException) {
                e
            }

        val fallback = parsePlexDirectAddress(hostname)
        if (fallback != null) {
            Timber.i(
                "PlexDirectDns: resolved %s locally to %s after system DNS failure",
                hostname,
                fallback.hostAddress,
            )
            return listOf(fallback)
        }

        throw originalException
    }

    internal fun parsePlexDirectAddress(hostname: String): InetAddress? {
        val normalized = hostname.trimEnd('.').lowercase(Locale.ROOT)
        val labels = normalized.split('.')
        if (labels.size != 4 || labels[2] != "plex" || labels[3] != "direct") {
            return null
        }

        val ipLabel = labels[0]
        val serverHash = labels[1]
        if (!isValidServerHash(serverHash)) {
            return null
        }

        val addressBytes = parseDashedIpv4(ipLabel) ?: parseDashedIpv6(ipLabel) ?: return null
        return InetAddress.getByAddress(hostname, addressBytes)
    }

    private fun isValidServerHash(hash: String): Boolean {
        if (hash.length !in 1..64) {
            return false
        }
        return hash.all { it in '0'..'9' || it in 'a'..'f' }
    }

    private fun parseDashedIpv4(label: String): ByteArray? {
        val parts = label.split('-')
        if (parts.size != 4) {
            return null
        }

        val bytes = ByteArray(4)
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isEmpty() || !part.all { it in '0'..'9' }) {
                return null
            }
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255 || part != value.toString()) {
                return null
            }
            bytes[i] = value.toByte()
        }
        return bytes
    }

    private fun parseDashedIpv6(label: String): ByteArray? {
        if (!label.contains('-')) {
            return null
        }

        val colonForm = label.replace('-', ':')
        if (colonForm.contains(":::")) {
            return null
        }

        val doubleColonParts = colonForm.split("::")
        if (doubleColonParts.size > 2) {
            return null
        }

        val groups: List<String> =
            if (doubleColonParts.size == 2) {
                val left = if (doubleColonParts[0].isEmpty()) emptyList() else doubleColonParts[0].split(':')
                val right = if (doubleColonParts[1].isEmpty()) emptyList() else doubleColonParts[1].split(':')
                if (left.size + right.size >= 8) {
                    return null
                }
                val zeroCount = 8 - left.size - right.size
                left + List(zeroCount) { "0" } + right
            } else {
                val all = colonForm.split(':')
                if (all.size != 8) {
                    return null
                }
                all
            }

        val bytes = ByteArray(16)
        for (i in groups.indices) {
            val group = groups[i]
            if (group.length !in 1..4 || !group.all { it in '0'..'9' || it in 'a'..'f' }) {
                return null
            }
            val value = group.toInt(16)
            bytes[i * 2] = (value ushr 8).toByte()
            bytes[i * 2 + 1] = value.toByte()
        }
        return bytes
    }
}
