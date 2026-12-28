package ai.symbiotic.app

import ai.symbiotic.adapter.comfyui.awaitOutputs
import ai.symbiotic.core.contracts.*
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Only run against disposable servers. These tests create real sources, jobs and audio. */
class LiveServicesTest {
  private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SymbioticApplication
  private val services = app.container
  private val tag = "lantern" + UUID.randomUUID().toString().replace("-", "").take(9)
  private fun config(kind: ServiceKind) = ServiceNodeConfig(kind, "http://127.0.0.1:${kind.defaultPort}")

  @Before fun enabled() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("live") == "true")
  }

  @Test fun voiceRoundTrip() {
    runBlocking {
      val adapter = requireNotNull(services.registry.capabilityFor<SpeechSynthesisCapability>(ServiceKind.VOICEBOX))
      val config = config(ServiceKind.VOICEBOX)
      val voice = adapter.listVoices(config).first { it.id == "kokoro:af_heart" }
      val input = "The lighthouse keeper packed three oranges for the morning ferry. Ticket number ${System.currentTimeMillis() % 999}."
      val audio = adapter.synthesize(config, SpeechSynthesisRequest(input, voice.id))
      assertEquals("RIFF", audio.bytes.decodeToString(0,4))
      File(app.filesDir, "voicebox.wav").writeBytes(audio.bytes)
      val transcript = requireNotNull(services.registry.capabilityFor<SpeechRecognitionCapability>(ServiceKind.VOICEBOX))
        .transcribe(config, audio.bytes, model = "whisper-base")
      File(app.filesDir, "voicebox.txt").writeText("$input\n${transcript.text}")
      assertTrue(transcript.text, transcript.text.contains("lighthouse", true) && transcript.text.contains("oranges", true))
    }
  }

  @Test fun researchRoundTrip() {
    runBlocking {
      val c = config(ServiceKind.OPEN_NOTEBOOK)
      val adapter = requireNotNull(services.registry.capabilityFor<KnowledgeCapability>(ServiceKind.OPEN_NOTEBOOK))
      val notebook = adapter.createNotebook(c, "Field journal $tag")
      assertTrue(adapter.listNotebooks(c).any { it.id == notebook.id })
      val source = adapter.addSource(c, SourceIngestRequest(notebook.id, "Observation $tag", "The harbor gate was painted jade. Reference $tag."))
      val hit = withTimeout(30_000) {
        var match: KnowledgeSearchHit? = null
        while (match == null) {
          delay(700)
          match = adapter.search(c, tag).firstOrNull { it.id == source.id || it.title.contains(tag) }
        }
        match
      }
      File(app.filesDir, "search.txt").writeText("${notebook.id} ${source.id} $tag $hit")
      assertTrue(hit.id.isNotBlank() && hit.snippet.contains("jade"))
    }
  }

  @Test fun imageAndMovie() {
    runBlocking {
      val c = config(ServiceKind.COMFY_UI)
      val adapter = requireNotNull(services.registry.capabilityFor<MediaGraphCapability>(ServiceKind.COMFY_UI))
      val color = (System.nanoTime() and 0xffffffL).toInt()
      val graph = """
        {
          "1":{"class_type":"EmptyImage","inputs":{"width":320,"height":192,"batch_size":1,"color":$color}},
          "2":{"class_type":"SaveImage","inputs":{"images":["1",0],"filename_prefix":"$tag"}},
          "3":{"class_type":"EmptyImage","inputs":{"width":320,"height":192,"batch_size":7,"color":${color xor 0xffffff}}},
          "4":{"class_type":"ImageBatch","inputs":{"image1":["1",0],"image2":["3",0]}},
          "5":{"class_type":"CreateVideo","inputs":{"images":["4",0],"fps":8.0}},
          "6":{"class_type":"SaveVideo","inputs":{"video":["5",0],"filename_prefix":"$tag","format":"auto","format.codec":"auto"}}
        }
      """.trimIndent()
      val job = adapter.submitWorkflow(c, graph, tag)
      val refs = adapter.awaitOutputs(c, job.promptId, 60_000)
      val png = adapter.fetchAssetBytes(c, refs.first { it.filename.endsWith(".png") })
      val bitmap = requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size))
      assertEquals(320,bitmap.width)
      assertEquals(color, bitmap.getPixel(0,0) and 0xffffff)
      val movie = File(app.filesDir, "comfy.mp4")
      movie.writeBytes(adapter.fetchAssetBytes(c, refs.first { it.filename.endsWith(".mp4") }))
      val retriever = MediaMetadataRetriever()
      try {
        retriever.setDataSource(movie.path)
        assertEquals("1000", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
        assertNotNull(retriever.frameAtTime)
      } finally { retriever.release() }
      File(app.filesDir, "comfy.png").writeBytes(png)
      File(app.filesDir, "comfy.txt").writeText("$tag $color ${job.promptId} $refs")
    }
  }

  @Test fun generateWithCheckpoint() {
    val checkpoint = InstrumentationRegistry.getArguments().getString("checkpoint")
    assumeTrue(checkpoint != null)
    val prompt = "An emerald lighthouse above a rocky cove at dusk, amber windows, indigo sky, travel illustration"
    val seed = kotlin.random.Random.nextLong(1L shl 48)
    val graph = ai.symbiotic.adapter.comfyui.PromptWorkflow.build(prompt, requireNotNull(checkpoint), true, seed)
    runBlocking {
      val c = config(ServiceKind.COMFY_UI)
      val adapter = requireNotNull(services.registry.capabilityFor<MediaGraphCapability>(ServiceKind.COMFY_UI))
      val job = adapter.submitWorkflow(c, graph, tag)
      val refs = adapter.awaitOutputs(c, job.promptId)
      val images = refs.filter { it.filename.endsWith(".png") }
      assertEquals(2, images.size)
      val frames = images.map { adapter.fetchAssetBytes(c, it) }
      assertFalse(frames.first().contentEquals(frames.last()))
      frames.forEachIndexed { index, bytes ->
        assertEquals(384, BitmapFactory.decodeByteArray(bytes, 0, bytes.size).width)
        File(app.filesDir, "lighthouse-$index.png").writeBytes(bytes)
      }
      val movie = File(app.filesDir, "lighthouse.mp4")
      movie.writeBytes(adapter.fetchAssetBytes(c, refs.first { it.filename.endsWith(".mp4") }))
      val reader = MediaMetadataRetriever()
      try {
        reader.setDataSource(movie.path)
        assertEquals("2000", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
        val first = requireNotNull(reader.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST))
        val last = requireNotNull(reader.getFrameAtTime(1_900_000, MediaMetadataRetriever.OPTION_CLOSEST))
        assertFalse(first.sameAs(last))
      } finally { reader.release() }
      File(app.filesDir, "lighthouse.txt").writeText("$prompt\nSeed $seed\nJob ${job.promptId}")
    }
  }

  @Test fun companionRoundTrip() {
    runBlocking {
      val session = requireNotNull(services.registry.capabilityFor<RealtimeDuplexCapability>(ServiceKind.AIRI)).openSession(config(ServiceKind.AIRI))
      try {
        val message = "Lantern $tag. It is raining at the harbor. What should I bring to stay dry?"
        session.sendText(message)
        val reply = withTimeout(12_000) {
          session.events.filterIsInstance<DuplexEvent.TextChunk>().first()
        }
        assertTrue(reply.text, listOf("umbrella", "raincoat", "waterproof").any { reply.text.contains(it, true) })
        File(app.filesDir, "airi.txt").writeText("$message\n${reply.text}")
      } finally { session.close() }
    }
  }
}
