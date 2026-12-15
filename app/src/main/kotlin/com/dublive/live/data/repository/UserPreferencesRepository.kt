package com.dublive.live.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "dublive_settings")

class UserPreferencesRepository(private val context: Context) {

    companion object {
        val WS_URL = stringPreferencesKey("ws_url")
        val API_KEY = stringPreferencesKey("api_key")
        val SOURCE_LANG = stringPreferencesKey("source_lang")
        val TARGET_LANG = stringPreferencesKey("target_lang")
        val TARGET_DIALECT = stringPreferencesKey("target_dialect")
        val VOLUME_RATIO = floatPreferencesKey("volume_ratio") // Dubbing volume
        val IS_DUBBING_MUTED = booleanPreferencesKey("is_dubbing_muted")
        val ORIGINAL_VOLUME = floatPreferencesKey("original_volume")
        val IS_ORIGINAL_MUTED = booleanPreferencesKey("is_original_muted")
        val VOICE_PERSONA = stringPreferencesKey("voice_persona")
        // FIX51: fixed dub voice — a preset Gemini voice sent to the
        // Live Translate session via speech_config (see
        // DubLiveWebSocketManager.sendGeminiSetup). Empty string = no
        // speech_config, the model mirrors each speaker's own voice
        // (the behaviour of FIX44-FIX50). The voice ids below are
        // sent verbatim to the API; they were verified against
        // GET /v1beta/voices?type=prebuilt on 05/12/2026 (full list,
        // 1000 voices, no next page). Only Charon and Aoede of the
        // classic Gemini voice names are still offered — Fenrir,
        // Puck, Kore and Leda are NOT in the prebuilt list, so they
        // must not be added here. There is no vi-VN voice in the
        // list; the preset voices speak the target language
        // (Vietnamese) with the model's own rendering — how natural
        // that sounds in Vietnamese is a phone-test question.
        val DUB_VOICE = stringPreferencesKey("dub_voice")
        val DUBBING_MODE = stringPreferencesKey("dubbing_mode")
        val SHOW_DUAL_SUBTITLES = booleanPreferencesKey("show_dual_subtitles")
        // FIX35: dịch nguyên câu hoàn chỉnh — bật thì dặn Gemini chờ nhân
        // vật nói hết câu rồi dịch cả câu, tắt thì dịch ngay từng cụm ngắn
        // như cũ. Mặc định tắt.
        val WHOLE_SENTENCE = booleanPreferencesKey("whole_sentence")
        // FIX44: lọc nhạc nền bằng phổ tần số (port từ DubLive v1.0.8) —
        // chỉ khung tiếng giống giọng nói mới mở được câu dịch; nhạc dạo
        // hay khoảng nghỉ giữa thoại không bị dịch thành lời. Mặc định bật.
        val SPECTRAL_MUSIC_FILTER = booleanPreferencesKey("spectral_music_filter")
        // FIX27: second Gemini API key (another Google account) + which key
        // is currently active. Key 1 stays in API_KEY ("api_key") so existing
        // installs keep their key; key 2 is optional.
        val GEMINI_API_KEY_2 = stringPreferencesKey("gemini_api_key_2")
        val GEMINI_ACTIVE_KEY = intPreferencesKey("gemini_active_key")
        // DubLive v1.0.54 structural port: one-time import marker for
        // the pre-port SharedPreferences file (see importLegacyPrefs).
        val LEGACY_DUBLIVE_IMPORTED = booleanPreferencesKey("legacy_dublive_imported")

        const val MODE_HYBRID = "HYBRID"               // Voice dubbing + Live subtitles
        const val MODE_AUDIO_ONLY = "AUDIO_ONLY"       // Voice dubbing only
        const val MODE_SUBTITLE_ONLY = "SUBTITLE_ONLY" // Live subtitles only (silent mode)

        val AVAILABLE_VOICES = listOf(
            "Puck",    // Energetic & Friendly
            "Charon",  // Deep & Resonant
            "Aoede",   // Melodic & Warm
            "Fenrir",  // Crisp & Authoritative
            "Kore"     // Gentle & Calm
        )

        // FIX51: fixed dub voices (id to badge). Ids are the Voices
        // API ids, verified 05/12/2026 — see DUB_VOICE above.
        // Default is Charon: a deep male voice, the closest to a
        // film dub for a male lead. Empty id = keep the original
        // speaker's voice (mirroring). One fixed voice means EVERY
        // character in the film shares it — that trade-off is stated
        // in the Settings hint, not hidden. Labels live in
        // strings.xml (dub_charon, dub_algenib, ...).
        val AVAILABLE_DUB_VOICES = listOf(
            "charon" to "Nam trầm",
            "algenib" to "Nam trầm · kể chuyện",
            "alnilam" to "Nam trầm · dứt khoát",
            "aoede" to "Nữ vừa · dẫn chương trình",
            "achernar" to "Nữ cao · kể chuyện",
            "callirrhoe" to "Nữ vừa · thân thiện",
            "" to "Mirroring"
        )
        const val DEFAULT_DUB_VOICE = "charon"
    }

