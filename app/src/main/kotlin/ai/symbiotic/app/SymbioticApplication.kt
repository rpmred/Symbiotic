package ai.symbiotic.app

import android.app.Application

class SymbioticApplication : Application() {
  val container: SymbioticContainer by lazy { SymbioticContainer(applicationContext) }

  override fun onCreate() {
    super.onCreate()
    // The inference worker process creates this class too. It must not start a second host.
    if (getProcessName() == packageName) container.start()
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= TRIM_MEMORY_BACKGROUND && getProcessName() == packageName) container.onLowMemory()
  }
}
