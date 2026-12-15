package com.dublive.live

import android.content.Context
import android.content.SharedPreferences

/**
 * All user settings live in one SharedPreferences file on the device.
 * API keys are NEVER hard-coded anywhere in this project; they are only
 * typed by the user in Settings and stored locally.
 */
object Prefs {
    private const val FILE = "dublive_prefs"
    const val KEY_GEMINI_1 = "gemini_key_1"
    const val KEY_GEMINI_2 = "gemini_key_2"
    const val KEY_GROQ = "groq_key"
    /** v1.0.50 — DeepSeek key (optional): the DeepSeek `deepseek-chat`
     * fallback tier (own API, api.deepseek.com) after Gemini fails.
     * Same rule as the other keys — typed by the user in Settings,
     * stored locally, never hard-coded. */
    const val KEY_DEEPSEEK = "deepseek_key"
    const val KEY_ELEVENLABS = "elevenlabs_key" // placeholder for a future version
    const val KEY_SOURCE_LANG = "source_lang"
    const val KEY_WHOLE_SENTENCE = "whole_sentence"
    const val KEY_VOICE = "voice"
    const val KEY_MAX_DELAY_SEC = "max_delay_sec"
    /** v1.0.7 — "Trễ hình cơ bản": seed delay when a session starts. */
    const val KEY_BASE_DELAY_SEC = "base_delay_sec"
    const val KEY_ORIGINAL_VOLUME = "original_volume_pct"
    const val KEY_DUB_VOLUME = "dub_volume_pct"
    const val KEY_VAD_THRESHOLD = "vad_threshold"
    /** v1.0.8 — spectral gate toggle (default ON). */
    const val KEY_SPECTRAL_GATE = "spectral_gate"
    /** v1.0.26 — force Groq translation, Gemini only for TTS reading. */
    const val KEY_FORCE_GROQ = "force_groq"
    const val KEY_SHARE_TIP_SHOWN = "share_tip_shown"

    /** Display name to Gemini Live voice name. */
    val VOICES = linkedMapOf(
        "Aoede (nữ, mặc định)" to "Aoede",
        "Puck (nam)" to "Puck",
        "Charon (nam trầm)" to "Charon"
    )

    /** Display name to language hint sent to the model. */
    val SOURCE_LANGS = linkedMapOf(
        "Tự động" to "auto",
        "Trung giản thể" to "zh-CN",
        "Quảng Đông" to "yue",
        "Anh" to "en",
        "Hàn" to "ko",
        "Nhật" to "ja"
    )

    const val DEFAULT_MAX_DELAY_SEC = 20
    // v1.0.56 — ALAD LatencyEma floor is 1500 ms (was 3000).
    const val MIN_DELAY_MS = 1500L

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun geminiKeys(context: Context): List<String> {
        val p = prefs(context)
        return listOf(
            p.getString(KEY_GEMINI_1, "").orEmpty().trim(),
            p.getString(KEY_GEMINI_2, "").orEmpty().trim()
        ).filter { it.isNotEmpty() }
    }

    fun groqKey(context: Context): String =
        prefs(context).getString(KEY_GROQ, "").orEmpty().trim()

    /** v1.0.50 — DeepSeek key (Settings, optional, empty = the
     * DeepSeek tier is skipped and the Groq chain runs as before). */
    fun deepseekKey(context: Context): String =
        prefs(context).getString(KEY_DEEPSEEK, "").orEmpty().trim()

    fun sourceLang(context: Context): String =
        prefs(context).getString(KEY_SOURCE_LANG, "auto").orEmpty().ifEmpty { "auto" }

    fun sourceLangLabel(context: Context): String =
        SOURCE_LANGS.entries.firstOrNull { it.value == sourceLang(context) }?.key ?: "Tự động"

    fun wholeSentence(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WHOLE_SENTENCE, false)

    fun voiceName(context: Context): String =
        prefs(context).getString(KEY_VOICE, "Aoede").orEmpty().ifEmpty { "Aoede" }

    fun maxDelayMs(context: Context): Long {
        val sec = prefs(context).getInt(KEY_MAX_DELAY_SEC, DEFAULT_MAX_DELAY_SEC)
        return (sec.coerceIn(3, 20) * 1000).toLong()
    }

    /**
     * v1.0.7 — "Trễ hình cơ bản" (Settings slider, 3–20 s, default 5 s):
     * the seed delay a session starts with, before the first FIFO sample
     * arrives. The old code hard-coded 5238 ms here and 5000 ms in the
     * WebView; both now read this one value.
     */
    fun baseDelayMs(context: Context): Long {
        val sec = prefs(context).getInt(KEY_BASE_DELAY_SEC, 5)
        return (sec.coerceIn(3, 20) * 1000).toLong()
    }

