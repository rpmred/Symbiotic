package ai.symbiotic.adapter.xybrid

import ai.symbiotic.core.contracts.mesh.Synthesize
import ai.symbiotic.core.contracts.mesh.Transcribe
import org.junit.Assert.assertEquals
import org.junit.Test

class XybridMetadataTest {
  @Test
  fun eachKindOfSpeechModelIsRecognised() {
    val whisper = """{"execution_template":{"type":"GgmlWhisper"},"postprocessing":[],"metadata":{}}"""
    val wav2vec = """{"execution_template":{"type":"Onnx"},"postprocessing":[{"type":"CTCDecode","blank_index":0}]}"""
    val kokoro = """{"execution_template":{"type":"Onnx"},"postprocessing":[{"type":"TTSAudioEncode"}],"metadata":{"task":"text-to-speech"}}"""
    val tagged = """{"metadata":{"task":"automatic-speech-recognition"}}"""
    assertEquals(setOf(Transcribe.id), XybridMetadata.operations(whisper))
    assertEquals(setOf(Transcribe.id), XybridMetadata.operations(wav2vec))
    assertEquals(setOf(Synthesize.id), XybridMetadata.operations(kokoro))
    assertEquals(setOf(Transcribe.id), XybridMetadata.operations(tagged))
  }

  @Test
  fun otherModelsAndDamagedFilesOfferNothing() {
    val noRuntime = """{"execution_template":{"type":"SafeTensors"},"metadata":{"task":"automatic-speech-recognition"}}"""
    assertEquals(emptySet<String>(), XybridMetadata.operations(noRuntime))
    assertEquals(emptySet<String>(), XybridMetadata.operations("""{"metadata":{"task":"text-generation"}}"""))
    assertEquals(emptySet<String>(), XybridMetadata.operations("not json"))
    assertEquals(emptySet<String>(), XybridMetadata.operations("[]"))
  }
}
