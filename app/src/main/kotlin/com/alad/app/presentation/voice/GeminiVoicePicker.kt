package com.alad.app.presentation.voice

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.core.mimvox.MimvoxClient
import com.alad.app.data.repository.UserPreferencesRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.alad.app.ui.theme.NeonBlue
import com.alad.app.ui.theme.NeonCyan
import com.alad.app.ui.theme.NeonPurple
import com.alad.app.ui.theme.TextSecondary

/**
 * FIX58: the "Giọng Gemini" picker, shared by the main screen
 * button and the floating pill so the user can switch the dub
 * voice in one tap — including mid-session when the current
 * voice is not speaking — instead of digging through Settings.
 *
 * The Gemini voices are preset voices rendered on the phone
 * by the Live session; none of them depends on a PC. Choosing
 * a fixed voice applies immediately (the service reconnects
 * with it); the auto row re-enables gender-matched switching;
 * the Nữ 1 / Nữ 2 / Nam rows change the auto assignments.
 *
 * FIX59 adds the Mimvox section: voices synthesized on the
 * user's PC through the hub bridge. Gemini still translates;
 * only the speaking voice changes, and it lags by minutes
 * (CPU synthesis) — the picker says so plainly. The voice
 * list always comes from the hub (GET /api/mimvox/voices),
 * never from a hard-coded list, and the connection state
 * distinguishes hub/PC unreachable from Mimvox API off.
 * Picking a Mimvox row switches the voice mode to Mimvox;
 * picking any Gemini row switches back — one tap either way,
 * including mid-session, without reconnecting Gemini.
 */
