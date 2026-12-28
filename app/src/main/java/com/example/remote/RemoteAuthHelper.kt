package com.example.remote

import android.util.Base64
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Security and networking helpers for the embedded PC Remote Control server.
 * Stores optional PIN/password as salted PBKDF2 hash (never plaintext).
 */
object RemoteAuthHelper {
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256
    private const val ITERATIONS = 100_000
    private val secureRandom = SecureRandom()

    data class PinHashResult(val hashBase64: String, val saltBase64: String)

    data class NetworkAddressInfo(
        val ip: String,
        val interfaceName: String,
        val label: String,
        val priority: Int
    )

    fun hashPin(pin: String): PinHashResult {
        val salt = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(salt)
        val hash = deriveKey(pin.toCharArray(), salt)
        return PinHashResult(
            hashBase64 = Base64.encodeToString(hash, Base64.NO_WRAP),
            saltBase64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        )
    }

    fun verifyPin(candidate: String, expectedHashBase64: String, saltBase64: String): Boolean {
        if (candidate.isEmpty() || expectedHashBase64.isBlank() || saltBase64.isBlank()) return false
        return runCatching {
            val salt = Base64.decode(saltBase64, Base64.NO_WRAP)
            val expected = Base64.decode(expectedHashBase64, Base64.NO_WRAP)
            val actual = deriveKey(candidate.toCharArray(), salt)
            MessageDigest.isEqual(actual, expected)
        }.getOrDefault(false)
    }

    fun generateSessionToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun deriveKey(chars: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(chars, salt, ITERATIONS, KEY_BITS)
        val factory = runCatching {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        }.getOrElse {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        }
        return factory.generateSecret(spec).encoded
    }

    /**
     * Lists reachable IPv4 addresses on Wi-Fi/LAN and Tailscale/ZeroTier VPN interfaces.
     * Sorted so Wi-Fi LAN addresses appear first, followed by VPN/overlay networks.
     */
    fun listLocalAddresses(): List<NetworkAddressInfo> {
        val results = mutableListOf<NetworkAddressInfo>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.orEmpty().lowercase()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val ip = addr.hostAddress ?: continue
                    val (label, priority) = when {
                        name.startsWith("wlan") || name.startsWith("ap") -> "Wi-Fi" to 0
                        name.startsWith("eth") -> "Ethernet" to 1
                        isTailscaleCgnat(addr) -> "Tailscale/VPN" to 2
                        name.startsWith("tun") || name.startsWith("zt") -> "VPN/ZeroTier" to 3
                        addr.isSiteLocalAddress -> "LAN" to 4
                        else -> "Network" to 5
                    }
                    results.add(NetworkAddressInfo(ip = ip, interfaceName = name, label = label, priority = priority))
                }
            }
        }
        return results
            .distinctBy { it.ip }
            .sortedWith(compareBy({ it.priority }, { it.ip }))
    }

    fun formatUrls(port: Int): List<String> {
        val addrs = listLocalAddresses()
        if (addrs.isEmpty()) return listOf("http://127.0.0.1:$port")
        return addrs.map { "http://${it.ip}:$port" }
    }

    private fun isTailscaleCgnat(addr: Inet4Address): Boolean {
        val b = addr.address
        if (b.size != 4) return false
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        return first == 100 && second in 64..127
    }
}
