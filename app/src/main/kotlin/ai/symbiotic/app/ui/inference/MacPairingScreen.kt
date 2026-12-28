package ai.symbiotic.app.ui.inference

import ai.symbiotic.app.data.LocalNetworkAccess
import ai.symbiotic.app.ui.mesh.LocalNetworkNotice
import ai.symbiotic.core.peer.MacEndpoint
import ai.symbiotic.core.peer.PeerDiscovery
import android.net.wifi.WifiManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException

private val pairingColors = darkColorScheme(
  background = Color(0xff18191a), onBackground = Color(0xffe4e6eb),
  surface = Color(0xff242526), onSurface = Color(0xffe4e6eb),
  primary = Color(0xff65a7ff), onPrimary = Color(0xff071c38),
  secondaryContainer = Color(0xff204778), onSecondaryContainer = Color.White,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MacPairingScreen(state: InferenceUiState, viewModel: InferenceViewModel) {
  val window = LocalActivity.current?.window
  DisposableEffect(window) {
    val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
    val light = bars?.isAppearanceLightStatusBars == true
    bars?.isAppearanceLightStatusBars = false
    onDispose { bars?.isAppearanceLightStatusBars = light }
  }
  val access = viewModel.localNetworkAccess
  var granted by remember { mutableStateOf(access.isGranted()) }
  var denied by rememberSaveable { mutableStateOf(false) }
  val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
    granted = it
    denied = !it
  }
  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { granted = access.isGranted() }
  var manual by rememberSaveable { mutableStateOf(false) }
  val selected = state.selectedMac
  fun back() {
    when {
      state.busy != null -> return
      selected != null -> viewModel.showPairing(true)
      manual && state.macName == null -> manual = false
      else -> viewModel.showPairing(false)
    }
  }
  BackHandler { back() }

  MaterialTheme(colorScheme = pairingColors) {
    Scaffold(topBar = {
      TopAppBar(
        title = {
          Text(state.macName ?: state.challenge?.endpoint?.hostname ?: selected?.hostname ?: "Pair a Mac",
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = pairingColors.background),
        navigationIcon = {
          IconButton(onClick = ::back, enabled = state.busy == null) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
          }
        },
      )
    }) { padding ->
      val content = Modifier.fillMaxSize().padding(padding).imePadding().padding(16.dp)
      if (granted && selected == null && state.macName == null && !manual && state.busy == null) {
        Hosts(content, viewModel::selectMac) { manual = true }
      } else {
        Column(
          modifier = content.verticalScroll(rememberScrollState()),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) {
          when {
            state.busy != null -> {
              CircularProgressIndicator()
              Text(if (selected != null) "Connecting to ${selected.hostname}…" else "${state.busy}…", textAlign = TextAlign.Center)
            }
            state.macName != null -> {
              Icon(Icons.Default.CheckCircle, null, tint = Color(0xff68d89b))
              Text("Paired with ${state.macName}", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
              if (!granted) LocalNetworkNotice(listOf(state.macName))
              if (state.error != null) Text(state.error, color = pairingColors.error)
              FilterChip(
                selected = state.allowMac, enabled = granted,
                onClick = { viewModel.allowMac(!state.allowMac) },
                label = { Text("Allow prompts on this Mac") },
              )
              Button(onClick = { viewModel.showPairing(false) }) { Text("Done") }
              TextButton(onClick = { manual = false; viewModel.unpair() }) { Text("Forget this Mac") }
            }
            !granted -> {
              if (denied) LocalNetworkNotice(listOf("Mac discovery and pairing"))
              else Text("Allow nearby devices so Symbiotic can find and pair with a Mac on your Wi-Fi.", textAlign = TextAlign.Center)
              Button(onClick = { permission.launch(LocalNetworkAccess.PERMISSION) }) { Text("Allow nearby devices") }
            }
            state.challenge != null -> CodeEntry(state.error, viewModel::pair)
            selected != null -> {
              Text("Couldn’t connect to ${selected.hostname}", style = MaterialTheme.typography.titleMedium)
              Text(state.error ?: "Check that pairing is open on your Mac.", textAlign = TextAlign.Center)
              Button(onClick = { viewModel.selectMac(selected) }) { Text("Try again") }
            }
            manual -> ManualAddress(::back, viewModel::selectMac)
          }
        }
      }
    }
  }
}

@Composable
private fun Hosts(modifier: Modifier, connect: (MacEndpoint) -> Unit, manual: () -> Unit) {
  val context = LocalContext.current.applicationContext
  val owner = LocalLifecycleOwner.current
  var hosts by remember { mutableStateOf(emptyList<MacEndpoint>()) }
  var failed by remember { mutableStateOf(false) }
  LaunchedEffect(owner) {
    owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
      failed = false
      val lock = context.getSystemService(WifiManager::class.java)?.createMulticastLock("Symbiotic:pairing")
      try {
        lock?.acquire()
        PeerDiscovery.hosts().collect { hosts = it }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        failed = true
      } finally {
        if (lock?.isHeld == true) lock.release()
      }
    }
  }
  Column(if (hosts.isEmpty()) modifier.verticalScroll(rememberScrollState()) else modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text("Hosts", style = MaterialTheme.typography.titleMedium)
    if (hosts.isEmpty()) {
      Text(if (failed) "Discovery unavailable" else "No hosts available", modifier = Modifier.padding(vertical = 12.dp))
      Text("Open the pairing panel on your Mac and connect both devices to the same Wi-Fi.", color = pairingColors.onSurfaceVariant)
    } else {
      LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(hosts, key = { "${it.ip}:${it.port}" }) { host ->
          Card(onClick = { connect(host) }, colors = CardDefaults.cardColors(containerColor = pairingColors.surface)) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp)) {
              Icon(Icons.Default.Computer, null)
              Column {
                Text(host.hostname, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${host.ip}:${host.port}", style = MaterialTheme.typography.bodySmall, color = pairingColors.onSurfaceVariant)
              }
            }
          }
        }
      }
    }
    TextButton(onClick = manual) { Text("Can’t find your device?") }
  }
}