@Composable
fun GeminiVoicePicker(
    genderEnabled: Boolean,
    femaleVoice1: String,
    femaleVoice2: String,
    maleVoice: String,
    fixedVoice: String,
    activeVoice: String,
    isRunning: Boolean,
    onAuto: () -> Unit,
    onFixedVoice: (String) -> Unit,
    onSlotVoice: (slot: String, voiceId: String) -> Unit,
    // FIX59: Mimvox mode (voices on the PC via the hub).
    voiceMode: String = UserPreferencesRepository.VOICE_MODE_GEMINI,
    hubUrl: String = UserPreferencesRepository.DEFAULT_HUB_BASE_URL,
    mimvoxGenderEnabled: Boolean = true,
    mimvoxFemaleVoice1: String = UserPreferencesRepository.DEFAULT_MIMVOX_FEMALE_VOICE_1,
    mimvoxFemaleVoice2: String = UserPreferencesRepository.DEFAULT_MIMVOX_FEMALE_VOICE_2,
    mimvoxMaleVoice: String = UserPreferencesRepository.DEFAULT_MIMVOX_MALE_VOICE,
    mimvoxFixedVoice: String = UserPreferencesRepository.DEFAULT_MIMVOX_FIXED_VOICE,
    mimvoxStatus: String = "",
    mimvoxMaxLagMinutes: Int = UserPreferencesRepository.DEFAULT_MIMVOX_MAX_LAG_MINUTES,
    onMimvoxMaxLagMinutes: (Int) -> Unit = {},
    onMimvoxAuto: () -> Unit = {},
    onMimvoxFixedVoice: (String) -> Unit = {},
    onMimvoxSlotVoice: (slot: String, voiceId: String) -> Unit = { _, _ -> },
    onClose: () -> Unit
) {
    val mimvoxActive = voiceMode == UserPreferencesRepository.VOICE_MODE_MIMVOX
    Column(
        modifier = Modifier
            .width(320.dp)
            .heightIn(max = 640.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xF50B1220))
            .border(BorderStroke(1.dp, NeonCyan.copy(alpha = 0.45f)), RoundedCornerShape(24.dp))
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.RecordVoiceOver,
                    contentDescription = null,
                    tint = NeonCyan,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Giọng lồng tiếng",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.08f))
                    .clickable { onClose() }
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Đóng",
                    tint = Color.White.copy(alpha = 0.8f),
                    modifier = Modifier.size(15.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = when {
                mimvoxActive && isRunning && mimvoxStatus.isNotEmpty() -> mimvoxStatus
                mimvoxActive ->
                    "Đang dùng giọng Mimvox trên máy tính — Gemini vẫn dịch, Mimvox đọc (trễ hàng phút)."
                isRunning ->
                    "Đang đọc bằng giọng Gemini: ${voiceDisplayName(activeVoice)} — chọn giọng khác là đổi ngay."
                else ->
                    "Giọng Gemini chạy trên điện thoại, máy tính tắt vẫn lồng tiếng bình thường."
            },
            color = TextSecondary,
            fontSize = 11.sp
        )

        Spacer(modifier = Modifier.height(12.dp))

        // Auto gender-matched row.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(
                    Brush.horizontalGradient(
                        if (genderEnabled && !mimvoxActive) {
                            listOf(NeonCyan.copy(alpha = 0.25f), NeonBlue.copy(alpha = 0.15f))
                        } else {
                            listOf(Color.White.copy(alpha = 0.04f), Color.White.copy(alpha = 0.02f))
                        }
                    )
                )
                .border(
                    BorderStroke(1.dp, if (genderEnabled && !mimvoxActive) NeonCyan else Color.White.copy(alpha = 0.08f)),
                    RoundedCornerShape(14.dp)
                )
                .clickable { onAuto() }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Giọng Gemini — tự động theo giới tính",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
                Text(
                    text = "Nữ → giọng nữ, 2 nữ khác nhau → 2 giọng nữ, nam → giọng nam",
                    color = TextSecondary,
                    fontSize = 10.sp
                )
            }
            Switch(
                checked = genderEnabled && !mimvoxActive,
                onCheckedChange = { onAuto() },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = NeonCyan,
                    uncheckedThumbColor = Color.Gray,
                    uncheckedTrackColor = Color.White.copy(alpha = 0.1f)
                )
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        SlotRow(
            title = "Nữ 1",
            voices = UserPreferencesRepository.FEMALE_DUB_VOICES,
            selected = femaleVoice1,
            onPick = { onSlotVoice("FEMALE_1", it) }
        )
        SlotRow(
            title = "Nữ 2",
            voices = UserPreferencesRepository.FEMALE_DUB_VOICES,
            selected = femaleVoice2,
            onPick = { onSlotVoice("FEMALE_2", it) }
        )
        SlotRow(
            title = "Nam",
            voices = UserPreferencesRepository.MALE_DUB_VOICES,
            selected = maleVoice,
            onPick = { onSlotVoice("MALE", it) }
        )

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Đổi ngay sang một giọng cố định",
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 13.sp
        )
        Spacer(modifier = Modifier.height(6.dp))
        UserPreferencesRepository.AVAILABLE_DUB_VOICES.forEach { (voiceId, badge) ->
            val isActive = !mimvoxActive && isRunning && activeVoice == voiceId
            val isPicked = !mimvoxActive && !genderEnabled && fixedVoice == voiceId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (isActive || isPicked) NeonPurple.copy(alpha = 0.22f)
                        else Color.White.copy(alpha = 0.04f)
                    )
                    .border(
                        BorderStroke(
                            1.dp,
                            if (isActive || isPicked) NeonPurple else Color.White.copy(alpha = 0.08f)
                        ),
                        RoundedCornerShape(12.dp)
                    )
                    .clickable { onFixedVoice(voiceId) }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = voiceDisplayName(voiceId),
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = if (isActive || isPicked) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.weight(1f)
                )
                Text(text = badge, color = TextSecondary, fontSize = 10.sp)
                if (isActive) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Đang dùng",
                        tint = NeonCyan,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        // FIX59: Mimvox voices on the PC.
        MimvoxSection(
            mimvoxActive = mimvoxActive,
            hubUrl = hubUrl,
            mimvoxGenderEnabled = mimvoxGenderEnabled,
            mimvoxFemaleVoice1 = mimvoxFemaleVoice1,
            mimvoxFemaleVoice2 = mimvoxFemaleVoice2,
            mimvoxMaleVoice = mimvoxMaleVoice,
            mimvoxFixedVoice = mimvoxFixedVoice,
            mimvoxMaxLagMinutes = mimvoxMaxLagMinutes,
            onMimvoxMaxLagMinutes = onMimvoxMaxLagMinutes,
            onMimvoxAuto = onMimvoxAuto,
            onMimvoxFixedVoice = onMimvoxFixedVoice,
            onMimvoxSlotVoice = onMimvoxSlotVoice,
            onBackToGemini = onAuto
        )
    }
}

