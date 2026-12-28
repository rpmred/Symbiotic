package ai.symbiotic.app

import ai.symbiotic.app.media.AvatarCall
import ai.symbiotic.core.contracts.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Requires the loopback fixtures, real Voicebox, and the Sophon gateway with a test engine. */
class StreamingServicesTest {
  private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SymbioticApplication
  private val services = app.container
  private fun config(kind: ServiceKind) = ServiceNodeConfig(kind, "http://127.0.0.1:${kind.defaultPort}")

  @Before fun enabled() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("fixtures") == "true")
  }

  private fun tile(color: Int, format: Bitmap.CompressFormat): ByteArray {
    val bitmap = Bitmap.createBitmap(160, 96, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(color)
    return ByteArrayOutputStream().use {
      check(bitmap.compress(format, 95, it))
      it.toByteArray()
    }
  }

  @Test fun transformFrames() {
    runBlocking {
      val adapter = requireNotNull(services.registry.capabilityFor<VideoFrameTransformCapability>(ServiceKind.STREAMING_SWAP))
      val config = config(ServiceKind.STREAMING_SWAP)
      assertTrue(adapter.probe(config).isOperational)
      val colors = List(12) { Random.nextInt(10, 245) }
      val input = colors.asFlow().map { tile(Color.rgb(it, it, it), Bitmap.CompressFormat.JPEG) }
      val output = adapter.transform(config, input).map { bytes ->
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        Color.red(bitmap.getPixel(40,40))
      }.toList()
      assertEquals(colors.size, output.size)
      colors.zip(output).forEach { (before, after) -> assertEquals(255.0 - before, after.toDouble(), 4.0) }
      File(app.filesDir, "frames.txt").writeText("$colors -> $output")
    }
  }

  @Test fun transformGeneratedVideo() {
    val movie = File(app.filesDir, "lighthouse.mp4")
    assumeTrue(InstrumentationRegistry.getArguments().getString("video") == "true")
    assertTrue("Generate the ComfyUI movie before this test", movie.isFile)
    runBlocking {
      val source = ai.symbiotic.app.media.videoFrames(app, android.net.Uri.fromFile(movie))
      val inputs = ArrayDeque<ByteArray>()
      val frames = requireNotNull(services.registry.capabilityFor<VideoFrameTransformCapability>(ServiceKind.STREAMING_SWAP)).transform(config(ServiceKind.STREAMING_SWAP),
        source.onEach { inputs.addLast(it) })
      var count = 0
      var worstError = 0.0
      frames.collect { result ->
        val data = inputs.removeFirst()
        val before = requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size))
        val after = requireNotNull(BitmapFactory.decodeByteArray(result, 0, result.size))
        assertEquals(before.width, after.width)
        assertEquals(before.height, after.height)
        var error = 0L
        var n = 0
        for (x in 0 until before.width step 8) for (y in 0 until before.height step 8) {
          error += kotlin.math.abs(Color.green(before.getPixel(x,y)) + Color.green(after.getPixel(x,y)) - 255)
          n++
        }
        worstError = maxOf(worstError, error.toDouble() / n)
        if (count++ == 0) {
          File(app.filesDir, "input.jpg").writeBytes(data)
          File(app.filesDir, "filtered.jpg").writeBytes(result)
        }
        before.recycle()
        after.recycle()
      }
      File(app.filesDir, "video.txt").writeText("$count transformed frames. Worst mean green channel error $worstError / 255.")
      assertTrue(inputs.isEmpty() && count >= 5 && worstError < 10)
    }
  }

  @Test fun avatarSignal() {
    runBlocking {
      val adapter = requireNotNull(services.registry.capabilityFor<VideoAvatarCapability>(ServiceKind.LOCAVATAR))
      val config = config(ServiceKind.LOCAVATAR)
      assertTrue(adapter.status(config).ready)
      val png = tile(Color.rgb(Random.nextInt(255), 125, 29), Bitmap.CompressFormat.PNG)
      assertTrue(adapter.uploadPortrait(config, png).contains("loading"))
      val answer = CompletableDeferred<Unit>()
      val call = launch(Dispatchers.Main) {
        AvatarCall(app).run(adapter, config, "en", null, false) { answer.complete(Unit) }
      }
      try {
        withTimeout(25_000) { answer.await() }
        File(app.filesDir, "avatar.txt").writeText("PNG accepted and WebRTC offer/answer applied")
      } finally { call.cancelAndJoin() }
    }
  }

  @Test fun sophonAudio() {
    runBlocking {
      val config = config(ServiceKind.SOPHON_REALTIME)
      val session = requireNotNull(services.registry.capabilityFor<RealtimeDuplexCapability>(ServiceKind.SOPHON_REALTIME)).openSession(config)
      try {
        val question = "I am visiting pier ${Random.nextInt(10,99)}. It is raining. What should I bring to stay dry?"
        val audio = requireNotNull(services.registry.capabilityFor<SpeechSynthesisCapability>(ServiceKind.VOICEBOX)).synthesize(config(ServiceKind.VOICEBOX),
          SpeechSynthesisRequest(question, "kokoro:af_heart"))
        val start = audio.bytes.decodeToString(0, 44).indexOf("data")
        require(start >= 0)
        val pcm = audio.bytes.copyOfRange(start + 8, audio.bytes.size)
        val output = ByteArrayOutputStream()
        val transcript = StringBuilder()
        val reply = async {
          withTimeout(30_000) {
            session.events.first { event ->
              when (event) {
                is DuplexEvent.AudioChunk -> {
                  assertEquals(24000, event.sampleRateHz)
                  output.write(event.pcmBytes)
                }
                is DuplexEvent.TextChunk -> if (event.source == "sophon") transcript.append(event.text)
                else -> Unit
              }
              event is DuplexEvent.ProtocolFrame && event.eventType == "response.done"
            }
          }
        }
        for (i in pcm.indices step 1920) {
          session.sendAudioPcm(pcm.copyOfRange(i, minOf(i + 1920, pcm.size)))
          delay(40)
        }
        reply.await()
        val result = output.toByteArray()
        File(app.filesDir, "sophon.txt").writeText("$question\n$transcript\n${pcm.size} PCM bytes sent, ${result.size} received")
        File(app.filesDir, "sophon.wav").writeBytes(ai.symbiotic.app.audio.AndroidAudioBridge.wrapPcm16AsWav(result, 24000))
        assertTrue(transcript.toString(), listOf("umbrella", "raincoat", "waterproof").any { transcript.contains(it, true) })
        assertTrue(result.size > 24000 && result.any { it.toInt() != 0 })
        session.interrupt()
      } finally { session.close() }
    }
  }
}
