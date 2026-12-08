package com.alad.app.presentation.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.alad.app.data.repository.DubbingSessionRepository
import com.alad.app.data.repository.UserPreferencesRepository
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(private val repository: UserPreferencesRepository) : ViewModel() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("MainViewModel", "Unhandled coroutine error", throwable)
    }

    // Decoupled session state observed from DubbingSessionRepository
    val isConnected: StateFlow<Boolean> = DubbingSessionRepository.isDubbingRunning
    val audioAmplitude: StateFlow<Float> = DubbingSessionRepository.audioAmplitude
    val catchUpSpeed: StateFlow<Float> = DubbingSessionRepository.catchUpSpeed
    val statusMessage: StateFlow<String> = DubbingSessionRepository.connectionStatus
    // FIX48: per-player headphone-routing warnings (null = routing
    // fine) — FIX46's single shared slot let one player's success
    // erase the other player's failure.
    val routingWarningDub: StateFlow<String?> = DubbingSessionRepository.routingWarningDub
    val routingWarningBackground: StateFlow<String?> = DubbingSessionRepository.routingWarningBackground
    // FIX48: which device each track is actually playing through.
    val routedDeviceDub: StateFlow<String> = DubbingSessionRepository.routedDeviceDub
    val routedDeviceBackground: StateFlow<String> = DubbingSessionRepository.routedDeviceBackground
    // FIX50: normalized dub level (peak %) + notification channel volume (X/7).
    val dubLevelText: StateFlow<String> = DubbingSessionRepository.dubLevelText
    val liveSubtitleText: StateFlow<String> = DubbingSessionRepository.liveSubtitleText
    val liveSourceSubtitleText: StateFlow<String> = DubbingSessionRepository.liveSourceSubtitleText

    // Audio Mixer State
    val dubbingVolume: StateFlow<Float> = DubbingSessionRepository.dubbingVolume
    val isDubbingMuted: StateFlow<Boolean> = DubbingSessionRepository.isDubbingMuted
    val originalVolumeRatio: StateFlow<Float> = DubbingSessionRepository.originalVolumeRatio
    val dubbingPlaybackSpeed: StateFlow<Float> = DubbingSessionRepository.dubbingPlaybackSpeed
    val isOriginalMuted: StateFlow<Boolean> = DubbingSessionRepository.isOriginalMuted
    val showDualSubtitles: StateFlow<Boolean> = DubbingSessionRepository.showDualSubtitles

    val sourceLang: StateFlow<String> = repository.sourceLangFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "en")

    val targetLang: StateFlow<String> = repository.targetLangFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "vi")

    val targetDialect: StateFlow<String> = repository.targetDialectFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    val dubbingMode: StateFlow<String> = repository.dubbingModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.MODE_HYBRID)

    val externalAppMode: StateFlow<Boolean> = repository.externalAppModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // FIX29: voice filter for external-app mode (mute the other app,
    // keep only the background, dub over it on the notification stream,
    // FIX49; was the alarm stream).
    val filterOriginalVoice: StateFlow<Boolean> = repository.filterOriginalVoiceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // FIX35: translate whole sentences (wait for the sentence to finish).
    val wholeSentence: StateFlow<Boolean> = repository.wholeSentenceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // FIX44: spectral music filter (port from DubLive v1.0.8).
    val spectralMusicFilter: StateFlow<Boolean> = repository.spectralMusicFilterFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val voicePersona: StateFlow<String> = repository.voicePersonaFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "Puck")

    // FIX51: fixed dub voice id ("" = mirror the speaker). Shown on
    // the main screen instead of the persona name while a preset
    // voice is on — the persona DSP is skipped then, so showing the
    // persona would be wrong.
    val dubVoice: StateFlow<String> = repository.dubVoiceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_DUB_VOICE)

    // FIX58: gender-matched voice state for the "Giọng Gemini"
    // picker, plus the voice the live session is using right now.
    val genderVoiceEnabled: StateFlow<Boolean> = repository.genderVoiceEnabledFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val femaleVoice1: StateFlow<String> = repository.femaleVoice1Flow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_FEMALE_VOICE_1)
    val femaleVoice2: StateFlow<String> = repository.femaleVoice2Flow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_FEMALE_VOICE_2)
    val maleVoice: StateFlow<String> = repository.maleVoiceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_MALE_VOICE)
    val activeDubVoice: StateFlow<String> = DubbingSessionRepository.activeDubVoice

    // FIX59: Mimvox voice mode state for the picker + card.
    val voiceMode: StateFlow<String> = repository.voiceModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.VOICE_MODE_GEMINI)
    val hubBaseUrl: StateFlow<String> = repository.hubBaseUrlFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_HUB_BASE_URL)
    val mimvoxGenderEnabled: StateFlow<Boolean> = repository.mimvoxGenderEnabledFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    val mimvoxFemaleVoice1: StateFlow<String> = repository.mimvoxFemaleVoice1Flow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_MIMVOX_FEMALE_VOICE_1)
    val mimvoxFemaleVoice2: StateFlow<String> = repository.mimvoxFemaleVoice2Flow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_MIMVOX_FEMALE_VOICE_2)
    val mimvoxMaleVoice: StateFlow<String> = repository.mimvoxMaleVoiceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_MIMVOX_MALE_VOICE)
    val mimvoxFixedVoice: StateFlow<String> = repository.mimvoxFixedVoiceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_MIMVOX_FIXED_VOICE)
    val mimvoxStatus: StateFlow<String> = DubbingSessionRepository.mimvoxStatus
    val mimvoxMaxLagMinutes: StateFlow<Int> = repository.mimvoxMaxLagMinutesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferencesRepository.DEFAULT_MIMVOX_MAX_LAG_MINUTES)

    init {
        viewModelScope.launch(exceptionHandler) {
            try {
                // Initialize session repository once with saved mixer preferences
                DubbingSessionRepository.setDubbingVolume(repository.volumeRatioFlow.first())
                DubbingSessionRepository.setDubbingMuted(repository.isDubbingMutedFlow.first())
                DubbingSessionRepository.setOriginalVolumeRatio(repository.originalVolumeFlow.first())
                DubbingSessionRepository.setOriginalMuted(repository.isOriginalMutedFlow.first())
            } catch (e: Exception) {
                Log.e("MainViewModel", "Error reading initial mixer settings", e)
            }
        }
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.showDualSubtitlesFlow.collect { show ->
                    DubbingSessionRepository.setShowDualSubtitles(show)
                }
            } catch (e: Exception) {
                Log.e("MainViewModel", "Error reading showDualSubtitles", e)
            }
        }
    }

    fun updateSourceLang(lang: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateSourceLang(lang)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update source language", e)
            }
        }
    }

    fun updateTargetLang(lang: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateTargetLang(lang)
                // Clear dialect when language changes to standard
                repository.updateTargetDialect("")
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update target language", e)
            }
        }
    }

    fun updateTargetDialect(dialect: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateTargetDialect(dialect)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update target dialect", e)
            }
        }
    }

    fun setDubbingVolume(vol: Float) {
        DubbingSessionRepository.setDubbingVolume(vol)
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateVolumeRatio(vol)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to save dubbing volume", e)
            }
        }
    }

    fun toggleDubbingMute() {
        DubbingSessionRepository.toggleDubbingMute()
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateDubbingMuted(DubbingSessionRepository.isDubbingMuted.value)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to save dubbing mute", e)
            }
        }
    }

    fun setOriginalVolumeRatio(ratio: Float) {
        DubbingSessionRepository.setOriginalVolumeRatio(ratio)
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateOriginalVolume(ratio)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to save original volume", e)
            }
        }
    }

    fun setDubbingPlaybackSpeed(speed: Float) {
        DubbingSessionRepository.setDubbingPlaybackSpeed(speed)
    }

    fun toggleOriginalMute() {
        DubbingSessionRepository.toggleOriginalMute()
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateOriginalMuted(DubbingSessionRepository.isOriginalMuted.value)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to save original mute", e)
            }
        }
    }

    fun updateDubbingMode(mode: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateDubbingMode(mode)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update dubbing mode", e)
            }
        }
    }

    fun updateExternalAppMode(enabled: Boolean) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateExternalAppMode(enabled)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update external app mode", e)
            }
        }
    }

    fun updateFilterOriginalVoice(enabled: Boolean) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateFilterOriginalVoice(enabled)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update filter original voice", e)
            }
        }
    }

    fun updateWholeSentence(enabled: Boolean) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateWholeSentence(enabled)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update whole sentence", e)
            }
        }
    }

    fun updateSpectralMusicFilter(enabled: Boolean) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateSpectralMusicFilter(enabled)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update spectral music filter", e)
            }
        }
    }

    fun updateVoicePersona(voice: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateVoicePersona(voice)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update voice persona", e)
            }
        }
    }

    /**
     * FIX58 "Giọng Gemini" picker actions. Each writes the
     * preference immediately (like the FIX51 dub-voice picker) and,
     * when a session is running, asks the service to apply it now
     * through the same voice-switch path the gender classifier
     * uses. Preset voices are rendered on the phone by Gemini;
     * none of this depends on a PC.
     */
    fun pickAutoGenderVoice() {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateVoiceMode(UserPreferencesRepository.VOICE_MODE_GEMINI)
                repository.updateGenderVoiceEnabled(true)
                if (dubVoice.value.isEmpty()) {
                    repository.updateDubVoice(UserPreferencesRepository.DEFAULT_DUB_VOICE)
                }
                DubbingSessionRepository.requestManualVoice(
                    DubbingSessionRepository.ManualVoiceRequest(kind = "auto")
                )
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to enable gender voice", e)
            }
        }
    }

    fun pickFixedGeminiVoice(voiceId: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateVoiceMode(UserPreferencesRepository.VOICE_MODE_GEMINI)
                repository.updateGenderVoiceEnabled(false)
                repository.updateDubVoice(voiceId)
                DubbingSessionRepository.requestManualVoice(
                    DubbingSessionRepository.ManualVoiceRequest(kind = "fixed", voiceId = voiceId)
                )
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to pick fixed voice", e)
            }
        }
    }

    fun pickSlotVoice(slot: String, voiceId: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                when (slot) {
                    "FEMALE_1" -> repository.updateFemaleVoice1(voiceId)
                    "FEMALE_2" -> repository.updateFemaleVoice2(voiceId)
                    "MALE" -> repository.updateMaleVoice(voiceId)
                }
                DubbingSessionRepository.requestManualVoice(
                    DubbingSessionRepository.ManualVoiceRequest(
                        kind = "slot", voiceId = voiceId, slot = slot
                    )
                )
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to pick slot voice", e)
            }
        }
    }

    /**
     * FIX59 Mimvox picker actions. Like the Gemini picks, each
     * writes preferences immediately and asks the running
     * service to apply now; switching to Mimvox never
     * reconnects the Gemini session (translation continues,
     * only the speaking voice changes).
     */
    fun pickMimvoxAutoVoice() {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateMimvoxGenderEnabled(true)
                repository.updateVoiceMode(UserPreferencesRepository.VOICE_MODE_MIMVOX)
                DubbingSessionRepository.requestManualVoice(
                    DubbingSessionRepository.ManualVoiceRequest(kind = "mimvox_auto")
                )
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to enable Mimvox gender voice", e)
            }
        }
    }

    fun pickMimvoxFixedVoice(voiceId: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateMimvoxFixedVoice(voiceId)
                repository.updateMimvoxGenderEnabled(false)
                repository.updateVoiceMode(UserPreferencesRepository.VOICE_MODE_MIMVOX)
                DubbingSessionRepository.requestManualVoice(
                    DubbingSessionRepository.ManualVoiceRequest(
                        kind = "mimvox_fixed", voiceId = voiceId
                    )
                )
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to pick fixed Mimvox voice", e)
            }
        }
    }

    fun pickMimvoxSlotVoice(slot: String, voiceId: String) {
        viewModelScope.launch(exceptionHandler) {
            try {
                when (slot) {
                    "FEMALE_1" -> repository.updateMimvoxFemaleVoice1(voiceId)
                    "FEMALE_2" -> repository.updateMimvoxFemaleVoice2(voiceId)
                    "MALE" -> repository.updateMimvoxMaleVoice(voiceId)
                }
                DubbingSessionRepository.requestManualVoice(
                    DubbingSessionRepository.ManualVoiceRequest(
                        kind = "mimvox_slot", voiceId = voiceId, slot = slot
                    )
                )
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to pick Mimvox slot voice", e)
            }
        }
    }

    fun updateMimvoxMaxLagMinutes(minutes: Int) {
        viewModelScope.launch(exceptionHandler) {
            try {
                repository.updateMimvoxMaxLagMinutes(minutes)
            } catch (e: Exception) {
                Log.e("MainViewModel", "Failed to update Mimvox lag cap", e)
            }
        }
    }

    fun updateStatus(status: String) {
        DubbingSessionRepository.setConnectionStatus(status)
    }
}

class MainViewModelFactory(private val repository: UserPreferencesRepository) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return MainViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
