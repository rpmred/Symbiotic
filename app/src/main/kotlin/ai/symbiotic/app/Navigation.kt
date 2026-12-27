package ai.symbiotic.app

import ai.symbiotic.app.ui.inference.InferenceScreen
import ai.symbiotic.app.ui.inference.InferenceViewModel
import ai.symbiotic.app.ui.mesh.MeshHubScreen
import ai.symbiotic.app.ui.mesh.MeshViewModel
import ai.symbiotic.app.ui.mesh.ServiceWorkspaceScreen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay

@Composable
fun MainNavigation() {
  val app = LocalContext.current.applicationContext as SymbioticApplication
  val meshViewModel: MeshViewModel = viewModel(factory = MeshViewModel.Factory(app.container))
  val uiState by meshViewModel.uiState.collectAsStateWithLifecycle()
  val backStack = rememberNavBackStack(MeshHubRoute)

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
    },
  )
}
