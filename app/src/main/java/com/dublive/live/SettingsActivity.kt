package com.dublive.live

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Settings: Gemini keys (typed by the user, stored only on the device),
 * Groq fallback key, source language, whole-sentence vs phrase mode,
 * voice, max video delay, and a key test button.
 * The ElevenLabs field is present but disabled: no account / no Visa yet,
 * it is only a placeholder for a future version.
 * v1.0.29 — device-voice (Google TTS) picker + read rate/pitch:
 * the picker lists the phone's Vietnamese Google voices (best
 * first); the choice applies at the next session start, while
 * rate/pitch apply at every read.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var key1Input: EditText
    private lateinit var key2Input: EditText
    private lateinit var groqKeyInput: EditText
    /** v1.0.50 — DeepSeek key (optional, for the deepseek-chat
     * fallback tier after Gemini 429). */
    private lateinit var deepseekKeyInput: EditText
    private lateinit var sourceLangSpinner: Spinner
    private lateinit var wholeSentenceCheck: CheckBox
    private lateinit var voiceSpinner: Spinner
    private lateinit var maxDelaySeek: SeekBar
    private lateinit var maxDelayLabel: TextView
    /** v1.0.7 — "Trễ hình cơ bản": seed delay at session start. */
    private lateinit var baseDelaySeek: SeekBar
    private lateinit var baseDelayLabel: TextView
    private lateinit var originalVolumeSeek: SeekBar
    private lateinit var originalVolumeLabel: TextView
    private lateinit var dubVolumeSeek: SeekBar
    private lateinit var dubVolumeLabel: TextView
    private lateinit var vadThresholdSeek: SeekBar
    private lateinit var vadThresholdLabel: TextView
    /** v1.0.8 — spectral gate toggle (default ON). */
    private lateinit var spectralGateCheck: CheckBox
    /** v1.0.26 — force Groq, Gemini only for TTS reading. */
    private lateinit var forceGroqCheck: CheckBox
    /** v1.0.33 — "Chế độ dịch chuẩn": Whisper -> Gemini text
     * translation (thinking off) -> device voice. Wins over
     * force Groq when both are on. */
    private lateinit var accurateModeCheck: CheckBox
    /** v1.0.38 — "Chế độ phụ đề": translate the video's subtitle
     * TEXT instead of listening to audio. Same lifecycle as
     * accurate mode: read once at session start. */
    private lateinit var subtitleModeCheck: CheckBox
    /** v1.0.39 — "Chế độ đọc chữ từ hình (OCR)": read burned-in
     * subtitles from the screen (ML Kit Chinese OCR) instead of a
     * subtitle track. Same lifecycle: read once at session start. */
    private lateinit var ocrModeCheck: CheckBox
    /** v1.0.52 — "Hub PC (máy tính dịch)": the home PC does
     * Whisper -> translate -> Edge TTS; the phone only captures
     * audio. Same lifecycle as OCR: read once at session start.
     * Exclusive like OCR (see updateModeExclusivity). */
    private lateinit var hubPcModeCheck: CheckBox
    private lateinit var hubPcExclusiveHint: TextView
    private lateinit var hubPcUrlInput: EditText
    /** v1.0.40 — OCR exclusivity hint: shown when OCR is on (the
     * other modes are disabled while OCR is the only source). */
    private lateinit var ocrExclusiveHint: TextView
    /** v1.0.44 — manual subtitle region ("Chọn vùng phụ đề"): use
     * the hand-picked rectangle instead of the automatic band +
     * adaptive lock (only meaningful when a region was saved),
     * the status line showing the saved region, and the button
     * that deletes it (back to automatic). */
    private lateinit var ocrManualUseCheck: CheckBox
    private lateinit var ocrManualStatus: TextView
    private lateinit var ocrClearRegionButton: Button
    /** v1.0.29 — device-voice (Google TTS) picker + rate/pitch.
     * [ttsVoiceNames] parallels the spinner rows: the Voice name
     * per row ("" = automatic best voice). */
    private lateinit var ttsVoiceSpinner: Spinner
    private lateinit var ttsRateSeek: SeekBar
    private lateinit var ttsRateLabel: TextView
    private lateinit var ttsPitchSeek: SeekBar
    private lateinit var ttsPitchLabel: TextView
    private var ttsVoiceNames = listOf<String>()
    /** v1.0.31 — dub sentence length (Live prompt) + stretch
     * ceiling. The row order parallels the value lists below. */
    private lateinit var dubLengthSpinner: Spinner
    private lateinit var stretchCapSpinner: Spinner
    private val dubLengthValues = listOf(0.75f, 0.85f, 1.0f)
    private val stretchCapValues = listOf(1.35f, 1.20f)
    private lateinit var testKeyResult: TextView

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        key1Input = findViewById(R.id.key1Input)
        key2Input = findViewById(R.id.key2Input)
        groqKeyInput = findViewById(R.id.groqKeyInput)
        deepseekKeyInput = findViewById(R.id.deepseekKeyInput)
        sourceLangSpinner = findViewById(R.id.sourceLangSpinner)
        wholeSentenceCheck = findViewById(R.id.wholeSentenceCheck)
        voiceSpinner = findViewById(R.id.voiceSpinner)
        maxDelaySeek = findViewById(R.id.maxDelaySeek)
        maxDelayLabel = findViewById(R.id.maxDelayLabel)
        baseDelaySeek = findViewById(R.id.baseDelaySeek)
        baseDelayLabel = findViewById(R.id.baseDelayLabel)
        originalVolumeSeek = findViewById(R.id.originalVolumeSeek)
        originalVolumeLabel = findViewById(R.id.originalVolumeLabel)
        dubVolumeSeek = findViewById(R.id.dubVolumeSeek)
        dubVolumeLabel = findViewById(R.id.dubVolumeLabel)
        vadThresholdSeek = findViewById(R.id.vadThresholdSeek)
        vadThresholdLabel = findViewById(R.id.vadThresholdLabel)
        spectralGateCheck = findViewById(R.id.spectralGateCheck)
        forceGroqCheck = findViewById(R.id.forceGroqCheck)
        accurateModeCheck = findViewById(R.id.accurateModeCheck)
        subtitleModeCheck = findViewById(R.id.subtitleModeCheck)
        ocrModeCheck = findViewById(R.id.ocrModeCheck)
        ocrExclusiveHint = findViewById(R.id.ocrExclusiveHint)
        hubPcModeCheck = findViewById(R.id.hubPcModeCheck)
        hubPcExclusiveHint = findViewById(R.id.hubPcExclusiveHint)
        hubPcUrlInput = findViewById(R.id.hubPcUrlInput)
        // v1.0.44 — manual subtitle region: use/clear the
        // hand-picked rectangle.
        ocrManualUseCheck = findViewById(R.id.ocrManualUseCheck)
        ocrManualStatus = findViewById(R.id.ocrManualStatus)
        ocrClearRegionButton = findViewById(R.id.ocrClearRegionButton)
        ocrClearRegionButton.setOnClickListener {
            Prefs.clearOcrManualRect(this)
            ocrManualUseCheck.isChecked = false
            updateOcrManualStatus()
            updateModeExclusivity()
            // Tell the running session (if any) to drop the manual
            // region at once; the next session reads Prefs anyway.
            try {
                startService(Intent(this, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_OCR_MANUAL_RECT
                })
            } catch (_: Exception) { }
            Toast.makeText(this, R.string.ocr_region_cleared, Toast.LENGTH_SHORT).show()
        }
        ttsVoiceSpinner = findViewById(R.id.ttsVoiceSpinner)
        ttsRateSeek = findViewById(R.id.ttsRateSeek)
        ttsRateLabel = findViewById(R.id.ttsRateLabel)
        ttsPitchSeek = findViewById(R.id.ttsPitchSeek)
        ttsPitchLabel = findViewById(R.id.ttsPitchLabel)
        dubLengthSpinner = findViewById(R.id.dubLengthSpinner)
        stretchCapSpinner = findViewById(R.id.stretchCapSpinner)
        testKeyResult = findViewById(R.id.testKeyResult)

        val prefs = Prefs.prefs(this)
        key1Input.setText(prefs.getString(Prefs.KEY_GEMINI_1, ""))
        key2Input.setText(prefs.getString(Prefs.KEY_GEMINI_2, ""))
        groqKeyInput.setText(prefs.getString(Prefs.KEY_GROQ, ""))
        deepseekKeyInput.setText(prefs.getString(Prefs.KEY_DEEPSEEK, ""))
        wholeSentenceCheck.isChecked = Prefs.wholeSentence(this)

        sourceLangSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            Prefs.SOURCE_LANGS.keys.toList()
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        sourceLangSpinner.setSelection(
            Prefs.SOURCE_LANGS.keys.indexOf(Prefs.sourceLangLabel(this)).coerceAtLeast(0)
        )

        voiceSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            Prefs.VOICES.keys.toList()
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        val voiceLabel = Prefs.VOICES.entries
            .firstOrNull { it.value == Prefs.voiceName(this) }?.key
            ?: Prefs.VOICES.keys.first()
        voiceSpinner.setSelection(Prefs.VOICES.keys.indexOf(voiceLabel).coerceAtLeast(0))

        val initialDelay = (Prefs.maxDelayMs(this) / 1000).toInt()
        maxDelaySeek.progress = (initialDelay - 3).coerceIn(0, 17)
        maxDelayLabel.text = "$initialDelay giây"
        maxDelaySeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seek: SeekBar?, progress: Int, fromUser: Boolean) {
                maxDelayLabel.text = "${progress + 3} giây"
            }

            override fun onStartTrackingTouch(seek: SeekBar?) {}
            override fun onStopTrackingTouch(seek: SeekBar?) {}
        })

        // v1.0.7 — base delay seed (3–20 s, default 5 s). The tracker
        // starts here and FIFO samples move it from there; the "Trễ
        // −1s / +1s" buttons on the main screen nudge the same value
        // mid-session (and update this seed when not dubbing).
        val initialBase = (Prefs.baseDelayMs(this) / 1000).toInt()
        baseDelaySeek.progress = (initialBase - 3).coerceIn(0, 17)
        baseDelayLabel.text = "$initialBase giây"
        baseDelaySeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seek: SeekBar?, progress: Int, fromUser: Boolean) {
                baseDelayLabel.text = "${progress + 3} giây"
            }

            override fun onStartTrackingTouch(seek: SeekBar?) {}
            override fun onStopTrackingTouch(seek: SeekBar?) {}
        })

        // v1.0.5 — three new sliders. Original volume: the level the
        // film's own sound drops to WHILE the dub voice speaks (default
        // 60%, 0–100%). Dub volume: the dubbed voice itself (default
        // 90%). VAD threshold: SeekBar progress 0–950 maps to RMS
        // 250–1200 (default 600, ALDA's value); higher = fewer noise
        // utterances from background music.
        originalVolumeSeek.progress = Prefs.originalVolumePct(this)
        originalVolumeLabel.text = "${Prefs.originalVolumePct(this)}%"
        originalVolumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seek: SeekBar?, progress: Int, fromUser: Boolean) {
                originalVolumeLabel.text = "$progress%"
            }

            override fun onStartTrackingTouch(seek: SeekBar?) {}
            override fun onStopTrackingTouch(seek: SeekBar?) {}
        })

        dubVolumeSeek.progress = Prefs.dubVolumePct(this)
        dubVolumeLabel.text = "${Prefs.dubVolumePct(this)}%"
        dubVolumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seek: SeekBar?, progress: Int, fromUser: Boolean) {
                dubVolumeLabel.text = "$progress%"
                // v1.0.6 — the slider drives the SYSTEM volume of the
                // stream the voice is on, directly: save at once and
                // apply at once, so dragging it changes the dub
                // loudness immediately, no restart needed (works even
                // mid-dubbing).
                // v1.0.11 — go through the service, not the call stream
                // directly: the voice is on MEDIA in the tap modes and
                // on the call stream in capture/mic, and only the
                // service knows which one is live right now.
                if (fromUser) {
                    Prefs.prefs(this@SettingsActivity).edit()
                        .putInt(Prefs.KEY_DUB_VOLUME, progress.coerceIn(0, 100)).apply()
                    try {
                        val intent = Intent(this@SettingsActivity, DubbingService::class.java).apply {
                            action = DubbingService.ACTION_APPLY_DUB_VOLUME
                            putExtra(DubbingService.EXTRA_VOLUME_PCT, progress.coerceIn(0, 100))
                        }
                        startService(intent)
                    } catch (_: Exception) { }
                }
            }

            override fun onStartTrackingTouch(seek: SeekBar?) {}
            override fun onStopTrackingTouch(seek: SeekBar?) {}
        })

        // v1.0.5: progress 0..950 maps to threshold 250..1200.
        // v1.0.8: range narrowed to 250..900 (progress 0..650) —
        // 1000–1200 always choked speech (quiet syllables fell below
        // it and the VAD cut sentences mid-way, the 20:37 report).
        // The watchdog re-reads the saved value every 10 s, so this
        // takes effect mid-session without restarting the dub.
        vadThresholdSeek.progress = (Prefs.vadThreshold(this) - 250).coerceIn(0, 650)
        vadThresholdLabel.text = "${Prefs.vadThreshold(this)}"
        vadThresholdSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seek: SeekBar?, progress: Int, fromUser: Boolean) {
                vadThresholdLabel.text = "${progress + 250}"
            }

            override fun onStartTrackingTouch(seek: SeekBar?) {}
            override fun onStopTrackingTouch(seek: SeekBar?) {}
        })

        // v1.0.8 — spectral gate toggle (default ON): filter background
        // music by spectrum at utterance start. Saved below; the
        // watchdog picks it up live, like the threshold.
        spectralGateCheck.isChecked = Prefs.spectralGateEnabled(this)

        // v1.0.26 — force Groq toggle (default OFF). Saved below; read
        // once when a session starts (needs a full stop/start to take
        // effect, like the keys).
        forceGroqCheck.isChecked = Prefs.forceGroqEnabled(this)

        // v1.0.33 — accurate mode toggle (default OFF). Same lifecycle
        // as force Groq: read once at session start, needs a full
        // stop/start. Wins over force Groq when both are on.
        accurateModeCheck.isChecked = Prefs.accurateModeEnabled(this)

        // v1.0.38 — subtitle mode toggle (default OFF). Same lifecycle
        // as accurate mode: read once at session start.
        subtitleModeCheck.isChecked = Prefs.subtitleModeEnabled(this)

        // v1.0.39 — OCR mode toggle (default OFF). Same lifecycle:
        // read once at session start. Wins over subtitle mode.
        ocrModeCheck.isChecked = Prefs.ocrModeEnabled(this)
        // v1.0.52 — Hub PC mode toggle (default OFF) + hub URL
        // (default http://192.168.1.7:8081). Same lifecycle: read
        // once at session start. Wins over OCR / subtitle /
        // accurate / force-Groq (see updateModeExclusivity).
        hubPcModeCheck.isChecked = Prefs.hubPcModeEnabled(this)
        hubPcUrlInput.setText(Prefs.hubPcUrl(this))
        // v1.0.40 — OCR is EXCLUSIVE: while it is on, the other
        // translation modes (subtitle / accurate / force Groq) are
        // disabled in the UI (and ignored by the service even if
        // they were saved on). The hint explains why they are grey.
        // v1.0.52 — Hub PC is exclusive the same way, and OCR
        // disables Hub PC (the two cannot run together: Hub PC
        // uses the audio turns, OCR drops them).
        updateModeExclusivity()
        ocrModeCheck.setOnCheckedChangeListener { _, _ -> updateModeExclusivity() }
        hubPcModeCheck.setOnCheckedChangeListener { _, _ -> updateModeExclusivity() }

        // v1.0.44 — manual region toggle + status: the checkbox is
        // only tappable when a region was saved (and OCR is on);
        // the status shows the saved fractions, or that none
        // exists yet (pick one from the main screen).
        ocrManualUseCheck.isChecked = Prefs.ocrManualRectUse(this)
        updateOcrManualStatus()

        // v1.0.31 — dub sentence length vs the original (Live setup
        // prompt only, default Vừa ~0.85x) and the stretch ceiling
        // (default 1.35x, may be lowered to 1.20x). Both are saved
        // below and apply at the next session start.
        dubLengthSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf(
                getString(R.string.settings_dub_length_short),
                getString(R.string.settings_dub_length_medium),
                getString(R.string.settings_dub_length_long)
            )
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        dubLengthSpinner.setSelection(
            when (Prefs.dubLengthRatio(this)) {
                0.75 -> 0
                1.0 -> 2
                else -> 1
            }
        )
        stretchCapSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf(
                getString(R.string.settings_stretch_cap_135),
                getString(R.string.settings_stretch_cap_120)
            )
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        stretchCapSpinner.setSelection(if (Prefs.stretchCap(this) == 1.20) 1 else 0)

        // v1.0.29 — device-voice picker: "Tự động" first, then the
        // phone's Vietnamese Google voices (best first). The list
        // comes from a throwaway TTS instance (init is async, up
        // to 5 s), so it loads on a background thread; until then
        // the spinner shows "Đang liệt kê…". The choice is saved
        // below and applies at the next session start (the TTS is
        // created per session).
        ttsVoiceSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf(getString(R.string.settings_tts_voice_loading))
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        ttsVoiceNames = listOf("")
        Thread {
            val voices = VoicePlayer.listGoogleVietnameseVoices(this@SettingsActivity)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val labels = mutableListOf<String>()
                val names = mutableListOf<String>()
                if (voices.isEmpty()) {
                    labels.add(getString(R.string.settings_tts_voice_none))
                    names.add("")
                } else {
                    labels.add(getString(R.string.settings_tts_voice_auto))
                    names.add("")
                    for (v in voices) {
                        labels.add(VoicePlayer.voiceDisplayName(v))
                        names.add(v.name)
                    }
                }
                ttsVoiceNames = names
                ttsVoiceSpinner.adapter = ArrayAdapter(
                    this@SettingsActivity, android.R.layout.simple_spinner_item, labels
                ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                val saved = Prefs.ttsVoiceName(this@SettingsActivity)
                ttsVoiceSpinner.setSelection(
                    if (saved.isNotEmpty()) names.indexOf(saved).coerceAtLeast(0) else 0
                )
            }
        }.start()

        // v1.0.29 — read rate / pitch (SeekBar 0..30 -> 0.50..2.00,
        // step 0.05, default 1.00). Applied at every read, so they
        // take effect mid-session too (the service re-reads Prefs
        // per sentence); the rate multiplies the lag catch-up.
        ttsRateSeek.progress = progressFromRate(Prefs.ttsRate(this))
        ttsRateLabel.text = fmtRate(Prefs.ttsRate(this))
        ttsRateSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seek: SeekBar?, progress: Int, fromUser: Boolean) {
                ttsRateLabel.text = fmtRate(rateFromProgress(progress))
            }

            override fun onStartTrackingTouch(seek: SeekBar?) {}
            override fun onStopTrackingTouch(seek: SeekBar?) {}
        })
        ttsPitchSeek.progress = progressFromRate(Prefs.ttsPitch(this))
        ttsPitchLabel.text = fmtPitch(Prefs.ttsPitch(this))
        ttsPitchSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seek: SeekBar?, progress: Int, fromUser: Boolean) {
                ttsPitchLabel.text = fmtPitch(rateFromProgress(progress))
            }

            override fun onStartTrackingTouch(seek: SeekBar?) {}
            override fun onStopTrackingTouch(seek: SeekBar?) {}
        })

        findViewById<Button>(R.id.testKeyButton).setOnClickListener { testKey() }
        findViewById<Button>(R.id.saveButton).setOnClickListener { save() }
    }

    /** v1.0.29 — SeekBar progress 0..30 <-> rate/pitch 0.50..2.00. */
    private fun rateFromProgress(progress: Int): Float =
        (0.5f + progress.coerceIn(0, 30) * 0.05f).coerceIn(0.5f, 2.0f)

    private fun progressFromRate(rate: Float): Int =
        ((rate - 0.5f) / 0.05f).roundToInt().coerceIn(0, 30)

    private fun fmtRate(rate: Float): String =
        "%.2f×".format(rate).replace('.', ',')

    private fun fmtPitch(pitch: Float): String =
        "%.2f".format(pitch).replace('.', ',')

    /** v1.0.40 — OCR exclusivity in the UI: when OCR is checked,
     * the other translation modes cannot be used (the service
     * ignores them while OCR is on), so grey them out and show
     * the hint; when OCR is off they work normally again. A
     * disabled CheckBox keeps its saved value — it is just not
     * tappable — so unchecking OCR restores the previous choices
     * exactly.
     * v1.0.52 — Hub PC is exclusive the same way (it replaces
     * the whole audio pipeline, so OCR / subtitle / accurate /
     * force-Groq are greyed out while it is on), and OCR greys
     * out Hub PC in return. Only one of the two can be on at a
     * time in the UI; the service enforces the same order
     * (Hub PC wins) if both were ever saved on. */
    private fun updateModeExclusivity() {
        val ocrOn = ocrModeCheck.isChecked
        val hubOn = hubPcModeCheck.isChecked
        subtitleModeCheck.isEnabled = !ocrOn && !hubOn
        accurateModeCheck.isEnabled = !ocrOn && !hubOn
        forceGroqCheck.isEnabled = !ocrOn && !hubOn
        ocrModeCheck.isEnabled = !hubOn
        hubPcModeCheck.isEnabled = !ocrOn
        ocrExclusiveHint.visibility = if (ocrOn) android.view.View.VISIBLE else android.view.View.GONE
        hubPcExclusiveHint.visibility = if (hubOn) android.view.View.VISIBLE else android.view.View.GONE
        // v1.0.44 — the manual-region toggle only matters when OCR
        // is on AND a region was saved; without a saved region it
        // has nothing to use.
        ocrManualUseCheck.isEnabled = ocrOn && Prefs.ocrManualRect(this) != null
        // v1.0.53 — clearing the saved region is an OCR action too:
        // it stays tappable in Hub PC mode otherwise (the line above
        // never checked hubOn). Lock it with the rest.
        ocrClearRegionButton.isEnabled = !hubOn && Prefs.ocrManualRect(this) != null
    }

    /** v1.0.44 — the manual-region status line: the saved rectangle
     * (screen fractions, 2 decimals) or "no region yet". */
    private fun updateOcrManualStatus() {
        val rect = Prefs.ocrManualRect(this)
        ocrManualStatus.text = if (rect == null) {
            getString(R.string.settings_ocr_manual_none)
        } else {
            val f = rect.joinToString(", ") { "%.2f".format(it) }
            getString(R.string.settings_ocr_manual_saved, f)
        }
    }

    private fun save() {
        // v1.0.49 — remember the saved OCR mode before overwriting
        // it: a change while a session runs is applied at once
        // (ACTION_APPLY_MODE -> in-place restart), instead of
        // silently waiting for the next session start.
        // v1.0.52 — same for Hub PC mode.
        val ocrBefore = Prefs.ocrModeEnabled(this)
        val hubPcBefore = Prefs.hubPcModeEnabled(this)
        val langLabel = sourceLangSpinner.selectedItem as String
        val voiceLabel = voiceSpinner.selectedItem as String
        // v1.0.53 — Hub PC is a HARD exclusive mode: a disabled
        // CheckBox keeps its checked state, so without this the
        // saved prefs could hold hubPcMode=true AND ocrMode=true
        // (the service would still run Hub PC, but the prefs would
        // lie). When Hub PC is ticked, force-clear every other
        // mode flag in the saved prefs; when it is off the lines
        // below are just the checkboxes, unchanged.
        val hubOn = hubPcModeCheck.isChecked
        Prefs.prefs(this).edit()
            .putString(Prefs.KEY_GEMINI_1, key1Input.text.toString().trim())
            .putString(Prefs.KEY_GEMINI_2, key2Input.text.toString().trim())
            .putString(Prefs.KEY_GROQ, groqKeyInput.text.toString().trim())
            .putString(Prefs.KEY_DEEPSEEK, deepseekKeyInput.text.toString().trim())
            .putString(Prefs.KEY_SOURCE_LANG, Prefs.SOURCE_LANGS[langLabel] ?: "auto")
            .putBoolean(Prefs.KEY_WHOLE_SENTENCE, wholeSentenceCheck.isChecked)
            .putString(Prefs.KEY_VOICE, Prefs.VOICES[voiceLabel] ?: "Aoede")
            .putInt(Prefs.KEY_MAX_DELAY_SEC, maxDelaySeek.progress + 3)
            .putInt(Prefs.KEY_BASE_DELAY_SEC, baseDelaySeek.progress + 3)
            .putInt(Prefs.KEY_ORIGINAL_VOLUME, originalVolumeSeek.progress.coerceIn(0, 100))
            .putInt(Prefs.KEY_DUB_VOLUME, dubVolumeSeek.progress.coerceIn(0, 100))
            .putInt(Prefs.KEY_VAD_THRESHOLD, (vadThresholdSeek.progress + 250).coerceIn(250, 900))
            .putBoolean(Prefs.KEY_SPECTRAL_GATE, spectralGateCheck.isChecked)
            .putBoolean(Prefs.KEY_FORCE_GROQ, !hubOn && forceGroqCheck.isChecked)
            // v1.0.33 — accurate mode (Whisper -> Gemini text first).
            .putBoolean(Prefs.KEY_ACCURATE_MODE, !hubOn && accurateModeCheck.isChecked)
            // v1.0.38 — subtitle mode (translate subtitle TEXT).
            .putBoolean(Prefs.KEY_SUBTITLE_MODE, !hubOn && subtitleModeCheck.isChecked)
            // v1.0.39 — OCR mode (read burned-in subtitles from the screen).
            .putBoolean(Prefs.KEY_OCR_MODE, !hubOn && ocrModeCheck.isChecked)
            // v1.0.52 — Hub PC mode (the home PC translates) + its
            // URL. Prefs.hubPcUrl normalizes the text (trim, strip
            // trailing "/", add http:// when bare); store the raw
            // text here so the field shows what the user typed.
            .putBoolean(Prefs.KEY_HUB_PC_MODE, hubOn)
            .putString(Prefs.KEY_HUB_URL, hubPcUrlInput.text.toString().trim())
            // v1.0.44 — use the hand-picked subtitle region (only
            // takes effect when a region was actually saved;
            // Prefs.ocrManualRectUse enforces that too). The region
            // itself is saved by MainActivity on "Xong", not here.
            .putBoolean(Prefs.KEY_OCR_MANUAL_USE, !hubOn && ocrManualUseCheck.isChecked)
            // v1.0.29 — device voice ("" = automatic best voice),
            // read rate and pitch.
            .putString(
                Prefs.KEY_TTS_VOICE_NAME,
                ttsVoiceNames.getOrNull(ttsVoiceSpinner.selectedItemPosition).orEmpty()
            )
            .putFloat(Prefs.KEY_TTS_RATE, rateFromProgress(ttsRateSeek.progress))
            .putFloat(Prefs.KEY_TTS_PITCH, rateFromProgress(ttsPitchSeek.progress))
            // v1.0.31 — dub sentence length (Live prompt) + stretch
            // ceiling. Both apply at the next session start.
            .putFloat(
                Prefs.KEY_DUB_LENGTH,
                dubLengthValues.getOrElse(dubLengthSpinner.selectedItemPosition) { 0.85f }
            )
            .putFloat(
                Prefs.KEY_STRETCH_CAP,
                stretchCapValues.getOrElse(stretchCapSpinner.selectedItemPosition) { 1.35f }
            )
            .apply()
        // v1.0.49 — the OCR checkbox changed while a session runs:
        // tell the service to apply the new mode at once (it
        // restarts the session in place; the video keeps playing).
        // No intent when nothing runs — starting an idle service
        // for it would leave a false isRunning behind.
        // v1.0.52 — same for the Hub PC checkbox.
        if ((ocrBefore != ocrModeCheck.isChecked || hubPcBefore != hubPcModeCheck.isChecked) && DubbingService.isRunning) {
            try {
                startService(Intent(this, DubbingService::class.java).apply {
                    action = DubbingService.ACTION_APPLY_MODE
                })
            } catch (_: Exception) { }
        }
        Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
        finish()
    }

    /**
     * v1.0.3: tests the models in the same order the service tries them —
     * gemini-4-live-translate first (the model ALDA uses with
     * this key), then the two native-audio fallbacks. Each attempt opens
     * a real Live WebSocket and waits for setupComplete (max 10 s), and
     * reports exactly which model failed with what error. v1.0.2 only
     * tried the two native-audio models, so it could report "Live nối
     * được" while the dub still failed — the service now uses the
     * translate model first, so the test must check it first. Only if
     * every model fails does the models-list call run, to tell a bad key
     * (401) apart from dead models.
     */
    private fun testKey() {
        val key = key1Input.text.toString().trim()
            .ifEmpty { key2Input.text.toString().trim() }
        if (key.isEmpty()) {
            testKeyResult.text = getString(R.string.need_key_first)
            return
        }
        testKeyResult.text = getString(R.string.key_testing_live)
        val done = AtomicBoolean(false)
        val uiHandler = Handler(Looper.getMainLooper())
        val finish: (String) -> Unit = { msg ->
            if (done.compareAndSet(false, true)) {
                uiHandler.post { testKeyResult.text = msg }
            }
        }
        val errors = mutableListOf<String>()
        fun tryNext(index: Int) {
            if (index >= GeminiLiveClient.LIVE_MODELS.size) {
                // Every Live model failed. Distinguish a bad key from
                // dead models with the models-list call as a secondary check.
                checkModelsList(key) { listOk, listMsg ->
                    if (listOk) {
                        finish(
                            getString(R.string.key_live_bad, "cả 3 model Live đều bị từ chối " +
                                "(${errors.joinToString("; ")}). Key vẫn liệt kê được model, " +
                                "nghĩa là key tốt nhưng model Live đã đổi tên — cập nhật app.")
                        )
                    } else {
                        finish(getString(R.string.key_live_bad, listMsg))
                    }
                }
                return
            }
            testLiveModel(key, GeminiLiveClient.LIVE_MODELS[index], finish) { modelError ->
                errors.add(modelError)
                tryNext(index + 1)
            }
        }
        tryNext(0)
    }

    /** Open one Live session with [model]; calls [onResult] with the
     * success text on setupComplete, or [onErrorText] with the error. */
    private fun testLiveModel(
        key: String,
        model: String,
        onResult: (String) -> Unit,
        onErrorText: (String) -> Unit
    ) {
        val finished = AtomicBoolean(false)
        val uiHandler = Handler(Looper.getMainLooper())
        val fail: (String) -> Unit = { msg ->
            if (finished.compareAndSet(false, true)) onErrorText(msg)
        }
        val clientRef = arrayOfNulls<GeminiLiveClient>(1)
        uiHandler.postDelayed({
            try { clientRef[0]?.close() } catch (_: Exception) { }
            fail("hết 10s chờ setupComplete ($model)")
        }, 10_000L)
        try {
            val client = GeminiLiveClient(
                apiKey = key,
                voiceName = Prefs.voiceName(this),
                sourceLang = Prefs.sourceLang(this),
                wholeSentence = false,
                listener = object : GeminiLiveClient.Listener {
                    override fun onConnected() {
                        try { clientRef[0]?.close() } catch (_: Exception) { }
                        if (finished.compareAndSet(false, true)) {
                            onResult(getString(R.string.key_live_ok, model))
                        }
                    }

                    override fun onAudioChunk(pcm24k: ByteArray) {}
                    override fun onTranslatedText(text: String, isFinal: Boolean) {}
                    override fun onTurnComplete() {}
                    override fun onError(message: String) {
                        try { clientRef[0]?.close() } catch (_: Exception) { }
                        fail("$model: $message")
                    }

                    override fun onClosed(code: Int, reason: String) {
                        fail("$model: kết nối Live tự đóng trước khi setup xong (mã $code: ${reason.ifBlank { "không rõ lý do" }})")
                    }
                }
            )
            clientRef[0] = client
            client.connect(model)
        } catch (e: Exception) {
            fail("$model: ${e.message}")
        }
    }

    /** Secondary check: can this key list models at all? */
    private fun checkModelsList(key: String, cb: (Boolean, String) -> Unit) {
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?key=$key&pageSize=1")
            .get()
            .build()
        http.newCall(req).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cb(false, "không gọi được API Gemini: ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (it.isSuccessful) cb(true, "")
                    else cb(false, "key lỗi (HTTP ${it.code})")
                }
            }
        })
    }
}
