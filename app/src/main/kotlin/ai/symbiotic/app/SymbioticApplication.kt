package ai.symbiotic.app

import android.app.Application

class SymbioticApplication : Application() {
  lateinit var container: SymbioticContainer
    private set

  override fun onCreate() {
    super.onCreate()
    container = SymbioticContainer(applicationContext)
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (::container.isInitialized) {
      container.xybridAdapter.releaseIdleModels()
    }
  }
}
