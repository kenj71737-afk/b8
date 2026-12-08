package com.alad.app.data.repository

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth for the real-time dubbing session state.
 * Decouples the Android Service lifecycle from UI components (MainScreen, OverlayWidget).
 */
object DubbingSessionRepository {

    private val repositoryScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var silenceJob: Job? = null
    private var isNewTurn = true
    private var isNewSourceTurn = true

    private val _isDubbingRunning = MutableStateFlow(false)
    val isDubbingRunning: StateFlow<Boolean> = _isDubbingRunning.asStateFlow()

    // FIX58: the preset voice the live session is actually
    // speaking with right now ("" = mirroring / no session), and
    // which speaker slot it belongs to. The "Giọng Gemini" picker
    // (main screen + floating pill) shows this as the current
    // choice; the service updates it on every voice switch.
    private val _activeDubVoice = MutableStateFlow("")
    val activeDubVoice: StateFlow<String> = _activeDubVoice.asStateFlow()
    private val _activeSpeakerSlot = MutableStateFlow("")
    val activeSpeakerSlot: StateFlow<String> = _activeSpeakerSlot.asStateFlow()

    fun setActiveDubVoice(voiceId: String, slot: String) {
        _activeDubVoice.value = voiceId
        _activeSpeakerSlot.value = slot
    }

    // FIX59: Mimvox queue/error status line ("Giọng Mimvox:
    // chờ N câu, trễ ~X phút", hub unreachable, API off...),
    // shown on the main screen card, the floating pill and the
    // subtitle bubble. Empty = Gemini voice mode (or no
    // session), so the UI simply hides the line.
    private val _mimvoxStatus = MutableStateFlow("")
    val mimvoxStatus: StateFlow<String> = _mimvoxStatus.asStateFlow()

    fun setMimvoxStatus(status: String) {
        _mimvoxStatus.value = status
    }

    /**
     * FIX58: a manual voice request from the "Giọng Gemini"
     * picker. [kind] is "auto" (gender-matched), "fixed" (one
     * preset voice, [voiceId] set, "" = mirror the speaker), or
     * "slot" (a Nữ 1 / Nữ 2 / Nam assignment changed, [slot] +
     * [voiceId] set).
     * FIX59 adds the Mimvox kinds: "mimvox_auto" (Mimvox voice
     * by speaker gender), "mimvox_fixed" (one Mimvox voice,
     * [voiceId] set), "mimvox_slot" (a Mimvox Nữ 1 / Nữ 2 /
     * Nam assignment changed). Picking any Gemini kind switches
     * the voice mode back to Gemini; picking a Mimvox kind
     * switches to Mimvox — neither reconnects the Gemini
     * session by itself. The service collects these while dubbing
     * and applies them immediately (reconnecting when the preset
     * voice changes); with no session running the picker only
     * writes preferences.
     */
    data class ManualVoiceRequest(
        val kind: String,
        val voiceId: String = "",
        val slot: String = ""
    )

    private val _manualVoiceRequests = MutableSharedFlow<ManualVoiceRequest>(
        replay = 0, extraBufferCapacity = 8
    )
    val manualVoiceRequests: SharedFlow<ManualVoiceRequest> =
        _manualVoiceRequests.asSharedFlow()

    fun requestManualVoice(request: ManualVoiceRequest) {
        _manualVoiceRequests.tryEmit(request)
    }

    private val _audioAmplitude = MutableStateFlow(0f)
    // Estimated delay from first captured audio to first translated audio response.
    private val _estimatedDubbingDelayMs = MutableStateFlow(5000)
    val estimatedDubbingDelayMs: StateFlow<Int> = _estimatedDubbingDelayMs.asStateFlow()

    fun setEstimatedDubbingDelayMs(value: Int) {
        // FIX31: auto delay cap raised 10s -> 20s so long sentences and
        // slow networks can still sync (was clipping real latency).
        val bounded = value.coerceIn(3000, 20000)
        _estimatedDubbingDelayMs.value = bounded
        if (_autoSyncEnabled.value) _selectedMediaDelayMs.value = bounded
    }

    private val _selectedMediaDelayMs = MutableStateFlow(5000)
    val selectedMediaDelayMs: StateFlow<Int> = _selectedMediaDelayMs.asStateFlow()
    private val _autoSyncEnabled = MutableStateFlow(true)
    val autoSyncEnabled: StateFlow<Boolean> = _autoSyncEnabled.asStateFlow()
    fun setAutoSyncEnabled(enabled: Boolean) { _autoSyncEnabled.value = enabled }
    fun setSelectedMediaDelayMs(value: Int) {
        // FIX31: cap 10s -> 20s (matches the auto estimate above).
        _selectedMediaDelayMs.value = value.coerceIn(3000, 20000)
    }
    val audioAmplitude: StateFlow<Float> = _audioAmplitude.asStateFlow()

