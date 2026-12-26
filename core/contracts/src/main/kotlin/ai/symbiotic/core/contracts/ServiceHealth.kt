package ai.symbiotic.core.contracts

import kotlinx.serialization.Serializable

@Serializable
enum class ServiceReachability(val label: String) {
  UNPROBED("Unprobed"),
  ONLINE("Online"),
  AUTH_REQUIRED("Auth required"),
  UNREACHABLE("Unreachable"),
  ON_DEVICE_READY("On-device ready"),
  ON_DEVICE_NO_MODELS("No cached models"),
  RESEARCH_PENDING("Pending upstream code"),
}

@Serializable
data class ServiceHealth(
  val kind: ServiceKind,
  val reachability: ServiceReachability,
  val checkedAtEpochMs: Long = 0L,
  val latencyMs: Long? = null,
  val httpStatus: Int? = null,
  val version: String? = null,
  val accelerator: String? = null,
  val summary: String = "",
  val errorDetail: String? = null,
  val discoveredCapabilities: List<String> = emptyList(),
) {
  val isOperational: Boolean
    get() = reachability == ServiceReachability.ONLINE || reachability == ServiceReachability.ON_DEVICE_READY
}
