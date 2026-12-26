package ai.symbiotic.app.data

import ai.symbiotic.core.contracts.RoutingPolicy
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import ai.symbiotic.core.registry.ServiceMeshDefaults
import ai.symbiotic.core.transport.SymbioticJson
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

private val Context.symbioticMeshDataStore: DataStore<Preferences> by preferencesDataStore(
  name = "symbiotic_mesh_settings",
)

@Serializable
data class PersistedMeshState(
  val sharedHost: String = ServiceMeshDefaults.DEFAULT_HOST,
  val routingPolicy: RoutingPolicy = RoutingPolicy.PREFER_HOST_FALLBACK_ON_DEVICE,
  val nodes: Map<ServiceKind, ServiceNodeConfig> = ServiceMeshDefaults.defaultConfigs(),
)

class MeshSettingsStore(
  private val context: Context,
) {
  private val stateKey = stringPreferencesKey("mesh_state_v1")

  val stateFlow: Flow<PersistedMeshState> = context.symbioticMeshDataStore.data.map { prefs ->
    val raw = prefs[stateKey]
    if (raw.isNullOrBlank()) {
      PersistedMeshState()
    } else {
      runCatching {
        val decoded = SymbioticJson.instance.decodeFromString(PersistedMeshState.serializer(), raw)
        val merged = ServiceMeshDefaults.defaultConfigs(decoded.sharedHost) + decoded.nodes
        decoded.copy(nodes = merged)
      }.getOrElse { PersistedMeshState() }
    }
  }

  suspend fun save(state: PersistedMeshState) {
    val encoded = SymbioticJson.instance.encodeToString(PersistedMeshState.serializer(), state)
    context.symbioticMeshDataStore.edit { prefs ->
      prefs[stateKey] = encoded
    }
  }
}