    val wsUrlFlow: Flow<String> = context.dataStore.data.map { it[WS_URL] ?: "ws://192.168.1.100:8000/ws/dub" }.distinctUntilChanged()
    val apiKeyFlow: Flow<String> = context.dataStore.data.map { it[API_KEY] ?: "" }.distinctUntilChanged()
    val sourceLangFlow: Flow<String> = context.dataStore.data.map { it[SOURCE_LANG] ?: "en" }.distinctUntilChanged()
    val targetLangFlow: Flow<String> = context.dataStore.data.map { it[TARGET_LANG] ?: "vi" }.distinctUntilChanged()
    val targetDialectFlow: Flow<String> = context.dataStore.data.map { it[TARGET_DIALECT] ?: "" }.distinctUntilChanged()
    val volumeRatioFlow: Flow<Float> = context.dataStore.data.map { it[VOLUME_RATIO] ?: 1.0f }.distinctUntilChanged()
    val isDubbingMutedFlow: Flow<Boolean> = context.dataStore.data.map { it[IS_DUBBING_MUTED] ?: false }.distinctUntilChanged()
    val originalVolumeFlow: Flow<Float> = context.dataStore.data.map { it[ORIGINAL_VOLUME] ?: 0.30f }.distinctUntilChanged()
    val isOriginalMutedFlow: Flow<Boolean> = context.dataStore.data.map { it[IS_ORIGINAL_MUTED] ?: false }.distinctUntilChanged()
    val voicePersonaFlow: Flow<String> = context.dataStore.data.map { it[VOICE_PERSONA] ?: "Puck" }.distinctUntilChanged()
    // FIX51: fixed dub voice (preset voice id, "" = mirror the
    // speaker). Default Charon.
    val dubVoiceFlow: Flow<String> = context.dataStore.data.map { it[DUB_VOICE] ?: DEFAULT_DUB_VOICE }.distinctUntilChanged()
    val dubbingModeFlow: Flow<String> = context.dataStore.data.map { it[DUBBING_MODE] ?: MODE_HYBRID }.distinctUntilChanged()
    val showDualSubtitlesFlow: Flow<Boolean> = context.dataStore.data.map { it[SHOW_DUAL_SUBTITLES] ?: true }.distinctUntilChanged()
    val wholeSentenceFlow: Flow<Boolean> = context.dataStore.data.map { it[WHOLE_SENTENCE] ?: false }.distinctUntilChanged()
    val spectralMusicFilterFlow: Flow<Boolean> = context.dataStore.data.map { it[SPECTRAL_MUSIC_FILTER] ?: true }.distinctUntilChanged()
    val geminiApiKey2Flow: Flow<String> = context.dataStore.data.map { it[GEMINI_API_KEY_2] ?: "" }.distinctUntilChanged()
    val geminiActiveKeyFlow: Flow<Int> = context.dataStore.data.map { it[GEMINI_ACTIVE_KEY] ?: 0 }.distinctUntilChanged()

