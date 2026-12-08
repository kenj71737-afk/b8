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

    // FIX51: fixed dub voice id ("" = mirror the speaker).
    private val _dubVoice = MutableStateFlow(UserPreferencesRepository.DEFAULT_DUB_VOICE)
    val dubVoice: StateFlow<String> = _dubVoice.asStateFlow()

    // FIX58: gender-matched dub voices (on by default).
    private val _genderVoiceEnabled = MutableStateFlow(true)
    val genderVoiceEnabled: StateFlow<Boolean> = _genderVoiceEnabled.asStateFlow()
    private val _femaleVoice1 = MutableStateFlow(UserPreferencesRepository.DEFAULT_FEMALE_VOICE_1)
    val femaleVoice1: StateFlow<String> = _femaleVoice1.asStateFlow()
    private val _femaleVoice2 = MutableStateFlow(UserPreferencesRepository.DEFAULT_FEMALE_VOICE_2)
    val femaleVoice2: StateFlow<String> = _femaleVoice2.asStateFlow()
    private val _maleVoice = MutableStateFlow(UserPreferencesRepository.DEFAULT_MALE_VOICE)
    val maleVoice: StateFlow<String> = _maleVoice.asStateFlow()

    // FIX59: Mimvox voice mode + hub address + assignments.
    private val _voiceMode = MutableStateFlow(UserPreferencesRepository.VOICE_MODE_GEMINI)
    val voiceMode: StateFlow<String> = _voiceMode.asStateFlow()
    private val _hubBaseUrl = MutableStateFlow(UserPreferencesRepository.DEFAULT_HUB_BASE_URL)
    val hubBaseUrl: StateFlow<String> = _hubBaseUrl.asStateFlow()
    private val _mimvoxGenderEnabled = MutableStateFlow(true)
    val mimvoxGenderEnabled: StateFlow<Boolean> = _mimvoxGenderEnabled.asStateFlow()
    private val _mimvoxFemaleVoice1 = MutableStateFlow(UserPreferencesRepository.DEFAULT_MIMVOX_FEMALE_VOICE_1)
    val mimvoxFemaleVoice1: StateFlow<String> = _mimvoxFemaleVoice1.asStateFlow()
    private val _mimvoxFemaleVoice2 = MutableStateFlow(UserPreferencesRepository.DEFAULT_MIMVOX_FEMALE_VOICE_2)
    val mimvoxFemaleVoice2: StateFlow<String> = _mimvoxFemaleVoice2.asStateFlow()
    private val _mimvoxMaleVoice = MutableStateFlow(UserPreferencesRepository.DEFAULT_MIMVOX_MALE_VOICE)
    val mimvoxMaleVoice: StateFlow<String> = _mimvoxMaleVoice.asStateFlow()
    private val _mimvoxFixedVoice = MutableStateFlow(UserPreferencesRepository.DEFAULT_MIMVOX_FIXED_VOICE)
    val mimvoxFixedVoice: StateFlow<String> = _mimvoxFixedVoice.asStateFlow()
    private val _mimvoxAutoFallback = MutableStateFlow(false)
    val mimvoxAutoFallback: StateFlow<Boolean> = _mimvoxAutoFallback.asStateFlow()
    private val _mimvoxMaxLagMinutes = MutableStateFlow(UserPreferencesRepository.DEFAULT_MIMVOX_MAX_LAG_MINUTES)
    val mimvoxMaxLagMinutes: StateFlow<Int> = _mimvoxMaxLagMinutes.asStateFlow()

    private val _dubbingMode = MutableStateFlow(UserPreferencesRepository.MODE_HYBRID)
    val dubbingMode: StateFlow<String> = _dubbingMode.asStateFlow()

    private val _showDualSubtitles = MutableStateFlow(true)
    val showDualSubtitles: StateFlow<Boolean> = _showDualSubtitles.asStateFlow()

    init {
        viewModelScope.launch(exceptionHandler) {
            try {
                _userApiKey.value = repository.apiKeyFlow.first()
                _geminiApiKey2.value = repository.geminiApiKey2Flow.first()
                _geminiActiveKey.value = repository.geminiActiveKeyFlow.first()
                _volumeRatio.value = repository.volumeRatioFlow.first()
                _originalVolume.value = repository.originalVolumeFlow.first()
                _voicePersona.value = repository.voicePersonaFlow.first()
                _dubVoice.value = repository.dubVoiceFlow.first()
                _genderVoiceEnabled.value = repository.genderVoiceEnabledFlow.first()
                _femaleVoice1.value = repository.femaleVoice1Flow.first()
                _femaleVoice2.value = repository.femaleVoice2Flow.first()
                _maleVoice.value = repository.maleVoiceFlow.first()
                _voiceMode.value = repository.voiceModeFlow.first()
                _hubBaseUrl.value = repository.hubBaseUrlFlow.first()
                _mimvoxGenderEnabled.value = repository.mimvoxGenderEnabledFlow.first()
                _mimvoxFemaleVoice1.value = repository.mimvoxFemaleVoice1Flow.first()
                _mimvoxFemaleVoice2.value = repository.mimvoxFemaleVoice2Flow.first()
                _mimvoxMaleVoice.value = repository.mimvoxMaleVoiceFlow.first()
                _mimvoxFixedVoice.value = repository.mimvoxFixedVoiceFlow.first()
                _mimvoxAutoFallback.value = repository.mimvoxAutoFallbackFlow.first()
                _mimvoxMaxLagMinutes.value = repository.mimvoxMaxLagMinutesFlow.first()
                _dubbingMode.value = repository.dubbingModeFlow.first()
                _showDualSubtitles.value = repository.showDualSubtitlesFlow.first()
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

    // FIX51: fixed dub voice. Applies from the next dubbing session
    // (the model voice is fixed when the session is set up).
    fun updateDubVoice(voice: String) {
        _dubVoice.value = voice
        viewModelScope.launch(exceptionHandler) {
            repository.updateDubVoice(voice)
        }
    }

    // FIX58: like the FIX51 voice picker, these write through
    // immediately; saveSettings() also persists them. A running
    // session picks changes up through the "Giọng Gemini" button;
    // Settings changes apply from the next session.
    fun updateGenderVoiceEnabled(enabled: Boolean) {
        _genderVoiceEnabled.value = enabled
        viewModelScope.launch(exceptionHandler) {
            repository.updateGenderVoiceEnabled(enabled)
        }
    }

    fun updateFemaleVoice1(voice: String) {
        _femaleVoice1.value = voice
        viewModelScope.launch(exceptionHandler) { repository.updateFemaleVoice1(voice) }
    }

    fun updateFemaleVoice2(voice: String) {
        _femaleVoice2.value = voice
        viewModelScope.launch(exceptionHandler) { repository.updateFemaleVoice2(voice) }
    }

    fun updateMaleVoice(voice: String) {
        _maleVoice.value = voice
        viewModelScope.launch(exceptionHandler) { repository.updateMaleVoice(voice) }
    }

    // FIX59: write-through like the voice pickers, so a running
    // session picks the change up live through its collectors.
    fun updateVoiceMode(mode: String) {
        _voiceMode.value = mode
        viewModelScope.launch(exceptionHandler) { repository.updateVoiceMode(mode) }
    }

    fun updateHubBaseUrl(url: String) {
        _hubBaseUrl.value = url
        viewModelScope.launch(exceptionHandler) { repository.updateHubBaseUrl(url) }
    }

    fun updateMimvoxAutoFallback(enabled: Boolean) {
        _mimvoxAutoFallback.value = enabled
        viewModelScope.launch(exceptionHandler) { repository.updateMimvoxAutoFallback(enabled) }
    }

    fun updateMimvoxMaxLagMinutes(minutes: Int) {
        val sanitized = UserPreferencesRepository.sanitizeMimvoxMaxLagMinutes(minutes)
        _mimvoxMaxLagMinutes.value = sanitized
        viewModelScope.launch(exceptionHandler) {
            repository.updateMimvoxMaxLagMinutes(sanitized)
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

    fun saveSettings() {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateApiKey(_userApiKey.value)
                repository.updateGeminiApiKey2(_geminiApiKey2.value)
                repository.updateVoicePersona(_voicePersona.value)
                repository.updateDubVoice(_dubVoice.value)
                repository.updateGenderVoiceEnabled(_genderVoiceEnabled.value)
                repository.updateFemaleVoice1(_femaleVoice1.value)
                repository.updateFemaleVoice2(_femaleVoice2.value)
                repository.updateMaleVoice(_maleVoice.value)
                repository.updateVoiceMode(_voiceMode.value)
                repository.updateHubBaseUrl(_hubBaseUrl.value)
                repository.updateMimvoxAutoFallback(_mimvoxAutoFallback.value)
                repository.updateMimvoxMaxLagMinutes(_mimvoxMaxLagMinutes.value)
                repository.updateDubbingMode(_dubbingMode.value)
                repository.updateShowDualSubtitles(_showDualSubtitles.value)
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
