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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.data.repository.UserPreferencesRepository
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
 * All voices here are preset Gemini voices rendered on the
 * phone by the Live session; none of them depends on a PC
 * (unlike the offline Mimvox voices). Choosing a fixed voice
 * applies immediately (the service reconnects with it); the
 * auto row re-enables gender-matched switching; the Nữ 1 / Nữ 2
 * / Nam rows change the auto assignments.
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
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .width(320.dp)
            .heightIn(max = 560.dp)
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
                    text = "Giọng Gemini",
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
            text = if (isRunning) {
                "Đang đọc bằng: ${voiceDisplayName(activeVoice)} — chọn giọng khác là đổi ngay."
            } else {
                "Giọng chạy trên điện thoại, máy tính tắt vẫn lồng tiếng bình thường."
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
                        if (genderEnabled) {
                            listOf(NeonCyan.copy(alpha = 0.25f), NeonBlue.copy(alpha = 0.15f))
                        } else {
                            listOf(Color.White.copy(alpha = 0.04f), Color.White.copy(alpha = 0.02f))
                        }
                    )
                )
                .border(
                    BorderStroke(1.dp, if (genderEnabled) NeonCyan else Color.White.copy(alpha = 0.08f)),
                    RoundedCornerShape(14.dp)
                )
                .clickable { onAuto() }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Tự động theo giới tính",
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
                checked = genderEnabled,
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
            val isActive = isRunning && activeVoice == voiceId
            val isPicked = !genderEnabled && fixedVoice == voiceId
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