@Composable
private fun ManualAddress(cancel: () -> Unit, connect: (MacEndpoint) -> Unit) {
  var ip by rememberSaveable { mutableStateOf("") }
  var port by rememberSaveable { mutableStateOf(MacEndpoint.DEFAULT_PORT.toString()) }
  val endpoint = MacEndpoint.manual(ip, port)
  Text("Enter the IP address", style = MaterialTheme.typography.titleMedium)
  OutlinedTextField(
    value = ip, onValueChange = { ip = it }, singleLine = true,
    label = { Text("IP address") }, placeholder = { Text("192.168.0.1") },
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
    modifier = Modifier.fillMaxWidth().testTag("mac_ip"),
  )
  OutlinedTextField(
    value = port, onValueChange = { port = it }, singleLine = true, label = { Text("Port") },
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
    keyboardActions = KeyboardActions(onDone = { endpoint?.let(connect) }),
    modifier = Modifier.fillMaxWidth().testTag("mac_port"),
  )
  Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    OutlinedButton(onClick = cancel) { Text("Cancel") }
    Button(onClick = { endpoint?.let(connect) }, enabled = endpoint != null) { Text("Connect") }
  }
}

@Composable
private fun CodeEntry(error: String?, pair: (String) -> Unit) {
  var digits by remember { mutableStateOf("") }
  val focus = LocalFocusManager.current
  fun submit() {
    if (digits.length == 4) {
      focus.clearFocus()
      pair(digits)
    }
  }
  Text("Enter the four-digit code displayed on your Mac.", textAlign = TextAlign.Center)
  OutlinedTextField(
    value = digits, onValueChange = { digits = it.filter { c -> c in '0'..'9' }.take(4) },
    singleLine = true, isError = error != null,
    textStyle = MaterialTheme.typography.headlineLarge.copy(fontSize = 48.sp, lineHeight = 56.sp,
      textAlign = TextAlign.Center, letterSpacing = 8.sp),
    placeholder = { Text("– – – –", modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center) },
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
    keyboardActions = KeyboardActions(onDone = { submit() }),
    modifier = Modifier.fillMaxWidth().testTag("pairing_code").semantics { contentDescription = "Four-digit pairing code" },
  )
  if (error != null) Text(error, color = pairingColors.error, textAlign = TextAlign.Center)
  Button(onClick = ::submit, enabled = digits.length == 4) { Text("Submit") }
}
