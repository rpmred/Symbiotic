package ai.symbiotic.app.ui.studio

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StudioScreen(
  initialVideoPath: String,
  title: String,
  viewModel: StudioViewModel,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()

  LaunchedEffect(initialVideoPath, title) {
    viewModel.loadInitialOrDefault(initialVideoPath, title)
  }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    topBar = {
      TopAppBar(
        title = { Text(uiState.title) },
        navigationIcon = {
          IconButton(onClick = onBack, modifier = Modifier.testTag("studio_back")) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
          }
        },
        actions = {
          IconButton(
            onClick = viewModel::undo,
            enabled = uiState.canUndo,
            modifier = Modifier.testTag("studio_undo"),
          ) {
            Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo")
          }
          IconButton(
            onClick = viewModel::redo,
            enabled = uiState.canRedo,
            modifier = Modifier.testTag("studio_redo"),
          ) {
            Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo")
          }
        },
      )
    },
  ) { innerPadding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding)
        .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      // Dominant primary Media3 CompositionPlayer viewport (weight 1f keeps >= 65% of screen height).
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .weight(1f)
          .clip(RoundedCornerShape(20.dp))
          .background(MaterialTheme.colorScheme.scrim)
          .testTag("studio_preview_viewport"),
        contentAlignment = Alignment.Center,
      ) {
        if (uiState.loadedPath.isNotBlank()) {
          AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
              SurfaceView(ctx).apply {
                holder.addCallback(
                  object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                      viewModel.attachSurface(holder.surface, width.coerceAtLeast(1), height.coerceAtLeast(1))
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                      viewModel.attachSurface(holder.surface, width, height)
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                      viewModel.detachSurface()
                    }
                  },
                )
              }
            },
          )
        } else {
          Text(
            text = "No studio clip staged yet",
            color = MaterialTheme.colorScheme.inverseOnSurface,
            style = MaterialTheme.typography.bodyMedium,
          )
        }
      }

      if (uiState.isExporting) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
      }

      // Role controls card — strictly obeys max 2 adjacent labels per primary label.
      ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "Media3 Composition · Rev ${uiState.revision}",
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.testTag("studio_revision"),
            )
            Text(
              text = uiState.playbackLabel,
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.primary,
              modifier = Modifier.testTag("studio_playback_label"),
            )
          }

          val subtitle = uiState.lastExportSummary
            ?: if (uiState.widthPx > 0) {
              "${uiState.widthPx}×${uiState.heightPx} · ${String.format(Locale.US, "%.1f", uiState.durationMs / 1000.0)}s"
            } else {
              "CompositionPlayer + Transformer"
            }
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("studio_meta_summary"),
          )

          uiState.errorMessage?.let { err ->
            Text(
              text = err,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
              modifier = Modifier.testTag("studio_error"),
            )
          }

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            FilledTonalButton(
              onClick = viewModel::togglePlayPause,
              enabled = uiState.loadedPath.isNotBlank(),
              modifier = Modifier
                .weight(1f)
                .testTag("studio_play_pause"),
            ) {
              Text(if (uiState.isPlaying) "Pause" else "Play")
            }
            OutlinedButton(
              onClick = { viewModel.toggleLowerThirdOverlay(uiState.overlayText) },
              enabled = uiState.loadedPath.isNotBlank(),
              modifier = Modifier
                .weight(1f)
                .testTag("studio_overlay_toggle"),
            ) {
              Text(if (uiState.hasOverlay) "Hide Title" else "Add Title")
            }
          }

          Button(
            onClick = { viewModel.exportCurrentProject() },
            enabled = uiState.loadedPath.isNotBlank() && !uiState.isExporting,
            modifier = Modifier
              .fillMaxWidth()
              .testTag("studio_export_button"),
          ) {
            Text(if (uiState.isExporting) "Exporting..." else "Export MP4")
          }
        }
      }
    }
  }
}
