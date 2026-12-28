package ai.symbiotic.app.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalNetworkAccessTest {

  private fun localHostOf(url: String): String? = runBlocking { LocalNetworkAccess.localHostOf(url) }

  @Test
  fun privateAddressesNeedAccess() {
    assertEquals("192.168.1.21", localHostOf("http://192.168.1.21:17493"))
    assertEquals("10.0.0.5", localHostOf("https://10.0.0.5"))
    assertEquals("172.16.4.2", localHostOf("ws://172.16.4.2:6121/ws"))
    assertEquals("169.254.10.1", localHostOf("169.254.10.1:8188"))
    assertEquals("fe80::1", localHostOf("http://[fe80::1]:8188"))
    assertEquals("fd12:3456:789a::1", localHostOf("http://[fd12:3456:789a::1]:8188"))
  }

  @Test
  fun mdnsNamesNeedAccessWithoutALookup() {
    assertEquals("studio.local", localHostOf("http://studio.local:17493"))
    assertEquals("Studio.Local", localHostOf("Studio.Local:17493"))
  }

  @Test
  fun loopbackPublicAndTailscaleAddressesDoNot() {
    assertEquals(null, localHostOf("http://127.0.0.1:17493"))
    assertEquals(null, localHostOf("http://localhost:17493"))
    assertEquals(null, localHostOf("http://[::1]:17493"))
    assertEquals(null, localHostOf("https://8.8.8.8"))
    assertEquals(null, localHostOf("http://172.32.0.1"))
    assertEquals(null, localHostOf("http://100.101.102.103:17493"))
    assertEquals(null, localHostOf("http://[fd7a:115c:a1e0::1]:17493"))
  }

  @Test
  fun emptyOrUnreadableUrlsDoNot() {
    assertEquals(null, localHostOf(""))
    assertEquals(null, localHostOf("   "))
    assertEquals(null, localHostOf("http://"))
  }
}
