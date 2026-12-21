// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import it.manentlabs.app.ui.theme.Field
import it.manentlabs.app.ui.theme.Fine
import it.manentlabs.app.ui.theme.Hairline
import it.manentlabs.app.ui.theme.Manent
import it.manentlabs.app.ui.theme.SecondaryButton
import it.manentlabs.app.ui.theme.Section
import it.manentlabs.app.ui.theme.ToggleRow

/**
 * Minimal single-address Genius OS card on the Home screen.
 * Replaces multi-service / Omnesis configuration on the phone.
 */
@Composable
fun GeniusSection(
    number: Int,
    viewModel: GeniusViewModel = hiltViewModel(),
) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val check by viewModel.check.collectAsStateWithLifecycle()
    var urlInput by rememberSaveable { mutableStateOf(config.geniusUrl) }

    LaunchedEffect(config.geniusUrl) {
        if (urlInput.isBlank() && config.geniusUrl.isNotBlank()) {
            urlInput = config.geniusUrl
        }
    }

    Section(
        number = number,
        label = "GENIUS OS",
        title = if (config.geniusUrl.isNotBlank()) "Personal node connected" else "Connect your Genius node",
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Field(
                label = "GENIUS ADDRESS",
                value = urlInput,
                onValueChange = { urlInput = it },
                placeholder = "http://100.x.y.z:8770",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            SecondaryButton(
                text = if (check is GeniusCheckState.Testing) "Testing..." else "Save and test",
                enabled = check !is GeniusCheckState.Testing,
                onClick = { viewModel.saveAndTest(urlInput) },
            )
            when (check) {
                GeniusCheckState.Connected -> Fine("Connected to Genius OS", color = Manent.colors.ink)
                GeniusCheckState.Unreachable -> Fine("Genius unreachable — check address or Tailscale", color = Manent.colors.danger)
                else -> if (config.geniusUrl.isNotBlank()) {
                    Fine("Active address: ${config.geniusUrl}")
                }
            }
            if (config.geniusUrl.isNotBlank()) {
                Hairline()
                ToggleRow(
                    title = "Single-brain mode",
                    hint = "Route all voice commands through Genius (hides advanced LLM/MCP settings)",
                    checked = config.geniusPrimary,
                    onCheckedChange = viewModel::setPrimary,
                )
            }
        }
    }
}
