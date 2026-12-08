package com.alad.app.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "alad_settings")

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
        // ALADWebSocketManager.sendGeminiSetup). Empty string = no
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
        // FIX58: gender-matched dub voices. When enabled (and a
        // fixed voice is picked — mirroring still wins), the app
        // classifies the original speaker by pitch and reconnects
        // with the matching preset voice: female speaker -> female
        // voice (two pitch clusters -> two different female
        // voices), male speaker -> male voice. All preset Gemini
        // voices run on the phone; nothing here depends on a PC.
        val GENDER_VOICE_ENABLED = booleanPreferencesKey("gender_voice_enabled")
        val FEMALE_VOICE_1 = stringPreferencesKey("female_voice_1")
        val FEMALE_VOICE_2 = stringPreferencesKey("female_voice_2")
        val MALE_VOICE = stringPreferencesKey("male_voice")
        // FIX59: Mimvox voice mode. The dub voice can come from
        // Gemini preset voices on the phone (FIX51/FIX58) or
        // from Mimvox running on the user's PC through the hub
        // bridge (HTTP on the home LAN). Gemini Live still
        // translates in Mimvox mode; only the speaking voice
        // changes. Assignments mirror the FIX58 slots: Nữ 1 /
        // Nữ 2 / Nam by speaker pitch, or one fixed Mimvox
        // voice for everyone. Voice ids come from the hub
        // (GET /api/mimvox/voices) — the defaults below are
        // only the pre-selection for the voices known to exist
        // on the PC on 08/12; the picker always shows the real
        // list from the hub and an assignment whose id is not
        // in that list is shown as-is so the user can re-pick.
        val VOICE_MODE = stringPreferencesKey("voice_mode")
        val HUB_BASE_URL = stringPreferencesKey("hub_base_url")
        val MIMVOX_GENDER_ENABLED = booleanPreferencesKey("mimvox_gender_enabled")
        val MIMVOX_FEMALE_VOICE_1 = stringPreferencesKey("mimvox_female_voice_1")
        val MIMVOX_FEMALE_VOICE_2 = stringPreferencesKey("mimvox_female_voice_2")
        val MIMVOX_MALE_VOICE = stringPreferencesKey("mimvox_male_voice")
        val MIMVOX_FIXED_VOICE = stringPreferencesKey("mimvox_fixed_voice")
        // FIX59: optional auto-fallback to the Gemini voice when
        // the hub/Mimvox hard-fails. Default OFF: the voice
        // never switches on its own unless the user opted in;
        // the one-tap "Giọng Gemini" switch is always there.
        val MIMVOX_AUTO_FALLBACK = booleanPreferencesKey("mimvox_auto_fallback")
        // FIX60: maximum estimated Mimvox voice lag before the
        // oldest waiting sentences are dropped. FIX59 fixed
        // this at 4 minutes; with long news sentences that
        // dropped almost everything while a job synthesized.
        // The user chose a looser cap (default 10 minutes) and
        // can change it in the voice picker / Settings.
        val MIMVOX_MAX_LAG_MINUTES = intPreferencesKey("mimvox_max_lag_minutes")
        val DUBBING_MODE = stringPreferencesKey("dubbing_mode")
        val SHOW_DUAL_SUBTITLES = booleanPreferencesKey("show_dual_subtitles")
        // FIX19: watch the video in another app (YouTube, TikTok...) instead of
        // the in-app browser. The translated voice plays the moment it arrives
        // (no hold for a delayed video that does not exist there).
        val EXTERNAL_APP_MODE = booleanPreferencesKey("external_app_mode")
        // FIX29 (cách B): in external-app mode, remove the original voice
        // (centre-panned dialogue) and keep only the background, then dub
        // over it. The other app is muted entirely (STREAM_MUSIC -> 0) and
        // the filtered background + dub play on the notification stream
        // (FIX49; was the alarm stream).
        val FILTER_ORIGINAL_VOICE = booleanPreferencesKey("filter_original_voice")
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
        // FIX58: gender-matched voice assignments. Genders verified
        // against the Voices API on 05/12/2026 (see FIX51 doc):
        // charon/algenib/alnilam male, aoede/achernar/callirrhoe
        // female. Defaults: Nữ 1 = Aoede (medium), Nữ 2 =
        // Callirrhoe (medium, different timbre), Nam = Charon.
        val FEMALE_DUB_VOICES = listOf(
            "aoede" to "Nữ vừa · dẫn chương trình",
            "achernar" to "Nữ cao · kể chuyện",
            "callirrhoe" to "Nữ vừa · thân thiện"
        )
        val MALE_DUB_VOICES = listOf(
            "charon" to "Nam trầm",
            "algenib" to "Nam trầm · kể chuyện",
            "alnilam" to "Nam trầm · dứt khoát"
        )
        const val DEFAULT_FEMALE_VOICE_1 = "aoede"
        const val DEFAULT_FEMALE_VOICE_2 = "callirrhoe"
        const val DEFAULT_MALE_VOICE = "charon"

        // FIX59: voice mode + hub defaults.
        const val VOICE_MODE_GEMINI = "GEMINI"
        const val VOICE_MODE_MIMVOX = "MIMVOX"
        const val DEFAULT_HUB_BASE_URL = "http://192.168.1.7:8081"
        const val DEFAULT_MIMVOX_FEMALE_VOICE_1 = "nu-tre-sang"
        const val DEFAULT_MIMVOX_FEMALE_VOICE_2 = "nu-trung-nien-am"
        const val DEFAULT_MIMVOX_MALE_VOICE = "nam-tram-am-v2"
        const val DEFAULT_MIMVOX_FIXED_VOICE = "nam-tram-am-v2"
        // FIX60: selectable Mimvox lag caps (minutes).
        val MIMVOX_MAX_LAG_OPTIONS = listOf(4, 8, 10, 12, 20)
        const val DEFAULT_MIMVOX_MAX_LAG_MINUTES = 10
        fun sanitizeMimvoxMaxLagMinutes(value: Int?): Int =
            if (value != null && value in MIMVOX_MAX_LAG_OPTIONS) value
            else DEFAULT_MIMVOX_MAX_LAG_MINUTES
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
    // FIX58: gender-matched voices, on by default (user request
    // 08/12). Assignments are sanitized to the verified preset
    // lists so a stale/foreign value can never reach the API.
    val genderVoiceEnabledFlow: Flow<Boolean> = context.dataStore.data.map { it[GENDER_VOICE_ENABLED] ?: true }.distinctUntilChanged()
    val femaleVoice1Flow: Flow<String> = context.dataStore.data.map {
        it[FEMALE_VOICE_1]?.takeIf { v -> FEMALE_DUB_VOICES.any { p -> p.first == v } } ?: DEFAULT_FEMALE_VOICE_1
    }.distinctUntilChanged()
    val femaleVoice2Flow: Flow<String> = context.dataStore.data.map {
        it[FEMALE_VOICE_2]?.takeIf { v -> FEMALE_DUB_VOICES.any { p -> p.first == v } } ?: DEFAULT_FEMALE_VOICE_2
    }.distinctUntilChanged()
    val maleVoiceFlow: Flow<String> = context.dataStore.data.map {
        it[MALE_VOICE]?.takeIf { v -> MALE_DUB_VOICES.any { p -> p.first == v } } ?: DEFAULT_MALE_VOICE
    }.distinctUntilChanged()
    // FIX59: Mimvox mode state. Unknown stored values fall
    // back to Gemini so a stale preference can never strand
    // the session without a voice.
    val voiceModeFlow: Flow<String> = context.dataStore.data.map {
        if (it[VOICE_MODE] == VOICE_MODE_MIMVOX) VOICE_MODE_MIMVOX else VOICE_MODE_GEMINI
    }.distinctUntilChanged()
    val hubBaseUrlFlow: Flow<String> = context.dataStore.data.map {
        it[HUB_BASE_URL]?.trim()?.ifEmpty { DEFAULT_HUB_BASE_URL } ?: DEFAULT_HUB_BASE_URL
    }.distinctUntilChanged()
    val mimvoxGenderEnabledFlow: Flow<Boolean> = context.dataStore.data.map { it[MIMVOX_GENDER_ENABLED] ?: true }.distinctUntilChanged()
    val mimvoxFemaleVoice1Flow: Flow<String> = context.dataStore.data.map { it[MIMVOX_FEMALE_VOICE_1] ?: DEFAULT_MIMVOX_FEMALE_VOICE_1 }.distinctUntilChanged()
    val mimvoxFemaleVoice2Flow: Flow<String> = context.dataStore.data.map { it[MIMVOX_FEMALE_VOICE_2] ?: DEFAULT_MIMVOX_FEMALE_VOICE_2 }.distinctUntilChanged()
    val mimvoxMaleVoiceFlow: Flow<String> = context.dataStore.data.map { it[MIMVOX_MALE_VOICE] ?: DEFAULT_MIMVOX_MALE_VOICE }.distinctUntilChanged()
    val mimvoxFixedVoiceFlow: Flow<String> = context.dataStore.data.map { it[MIMVOX_FIXED_VOICE] ?: DEFAULT_MIMVOX_FIXED_VOICE }.distinctUntilChanged()
    val mimvoxAutoFallbackFlow: Flow<Boolean> = context.dataStore.data.map { it[MIMVOX_AUTO_FALLBACK] ?: false }.distinctUntilChanged()
    val mimvoxMaxLagMinutesFlow: Flow<Int> = context.dataStore.data.map {
        sanitizeMimvoxMaxLagMinutes(it[MIMVOX_MAX_LAG_MINUTES])
    }.distinctUntilChanged()
    val dubbingModeFlow: Flow<String> = context.dataStore.data.map { it[DUBBING_MODE] ?: MODE_HYBRID }.distinctUntilChanged()
    val showDualSubtitlesFlow: Flow<Boolean> = context.dataStore.data.map { it[SHOW_DUAL_SUBTITLES] ?: true }.distinctUntilChanged()
    val externalAppModeFlow: Flow<Boolean> = context.dataStore.data.map { it[EXTERNAL_APP_MODE] ?: false }.distinctUntilChanged()
    val filterOriginalVoiceFlow: Flow<Boolean> = context.dataStore.data.map { it[FILTER_ORIGINAL_VOICE] ?: false }.distinctUntilChanged()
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
    suspend fun updateGenderVoiceEnabled(enabled: Boolean) { context.dataStore.edit { it[GENDER_VOICE_ENABLED] = enabled } }
    suspend fun updateFemaleVoice1(voice: String) { context.dataStore.edit { it[FEMALE_VOICE_1] = voice } }
    suspend fun updateFemaleVoice2(voice: String) { context.dataStore.edit { it[FEMALE_VOICE_2] = voice } }
    suspend fun updateMaleVoice(voice: String) { context.dataStore.edit { it[MALE_VOICE] = voice } }
    suspend fun updateVoiceMode(mode: String) { context.dataStore.edit { it[VOICE_MODE] = mode } }
    suspend fun updateHubBaseUrl(url: String) { context.dataStore.edit { it[HUB_BASE_URL] = url.trim() } }
    suspend fun updateMimvoxGenderEnabled(enabled: Boolean) { context.dataStore.edit { it[MIMVOX_GENDER_ENABLED] = enabled } }
    suspend fun updateMimvoxFemaleVoice1(voice: String) { context.dataStore.edit { it[MIMVOX_FEMALE_VOICE_1] = voice } }
    suspend fun updateMimvoxFemaleVoice2(voice: String) { context.dataStore.edit { it[MIMVOX_FEMALE_VOICE_2] = voice } }
    suspend fun updateMimvoxMaleVoice(voice: String) { context.dataStore.edit { it[MIMVOX_MALE_VOICE] = voice } }
    suspend fun updateMimvoxFixedVoice(voice: String) { context.dataStore.edit { it[MIMVOX_FIXED_VOICE] = voice } }
    suspend fun updateMimvoxAutoFallback(enabled: Boolean) { context.dataStore.edit { it[MIMVOX_AUTO_FALLBACK] = enabled } }
    suspend fun updateMimvoxMaxLagMinutes(minutes: Int) {
        context.dataStore.edit {
            it[MIMVOX_MAX_LAG_MINUTES] = sanitizeMimvoxMaxLagMinutes(minutes)
        }
    }
    suspend fun updateDubbingMode(mode: String) { context.dataStore.edit { it[DUBBING_MODE] = mode } }
    suspend fun updateShowDualSubtitles(show: Boolean) { context.dataStore.edit { it[SHOW_DUAL_SUBTITLES] = show } }
    suspend fun updateExternalAppMode(enabled: Boolean) { context.dataStore.edit { it[EXTERNAL_APP_MODE] = enabled } }
    suspend fun updateFilterOriginalVoice(enabled: Boolean) { context.dataStore.edit { it[FILTER_ORIGINAL_VOICE] = enabled } }
    suspend fun updateWholeSentence(enabled: Boolean) { context.dataStore.edit { it[WHOLE_SENTENCE] = enabled } }
    suspend fun updateSpectralMusicFilter(enabled: Boolean) { context.dataStore.edit { it[SPECTRAL_MUSIC_FILTER] = enabled } }
    suspend fun updateGeminiApiKey2(key: String) { context.dataStore.edit { it[GEMINI_API_KEY_2] = key } }
    suspend fun updateGeminiActiveKey(index: Int) { context.dataStore.edit { it[GEMINI_ACTIVE_KEY] = index.coerceIn(0, 1) } }
}
