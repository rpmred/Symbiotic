package ai.symbiotic.core.contracts.mesh

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable

@Serializable
enum class SlotClass { HEAVY_COMPUTE, LIGHT_STREAM, METADATA_ONLY }

/**
 * A typed unit of inference. The serializers let the host journal a job, hand it to the isolated
 * worker process and send it to a paired peer without knowing its types.
 */
interface Operation<I : Any, D : Any, O : Any> {
  val id: String
  val slotClass: SlotClass
  val inputSerializer: KSerializer<I>
  val deltaSerializer: KSerializer<D>
  val outputSerializer: KSerializer<O>

  fun inputRefs(input: I): List<ArtifactRef> = emptyList()

  fun outputRefs(output: O): List<ArtifactRef> = emptyList()

  /** Returns a reason when the input can never run, checked before admission. */
  fun inputProblem(input: I): String? = null

  /** Returns a reason when a provider's output breaks the contract, checked before it is committed. */
  fun outputProblem(input: I, output: O): String? = null
}
