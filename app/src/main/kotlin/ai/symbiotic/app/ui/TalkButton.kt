package ai.symbiotic.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/** Starts and stops recording, and asks for the microphone the first time. */
@Composable
fun TalkButton(
  recording: Boolean,
  startLabel: String,
  stopLabel: String,
  onStart: () -> Unit,
  onStop: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
) {
  val context = LocalContext.current
  val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    if (granted) onStart()
  }
  if (recording) {
    Button(onClick = onStop, modifier = modifier) { Text(stopLabel) }
  } else {
    FilledTonalButton(
      onClick = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) onStart() else permission.launch(Manifest.permission.RECORD_AUDIO)
      },
      modifier = modifier,
      enabled = enabled,
    ) {
      Text(startLabel)
    }
  }
}
