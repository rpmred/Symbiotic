package ai.symbiotic.app.data

import ai.symbiotic.core.transport.EndpointUrls
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.ktor.http.Url
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android 17 blocks connections to devices on the local network until the user grants
 * ACCESS_LOCAL_NETWORK. Blocked connections look like ordinary timeouts, so the app has to check.
 */
class LocalNetworkAccess(private val context: Context) {

  fun isGranted(): Boolean =
    Build.VERSION.SDK_INT < ENFORCED_SINCE_API ||
      ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

  companion object {
    const val ENFORCED_SINCE_API = 37

    // Only requested when isGranted() is false, which never happens before API 37.
    @SuppressLint("InlinedApi")
    const val PERMISSION = Manifest.permission.ACCESS_LOCAL_NETWORK

    /** The host in [baseUrl] if it is a device on the local network, otherwise null. */
    suspend fun localHostOf(baseUrl: String): String? {
      val normalized = EndpointUrls.normalizeBaseUrl(baseUrl)
      if (normalized.isEmpty()) return null
      val host = runCatching { Url(normalized).host }.getOrNull()?.trim('[', ']')?.trimEnd('.')
      if (host.isNullOrEmpty()) return null
      return host.takeIf { isLocal(it) }
    }

    private suspend fun isLocal(host: String): Boolean {
      if (host.equals("localhost", ignoreCase = true)) return false
      // Resolving a .local name already needs the permission, so do not look it up.
      if (host.endsWith(".local", ignoreCase = true)) return true
      val addresses = withContext(Dispatchers.IO) {
        runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
      }
      return addresses.any { it.isOnLocalNetwork() }
    }

    private fun InetAddress.isOnLocalNetwork(): Boolean {
      if (isLoopbackAddress) return false
      if (isSiteLocalAddress || isLinkLocalAddress) return true
      val bytes = address
      val isUniqueLocalIpv6 = bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc
      return isUniqueLocalIpv6 && !bytes.isTailscaleIpv6()
    }

    /** Tailscale addresses go through its VPN, not the local network: fd7a:115c:a1e0::/48. */
    private fun ByteArray.isTailscaleIpv6(): Boolean =
      take(TAILSCALE_IPV6_PREFIX.size) == TAILSCALE_IPV6_PREFIX

    private val TAILSCALE_IPV6_PREFIX =
      listOf(0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0).map { it.toByte() }
  }
}
