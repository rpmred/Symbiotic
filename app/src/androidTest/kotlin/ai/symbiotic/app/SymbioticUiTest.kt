package ai.symbiotic.app

import ai.symbiotic.app.data.LocalNetworkAccess
import ai.symbiotic.core.contracts.RoutingPolicy
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceReachability
import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

// In name order, because the permission test needs a fresh install and the mesh test grants the permission.
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@RunWith(AndroidJUnit4::class)
class SymbioticUiTest {

  @get:Rule
  val composeRule = createAndroidComposeRule<MainActivity>()

  private val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation

  /** Only for this activity: a phone lying on its side would leave the service cards below the fold. */
  @Before
  fun showInPortrait() = rotateTo(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)

  @Test
  fun localNetworkAccessIsRequestedExplainedAndGranted() {
    val app = composeRule.activity.applicationContext as SymbioticApplication
    val access = app.container.localNetworkAccess
    assumeTrue(
      "Android only blocks the local network from API ${LocalNetworkAccess.ENFORCED_SINCE_API}",
      Build.VERSION.SDK_INT >= LocalNetworkAccess.ENFORCED_SINCE_API,
    )
    assumeFalse("Needs a fresh install, where the permission is not granted yet", access.isGranted())
    assertFalse(
      "Unlock the phone first: Android only shows the permission dialog on an unlocked screen",
      app.getSystemService(KeyguardManager::class.java).isKeyguardLocked,
    )

    // 1. This phone's own address is not on the local network, so nothing is asked or shown.
    applyHost("127.0.0.1")
    composeRule.waitForIdle()
    waitUntil("the app to be in front") { activePackage() == app.packageName }
    composeRule.onNodeWithTag("local_network_notice").assertDoesNotExist()

    // 2. Saving a local host in a workspace opens Android's dialog. Refusing keeps the host, says on
    // screen what is blocked, and only then runs the probe. In landscape, the page is too long to fit,
    // so this also checks that the notice does not appear out of sight.
    rotateTo(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
    composeRule.onNodeWithTag("mesh_hub_list").performScrollToNode(hasTestTag("service_card_voicebox"))
    composeRule.onNodeWithTag("service_card_voicebox").performClick()
    composeRule.onNodeWithTag("workspace_url_input").performTextClearance()
    composeRule.onNodeWithTag("workspace_url_input").performTextInput("http://studio.local:17493")
    Espresso.closeSoftKeyboard()
    composeRule.onNodeWithTag("workspace_save_probe").performClick()
    val refusedAt = tapSystemButton("permission_deny_button")
    waitForTag("local_network_notice")
    composeRule.onNodeWithTag("local_network_message").assertTextContains("studio.local", substring = true)
    assertFalse(access.isGranted())
    assertEquals(
      "http://studio.local:17493",
      app.container.registry.configFor(ServiceKind.VOICEBOX).baseUrl,
    )
    waitForProbe(app, since = refusedAt)
    composeRule.waitForIdle()
    composeRule.onNodeWithTag("local_network_message").assertIsDisplayed()
    rotateTo(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)

    // 3. The hub says it too. The button opens this app's system settings, and Back returns.
    composeRule.onNodeWithTag("workspace_back").performClick()
    waitForTag("local_network_notice")
    composeRule.onNodeWithTag("local_network_settings").performClick()
    waitUntil("system settings to open") { activePackage() == "com.android.settings" }
    uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    waitUntil("the app to come back") { activePackage() == app.packageName }

    // 4. Applying a local host for all services asks again, and granting clears both notices.
    applyHost("studio.local")
    tapSystemButton("permission_allow_button")
    waitUntil("the permission to be granted") { access.isGranted() }
    waitForNoNotice()
    composeRule.onNodeWithTag("service_card_voicebox").performClick()
    composeRule.onNodeWithTag("local_network_notice").assertDoesNotExist()

    // 5. Nothing is asked any more, so a probe runs right away.
    val probedAt = System.currentTimeMillis()
    composeRule.onNodeWithTag("workspace_probe").performClick()
    waitForProbe(app, since = probedAt)
    composeRule.onNodeWithTag("workspace_back").performClick()

    applyHost("127.0.0.1")
    composeRule.waitUntil(timeoutMillis = 3_000) {
      app.container.registry.configFor(ServiceKind.VOICEBOX).baseUrl == "http://127.0.0.1:17493"
    }
  }

  @Test
  fun meshHubAppliesHostPersistsRoutingAndProbesHonestly() {
    val app = composeRule.activity.applicationContext as SymbioticApplication

    if (Build.VERSION.SDK_INT >= LocalNetworkAccess.ENFORCED_SINCE_API) {
      uiAutomation.grantRuntimePermission(app.packageName, LocalNetworkAccess.PERMISSION)
    }

    // 1. Verify Hub renders Phase 1 services.
    composeRule.onNodeWithText("Symbiotic Mesh").assertIsDisplayed()
    showInHub("service_card_voicebox")
    showInHub("service_card_open_notebook")

    // 2. Verify Routing Policy segmented button updates real registry state.
    showInHub("routing_${RoutingPolicy.HOST_ONLY.name}")
    composeRule.onNodeWithTag("routing_${RoutingPolicy.HOST_ONLY.name}").performClick()
    composeRule.waitUntil(timeoutMillis = 3_000) {
      app.container.registry.routingPolicy.value == RoutingPolicy.HOST_ONLY
    }
    composeRule.onNodeWithTag("routing_${RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE.name}").performClick()
    composeRule.waitUntil(timeoutMillis = 3_000) {
      app.container.registry.routingPolicy.value == RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE
    }

    // 3. Apply shared host and verify it updates all remote service URLs.
    showInHub("shared_host_input")
    composeRule.onNodeWithTag("shared_host_input").performTextClearance()
    composeRule.onNodeWithTag("shared_host_input").performTextInput("studio.local")
    composeRule.onNodeWithTag("apply_host_button").performClick()
    composeRule.waitUntil(timeoutMillis = 3_000) {
      app.container.registry.configFor(ServiceKind.VOICEBOX).baseUrl == "http://studio.local:17493" &&
        app.container.registry.configFor(ServiceKind.COMFY_UI).baseUrl == "http://studio.local:8188"
    }

    // 4. Open Voicebox workspace, point at closed loopback port, Save & Probe -> must honestly report Unreachable.
    showInHub("service_card_voicebox")
    composeRule.onNodeWithTag("service_card_voicebox").performClick()
    composeRule.onNodeWithTag("workspace_url_input").assertIsDisplayed()
    composeRule.onNodeWithTag("workspace_url_input").performTextClearance()
    composeRule.onNodeWithTag("workspace_url_input").performTextInput("http://127.0.0.1:19999")
    composeRule.onNodeWithTag("workspace_save_probe").performClick()

    composeRule.waitUntil(timeoutMillis = 10_000) {
      app.container.registry.health.value[ServiceKind.VOICEBOX]?.reachability == ServiceReachability.UNREACHABLE
    }
    composeRule.onNodeWithTag("workspace_reachability").assertTextContains("Unreachable")

    // 5. Navigate back, scroll to Xybrid and StreamingSwap, and verify real on-device & pending states.
    composeRule.onNodeWithTag("workspace_back").performClick()
    composeRule.onNodeWithTag("mesh_hub_list")
      .performScrollToNode(hasTestTag("service_card_xybrid"))
    composeRule.onNodeWithTag("service_card_xybrid").assertIsDisplayed()
    val xybridReach = app.container.registry.health.value[ServiceKind.XYBRID]?.reachability
    assertTrue(
      "Expected real Xybrid runtime probe state, got $xybridReach",
      xybridReach == ServiceReachability.ON_DEVICE_NO_MODELS || xybridReach == ServiceReachability.ON_DEVICE_READY,
    )

    composeRule.onNodeWithTag("mesh_hub_list")
      .performScrollToNode(hasTestTag("service_card_streaming_swap"))
    composeRule.onNodeWithTag("service_status_streaming_swap", useUnmergedTree = true)
      .assertTextContains("Pending upstream code")
    composeRule.onNodeWithTag("service_card_streaming_swap").performClick()
    composeRule.onNodeWithText("Upstream Research Status").assertIsDisplayed()
    assertEquals(
      ServiceReachability.RESEARCH_PENDING,
      app.container.registry.health.value[ServiceKind.STREAMING_SWAP]?.reachability,
    )
  }

  @Test
  fun studioLoadsRealVideoAppliesEditsAndExportsMp4() {
    val app = composeRule.activity.applicationContext as SymbioticApplication
    val extMovies = app.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
    val stagedVideo = listOfNotNull(
      extMovies?.let { File(it, "ryan_black_eyes_input.mp4") },
      File(app.filesDir, "studio/ryan_black_eyes_input.mp4"),
    ).firstOrNull { it.isFile && it.length() > 0L }

    // 1. Live tap-through from Mesh Hub into Studio.
    composeRule.onNodeWithTag("open_studio_button").assertIsDisplayed().performClick()
    waitForTag("studio_preview_viewport")

    // 2. Enforce real rendered viewport height >= 300px (visual-proof-gate).
    composeRule.waitForIdle()
    val viewportHeightPx = composeRule.onNodeWithTag("studio_preview_viewport").fetchSemanticsNode().size.height
    assertTrue("Studio preview viewport crushed: ${viewportHeightPx}px < 300px", viewportHeightPx >= 300)

    assumeTrue("No staged Studio input clip found at ${extMovies?.absolutePath}", stagedVideo != null)

    // 3. Verify real clip metadata loaded from the staged MP4.
    composeRule.waitUntil(timeoutMillis = 10_000) {
      val nodes = composeRule.onAllNodesWithTag("studio_meta_summary").fetchSemanticsNodes()
      val text = nodes.firstOrNull()?.config?.let { cfg ->
        cfg.firstOrNull { it.key.name == "Text" }?.value?.toString()
      }.orEmpty()
      text.contains("×") && text.contains("s")
    }
    composeRule.onNodeWithTag("studio_revision").assertTextContains("Rev 0", substring = true)

    // 4. Exercise ProjectStore dispatch -> Add Title -> Undo -> Redo -> Undo (clean full-frame export).
    composeRule.onNodeWithTag("studio_overlay_toggle").performClick()
    composeRule.waitUntil(timeoutMillis = 5_000) {
      val nodes = composeRule.onAllNodesWithTag("studio_revision").fetchSemanticsNodes()
      nodes.firstOrNull()?.config?.firstOrNull { it.key.name == "Text" }?.value?.toString()?.contains("Rev 1") == true
    }

    composeRule.onNodeWithTag("studio_undo").performClick()
    composeRule.waitUntil(timeoutMillis = 5_000) {
      val nodes = composeRule.onAllNodesWithTag("studio_revision").fetchSemanticsNodes()
      nodes.firstOrNull()?.config?.firstOrNull { it.key.name == "Text" }?.value?.toString()?.contains("Rev 0") == true
    }

    composeRule.onNodeWithTag("studio_redo").performClick()
    composeRule.waitUntil(timeoutMillis = 5_000) {
      val nodes = composeRule.onAllNodesWithTag("studio_revision").fetchSemanticsNodes()
      nodes.firstOrNull()?.config?.firstOrNull { it.key.name == "Text" }?.value?.toString()?.contains("Rev 1") == true
    }

    // Undo back to Rev 0 so the exported black-eyes video is full-frame without a title overlay covering Ryan.
    composeRule.onNodeWithTag("studio_undo").performClick()
    composeRule.waitUntil(timeoutMillis = 5_000) {
      val nodes = composeRule.onAllNodesWithTag("studio_revision").fetchSemanticsNodes()
      nodes.firstOrNull()?.config?.firstOrNull { it.key.name == "Text" }?.value?.toString()?.contains("Rev 0") == true
    }

    // 5. Export via real Media3 Transformer from the live UI CTA.
    composeRule.onNodeWithTag("studio_export_button").performClick()
    composeRule.waitUntil(timeoutMillis = 60_000) {
      val nodes = composeRule.onAllNodesWithTag("studio_meta_summary").fetchSemanticsNodes()
      val text = nodes.firstOrNull()?.config?.firstOrNull { it.key.name == "Text" }?.value?.toString().orEmpty()
      text.contains("audio OK") || text.contains("video only")
    }
    composeRule.onNodeWithTag("studio_meta_summary").assertTextContains("audio OK", substring = true)

    // 6. Save a rendered Compose screenshot for visual-proof-gate inspection.
    val shotFile = File(extMovies ?: app.cacheDir, "studio_ui_proof.png")
    try {
      val bmp = composeRule.onRoot().captureToImage().asAndroidBitmap()
      FileOutputStream(shotFile).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
    } catch (_: Throwable) {
      // Ignore screenshot capture failures when display surface is unavailable.
    }
  }

  private fun rotateTo(orientation: Int) {
    composeRule.activityRule.scenario.onActivity { it.requestedOrientation = orientation }
    composeRule.waitForIdle()
  }

  private fun applyHost(host: String) {
    composeRule.onNodeWithTag("shared_host_input").performTextClearance()
    composeRule.onNodeWithTag("shared_host_input").performTextInput(host)
    composeRule.onNodeWithTag("apply_host_button").performClick()
  }

  private fun waitForProbe(app: SymbioticApplication, since: Long) {
    composeRule.waitUntil(timeoutMillis = 30_000) {
      (app.container.registry.health.value[ServiceKind.VOICEBOX]?.checkedAtEpochMs ?: 0) >= since
    }
  }

  private fun waitForNoNotice() {
    composeRule.waitUntil(timeoutMillis = 5_000) {
      composeRule.onAllNodesWithTag("local_network_notice").fetchSemanticsNodes().isEmpty()
    }
  }

  private fun waitForTag(tag: String) {
    composeRule.waitUntil(timeoutMillis = 5_000) { composeRule.onNodeWithTag(tag).isDisplayed() }
  }

  private fun activePackage(): String? = activeWindow()?.packageName?.toString()

  /** Android covers debug builds with a warning when a library is not 16 KB aligned, so it is closed here. */
  private fun activeWindow(): AccessibilityNodeInfo? {
    val root = uiAutomation.rootInActiveWindow ?: return null
    val isWarning = root.packageName == "android" &&
      root.findAccessibilityNodeInfosByText("Android App Compatibility").isNotEmpty()
    if (!isWarning) return root
    root.findAccessibilityNodeInfosByViewId("android:id/button2")
      .firstOrNull()
      ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    return null
  }

  /** Returns the time just before the tap. */
  private fun tapSystemButton(id: String): Long {
    var tappedAt = 0L
    waitUntil("the permission dialog button $id") {
      tappedAt = System.currentTimeMillis()
      activeWindow()
        ?.findAccessibilityNodeInfosByViewId("com.android.permissioncontroller:id/$id")
        ?.firstOrNull()
        ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    return tappedAt
  }

  /** For windows outside the app, which the Compose rule cannot see. */
  private fun waitUntil(what: String, timeoutMillis: Long = 10_000, condition: () -> Boolean) {
    val deadline = SystemClock.uptimeMillis() + timeoutMillis
    while (!condition()) {
      assertTrue("Timed out waiting for $what", SystemClock.uptimeMillis() < deadline)
      SystemClock.sleep(100)
    }
  }

  /** The hub is a lazy list, and small screens do not show all of it at once. */
  private fun showInHub(tag: String) {
    composeRule.onNodeWithTag("mesh_hub_list").performScrollToNode(hasTestTag(tag))
    composeRule.onNodeWithTag(tag).assertIsDisplayed()
  }
}
