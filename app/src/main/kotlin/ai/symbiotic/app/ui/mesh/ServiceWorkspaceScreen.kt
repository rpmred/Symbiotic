package ai.symbiotic.app.ui.mesh

import ai.symbiotic.app.ui.TalkButton
import ai.symbiotic.core.contracts.ExecutionLocality
import ai.symbiotic.core.contracts.ServiceKind
import ai.symbiotic.core.contracts.ServiceNodeConfig
import android.Manifest
import android.content.pm.PackageManager
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import coil3.compose.AsyncImage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServiceWorkspaceScreen(
  kind: ServiceKind,
  uiState: MeshUiState,
  viewModel: MeshViewModel,
  onBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val config = uiState.configs[kind] ?: ServiceNodeConfig(kind, "")
  val health = uiState.health[kind]
  val isProbing = kind in uiState.probingKinds

  var baseUrlDraft by rememberSaveable(kind.id) { mutableStateOf(config.baseUrl) }
  var tokenDraft by rememberSaveable(kind.id) { mutableStateOf(config.authToken) }
  var preferredModelDraft by rememberSaveable(kind.id) { mutableStateOf(config.preferredModelId) }
  var enabledDraft by rememberSaveable(kind.id) { mutableStateOf(config.enabled) }

  LaunchedEffect(config) {
    baseUrlDraft = config.baseUrl
    tokenDraft = config.authToken
    preferredModelDraft = config.preferredModelId
    enabledDraft = config.enabled
  }

  Scaffold(
    modifier = modifier.fillMaxSize(),
    topBar = {
      TopAppBar(
        title = { Text(kind.displayName) },
        navigationIcon = {
          IconButton(onClick = onBack, modifier = Modifier.testTag("workspace_back")) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
          }
        },
        actions = {
          if (isProbing) {
            CircularProgressIndicator(modifier = Modifier.padding(end = 16.dp).size(20.dp), strokeWidth = 2.dp)
          } else {
            IconButton(
              onClick = { viewModel.probeNode(kind) },
              modifier = Modifier.testTag("workspace_probe"),
            ) {
              Icon(Icons.Default.Refresh, contentDescription = "Probe service")
            }
          }
        },
      )
    },
  ) { innerPadding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding)
        .testTag("workspace_scroll_${kind.id}"),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      if (uiState.busyMessage != null) {
        item(key = "busy") {
          Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(uiState.busyMessage, style = MaterialTheme.typography.bodySmall)
          }
        }
      }

      uiState.lastError?.let { err ->
        item(key = "error") {
          ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Text(
              text = err,
              color = MaterialTheme.colorScheme.error,
              style = MaterialTheme.typography.bodyMedium,
              modifier = Modifier
                .padding(16.dp)
                .testTag("workspace_error"),
            )
          }
        }
      }

      uiState.lastActionStatus?.let { status ->
        item(key = "action_status") {
          Text(
            text = status,
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.testTag("workspace_action_status"),
          )
        }
      }

      item(key = "connection_card") {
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
                text = health?.reachability?.label ?: "Unprobed",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("workspace_reachability"),
              )
              Switch(
                checked = enabledDraft,
                onCheckedChange = { enabledDraft = it },
                modifier = Modifier.testTag("workspace_enabled_switch"),
              )
            }
            Text(
              text = health?.summary?.ifBlank { kind.hardwareNote } ?: kind.hardwareNote,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (health?.errorDetail != null) {
              Text(
                text = health.errorDetail!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("workspace_probe_error"),
              )
            }
            // Inside this card, because the list would add a separate item above it out of sight.
            uiState.blockedLocalHosts[kind]?.let { host -> LocalNetworkNotice(hosts = listOf(host)) }

            if (kind.locality != ExecutionLocality.ON_DEVICE) {
              OutlinedTextField(
                value = baseUrlDraft,
                onValueChange = { baseUrlDraft = it },
                label = {
                  Text(
                    if (kind.locality == ExecutionLocality.RESEARCH_PENDING) {
                      "Optional custom worker URL"
                    } else {
                      "Endpoint Base URL"
                    },
                  )
                },
                singleLine = true,
                modifier = Modifier
                  .fillMaxWidth()
                  .testTag("workspace_url_input"),
              )
            }
            if (kind.supportsBearerAuth) {
              OutlinedTextField(
                value = tokenDraft,
                onValueChange = { tokenDraft = it },
                label = { Text("Bearer Token / Password (optional)") },
                singleLine = true,
                modifier = Modifier
                  .fillMaxWidth()
                  .testTag("workspace_token_input"),
              )
            }
            if (kind == ServiceKind.XYBRID) {
              OutlinedTextField(
                value = preferredModelDraft,
                onValueChange = { preferredModelDraft = it },
                label = { Text("Preferred Offline Model ID") },
                singleLine = true,
                modifier = Modifier
                  .fillMaxWidth()
                  .testTag("workspace_model_input"),
              )
            }

            Button(
              onClick = {
                viewModel.saveNodeConfig(
                  config.copy(
                    baseUrl = baseUrlDraft.trim(),
                    authToken = tokenDraft.trim(),
                    preferredModelId = preferredModelDraft.trim(),
                    enabled = enabledDraft,
                  ),
                  probeAfter = true,
                )
              },
              modifier = Modifier
                .fillMaxWidth()
                .testTag("workspace_save_probe"),
            ) {
              Text("Save & Probe")
            }
          }
        }
      }

      when (kind) {
        ServiceKind.VOICEBOX -> item(key = "voicebox_panel") { VoiceboxPanel(uiState, viewModel) }
        ServiceKind.OPEN_NOTEBOOK -> item(key = "notebook_panel") { OpenNotebookPanel(uiState, viewModel) }
        ServiceKind.COMFY_UI -> item(key = "comfy_panel") { ComfyUiPanel(uiState, viewModel) }
        ServiceKind.AIRI, ServiceKind.SOPHON_REALTIME -> item(key = "duplex_panel") {
          DuplexPanel(kind = kind, uiState = uiState, viewModel = viewModel)
        }
        ServiceKind.XYBRID -> item(key = "xybrid_panel") { XybridPanel(uiState, viewModel) }
        ServiceKind.LOCAVATAR -> item(key = "locavatar_panel") { LocAvatarPanel(uiState, viewModel) }
        ServiceKind.STREAMING_SWAP -> item(key = "swap_panel") { StreamingSwapNoticeCard() }
      }
    }
  }
}

