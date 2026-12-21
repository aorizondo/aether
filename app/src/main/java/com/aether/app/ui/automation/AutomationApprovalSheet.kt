package com.aether.app.ui.automation

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.app.AppContainer
import com.aether.app.R
import com.aether.app.agent.PermissionMode
import com.aether.app.automation.ActionType
import com.aether.app.automation.AutomationFingerprint
import com.aether.app.automation.AutomationLifecycle
import com.aether.app.automation.AutomationSpec
import com.aether.app.automation.AutomationTask
import com.aether.app.automation.SourceKind
import com.aether.app.automation.TriggerType
import com.aether.app.automation.effectiveAction
import com.aether.app.automation.effectiveLifecycle
import com.aether.app.automation.effectiveTrigger
import com.aether.app.automation.needsModel
import com.aether.app.ui.common.Button
import com.aether.app.ui.common.OutlinedButton
import com.aether.app.ui.common.TextButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

/**
 * Shows exactly what an automation will run and lets the user approve, postpone or decline it. A plugin or event
 * automation starts at CONFIRM_RISKY. Global plugin automations also ask which project and model they use.
 * An automation that is not waiting for approval is shown read-only.
 */
@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun AutomationApprovalSheet(container: AppContainer, task: AutomationTask, onDismiss: () -> Unit) {
    val uiContext = LocalContext.current
    val scope = rememberCoroutineScope()
    val projects by container.workspace.projects.collectAsStateWithLifecycle(initialValue = emptyList())
    val providers by container.providers.providers.collectAsStateWithLifecycle(initialValue = emptyList())
    val pending = task.effectiveLifecycle == AutomationLifecycle.PENDING_APPROVAL
    val trigger = task.effectiveTrigger
    val action = task.effectiveAction
    val source = task.source
    val global = source?.kind == SourceKind.PLUGIN && source.scope == null
    val unattendedDefault = source?.kind == SourceKind.PLUGIN || trigger.type == TriggerType.EVENT
    var mode by rememberSaveable(task.id) {
        mutableStateOf(task.permissionMode ?: if (unattendedDefault) PermissionMode.CONFIRM_RISKY.name else "")
    }
    var projectId by rememberSaveable(task.id) { mutableStateOf(task.projectId) }
    var providerId by rememberSaveable(task.id) { mutableStateOf(task.providerId) }
    var model by rememberSaveable(task.id) { mutableStateOf(task.model) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var projectMenu by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    val project = projects.firstOrNull { it.id == projectId }
    val projectName = project?.name ?: task.projectName
    val modelReady = !providerId.isNullOrBlank() && !model.isNullOrBlank()
    // Only an action that wakes the agent needs a model, whatever the scope; code and a shell command without a wake prompt never do.
    val needsModel = task.needsModel()
    val canApprove = pending && !busy && projectId.isNotBlank() && (!needsModel || modelReady)
    // What is on screen. The approval only applies if the stored automation still matches it.
    val shownFingerprint = remember(task) { AutomationFingerprint.of(task) }

    fun approve() {
        busy = true; error = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    container.automation.approve(task.id, expectedFingerprint = shownFingerprint) {
                        it.copy(permissionMode = mode.ifBlank { null }, projectId = projectId,
                            projectName = project?.name ?: it.projectName, providerId = providerId, model = model)
                    }
                }
                if (result == null) error = uiContext.getString(R.string.automation_approval_gone) else onDismiss()
            } catch (e: com.aether.app.automation.AutomationChangedException) {
                error = uiContext.getString(R.string.automation_approval_changed)
            } catch (e: Exception) {
                error = e.message ?: uiContext.getString(R.string.ui_something_went_wrong)
            } finally { busy = false }
        }
    }
    fun decline() {
        busy = true; error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { container.automation.decline(task.id) }
                onDismiss()
            } catch (e: Exception) {
                error = e.message ?: uiContext.getString(R.string.ui_something_went_wrong)
            } finally { busy = false }
        }
    }

    ModalBottomSheet(onDismissRequest = { if (!busy) onDismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (pending) uiContext.getString(R.string.automation_approval_heading) else task.title, style = MaterialTheme.typography.titleLarge)
            if (pending) Text(task.title, style = MaterialTheme.typography.titleMedium)
            source?.takeIf { it.kind == SourceKind.PLUGIN }?.let {
                Text(uiContext.getString(R.string.automation_approval_source, it.plugin.orEmpty()), style = MaterialTheme.typography.bodyMedium)
            }
            if (pending) Text(uiContext.getString(R.string.automation_approval_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)

            Field(uiContext.getString(R.string.automation_approval_trigger)) {
                Text(AutomationSpec.describe(trigger, ZoneId.systemDefault()), style = MaterialTheme.typography.bodyMedium)
                if (trigger.type == TriggerType.EVENT) trigger.args?.let { Text(it.toString(), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                if (trigger.type == TriggerType.EVENT && trigger.server == com.aether.app.events.AppEvents.SERVER) {
                    Text(uiContext.getString(R.string.automation_approval_app_event), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (trigger.event.orEmpty().startsWith("device.")) {
                        Text(uiContext.getString(R.string.automation_approval_app_device), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (trigger.event == com.aether.app.events.AppEvents.AUTOMATION_FINISHED && action.type == ActionType.PROMPT) {
                        Text(uiContext.getString(R.string.automation_approval_app_finished_prompt), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Field(uiContext.getString(R.string.automation_approval_action)) {
                when (action.type) {
                    ActionType.PROMPT -> {
                        Text(uiContext.getString(R.string.automation_action_prompt), style = MaterialTheme.typography.labelMedium)
                        Text(action.prompt.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                    }
                    ActionType.SHELL -> {
                        Text(uiContext.getString(R.string.automation_action_shell), style = MaterialTheme.typography.labelMedium)
                        CodeBox(action.command.orEmpty())
                        action.prompt?.let {
                            Text(uiContext.getString(R.string.automation_approval_wake_prompt), style = MaterialTheme.typography.labelMedium)
                            Text(it, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    ActionType.CODE -> {
                        Text(uiContext.getString(R.string.automation_action_code), style = MaterialTheme.typography.labelMedium)
                        CodeBox(action.code.orEmpty())
                        Text(uiContext.getString(R.string.automation_approval_args), style = MaterialTheme.typography.labelMedium)
                        CodeBox(action.args?.toString() ?: uiContext.getString(R.string.automation_approval_no_args))
                        Text(uiContext.getString(R.string.automation_approval_tools), style = MaterialTheme.typography.labelMedium)
                        Text(if (action.tools.isEmpty()) uiContext.getString(R.string.automation_approval_no_tools) else action.tools.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }

            Field(uiContext.getString(R.string.automation_approval_permission)) {
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PermissionMode.entries.forEach { option ->
                        FilterChip(mode == option.name, { mode = option.name }, enabled = pending, label = { Text(option.label) })
                    }
                }
                Text(uiContext.getString(R.string.automation_approval_permission_hint), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Field(uiContext.getString(R.string.automation_approval_project)) {
                if (global && pending) {
                    androidx.compose.foundation.layout.Box {
                        OutlinedButton(onClick = { projectMenu = true }) { Text(projectName.ifBlank { uiContext.getString(R.string.ui_choose_workspace) }) }
                        DropdownMenu(projectMenu, { projectMenu = false }) {
                            projects.forEach { p ->
                                DropdownMenuItem(text = { Text(p.name) }, onClick = { projectId = p.id; projectMenu = false })
                            }
                        }
                    }
                } else Text(projectName, style = MaterialTheme.typography.bodyMedium)
            }
            Field(uiContext.getString(R.string.automation_approval_model)) {
                if ((needsModel || action.type == ActionType.CODE) && pending) {
                    androidx.compose.foundation.layout.Box {
                        OutlinedButton(onClick = { modelMenu = true }) {
                            Text(model ?: if (action.type == ActionType.CODE) uiContext.getString(R.string.automation_approval_default_model_runtime)
                                else uiContext.getString(R.string.settings_provider_choose_model_title))
                        }
                        DropdownMenu(modelMenu, { modelMenu = false }) {
                            providers.filter { it.enabled }.forEach { p ->
                                DropdownMenuItem(text = { Text("${p.name} · ${p.model}") },
                                    onClick = { providerId = p.id; model = p.model; modelMenu = false })
                            }
                        }
                    }
                } else Text(model ?: uiContext.getString(R.string.ui_app_default_ai), style = MaterialTheme.typography.bodyMedium)
            }
            task.expiresAt?.let {
                Field(uiContext.getString(R.string.automation_approval_expires)) {
                    Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)), style = MaterialTheme.typography.bodyMedium)
                }
            }
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }

            if (pending) {
                Button(onClick = ::approve, enabled = canApprove, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(uiContext.getString(R.string.automation_approval_approve))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text(uiContext.getString(R.string.automation_approval_not_now))
                    }
                    TextButton(onClick = ::decline, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text(uiContext.getString(R.string.automation_approval_decline), color = MaterialTheme.colorScheme.error)
                    }
                }
            } else {
                TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(uiContext.getString(R.string.settings_action_done)) }
            }
        }
    }
}

@Composable
private fun Field(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        content()
    }
}

/** Full code or command, scrollable, so nothing the automation runs is hidden. */
@Composable
private fun CodeBox(text: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
            modifier = Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp))
    }
}
