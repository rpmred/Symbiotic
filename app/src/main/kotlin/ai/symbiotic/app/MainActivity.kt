package ai.symbiotic.app

import ai.symbiotic.app.ui.theme.SymbioticTheme
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    val studioPath = intent?.getStringExtra(EXTRA_STUDIO_VIDEO_PATH).orEmpty()
    val studioTitle = intent?.getStringExtra(EXTRA_STUDIO_TITLE).orEmpty().ifBlank { "Symbiotic Studio" }

    enableEdgeToEdge()
    setContent {
      SymbioticTheme {
        Surface(
          modifier = Modifier.fillMaxSize(),
          color = MaterialTheme.colorScheme.background,
        ) {
          MainNavigation(
            initialStudioVideoPath = studioPath,
            initialStudioTitle = studioTitle,
          )
        }
      }
    }
  }

  companion object {
    const val EXTRA_STUDIO_VIDEO_PATH = "studio_video_path"
    const val EXTRA_STUDIO_TITLE = "studio_title"
  }
}