@Composable
private fun VoiceboxPanel(uiState: MeshUiState, viewModel: MeshViewModel) {
  val context = LocalContext.current
  var speechText by rememberSaveable { mutableStateOf("") }
  var sourceTitle by rememberSaveable { mutableStateOf("Voicebox Dictation") }

  val micPermissionLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.RequestPermission(),
  ) { granted ->
    if (granted) viewModel.startDictationRecording()
  }

  ElevatedCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text("Speech & Dictation", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        FilledTonalButton(onClick = { viewModel.loadVoiceboxVoices() }, modifier = Modifier.weight(1f)) {
          Text("Load Voices")
        }
        if (uiState.isRecording) {
          Button(onClick = { viewModel.stopRecordingAndTranscribe() }, modifier = Modifier.weight(1f)) {
            Text("Stop & Transcribe")
          }
        } else {
          FilledTonalButton(
            onClick = {
              val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
              if (hasPerm) viewModel.startDictationRecording()
              else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
            modifier = Modifier.weight(1f),
          ) {
            Text("Record Mic")
          }
        }
      }

      if (uiState.voices.isNotEmpty()) {
        uiState.voices.take(8).forEach { voice ->
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(voice.name, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { viewModel.selectVoice(voice.id) }) {
              Text(if (uiState.selectedVoiceId == voice.id) "Selected" else "Use")
            }
          }
        }
      }

      OutlinedTextField(
        value = speechText,
        onValueChange = { speechText = it },
        label = { Text("Text to synthesize") },
        modifier = Modifier.fillMaxWidth(),
        minLines = 2,
      )
      Button(
        onClick = { viewModel.synthesizeAndPlay(speechText) },
        enabled = speechText.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text("Synthesize & Play")
      }

      if (uiState.lastTranscript.isNotBlank()) {
        HorizontalDivider()
        Text("Transcript", style = MaterialTheme.typography.titleSmall)
        Text(uiState.lastTranscript, style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
          value = sourceTitle,
          onValueChange = { sourceTitle = it },
          label = { Text("Open Notebook Source Title") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        FilledTonalButton(
          onClick = { viewModel.sendTranscriptToOpenNotebook(sourceTitle) },
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text("Send Transcript to Open Notebook")
        }
      }
    }
  }
}

