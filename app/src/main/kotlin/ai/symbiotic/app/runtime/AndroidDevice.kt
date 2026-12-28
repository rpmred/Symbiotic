package ai.symbiotic.app.runtime

import ai.symbiotic.app.BuildConfig
import ai.symbiotic.core.spi.DeviceInfo
import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File

class AndroidDevice(private val context: Context) {
  private val activityManager = context.getSystemService(ActivityManager::class.java)

  /** Changes with the OS and the application, because either can make a working model fail. */
  val info: DeviceInfo by lazy {
    DeviceInfo(
      fingerprint = "${Build.FINGERPRINT}/${BuildConfig.VERSION_CODE}/${BuildConfig.GIT_COMMIT}",
      model = Build.MODEL,
      socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE,
      abis = Build.SUPPORTED_ABIS.toList(),
      apiLevel = Build.VERSION.SDK_INT,
      totalRamBytes = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo).totalMem,
    )
  }

  /** Leaves two cores for the interface. */
  val inferenceThreads: Int = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)

  /** The bundled llama.cpp uses dot-product instructions, and a CPU without them would crash. */
  fun llamaCppProblem(): String? {
    if (Build.SUPPORTED_ABIS.first() != "arm64-v8a") return null
    val features = File("/proc/cpuinfo").readLines().filter { it.startsWith("Features") }
    val supported = features.isNotEmpty() && features.all { " asimddp" in it && " asimdhp" in it }
    return if (supported) null else "This CPU lacks the dot-product or half-precision instructions that llama.cpp needs"
  }

  /** Memory of every process of this application, including the inference worker. */
  fun memoryBytes(): Long? {
    val pids = activityManager.runningAppProcesses.orEmpty().map { it.pid }.toIntArray()
    if (pids.isEmpty()) return null
    return activityManager.getProcessMemoryInfo(pids).sumOf { it.totalPss.toLong() } * 1_024
  }

  /** Large downloads wait for an unmetered network. */
  fun downloadProblem(): String? {
    val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val network = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
    return when {
      network == null || !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "Waiting for a network"
      !network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> "Waiting for Wi-Fi"
      else -> null
    }
  }
}