    private val _connectionStatus = MutableStateFlow("Disconnected")
    val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

    // FIX48: per-player headphone-routing warnings. FIX46 used one
    // shared slot, so a later success from the dub player erased
    // the background player's failure (and vice versa) — the red
    // line could say nothing was wrong while the background was
    // still on the speaker (FIX47 report §3.2.3). Each player now
    // has its own slot; the UI shows both lines. Null = routing is
    // fine, or no earphones so the speaker is expected.
    private val _routingWarningDub = MutableStateFlow<String?>(null)
    val routingWarningDub: StateFlow<String?> = _routingWarningDub.asStateFlow()
    private val _routingWarningBackground = MutableStateFlow<String?>(null)
    val routingWarningBackground: StateFlow<String?> = _routingWarningBackground.asStateFlow()

    fun setRoutingWarningDub(warning: String?) {
        _routingWarningDub.value = warning
    }

    fun setRoutingWarningBackground(warning: String?) {
        _routingWarningBackground.value = warning
    }

    // FIX48: which device each track is actually playing through
    // (from AudioTrack.getRoutedDevice), refreshed by the service
    // watchdog — so the next phone test can tell for sure which
    // track is on the earphones and which is on the speaker,
    // instead of guessing from the (shared) warning line.
    private val _routedDeviceDub = MutableStateFlow("chưa rõ")
    val routedDeviceDub: StateFlow<String> = _routedDeviceDub.asStateFlow()
    private val _routedDeviceBackground = MutableStateFlow("chưa rõ")
    val routedDeviceBackground: StateFlow<String> = _routedDeviceBackground.asStateFlow()

    fun setRoutedDeviceDub(label: String) {
        _routedDeviceDub.value = label
    }

    fun setRoutedDeviceBackground(label: String) {
        _routedDeviceBackground.value = label
    }

    // FIX50: dub-voice level after normalization (peak % of the audio
    // actually written to the track) + the notification channel volume
    // (X/7) — so the next phone test can tell whether a quiet voice
    // is the model level, the channel volume, or the dub slider,
    // instead of guessing. Refreshed every second by the service
    // while dubbing.
    private val _dubLevelText =
        MutableStateFlow("Mức giọng lồng: — • Kênh thông báo: —")
    val dubLevelText: StateFlow<String> = _dubLevelText.asStateFlow()

    fun setDubLevelText(text: String) {
        _dubLevelText.value = text
    }

    // Live translated subtitle text
    private val _liveSubtitleText = MutableStateFlow("")
    val liveSubtitleText: StateFlow<String> = _liveSubtitleText.asStateFlow()

    // Live source audio transcript text (for dual subtitle display)
    private val _liveSourceSubtitleText = MutableStateFlow("")
    val liveSourceSubtitleText: StateFlow<String> = _liveSourceSubtitleText.asStateFlow()

    private val _isSubtitleOverlayVisible = MutableStateFlow(true)
    val isSubtitleOverlayVisible: StateFlow<Boolean> = _isSubtitleOverlayVisible.asStateFlow()

    // Real-time audio mixer session controls
    private val _dubbingVolume = MutableStateFlow(1.0f)
    val dubbingVolume: StateFlow<Float> = _dubbingVolume.asStateFlow()

    private val _isDubbingMuted = MutableStateFlow(false)
    val isDubbingMuted: StateFlow<Boolean> = _isDubbingMuted.asStateFlow()

    private val _originalVolumeRatio = MutableStateFlow(0.30f)
    val originalVolumeRatio: StateFlow<Float> = _originalVolumeRatio.asStateFlow()

    // Playback speed for the translated voice stream (1.0 = normal speed).
    private val _dubbingPlaybackSpeed = MutableStateFlow(1.0f)
    val dubbingPlaybackSpeed: StateFlow<Float> = _dubbingPlaybackSpeed.asStateFlow()

    // FIX20: auto catch-up speed currently applied (0 = off, back to the
    // user's chosen speed). Shown in the UI so the speed-up is visible.
    private val _catchUpSpeed = MutableStateFlow(0f)
    val catchUpSpeed: StateFlow<Float> = _catchUpSpeed.asStateFlow()