@Composable
private fun SlotRow(
    title: String,
    voices: List<Pair<String, String>>,
    selected: String,
    onPick: (String) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = NeonCyan,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            modifier = Modifier.width(42.dp)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            voices.forEach { (voiceId, _) ->
                val isSelected = selected == voiceId
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isSelected) NeonCyan.copy(alpha = 0.28f)
                            else Color.White.copy(alpha = 0.05f)
                        )
                        .border(
                            BorderStroke(
                                1.dp,
                                if (isSelected) NeonCyan else Color.White.copy(alpha = 0.10f)
                            ),
                            RoundedCornerShape(10.dp)
                        )
                        .clickable { onPick(voiceId) }
                        .padding(horizontal = 9.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = voiceId.replaceFirstChar { it.uppercase() },
                        color = if (isSelected) Color.White else Color.White.copy(alpha = 0.8f),
                        fontSize = 11.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }
    }
}

fun voiceDisplayName(voiceId: String): String = when (voiceId) {
    "" -> "Giữ giọng diễn viên gốc"
    else -> voiceId.replaceFirstChar { it.uppercase() }
}

/**
 * FIX59: Mimvox section of the voice picker. Fetches the real
 * voice list from the hub every time the picker opens (and on
 * the reload button); the three connection states are shown
 * distinctly — hub/PC unreachable, Mimvox API off on the PC,
 * ready with N voices. Tapping a voice makes it the fixed
 * Mimvox voice for every speaker; the Nữ 1 / Nữ 2 / Nam chips
 * assign it to a gender slot instead.
 */
