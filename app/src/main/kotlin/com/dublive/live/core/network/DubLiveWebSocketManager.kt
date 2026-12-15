package com.dublive.live.core.network

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.dublive.live.core.audio.PendingAudioQueue
import com.dublive.live.core.audio.QueuedAudioBlock
import com.dublive.live.core.audio.SpeechSendGate
import com.dublive.live.core.util.LagLog
import com.dublive.live.core.util.LagTracker
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

class DubLiveWebSocketManager(private val client: OkHttpClient) {
    private var webSocket: WebSocket? = null
    var onBinaryMessageReceived: ((ByteArray) -> Unit)? = null
    var onTextMessageReceived: ((String) -> Unit)? = null
    var onSourceTextReceived: ((String) -> Unit)? = null
    var onTurnComplete: (() -> Unit)? = null
    var onStatusChanged: ((String) -> Unit)? = null
    // FIX27: fired when Gemini reports a key/quota error (429, quota
    // exhausted, invalid key) — the service switches to the other Gemini
    // key and reconnects instead of stopping the dub.
    var onKeyError: ((String) -> Unit)? = null
    // FIX28: fired when the Live socket closes or fails for any reason
    // OTHER than a key error (server closed the session, network drop...).
    // The service reconnects on its own — alternating keys — so the user
    // never has to stop/start the dub by hand. Deliberate disconnect()
    // calls never reach this: disconnect() nulls the socket first, so the
    // stale socket's callbacks return early on the identity guard below.
    // FIX53: carries the close code + reason so the service can tell
    // an idle-session close (1008 "Session closed due to client
    // inactivity") from a real drop — the idle close must NOT rotate
    // the Gemini key, it just reconnects on the same key.
    var onDisconnected: ((code: Int, reason: String) -> Unit)? = null

    companion object {
        private const val TAG = "DubLiveWebSocketManager"
        private const val GEMINI_WS_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        // FIX27: quota / rate-limit / invalid-key signals in a Gemini error
        // message (same set as the web dubbing script v1.6).
        private val KEY_ERROR_REGEX =
            Regex("quota|rate.?limit|resource_exhausted|exhausted|api key not valid|api_key_invalid|permission denied",
                RegexOption.IGNORE_CASE)

        fun isKeyError(message: String?, code: Int = 0): Boolean {
            if (code == 429) return true
            return message != null && KEY_ERROR_REGEX.containsMatchIn(message)
        }
    }

    private var isSetupComplete = false
    private var currentVoicePersona = "Puck"
    // FIX51: fixed dub voice (preset voice id, "" = mirror the
    // speaker). Sent as speech_config in the setup payload; the
    // model voice only changes when a new session is set up.
    private var currentFixedDubVoice = ""
    private var currentDubbingMode = "HYBRID"
    private var currentTargetDialect = ""
    private var currentWholeSentence = false // FIX35: chờ hết câu rồi dịch cả câu
    // FIX44: lọc nhạc nền bằng phổ tần số (port từ DubLive v1.0.8).
    private var currentSpectralMusicFilter = true
    // FIX30: VAD send gate — music, sound effects and room noise never
    // reach Gemini, so the model cannot invent translations for them.
    private val sendGate = SpeechSendGate()

    init {
        // FIX62: phrase-segment onsets feed the lag tracker (see
        // SpeechSendGate / LagTracker). The manager is recreated
        // per dubbing session, so the wiring never outlives it.
        sendGate.onSpeechSegment = { id, onsetMs, offsetMs, closed ->
            LagTracker.onSpeechSegment(id, onsetMs, offsetMs, closed)
        }
    }

    /** FIX32: start of the most recent utterance the gate has seen, or -1. */
    fun lastUtteranceStartMs(): Long = sendGate.lastUtteranceStartMs()

    /** FIX38: start of the most recent sentence (for whole-sentence mode). */
    fun lastSentenceStartMs(): Long = sendGate.lastSentenceStartMs()

    /** FIX34: time of the most recent speech frame the gate has seen, or -1. */
    fun lastSpeechAtMs(): Long = sendGate.lastSpeechAtMs()

