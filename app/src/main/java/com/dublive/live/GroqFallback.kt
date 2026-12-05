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
 * - v1.0.35 — "Chế độ dịch chuẩn" (accurate mode) is Groq-ONLY:
 *   the user decided 05/12 ("chuyển qua Groq luôn không qua
 *   Gemini dịch") that this mode never calls Gemini translation.
 *   All-3-Groq-failed is a terminal error there, never a bounce
 *   to Gemini. The Groq-first -> Gemini-text order above is kept
 *   ONLY for the Live-fallback path (accurateMode=false).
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
 */
class GroqFallback(
    private var groqKey: String,
    private var geminiKey: String,
    private val sourceLang: String
) {
    interface Listener {
        fun onTranslated(text: String)
        fun onError(message: String)
        /** Non-fatal status update (e.g. retrying with the next model). */
        fun onProgress(message: String) {}
    }

    companion object {
        private const val TAG = "DubLive-Groq"
        private val WHISPER_MODELS = listOf("whisper-large-v3", "whisper-large-v3-turbo")
        private val GROQ_CHAT_MODELS = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.8-27b")
        private val GEMINI_TEXT_MODELS = listOf("gemini-3.5-flash-lite", "gemini-3.5-flash")
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** Refresh keys from Settings (called before each use). */
    fun updateKeys(groqKey: String, geminiKey: String) {
        this.groqKey = groqKey
        this.geminiKey = geminiKey
    }

    /** Transcribe one finished utterance (16 kHz mono PCM) then translate it.
     * v1.0.35 — [accurateMode] ("Chế độ dịch chuẩn"): Groq chat
     * translates, and it is the ONLY translator in this mode (user
     * 05/12: no Gemini translation here). Default false = the old
     * order (Groq first, Gemini text fallback) for the Live-
     * fallback path. */
    fun transcribeAndTranslate(pcm16k: ByteArray, listener: Listener, accurateMode: Boolean = false) {
        if (groqKey.isEmpty()) {
            listener.onError("Chưa có key Groq — nhập key Groq trong Cài đặt rồi Dừng lồng tiếng hẳn và Bắt đầu lại để key mới có tác dụng")
            return
        }
        transcribeWithModel(pcm16k, listener, 0, accurateMode)
    }

    private fun transcribeWithModel(pcm16k: ByteArray, listener: Listener, modelIndex: Int, accurateMode: Boolean = false) {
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
                            transcribeWithModel(pcm16k, listener, modelIndex + 1, accurateMode)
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
                    translate(text, listener, accurateMode)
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

    /** Translate one transcribed sentence.
     * v1.0.35 — [accurateMode] ("Chế độ dịch chuẩn", user chốt
     * 05/12: "chuyển qua Groq luôn không qua Gemini dịch"): Groq
     * chat translates and is the ONLY translator — all 3 Groq
     * models failing is a terminal error, never a bounce to
     * Gemini (the v1.0.33 order, Gemini first with Groq backup,
     * is gone). Default false = the old order, kept for the
     * Live-fallback path: Groq chat first, Gemini text only
     * when Groq is exhausted. */
    private fun translate(sourceText: String, listener: Listener, accurateMode: Boolean = false) {
        translateViaGroq(sourceText, listener, 0, mutableListOf(), accurateMode = accurateMode)
    }

    private fun translateViaGroq(
        sourceText: String,
        listener: Listener,
        modelIndex: Int,
        errors: MutableList<String>,
        accurateMode: Boolean = false
    ) {
        if (modelIndex >= GROQ_CHAT_MODELS.size) {
            // v1.0.35 — accurate mode: Groq is the ONLY translator
            // (user 05/12: no Gemini translation in this mode), so
            // all-3-failed is terminal — report it and stop, never
            // bounce to Gemini. Old order (accurateMode=false):
            // Groq exhausted, fall through to Gemini text.
            if (accurateMode) {
                listener.onError(
                    (errors + "Dịch Groq lỗi cả 3 model (120b, 20b, Qwen) — chế độ dịch chuẩn chỉ dùng Groq, không qua Gemini dịch (Groq hết lượt?)").joinToString("; ")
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
                listener.onProgress("Dịch Groq $model lỗi mạng, thử ${nextGroqOrGemini(modelIndex, accurateMode)}…")
                translateViaGroq(sourceText, listener, modelIndex + 1, errors, accurateMode)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        errors.add("Dịch Groq $model HTTP ${it.code}")
                        listener.onProgress("Dịch Groq $model HTTP ${it.code}, thử ${nextGroqOrGemini(modelIndex, accurateMode)}…")
                        translateViaGroq(sourceText, listener, modelIndex + 1, errors, accurateMode)
                        return
                    }
                    try {
                        val out = JSONObject(it.body?.string().orEmpty())
                            .getJSONArray("choices").getJSONObject(0)
                            .getJSONObject("message").getString("content").trim()
                        if (out.isEmpty() || !SpeechFilter.isMeaningful(out)) {
                            errors.add("Dịch Groq $model trả về rỗng/không có nghĩa")
                            listener.onProgress("Dịch Groq $model trả về rỗng, thử ${nextGroqOrGemini(modelIndex, accurateMode)}…")
                            translateViaGroq(sourceText, listener, modelIndex + 1, errors, accurateMode)
                            return
                        }
                        listener.onTranslated(out)
                    } catch (e: Exception) {
                        errors.add("Dịch Groq $model không đọc được bản dịch: ${e.message}")
                        listener.onProgress("Dịch Groq $model lỗi đọc kết quả, thử ${nextGroqOrGemini(modelIndex, accurateMode)}…")
                        translateViaGroq(sourceText, listener, modelIndex + 1, errors, accurateMode)
                    }
                }
            }
        })
    }

    private fun nextGroqOrGemini(groqIndex: Int, accurateMode: Boolean = false): String =
        if (groqIndex + 1 < GROQ_CHAT_MODELS.size) "Groq ${GROQ_CHAT_MODELS[groqIndex + 1]}"
        else if (accurateMode) "hết model"
        else "Gemini ${GEMINI_TEXT_MODELS[0]}"

    /**
     * Gemini text translation — reached ONLY from the old order
     * (translateViaGroq when all 3 Groq models fail), i.e. the
     * Live-fallback path. v1.0.35: accurate mode ("Chế độ dịch
     * chuẩn") never calls this — Groq is its only translator.
     * [priorErrors] holds the Groq errors collected so far.
     * [withThinking] is really "send the thinkingConfig": true
     * sends thinkingBudget=0 (thinking OFF — the v1.0.30 speed
     * fix); the HTTP-400 retry sends it as false (no
     * thinkingConfig at all).
     */
    private fun translateViaGemini(
        sourceText: String,
        listener: Listener,
        modelIndex: Int,
        priorErrors: MutableList<String>,
        withThinking: Boolean = true
    ) {
        if (geminiKey.isEmpty()) {
            listener.onError(
                (priorErrors + "Thiếu key Gemini để dịch text").joinToString("; ")
            )
            return
        }
        if (modelIndex >= GEMINI_TEXT_MODELS.size) {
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
            // thinking TẮT cho đường dịch chữ này — câu dịch ra
            // nhanh, vẫn nhìn nguyên câu nên chuẩn nghĩa hơn Live.
            if (model == "gemini-3.5-flash" && withThinking) {
                put("generationConfig", JSONObject().apply {
                    put("thinkingConfig", JSONObject().apply {
                        put("thinkingBudget", 0)
                    })
                })
            }
        }
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$geminiKey")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                listener.onProgress("Dịch Gemini $model lỗi mạng, thử ${GEMINI_TEXT_MODELS.getOrNull(modelIndex + 1) ?: "hết model"}…")
                translateViaGemini(sourceText, listener, modelIndex + 1, priorErrors, withThinking)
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
                            translateViaGemini(sourceText, listener, modelIndex, priorErrors, withThinking = false)
                            return
                        }
                        listener.onProgress("Dịch text $model HTTP ${it.code}, thử ${GEMINI_TEXT_MODELS.getOrNull(modelIndex + 1) ?: "hết model"}…")
                        translateViaGemini(sourceText, listener, modelIndex + 1, priorErrors, withThinking)
                        return
                    }
                    try {
                        val out = JSONObject(it.body?.string().orEmpty())
                            .getJSONArray("candidates").getJSONObject(0)
                            .getJSONObject("content").getJSONArray("parts")
                            .getJSONObject(0).getString("text").trim()
                        if (SpeechFilter.isMeaningful(out)) {
                            listener.onTranslated(out)
                        } else {
                            // Groq already failed before Gemini was
                            // reached, so an empty answer is terminal.
                            priorErrors.add("Dịch Gemini $model trả về rỗng/không có nghĩa")
                            listener.onError("Dịch Gemini $model trả về rỗng/không có nghĩa; " + priorErrors.joinToString("; "))
                        }
                    } catch (e: Exception) {
                        priorErrors.add("Không đọc được bản dịch Gemini $model: ${e.message}")
                        listener.onError("Không đọc được bản dịch Gemini $model: ${e.message}; " + priorErrors.joinToString("; "))
                    }
                }
            }
        })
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
