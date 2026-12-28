package ai.symbiotic.app.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Extract at most 12 fps, skipping elapsed frames when the server is slow. */
internal fun videoFrames(context: Context, uri: Uri): Flow<ByteArray> = flow {
  val reader = MediaMetadataRetriever()
  try {
    reader.setDataSource(context, uri)
    val duration = checkNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
    val start = SystemClock.elapsedRealtime()
    var next = 0L
    while (next < duration) {
      delay((next - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
      val time = maxOf(next, SystemClock.elapsedRealtime() - start)
      if (time >= duration) break
      val frame = reader.getScaledFrameAtTime(time * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 640, 640)
        ?: error("No video frame available")
      val out = ByteArrayOutputStream()
      check(frame.compress(Bitmap.CompressFormat.JPEG, 85, out))
      frame.recycle()
      emit(out.toByteArray())
      next = time + 84
    }
  } finally { reader.release() }
}.flowOn(Dispatchers.IO).buffer(0)
