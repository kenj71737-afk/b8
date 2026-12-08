package com.alad.app.core.mimvox

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * FIX59: HTTP client for the PC hub bridge to Mimvox (part A of
 * FIX59 implements the hub side; this is the exact contract the
 * app codes against — do not change one side without the other):
 *
 *  1. GET  {base}/api/mimvox/voices
 *       ready:      200 {success:true, mimvox_ready:true,
 *                        voices:[{id, name}]}
 *       API off:    200 {success:false, mimvox_ready:false,
 *                        error_code:"MIMVOX_API_OFF", error:"..."}
 *  2. POST {base}/api/mimvox/tts  {text, voice_id, speed?}
 *       ok:         200 {success:true, job_id, queue_position,
 *                        estimated_wait_s}
 *       API off:    200 {success:false,
 *                        error_code:"MIMVOX_API_OFF", error:...}
 *       bad body:   400 {success:false,
 *                        error_code:"BAD_REQUEST", error:...}
 *  3. GET  {base}/api/mimvox/tts/<job_id>
 *       200 {success:true, status:"queued"|"running"|"done"|
 *            "error", queue_position, estimated_wait_s,
 *            audio_url, audio_sha256, duration_s,
 *            error_code, error}
 *       audio_url is relative to the hub base
 *       ("/api/audio/<sha>.<ext>") and only set when done.
 *       unknown job: 404 {success:false,
 *                         error_code:"JOB_NOT_FOUND", error:...}
 *
 * A connection failure / timeout is NOT the same as
 * MIMVOX_API_OFF: the former means the hub/PC itself is not
 * reachable, the latter means the hub answered but the Mimvox
 * internal API is switched off on the PC. The UI shows the two
 * differently, so they are distinct [Status] values here.
 *
 * Cleartext: the hub is plain HTTP on the home LAN and its
 * address is user-configurable. Android's network security
 * config cannot express a private CIDR range (domain entries
 * match one host each), so pinning cleartext to one IP would
 * break the moment the PC's LAN address changes (the DubLive
 * trap). The manifest therefore permits cleartext at the
 * platform level and this client enforces the real boundary in
 * code: an http:// hub URL is only accepted for a private /
 * loopback / link-local / .local host (see [validateHubUrl]);
 * a public host must use https://. Gemini traffic is wss/https
 * and is unaffected either way.
 */
object MimvoxClient {

    private const val TAG = "MimvoxClient"

    enum class Status {
        READY,           // hub answered, Mimvox API on
        API_OFF,         // hub answered, Mimvox API off on the PC
        HUB_UNREACHABLE, // connect/timeout/DNS failure — PC or hub down
        BAD_URL,         // hub address invalid / public http refused
        ERROR            // hub answered with an unexpected error
    }

    data class Voice(val id: String, val name: String)

    data class VoicesResult(
        val status: Status,
        val voices: List<Voice> = emptyList(),
        val error: String = ""
    )

    data class SubmitResult(
        val status: Status,
        val jobId: String = "",
        val queuePosition: Int = -1,
        val estimatedWaitS: Double = -1.0,
        val errorCode: String = "",
        val error: String = ""
    )

    data class JobResult(
        val status: Status,
        val jobStatus: String = "", // queued|running|done|error
        val queuePosition: Int = -1,
        val estimatedWaitS: Double = -1.0,
        val audioUrl: String = "",
        val audioSha256: String = "",
        val durationS: Double = -1.0,
        val errorCode: String = "",
        val error: String = ""
    )

    // Short timeouts for the control calls so a dead PC is
    // reported in seconds, not minutes. The synthesis itself is
    // asynchronous (submit + poll), so no call here ever waits
    // for Mimvox to finish reading.
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val downloadHttp = http.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * Normalize a user-entered hub address: trim, drop trailing
     * slashes, assume http:// when no scheme was typed. Returns
     * null when the result is not a usable http(s) URL or when
     * plain http points at a public host (see class doc).
     */
    fun normalizeHubUrl(raw: String): String? {
        var url = raw.trim().trimEnd('/')
        if (url.isEmpty()) return null
        if (!url.contains("://")) url = "http://$url"
        val uri = try {
            URI(url)
        } catch (e: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host ?: return null
        if (scheme == "http" && !isPrivateHost(host)) return null
        return url
    }

    /** Human-readable reason [normalizeHubUrl] would refuse. */
    fun validateHubUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "Chưa nhập địa chỉ hub"
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val uri = try {
            URI(withScheme)
        } catch (e: Exception) {
            return "Địa chỉ hub không hợp lệ"
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return "Địa chỉ hub phải bắt đầu bằng http:// hoặc https://"
        }
        val host = uri.host ?: return "Địa chỉ hub thiếu tên máy/IP"
        if (scheme == "http" && !isPrivateHost(host)) {
            return "Hub qua http chỉ dùng trong mạng nhà (IP nội bộ); địa chỉ công cộng phải dùng https"
        }
        return null
    }

