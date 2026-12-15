package com.dublive.live

import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Fallback pipeline used only when Gemini Live fails:
 * Groq Whisper (speech-to-text) -> translation -> TTS voice.
 *
 * v1.0.3 lessons, from real user screenshots:
 * - The Whisper step WORKS with "whisper-large-v3": the user's error came
 *   AFTER it, at the translate step ("Dịch text HTTP 404"), so v3 stays
 *   primary. Turbo ("whisper-large-v3-turbo", Groq's current recommended
 *   transcription model) is only a retry if Whisper answers 400/404 for
 *   the model id.
 * - The translate step used to call Gemini generateContent with
 *   gemini-2.5-flash and died with HTTP 404 — that model id is not found
 *   with this key, the same failure mode as the dead Live 2.0 model.
 *   Translation now goes through GROQ first (the Groq key is present and
 *   Whisper just proved it works): chat completions with
 *   openai/gpt-oss-120b, then openai/gpt-oss-20b, then qwen/qwen3.8-27b
 *   (GPT-OSS models use reasoning_effort low, as in the web-dub script).
 *   Only if all three fail does it fall back to Gemini text models,
 *   in order gemini-3.5-flash-lite -> gemini-3.5-flash, never stopping
 *   at the first 404.
 * - v1.0.25 — llama-3.3-70b-versatile is GONE from the Groq free tier
 *   (removed 16/8/2026; the current key lists only 11 models, no
 *   Llama), and gemini-2.5-flash / 2.0-flash / 1.5-flash are all dead
 *   with HTTP 404 (verified directly 04/12/2026). Both old chains
 *   were removed here; the new chains above are the only ones tried.
 * - Every step reports its failures (step + HTTP code + model tried) via
 *   onError (terminal) or onProgress (retrying with the next model), so a
 *   failure is never silent.
 * - Keys are mutable: the service refreshes them (updateKeys) right
 *   before each call, so a Groq key typed while the service is running
 *   takes effect without a full restart.
 * - v1.0.50 — DeepSeek tier: after Gemini fails (429 = free-tier
 *   per-minute rate limit, NOT the daily quota — the same key worked
 *   minutes earlier), the chain tries DeepSeek `deepseek-chat` on
 *   DeepSeek's OWN API (api.deepseek.com) BEFORE the Groq chat
 *   models. deepseek-chat does NOT exist on Groq (Groq retired
 *   deepseek-r1-distill-llama-70b on 02/10/2025 — it 404s there),
 *   so it needs the user's DeepSeek key (Settings, optional; no key
 *   = skipped silently, straight to Groq). One attempt, no retry
 *   loop; on any failure it falls through to the Groq chain, and
 *   only when DeepSeek AND Groq both fail does the sentence error.
 */