    fun setBaseDelaySec(context: Context, sec: Int) {
        prefs(context).edit()
            .putInt(KEY_BASE_DELAY_SEC, sec.coerceIn(3, 20)).apply()
    }

    fun originalVolume(context: Context): Float {
        // v1.0.6: default 80% (was 60% in v1.0.5). This is the level the
        // original audio drops to WHILE the dubbed voice is speaking —
        // and only while it is speaking (see the duck ticker in
        // DubbingService). It returns 0..1 (percent / 100), the same
        // scale DelayJs.DubLiveSetVolume expects; callers must NOT
        // send 80.
        return (originalVolumePct(context) / 100f)
    }

    fun originalVolumePct(context: Context): Int {
        val pct = prefs(context).getInt(KEY_ORIGINAL_VOLUME, 80)
        return pct.coerceIn(0, 100)
    }

    /** Dub voice volume as a 0..100% slider value. v1.0.6: this is the
     * SYSTEM call-stream (STREAM_VOICE_CALL) volume, NOT a track gain —
     * VoicePlayer.applyCallVolume maps it onto the stream (default 90%).
     * The AudioTrack/TTS gain itself is always max (1.0f). */
    fun dubVolume(context: Context): Float {
        return (dubVolumePct(context) / 100f)
    }

    fun dubVolumePct(context: Context): Int {
        val pct = prefs(context).getInt(KEY_DUB_VOLUME, 90)
        return pct.coerceIn(0, 100)
    }

    /**
     * v1.0.5 — VAD energy (RMS) threshold. Default 600, same as ALDA.
     * v1.0.4 used a hard-coded 250, far below the real RMS of a loud
     * scene (user screenshot: RMS 1632 with music + dialogue), so the
     * VAD fired on background music/noise all the time and the noise
     * was sent to Live and translated. Higher = less sensitive, less
     * noise; lower = catches quiet speech but also noise. Range 250–1200.
     */
    /** v1.0.5 — VAD energy threshold (default 600, ALDA's value).
     * v1.0.8 — range narrowed to 250–900 (1000–1200 always choked
     * speech: quiet syllables fell below it, see VadDetector);
     * this is the START threshold, the hysteresis END threshold
     * (40%) is derived inside the VAD. */
    fun vadThreshold(context: Context): Int {
        val t = prefs(context).getInt(KEY_VAD_THRESHOLD, 600)
        return t.coerceIn(250, 900)
    }

