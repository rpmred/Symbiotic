package ai.symbiotic.core.host

import ai.symbiotic.core.contracts.mesh.ArtifactQuotaException
import ai.symbiotic.core.contracts.mesh.PrivacyScope.DEVICE_ONLY
import ai.symbiotic.core.contracts.mesh.PrivacyScope.PAIRED_PEER_ALLOWED
import ai.symbiotic.core.contracts.mesh.putBytes
import ai.symbiotic.core.contracts.mesh.readBytes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ArtifactStoreTest {
  private val dir = tempDir()
  private val store = FileArtifactStore(dir, maxTotalBytes = 1_000)

  @Test
  fun derivedDataInheritsTheStrictestAncestor() = runBlocking {
    val private = store.putBytes(byteArrayOf(1), "audio/wav", DEVICE_ONLY, "t")
    val shared = store.putBytes(byteArrayOf(2), "audio/wav", PAIRED_PEER_ALLOWED, "t")
    val child = store.putDerived("text/plain", listOf(private, shared), "t", "hi".byteInputStream())
    val grandchild = store.putDerived("text/plain", listOf(child), "t", "ho".byteInputStream())
    assertEquals(DEVICE_ONLY, grandchild.privacyScope)
    assertEquals(PAIRED_PEER_ALLOWED, store.putDerived("text/plain", listOf(shared), "t", "x".byteInputStream()).privacyScope)
    assertNull(store.verify(child.copy(privacyScope = PAIRED_PEER_ALLOWED)))
  }

  @Test
  fun sweepReclaimsOnlyWhatNobodyOwns() = runBlocking {
    val a = store.putBytes(ByteArray(10) { 1 }, "x/y", DEVICE_ONLY, "one")
    val b = store.putBytes(ByteArray(10) { 1 }, "x/y", PAIRED_PEER_ALLOWED, "two")
    assertEquals(a.digest, b.digest)
    assertNotEquals(a.id, b.id)
    store.release("one")
    assertEquals("The bytes are still used by the other handle", 0, store.sweep())
    assertNull(store.verify(a))
    store.release("two")
    assertEquals(10, store.sweep())
  }

  @Test
  fun handlesSurviveAReopen() = runBlocking {
    val ref = store.putBytes(byteArrayOf(4, 5), "x/y", DEVICE_ONLY, "t")
    val reopened = FileArtifactStore(dir)
    assertNotNull(reopened.verify(ref))
    assertArrayEquals(byteArrayOf(4, 5), reopened.readBytes(ref))
  }

  @Test
  fun theQuotaIsEnforcedWhileStreaming() {
    assertThrows(ArtifactQuotaException::class.java) {
      runBlocking { store.putBytes(ByteArray(1_001), "x/y", DEVICE_ONLY, "t") }
    }
    assertEquals(0, dir.resolve("staging").list()!!.size)
  }
}
