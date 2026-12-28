package ai.symbiotic.app.ui.mesh

import ai.symbiotic.core.contracts.RolloutPhase
import ai.symbiotic.core.contracts.RoutingPolicy
import ai.symbiotic.core.contracts.ServiceHealth
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceReachability
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeshHubScreen(
  uiState: MeshUiState,
  onApplySharedHost: (String) -> Unit,
  onSelectRoutingPolicy: (RoutingPolicy) -> Unit,
  onProbeAll: () -> Unit,
  onOpenService: (ServiceKind) -> Unit,
  onOpenStudio: () -> Unit,
  onOpenInference: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
  var hostDraft by rememberSaveable { mutableStateOf(uiState.sharedHost) }
  LaunchedEffect(uiState.sharedHost) {
    hostDraft = uiState.sharedHost
  }

  val isProbingAny = uiState.probingKinds.isNotEmpty()

  Scaffold(
    modifier = modifier
      .fillMaxSize()
      .nestedScroll(scrollBehavior.nestedScrollConnection),
    topBar = {
      LargeTopAppBar(
        title = { Text("Symbiotic Mesh") },
        actions = {
          IconButton(
            onClick = onOpenStudio,
            modifier = Modifier.testTag("open_studio_button"),
          ) {
            Icon(Icons.Default.Movie, contentDescription = "Open Studio")
          }
          if (isProbingAny) {
            CircularProgressIndicator(
              modifier = Modifier
                .padding(end = 16.dp)
                .size(20.dp),
              strokeWidth = 2.dp,
            )
          } else {
            IconButton(
              onClick = onProbeAll,
              modifier = Modifier.testTag("probe_all_button"),
            ) {
              Icon(Icons.Default.Refresh, contentDescription = "Probe all services")
            }
          }
        },
        scrollBehavior = scrollBehavior,
      )
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding)
        .testTag("mesh_hub_list"),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item(key = "mesh_control_card") {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
          Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Text(
              text = "Core Host & Routing",
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
            )
            OutlinedTextField(
              value = hostDraft,
              onValueChange = { hostDraft = it },
              label = { Text("Shared host (Tailscale, LAN IP, or 127.0.0.1)") },
              singleLine = true,
              modifier = Modifier
                .fillMaxWidth()
                .testTag("shared_host_input"),
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Button(
                onClick = { onApplySharedHost(hostDraft) },
                modifier = Modifier
                  .weight(1f)
                  .testTag("apply_host_button"),
              ) {
                Text("Apply Host")
              }
              FilledTonalButton(
                onClick = onProbeAll,
                enabled = !isProbingAny,
                modifier = Modifier
                  .weight(1f)
                  .testTag("probe_all_cta"),
              ) {
                Text("Probe All")
              }
            }
            val policies = listOf(
              RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE to "Host + Local",
              RoutingPolicy.HOST_ONLY to "Host Only",
              RoutingPolicy.ON_DEVICE_ONLY to "This phone",
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
              policies.forEachIndexed { index, (policy, shortLabel) ->
                SegmentedButton(
                  selected = uiState.routingPolicy == policy,
                  onClick = { onSelectRoutingPolicy(policy) },
                  shape = SegmentedButtonDefaults.itemShape(index = index, count = policies.size),
                  modifier = Modifier.testTag("routing_${policy.name}"),
                ) {
                  Text(shortLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
              }
            }
            if (uiState.blockedLocalHosts.isNotEmpty()) {
              LocalNetworkNotice(hosts = uiState.blockedLocalHosts.values)
            }
            uiState.lastActionStatus?.let { msg ->
              Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("mesh_status_banner"),
              )
            }
            uiState.lastError?.let { err ->
              Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
              )
            }
          }
        }
      }

      item(key = "inference_card") {
        ElevatedCard(
          onClick = onOpenInference,
          modifier = Modifier.fillMaxWidth().testTag("open_inference"),
        ) {
          Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("On-device inference", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            Text(
              "Models, generation, notebook, companions and clips",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      RolloutPhase.entries.forEach { phase ->
        val phaseServices = ServiceKind.entries.filter { it.phase == phase }
        item(key = "header_${phase.name}") {
          Spacer(Modifier.height(4.dp))
          Text(
            text = phase.title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 4.dp),
          )
        }
        items(items = phaseServices, key = { it.id }) { kind ->
          val health = uiState.health[kind]
          val isProbing = kind in uiState.probingKinds
          ServiceNodeCard(
            kind = kind,
            health = health,
            isProbing = isProbing,
            onClick = { onOpenService(kind) },
          )
        }
      }
    }
  }
}

@Composable
private fun ServiceNodeCard(
  kind: ServiceKind,
  health: ServiceHealth?,
  isProbing: Boolean,
  onClick: () -> Unit,
) {
  val statusText = when {
    isProbing -> "Probing..."
    health == null -> ServiceReachability.UNPROBED.label
    health.reachability == ServiceReachability.ONLINE && health.latencyMs != null ->
      "Online · ${health.latencyMs} ms"
    else -> health.reachability.label
  }

  val statusColor = when (health?.reachability) {
    ServiceReachability.ONLINE, ServiceReachability.ON_DEVICE_READY -> MaterialTheme.colorScheme.primary
    ServiceReachability.AUTH_REQUIRED, ServiceReachability.ON_DEVICE_NO_MODELS -> MaterialTheme.colorScheme.tertiary
    ServiceReachability.UNREACHABLE -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
  }

  // Strictly obeys max 2 adjacent labels per primary label:
  // Primary: kind.displayName -> Supporting: 1 status text + 1 role/error subtitle.
  ElevatedCard(
    modifier = Modifier
      .fillMaxWidth()
      .testTag("service_card_${kind.id}")
      .clickable(onClick = onClick),
    colors = CardDefaults.elevatedCardColors(),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = kind.displayName,
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Medium,
        )
        Text(
          text = statusText,
          style = MaterialTheme.typography.labelMedium,
          color = statusColor,
          modifier = Modifier.testTag("service_status_${kind.id}"),
        )
      }
      Text(
        text = health?.errorDetail?.takeIf { health.reachability == ServiceReachability.UNREACHABLE }
          ?: kind.shortRole,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}
