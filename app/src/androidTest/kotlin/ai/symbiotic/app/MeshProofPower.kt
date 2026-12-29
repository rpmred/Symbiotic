package ai.symbiotic.app

import android.os.PowerManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource

/** Keep only the CPU awake during a bounded proof run. Never change device power settings. */
class MeshProofPower : ExternalResource() {
  private var lock: PowerManager.WakeLock? = null

  override fun before() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    if (!context.packageName.endsWith(".proof") || !InstrumentationRegistry.getArguments().containsKey("meshProof")) return
    lock = context.getSystemService(PowerManager::class.java)
      .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Symbiotic:acceptance")
      .apply { acquire(15 * 60_000L) }
  }

  override fun after() {
    lock?.takeIf { it.isHeld }?.release()
  }
}