    fun setCatchUpSpeed(speed: Float) {
        _catchUpSpeed.value = speed
    }

    private val _isOriginalMuted = MutableStateFlow(false)
    val isOriginalMuted: StateFlow<Boolean> = _isOriginalMuted.asStateFlow()

    private val _showDualSubtitles = MutableStateFlow(true)
    val showDualSubtitles: StateFlow<Boolean> = _showDualSubtitles.asStateFlow()

    fun setDubbingRunning(running: Boolean) {
        _isDubbingRunning.value = running
        if (!running) {
            _audioAmplitude.value = 0f
            _catchUpSpeed.value = 0f
            _connectionStatus.value = "Disconnected"
            _routingWarningDub.value = null
            _routingWarningBackground.value = null
            _routedDeviceDub.value = "chưa rõ"
            _routedDeviceBackground.value = "chưa rõ"
            _dubLevelText.value = "Mức giọng lồng: — • Kênh thông báo: —"
            _activeDubVoice.value = ""
            _activeSpeakerSlot.value = ""
            _mimvoxStatus.value = ""
            clearSubtitle()
        }
    }

    fun setAudioAmplitude(amplitude: Float) {
        _audioAmplitude.value = amplitude
    }

    fun setConnectionStatus(status: String) {
        _connectionStatus.value = status
    }