    fun connect(
        apiKey: String,
        sourceLang: String,
        targetLang: String,
        voicePersona: String = "Puck",
        fixedDubVoice: String = "",
        dubbingMode: String = "HYBRID",
        targetDialect: String = "",
        wholeSentence: Boolean = false,
        spectralMusicFilter: Boolean = true
    ) {
        currentVoicePersona = voicePersona
        currentFixedDubVoice = fixedDubVoice
        currentDubbingMode = dubbingMode
        currentTargetDialect = targetDialect
        currentWholeSentence = wholeSentence
        currentSpectralMusicFilter = spectralMusicFilter
        val finalUrl = "$GEMINI_WS_URL?key=$apiKey"
        val request = Request.Builder().url(finalUrl).build()
        isSetupComplete = false
        sendGate.reset() // FIX30: fresh VAD state for every session
        // FIX44: spectral music filter for this session (session-start
        // setting, like wholeSentence).
        sendGate.setSpectralGateEnabled(spectralMusicFilter)

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== this@DubLiveWebSocketManager.webSocket) return
                Log.d(TAG, "Connected to Gemini Live API")
                onStatusChanged?.invoke("Connected")
                sendGeminiSetup(targetLang, currentVoicePersona, currentFixedDubVoice, currentDubbingMode, currentTargetDialect, currentWholeSentence)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== this@DubLiveWebSocketManager.webSocket) return
                Log.d(TAG, "Raw message: $text")
                try {
                    val json = JSONObject(text)

                    if (json.has("serverContent") || json.has("server_content")) {
                        val serverContent = json.optJSONObject("serverContent") ?: json.optJSONObject("server_content")
                        if (serverContent != null) {
                            // 1. Output transcription: translated text for live subtitles
                            val outputTranscription = serverContent.optJSONObject("outputTranscription")
                                ?: serverContent.optJSONObject("output_transcription")
                            if (outputTranscription != null) {
                                val translatedText = outputTranscription.optString("text", "")
                                if (translatedText.isNotEmpty()) {
                                    Log.d(TAG, "Live subtitle output: $translatedText")
                                    onTextMessageReceived?.invoke(translatedText)
                                }
                            }

                            // 2. Input transcription: source speech transcript
                            val inputTranscription = serverContent.optJSONObject("inputTranscription")
                                ?: serverContent.optJSONObject("input_transcription")
                            if (inputTranscription != null) {
                                val sourceText = inputTranscription.optString("text", "")
                                if (sourceText.isNotEmpty()) {
                                    Log.d(TAG, "Source speech input: $sourceText")
                                    onSourceTextReceived?.invoke(sourceText)
                                }
                            }

                            // 3. Model turn parts: audio PCM chunks & optional text parts
                            val modelTurn = serverContent.optJSONObject("modelTurn") ?: serverContent.optJSONObject("model_turn")
                            val parts = modelTurn?.optJSONArray("parts")
                            if (parts != null) {
                                for (i in 0 until parts.length()) {
                                    val part = parts.getJSONObject(i)

                                    if (part.has("text")) {
                                        val textDelta = part.optString("text", "")
                                        if (textDelta.isNotEmpty()) {
                                            Log.d(TAG, "Part text: $textDelta")
                                            onTextMessageReceived?.invoke(textDelta)
                                        }
                                    }

                                    val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                                    if (inlineData != null) {
                                        val base64Data = inlineData.getString("data")
                                        val audioBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                        onBinaryMessageReceived?.invoke(audioBytes)
                                    }
                                }
                            }

                            // 4. Check for turn completion
                            val turnComplete = serverContent.optBoolean("turnComplete", false)
                                || serverContent.optBoolean("turn_complete", false)
                            if (turnComplete) {
                                Log.d(TAG, "Turn complete from Gemini Live API")
                                onTurnComplete?.invoke()
                            }
                        }
                    } else if (json.has("setupComplete") || json.has("setup_complete")) {
                        isSetupComplete = true
                        LagLog.event("SETUP_COMPLETE", "voice=${currentFixedDubVoice.ifEmpty { "mirror" }} persona=$currentVoicePersona")
                        Log.d(TAG, "Gemini Setup Complete - Ready for audio streaming")
                        onStatusChanged?.invoke("Gemini Ready")
                        // FIX36: no flush here — the backlog drains through
                        // sendAudioData (oldest first, 2 blocks per input
                        // tick). A full flush would flood the socket queue
                        // past the 64 KB congestion drop and lose audio.
                    } else if (json.has("error")) {
                        val errObj = json.getJSONObject("error")
                        val errMessage = errObj.optString("message", "Unknown error")
                        val errCode = errObj.optInt("code", 0)
                        Log.e(TAG, "API Error: $errMessage")
                        // FIX27: key/quota errors go to the failover handler
                        // (switch key + reconnect); other errors keep the old
                        // status-only path.
                        if (isKeyError(errMessage, errCode)) {
                            onKeyError?.invoke(errMessage)
                        } else {
                            onStatusChanged?.invoke("Error: $errMessage")
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing message", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== this@DubLiveWebSocketManager.webSocket) return
                val text = bytes.utf8()
                onMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== this@DubLiveWebSocketManager.webSocket) return
                isSetupComplete = false
                Log.d(TAG, "Closing: $code $reason")
                onStatusChanged?.invoke("Disconnected: $reason")
                onDisconnected?.invoke(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== this@DubLiveWebSocketManager.webSocket) return
                isSetupComplete = false
                Log.e(TAG, "WebSocket error", t)
                // FIX27: a 429 on the HTTP upgrade fails the socket before
                // any error message arrives — treat it as a key error so the
                // service can fail over to the other key.
                if (response?.code == 429 || isKeyError(t.message)) {
                    onKeyError?.invoke(t.message ?: "HTTP 429")
                } else {
                    onStatusChanged?.invoke("Error: ${t.message}")
                    onDisconnected?.invoke(-1, t.message ?: "unknown")
                }
            }
        })
    }

    private fun sendGeminiSetup(targetLang: String, voicePersona: String, fixedDubVoice: String, dubbingMode: String, targetDialect: String, wholeSentence: Boolean) {
        val targetLangCode = targetLang.split("-")[0]
        val targetLangName = languageDisplayName(targetLangCode)

        val dialectInstruction = com.dublive.live.presentation.main.supportedDialects[targetLangCode]
            ?.find { it.code.equals(targetDialect, ignoreCase = true) }
            ?.promptInstruction ?: if (targetDialect.isNotEmpty()) "Speak and translate in $targetDialect dialect" else ""

        // FIX17: gemini-3.5-live-translate-preview is a speech-to-speech model.
        // Its only output modality is AUDIO (24 kHz PCM); the old setup asked for
        // TEXT, which this model does not produce, so the session returned no
        // translation at all.
        //
        // FIX51: a fixed dub voice IS now sent, as speech_config — but
        // only when the user picked one. speech_config is a sibling of
        // translationConfig inside generationConfig (raw WebSocket,
        // camelCase keys: speechConfig.voiceConfig.prebuiltVoiceConfig.
        // voiceName), NOT nested inside translationConfig. The voice
        // name is sent verbatim as listed by
        // GET /v1beta/voices?type=prebuilt (verified 05/12/2026).
        // When fixedDubVoice is empty, no speech_config is sent at
        // all and the model mirrors each speaker's own voice (the
        // FIX44-FIX50 behaviour). The local voice persona is applied
        // by AudioPlayerManager's DSP only in that mirroring case —
        // when a preset voice is on, the DSP is skipped there, so
        // the chosen voice is not reshaped on top.
        //
        // System instructions in translation mode may only guide translation and
        // must match targetLanguageCode (Google docs, Nov 2026). Formatting
        // requests such as [[TVB:...]] speaker markers are unsupported and are
        // ignored — or degrade the output — so they are no longer requested.
        // The instruction below is built from the actual target language, so it
        // can never conflict with translationConfig again.
        val styleInstruction = if (targetLangCode == "vi") {
            "Deliver it like a classic Vietnamese TVB drama dub: warm, expressive and clear, " +
            "with steady natural drama — never flat, never rushed, never shouting — and with " +
            "natural Vietnamese address terms (anh/em/chi/co/chu...) matching the characters' " +
            "relationship, never stiff textbook Vietnamese. Keep the speaker's own tone and " +
            "emotion. Do not imitate any real dubbing actor's voice; this is a delivery " +
            "style, not a copy of a person. Every translated line must take about the same " +
            "time to say as the original line it replaces, so the Vietnamese voice finishes " +
            "when the character's mouth stops moving. "
        } else {
            ""
        }

        val setupPayload = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", "models/gemini-4-live-translate")
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))

                    put("translationConfig", JSONObject().apply {
                        put("targetLanguageCode", targetLangCode)
                        put("echoTargetLanguage", true)
                    })

                    // FIX51: fixed dub voice (see the comment above).
                    // One preset voice for the whole session: every
                    // character in the film shares it — that is the
                    // trade-off of a fixed voice, stated in Settings.
                    if (fixedDubVoice.isNotEmpty()) {
                        put("speechConfig", JSONObject().apply {
                            put("voiceConfig", JSONObject().apply {
                                put("prebuiltVoiceConfig", JSONObject().apply {
                                    put("voiceName", fixedDubVoice)
                                })
                            })
                        })
                    }
                })

                // Always request incremental simultaneous interpretation, including default settings.
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        val dialect = if (dialectInstruction.isNotEmpty()) "$dialectInstruction. " else ""
                        put("text", "You are a real-time simultaneous interpreter. $dialect" +
                            "Translate speech into concise, natural spoken $targetLangName. " +
                            // FIX21: translate only meaningful speech. Pain cries,
                            // groans and other non-verbal sounds must stay silent
                            // instead of being vocalized by the dub voice.
                            "Translate only meaningful speech. Completely ignore non-verbal sounds — " +
                            "cries of pain, groans, moans, gasps, sighs, laughter, coughing, sneezing, " +
                            "hiccups, and filler sounds such as uh, um, hmm, ah and oh — and stay " +
                            "silent for them: do not speak, do not turn them into words. A lone cry " +
                            "or groan is not a sentence and needs no translation. " +
                            // FIX30: never invent words for music, noise or
                            // unclear audio — stay silent instead.
                            "If you hear only music, background noise, sound effects, mumbling, or " +
                            "sounds you cannot clearly understand as words, stay completely silent — " +
                            "never invent words for sounds you cannot understand. Do not guess. " +
                            styleInstruction +
                            // FIX35: ô chọn "Dịch nguyên câu hoàn chỉnh" —
                            // bật thì dặn model chờ nhân vật nói hết câu rồi
                            // dịch cả câu một lượt, tắt thì dịch ngay từng
                            // cụm ngắn như cũ.
                            (if (wholeSentence)
                                "Begin output only after the speaker finishes the sentence, then " +
                                "translate the WHOLE sentence at once — never translate a " +
                                "half-finished sentence or a lone fragment. A complete sentence " +
                                "carries the full meaning; a fragment loses it. "
                            else
                                // FIX66: clause-level, continuous delivery.
                                // Phone logs 09/12 (wholeSentence=false):
                                // output transcription arrived as ~1 s
                                // fragments (median 14-17 chars, only
                                // ~16-20% ending in sentence punctuation)
                                // and the voice paused between fragments
                                // ("khung, khong suon cau") even though
                                // playback pending stayed ~0 and FIX65's
                                // jitter buffer did not help — the pauses
                                // are in the model's own delivery, driven
                                // by the old "short phrases" instruction.
                                // Ask for complete clauses spoken in one
                                // continuous breath instead; wholeSentence
                                // mode above is unchanged.
                                "Begin output as soon as each complete clause is understood; " +
                                "do not wait for the full sentence or paragraph, but never " +
                                "split a clause into fragments. Speak each clause in one " +
                                "continuous, flowing breath with natural intonation, and " +
                                "carry straight into the next clause without pausing " +
                                "between fragments, ") +
                            "preserve meaning and speaker intent, avoid explanations and repetition, " +
                            "and maintain source order with minimal pauses.")
                    }))
                })

                // Direct children of BidiGenerateContentSetup according to Google Gemini Live API specification
                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
                put("sessionResumption", JSONObject().apply {
                    put("handle", JSONObject.NULL)
                })
            })
        }
        Log.d(TAG, "Setup message payload: $setupPayload")
        Log.d(TAG, "Translation target=$targetLangCode voicePersona=$voicePersona fixedDubVoice=${fixedDubVoice.ifEmpty { "(mirror speaker)" }} (persona is local DSP only, not sent to Gemini; the fixed voice, when set, is sent as speech_config)")
        webSocket?.send(setupPayload.toString())
    }

    /** Display names look like "🇻🇳 Vietnamese": strip the flag emoji for the prompt. */
    private fun languageDisplayName(code: String): String {
        val display = com.dublive.live.presentation.main.supportedLanguages
            .find { it.first.equals(code, ignoreCase = true) }?.second
        return display?.substringAfter(" ")?.takeIf { it.isNotBlank() } ?: code
    }

    // FIX36: ordered send queue for source audio (6 s). Before, only 2
    // packets (20 ms) were kept while a new session set up, so every key
    // rotation discarded 1-3 s of speech. The queue drains oldest-first
    // through sendAudioData, 2 blocks per input tick.
    private val pendingAudio = PendingAudioQueue()

    // FIX56: continuous-stream mode for the MIC fallback path (see
    // SpeechSendGate): gate-held/dropped time is sent as digital
    // silence so the model's audio clock matches wall clock instead
    // of receiving a time-compressed, hole-y stream that wedges its
    // transcription (FIX55: lag grew to minutes, then stalled).
    // The service flips this from the capture-source callback; the
    // system-capture path keeps the old drop behaviour.
    fun setContinuousStream(enabled: Boolean) {
        if (sendGate.continuousStream != enabled) {
            sendGate.setContinuousStream(enabled)
            // FIX57: enabling the MIC path also drops the VAD
            // threshold to the MIC default (300) if it was higher —
            // log the resulting threshold so a test can follow it
            // across reconnects (it must NOT bounce back to 600).
            Log.i(TAG, "FIX56: continuous stream ${if (enabled) "ON (MIC fallback: gate-held time sent as silence)" else "OFF (system capture: gate drops as before)"} VADthr=${(sendGate.effectiveSpeechRms * 32768f).toInt()}/32768")
        }
    }

    // FIX56: send-path measurement — audio-seconds fed vs actually
    // handed to the socket, split real/silence, plus the two places
    // queued audio can still be lost (queue-full oldest-drop and
    // socket congestion). Counters live for the manager's lifetime
    // (one dubbing session; reconnects do not reset them) and the
    // service logs streamStats() every watchdog tick, so a test can
    // prove whether time is lost app-side and where. 16 kHz 16-bit
    // mono = 32 000 bytes per audio-second.
    private val fedBytes = AtomicLong(0L)
    private val sentRealBytes = AtomicLong(0L)
    private val sentSilenceBytes = AtomicLong(0L)
    private val congestedEvents = AtomicLong(0L)

    fun streamStats(): String {
        fun sec(bytes: Long) = "%.1f".format(bytes / 32000.0)
        val socketQueueKb = (webSocket?.queueSize() ?: 0L) / 1024L
        return "fed=${sec(fedBytes.get())}s " +
            "sent=${sec(sentRealBytes.get() + sentSilenceBytes.get())}s " +
            "(real=${sec(sentRealBytes.get())}s silence=${sec(sentSilenceBytes.get())}s) " +
            "queue=${pendingAudio.size()}blk droppedOldest=${pendingAudio.droppedOldest} " +
            "congested=${congestedEvents.get()} socketQ=${socketQueueKb}KB " +
            "continuous=${sendGate.continuousStream} " +
            // FIX57: periodic VAD threshold, so a test can prove it
            // survives reconnects instead of bouncing back to 600.
            "vadThr=${(sendGate.effectiveSpeechRms * 32768f).toInt()}"
    }

    /** FIX62: cumulative real speech seconds handed to the socket
     * (heartbeat speech-vs-voice drift check). */
    fun sentRealSec(): Double = sentRealBytes.get() / 32000.0

    /** FIX62: capture heartbeat fields for the lag log, read every
     * ~5 s by the service. Distinguishes a quiet scene (peak low,
     * fed still growing) from dead capture (peak 0, fed frozen)
     * and from a deaf gate (peak high, sent real frozen). */
    fun captureHeartbeat(): String {
        fun sec(bytes: Long) = "%.1f".format(bytes / 32000.0)
        val lastSpeech = sendGate.lastSpeechAtMs()
        val speechAgo = if (lastSpeech < 0L) -1L
            else SystemClock.elapsedRealtime() - lastSpeech
        return "fed_s=${sec(fedBytes.get())} " +
            "sent_real_s=${sec(sentRealBytes.get())} " +
            "sent_silence_s=${sec(sentSilenceBytes.get())} " +
            "queue_blk=${pendingAudio.size()} " +
            "dropped_oldest=${pendingAudio.droppedOldest} " +
            "congested=${congestedEvents.get()} " +
            "rms=${(sendGate.lastBlockRms * 32768f).toInt()} " +
            "peak_rms=${(sendGate.consumePeakRms() * 32768f).toInt()} " +
            "vad_thr=${(sendGate.effectiveSpeechRms * 32768f).toInt()} " +
            "sending=${if (sendGate.isSending()) 1 else 0} " +
            "segment_open=${if (sendGate.segmentOpen()) 1 else 0} " +
            "speech_ago_ms=$speechAgo " +
            "continuous=${if (sendGate.continuousStream) 1 else 0}"
    }

    /** True when every sample is zero (digital silence). */
    private fun isSilenceBlock(block: ByteArray): Boolean {
        for (b in block) if (b.toInt() != 0) return false
        return true
    }

    // FIX54: last VAD threshold logged (the gate itself stays pure
    // Kotlin, so the relaxation log lives here).
    private var lastLoggedVadThreshold: Float = -1f

    /** FIX54: mic input level + VAD gate state, for the service's
     * "deaf session" watchdog log. */
    fun micDiagnostics(): String {
        val lastSpeech = sendGate.lastSpeechAtMs()
        val ago = if (lastSpeech < 0) "never"
            else "${(SystemClock.elapsedRealtime() - lastSpeech) / 1000}s ago"
        return "mic lastRMS=${"%.4f".format(sendGate.lastBlockRms)} " +
            "VADthr=${"%.4f".format(sendGate.effectiveSpeechRms)} " +
            "sending=${sendGate.isSending()} lastSpeech=$ago"
    }

    @Synchronized
    fun sendAudioData(pcmData: ByteArray) {
        fedBytes.addAndGet(pcmData.size.toLong())
        // FIX30: VAD send gate — hold each block until real speech
        // (150 ms above the speech threshold) has been observed; music,
        // sound effects and noise are dropped here and never reach Gemini.
        // The gate flushes the pre-roll with the sentence's first frames,
        // so the start of a sentence is never cut.
        // FIX56: in continuous mode (MIC fallback) held/dropped time
        // comes back as silence blocks instead of vanishing, so the
        // stream keeps real-time pace (see SpeechSendGate).
        val toSend = sendGate.feed(pcmData, SystemClock.elapsedRealtime())
        // FIX54/FIX57: log every VAD threshold change (MIC default,
        // starvation relaxation). It must never bounce back up on
        // reconnect — that was the FIX56 stall root cause.
        val thr = sendGate.effectiveSpeechRms
        if (thr != lastLoggedVadThreshold) {
            lastLoggedVadThreshold = thr
            Log.i(TAG, "FIX57: VAD threshold now ${(thr * 32768f).toInt()}/32768")
        }
        for (block in toSend) {
            pendingAudio.add(
                QueuedAudioBlock(
                    base64 = Base64.encodeToString(block, Base64.NO_WRAP),
                    bytes = block.size,
                    silence = isSilenceBlock(block)
                )
            )
        }
        // FIX36: drain the queue (oldest first) once the session is up.
        // While the session is still setting up, blocks just accumulate
        // in the queue instead of being discarded.
        if (isSetupComplete) {
            pendingAudio.drain { queued ->
                val sent = sendAudioNow(queued.base64)
                if (sent) {
                    if (queued.silence) {
                        sentSilenceBytes.addAndGet(queued.bytes.toLong())
                    } else {
                        sentRealBytes.addAndGet(queued.bytes.toLong())
                    }
                } else {
                    congestedEvents.incrementAndGet()
                }
                sent
            }
        }
    }

    /** Sends one block. Returns false when the socket is congested (the
     * caller keeps the block queued instead of dropping it). */
    private fun sendAudioNow(base64Audio: String): Boolean {
        val socket = webSocket ?: return false
        // Drop stale packets if network congestion is building; do not let latency grow.
        if (socket.queueSize() > 64 * 1024L) {
            Log.w(TAG, "Dropping stale input audio: WebSocket queue is congested")
            return false
        }
        val inputPayload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("audio", JSONObject().apply {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", base64Audio)
                })
            })
        }
        socket.send(inputPayload.toString())
        return true
    }

    @Synchronized
    fun disconnect(resetGate: Boolean = true) {
        isSetupComplete = false
        pendingAudio.clear()
        // FIX36: a reconnect (new socket, same dubbing session) keeps the
        // VAD gate state — its pre-roll (up to 500 ms of sentence start)
        // and utterance timestamps survive. Only a full stop resets it.
        if (resetGate) sendGate.reset() // FIX30: drop any buffered pre-roll
        val oldSocket = webSocket
        webSocket = null
        oldSocket?.close(1000, "User requested stop")
        onStatusChanged?.invoke("Disconnected")
    }
}
