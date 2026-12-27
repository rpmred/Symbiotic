package ai.symbiotic.app.ui.mesh

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag

/**
 * Says which hosts Android is blocking. The button opens system settings because Android stops
 * showing the permission dialog after two refusals.
 */
@Composable
fun LocalNetworkNotice(hosts: Collection<String>, modifier: Modifier = Modifier) {
  val context = LocalContext.current
  Column(modifier = modifier.testTag("local_network_notice")) {
    Text(
      text = "Android is blocking ${hosts.distinct().joinToString()}. " +
        "To connect, allow Nearby devices in this app's permissions.",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.error,
      modifier = Modifier.testTag("local_network_message"),
    )
    OutlinedButton(
      onClick = {
        context.startActivity(
          Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
          ),
        )
      },
      modifier = Modifier.testTag("local_network_settings"),
    ) {
      Text("Open settings")
    }
  }
}
