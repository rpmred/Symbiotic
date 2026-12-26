package ai.symbiotic.app.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidAudioBridgeTest {

  @Test
  fun wrapPcm16AsWavProducesValidRiffHeader() {
    val pcm = ByteArray(320) { (it % 127).toByte() }
    val wav = AndroidAudioBridge.wrapPcm16AsWav(pcm, sampleRateHz = 16_000, channels = 1)
    assertEquals(44 + pcm.size, wav.size)
    assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
    assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
    assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
    assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
  }
}
