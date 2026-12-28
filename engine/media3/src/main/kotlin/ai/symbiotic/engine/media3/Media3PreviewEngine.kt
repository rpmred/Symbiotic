package ai.symbiotic.engine.media3

import ai.symbiotic.core.domain.CompositionSpec
import android.content.Context
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.DebugViewProvider
import androidx.media3.common.Player
import androidx.media3.common.SurfaceInfo
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.VideoGraph
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MultipleInputVideoGraph
import androidx.media3.transformer.Composition
import androidx.media3.transformer.CompositionPlayer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated preview boundary so Media3 `@ExperimentalApi` stays confined to `:engine:media3`.
 * Uses `CompositionPlayer` ONLY — zero ExoPlayer fallback, zero preview/export drift.
 */
interface PreviewEngine {
  val player: Player?

  @OptIn(UnstableApi::class)
  fun setVideoSurface(surface: Surface, size: Size)

  fun addListener(listener: Player.Listener)

  fun removeListener(listener: Player.Listener)

  fun load(spec: CompositionSpec, startPositionMs: Long = 0L)

  fun play()

  fun pause()

  fun seekTo(positionMs: Long)

  fun setScrubbingModeEnabled(enabled: Boolean)

  fun release()
}

@OptIn(UnstableApi::class, ExperimentalApi::class)
class Media3PreviewEngine(
  private val context: Context,
  private val compositionBuilder: Media3CompositionBuilder = Media3CompositionBuilder(context.applicationContext),
) : PreviewEngine {

  private var compositionPlayer: CompositionPlayer? = null
  private var currentGraphWatch: EndOfInputWatchingVideoGraphFactory? = null
  private var currentRequiresMultiInput: Boolean? = null
  private var currentSpec: CompositionSpec? = null
  private var currentComposition: Composition? = null
  private var boundSurface: Surface? = null
  private var boundSurfaceSize: Size? = null
  private val listeners = linkedSetOf<Player.Listener>()
  private var scrubbingEnabled = false

  override val player: Player?
    get() = compositionPlayer

  override fun setVideoSurface(surface: Surface, size: Size) {
    boundSurface = surface
    boundSurfaceSize = size
    compositionPlayer?.setVideoSurface(surface, size)
  }

  override fun addListener(listener: Player.Listener) {
    listeners += listener
    compositionPlayer?.addListener(listener)
  }

  override fun removeListener(listener: Player.Listener) {
    listeners -= listener
    compositionPlayer?.removeListener(listener)
  }

  override fun load(spec: CompositionSpec, startPositionMs: Long) {
    val composition = compositionBuilder.build(spec)
    currentSpec = spec
    currentComposition = composition
    val needMulti = spec.requiresMultiInputVideoGraph
    val mustRecreate = compositionPlayer == null ||
      currentRequiresMultiInput != needMulti ||
      currentGraphWatch?.hasEnded == true

    val active = if (mustRecreate) {
      recreatePlayer(needMulti)
    } else {
      compositionPlayer!!
    }
    active.setComposition(composition, startPositionMs)
    active.prepare()
  }

  override fun play() {
    val p = ensureFreshPlayerIfSpent() ?: return
    p.play()
  }

  override fun pause() {
    compositionPlayer?.pause()
  }

  override fun seekTo(positionMs: Long) {
    val existing = compositionPlayer ?: return
    val comp = currentComposition ?: return
    val needMulti = currentRequiresMultiInput ?: false
    val wasPlaying = existing.playWhenReady && existing.playbackState != Player.STATE_ENDED

    // Media3 1.12's MultipleInputVideoGraph can stall on mid-stream seekTo across item boundaries
    // and never resets DefaultVideoCompositor.isInputEnded after EOS. Reloading at startPositionMs
    // keeps preview 100% on CompositionPlayer (same Composition as Transformer) with zero stalls.
    if (needMulti || currentGraphWatch?.hasEnded == true || existing.playbackState == Player.STATE_ENDED) {
      val fresh = recreatePlayer(needMulti)
      fresh.setComposition(comp, positionMs)
      fresh.playWhenReady = wasPlaying
      fresh.prepare()
    } else {
      existing.seekTo(positionMs)
    }
  }

  override fun setScrubbingModeEnabled(enabled: Boolean) {
    scrubbingEnabled = enabled
    compositionPlayer?.setScrubbingModeEnabled(enabled)
  }

  override fun release() {
    compositionPlayer?.let { p ->
      listeners.forEach { p.removeListener(it) }
      p.release()
    }
    compositionPlayer = null
    currentGraphWatch = null
    currentRequiresMultiInput = null
  }

  /**
   * Media3 1.12's `DefaultVideoCompositor` marks an input permanently ended after `signalEndOfInputSource`
   * (`checkState(!inputSource.isInputEnded)`). If EOS fired, transparently recycle `CompositionPlayer`
   * with the exact same compiled `Composition` before resuming or seeking.
   */
  private fun ensureFreshPlayerIfSpent(startPositionMs: Long = 0L): CompositionPlayer? {
    val existing = compositionPlayer ?: return null
    val comp = currentComposition ?: return existing
    val needMulti = currentRequiresMultiInput ?: false
    if (currentGraphWatch?.hasEnded == true || existing.playbackState == Player.STATE_ENDED) {
      val fresh = recreatePlayer(needMulti)
      fresh.setComposition(comp, startPositionMs)
      fresh.prepare()
      return fresh
    }
    return existing
  }

  private fun recreatePlayer(useMultiInput: Boolean): CompositionPlayer {
    compositionPlayer?.let { old ->
      listeners.forEach { old.removeListener(it) }
      old.release()
    }
    val builder = CompositionPlayer.Builder(context)
    if (useMultiInput) {
      val watch = EndOfInputWatchingVideoGraphFactory(MultipleInputVideoGraph.Factory())
      currentGraphWatch = watch
      builder.setVideoGraphFactory(watch)
    } else {
      currentGraphWatch = null
    }
    val created = builder.build()
    listeners.forEach { created.addListener(it) }
    val surface = boundSurface
    val size = boundSurfaceSize
    if (surface != null && size != null) {
      created.setVideoSurface(surface, size)
    }
    if (scrubbingEnabled) {
      created.setScrubbingModeEnabled(true)
    }
    compositionPlayer = created
    currentRequiresMultiInput = useMultiInput
    return created
  }
}

