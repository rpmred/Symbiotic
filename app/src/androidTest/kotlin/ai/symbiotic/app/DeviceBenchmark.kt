package ai.symbiotic.app

import ai.symbiotic.core.contracts.mesh.ChatMessage
import ai.symbiotic.core.contracts.mesh.ChatRole
import ai.symbiotic.core.contracts.mesh.GenerateText
import ai.symbiotic.core.contracts.mesh.GenerateTextInput
import ai.symbiotic.core.contracts.mesh.GenerateTextOutput
import ai.symbiotic.core.contracts.mesh.JobPriority
import ai.symbiotic.core.contracts.mesh.ModelPin
import ai.symbiotic.core.contracts.mesh.Outcome
import ai.symbiotic.core.contracts.mesh.RequestOptions
import ai.symbiotic.core.contracts.mesh.orThrow
import ai.symbiotic.core.host.CoResidentPair
import ai.symbiotic.core.host.ModelKey
import ai.symbiotic.core.host.SchedulerMode
import ai.symbiotic.core.host.install.StarterCatalog
import ai.symbiotic.core.spi.BundleManifest
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the same mixed load under each scheduler: long background jobs on one engine, short interactive
 * jobs on the other. Enable with `-e benchmark true`. The numbers go to the log.
 */
@RunWith(AndroidJUnit4::class)
class DeviceBenchmark {
  private class Sample(val interactive: Boolean, val waitMs: Long, val totalMs: Long, val warm: Boolean, val late: Boolean, val valid: Boolean)

  private val container = ApplicationProvider.getApplicationContext<SymbioticApplication>().container
  private val background = StarterCatalog.qwen3LiteRt
  private val interactive = StarterCatalog.qwen25Gguf

  @Test
  fun compareSchedulers() = runBlocking {
    assumeTrue("Not requested", InstrumentationRegistry.getArguments().getString("benchmark") == "true")
    withTimeout(60.minutes) {
      container.installer.ensureInstalled(background.digest)
      container.installer.ensureInstalled(interactive.digest)
      measure("fifo", SchedulerMode.FIFO)
      measure("priority", SchedulerMode.PRIORITY)
      // Last, because the pair stays on the list for this device. Ask for it only where both models fit.
      if (InstrumentationRegistry.getArguments().getString("coResidency") == "true") {
        val keys = listOf(key(background), key(interactive))
        val peak = keys.sumOf { container.profiles.profile(it).peakMemoryBytes ?: 0 }
        container.profiles.allowCoResidency(CoResidentPair(keys[0], keys[1], peak))
        measure("co-residency", SchedulerMode.PRIORITY)
      }
    }
  }

  private suspend fun measure(name: String, mode: SchedulerMode) {
    container.host.evictIdleModels()
    container.host.schedulerMode = mode
    val samples = try {
      coroutineScope {
        val long = List(ROUNDS) { async { run(background, "Write a short story about the number $it.", 120, JobPriority.BACKGROUND, 600_000) } }
        val short = List(ROUNDS) {
          async {
            delay((it * 3_000).milliseconds)
            run(interactive, "What is $it plus one? Answer with the number.", 8, JobPriority.INTERACTIVE, 30_000)
          }
        }
        (long + short).awaitAll()
      }
    } finally {
      container.host.schedulerMode = SchedulerMode.PRIORITY
    }
    report(name, "interactive", samples.filter { it.interactive })
    report(name, "background", samples.filter { !it.interactive })
    val loaded = container.device.memoryBytes()
    container.host.evictIdleModels()
    log("$name memory: ${mib(loaded)} loaded, ${mib(container.device.memoryBytes())} after unloading")
    assertTrue("An answer was empty", samples.all { it.valid || it.late })
  }

  private suspend fun run(model: BundleManifest, prompt: String, tokens: Int, priority: JobPriority, limitMs: Long): Sample {
    val outcome = container.host.submit(
      GenerateText,
      GenerateTextInput(listOf(ChatMessage(ChatRole.USER, prompt)), maxOutputTokens = tokens),
      RequestOptions(
        "benchmark", UUID.randomUUID().toString(), deadlineMs = System.currentTimeMillis() + limitMs, priority = priority,
        modelPin = ModelPin(model.digest),
      ),
    ).orThrow().await()
    val isInteractive = priority == JobPriority.INTERACTIVE
    if (outcome is Outcome.Expired) return Sample(isInteractive, limitMs, limitMs, warm = false, late = true, valid = false)
    val done: Outcome.Success<GenerateTextOutput> = outcome.orThrow()
    val r = done.receipt
    return Sample(isInteractive, r.queueWaitMs, r.totalMs, r.warmStart, late = false, valid = done.value.text.isNotBlank())
  }

  private fun report(mode: String, kind: String, samples: List<Sample>) = log(
    "$mode $kind: n=${samples.size} wait p50=${percentile(samples, 50) { it.waitMs }} p95=${percentile(samples, 95) { it.waitMs }} ms, " +
      "total p50=${percentile(samples, 50) { it.totalMs }} p95=${percentile(samples, 95) { it.totalMs }} ms, " +
      "cold=${samples.count { !it.warm && !it.late }}, missed=${samples.count { it.late }}",
  )

  private fun percentile(samples: List<Sample>, percent: Int, value: (Sample) -> Long): Long =
    samples.map(value).sorted()[(samples.size * percent + 99) / 100 - 1]

  private fun key(model: BundleManifest) = ModelKey(model.pluginIds.single(), model.digest)

  private fun mib(bytes: Long?) = "${(bytes ?: 0) shr 20} MiB"

  private fun log(text: String) {
    Log.i("SymbioticGate", "benchmark $text")
  }

  private companion object {
    const val ROUNDS = 5
  }
}