class GroqFallback(
    private var groqKey: String,
    // v1.0.35 — fix #4: the TEXT path now takes BOTH Gemini keys
    // (was one key, firstOrNull() at the call sites — key 2 was
    // never tried). A second key helps when key 1 is invalid
    // (HTTP 400) or a different project; it does NOT add quota
    // when both keys share one project (limits are per project
    // per model). Keys are tried in order, lite -> flash per key,
    // before falling back to Groq chat.
    private var geminiKeys: List<String>,
    private val sourceLang: String,
    // v1.0.50 — DeepSeek key (Settings, optional): the DeepSeek
    // tier is skipped silently when empty.
    private var deepseekKey: String = ""
) {
    interface Listener {
        fun onTranslated(text: String)
        /**
         * v1.0.35 — fix #2: same as [onTranslated] plus WHICH engine
         * produced it ("Gemini" / "Groq"), so diagnostics can record
         * the real source instead of always claiming Gemini. Default
         * delegates to the 1-arg version (old callers keep working).
         */
        fun onTranslated(text: String, engine: String) {
            onTranslated(text)
        }
        /**
         * v1.0.35 — fix #2/#5: Gemini text translation failed on every
         * model (and every key) and the chain is falling back to Groq
         * chat. [note] is a complete human sentence, e.g. "Gemini lỗi
         * (lite 429 key 1, flash 429 key 1), đã dùng Groq". The service
         * keeps it as a STICKY diagnostics note: a Groq success must
         * NOT erase it, or the fallback leaves no trace (the 05/12
         * complaint — the status kept claiming Gemini).
         */
        fun onGeminiFailed(note: String) {}
        fun onError(message: String)
        /** Non-fatal status update (e.g. retrying with the next model). */
        fun onProgress(message: String) {}
    }

    companion object {
        private const val TAG = "DubLive-Groq"
        private val WHISPER_MODELS = listOf("whisper-large-v3", "whisper-large-v3-turbo")
        private val GROQ_CHAT_MODELS = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.8-27b")
        private val GEMINI_TEXT_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.5-flash")
        // v1.0.50 — DeepSeek's own OpenAI-compatible endpoint.
        // deepseek-chat is the non-reasoning chat model (best
        // Simplified-Chinese -> Vietnamese in the project's
        // experience); it is NOT hosted on Groq.
        private const val DEEPSEEK_CHAT_URL = "https://api.deepseek.com/v1/chat/completions"
        private const val DEEPSEEK_MODEL = "deepseek-chat"
        // v1.0.53 — cap a hub voice download: a 12 s Edge TTS WAV
        // is ~600 KB; anything over 4 MB is corrupt, never a real
        // sentence — refuse it instead of OOM-ing the app.
        private const val MAX_HUB_WAV_BYTES = 4 * 1024 * 1024
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** v1.0.52 — dedicated client for the home-PC hub (LAN):
     * connect 10 s / read 60 s (the hub's Edge TTS is the slow
     * step, ~5–10 s per sentence — the read timeout must cover
     * it, the connect timeout must not wait on a dead PC). */
    private val hubHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Refresh keys from Settings (called before each use). */
    fun updateKeys(groqKey: String, geminiKeys: List<String>, deepseekKey: String = "") {
        this.groqKey = groqKey
        this.geminiKeys = geminiKeys
        this.deepseekKey = deepseekKey
    }

    /** Transcribe one finished utterance (16 kHz mono PCM) then translate it.
     * v1.0.33 — [geminiFirst] ("Chế độ dịch chuẩn"): Gemini text
     * translates FIRST (most faithful to the meaning), Groq chat is
     * only the fallback. Default false = the old order (Groq first,
     * Gemini text fallback). */
    fun transcribeAndTranslate(pcm16k: ByteArray, listener: Listener, geminiFirst: Boolean = false) {
        if (groqKey.isEmpty()) {
            listener.onError("Chưa có key Groq — nhập key Groq trong Cài đặt rồi Dừng lồng tiếng hẳn và Bắt đầu lại để key mới có tác dụng")
            return
        }
        transcribeWithModel(pcm16k, listener, 0, geminiFirst)
    }

    private fun transcribeWithModel(pcm16k: ByteArray, listener: Listener, modelIndex: Int, geminiFirst: Boolean = false) {
        val model = WHISPER_MODELS[modelIndex]
        val wav = pcmToWav(pcm16k, 16000)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "utterance.wav",
                wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "json")
            .build()
        val req = Request.Builder()
            .url("https://api.groq.com/openai/v1/audio/transcriptions")
            .header("Authorization", "Bearer $groqKey")
            .post(body)
            .build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "Whisper failed: ${e.message}")
                listener.onError("Whisper lỗi ($model): ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        val code = it.code
                        // Model id rejected (400/404): try the Turbo model once.
                        if ((code == 400 || code == 404) && modelIndex + 1 < WHISPER_MODELS.size) {
                            listener.onProgress("Whisper $model HTTP $code, thử ${WHISPER_MODELS[modelIndex + 1]}…")
                            transcribeWithModel(pcm16k, listener, modelIndex + 1, geminiFirst)
                            return
                        }
                        listener.onError("Whisper HTTP $code (model $model)")
                        return
                    }
                    val text = JSONObject(it.body?.string().orEmpty())
                        .optString("text").trim()
                    if (text.isEmpty()) {
                        listener.onError("Whisper trả về rỗng (model $model) — không nghe rõ lời")
                        return
                    }
                    // v1.0.8 — Whisper often "hears" wordless music as
                    // words ("[Music]", "la la la"). Drop it before the
                    // translate step, or the dub voice reads the music.
                    if (isMusicOnly(text)) {
                        listener.onError("Whisper chỉ nghe thấy nhạc nên bỏ qua (model $model): \"${text.take(60)}\"")
                        return
                    }
                    if (!SpeechFilter.isMeaningful(text)) {
                        listener.onError("Groq nghe được nhưng câu không có nghĩa nên bỏ qua (model $model): \"${text.take(60)}\"")
                        return
                    }
                    translate(text, listener, geminiFirst)
                }
            }
        })
    }

    /**
     * v1.0.8 — true when a Whisper result is music, not speech:
     * it contains a music marker ("[Music]", "[Nhạc]", "[Âm nhạc]"),
     * or the whole text is 1–2 distinct words repeated ("la la la",
     * "na na na") — Whisper's classic music hallucination. A real
     * sentence with several different words never matches.
     */
    private fun isMusicOnly(text: String): Boolean {
        val lower = text.trim().lowercase()
        if (lower.isEmpty()) return true
        if (lower.contains("[music]") || lower.contains("[nhạc]") ||
            lower.contains("[âm nhạc]")
        ) return true
        val words = lower
            .replace(Regex("[\\p{Punct}…。！？.,!?\\s]+"), " ")
            .trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return words.size >= 3 && words.distinct().size <= 2
    }

    /**
     * v1.0.38 — translate TEXT directly ("Chế độ phụ đề"): the text
     * is already available (a subtitle cue), so there is no Whisper
     * step — this is the same translation chain as the text path
     * (Gemini first when [geminiFirst], else Groq first), called
     * straight from the subtitle pipeline. Fails fast with a clear
     * message when neither a Gemini key nor a Groq key is set. */
    fun translateText(sourceText: String, listener: Listener, geminiFirst: Boolean = true) {
        if (sourceText.isBlank()) {
            listener.onError("Câu phụ đề rỗng")
            return
        }
        // v1.0.50 — a DeepSeek key alone is enough (the DeepSeek
        // tier can translate even with no Gemini/Groq key).
        if (geminiKeys.isEmpty() && groqKey.isEmpty() && deepseekKey.isEmpty()) {
            listener.onError("Chưa có key Gemini, Groq hay DeepSeek để dịch phụ đề — nhập 1 key trong Cài đặt rồi Dừng lồng tiếng hẳn và Bắt đầu lại")
            return
        }
        translate(sourceText, listener, geminiFirst)
    }

    /** Translate via Groq chat first, then Gemini text models.
     * v1.0.33 — [geminiFirst] ("Chế độ dịch chuẩn") reverses the
     * order: Gemini text first, Groq chat only when Gemini fails
     * (the faithful-translation order — Gemini sees the whole
     * sentence). */
    private fun translate(sourceText: String, listener: Listener, geminiFirst: Boolean = false) {
        if (geminiFirst) {
            translateViaGemini(sourceText, listener, 0, mutableListOf(), geminiFirst = true)
        } else {
            translateViaGroq(sourceText, listener, 0, mutableListOf())
        }
    }

    private fun translateViaGroq(
        sourceText: String,
        listener: Listener,
        modelIndex: Int,
        errors: MutableList<String>,
        geminiAlreadyTried: Boolean = false
    ) {
        // v1.0.50 — no Groq key: do NOT burn three 401s (one per
        // model) and then report a wall of HTTP 401s. In accurate
        // mode Gemini (and DeepSeek) already failed, so this is
        // terminal — say plainly which key is missing. In the old
        // order Groq was first, so fall through to Gemini instead.
        if (groqKey.isEmpty()) {
            if (geminiAlreadyTried) {
                listener.onError(
                    (errors + "Chưa có key Groq để dịch khi Gemini lỗi" + deepseekHint()).joinToString("; ")
                )
                return
            }
            translateViaGemini(sourceText, listener, 0, errors)
            return
        }
        if (modelIndex >= GROQ_CHAT_MODELS.size) {
            // v1.0.33 — in accurate mode Gemini was already tried
            // first: do NOT call it again (it would retry the same
            // failing models), report the combined errors instead.
            if (geminiAlreadyTried) {
                listener.onError(
                    (errors + "Dịch Groq lỗi cả 3 model (120b, 20b, Qwen)" + deepseekHint()).joinToString("; ")
                )
                return
            }
            translateViaGemini(sourceText, listener, 0, errors)
            return
        }
        val model = GROQ_CHAT_MODELS[modelIndex]
        val prompt = "Dịch đoạn ${langHint()} sau sang tiếng Việt tự nhiên, giọng lồng tiếng " +
            "truyền hình, chỉ trả về bản dịch, không giải thích thêm: $sourceText"
        val json = JSONObject().apply {
            put("model", model)
            put("messages", org.json.JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                }
            ))
            put("temperature", 0.3)
            // v1.0.25 — GPT-OSS is a reasoning model: low effort
            // keeps translation fast (same as the web-dub script).
            if (model.contains("gpt-oss")) put("reasoning_effort", "low")
        }
        val req = Request.Builder()
            .url("https://api.groq.com/openai/v1/chat/completions")
            .header("Authorization", "Bearer $groqKey")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                errors.add("Dịch Groq $model lỗi mạng: ${e.message}")
                listener.onProgress("Dịch Groq $model lỗi mạng, thử ${nextGroqOrGemini(modelIndex, geminiAlreadyTried)}…")
                translateViaGroq(sourceText, listener, modelIndex + 1, errors, geminiAlreadyTried)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        errors.add("Dịch Groq $model HTTP ${it.code}")
                        listener.onProgress("Dịch Groq $model HTTP ${it.code}, thử ${nextGroqOrGemini(modelIndex, geminiAlreadyTried)}…")
                        translateViaGroq(sourceText, listener, modelIndex + 1, errors, geminiAlreadyTried)
                        return
                    }
                    try {
                        val out = JSONObject(it.body?.string().orEmpty())
                            .getJSONArray("choices").getJSONObject(0)
                            .getJSONObject("message").getString("content").trim()
                        if (out.isEmpty() || !SpeechFilter.isMeaningful(out)) {
                            errors.add("Dịch Groq $model trả về rỗng/không có nghĩa")
                            listener.onProgress("Dịch Groq $model trả về rỗng, thử ${nextGroqOrGemini(modelIndex, geminiAlreadyTried)}…")
                            translateViaGroq(sourceText, listener, modelIndex + 1, errors, geminiAlreadyTried)
                            return
                        }
                        // v1.0.35 — fix #2: name the engine so
                        // diagnostics record the real source.
                        listener.onTranslated(out, "Groq")
                    } catch (e: Exception) {
                        errors.add("Dịch Groq $model không đọc được bản dịch: ${e.message}")
                        listener.onProgress("Dịch Groq $model lỗi đọc kết quả, thử ${nextGroqOrGemini(modelIndex, geminiAlreadyTried)}…")
                        translateViaGroq(sourceText, listener, modelIndex + 1, errors, geminiAlreadyTried)
                    }
                }
            }
        })
    }

    private fun nextGroqOrGemini(groqIndex: Int, geminiAlreadyTried: Boolean = false): String =
        if (groqIndex + 1 < GROQ_CHAT_MODELS.size) "Groq ${GROQ_CHAT_MODELS[groqIndex + 1]}"
        else if (geminiAlreadyTried) "hết model"
        else "Gemini ${GEMINI_TEXT_MODELS[0]}"

    /** v1.0.35 — fix #4: what the Gemini chain tries next after this
     * (model, key) fails — next model on the same key, else the next
     * key, else DeepSeek/Groq (accurate mode) / end. Keeps the transient
     * status line honest while rotating keys.
     * v1.0.50 — the next fallback after Gemini is DeepSeek (own API)
     * when its key is set, else the Groq chain. */
    private fun nextGeminiOrGroq(modelIndex: Int, keyIndex: Int, geminiFirst: Boolean): String =
        if (modelIndex + 1 < GEMINI_TEXT_MODELS.size) GEMINI_TEXT_MODELS[modelIndex + 1]
        else if (keyIndex + 1 < geminiKeys.size) "key Gemini ${keyIndex + 2}"
        else if (geminiFirst) if (deepseekKey.isNotEmpty()) "DeepSeek" else "Groq"
        else "hết model"

    /**
     * v1.0.33 — [geminiFirst] ("Chế độ dịch chuẩn"): Gemini is the
     * PRIMARY translator; when both Gemini models fail, the chain
     * falls through to the backup translators (v1.0.50: DeepSeek
     * first, then Groq chat — geminiAlreadyTried=true, so Groq
     * does NOT bounce back to Gemini again). [priorErrors] holds
     * the errors collected so far (Groq errors in the old order,
     * Gemini errors in the new order). [withThinking] is really
     * "send the thinkingConfig": true sends thinkingBudget=0
     * (thinking OFF — the v1.0.30 speed fix); the HTTP-400 retry
     * sends it as false (no thinkingConfig at all).
     */
    /** v1.0.35 — fix #5: short model names for the diagnostics
     * summary ("lite" / "flash" instead of the full ids). */
    private fun shortGeminiModel(model: String): String =
        if (model == "gemini-3.5-flash-lite") "lite" else "flash"

    /** v1.0.35 — fix #2/#5: compact summary of the Gemini failures
     * recorded in [priorErrors] ("Gemini lite HTTP 429 (key 1), …"),
     * for the sticky diagnostics note when a fallback rescues the sentence.
     * The note names the model + HTTP code + key, so one phone
     * screenshot tells rate limit (429) from a bad key (400).
     * v1.0.50 — the rescue comes from the DeepSeek/Groq tier now,
     * so the suffix names both. */
    private fun geminiFailureSummary(priorErrors: List<String>): String {
        val parts = priorErrors.filter { it.startsWith("Gemini ") }
        return if (parts.isEmpty()) "Gemini lỗi cả 2 model, đã dùng DeepSeek/Groq"
        else "Gemini lỗi (" + parts.joinToString(", ") + "), đã dùng DeepSeek/Groq"
    }

    /** v1.0.50 — actionable hint for the terminal error: when the
     * DeepSeek key is missing, the user can add one (Settings) and
     * get the best Chinese translator as the next fallback. Empty
     * when the key exists (DeepSeek was already tried; its error
     * is in the list). */
    private fun deepseekHint(): String =
        if (deepseekKey.isEmpty()) "; chưa có key DeepSeek (nhập trong Cài đặt để dịch khi Gemini 429)" else ""

    private fun translateViaGemini(
        sourceText: String,
        listener: Listener,
        modelIndex: Int,
        priorErrors: MutableList<String>,
        withThinking: Boolean = true,
        geminiFirst: Boolean = false,
        // v1.0.35 — fix #4: which Gemini key is being tried (0-based).
        // Every recursive call MUST pass it through, or the rotation
        // resets to key 1 and the chain loops between keys forever.
        keyIndex: Int = 0
    ) {
        // v1.0.35 — fix #4: the key comes from the list by index
        // (was one fixed geminiKey field — key 2 was never tried).
        val key = geminiKeys.getOrNull(keyIndex).orEmpty()
        if (key.isEmpty()) {
            // v1.0.33 — accurate mode without a Gemini key: the
            // DeepSeek/Groq fallback still translates (no crash, no dead
            // end); the user is told on the status line.
            if (geminiFirst) {
                // v1.0.35 — fix #2: record the missing key as a
                // sticky note, or the fallback rescue leaves no trace.
                // v1.0.50 — DeepSeek first (skipped silently without
                // its key), then the Groq chain.
                listener.onGeminiFailed("Chưa có key Gemini, đã dùng DeepSeek/Groq")
                listener.onProgress("Chế độ dịch chuẩn: chưa có key Gemini, dùng DeepSeek/Groq dịch…")
                translateViaDeepSeek(sourceText, listener, priorErrors)
                return
            }
            listener.onError(
                (priorErrors + "Thiếu key Gemini để dịch text").joinToString("; ")
            )
            return
        }
        if (modelIndex >= GEMINI_TEXT_MODELS.size) {
            // v1.0.35 — fix #4: both models failed on THIS key —
            // try the next key (same lite -> flash order) before
            // giving up on Gemini. Only helps when key 2 is a
            // different project or key 1 is invalid (HTTP 400);
            // a 429 on the same project fails on key 2 as well
            // (limits are per project per model) — one extra call.
            if (keyIndex + 1 < geminiKeys.size) {
                listener.onProgress("Dịch Gemini key ${keyIndex + 1} lỗi cả 2 model, thử key Gemini ${keyIndex + 2}…")
                translateViaGemini(sourceText, listener, 0, priorErrors, withThinking = true, geminiFirst = geminiFirst, keyIndex = keyIndex + 1)
                return
            }
            // v1.0.33 — accurate mode: both Gemini models failed,
            // fall through to the backup translators (v1.0.50:
            // DeepSeek first, then Groq chat).
            if (geminiFirst) {
                // v1.0.35 — fix #2/#5: keep the failure (with HTTP
                // codes) as a STICKY note before the fallback
                // rescues — the success below must not erase it.
                listener.onGeminiFailed(geminiFailureSummary(priorErrors))
                listener.onProgress("Chế độ dịch chuẩn: Gemini lỗi cả 2 model, dùng DeepSeek/Groq dịch…")
                translateViaDeepSeek(sourceText, listener, priorErrors)
                return
            }
            listener.onError(
                (priorErrors + "Dịch Gemini lỗi cả 2 model (3.5-flash-lite, 3.5-flash)").joinToString("; ")
            )
            return
        }
        val model = GEMINI_TEXT_MODELS[modelIndex]
        val prompt = "Dịch đoạn ${langHint()} sau sang tiếng Việt tự nhiên, giọng lồng tiếng " +
            "truyền hình, chỉ trả về bản dịch, không giải thích thêm: $sourceText"
        val json = JSONObject().apply {
            put("contents", org.json.JSONArray().put(
                JSONObject().apply {
                    put("parts", org.json.JSONArray().put(
                        JSONObject().put("text", prompt)
                    ))
                }
            ))
            // v1.0.30 — tắt thinking cho gemini-3.5-flash: đo thật trên key
            // của user (04/12) mặc định thinking mất 4,14–7,06 s/câu
            // (~488 thinking token), thinkingBudget 0 chỉ còn 1,17–1,71 s,
            // dịch vẫn đúng. gemini-3.5-flash-lite KHÔNG chấp nhận
            // thinkingConfig (trả 400 INVALID_ARGUMENT, đã kiểm chứng
            // 04/12) nên chỉ gửi cho 3.5-flash; lite giữ nguyên như cũ.
            // v1.0.33 — "Gemini dịch, tắt thinking" (user chốt 05/12):
            // thinking TẮT cũng là mặc định của chế độ dịch chuẩn — câu
            // dịch ra nhanh, vẫn nhìn nguyên câu nên chuẩn nghĩa hơn Live.
            if (model == "gemini-3.5-flash" && withThinking) {
                put("generationConfig", JSONObject().apply {
                    put("thinkingConfig", JSONObject().apply {
                        put("thinkingBudget", 0)
                    })
                })
            }
        }
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                // v1.0.35 — fix #5: record the failure (with key
                // number) so the sticky summary can name it.
                priorErrors.add("Gemini ${shortGeminiModel(model)} lỗi mạng (key ${keyIndex + 1})")
                listener.onProgress("Dịch Gemini $model lỗi mạng, thử ${nextGeminiOrGroq(modelIndex, keyIndex, geminiFirst)}…")
                translateViaGemini(sourceText, listener, modelIndex + 1, priorErrors, withThinking, geminiFirst, keyIndex = keyIndex)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        // v1.0.30 — an toàn: nếu model từ chối thinkingConfig
                        // (HTTP 400), thử lại đúng model đó một lần không có
                        // thinkingConfig rồi mới chuyển model tiếp theo.
                        // Cấu hình mới không bao giờ được làm chết đường dịch.
                        if (it.code == 400 && withThinking && model == "gemini-3.5-flash") {
                            listener.onProgress("Dịch text $model từ chối thinkingConfig, thử lại không tắt thinking…")
                            translateViaGemini(sourceText, listener, modelIndex, priorErrors, withThinking = false, geminiFirst = geminiFirst, keyIndex = keyIndex)
                            return
                        }
                        // v1.0.35 — fix #5: record the HTTP code (429 =
                        // rate limit, 400 = bad key) with the key number.
                        priorErrors.add("Gemini ${shortGeminiModel(model)} HTTP ${it.code} (key ${keyIndex + 1})")
                        listener.onProgress("Dịch text $model HTTP ${it.code}, thử ${nextGeminiOrGroq(modelIndex, keyIndex, geminiFirst)}…")
                        translateViaGemini(sourceText, listener, modelIndex + 1, priorErrors, withThinking, geminiFirst, keyIndex = keyIndex)
                        return
                    }
                    try {
                        val out = JSONObject(it.body?.string().orEmpty())
                            .getJSONArray("candidates").getJSONObject(0)
                            .getJSONObject("content").getJSONArray("parts")
                            .getJSONObject(0).getString("text").trim()
                        if (SpeechFilter.isMeaningful(out)) {
                            // v1.0.35 — fix #2: name the engine.
                            listener.onTranslated(out, "Gemini")
                        } else {
                            // v1.0.33 — accurate mode: an empty/meaningless
                            // Gemini answer is a failure like any other —
                            // advance to the next model (or Groq), never a
                            // dead end. Old order: Groq already failed, so
                            // this stays terminal.
                            priorErrors.add("Dịch Gemini $model trả về rỗng/không có nghĩa")
                            if (geminiFirst) {
                                listener.onProgress("Dịch Gemini $model trả về rỗng, thử ${nextGeminiOrGroq(modelIndex, keyIndex, geminiFirst)}…")
                                translateViaGemini(sourceText, listener, modelIndex + 1, priorErrors, withThinking, geminiFirst, keyIndex = keyIndex)
                            } else {
                                listener.onError("Dịch Gemini $model trả về rỗng/không có nghĩa; " + priorErrors.joinToString("; "))
                            }
                        }
                    } catch (e: Exception) {
                        // v1.0.33 — same advance-on-failure rule as the
                        // empty-answer branch above.
                        priorErrors.add("Không đọc được bản dịch Gemini $model: ${e.message}")
                        if (geminiFirst) {
                            listener.onProgress("Không đọc được bản dịch Gemini $model, thử ${nextGeminiOrGroq(modelIndex, keyIndex, geminiFirst)}…")
                            translateViaGemini(sourceText, listener, modelIndex + 1, priorErrors, withThinking, geminiFirst, keyIndex = keyIndex)
                        } else {
                            listener.onError("Không đọc được bản dịch Gemini $model: ${e.message}; " + priorErrors.joinToString("; "))
                        }
                    }
                }
            }
        })
    }

    /** v1.0.50 — DeepSeek `deepseek-chat` on DeepSeek's OWN API
     * (api.deepseek.com, OpenAI-compatible chat completions), the
     * first fallback after Gemini fails: the best Simplified
     * Chinese -> Vietnamese translator in the project's experience
     * (the web-dub script used it for the same job), and the one
     * the Gemini-429 diagnosis calls for. It is NOT on Groq
     * (Groq retired deepseek-r1-distill-llama-70b on 02/10/2025 —
     * it 404s there — and there is no `deepseek-chat` id on Groq),
     * so it needs the user's DeepSeek key (Settings, optional).
     * No key -> skipped silently, straight to the Groq chain
     * (no wasted call, no delay). ONE attempt, no retry loop:
     * any failure (network / HTTP / empty / unparsable) records
     * the error, reports progress, and falls through to Groq;
     * only when DeepSeek AND Groq both fail does the sentence
     * error (see translateViaGroq's terminal branch). Timeout is
     * the shared client's (connect 20 s / read 60 s); a slow
     * DeepSeek call still beats a dead sentence, and the segment
     * hold (uttStart + D) absorbs a few seconds of it.
     * The output is stripped of any <think>…</think> reasoning
     * block defensively (deepseek-chat does not emit one, but a
     * reasoner key/model would) so it is never spoken. */
    private fun translateViaDeepSeek(
        sourceText: String,
        listener: Listener,
        errors: MutableList<String>
    ) {
        if (deepseekKey.isEmpty()) {
            translateViaGroq(sourceText, listener, 0, errors, geminiAlreadyTried = true)
            return
        }
        val prompt = "Dịch đoạn ${langHint()} sau sang tiếng Việt tự nhiên, giọng lồng tiếng " +
            "truyền hình, chỉ trả về bản dịch, không giải thích thêm: $sourceText"
        val json = JSONObject().apply {
            put("model", DEEPSEEK_MODEL)
            put("messages", org.json.JSONArray().put(
                JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                }
            ))
            put("temperature", 0.3)
        }
        val req = Request.Builder()
            .url(DEEPSEEK_CHAT_URL)
            .header("Authorization", "Bearer $deepseekKey")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                errors.add("Dịch DeepSeek lỗi mạng: ${e.message}")
                listener.onProgress("Dịch DeepSeek lỗi mạng, thử Groq…")
                translateViaGroq(sourceText, listener, 0, errors, geminiAlreadyTried = true)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        errors.add("Dịch DeepSeek HTTP ${it.code}")
                        listener.onProgress("Dịch DeepSeek HTTP ${it.code}, thử Groq…")
                        translateViaGroq(sourceText, listener, 0, errors, geminiAlreadyTried = true)
                        return
                    }
                    try {
                        var out = JSONObject(it.body?.string().orEmpty())
                            .getJSONArray("choices").getJSONObject(0)
                            .getJSONObject("message").getString("content").trim()
                        out = out.replace(Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL), "").trim()
                        if (out.isEmpty() || !SpeechFilter.isMeaningful(out)) {
                            errors.add("Dịch DeepSeek trả về rỗng/không có nghĩa")
                            listener.onProgress("Dịch DeepSeek trả về rỗng, thử Groq…")
                            translateViaGroq(sourceText, listener, 0, errors, geminiAlreadyTried = true)
                            return
                        }
                        // v1.0.50 — name the engine so diagnostics
                        // record the real source (mirrors Groq).
                        listener.onTranslated(out, "DeepSeek")
                    } catch (e: Exception) {
                        errors.add("Dịch DeepSeek không đọc được bản dịch: ${e.message}")
                        listener.onProgress("Dịch DeepSeek lỗi đọc kết quả, thử Groq…")
                        translateViaGroq(sourceText, listener, 0, errors, geminiAlreadyTried = true)
                    }
                }
            }
        })
    }

    /**
     * v1.0.52 — "Hub PC": send one finished VAD turn (16 kHz mono
     * PCM) to the home PC hub, which runs Whisper (speech-to-text)
     * -> translation -> Edge TTS and returns the Vietnamese text
     * PLUS the spoken voice as a WAV. Endpoint:
     * POST {hubUrl}/api/dublive/transcribe, multipart form-data
     * (field `audio` = WAV audio/wav, field `voice` = "ngochuyen"
     * = the female HoaiMy voice, the hub default). 200 JSON:
     * {success, text_zh, text_vi, audio_url (relative
     * "/api/audio/<sha256>.wav"), audio_sha256, engine ("edge"),
     * asr_engine ("groq-whisper-large-v3-turbo"), no_speech,
     * timings_ms{whisper, translate, tts, total}}.
     * - no_speech=true (or an empty text_vi) -> [onNoSpeech]:
     *   the segment is skipped silently (no error spam — a
     *   music-only turn is normal, not a failure).
     * - audio_url null (tts_failed=true, still HTTP 200) -> the
     *   subtitle still arrives ([onResult] with pcm24k=null) and
     *   the service reads it with the device TTS instead.
     * - Whisper rate limit -> HTTP 429 (+ code
     *   "WHISPER_RATE_LIMIT", free 2.000 req/day): a plain
     *   terminal error naming the limit.
     * - Any HTTP error / network failure / timeout -> [onError]:
     *   the service skips the segment (skipSegment) so the queue
     *   never stalls behind it.
     * The hub WAV is 16-bit mono 24 kHz; [extractWavPcm] strips
     * its header to the raw PCM the VoicePlayer plays. The audio
     * download is a second GET on the same client; a failed
     * download still returns the text (device TTS reads it).
     * No API key is sent anywhere — the keys live on the PC.
     */
    interface HubPcListener {
        /** Vietnamese text + hub voice PCM (24 kHz mono 16-bit),
         * or null when the hub could not synthesize (device TTS
         * reads the text instead). */
        fun onResult(textVi: String, pcm24k: ByteArray?)
        /** The hub heard no speech in this turn: skip silently. */
        fun onNoSpeech()
        fun onError(message: String)
        fun onProgress(message: String) {}
    }

    fun transcribeViaHubPc(pcm16k: ByteArray, hubUrl: String, listener: HubPcListener) {
        val base = hubUrl.trim().trimEnd('/')
        if (base.isEmpty()) {
            listener.onError("Chưa nhập địa chỉ Hub PC trong Cài đặt")
            return
        }
        val wav = pcmToWav(pcm16k, 16000)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("audio", "utterance.wav",
                wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("voice", "ngochuyen")
            .build()
        val req = Request.Builder()
            .url("$base/api/dublive/transcribe")
            .post(body)
            .build()
        hubHttp.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "Hub PC failed: ${e.message}")
                // OkHttp reports the platform cleartext block as
                // "CLEARTEXT communication ... not permitted": the
                // hub IP is not in the network-security allowlist
                // (only 192.168.1.7 is — see
                // res/xml/network_security_config.xml), so say so
                // plainly instead of a generic network error.
                if ((e.message ?: "").contains("CLEARTEXT", ignoreCase = true)) {
                    listener.onError("Hub PC: Android chặn HTTP tới $base — chỉ IP 192.168.1.7 được phép, kiểm tra lại địa chỉ Hub trong Cài đặt")
                } else {
                    listener.onError("Hub PC không nối được ($base): ${e.message} — kiểm tra máy tính có BẬT và cùng WiFi không")
                }
            }

            override fun onResponse(call: Call, response: Response) {
                // v1.0.53 — an unexpected failure while handling the
                // hub answer must never escape this OkHttp callback:
                // a dead dispatcher thread silently stops every
                // later Hub PC turn (the app looks "dead" with no
                // error). Route it to onError instead, so the
                // segment is skipped and the session keeps going.
                try {
                    response.use {
                        if (!it.isSuccessful) {
                            if (it.code == 429) {
                                listener.onError("Hub PC: Whisper hết lượt trong ngày (HTTP 429, miễn phí 2.000 lượt/ngày) — xem tiếp sau, hoặc đổi key Whisper trên PC")
                                return
                            }
                            listener.onError("Hub PC HTTP ${it.code}")
                            return
                        }
                        val json = try {
                            JSONObject(it.body?.string().orEmpty())
                        } catch (e: Exception) {
                            listener.onError("Hub PC trả về không đọc được: ${e.message}")
                            return
                        }
                        if (json.optBoolean("no_speech", false)) {
                            listener.onNoSpeech()
                            return
                        }
                        val textVi = json.optString("text_vi").trim()
                        if (textVi.isEmpty()) {
                            listener.onNoSpeech()
                            return
                        }
                        val audioUrl = json.optString("audio_url").ifEmpty { null }
                        if (audioUrl == null) {
                            // TTS failed on the hub (both engines) but
                            // the sentence still translated (HTTP 200 +
                            // tts_failed): show the subtitle, let the
                            // device TTS read it.
                            if (json.optBoolean("tts_failed", false)) {
                                listener.onProgress("Hub PC: giọng đọc trên PC lỗi (${json.optString("tts_error").take(60)}), đọc bằng giọng máy")
                            }
                            listener.onResult(textVi, null)
                            return
                        }
                        val fullUrl = if (audioUrl.startsWith("http")) audioUrl else base + audioUrl
                        fetchHubAudio(fullUrl, textVi, listener)
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Hub PC response handling failed", t)
                    try { listener.onError("Hub PC: lỗi xử lý kết quả: ${t.message}") } catch (_: Exception) { }
                }
            }
        })
    }

    /** GET the hub's spoken WAV, strip it to raw 24 kHz PCM.
     * Any failure here still returns the text (pcm24k=null) —
     * the subtitle must never die because the voice file did. */
    private fun fetchHubAudio(url: String, textVi: String, listener: HubPcListener) {
        val req = Request.Builder().url(url).get().build()
        hubHttp.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "Hub PC audio download failed: ${e.message}")
                listener.onResult(textVi, null)
            }

            override fun onResponse(call: Call, response: Response) {
                // v1.0.53 — same rule as transcribeViaHubPc: never
                // let a failure escape this OkHttp callback. A bad
                // audio body only costs the hub voice (device TTS
                // reads the text instead). The size cap stops a
                // corrupt/huge body from OOM-ing the app.
                try {
                    response.use {
                        if (!it.isSuccessful) {
                            listener.onResult(textVi, null)
                            return
                        }
                        val bytes = try { it.body?.bytes() } catch (_: Exception) { null }
                        if (bytes != null && bytes.size > MAX_HUB_WAV_BYTES) {
                            Log.w(TAG, "Hub PC audio too large (${bytes.size} B), reading with device TTS")
                            listener.onResult(textVi, null)
                            return
                        }
                        val pcm = bytes?.let { b -> extractWavPcm(b) }
                        if (pcm == null) {
                            Log.w(TAG, "Hub PC audio is not a readable 24 kHz mono WAV, reading with device TTS")
                            listener.onResult(textVi, null)
                            return
                        }
                        listener.onResult(textVi, pcm)
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Hub PC audio handling failed", t)
                    try { listener.onResult(textVi, null) } catch (_: Exception) { }
                }
            }
        })
    }

    /** Strip a WAV header -> raw PCM. Walks the RIFF chunks (the
     * fmt chunk may carry extra bytes) to find "data", and checks
     * the fmt chunk says 16-bit mono 24 kHz — the only format
     * VoicePlayer.playAudio accepts. Null when the bytes are not
     * such a WAV (the caller falls back to device TTS). */
    private fun extractWavPcm(wav: ByteArray): ByteArray? {
        // v1.0.53 — harden the chunk walk: a corrupt chunk size
        // used to be added in Int arithmetic (overflow could jump
        // `off` out of range or loop forever) and a malformed file
        // had no iteration bound. Any problem returns null (the
        // caller falls back to device TTS) — never throw.
        try {
            if (wav.size < 44) return null
            fun tagAt(off: Int) = String(wav, off, 4, Charsets.US_ASCII)
            if (tagAt(0) != "RIFF" || tagAt(8) != "WAVE") return null
            var off = 12
            var chunks = 0
            while (off + 8 <= wav.size && chunks < 64) {
                chunks++
                val id = tagAt(off)
                val size = ByteBuffer.wrap(wav, off + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (size < 0 || off.toLong() + 8L + size.toLong() > wav.size.toLong()) return null
                if (id == "fmt " && size >= 16) {
                    val fmt = ByteBuffer.wrap(wav, off + 8, 16).order(ByteOrder.LITTLE_ENDIAN)
                    fmt.short // audio format (1 = PCM)
                    val channels = fmt.short.toInt()
                    val sampleRate = fmt.int
                    fmt.int // byte rate
                    fmt.short // block align
                    val bits = fmt.short.toInt()
                    if (channels != 1 || sampleRate != 24000 || bits != 16) return null
                }
                if (id == "data") return wav.copyOfRange(off + 8, off + 8 + size)
                off += 8 + size + (size % 2) // chunks are word-aligned
            }
            return null
        } catch (t: Throwable) {
            Log.w(TAG, "extractWavPcm failed", t)
            return null
        }
    }

    private fun langHint(): String = when (sourceLang) {
        "zh-CN" -> "tiếng Trung giản thể"
        "yue" -> "tiếng Quảng Đông"
        "en" -> "tiếng Anh"
        "ko" -> "tiếng Hàn"
        "ja" -> "tiếng Nhật"
        else -> "ngôn ngữ gốc"
    }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(1) // mono
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)
        header.putShort(2) // block align
        header.putShort(16) // bits
        header.put("data".toByteArray())
        header.putInt(pcm.size)
        out.write(header.array())
        out.write(pcm)
        return out.toByteArray()
    }
}