    /** v1.0.8 — spectral gate on/off (Settings, default ON). */
    fun spectralGateEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SPECTRAL_GATE, true)

    /** v1.0.26 — force Groq (Settings, default OFF): skip Gemini Live
     * entirely, translate with Groq. v1.0.27 — reading is the
     * device voice in every mode, so no Gemini key is needed to
     * read; the key only matters for Gemini Live (toggle off) and
     * for the Gemini-text translation fallback. Without this the
     * user had to type a WRONG Gemini key to force the Groq
     * fallback. */
    fun forceGroqEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FORCE_GROQ, false)

    /** v1.0.33 — "Chế độ dịch chuẩn" (Settings, default OFF): skip
     * Gemini Live entirely and go the roundabout Whisper ->
     * Gemini text translation (thinkingBudget=0, v1.0.30) ->
     * device voice. Gemini translates FIRST — the most faithful
     * to the meaning (Whisper hears the whole sentence, Gemini
     * sees the whole sentence before translating); Groq chat is
     * only the fallback when Gemini text fails. Wins over
     * "Ép dùng Groq" when both are on. Reading stays the device
     * voice (the v1.0.27 decision) — no Gemini TTS. */
    const val KEY_ACCURATE_MODE = "accurate_mode"
    fun accurateModeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ACCURATE_MODE, false)

    /** v1.0.38 — "Chế độ phụ đề" (Settings, default OFF): translate
     * the video's SUBTITLE TEXT (textTracks / YouTube timedtext /
     * Bilibili) instead of listening to audio — faster and more
     * accurate. No Whisper, no Live in subtitle mode. Falls back
     * to the audio path automatically when no subtitle cues arrive. */
    const val KEY_SUBTITLE_MODE = "subtitle_mode"
    fun subtitleModeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SUBTITLE_MODE, false)

    /** v1.0.39 — "Chế độ đọc chữ từ hình (OCR)" (Settings, default
     * OFF): for videos whose subtitles are BURNED into the picture
     * (Hồng Quả — no subtitle track). Reads the subtitle text from
     * the screen with ML Kit OCR (Chinese, bundled model, on-device,
     * no Play services), translates the TEXT (same path as subtitle
     * mode: Gemini lite -> flash -> Groq, no Whisper, no Live) and
     * speaks it + shows it on the subtitle overlay. Needs a
     * screen-capture token (the frame feed comes from
     * MediaProjection, not the WebView canvas — CORS cannot block
     * it). Falls back to the audio path when no text is read for
     * ~10 s. Wins over subtitle mode when both are on. */
    const val KEY_OCR_MODE = "ocr_mode"
    fun ocrModeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OCR_MODE, false)

    /** v1.0.52 — "Hub PC (máy tính dịch)" (Settings, default OFF):
     * the phone only CAPTURES the audio (MediaProjection, like
     * accurate mode — no WebView needed, works with another app
     * open) and sends each finished VAD turn to the home PC,
     * which runs Whisper -> translate -> Edge TTS and returns the
     * Vietnamese subtitle + the spoken voice. No Gemini/Groq key
     * is needed on the phone any more (the keys live on the PC).
     * Wins over OCR / subtitle / accurate / force-Groq (same
     * exclusivity as OCR). */
    const val KEY_HUB_PC_MODE = "hub_pc_mode"
    fun hubPcModeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HUB_PC_MODE, false)

    /** v1.0.52 — Hub PC base URL (Settings, default the PC's LAN
     * address, port 8081 — the hub's DubLive endpoint). Trimmed,
     * trailing "/" removed, "http://" added when the user types a
     * bare host:port. NOTE: Android's network security config
     * cannot express an IP range — only the exact hub IP
     * (192.168.1.7) is allowlisted for cleartext (see
     * res/xml/network_security_config.xml). If the PC gets a
     * different LAN IP, changing this URL alone is NOT enough. */
    const val KEY_HUB_URL = "hub_pc_url"
    const val DEFAULT_HUB_PC_URL = "http://192.168.1.7:8081"
    fun hubPcUrl(context: Context): String {
        val raw = prefs(context).getString(KEY_HUB_URL, DEFAULT_HUB_PC_URL)
            .orEmpty().trim().trimEnd('/')
        if (raw.isEmpty()) return DEFAULT_HUB_PC_URL
        return if (raw.startsWith("http://") || raw.startsWith("https://")) raw
        else "http://$raw"
    }

    /** v1.0.29 — device-voice (TextToSpeech) choice: the Voice
     * name picked in Settings (empty = automatic: the best
     * quality Google Vietnamese voice, network/neural first).
     * Applies at the next session start (the TTS is created
     * per session). Rate/pitch apply at every read, so they
     * take effect mid-session too. Rate 0.5–2.0× (default
     * 1.0×) multiplies the lag catch-up; pitch 0.5–2.0
     * (default 1.0). */
    const val KEY_TTS_VOICE_NAME = "tts_voice_name"
    const val KEY_TTS_RATE = "tts_rate"
    const val KEY_TTS_PITCH = "tts_pitch"

    fun ttsVoiceName(context: Context): String =
        prefs(context).getString(KEY_TTS_VOICE_NAME, "").orEmpty().trim()

    fun ttsRate(context: Context): Float =
        prefs(context).getFloat(KEY_TTS_RATE, 1.0f).coerceIn(0.5f, 2.0f)

    fun ttsPitch(context: Context): Float =
        prefs(context).getFloat(KEY_TTS_PITCH, 1.0f).coerceIn(0.5f, 2.0f)

    /** v1.0.31 — Live stretch cap (see DubDelayTracker): the user
     * may lower the dub-voice catch-up ceiling from the 1.35x
     * default to 1.20x (less distortion while catching up).
     * Stored as a float; only 1.20 or 1.35 are valid — any other
     * stored value falls back to the 1.35 default. Applies at
     * session start (same pattern as the TTS voice picker). */
    const val KEY_STRETCH_CAP = "stretch_cap"
    const val STRETCH_CAP_DEFAULT = 1.35
    fun stretchCap(context: Context): Double {
        val raw = prefs(context).getFloat(KEY_STRETCH_CAP, STRETCH_CAP_DEFAULT.toFloat())
        return if (raw == 1.20f) 1.20 else STRETCH_CAP_DEFAULT
    }

    /** v1.0.31 — dub sentence length vs the original (Gemini Live
     * setup prompt only; forced-Groq + device-voice path are
     * unaffected). Short ~0.75x = the v1.0.24 target ("three
     * quarters"); Medium ~0.85x = the new default (the stutter
     * audit's target — longer lines, fewer pauses between
     * sentences); Long ~1.0x = about the same length as the
     * original. Tradeoff: longer lines may still be spoken when
     * the character's mouth has stopped — watch "lệch hình" on
     * diagnostics and drop back to Short if it rises. */
    const val KEY_DUB_LENGTH = "dub_length"
    const val DUB_LENGTH_DEFAULT = 0.85
    fun dubLengthRatio(context: Context): Double {
        val raw = prefs(context).getFloat(KEY_DUB_LENGTH, DUB_LENGTH_DEFAULT.toFloat())
        return if (raw == 0.75f) 0.75 else if (raw == 1.0f) 1.0 else DUB_LENGTH_DEFAULT
    }

    /** True once the "pick whole screen, not a single app" tip was shown. */
    fun shareTipShown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHARE_TIP_SHOWN, false)

    fun setShareTipShown(context: Context) {
        prefs(context).edit().putBoolean(KEY_SHARE_TIP_SHOWN, true).apply()
    }

    /** v1.0.44 — manual subtitle region ("Chọn vùng phụ đề" on the
     * main screen): the user draws a rectangle around the exact
     * subtitle line while the video plays, and OCR reads ONLY
     * inside it. Stored as screen fractions "left,top,right,bottom"
     * (0..1). The MediaProjection capture is the FULL screen, so
     * screen fractions map straight onto the captured frame —
     * unlike the automatic band, which is measured against the
     * <video> rect. Persistent: it survives app restarts, and
     * only changes when the user re-picks or clears it. */
    const val KEY_OCR_MANUAL_RECT = "ocr_manual_rect"
    /** v1.0.44 — use the hand-picked region instead of the automatic
     * band + adaptive lock. True only when a region was saved AND
     * the user wants it (Settings checkbox). */
    const val KEY_OCR_MANUAL_USE = "ocr_manual_rect_use"
    /** v1.0.45 — was the saved region picked while the app was in
     * fullscreen ("Phóng to")? A region is screen fractions, so it
     * is only exact in the mode it was picked in: in fullscreen
     * the video (and its subtitle) fills the screen, in the small
     * window it sits at the bottom. The flag lets MainActivity
     * warn when the user switches mode with a region picked in
     * the other one (instead of silently reading the wrong place). */
    const val KEY_OCR_MANUAL_FS = "ocr_manual_rect_fs"

    /** The saved manual region (screen fractions), or null when
     * none was saved / the saved value is invalid. */
    fun ocrManualRect(context: Context): FloatArray? {
        val raw = prefs(context).getString(KEY_OCR_MANUAL_RECT, "").orEmpty().trim()
        if (raw.isEmpty()) return null
        return try {
            val parts = raw.split(",").map { it.trim().toFloat() }
            if (parts.size != 4) return null
            val (l, t, r, b) = parts
            if (r - l < 0.02f || b - t < 0.01f) return null
            if (l < 0f || t < 0f || r > 1f || b > 1f || r <= l || b <= t) return null
            floatArrayOf(l, t, r, b)
        } catch (_: Exception) {
            null
        }
    }

    /** True when a manual region exists AND the user wants it used. */
    fun ocrManualRectUse(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OCR_MANUAL_USE, false) && ocrManualRect(context) != null

    /** Save a manual region (screen fractions). Saving also turns
     * manual mode ON — the user just picked the region, so it is
     * what they want used. Pass null to clear the region (and turn
     * manual mode off). */
    fun setOcrManualRect(context: Context, rect: FloatArray?) {
        val e = prefs(context).edit()
        if (rect == null || rect.size != 4) {
            e.remove(KEY_OCR_MANUAL_RECT).putBoolean(KEY_OCR_MANUAL_USE, false)
        } else {
            val r = floatArrayOf(
                rect[0].coerceIn(0f, 1f), rect[1].coerceIn(0f, 1f),
                rect[2].coerceIn(0f, 1f), rect[3].coerceIn(0f, 1f)
            )
            e.putString(KEY_OCR_MANUAL_RECT, r.joinToString(",")).putBoolean(KEY_OCR_MANUAL_USE, true)
        }
        e.apply()
    }

    /** Turn manual-region use on/off (the saved region itself is
     * kept, so the user can switch back without re-picking). */
    fun setOcrManualRectUse(context: Context, use: Boolean) {
        prefs(context).edit().putBoolean(KEY_OCR_MANUAL_USE, use).apply()
    }

    /** v1.0.45 — was the saved region picked in fullscreen? Set by
     * MainActivity on "Xong" (next to setOcrManualRect); false =
     * picked in the small window. Only meaningful when a region
     * is saved. */
    fun ocrManualRectFullscreen(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OCR_MANUAL_FS, false)

    fun setOcrManualRectFullscreen(context: Context, fullscreen: Boolean) {
        prefs(context).edit().putBoolean(KEY_OCR_MANUAL_FS, fullscreen).apply()
    }

    /** Delete the saved region and turn manual mode off. */
    fun clearOcrManualRect(context: Context) {
        prefs(context).edit()
            .remove(KEY_OCR_MANUAL_RECT).putBoolean(KEY_OCR_MANUAL_USE, false)
            .putBoolean(KEY_OCR_MANUAL_FS, false).apply()
    }
}
