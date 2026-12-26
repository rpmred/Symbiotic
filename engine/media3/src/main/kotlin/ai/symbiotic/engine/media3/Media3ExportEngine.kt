package ai.symbiotic.engine.media3

import ai.symbiotic.core.domain.CompositionSpec
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class Media3ExportOutcome(
  val outputFile: File,
  val durationMs: Long,
  val fileSizeBytes: Long,
  val widthPx: Int,
  val heightPx: Int,
  val hasAudio: Boolean,
)

/**
 * Exports the EXACT same [Composition] used by [Media3PreviewEngine] through Media3 [Transformer].
 */
@OptIn(UnstableApi::class)
class Media3ExportEngine(
  private val context: Context,
  private val compositionBuilder: Media3CompositionBuilder = Media3CompositionBuilder(context.applicationContext),
) {
  suspend fun export(spec: CompositionSpec, outputFile: File): Media3ExportOutcome {
    val composition = compositionBuilder.build(spec)
    return exportComposition(composition, outputFile)
  }

  suspend fun exportComposition(composition: Composition, outputFile: File): Media3ExportOutcome =
    suspendCancellableCoroutine { cont ->
      outputFile.parentFile?.mkdirs()
      if (outputFile.exists()) outputFile.delete()

      val mainHandler = Handler(Looper.getMainLooper())
      var transformer: Transformer? = null

      mainHandler.post {
        val t = Transformer.Builder(context)
          .setVideoMimeType(MimeTypes.VIDEO_H264)
          .setAudioMimeType(MimeTypes.AUDIO_AAC)
          .addListener(
            object : Transformer.Listener {
              override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                if (cont.isActive) {
                  cont.resume(
                    Media3ExportOutcome(
                      outputFile = outputFile,
                      durationMs = exportResult.approximateDurationMs,
                      fileSizeBytes = outputFile.length(),
                      widthPx = exportResult.width,
                      heightPx = exportResult.height,
                      hasAudio = exportResult.audioEncoderName != null || exportResult.audioMimeType != null,
                    ),
                  )
                }
              }

              override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException,
              ) {
                if (cont.isActive) {
                  cont.resumeWithException(exportException)
                }
              }
            },
          )
          .build()
        transformer = t
        t.start(composition, outputFile.absolutePath)
      }

      cont.invokeOnCancellation {
        mainHandler.post {
          transformer?.cancel()
        }
      }
    }
}