@OptIn(UnstableApi::class)
internal class EndOfInputWatchingVideoGraphFactory(
  private val delegate: VideoGraph.Factory,
) : VideoGraph.Factory {
  private val ended = AtomicBoolean(false)
  val hasEnded: Boolean get() = ended.get()

  override fun create(
    context: Context,
    outputColorInfo: ColorInfo,
    debugViewProvider: DebugViewProvider,
    listener: VideoGraph.Listener,
    listenerExecutor: Executor,
    initialTimestampOffsetUs: Long,
    renderFramesAutomatically: Boolean,
  ): VideoGraph {
    val graph = delegate.create(
      context,
      outputColorInfo,
      debugViewProvider,
      listener,
      listenerExecutor,
      initialTimestampOffsetUs,
      renderFramesAutomatically,
    )
    return object : VideoGraph by graph {
      override fun signalEndOfInput(inputIndex: Int) {
        ended.set(true)
        graph.signalEndOfInput(inputIndex)
      }

      override fun setOutputSurfaceInfo(outputSurfaceInfo: SurfaceInfo?) =
        graph.setOutputSurfaceInfo(outputSurfaceInfo)

      override fun setCompositorSettings(videoCompositorSettings: VideoCompositorSettings) =
        graph.setCompositorSettings(videoCompositorSettings)
    }
  }

  override fun supportsMultipleInputs(): Boolean = delegate.supportsMultipleInputs()
}
