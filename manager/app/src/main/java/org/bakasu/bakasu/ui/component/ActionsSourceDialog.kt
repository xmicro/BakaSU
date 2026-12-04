package org.bakasu.bakasu.ui.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.bakasu.bakasu.data.module.actions.ActionsSource
import org.bakasu.bakasu.data.module.actions.ActionsUpdates
import org.bakasu.bakasu.data.module.actions.actionsEvents
import org.bakasu.bakasu.data.module.actions.defaultActionsEvents

@Composable
private fun ActionsChoices(label: String, choices: List<String>, onChoose: (String) -> Unit) {
    if (choices.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = true }) { Text("Select $label") }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
        choices.distinct().forEach { choice ->
            DropdownMenuItem(text = { Text(choice) }, onClick = { expanded = false; onChoose(choice) })
        }
    }
}

@Composable
fun ActionsSourceDialog(moduleId: String, updates: ActionsUpdates, onDismiss: () -> Unit, onSaved: () -> Unit) {
    var source by remember(moduleId) { mutableStateOf(updates.source(moduleId)) }
    var token by remember { mutableStateOf("") }
    var hasToken by remember { mutableStateOf(updates.hasToken()) }
    var discovery by remember { mutableStateOf<ActionsUpdates.Discovery?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val knownEvents = actionsEvents.toSet()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Module update source") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                listOf("default" to "Module default (updateJson)", "actions" to "GitHub Actions", "disabled" to "Disabled").forEach { (mode, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = source.mode == mode, onClick = { source = source.copy(mode = mode) })
                        Text(label)
                    }
                }
                if (source.mode == "actions") {
                    Text("Only select a repository and workflow you trust. Modules run with root privileges. This overrides the module's default update source.")
                    OutlinedTextField(source.repo, { source = source.copy(repo = it.trim()); discovery = null }, label = { Text("Repository (owner/repo)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(source.workflow, { source = source.copy(workflow = it.trim()); discovery = null }, label = { Text("Workflow filename or ID") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    ActionsChoices("workflow", discovery?.workflows.orEmpty()) { source = source.copy(workflow = it); discovery = null }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(!source.tag, onClick = { if (source.tag) { source = source.copy(tag = false, ref = "main", events = defaultActionsEvents(false)); discovery = null } })
                        Text("Branch")
                        RadioButton(source.tag, onClick = { if (!source.tag) { source = source.copy(tag = true, ref = "v*", events = defaultActionsEvents(true)); discovery = null } })
                        Text("Tag")
                    }
                    OutlinedTextField(source.ref, { source = source.copy(ref = it.trim()); discovery = null }, label = { Text(if (source.tag) "Tag name or pattern" else "Branch") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    ActionsChoices(if (source.tag) "tag" else "branch", discovery?.refs.orEmpty()) { source = source.copy(ref = it); discovery = null }
                    OutlinedTextField(source.artifact, { source = source.copy(artifact = it) }, label = { Text("Artifact name or pattern (*, ?)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    ActionsChoices("artifact", discovery?.artifacts.orEmpty()) { source = source.copy(artifact = it) }
                    OutlinedTextField(source.inner, { source = source.copy(inner = it) }, label = { Text("Inner ZIP pattern (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    TextButton(enabled = !busy, onClick = {
                        val snapshot = source
                        busy = true; message = ""
                        scope.launch {
                            try { val result = updates.discover(snapshot); if (source == snapshot) discovery = result }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { message = e.message ?: "Discovery failed" }
                            finally { busy = false }
                        }
                    }) { Text(if (busy) "Working…" else "Discover workflows, references and artifacts") }
                    Text("Allowed workflow events")
                    actionsEvents.forEach { event ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = event in source.events, onCheckedChange = { checked -> source = source.copy(events = if (checked) source.events + event else source.events - event) })
                            Text(if (event.startsWith("pull_request")) "$event (verified merged only)" else event)
                        }
                    }
                    var other by remember(source.tag) { mutableStateOf((source.events - knownEvents).sorted().joinToString(", ")) }
                    OutlinedTextField(other, { value -> other = value; source = source.copy(events = (source.events intersect knownEvents) + value.split(',').map { it.trim() }.filter { it.isNotBlank() }) }, label = { Text("Other events (comma-separated)") }, modifier = Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(source.fallback, onCheckedChange = { source = source.copy(fallback = it) })
                        Text("Allow nightly.link fallback (public repositories)")
                    }
                    Text("GitHub token (shared by all modules)")
                    Text(if (hasToken) "Token configured" else "No token configured")
                    OutlinedTextField(token, { token = it }, label = { Text("Read-only personal access token") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row {
                        TextButton(enabled = !busy && token.isNotBlank(), onClick = {
                            busy = true; scope.launch {
                                try { updates.setToken(token); token = ""; hasToken = true; message = "Token saved" }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { message = "Unable to save token" }
                                finally { busy = false }
                            }
                        }) { Text("Save token") }
                        TextButton(enabled = !busy && hasToken, onClick = {
                            busy = true; scope.launch {
                                try { updates.setToken(""); token = ""; hasToken = false; message = "Token removed" }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { message = "Unable to remove token" }
                                finally { busy = false }
                            }
                        }) { Text("Remove token") }
                    }
                }
                if (message.isNotBlank()) Text(message)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                try { updates.saveSource(moduleId, source); onSaved(); onDismiss() }
                catch (e: Exception) { message = e.message ?: "Invalid configuration" }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}
