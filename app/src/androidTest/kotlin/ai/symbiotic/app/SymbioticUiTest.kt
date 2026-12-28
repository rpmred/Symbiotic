package ai.symbiotic.app

import ai.symbiotic.core.contracts.RoutingPolicy
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceReachability
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SymbioticUiTest {

  @get:Rule
  val composeRule = createAndroidComposeRule<MainActivity>()

  @Test
  fun meshHubAppliesHostPersistsRoutingAndProbesHonestly() {
    val app = composeRule.activity.applicationContext as SymbioticApplication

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

  /** The hub is a lazy list, and small screens do not show all of it at once. */
  private fun showInHub(tag: String) {
    composeRule.onNodeWithTag("mesh_hub_list").performScrollToNode(hasTestTag(tag))
    composeRule.onNodeWithTag(tag).assertIsDisplayed()
  }
}
