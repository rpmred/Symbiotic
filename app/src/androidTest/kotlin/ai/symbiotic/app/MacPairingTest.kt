package ai.symbiotic.app

import ai.symbiotic.app.data.LocalNetworkAccess
import ai.symbiotic.core.peer.PairedPeer
import ai.symbiotic.core.peer.PeerDiscovery
import ai.symbiotic.core.peer.PeerIdentity
import ai.symbiotic.core.peer.PeerServer
import ai.symbiotic.core.spi.ProbeLevel
import ai.symbiotic.core.spi.ProbeVerdict
import android.net.wifi.WifiManager
import android.os.Build
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class MacPairingTest {
  @get:Rule val ui = createAndroidComposeRule<MainActivity>()

  @Test
  fun manualPairingRejectsWrongCodeAndKeepsSharingOptIn() {
    val app = ui.activity.application as SymbioticApplication
    val graph = app.container
    assumeTrue("Preserve any existing pairing", graph.pairedMac.peerName == null)
    val folder = File(app.cacheDir, UUID.randomUUID().toString())
    val server = PeerServer(
      "Test Mac", PeerIdentity.loadOrCreate(folder.resolve("mac.pem"), "Mac"), graph.host, graph.artifacts,
      { emptyList() }, folder.resolve("paired"),
    )
    try {
      val port = server.start(bind = "127.0.0.1")
      val pin = server.openPairing().digits
      ui.onNodeWithTag("mesh_hub_list").performScrollToNode(hasTestTag("open_inference"))
      ui.onNodeWithTag("open_inference").performClick()
      val open = hasContentDescription("Paired Mac") and isEnabled()
      ui.waitUntil(10_000) { ui.onAllNodes(open).fetchSemanticsNodes().isNotEmpty() }
      ui.onNode(open).performClick()
      assumeTrue("Needs Nearby devices access", graph.localNetworkAccess.isGranted())
      ui.onNodeWithText("Can’t find your device?").performClick()
      ui.onNodeWithTag("mac_ip").performTextInput("127.0.0.256")
      ui.onNodeWithText("Connect").assertIsNotEnabled()
      ui.onNodeWithTag("mac_ip").performTextReplacement("127.0.0.1")
      ui.onNodeWithTag("mac_port").performTextReplacement(port.toString())
      ui.onNodeWithText("Connect").performClick()
      ui.waitUntil(10_000) { ui.onAllNodes(hasTestTag("pairing_code")).fetchSemanticsNodes().isNotEmpty() }
      ui.onNodeWithTag("pairing_code").performTextInput("12a3")
      ui.onNodeWithText("Submit").assertIsNotEnabled()
      ui.onNodeWithTag("pairing_code").performTextReplacement(if (pin == "0000") "0001" else "0000")
      ui.onNodeWithText("Submit").performClick()
      ui.waitUntil(10_000) { ui.onAllNodes(hasText("didn’t match", substring = true)).fetchSemanticsNodes().isNotEmpty() }
      assertEquals(null, graph.pairedMac.peerName)
      ui.onNodeWithTag("pairing_code").performTextInput(pin)
      ui.onNodeWithText("Submit").performClick()
      ui.waitUntil(10_000) { ui.onAllNodes(hasText("Paired with Test Mac")).fetchSemanticsNodes().isNotEmpty() }
      ui.onNodeWithText("Allow prompts on this Mac").assertIsNotSelected()
      ui.onNodeWithText("Forget this Mac").performClick()
      ui.waitUntil(10_000) { ui.onAllNodes(hasText("Hosts")).fetchSemanticsNodes().isNotEmpty() }
      assertEquals(null, graph.pairedMac.peerName)
    } finally {
      server.close()
      if (graph.pairedMac.peerName == "Test Mac") graph.pairedMac.forget()
      folder.deleteRecursively()
    }
  }
}

/** Opt-in test with a disposable Mac peer and an isolated phone identity. No Activity required. */
class MacLanTest {
  @Test
  fun discoverAndPairOverWifi() {
    val args = InstrumentationRegistry.getArguments()
    val pin = args.getString("macPin") ?: return assumeTrue("Needs a live pairing panel", false)
    val port = args.getString("macPort")!!.toInt()
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    if (Build.VERSION.SDK_INT >= LocalNetworkAccess.ENFORCED_SINCE_API) {
      instrumentation.uiAutomation.grantRuntimePermission(context.packageName, LocalNetworkAccess.PERMISSION)
    }
    val folder = File(context.cacheDir, UUID.randomUUID().toString())
    val lock = context.getSystemService(WifiManager::class.java).createMulticastLock("Symbiotic:test")
    lock.acquire()
    try {
      runBlocking {
        val host = withTimeout(20_000) {
          PeerDiscovery.hosts().first { hosts -> hosts.any { it.port == port } }.single { it.port == port }
        }
        fun phone() = PairedPeer(PeerIdentity.loadOrCreate(folder.resolve("device.pem"), "phone"), folder.resolve("pair"), Build.MODEL)
        phone().apply { pair(beginPairing(host), pin) }
        val restored = phone()
        assertEquals(host.hostname, restored.peerName)
        assertEquals(ProbeVerdict.Pass, restored.probe(restored.bundles().first(), ProbeLevel.REACHABILITY))
      }
    } finally {
      lock.release()
      folder.deleteRecursively()
    }
  }
}
