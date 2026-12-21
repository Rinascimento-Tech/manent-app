// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import it.manentlabs.app.voice.genius.GeniusSyncClient
import it.manentlabs.app.voice.routes.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

sealed interface GeniusCheckState {
    data object Idle : GeniusCheckState
    data object Testing : GeniusCheckState
    data object Connected : GeniusCheckState
    data object Unreachable : GeniusCheckState
}

@HiltViewModel
class GeniusViewModel @Inject constructor(
    private val settings: VoiceSettings,
    private val syncClient: GeniusSyncClient,
) : ViewModel() {
    val config = settings.state

    private val _check = MutableStateFlow<GeniusCheckState>(GeniusCheckState.Idle)
    val check: StateFlow<GeniusCheckState> = _check.asStateFlow()

    fun saveAndTest(url: String) {
        val trimmed = url.trim()
        settings.setGeniusUrl(trimmed)
        if (trimmed.isNotBlank()) {
            settings.setGeniusPrimary(true)
        }
        if (trimmed.isBlank()) {
            _check.value = GeniusCheckState.Idle
            return
        }
        _check.value = GeniusCheckState.Testing
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { syncClient.checkHealth(trimmed) }
            _check.value = if (ok) GeniusCheckState.Connected else GeniusCheckState.Unreachable
        }
    }

    fun setPrimary(primary: Boolean) {
        settings.setGeniusPrimary(primary)
    }
}