    fun isPrivateHost(hostRaw: String): Boolean {
        val host = hostRaw.lowercase().trim('[', ']')
        if (host == "localhost" || host.endsWith(".local") || host == "::1") return true
        // IPv6 unique-local fc00::/7 and link-local fe80::/10.
        if (host.contains(':')) {
            return host.startsWith("fc") || host.startsWith("fd") ||
                host.startsWith("fe8") || host.startsWith("fe9") ||
                host.startsWith("fea") || host.startsWith("feb")
        }
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return a == 10 || a == 127 ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31) ||
            (a == 169 && b == 254)
    }

    private fun statusForErrorCode(code: String): Status = when (code) {
        "MIMVOX_API_OFF" -> Status.API_OFF
        else -> Status.ERROR
    }

    fun fetchVoices(baseRaw: String): VoicesResult {
        val base = normalizeHubUrl(baseRaw)
            ?: return VoicesResult(Status.BAD_URL, error = validateHubUrl(baseRaw) ?: "Địa chỉ hub không hợp lệ")
        return try {
            // FIX60: the picker must mirror Mimvox as it is
            // right now (voices added / renamed / removed on
            // the PC), so never serve this list from a cache.
            val request = Request.Builder()
                .url("$base/api/mimvox/voices")
                .header("Cache-Control", "no-cache")
                .get()
                .build()
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val json = try {
                    JSONObject(body)
                } catch (e: Exception) {
                    return VoicesResult(
                        Status.ERROR,
                        error = "Hub trả về dữ liệu lạ (HTTP ${response.code})"
                    )
                }
                if (json.optBoolean("success") && json.optBoolean("mimvox_ready")) {
                    val arr = json.optJSONArray("voices")
                    val voices = mutableListOf<Voice>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val id = item.optString("id").trim()
                            if (id.isEmpty()) continue
                            val name = item.optString("name").trim().ifEmpty { id }
                            voices.add(Voice(id, name))
                        }
                    }
                    Log.i(
                        TAG,
                        "FIX60 voices: ${voices.size} voices from $base " +
                            "ids=${voices.map { it.id }} names=${voices.map { it.name }}"
                    )
                    VoicesResult(Status.READY, voices)
                } else {
                    val code = json.optString("error_code")
                    VoicesResult(
                        statusForErrorCode(code),
                        error = json.optString("error").ifEmpty { code }
                    )
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "FIX59 voices unreachable: ${e.message}")
            VoicesResult(Status.HUB_UNREACHABLE, error = e.message ?: "Không nối được tới hub")
        } catch (e: Exception) {
            Log.w(TAG, "FIX59 voices error", e)
            VoicesResult(Status.ERROR, error = e.message ?: "Lỗi không rõ")
        }
    }

    fun submitTts(
        baseRaw: String,
        text: String,
        voiceId: String,
        speed: Double = 0.9
    ): SubmitResult {
        val base = normalizeHubUrl(baseRaw)
            ?: return SubmitResult(Status.BAD_URL, error = validateHubUrl(baseRaw) ?: "Địa chỉ hub không hợp lệ")
        return try {
            val payload = JSONObject()
                .put("text", text)
                .put("voice_id", voiceId)
                .put("speed", speed)
                .toString()
            val request = Request.Builder()
                .url("$base/api/mimvox/tts")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val json = try {
                    JSONObject(body)
                } catch (e: Exception) {
                    return SubmitResult(
                        Status.ERROR,
                        error = "Hub trả về dữ liệu lạ (HTTP ${response.code})"
                    )
                }
                if (json.optBoolean("success")) {
                    val jobId = json.optString("job_id")
                    if (jobId.isEmpty()) {
                        SubmitResult(Status.ERROR, error = "Hub không trả job_id")
                    } else {
                        SubmitResult(
                            status = Status.READY,
                            jobId = jobId,
                            queuePosition = json.optInt("queue_position", -1),
                            estimatedWaitS = json.optDouble("estimated_wait_s", -1.0)
                        )
                    }
                } else {
                    val code = json.optString("error_code")
                    SubmitResult(
                        status = statusForErrorCode(code),
                        errorCode = code,
                        error = json.optString("error").ifEmpty { code }
                    )
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "FIX59 submit unreachable: ${e.message}")
            SubmitResult(Status.HUB_UNREACHABLE, error = e.message ?: "Không nối được tới hub")
        } catch (e: Exception) {
            Log.w(TAG, "FIX59 submit error", e)
            SubmitResult(Status.ERROR, error = e.message ?: "Lỗi không rõ")
        }
    }

    fun pollJob(baseRaw: String, jobId: String): JobResult {
        val base = normalizeHubUrl(baseRaw)
            ?: return JobResult(Status.BAD_URL, error = validateHubUrl(baseRaw) ?: "Địa chỉ hub không hợp lệ")
        return try {
            val request = Request.Builder()
                .url("$base/api/mimvox/tts/$jobId")
                .get()
                .build()
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val json = try {
                    JSONObject(body)
                } catch (e: Exception) {
                    return JobResult(
                        Status.ERROR,
                        error = "Hub trả về dữ liệu lạ (HTTP ${response.code})"
                    )
                }
                if (json.optBoolean("success")) {
                    JobResult(
                        status = Status.READY,
                        jobStatus = json.optString("status"),
                        queuePosition = json.optInt("queue_position", -1),
                        estimatedWaitS = json.optDouble("estimated_wait_s", -1.0),
                        audioUrl = json.optString("audio_url"),
                        audioSha256 = json.optString("audio_sha256"),
                        durationS = json.optDouble("duration_s", -1.0),
                        errorCode = json.optString("error_code"),
                        error = json.optString("error")
                    )
                } else {
                    val code = json.optString("error_code")
                    JobResult(
                        status = statusForErrorCode(code),
                        errorCode = code,
                        error = json.optString("error").ifEmpty { code }
                    )
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "FIX59 poll unreachable: ${e.message}")
            JobResult(Status.HUB_UNREACHABLE, error = e.message ?: "Không nối được tới hub")
        } catch (e: Exception) {
            Log.w(TAG, "FIX59 poll error", e)
            JobResult(Status.ERROR, error = e.message ?: "Lỗi không rõ")
        }
    }

    /**
     * Download a finished job's audio. [audioUrl] from the poll
     * response is relative to the hub base
     * ("/api/audio/<sha>.<ext>"); an absolute URL is used as-is.
     * Returns null on any failure (already logged).
     */
    fun downloadAudio(baseRaw: String, audioUrl: String): ByteArray? {
        val base = normalizeHubUrl(baseRaw) ?: return null
        val url = when {
            audioUrl.startsWith("http://") || audioUrl.startsWith("https://") -> audioUrl
            audioUrl.startsWith("/") -> base + audioUrl
            else -> "$base/$audioUrl"
        }
        return try {
            val request = Request.Builder().url(url).get().build()
            downloadHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "FIX59 audio download HTTP ${response.code} for $url")
                    return null
                }
                val bytes = response.body?.bytes()
                if (bytes == null || bytes.isEmpty()) {
                    Log.w(TAG, "FIX59 audio download empty for $url")
                    null
                } else {
                    Log.i(TAG, "FIX59 audio downloaded ${bytes.size} bytes from $url")
                    bytes
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "FIX59 audio download failed: ${e.message}")
            null
        }
    }

    /** One-line Vietnamese status for the picker / pill. */
    fun statusText(result: VoicesResult, hubUrl: String): String = when (result.status) {
        Status.READY -> "Mimvox sẵn sàng — ${result.voices.size} giọng trên máy tính"
        Status.API_OFF -> "Hub nối được nhưng Mimvox chưa bật API nội bộ trên máy tính (Settings của Mimvox)"
        Status.HUB_UNREACHABLE -> "Không nối được tới máy tính/hub ($hubUrl) — máy tính tắt, hub chưa chạy, hoặc sai địa chỉ"
        Status.BAD_URL -> result.error.ifEmpty { "Địa chỉ hub không hợp lệ" }
        Status.ERROR -> "Hub báo lỗi: ${result.error}"
    }
}