    // FIX54: keep only the CURRENT sentence for the bubble. The
    // translate model never sends turnComplete (FIX34), so the old
    // code just appended every fragment until the 180-char cap
    // trimmed the head — the bubble grew into a long block (FIX53
    // test: fragments accumulated for 22 minutes) instead of
    // following the sentence being spoken. A sentence ends at
    // 。！？；… (Chinese) or .!? (Vietnamese/English); once a
    // terminator is followed by new text, only the text after the
    // last terminator is the current sentence. A complete sentence
    // with nothing after its terminator stays visible until the
    // next sentence starts.
    private fun takeCurrentSentence(text: String): String {
        var lastTerm = -1
        for (i in text.indices) {
            val c = text[i]
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '…' ||
                c == '.' || c == '!' || c == '?'
            ) lastTerm = i
        }
        if (lastTerm < 0) return text
        val tail = text.substring(lastTerm + 1).trim()
        if (tail.isEmpty()) return text
        Log.d("DubbingSessionRepository", "FIX54: new sentence — '$tail'")
        return tail
    }

    // FIX55: cap a single very long sentence for the bubble. The old
    // code kept the text from the first space at/after length-130 —
    // for Chinese (no spaces) that fell back to takeLast(130), an
    // arbitrary mid-phrase cut, and for Vietnamese it cut mid-clause;
    // the bubble also sawtoothed 180 -> ~130 chars as the sentence
    // grew. Now, when the current sentence exceeds the 180-char cap,
    // keep the newest ~150 chars cut at the nearest clause boundary
    // (、，,；;：: or space) so the visible tail starts at a clause
    // and always shows the latest words. The cap itself is unchanged
    // so the bubble does not grow.
    private fun capLongSentence(sentence: String, kind: String): String {
        val cap = 180
        val targetTail = 150
        if (sentence.length <= cap) return sentence
        // Acceptable cut starts keep a tail of 80..cap chars; pick the
        // clause boundary whose tail is closest to targetTail. Ties
        // keep the earlier boundary (more context).
        val minStart = sentence.length - cap
        val maxStart = sentence.length - 80
        val idealStart = sentence.length - targetTail
        var bestStart = -1
        var bestDist = Int.MAX_VALUE
        for (i in minStart until sentence.length) {
            val c = sentence[i]
            if (c == '、' || c == '，' || c == ',' || c == '；' || c == ';' ||
                c == '：' || c == ':' || c == ' '
            ) {
                val start = i + 1
                if (start > maxStart) break
                val dist = kotlin.math.abs(start - idealStart)
                if (dist < bestDist) {
                    bestDist = dist
                    bestStart = start
                }
            }
        }
        val tail = if (bestStart > 0) {
            sentence.substring(bestStart).trimStart()
        } else {
            sentence.takeLast(targetTail)
        }
        Log.d(
            "DubbingSessionRepository",
            "FIX55: long sentence trimmed ($kind) ${sentence.length} -> ${tail.length} chars — '$tail'"
        )
        return tail
    }

    fun appendSubtitleText(textChunk: String) {
        val trimmed = textChunk.trim()
        if (trimmed.isEmpty()) return

        silenceJob?.cancel()

        if (isNewTurn) {
            isNewTurn = false
            _liveSubtitleText.value = trimmed
            return
        }

        val current = _liveSubtitleText.value
        val updated = if (current.isEmpty()) {
            trimmed
        } else if (trimmed.startsWith(current, ignoreCase = true)) {
            trimmed
        } else if (current.startsWith(trimmed, ignoreCase = true) || current.endsWith(trimmed, ignoreCase = true)) {
            current
        } else {
            if (current.endsWith(" ") || trimmed.startsWith(" ") || trimmed.startsWith(",") || trimmed.startsWith(".")) {
                current + trimmed
            } else {
                "$current $trimmed"
            }
        }

        _liveSubtitleText.value = capLongSentence(takeCurrentSentence(updated), "vi")
    }

    fun appendSourceSubtitleText(textChunk: String) {
        val trimmed = textChunk.trim()
        if (trimmed.isEmpty()) return

        silenceJob?.cancel()

        if (isNewSourceTurn) {
            isNewSourceTurn = false
            _liveSourceSubtitleText.value = trimmed
            return
        }

        val current = _liveSourceSubtitleText.value
        val updated = if (current.isEmpty()) {
            trimmed
        } else if (trimmed.startsWith(current, ignoreCase = true)) {
            trimmed
        } else if (current.startsWith(trimmed, ignoreCase = true) || current.endsWith(trimmed, ignoreCase = true)) {
            current
        } else {
            if (current.endsWith(" ") || trimmed.startsWith(" ") || trimmed.startsWith(",") || trimmed.startsWith(".")) {
                current + trimmed
            } else {
                "$current $trimmed"
            }
        }

        _liveSourceSubtitleText.value = capLongSentence(takeCurrentSentence(updated), "zh")
    }

    fun onTurnComplete() {
        isNewTurn = true
        isNewSourceTurn = true
        silenceJob?.cancel()
        silenceJob = repositoryScope.launch {
            delay(4500)
            _liveSubtitleText.value = ""
            _liveSourceSubtitleText.value = ""
        }
    }

    fun clearSubtitle() {
        silenceJob?.cancel()
        _liveSubtitleText.value = ""
        _liveSourceSubtitleText.value = ""
        isNewTurn = true
        isNewSourceTurn = true
    }

    fun toggleSubtitleOverlayVisibility() {
        val newVisibility = !_isSubtitleOverlayVisible.value
        _isSubtitleOverlayVisible.value = newVisibility
        if (newVisibility) {
            clearSubtitle()
        }
    }

    fun setSubtitleOverlayVisibility(visible: Boolean) {
        _isSubtitleOverlayVisible.value = visible
        if (visible) {
            clearSubtitle()
        }
    }

    fun setDubbingVolume(volume: Float) {
        _dubbingVolume.value = volume.coerceIn(0f, 1f)
    }

    fun toggleDubbingMute() {
        _isDubbingMuted.value = !_isDubbingMuted.value
    }

    fun setDubbingMuted(muted: Boolean) {
        _isDubbingMuted.value = muted
    }

    fun setOriginalVolumeRatio(ratio: Float) {
        _originalVolumeRatio.value = ratio.coerceIn(0f, 1f)
    }

    fun setDubbingPlaybackSpeed(speed: Float) {
        _dubbingPlaybackSpeed.value = speed.coerceIn(0.75f, 1.35f)
    }

    fun toggleOriginalMute() {
        _isOriginalMuted.value = !_isOriginalMuted.value
    }

    fun setOriginalMuted(muted: Boolean) {
        _isOriginalMuted.value = muted
    }

    fun setShowDualSubtitles(show: Boolean) {
        _showDualSubtitles.value = show
    }

    fun resetSession() {
        _isDubbingRunning.value = false
        _audioAmplitude.value = 0f
        _connectionStatus.value = "Disconnected"
        _routingWarningDub.value = null
        _routingWarningBackground.value = null
        _routedDeviceDub.value = "chưa rõ"
        _routedDeviceBackground.value = "chưa rõ"
        _dubLevelText.value = "Mức giọng lồng: — • Kênh thông báo: —"
        _activeDubVoice.value = ""
        _activeSpeakerSlot.value = ""
        _mimvoxStatus.value = ""
        _estimatedDubbingDelayMs.value = 5000
        _selectedMediaDelayMs.value = 5000
        _autoSyncEnabled.value = true
        clearSubtitle()
    }
}
