package ai.symbiotic.app.ui.studio

import ai.symbiotic.core.domain.Beat
import ai.symbiotic.core.domain.BeatKind
import ai.symbiotic.core.domain.CompositionCompiler
import ai.symbiotic.core.domain.CompositionSpec
import ai.symbiotic.core.domain.DispatchResult
import ai.symbiotic.core.domain.MediaKind
import ai.symbiotic.core.domain.MediaRef
import ai.symbiotic.core.domain.OverlayRole
import ai.symbiotic.core.domain.OverlaySpec
import ai.symbiotic.core.domain.Project
import ai.symbiotic.core.domain.ProjectCommand
import ai.symbiotic.core.domain.ProjectStore
import ai.symbiotic.engine.media3.Media3ExportEngine
import ai.symbiotic.engine.media3.Media3ExportOutcome
import ai.symbiotic.engine.media3.Media3PreviewEngine
import ai.symbiotic.engine.media3.PreviewEngine
import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class StudioUiState(
  val title: String = "Symbiotic Studio",
  val loadedPath: String = "",
  val revision: Long = 0L,
  val durationMs: Long = 0L,
  val widthPx: Int = 0,
  val heightPx: Int = 0,
  val hasAudioTrack: Boolean = false,
  val hasOverlay: Boolean = false,
  val overlayText: String = "SYMBIOTIC · BLACK EYES",
  val canUndo: Boolean = false,
  val canRedo: Boolean = false,
  val isPlaying: Boolean = false,
  val playbackLabel: String = "Idle",
  val isExporting: Boolean = false,
  val lastExportSummary: String? = null,
  val lastExportPath: String? = null,
  val errorMessage: String? = null,
)

