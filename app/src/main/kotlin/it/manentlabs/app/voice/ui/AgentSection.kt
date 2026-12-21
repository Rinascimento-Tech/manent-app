// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import it.manentlabs.app.R
import it.manentlabs.app.ui.theme.Field
import it.manentlabs.app.ui.theme.Fine
import it.manentlabs.app.ui.theme.Hairline
import it.manentlabs.app.ui.theme.Manent
import it.manentlabs.app.ui.theme.SecondaryButton
import it.manentlabs.app.ui.theme.Section
import it.manentlabs.app.ui.theme.StatusLine
import it.manentlabs.app.ui.theme.StatusTone
import it.manentlabs.app.ui.theme.TextAction
import it.manentlabs.app.ui.theme.ToggleRow
import it.manentlabs.app.voice.agent.AgentCheck
import it.manentlabs.app.voice.agent.McpCheck
import it.manentlabs.app.voice.agent.McpServer
import it.manentlabs.app.voice.routes.VoiceConfig

/**
 * OpenAI-compatible LLM + MCP tool-calling agent settings:
 * endpoint/model/optional key, built-in phone tools toggle, and external MCP servers.
 */
@Composable
internal fun AgentSection(
    number: Int,
    config: VoiceConfig,
    overlayAllowed: Boolean,
    test: AgentTest,
    mcpTests: Map<String, McpTest>,
    onSaveAndTest: (address: String, model: String, key: String) -> Boolean,
    onClearKey: () -> Unit,
    onSetPhoneTools: (Boolean) -> Unit,
    onSetFastMode: (Boolean) -> Unit,
    onAllowOverlay: () -> Unit,
    onAddMcp: (name: String, url: String, token: String) -> Boolean,
    onToggleMcp: (id: String, enabled: Boolean) -> Unit,
    onTestMcp: (id: String) -> Unit,
    onRemoveMcp: (id: String) -> Unit,
) {
    var address by rememberSaveable(config.agentUrl) { mutableStateOf(config.agentUrl) }
    var model by rememberSaveable(config.agentModel) { mutableStateOf(config.agentModel) }
    var key by rememberSaveable { mutableStateOf("") }
    var addingMcp by rememberSaveable { mutableStateOf(false) }
    var mcpName by rememberSaveable { mutableStateOf("") }
    var mcpUrl by rememberSaveable { mutableStateOf("") }
    var mcpToken by rememberSaveable { mutableStateOf("") }

    val testing = test == AgentTest.Running

    Section(
        number = number,
        label = stringResource(R.string.voice_agent_label),
        title = stringResource(R.string.voice_agent_title),
        lede = stringResource(R.string.voice_agent_hint),
    ) {
        Field(
            value = address,
            onValueChange = { address = it },
            label = stringResource(R.string.voice_agent_address),
            placeholder = stringResource(R.string.voice_agent_placeholder),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        Field(
            value = model,
            onValueChange = { model = it },
            label = stringResource(R.string.voice_agent_model),
            placeholder = stringResource(R.string.voice_agent_model_placeholder),
        )
        Field(
            value = key,
            onValueChange = { key = it },
            label = stringResource(if (config.hasAgentKey) R.string.voice_agent_key_saved else R.string.voice_agent_key),
            placeholder = stringResource(R.string.voice_agent_key_placeholder),
            secret = true,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SecondaryButton(
                stringResource(R.string.voice_save_and_test),
                onClick = {
                    if (onSaveAndTest(address, model, key)) key = ""
                },
                enabled = address.isNotBlank() && !testing,
                leading = if (testing) {
                    { CircularProgressIndicator(Modifier.size(16.dp), color = Manent.colors.muted, strokeWidth = 2.dp) }
                } else {
                    null
                },
            )
            if (config.hasAgentKey) {
                TextAction(stringResource(R.string.voice_agent_clear_key), onClick = onClearKey, danger = true)
            }
        }
        if (test is AgentTest.Done) {
            StatusLine(VoiceText.agentCheck(test.check), if (test.check is AgentCheck.Ok) StatusTone.Good else StatusTone.Bad)
        }

        Column(Modifier.fillMaxWidth()) {
            Hairline()
            ToggleRow(
                title = stringResource(R.string.voice_agent_fast_mode),
                hint = stringResource(R.string.voice_agent_fast_mode_hint),
                checked = config.agentFastMode,
                onCheckedChange = onSetFastMode,
            )
            Hairline()
            ToggleRow(
                title = stringResource(R.string.voice_agent_phone_tools),
                hint = stringResource(R.string.voice_agent_phone_tools_hint),
                checked = config.agentPhoneTools,
                onCheckedChange = onSetPhoneTools,
            )
            Hairline()
        }
        if (config.agentPhoneTools && !overlayAllowed) {
            Fine(stringResource(R.string.voice_overlay_needed), color = Manent.colors.warning)
            SecondaryButton(stringResource(R.string.voice_allow), onAllowOverlay)
        }

        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.voice_mcp_servers_title), style = MaterialTheme.typography.titleMedium, color = Manent.colors.ink)
            Fine(stringResource(R.string.voice_mcp_servers_hint))
            if (config.mcpServers.isNotEmpty()) {
                Column(Modifier.fillMaxWidth()) {
                    Hairline()
                    for (server in config.mcpServers) {
                        McpServerRow(
                            server = server,
                            hasToken = server.id in config.mcpTokens,
                            test = mcpTests[server.id],
                            onToggle = { onToggleMcp(server.id, it) },
                            onTest = { onTestMcp(server.id) },
                            onRemove = { onRemoveMcp(server.id) },
                        )
                        Hairline()
                    }
                }
            }
            if (addingMcp) {
                Field(
                    value = mcpName,
                    onValueChange = { mcpName = it },
                    label = stringResource(R.string.voice_mcp_name),
                    placeholder = stringResource(R.string.voice_mcp_name_placeholder),
                )
                Field(
                    value = mcpUrl,
                    onValueChange = { mcpUrl = it },
                    label = stringResource(R.string.voice_mcp_url),
                    placeholder = stringResource(R.string.voice_mcp_url_placeholder),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                Field(
                    value = mcpToken,
                    onValueChange = { mcpToken = it },
                    label = stringResource(R.string.voice_mcp_token),
                    secret = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecondaryButton(
                        stringResource(R.string.voice_save),
                        onClick = {
                            if (onAddMcp(mcpName, mcpUrl, mcpToken)) {
                                mcpName = ""
                                mcpUrl = ""
                                mcpToken = ""
                                addingMcp = false
                            }
                        },
                        enabled = mcpUrl.isNotBlank(),
                    )
                    TextAction(stringResource(R.string.voice_cancel), onClick = { addingMcp = false })
                }
            } else {
                SecondaryButton(
                    stringResource(R.string.voice_mcp_add),
                    onClick = { addingMcp = true },
                    leading = { Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
        }
    }
}

@Composable
private fun McpServerRow(
    server: McpServer,
    hasToken: Boolean,
    test: McpTest?,
    onToggle: (Boolean) -> Unit,
    onTest: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ToggleRow(
            title = server.name.ifBlank { server.url },
            hint = if (hasToken) "${server.url} · ${stringResource(R.string.voice_mcp_token_badge)}" else server.url,
            checked = server.enabled,
            onCheckedChange = onToggle,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextAction(
                text = if (test == McpTest.Running) stringResource(R.string.voice_mcp_testing) else stringResource(R.string.voice_mcp_test),
                onClick = { if (test != McpTest.Running) onTest() },
            )
            IconButton(onClick = onRemove) {
                Icon(Icons.Outlined.Delete, contentDescription = stringResource(R.string.voice_mcp_remove), tint = Manent.colors.muted)
            }
        }
        if (test is McpTest.Done) {
            StatusLine(VoiceText.mcpCheck(test.check), if (test.check is McpCheck.Ok) StatusTone.Good else StatusTone.Bad)
        }
    }
}