@Composable
private fun OpenNotebookPanel(uiState: MeshUiState, viewModel: MeshViewModel) {
  var newNotebookName by rememberSaveable { mutableStateOf("") }
  var sourceTitle by rememberSaveable { mutableStateOf("") }
  var sourceContent by rememberSaveable { mutableStateOf("") }
  var searchQuery by rememberSaveable { mutableStateOf("") }

  ElevatedCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text("Notebooks & Research", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

      FilledTonalButton(onClick = { viewModel.loadNotebooks() }, modifier = Modifier.fillMaxWidth()) {
        Text("Load Notebooks")
      }

      uiState.notebooks.forEach { nb ->
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(nb.name, style = MaterialTheme.typography.bodyMedium)
          OutlinedButton(onClick = { viewModel.selectNotebook(nb.id) }) {
            Text(if (uiState.selectedNotebookId == nb.id) "Active" else "Select")
          }
        }
      }

      OutlinedTextField(
        value = newNotebookName,
        onValueChange = { newNotebookName = it },
        label = { Text("New Notebook Name") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      Button(
        onClick = {
          viewModel.createNotebook(newNotebookName, "")
          newNotebookName = ""
        },
        enabled = newNotebookName.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text("Create Notebook")
      }

      HorizontalDivider()
      OutlinedTextField(
        value = sourceTitle,
        onValueChange = { sourceTitle = it },
        label = { Text("Source Title") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      OutlinedTextField(
        value = sourceContent,
        onValueChange = { sourceContent = it },
        label = { Text("Source Content") },
        minLines = 2,
        modifier = Modifier.fillMaxWidth(),
      )
      FilledTonalButton(
        onClick = { viewModel.addTextSource(sourceTitle, sourceContent) },
        enabled = sourceTitle.isNotBlank() && sourceContent.isNotBlank() && uiState.selectedNotebookId.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text("Add Source to Active Notebook")
      }

      HorizontalDivider()
      OutlinedTextField(
        value = searchQuery,
        onValueChange = { searchQuery = it },
        label = { Text("Search Knowledge Base") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Button(
          onClick = { viewModel.searchOpenNotebook(searchQuery) },
          enabled = searchQuery.isNotBlank(),
          modifier = Modifier.weight(1f),
        ) {
          Text("Search")
        }
        FilledTonalButton(
          onClick = { viewModel.speakOpenNotebookSearch(searchQuery) },
          enabled = searchQuery.isNotBlank(),
          modifier = Modifier.weight(1f),
        ) {
          Text("Speak Hits")
        }
      }
      uiState.searchHits.forEach { hit ->
        Text(
          text = "${hit.title.ifBlank { hit.id }}: ${hit.snippet.take(180)}",
          style = MaterialTheme.typography.bodySmall,
        )
      }
    }
  }
}

@Composable
private fun ComfyUiPanel(uiState: MeshUiState, viewModel: MeshViewModel) {
  var prompt by rememberSaveable { mutableStateOf("") }
  var checkpoint by rememberSaveable { mutableStateOf("") }
  var video by rememberSaveable { mutableStateOf(false) }

  ElevatedCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text("Generate an image or a video", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

      OutlinedTextField(
        value = prompt,
        onValueChange = { prompt = it },
        label = { Text("Prompt") },
        minLines = 2,
        modifier = Modifier.fillMaxWidth(),
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !video, onClick = { video = false }, label = { Text("Image") })
        FilterChip(selected = video, onClick = { video = true }, label = { Text("Video") })
      }
      if (video) {
        Text("Makes a two-second clip. The server needs the Wan 2.1 1.3B model files.", style = MaterialTheme.typography.bodySmall)
      } else {
        OutlinedTextField(
          value = checkpoint,
          onValueChange = { checkpoint = it },
          label = { Text("Checkpoint file (optional)") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
      }
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Button(
          onClick = { if (video) viewModel.generateVideo(prompt) else viewModel.generateImage(prompt, checkpoint) },
          enabled = prompt.isNotBlank() && uiState.busyMessage == null,
          modifier = Modifier.weight(1f),
        ) {
          Text("Generate")
        }
        OutlinedButton(onClick = { viewModel.cancelGeneration() }, modifier = Modifier.weight(1f)) {
          Text("Cancel")
        }
      }

      uiState.comfyVideo?.let { clip ->
        AndroidView(
          factory = { context -> VideoView(context).apply { setMediaController(MediaController(context).also { it.setAnchorView(this) }) } },
          update = { view ->
            if (view.tag != clip) {
              view.tag = clip
              view.setVideoPath(clip.path)
              view.start()
            }
          },
          onRelease = { it.stopPlayback() },
          modifier = Modifier
            .fillMaxWidth()
            .height(240.dp),
        )
      }
      uiState.comfyImage?.let { image ->
        AsyncImage(
          model = image,
          contentDescription = "Generated image",
          contentScale = ContentScale.Fit,
          modifier = Modifier
            .fillMaxWidth()
            .height(320.dp),
        )
        FilledTonalButton(onClick = { viewModel.sendImageToLocAvatar() }, modifier = Modifier.fillMaxWidth()) {
          Text("Send Portrait to LocAvatar")
        }
      }

      HorizontalDivider()
      FilledTonalButton(onClick = { viewModel.refreshComfyQueue() }, modifier = Modifier.fillMaxWidth()) {
        Text("Refresh Queue")
      }
      uiState.comfyQueue?.let { q ->
        Text("Queue: ${q.runningCount} running · ${q.pendingCount} pending", style = MaterialTheme.typography.bodySmall)
      }
    }
  }
}

@Composable
private fun DuplexPanel(kind: ServiceKind, uiState: MeshUiState, viewModel: MeshViewModel) {
  var messageDraft by rememberSaveable(kind.id) { mutableStateOf("") }
  val isConnected = uiState.duplexConnectedKind == kind

  ElevatedCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text("Realtime WebSocket Bus", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        if (isConnected) {
          OutlinedButton(onClick = { viewModel.disconnectDuplex() }, modifier = Modifier.weight(1f)) {
            Text("Disconnect")
          }
          FilledTonalButton(onClick = { viewModel.interruptDuplex() }, modifier = Modifier.weight(1f)) {
            Text("Interrupt")
          }
        } else {
          Button(onClick = { viewModel.connectDuplex(kind) }, modifier = Modifier.fillMaxWidth()) {
            Text("Connect WebSocket")
          }
        }
      }
      if (isConnected && kind == ServiceKind.SOPHON_REALTIME) {
        TalkButton(
          uiState.isTalking, "Talk", "Stop talking", viewModel::startTalking, viewModel::stopTalking, Modifier.fillMaxWidth(),
        )
      }

      OutlinedTextField(
        value = messageDraft,
        onValueChange = { messageDraft = it },
        label = { Text("Send text turn") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      Button(
        onClick = {
          viewModel.sendDuplexText(messageDraft)
          messageDraft = ""
        },
        enabled = isConnected && messageDraft.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text("Send")
      }

      uiState.duplexLog.take(10).forEach { line ->
        Text(line, style = MaterialTheme.typography.bodySmall)
      }
    }
  }
}

@Composable
private fun XybridPanel(uiState: MeshUiState, viewModel: MeshViewModel) {
  var modelIdDraft by rememberSaveable { mutableStateOf("") }

  ElevatedCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text("Offline On-Device Models", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

      if (uiState.xybridModels.isEmpty()) {
        Text(
          text = "No extracted offline models on this phone yet. Enter a Xybrid registry model ID to download and extract it for offline execution.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      } else {
        uiState.xybridModels.forEach { id ->
          Text("Cached: $id", style = MaterialTheme.typography.bodyMedium)
        }
      }

      OutlinedTextField(
        value = modelIdDraft,
        onValueChange = { modelIdDraft = it },
        label = { Text("Xybrid Registry Model ID") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Button(
          onClick = { viewModel.downloadXybridModel(modelIdDraft) },
          enabled = modelIdDraft.isNotBlank(),
          modifier = Modifier.weight(1f),
        ) {
          Text("Download Model")
        }
        OutlinedButton(
          onClick = { viewModel.releaseIdleModels() },
          modifier = Modifier.weight(1f),
        ) {
          Text("Release Memory")
        }
      }
    }
  }
}

@Composable
private fun LocAvatarPanel(uiState: MeshUiState, viewModel: MeshViewModel) {
  var engineDraft by rememberSaveable { mutableStateOf("") }
  var voiceDraft by rememberSaveable { mutableStateOf("") }

  ElevatedCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text("Avatar Engine Control", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

      FilledTonalButton(onClick = { viewModel.refreshLocAvatarStatus() }, modifier = Modifier.fillMaxWidth()) {
        Text("Refresh Avatar Status")
      }

      uiState.locAvatarStatus?.let { st ->
        Text(
          text = "Engine: ${st.activeEngine ?: "unknown"} · Voice: ${st.activeVoice ?: "default"}",
          style = MaterialTheme.typography.bodySmall,
        )
      }

      OutlinedTextField(
        value = engineDraft,
        onValueChange = { engineDraft = it },
        label = { Text("Engine (e.g., vidu-s3 or h3)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      Button(
        onClick = { viewModel.switchLocAvatarEngine(engineDraft) },
        enabled = engineDraft.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text("Switch Engine")
      }

      OutlinedTextField(
        value = voiceDraft,
        onValueChange = { voiceDraft = it },
        label = { Text("Voice ID") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      FilledTonalButton(
        onClick = { viewModel.switchLocAvatarVoice(voiceDraft) },
        enabled = voiceDraft.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text("Switch Voice")
      }
    }
  }
}

@Composable
private fun StreamingSwapNoticeCard() {
  ElevatedCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(
        text = "Upstream Research Status",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
      )
      Text(
        text = "aim-uofa/StreamingSwap currently publishes the paper and README only; inference code and model weights are not yet released. Once available, run a thin HTTP/WebRTC worker implementing VideoFrameTransformCapability and enter its URL above.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
