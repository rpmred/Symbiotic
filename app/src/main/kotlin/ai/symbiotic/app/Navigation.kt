package ai.symbiotic.app

import ai.symbiotic.app.data.LocalNetworkAccess
import ai.symbiotic.app.ui.inference.InferenceScreen
import ai.symbiotic.app.ui.inference.InferenceViewModel
import ai.symbiotic.app.ui.mesh.MeshHubScreen
import ai.symbiotic.app.ui.mesh.MeshViewModel
import ai.symbiotic.app.ui.mesh.ServiceWorkspaceScreen
import ai.symbiotic.app.ui.studio.StudioScreen
import ai.symbiotic.app.ui.studio.StudioViewModel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay

@Composable
fun MainNavigation(
  initialStudioVideoPath: String = "",
  initialStudioTitle: String = "Symbiotic Studio",
) {
  val app = LocalContext.current.applicationContext as SymbioticApplication
  val meshViewModel: MeshViewModel = viewModel(factory = MeshViewModel.Factory(app.container))
  val studioViewModel: StudioViewModel = viewModel(factory = StudioViewModel.Factory(app))
  val uiState by meshViewModel.uiState.collectAsStateWithLifecycle()

  val backStack = if (initialStudioVideoPath.isNotBlank()) {
    rememberNavBackStack(MeshHubRoute, StudioRoute(initialStudioVideoPath, initialStudioTitle))
  } else {
    rememberNavBackStack(MeshHubRoute)
  }

  val localNetworkLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission(),
  ) { meshViewModel.onLocalNetworkAnswer() }
  LaunchedEffect(meshViewModel) {
    meshViewModel.localNetworkRequests.collect { localNetworkLauncher.launch(LocalNetworkAccess.PERMISSION) }
  }
  // The user may have changed the permission in system settings while the app was in the background.
  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { meshViewModel.refreshLocalNetworkAccess() }

  NavDisplay(
    backStack = backStack,
    onBack = { backStack.removeLastOrNull() },
    entryProvider = entryProvider {
      entry<MeshHubRoute> {
        MeshHubScreen(
          uiState = uiState,
          onApplySharedHost = meshViewModel::applySharedHost,
          onSelectRoutingPolicy = meshViewModel::setRoutingPolicy,
          onProbeAll = meshViewModel::probeAll,
          onOpenService = { kind -> backStack.add(ServiceWorkspaceRoute(kind)) },
          onOpenStudio = { backStack.add(StudioRoute()) },
          onOpenInference = { backStack.add(InferenceRoute) },
        )
      }
      entry<InferenceRoute> {
        val viewModel: InferenceViewModel = viewModel(factory = InferenceViewModel.Factory(app.container))
        val state by viewModel.state.collectAsStateWithLifecycle()
        InferenceScreen(state = state, viewModel = viewModel, onBack = { backStack.removeLastOrNull() })
      }
      entry<ServiceWorkspaceRoute> { route ->
        ServiceWorkspaceScreen(
          kind = route.serviceKind,
          uiState = uiState,
          viewModel = meshViewModel,
          onBack = { backStack.removeLastOrNull() },
        )
      }
      entry<StudioRoute> { route ->
        StudioScreen(
          initialVideoPath = route.initialVideoPath,
          title = route.title,
          viewModel = studioViewModel,
          onBack = { backStack.removeLastOrNull() },
        )
      }
    },
  )
}
