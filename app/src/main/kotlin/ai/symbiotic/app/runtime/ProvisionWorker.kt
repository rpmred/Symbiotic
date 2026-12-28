package ai.symbiotic.app.runtime

import ai.symbiotic.app.SymbioticApplication
import ai.symbiotic.core.contracts.mesh.Digest
import ai.symbiotic.core.host.install.InstallException
import ai.symbiotic.core.host.install.StarterCatalog
import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Installs one bundle in the background. The installer resumes partial files, so a retry loses nothing. */
class ProvisionWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
  override suspend fun doWork(): Result {
    val container = (applicationContext as SymbioticApplication).container
    val digest = Digest(inputData.getString(KEY_DIGEST) ?: return Result.failure())
    return try {
      container.installer.ensureInstalled(digest)
      if (digest == StarterCatalog.sceneModel.digest) container.useSceneModel()
      Result.success()
    } catch (e: InstallException) {
      if (e.retryable) Result.retry() else Result.failure()
    } catch (_: IOException) {
      Result.retry()
    }
  }

  companion object {
    private const val KEY_DIGEST = "digest"

    fun enqueue(context: Context, digest: Digest) {
      val request = OneTimeWorkRequestBuilder<ProvisionWorker>()
        .setInputData(workDataOf(KEY_DIGEST to digest.sha256Hex))
        .setConstraints(
          Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).setRequiresStorageNotLow(true).build(),
        )
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .build()
      WorkManager.getInstance(context).enqueueUniqueWork("provision-${digest.sha256Hex}", ExistingWorkPolicy.KEEP, request)
    }
  }
}
