package ai.symbiotic.app

import ai.symbiotic.core.contracts.ServiceKind
import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
data object MeshHubRoute : NavKey

@Serializable
data object InferenceRoute : NavKey

@Serializable
data class ServiceWorkspaceRoute(val serviceKind: ServiceKind) : NavKey

@Serializable
data class StudioRoute(
  val initialVideoPath: String = "",
  val title: String = "Symbiotic Studio",
) : NavKey