    suspend fun updateWsUrl(url: String) { context.dataStore.edit { it[WS_URL] = url } }
    suspend fun updateApiKey(key: String) { context.dataStore.edit { it[API_KEY] = key } }
    suspend fun updateSourceLang(lang: String) { context.dataStore.edit { it[SOURCE_LANG] = lang } }
    suspend fun updateTargetLang(lang: String) { context.dataStore.edit { it[TARGET_LANG] = lang } }
    suspend fun updateTargetDialect(dialect: String) { context.dataStore.edit { it[TARGET_DIALECT] = dialect } }
    suspend fun updateVolumeRatio(ratio: Float) { context.dataStore.edit { it[VOLUME_RATIO] = ratio } }
    suspend fun updateDubbingMuted(muted: Boolean) { context.dataStore.edit { it[IS_DUBBING_MUTED] = muted } }
    suspend fun updateOriginalVolume(volume: Float) { context.dataStore.edit { it[ORIGINAL_VOLUME] = volume } }
    suspend fun updateOriginalMuted(muted: Boolean) { context.dataStore.edit { it[IS_ORIGINAL_MUTED] = muted } }
    suspend fun updateVoicePersona(voice: String) { context.dataStore.edit { it[VOICE_PERSONA] = voice } }
    suspend fun updateDubVoice(voice: String) { context.dataStore.edit { it[DUB_VOICE] = voice } }
    suspend fun updateDubbingMode(mode: String) { context.dataStore.edit { it[DUBBING_MODE] = mode } }
    suspend fun updateShowDualSubtitles(show: Boolean) { context.dataStore.edit { it[SHOW_DUAL_SUBTITLES] = show } }
    suspend fun updateWholeSentence(enabled: Boolean) { context.dataStore.edit { it[WHOLE_SENTENCE] = enabled } }
    suspend fun updateSpectralMusicFilter(enabled: Boolean) { context.dataStore.edit { it[SPECTRAL_MUSIC_FILTER] = enabled } }
    suspend fun updateGeminiApiKey2(key: String) { context.dataStore.edit { it[GEMINI_API_KEY_2] = key } }
    suspend fun updateGeminiActiveKey(index: Int) { context.dataStore.edit { it[GEMINI_ACTIVE_KEY] = index.coerceIn(0, 1) } }

    /**
     * One-time import from DubLive <= v1.0.53 SharedPreferences
     * ("dublive_prefs") into this DataStore, so an install that kept
     * its data across the structural port keeps its Gemini keys and
     * basic switches. Existing DataStore values always win; keys are
     * never logged. Note the v1.0.53 -> v1.0.54 transition normally
     * requires a reinstall (DubLive had no pinned signing key before
     * v1.0.54), in which case there is nothing to import and the user
     * re-enters the keys once.
     */
    suspend fun importLegacyDubLivePrefsIfNeeded() {
        // v1.0.55 hardening: this runs unguarded from
        // MainActivity.onCreate, so it must never throw. A restored
        // backup could carry values whose types differ from what the
        // typed getters expect (ClassCastException), and a DataStore
        // edit can fail with IOException — either used to be a
        // crash-on-open candidate. Read defensively from the raw map
        // and swallow failures: worst case the user re-enters keys.
        try {
            context.dataStore.edit { prefs ->
                if (prefs[LEGACY_DUBLIVE_IMPORTED] == true) return@edit
                val legacy = context
                    .getSharedPreferences("dublive_prefs", Context.MODE_PRIVATE)
                    .all
                val key1 = (legacy["gemini_key_1"] as? String).orEmpty().trim()
                val key2 = (legacy["gemini_key_2"] as? String).orEmpty().trim()
                if (prefs[API_KEY].isNullOrEmpty() && key1.isNotEmpty()) prefs[API_KEY] = key1
                if (prefs[GEMINI_API_KEY_2].isNullOrEmpty() && key2.isNotEmpty()) {
                    prefs[GEMINI_API_KEY_2] = key2
                }
                val wholeSentence = legacy["whole_sentence"] as? Boolean
                if (prefs[WHOLE_SENTENCE] == null && wholeSentence != null) {
                    prefs[WHOLE_SENTENCE] = wholeSentence
                }
                val spectralGate = legacy["spectral_gate"] as? Boolean
                if (prefs[SPECTRAL_MUSIC_FILTER] == null && spectralGate != null) {
                    prefs[SPECTRAL_MUSIC_FILTER] = spectralGate
                }
                val dubVolumePct = (legacy["dub_volume_pct"] as? Number)?.toInt()
                if (prefs[VOLUME_RATIO] == null && dubVolumePct != null) {
                    prefs[VOLUME_RATIO] = (dubVolumePct / 100f).coerceIn(0f, 1.5f)
                }
                val originalVolumePct = (legacy["original_volume_pct"] as? Number)?.toInt()
                if (prefs[ORIGINAL_VOLUME] == null && originalVolumePct != null) {
                    prefs[ORIGINAL_VOLUME] = (originalVolumePct / 100f).coerceIn(0f, 1f)
                }
                prefs[LEGACY_DUBLIVE_IMPORTED] = true
            }
        } catch (e: Exception) {
            android.util.Log.e("UserPreferencesRepository", "legacy prefs import failed", e)
        }
    }
}
