package ai.symbiotic.app.ui.inference

import ai.symbiotic.app.ui.TalkButton
import ai.symbiotic.core.domain.ProjectCommand
import ai.symbiotic.core.domain.ProposalStatus
import ai.symbiotic.feature.companion.Speaker
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InferenceScreen(state: InferenceUiState, viewModel: InferenceViewModel, onBack: () -> Unit) {
  if (state.pairingOpen) {
    MacPairingScreen(state, viewModel)
    return
  }
  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text("On-device inference") },
        actions = {
          IconButton(onClick = { viewModel.showPairing(true) }, enabled = state.busy == null) {
            Icon(Icons.Default.Computer, contentDescription = "Paired Mac")
          }
        },
        navigationIcon = {
          IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
        },
      )
    },
    bottomBar = { StatusBar(state, viewModel::cancel) },
  ) { padding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding)
        .imePadding()
        .testTag("inference_list"),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item { ModelsCard(state, viewModel) }
      item { GenerateCard(state, viewModel) }
      item { NotebookCard(state, viewModel) }
      item { CompanionCard(state, viewModel) }
      item { VoiceCard(state, viewModel) }
      item { ScriptCard(state, viewModel) }
      item { MacCard(state, viewModel) }
    }
  }
}

@Composable
private fun StatusBar(state: InferenceUiState, onCancel: () -> Unit) {
  val text = state.error ?: listOfNotNull(state.busy, state.message).joinToString(": ")
  if (text.isEmpty()) return
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      text = text,
      modifier = Modifier
        .weight(1f)
        .testTag("inference_status"),
      style = MaterialTheme.typography.bodyMedium,
      color = if (state.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
    )
    if (state.busy != null) TextButton(onClick = onCancel, modifier = Modifier.testTag("cancel")) { Text("Cancel") }
  }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
  ElevatedCard(modifier = Modifier.fillMaxWidth()) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      content()
    }
  }
}

@Composable
private fun Field(value: String, label: String, tag: String, lines: Int = 1, onChange: (String) -> Unit) = OutlinedTextField(
  value = value,
  onValueChange = onChange,
  label = { Text(label) },
  minLines = lines,
  maxLines = 8,
  modifier = Modifier
    .fillMaxWidth()
    .testTag(tag),
)

@Composable
private fun ModelsCard(state: InferenceUiState, viewModel: InferenceViewModel) = Section("Models") {
  val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(viewModel::inspect) }
  state.models.forEach { model ->
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(model.name, style = MaterialTheme.typography.bodyLarge)
      Text(if (model.isDefault) "${model.status}, default" else model.status, style = MaterialTheme.typography.bodySmall)
      model.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (model.installed) {
          OutlinedButton(onClick = { viewModel.makeDefault(model.digest) }, enabled = state.busy == null && !model.isDefault) {
            Text("Make default")
          }
          if (model.writesText) {
            FilterChip(
              selected = state.pin == model.digest,
              onClick = { viewModel.pin(if (state.pin == model.digest) null else model.digest) },
              label = { Text("Pin") },
            )
          }
          TextButton(onClick = { viewModel.remove(model.digest) }, enabled = state.busy == null) { Text("Remove") }
        } else {
          OutlinedButton(onClick = { viewModel.install(model.digest) }, enabled = !model.installing) { Text("Install") }
          val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { viewModel.import(model.digest, it) }
          }
          TextButton(onClick = { file.launch(arrayOf("*/*")) }, enabled = state.busy == null && !model.installing) { Text("Import file") }
        }
      }
    }
  }
  TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = state.busy == null) { Text("Check a model file") }
}

@Composable
private fun GenerateCard(state: InferenceUiState, viewModel: InferenceViewModel) = Section("Generate") {
  var prompt by rememberSaveable { mutableStateOf("") }
  Field(prompt, "Prompt", "prompt", lines = 2) { prompt = it }
  Button(
    onClick = { viewModel.generate(prompt) },
    enabled = prompt.isNotBlank() && state.busy == null,
    modifier = Modifier
      .fillMaxWidth()
      .testTag("generate"),
  ) {
    Text("Run")
  }
  if (state.output.isNotEmpty()) Text(state.output, modifier = Modifier.testTag("output"))
  state.receipt?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("receipt")) }
}

@Composable
private fun NotebookCard(state: InferenceUiState, viewModel: InferenceViewModel) = Section("Notebook") {
  var title by rememberSaveable { mutableStateOf("") }
  var text by rememberSaveable { mutableStateOf("") }
  var question by rememberSaveable { mutableStateOf("") }
  if (state.documents.isNotEmpty()) Text(state.documents.joinToString(), style = MaterialTheme.typography.bodySmall)
  Field(title, "Document title", "document_title") { title = it }
  Field(text, "Document text", "document_text", lines = 3) { text = it }
  OutlinedButton(
    onClick = {
      viewModel.addDocument(title, text)
      title = ""
      text = ""
    },
    enabled = text.isNotBlank() && state.busy == null,
  ) {
    Text("Add document")
  }
  Field(question, "Question", "question") { question = it }
  Button(onClick = { viewModel.ask(question) }, enabled = question.isNotBlank() && state.busy == null) { Text("Ask") }
  state.answer?.let { Text(it, modifier = Modifier.testTag("answer")) }
}