class StudioViewModel(
  private val appContext: Context,
) : ViewModel() {

  val previewEngine: PreviewEngine = Media3PreviewEngine(appContext)
  private val exportEngine = Media3ExportEngine(appContext)

  private var store = ProjectStore(Project(id = "studio-empty", revision = 0L))
  private var latestSpec: CompositionSpec? = null

  private val _uiState = MutableStateFlow(StudioUiState())
  val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

  private val playerListener = object : Player.Listener {
    override fun onPlaybackStateChanged(playbackState: Int) {
      val label = when (playbackState) {
        Player.STATE_IDLE -> "Idle"
        Player.STATE_BUFFERING -> "Buffering"
        Player.STATE_READY -> if (previewEngine.player?.isPlaying == true) "Playing" else "Ready"
        Player.STATE_ENDED -> "Ended"
        else -> "Unknown"
      }
      _uiState.update {
        it.copy(
          playbackLabel = label,
          isPlaying = previewEngine.player?.isPlaying == true,
        )
      }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
      _uiState.update {
        it.copy(
          isPlaying = isPlaying,
          playbackLabel = if (isPlaying) "Playing" else it.playbackLabel,
        )
      }
    }

    override fun onPlayerError(error: PlaybackException) {
      _uiState.update {
        it.copy(
          isPlaying = false,
          playbackLabel = "Error",
          errorMessage = error.message ?: "Media3 playback error",
        )
      }
    }
  }

  init {
    previewEngine.addListener(playerListener)
  }

  @OptIn(UnstableApi::class)
  fun attachSurface(surface: Surface, width: Int, height: Int) {
    if (width <= 0 || height <= 0) return
    previewEngine.setVideoSurface(surface, Size(width, height))
    latestSpec?.let { spec ->
      if (previewEngine.player == null) {
        previewEngine.load(spec, 0L)
        previewEngine.play()
      }
    }
  }

  fun detachSurface() {
    previewEngine.pause()
  }

  fun loadInitialOrDefault(initialPath: String, title: String) {
    if (initialPath.isNotBlank() && initialPath == _uiState.value.loadedPath) return
    val resolved = when {
      initialPath.isNotBlank() -> File(initialPath)
      else -> findDefaultStudioVideo()
    }
    if (resolved == null || !resolved.isFile) {
      _uiState.update {
        it.copy(
          title = title,
          playbackLabel = "No media loaded",
          errorMessage = if (initialPath.isNotBlank()) "File not found: $initialPath" else null,
        )
      }
      return
    }
    loadVideoFile(resolved, title)
  }

  fun loadVideoFile(file: File, title: String = file.nameWithoutExtension) {
    viewModelScope.launch {
      _uiState.update { it.copy(title = title, errorMessage = null, playbackLabel = "Loading...") }
      val meta = runCatching { withContext(Dispatchers.IO) { probeVideoFile(file) } }.getOrElse { err ->
        _uiState.update { it.copy(playbackLabel = "Error", errorMessage = err.message ?: "Failed to read media") }
        return@launch
      }

      val uriStr = Uri.fromFile(file).toString()
      val videoRef = MediaRef(
        uri = uriStr,
        kind = MediaKind.VIDEO,
        durationUs = meta.durationUs,
        widthPx = meta.widthPx,
        heightPx = meta.heightPx,
        sourceService = "studio",
      )
      val voiceRef = if (meta.hasAudio) {
        MediaRef(
          uri = uriStr,
          kind = MediaKind.AUDIO,
          durationUs = meta.durationUs,
          sourceService = "studio",
        )
      } else {
        null
      }

      val project = Project(
        id = "studio-${file.nameWithoutExtension}",
        revision = 0L,
        outputWidthPx = meta.widthPx,
        outputHeightPx = meta.heightPx,
        beats = listOf(
          Beat(
            id = "b1",
            kind = BeatKind.HOOK,
            script = title,
            voice = voiceRef,
            anchor = videoRef,
          ),
        ),
      )
      store = ProjectStore(project)
      compileAndLoadPreview(autoPlay = true, loadedPath = file.absolutePath, hasAudio = meta.hasAudio)
    }
  }

  fun togglePlayPause() {
    val player = previewEngine.player
    if (player == null) {
      latestSpec?.let { spec ->
        previewEngine.load(spec, 0L)
        previewEngine.play()
      }
      return
    }
    if (player.isPlaying) {
      previewEngine.pause()
    } else if (player.playbackState == Player.STATE_ENDED) {
      previewEngine.seekTo(0L)
      previewEngine.play()
    } else {
      previewEngine.play()
    }
  }

  fun replayFromStart() {
    if (latestSpec == null) return
    previewEngine.seekTo(0L)
    previewEngine.play()
  }

  fun toggleLowerThirdOverlay(text: String) {
    val current = store.project.value
    val beat = current.beats.firstOrNull() ?: return
    val existing = beat.overlays.firstOrNull { it.id == "studio-lt" }
    val cmd = if (existing != null) {
      ProjectCommand.RemoveOverlay(beatId = beat.id, overlayId = existing.id)
    } else {
      ProjectCommand.AddOverlay(
        beatId = beat.id,
        overlay = OverlaySpec(
          id = "studio-lt",
          role = OverlayRole.LOWER_THIRD,
          text = text.ifBlank { "SYMBIOTIC" },
          offsetInBeatUs = 0L,
          durationUs = beat.durationUs.coerceAtLeast(1_000_000L),
          centerX = 0f,
          centerY = -0.74f,
        ),
      )
    }
    viewModelScope.launch {
      when (val res = store.dispatch(listOf(cmd), baseRevision = current.revision, origin = "studio-ui")) {
        is DispatchResult.Applied, is DispatchResult.AlreadyApplied -> {
          _uiState.update { it.copy(overlayText = text, errorMessage = null) }
          compileAndLoadPreview(autoPlay = true)
        }
        is DispatchResult.Conflict -> {
          _uiState.update { it.copy(errorMessage = "The project changed. Review the current edit and try again.") }
        }
        is DispatchResult.Rejected -> {
          _uiState.update { it.copy(errorMessage = res.reason) }
        }
      }
    }
  }

  fun undo() {
    viewModelScope.launch {
      if (store.undo() != null) {
        compileAndLoadPreview(autoPlay = false)
      }
    }
  }

  fun redo() {
    viewModelScope.launch {
      if (store.redo() != null) {
        compileAndLoadPreview(autoPlay = false)
      }
    }
  }

  fun exportCurrentProject(outputName: String = "ryan_black_eyes.mp4") {
    val spec = latestSpec ?: run {
      _uiState.update { it.copy(errorMessage = "Load a video before exporting") }
      return
    }
    viewModelScope.launch {
      _uiState.update { it.copy(isExporting = true, errorMessage = null, lastExportSummary = "Exporting via Media3 Transformer...") }
      runCatching {
        val staging = File(appContext.cacheDir, outputName)
        val outcome: Media3ExportOutcome = exportEngine.export(spec, staging)
        val publishedPath = withContext(Dispatchers.IO) {
          publishToMoviesSymbiotic(staging, outputName)
        }
        val audioTag = if (outcome.hasAudio) "audio OK" else "video only"
        val summary = "${outcome.widthPx}×${outcome.heightPx} · ${String.format(Locale.US, "%.1f", outcome.durationMs / 1000.0)}s · $audioTag"
        _uiState.update {
          it.copy(
            isExporting = false,
            lastExportSummary = summary,
            lastExportPath = publishedPath,
          )
        }
      }.onFailure { err ->
        _uiState.update {
          it.copy(
            isExporting = false,
            lastExportSummary = null,
            errorMessage = err.message ?: "Media3 export failed",
          )
        }
      }
    }
  }

  private fun compileAndLoadPreview(
    autoPlay: Boolean,
    loadedPath: String = _uiState.value.loadedPath,
    hasAudio: Boolean = _uiState.value.hasAudioTrack,
  ) {
    val proj = store.project.value
    val spec = CompositionCompiler.compile(proj)
    latestSpec = spec
    previewEngine.load(spec, startPositionMs = 0L)
    if (autoPlay) previewEngine.play()

    val beat = proj.beats.firstOrNull()
    _uiState.update {
      it.copy(
        loadedPath = loadedPath,
        revision = proj.revision,
        durationMs = spec.totalDurationUs / 1_000L,
        widthPx = spec.outputWidthPx,
        heightPx = spec.outputHeightPx,
        hasAudioTrack = hasAudio,
        hasOverlay = beat?.overlays?.isNotEmpty() == true,
        canUndo = store.canUndo,
        canRedo = store.canRedo,
        errorMessage = null,
      )
    }
  }

  private fun findDefaultStudioVideo(): File? {
    val externalMovies = appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
    val candidates = listOfNotNull(
      externalMovies?.let { File(it, "ryan_black_eyes_input.mp4") },
      File(appContext.filesDir, "studio/ryan_black_eyes_input.mp4"),
      File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Symbiotic/ryan_black_eyes_source.mp4"),
      File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Symbiotic/symbiotic_pipeline_proof.mp4"),
    )
    return candidates.firstOrNull { it.isFile && it.length() > 0L }
  }

  private fun publishToMoviesSymbiotic(sourceFile: File, displayName: String): String {
    val resolver = appContext.contentResolver
    try {
      resolver.delete(
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        "${MediaStore.Video.Media.DISPLAY_NAME}=?",
        arrayOf(displayName),
      )
    } catch (_: Throwable) {
      // Ignore if previous entry belongs to a different UID.
    }
    val values = ContentValues().apply {
      put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
      put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
      put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Symbiotic")
      put(MediaStore.Video.Media.IS_PENDING, 1)
    }
    val uri = requireNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)) {
      "Failed to insert $displayName into MediaStore"
    }
    resolver.openOutputStream(uri)?.use { out ->
      sourceFile.inputStream().use { it.copyTo(out) }
    } ?: error("Failed to write $displayName")
    values.clear()
    values.put(MediaStore.Video.Media.IS_PENDING, 0)
    resolver.update(uri, values, null, null)
    return "/sdcard/Movies/Symbiotic/$displayName"
  }

  private data class VideoProbeMeta(
    val durationUs: Long,
    val widthPx: Int,
    val heightPx: Int,
    val hasAudio: Boolean,
  )

  private fun probeVideoFile(file: File): VideoProbeMeta {
    val retriever = MediaMetadataRetriever()
    retriever.setDataSource(file.absolutePath)
    val durationMs: Long
    val rawW: Int
    val rawH: Int
    val rot: Int
    try {
      durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        ?: error("Unable to read video duration for ${file.name}")
      rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 720
      rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 960
      rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
    } finally {
      retriever.release()
    }
    val (w, h) = if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH

    val extractor = MediaExtractor()
    extractor.setDataSource(file.absolutePath)
    val hasAudio = try {
      (0 until extractor.trackCount).any { i ->
        extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
      }
    } finally {
      extractor.release()
    }
    return VideoProbeMeta(
      durationUs = (durationMs * 1_000L).coerceAtLeast(500_000L),
      widthPx = w,
      heightPx = h,
      hasAudio = hasAudio,
    )
  }

  override fun onCleared() {
    super.onCleared()
    previewEngine.removeListener(playerListener)
    previewEngine.release()
  }

  class Factory(private val context: Context) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = StudioViewModel(context.applicationContext) as T
  }
}