@Composable
private fun MimvoxSection(
    mimvoxActive: Boolean,
    hubUrl: String,
    mimvoxGenderEnabled: Boolean,
    mimvoxFemaleVoice1: String,
    mimvoxFemaleVoice2: String,
    mimvoxMaleVoice: String,
    mimvoxFixedVoice: String,
    mimvoxMaxLagMinutes: Int,
    onMimvoxMaxLagMinutes: (Int) -> Unit,
    onMimvoxAuto: () -> Unit,
    onMimvoxFixedVoice: (String) -> Unit,
    onMimvoxSlotVoice: (slot: String, voiceId: String) -> Unit,
    onBackToGemini: () -> Unit
) {
    var voicesResult by remember(hubUrl) {
        mutableStateOf<MimvoxClient.VoicesResult?>(null)
    }
    var loading by remember(hubUrl) { mutableStateOf(true) }
    var reloadTick by remember { mutableStateOf(0) }

    LaunchedEffect(hubUrl, reloadTick) {
        loading = true
        voicesResult = withContext(Dispatchers.IO) {
            MimvoxClient.fetchVoices(hubUrl)
        }
        loading = false
    }

    Spacer(modifier = Modifier.height(16.dp))
    Text(
        text = "Giọng Mimvox (trên máy tính)",
        color = Color.White,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = "Gemini vẫn dịch, Mimvox trên máy tính đọc thành tiếng. " +
            "Máy tính đọc chậm: câu 5 giây chờ khoảng 1–1,5 phút nên giọng sẽ trễ hàng phút " +
            "so với hình; app tự gộp câu và chỉ bỏ câu cũ nhất khi trễ ước tính " +
            "vượt trần bạn chọn bên dưới (mặc định 10 phút). Trần cao hơn thì " +
            "giọng đọc được nhiều câu hơn nhưng tụt xa hình hơn. " +
            "Máy tính tắt hoặc Mimvox chưa bật API thì không có giọng Mimvox.",
        color = TextSecondary,
        fontSize = 10.sp
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = "Hub: $hubUrl (đổi địa chỉ trong Cài đặt)",
        color = TextSecondary,
        fontSize = 10.sp
    )
    Spacer(modifier = Modifier.height(6.dp))

    val result = voicesResult
    Text(
        text = when {
            loading -> "Đang nối tới hub để lấy danh sách giọng Mimvox…"
            result == null -> "Chưa kiểm tra được hub"
            else -> MimvoxClient.statusText(result, hubUrl)
        },
        color = when {
            loading -> TextSecondary
            result?.status == MimvoxClient.Status.READY -> NeonCyan
            else -> Color(0xFFFFB74D)
        },
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold
    )
    Spacer(modifier = Modifier.height(6.dp))
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(
                BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                RoundedCornerShape(10.dp)
            )
            .clickable { reloadTick++ }
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text = "Tải lại danh sách giọng",
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
    }

    if (mimvoxActive) {
        Spacer(modifier = Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(NeonCyan.copy(alpha = 0.22f))
                .border(BorderStroke(1.dp, NeonCyan), RoundedCornerShape(12.dp))
                .clickable { onBackToGemini() }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Chuyển về giọng Gemini (trên điện thoại)",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }

    Spacer(modifier = Modifier.height(10.dp))
    Text(
        text = "Trần trễ giọng Mimvox: $mimvoxMaxLagMinutes phút",
        color = Color.White,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp
    )
    Text(
        text = "Trần càng cao, app càng giữ nhiều câu chờ đọc; giọng dày hơn nhưng xa hình hơn.",
        color = TextSecondary,
        fontSize = 10.sp
    )
    Spacer(modifier = Modifier.height(6.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        UserPreferencesRepository.MIMVOX_MAX_LAG_OPTIONS.forEach { minutes ->
            val selected = minutes == mimvoxMaxLagMinutes
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(
                        if (selected) NeonCyan.copy(alpha = 0.30f)
                        else Color.White.copy(alpha = 0.05f)
                    )
                    .border(
                        BorderStroke(
                            1.dp,
                            if (selected) NeonCyan
                            else Color.White.copy(alpha = 0.10f)
                        ),
                        RoundedCornerShape(9.dp)
                    )
                    .clickable { onMimvoxMaxLagMinutes(minutes) }
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "$minutes phút",
                    color = if (selected) Color.White
                    else Color.White.copy(alpha = 0.85f),
                    fontSize = 10.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(10.dp))
    // Mimvox auto-by-gender row.
    val autoSelected = mimvoxActive && mimvoxGenderEnabled
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                Brush.horizontalGradient(
                    if (autoSelected) {
                        listOf(NeonPurple.copy(alpha = 0.30f), NeonBlue.copy(alpha = 0.15f))
                    } else {
                        listOf(Color.White.copy(alpha = 0.04f), Color.White.copy(alpha = 0.02f))
                    }
                )
            )
            .border(
                BorderStroke(1.dp, if (autoSelected) NeonPurple else Color.White.copy(alpha = 0.08f)),
                RoundedCornerShape(14.dp)
            )
            .clickable { onMimvoxAuto() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Giọng Mimvox theo giới tính",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
            Text(
                text = "Nữ 1: $mimvoxFemaleVoice1 • Nữ 2: $mimvoxFemaleVoice2 • Nam: $mimvoxMaleVoice",
                color = TextSecondary,
                fontSize = 10.sp
            )
        }
        Switch(
            checked = autoSelected,
            onCheckedChange = { onMimvoxAuto() },
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = NeonPurple,
                uncheckedThumbColor = Color.Gray,
                uncheckedTrackColor = Color.White.copy(alpha = 0.1f)
            )
        )
    }

    val voices = result?.voices.orEmpty()
    if (result?.status == MimvoxClient.Status.READY && voices.isEmpty()) {
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Hub báo Mimvox sẵn sàng nhưng chưa có giọng nào — tạo giọng trong Mimvox trên máy tính rồi tải lại.",
            color = Color(0xFFFFB74D),
            fontSize = 11.sp
        )
    }
    if (voices.isNotEmpty()) {
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Đủ ${voices.size} giọng đang có trên Mimvox. Thêm, đổi tên hoặc xóa giọng " +
                "trong Mimvox xong bấm Tải lại danh sách giọng để cập nhật. " +
                "Bấm một giọng để dùng cố định cho mọi người nói, hoặc gán Nữ 1 / Nữ 2 / Nam:",
            color = TextSecondary,
            fontSize = 10.sp
        )
        val assignedIds = setOf(
            mimvoxFemaleVoice1, mimvoxFemaleVoice2, mimvoxMaleVoice, mimvoxFixedVoice
        )
        val missing = assignedIds.filter { id -> voices.none { it.id == id } }
        if (missing.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Giọng đã gán không còn trên máy tính: ${missing.joinToString(", ")} — gán lại bên dưới.",
                color = Color(0xFFFFB74D),
                fontSize = 10.sp
            )
        }
        voices.forEach { voice ->
            val isFixed = mimvoxActive && !mimvoxGenderEnabled &&
                mimvoxFixedVoice == voice.id
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (isFixed) NeonPurple.copy(alpha = 0.22f)
                        else Color.White.copy(alpha = 0.04f)
                    )
                    .border(
                        BorderStroke(
                            1.dp,
                            if (isFixed) NeonPurple else Color.White.copy(alpha = 0.08f)
                        ),
                        RoundedCornerShape(12.dp)
                    )
                    .clickable { onMimvoxFixedVoice(voice.id) }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = voice.name,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = if (isFixed) FontWeight.Bold else FontWeight.Normal
                        )
                        Text(
                            text = voice.id,
                            color = TextSecondary,
                            fontSize = 10.sp
                        )
                    }
                    val badges = buildList {
                        if (mimvoxFemaleVoice1 == voice.id) add("Nữ 1")
                        if (mimvoxFemaleVoice2 == voice.id) add("Nữ 2")
                        if (mimvoxMaleVoice == voice.id) add("Nam")
                        if (mimvoxFixedVoice == voice.id) add("Cố định")
                    }
                    if (badges.isNotEmpty()) {
                        Text(
                            text = badges.joinToString(" • "),
                            color = NeonCyan,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (isFixed) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Đang dùng",
                            tint = NeonCyan,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "FEMALE_1" to "Gán Nữ 1",
                        "FEMALE_2" to "Gán Nữ 2",
                        "MALE" to "Gán Nam"
                    ).forEach { (slot, label) ->
                        val selected = when (slot) {
                            "FEMALE_1" -> mimvoxFemaleVoice1 == voice.id
                            "FEMALE_2" -> mimvoxFemaleVoice2 == voice.id
                            else -> mimvoxMaleVoice == voice.id
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .background(
                                    if (selected) NeonCyan.copy(alpha = 0.28f)
                                    else Color.White.copy(alpha = 0.05f)
                                )
                                .border(
                                    BorderStroke(
                                        1.dp,
                                        if (selected) NeonCyan
                                        else Color.White.copy(alpha = 0.10f)
                                    ),
                                    RoundedCornerShape(9.dp)
                                )
                                .clickable { onMimvoxSlotVoice(slot, voice.id) }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = label,
                                color = if (selected) Color.White
                                else Color.White.copy(alpha = 0.85f),
                                fontSize = 10.sp,
                                fontWeight = if (selected) FontWeight.Bold
                                else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }
    }
}