@Composable
private fun CompanionCard(state: InferenceUiState, viewModel: InferenceViewModel) = Section("Companions") {
  var name by rememberSaveable { mutableStateOf("") }
  var message by rememberSaveable { mutableStateOf("") }
  FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    state.sessions.forEach { session ->
      FilterChip(
        selected = session.id == state.session?.id,
        onClick = { viewModel.openSession(session) },
        label = { Text(session.title) },
      )
    }
  }
  Field(name, "New companion's name", "companion_name") { name = it }
  OutlinedButton(
    onClick = {
      viewModel.newSession(name)
      name = ""
    },
    enabled = name.isNotBlank() && state.busy == null,
  ) {
    Text("Start conversation")
  }
  state.turns.takeLast(12).forEach { turn ->
    val speaker = if (turn.speaker == Speaker.USER) "You" else state.session?.title
    Text("$speaker: ${turn.text}${if (turn.interrupted) " (interrupted)" else ""}")
    if (turn.speaker != Speaker.USER) TextButton(onClick = { viewModel.speak(turn) }, enabled = state.busy == null) { Text("Speak") }
  }
  if (state.typing.isNotEmpty()) Text("${state.session?.title}: ${state.typing}")
  if (state.session != null) {
    Field(message, "Message", "companion_message") { message = it }
    Button(
      onClick = {
        viewModel.chat(message)
        message = ""
      },
      enabled = message.isNotBlank() && state.busy == null,
    ) {
      Text("Send")
    }
  }
}

@Composable
private fun VoiceCard(state: InferenceUiState, viewModel: InferenceViewModel) = Section("Voice conversation") {
  val live = state.conversation
  if (!live.open) {
    Text(
      "Runs on this phone. It needs a text model, and a speech recognition model from the Xybrid page.",
      style = MaterialTheme.typography.bodySmall,
    )
    Button(onClick = viewModel::openConversation, enabled = state.busy == null, modifier = Modifier.testTag("voice_start")) { Text("Start") }
  } else {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      TalkButton(live.listening, "Talk", "Send", viewModel::listen, viewModel::finishSpeaking)
      OutlinedButton(onClick = viewModel::interrupt) { Text("Interrupt") }
      TextButton(onClick = viewModel::closeConversation) { Text("End") }
    }
  }
  live.lines.takeLast(8).forEach { Text(it) }
  if (live.reply.isNotEmpty()) Text(live.reply)
}

@Composable
private fun ScriptCard(state: InferenceUiState, viewModel: InferenceViewModel) = Section("Script") {
  FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    state.project?.beats.orEmpty().forEach { beat ->
      FilterChip(
        selected = beat.id == state.beatId,
        onClick = { viewModel.selectBeat(beat.id) },
        label = { Text(beat.kind.name.lowercase().replace('_', ' ')) },
      )
    }
  }
  val script = state.project?.beats?.firstOrNull { it.id == state.beatId }?.script.orEmpty()
  Text(script.ifEmpty { "This part has no script yet." }, modifier = Modifier.testTag("script"))
  FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    TextButton(onClick = viewModel::undo, enabled = state.busy == null) { Text("Undo") }
    TextButton(onClick = viewModel::redo, enabled = state.busy == null) { Text("Redo") }
    TalkButton(state.recordingNote, "Say a change", "Stop and rewrite", viewModel::startNote, viewModel::finishNote, enabled = state.busy == null)
  }
  val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
    uri?.let(viewModel::proposeFromClip)
  }
  Button(
    onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) },
    enabled = state.busy == null,
  ) {
    Text("Write from a clip")
  }
  state.proposals.filter { it.status == ProposalStatus.PENDING || it.status == ProposalStatus.CONFLICTED }.forEach { proposal ->
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(proposal.summary, style = MaterialTheme.typography.bodyLarge)
      proposal.commands.filterIsInstance<ProjectCommand.SetScript>().forEach { Text(it.script) }
      if (proposal.status == ProposalStatus.CONFLICTED) {
        Text("The script changed after this was written", color = MaterialTheme.colorScheme.error)
      }
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
          onClick = { viewModel.accept(proposal) },
          enabled = proposal.status == ProposalStatus.PENDING && state.busy == null,
        ) {
          Text("Accept")
        }
        OutlinedButton(onClick = { viewModel.reject(proposal) }, enabled = state.busy == null) { Text("Reject") }
      }
    }
  }
}

@Composable
private fun MacCard(state: InferenceUiState, viewModel: InferenceViewModel) = Section("Paired Mac") {
  if (state.macName == null) {
    Text("Connect over Wi-Fi to use a model on your Mac.", style = MaterialTheme.typography.bodySmall)
    Button(onClick = { viewModel.showPairing(true) }, enabled = state.busy == null) { Text("Pair a Mac") }
  } else {
    Text("Paired with ${state.macName}")
    FilterChip(
      selected = state.allowMac,
      onClick = { viewModel.allowMac(!state.allowMac) },
      label = { Text("Prompts above may go to this Mac") },
    )
    OutlinedButton(onClick = viewModel::unpair, enabled = state.busy == null) { Text("Forget this Mac") }
  }
}
