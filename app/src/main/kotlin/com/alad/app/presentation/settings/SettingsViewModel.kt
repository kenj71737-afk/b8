package com.alad.app.presentation.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.alad.app.data.repository.UserPreferencesRepository
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class SettingsViewModel(private val repository: UserPreferencesRepository) : ViewModel() {
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("SettingsViewModel", "Unhandled coroutine error", throwable)
    }

    private val _userApiKey = MutableStateFlow("")
    val userApiKey: StateFlow<String> = _userApiKey.asStateFlow()

    // FIX27: second Gemini key (another Google account) + which key is active.
    private val _geminiApiKey2 = MutableStateFlow("")
    val geminiApiKey2: StateFlow<String> = _geminiApiKey2.asStateFlow()

    private val _geminiActiveKey = MutableStateFlow(0)
    val geminiActiveKey: StateFlow<Int> = _geminiActiveKey.asStateFlow()

    private val _volumeRatio = MutableStateFlow(1.0f)
    val volumeRatio: StateFlow<Float> = _volumeRatio.asStateFlow()

    private val _originalVolume = MutableStateFlow(0.30f)
    val originalVolume: StateFlow<Float> = _originalVolume.asStateFlow()

    private val _voicePersona = MutableStateFlow("Puck")
    val voicePersona: StateFlow<String> = _voicePersona.asStateFlow()

    private val _dubbingMode = MutableStateFlow(UserPreferencesRepository.MODE_HYBRID)
    val dubbingMode: StateFlow<String> = _dubbingMode.asStateFlow()

    private val _showDualSubtitles = MutableStateFlow(true)
    val showDualSubtitles: StateFlow<Boolean> = _showDualSubtitles.asStateFlow()

    // FIX45: delay margin / floor / ceiling (ms). Defaults are the old
    // hard-coded values (2 s / 3 s / 20 s).
    private val _delayMarginMs = MutableStateFlow(2000)
    val delayMarginMs: StateFlow<Int> = _delayMarginMs.asStateFlow()

    private val _delayMinMs = MutableStateFlow(3000)
    val delayMinMs: StateFlow<Int> = _delayMinMs.asStateFlow()

    private val _delayMaxMs = MutableStateFlow(20000)
    val delayMaxMs: StateFlow<Int> = _delayMaxMs.asStateFlow()

    init {
        viewModelScope.launch(exceptionHandler) {
            try {
                _userApiKey.value = repository.apiKeyFlow.first()
                _geminiApiKey2.value = repository.geminiApiKey2Flow.first()
                _geminiActiveKey.value = repository.geminiActiveKeyFlow.first()
                _volumeRatio.value = repository.volumeRatioFlow.first()
                _originalVolume.value = repository.originalVolumeFlow.first()
                _voicePersona.value = repository.voicePersonaFlow.first()
                _dubbingMode.value = repository.dubbingModeFlow.first()
                _showDualSubtitles.value = repository.showDualSubtitlesFlow.first()
                _delayMarginMs.value = repository.delayMarginMsFlow.first()
                _delayMinMs.value = repository.delayMinMsFlow.first()
                _delayMaxMs.value = repository.delayMaxMsFlow.first()
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Failed to load preferences", e)
            }
        }
    }

    fun updateApiKey(key: String) {
        _userApiKey.value = key
        viewModelScope.launch(exceptionHandler) {
            repository.updateApiKey(key)
        }
    }

    fun updateGeminiApiKey2(key: String) {
        _geminiApiKey2.value = key
        viewModelScope.launch(exceptionHandler) {
            repository.updateGeminiApiKey2(key)
        }
    }

    fun updateVoicePersona(voice: String) {
        _voicePersona.value = voice
        viewModelScope.launch(exceptionHandler) {
            repository.updateVoicePersona(voice)
        }
    }

    fun updateDubbingMode(mode: String) {
        _dubbingMode.value = mode
        viewModelScope.launch(exceptionHandler) {
            repository.updateDubbingMode(mode)
        }
    }

    fun updateShowDualSubtitles(show: Boolean) {
        _showDualSubtitles.value = show
        viewModelScope.launch(exceptionHandler) {
            repository.updateShowDualSubtitles(show)
            com.alad.app.data.repository.DubbingSessionRepository.setShowDualSubtitles(show)
        }
    }

    // FIX45: saved immediately (like the toggles above) so the service
    // collector applies them mid-session — no restart needed.
    fun updateDelayMarginMs(valueMs: Int) {
        _delayMarginMs.value = valueMs
        viewModelScope.launch(exceptionHandler) {
            repository.updateDelayMarginMs(valueMs)
        }
    }

    fun updateDelayMinMs(valueMs: Int) {
        _delayMinMs.value = valueMs
        viewModelScope.launch(exceptionHandler) {
            repository.updateDelayMinMs(valueMs)
        }
    }

    fun updateDelayMaxMs(valueMs: Int) {
        _delayMaxMs.value = valueMs
        viewModelScope.launch(exceptionHandler) {
            repository.updateDelayMaxMs(valueMs)
        }
    }

    fun saveSettings() {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateApiKey(_userApiKey.value)
                repository.updateGeminiApiKey2(_geminiApiKey2.value)
                repository.updateVoicePersona(_voicePersona.value)
                repository.updateDubbingMode(_dubbingMode.value)
                repository.updateShowDualSubtitles(_showDualSubtitles.value)
                repository.updateDelayMarginMs(_delayMarginMs.value)
                repository.updateDelayMinMs(_delayMinMs.value)
                repository.updateDelayMaxMs(_delayMaxMs.value)
            } catch (e: Exception) {
                Log.e("SettingsViewModel", "Failed to save preferences", e)
            }
        }
    }
}

class SettingsViewModelFactory(private val repository: UserPreferencesRepository) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return SettingsViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
