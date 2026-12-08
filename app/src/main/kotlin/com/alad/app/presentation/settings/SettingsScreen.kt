package com.alad.app.presentation.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.alad.app.R
import com.alad.app.core.mimvox.MimvoxClient
import com.alad.app.data.repository.UserPreferencesRepository
import com.alad.app.ui.theme.*
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(viewModel: SettingsViewModel, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val apiKey by viewModel.userApiKey.collectAsState()
    // FIX27: second Gemini key + which key is active.
    val geminiApiKey2 by viewModel.geminiApiKey2.collectAsState()
    val geminiActiveKey by viewModel.geminiActiveKey.collectAsState()
    val selectedVoice by viewModel.voicePersona.collectAsState()
    // FIX51: fixed dub voice (preset Gemini voice).
    val selectedDubVoice by viewModel.dubVoice.collectAsState()
    // FIX58: gender-matched dub voices.
    val genderVoiceEnabled by viewModel.genderVoiceEnabled.collectAsState()
    val femaleVoice1 by viewModel.femaleVoice1.collectAsState()
    val femaleVoice2 by viewModel.femaleVoice2.collectAsState()
    val maleVoice by viewModel.maleVoice.collectAsState()
    // FIX59: Mimvox mode + hub address.
    val voiceMode by viewModel.voiceMode.collectAsState()
    val hubBaseUrl by viewModel.hubBaseUrl.collectAsState()
    val mimvoxGenderEnabled by viewModel.mimvoxGenderEnabled.collectAsState()
    val mimvoxFemaleVoice1 by viewModel.mimvoxFemaleVoice1.collectAsState()
    val mimvoxFemaleVoice2 by viewModel.mimvoxFemaleVoice2.collectAsState()
    val mimvoxMaleVoice by viewModel.mimvoxMaleVoice.collectAsState()
    val mimvoxFixedVoice by viewModel.mimvoxFixedVoice.collectAsState()
    val mimvoxAutoFallback by viewModel.mimvoxAutoFallback.collectAsState()
    val mimvoxMaxLagMinutes by viewModel.mimvoxMaxLagMinutes.collectAsState()
    val selectedMode by viewModel.dubbingMode.collectAsState()
    val showDualSubtitles by viewModel.showDualSubtitles.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    var apiKeyVisible by remember { mutableStateOf(false) }
    var apiKey2Visible by remember { mutableStateOf(false) }

    AmbientBackground {
        Scaffold(
            topBar = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GlassIconButton(
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        onClick = onBack,
                        tint = Color.White
                    )

                    Spacer(modifier = Modifier.width(16.dp))

                    Text(
                        text = stringResource(R.string.settings),
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    )
                }
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            containerColor = Color.Transparent
        ) { paddingValues ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                // 1. API Key Configuration
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    borderColor = NeonCyan,
                    borderAlpha = 0.25f
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(NeonCyan.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Key,
                                    contentDescription = null,
                                    tint = NeonCyan,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Column {
                                Text(
                                    text = stringResource(R.string.gemini_api_key),
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    fontSize = 16.sp
                                )
                                Text(
                                    text = "Google AI Studio Live API",
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        Text(
                            text = "Key Gemini 1",
                            color = TextSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = viewModel::updateApiKey,
                            placeholder = { Text("AIzaSy...", color = TextSecondary.copy(alpha = 0.6f)) },
                            visualTransformation = if (apiKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = Color(0x25FFFFFF),
                                unfocusedContainerColor = Color(0x12FFFFFF),
                                focusedBorderColor = NeonCyan,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f),
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            ),
                            trailingIcon = {
                                IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                                    Icon(
                                        imageVector = if (apiKeyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = if (apiKeyVisible) stringResource(R.string.hide) else stringResource(R.string.show),
                                        tint = if (apiKeyVisible) NeonCyan else TextSecondary
                                    )
                                }
                            }
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        // FIX27: second Gemini key (another Google account).
                        // When the active key runs out of free quota, the app
                        // switches to the other key and reconnects by itself.
                        Text(
                            text = "Key Gemini 2 (dự phòng — tài khoản Google khác)",
                            color = TextSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        OutlinedTextField(
                            value = geminiApiKey2,
                            onValueChange = viewModel::updateGeminiApiKey2,
                            placeholder = { Text("AIzaSy...", color = TextSecondary.copy(alpha = 0.6f)) },
                            visualTransformation = if (apiKey2Visible) VisualTransformation.None else PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = Color(0x25FFFFFF),
                                unfocusedContainerColor = Color(0x12FFFFFF),
                                focusedBorderColor = NeonCyan,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f),
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            ),
                            trailingIcon = {
                                IconButton(onClick = { apiKey2Visible = !apiKey2Visible }) {
                                    Icon(
                                        imageVector = if (apiKey2Visible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = if (apiKey2Visible) stringResource(R.string.hide) else stringResource(R.string.show),
                                        tint = if (apiKey2Visible) NeonCyan else TextSecondary
                                    )
                                }
                            }
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = if (apiKey.isBlank() && geminiApiKey2.isBlank()) {
                                "Chưa có key — nhập Key 1 để bắt đầu."
                            } else if (geminiApiKey2.isBlank()) {
                                "Đang dùng: Key 1 (chưa có key dự phòng)"
                            } else {
                                "Đang dùng: Key ${geminiActiveKey + 1} — hết hạn mức sẽ tự chuyển sang Key ${2 - geminiActiveKey}"
                            },
                            color = NeonCyan,
                            fontSize = 12.sp
                        )

                        Spacer(modifier = Modifier.height(16.dp))

                        Text(
                            text = stringResource(R.string.api_key_guide),
                            color = TextSecondary,
                            fontSize = 13.sp,
                            lineHeight = 20.sp
                        )

                        Spacer(modifier = Modifier.height(16.dp))

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(
                                            NeonCyan.copy(alpha = 0.15f),
                                            NeonPurple.copy(alpha = 0.15f)
                                        )
                                    )
                                )
                                .border(
                                    BorderStroke(
                                        1.dp,
                                        Brush.horizontalGradient(
                                            listOf(
                                                NeonCyan.copy(alpha = 0.4f),
                                                NeonPurple.copy(alpha = 0.4f)
                                            )
                                        )
                                    ),
                                    shape = RoundedCornerShape(14.dp)
                                )
                                .clickable {
                                    uriHandler.openUri("https://aistudio.google.com/app/apikey")
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.get_api_key),
                                    color = NeonCyan,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )

                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = NeonCyan,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }

                // FIX51: Fixed Dub Voice Selection Card — one preset
                // Gemini voice for the whole session, sent as
                // speech_config in the Live setup (see
                // ALADWebSocketManager). Applies from the next
                // dubbing session. While a fixed voice is on, every
                // character shares it and the persona filter in card
                // 2 below has no effect; "Giữ giọng diễn viên gốc"
                // (empty id) sends no speech_config and mirrors each
                // speaker again. Voice ids are the Voices API ids,
                // verified 05/12/2026 — Fenrir/Puck/Kore/Leda are NOT
                // in the prebuilt list and are deliberately absent.
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    borderColor = NeonCyan,
                    borderAlpha = 0.25f
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(NeonCyan.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Mic,
                                    contentDescription = null,
                                    tint = NeonCyan,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Column {
                                Text(
                                    text = stringResource(R.string.dub_voice),
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    fontSize = 16.sp
                                )
                                Text(
                                    text = stringResource(R.string.dub_voice_desc),
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Text(
                            text = stringResource(R.string.dub_voice_hint),
                            color = TextSecondary,
                            fontSize = 12.sp
                        )

                        Spacer(modifier = Modifier.height(16.dp))

                        // FIX58: gender-matched voices. The app
                        // listens to the original speaker's pitch:
                        // female -> female voice (two different
                        // women -> two different female voices),
                        // male -> male voice. Preset Gemini
                        // voices run on the phone; no PC needed.
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Giọng theo giới tính người nói",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                                Text(
                                    text = "Nữ → giọng nữ, 2 nữ khác nhau → 2 giọng nữ, nam → giọng nam. Đổi người nói có thể nối lại phiên ngắn. Máy tính tắt vẫn dùng được.",
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = genderVoiceEnabled,
                                onCheckedChange = { viewModel.updateGenderVoiceEnabled(it) },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = NeonCyan,
                                    uncheckedThumbColor = Color.Gray,
                                    uncheckedTrackColor = Color.White.copy(alpha = 0.1f)
                                )
                            )
                        }
                        if (genderVoiceEnabled && selectedDubVoice.isEmpty()) {
                            Text(
                                text = "Đang chọn \"Giữ giọng diễn viên gốc\" nên giọng theo giới tính chưa chạy — chọn một giọng cố định bên dưới để bật.",
                                color = NeonCyan,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        listOf(
                            Triple("Nữ 1", femaleVoice1, UserPreferencesRepository.FEMALE_DUB_VOICES),
                            Triple("Nữ 2", femaleVoice2, UserPreferencesRepository.FEMALE_DUB_VOICES),
                            Triple("Nam", maleVoice, UserPreferencesRepository.MALE_DUB_VOICES)
                        ).forEach { (title, selected, voices) ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = title,
                                    color = NeonCyan,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    modifier = Modifier.width(44.dp)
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
                                                .clickable {
                                                    when (title) {
                                                        "Nữ 1" -> viewModel.updateFemaleVoice1(voiceId)
                                                        "Nữ 2" -> viewModel.updateFemaleVoice2(voiceId)
                                                        else -> viewModel.updateMaleVoice(voiceId)
                                                    }
                                                }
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

                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Giọng cố định (khi tắt giọng theo giới tính)",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        val dubVoices = UserPreferencesRepository.AVAILABLE_DUB_VOICES.map { (voiceId, badge) ->
                            Triple(voiceId, stringResource(
                                when (voiceId) {
                                    "charon" -> R.string.dub_charon
                                    "algenib" -> R.string.dub_algenib
                                    "alnilam" -> R.string.dub_alnilam
                                    "aoede" -> R.string.dub_aoede
                                    "achernar" -> R.string.dub_achernar
                                    "callirrhoe" -> R.string.dub_callirrhoe
                                    else -> R.string.dub_actor_voice
                                }
                            ), badge)
                        }

                        dubVoices.forEach { (voiceId, voiceLabel, badge) ->
                            val isSelected = selectedDubVoice == voiceId
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (isSelected) {
                                            Brush.horizontalGradient(
                                                listOf(NeonCyan.copy(alpha = 0.25f), NeonBlue.copy(alpha = 0.15f))
                                            )
                                        } else {
                                            Brush.horizontalGradient(
                                                listOf(Color.White.copy(alpha = 0.04f), Color.White.copy(alpha = 0.02f))
                                            )
                                        }
                                    )
                                    .border(
                                        BorderStroke(
                                            1.dp,
                                            if (isSelected) NeonCyan else Color.White.copy(alpha = 0.08f)
                                        ),
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                    .clickable { viewModel.updateDubVoice(voiceId) }
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = voiceLabel,
                                            color = if (isSelected) Color.White else Color.White.copy(alpha = 0.85f),
                                            fontSize = 14.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                        )
                                    }
                                    Text(
                                        text = badge,
                                        color = if (isSelected) NeonCyan else TextSecondary,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }
                    }
                }


                Spacer(modifier = Modifier.height(16.dp))

                // FIX59: Mimvox voice on the PC. Gemini still
                // translates; Mimvox (through the hub bridge on
                // the home LAN) speaks instead, minutes behind
                // the picture. The hub address lives here; voice
                // assignment lives in the "Giọng lồng tiếng"
                // picker (main screen + floating pill), which
                // lists the real voices from the hub.
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    borderColor = NeonPurple,
                    borderAlpha = 0.30f
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(NeonPurple.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.RecordVoiceOver,
                                    contentDescription = null,
                                    tint = NeonPurple,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Giọng Mimvox (máy tính)",
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    fontSize = 16.sp
                                )
                                Text(
                                    text = "Gemini dịch, Mimvox trên máy tính đọc — trễ hàng phút",
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Máy tính đọc chậm (câu 5 giây chờ khoảng 1–1,5 phút) nên giọng Mimvox " +
                                "luôn trễ hàng phút so với hình; phụ đề vẫn hiện ngay. App tự gộp câu " +
                                "đang chờ và chỉ bỏ câu cũ nhất khi trễ ước tính vượt trần bạn chọn " +
                                "(mặc định 10 phút). Máy tính tắt " +
                                "hoặc Mimvox chưa bật API nội bộ thì không có giọng Mimvox — chuyển về " +
                                "giọng Gemini bằng nút Giọng ở màn hình chính / pill nổi.",
                            color = TextSecondary,
                            fontSize = 12.sp
                        )

                        Spacer(modifier = Modifier.height(14.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Dùng giọng Mimvox",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                                Text(
                                    text = if (voiceMode == UserPreferencesRepository.VOICE_MODE_MIMVOX)
                                        "Đang dùng giọng Mimvox trên máy tính"
                                    else
                                        "Đang dùng giọng Gemini trên điện thoại",
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = voiceMode == UserPreferencesRepository.VOICE_MODE_MIMVOX,
                                onCheckedChange = { enabled ->
                                    viewModel.updateVoiceMode(
                                        if (enabled) UserPreferencesRepository.VOICE_MODE_MIMVOX
                                        else UserPreferencesRepository.VOICE_MODE_GEMINI
                                    )
                                },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = NeonPurple,
                                    uncheckedThumbColor = Color.Gray,
                                    uncheckedTrackColor = Color.White.copy(alpha = 0.1f)
                                )
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Địa chỉ hub trên máy tính",
                            color = TextSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = hubBaseUrl,
                            onValueChange = viewModel::updateHubBaseUrl,
                            placeholder = {
                                Text(
                                    UserPreferencesRepository.DEFAULT_HUB_BASE_URL,
                                    color = TextSecondary.copy(alpha = 0.6f)
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = Color(0x25FFFFFF),
                                unfocusedContainerColor = Color(0x12FFFFFF),
                                focusedBorderColor = NeonPurple,
                                unfocusedBorderColor = Color.White.copy(alpha = 0.15f),
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            )
                        )
                        val hubUrlError = MimvoxClient.validateHubUrl(hubBaseUrl)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = hubUrlError
                                ?: "Địa chỉ hợp lệ. Nếu máy tính đổi IP trong mạng nhà, sửa lại ở đây — không cần cài lại app.",
                            color = if (hubUrlError != null) Color(0xFFFFB74D) else NeonCyan,
                            fontSize = 11.sp
                        )

                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = "Trần trễ giọng Mimvox: $mimvoxMaxLagMinutes phút",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        Text(
                            text = "Trần cao hơn thì giữ nhiều câu chờ đọc hơn, giọng dày hơn nhưng xa hình hơn.",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            UserPreferencesRepository.MIMVOX_MAX_LAG_OPTIONS.forEach { minutes ->
                                val selected = minutes == mimvoxMaxLagMinutes
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(10.dp))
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
                                            RoundedCornerShape(10.dp)
                                        )
                                        .clickable {
                                            viewModel.updateMimvoxMaxLagMinutes(minutes)
                                        }
                                        .padding(vertical = 7.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "$minutes phút",
                                        color = if (selected) Color.White
                                        else Color.White.copy(alpha = 0.85f),
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.Bold
                                        else FontWeight.Normal
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (mimvoxGenderEnabled)
                                "Gán giọng theo giới tính: Nữ 1 $mimvoxFemaleVoice1 • Nữ 2 $mimvoxFemaleVoice2 • Nam $mimvoxMaleVoice"
                            else
                                "Giọng Mimvox cố định cho mọi người nói: $mimvoxFixedVoice",
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                        Text(
                            text = "Đổi gán giọng trong bảng Giọng lồng tiếng (màn hình chính hoặc pill nổi) — danh sách giọng lấy thật từ máy tính.",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )

                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Tự chuyển về giọng Gemini khi Mimvox lỗi",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                                Text(
                                    text = "Mặc định tắt: giọng không tự đổi, app chỉ báo lỗi và chờ bạn bấm chuyển.",
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = mimvoxAutoFallback,
                                onCheckedChange = { viewModel.updateMimvoxAutoFallback(it) },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = Color.White,
                                    checkedTrackColor = NeonPurple,
                                    uncheckedThumbColor = Color.Gray,
                                    uncheckedTrackColor = Color.White.copy(alpha = 0.1f)
                                )
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))

                // 2. AI Voice Persona Selection Card
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    borderColor = NeonPurple,
                    borderAlpha = 0.25f
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(NeonPurple.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.RecordVoiceOver,
                                    contentDescription = null,
                                    tint = NeonPurple,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Column {
                                Text(
                                    text = stringResource(R.string.voice_persona),
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    fontSize = 16.sp
                                )
                                Text(
                                    text = stringResource(R.string.voice_persona_desc),
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        val voices = listOf(
                            Triple("Puck", stringResource(R.string.voice_puck), "Energetic"),
                            Triple("Charon", stringResource(R.string.voice_charon), "Deep"),
                            Triple("Aoede", stringResource(R.string.voice_aoede), "Melodic"),
                            Triple("Fenrir", stringResource(R.string.voice_fenrir), "Authoritative"),
                            Triple("Kore", stringResource(R.string.voice_kore), "Calm")
                        )

                        voices.forEach { (voiceId, voiceLabel, badge) ->
                            val isSelected = selectedVoice == voiceId
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (isSelected) {
                                            Brush.horizontalGradient(
                                                listOf(NeonPurple.copy(alpha = 0.25f), NeonBlue.copy(alpha = 0.15f))
                                            )
                                        } else {
                                            Brush.horizontalGradient(
                                                listOf(Color.White.copy(alpha = 0.04f), Color.White.copy(alpha = 0.02f))
                                            )
                                        }
                                    )
                                    .border(
                                        BorderStroke(
                                            1.dp,
                                            if (isSelected) NeonPurple else Color.White.copy(alpha = 0.08f)
                                        ),
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                    .clickable { viewModel.updateVoicePersona(voiceId) }
                                    .padding(horizontal = 14.dp, vertical = 10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = voiceLabel,
                                            color = if (isSelected) Color.White else Color.White.copy(alpha = 0.85f),
                                            fontSize = 14.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                        )
                                    }

                                    if (isSelected) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(NeonPurple.copy(alpha = 0.3f))
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = badge.uppercase(),
                                                color = NeonCyan,
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 4. Dual Subtitles Option Card
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    borderColor = NeonCyan,
                    borderAlpha = 0.20f,
                    onClick = { viewModel.updateShowDualSubtitles(!showDualSubtitles) }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.dual_subtitles),
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                fontSize = 15.sp
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.dual_subtitles_desc),
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                        }

                        Switch(
                            checked = showDualSubtitles,
                            onCheckedChange = { viewModel.updateShowDualSubtitles(it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = NeonCyan,
                                uncheckedThumbColor = Color.Gray,
                                uncheckedTrackColor = Color.White.copy(alpha = 0.1f)
                            )
                        )
                    }
                }

                // 5. Dubbing Mode Card
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    borderColor = NeonBlue,
                    borderAlpha = 0.25f
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(NeonBlue.copy(alpha = 0.15f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Tune,
                                    contentDescription = null,
                                    tint = NeonBlue,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(12.dp))

                            Column {
                                Text(
                                    text = stringResource(R.string.dubbing_mode),
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    fontSize = 16.sp
                                )
                                Text(
                                    text = "Choose audio, subtitles, or both",
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        val modes = listOf(
                            Triple(UserPreferencesRepository.MODE_HYBRID, stringResource(R.string.mode_hybrid), Icons.Default.GraphicEq),
                            Triple(UserPreferencesRepository.MODE_AUDIO_ONLY, stringResource(R.string.mode_audio_only), Icons.AutoMirrored.Filled.VolumeUp),
                            Triple(UserPreferencesRepository.MODE_SUBTITLE_ONLY, stringResource(R.string.mode_subtitle_only), Icons.Default.Subtitles)
                        )

                        modes.forEach { (modeId, modeLabel, icon) ->
                            val isSelected = selectedMode == modeId
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (isSelected) {
                                            Brush.horizontalGradient(
                                                listOf(NeonBlue.copy(alpha = 0.25f), NeonCyan.copy(alpha = 0.15f))
                                            )
                                        } else {
                                            Brush.horizontalGradient(
                                                listOf(Color.White.copy(alpha = 0.04f), Color.White.copy(alpha = 0.02f))
                                            )
                                        }
                                    )
                                    .border(
                                        BorderStroke(
                                            1.dp,
                                            if (isSelected) NeonCyan else Color.White.copy(alpha = 0.08f)
                                        ),
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                    .clickable { viewModel.updateDubbingMode(modeId) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = if (isSelected) NeonCyan else TextSecondary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = modeLabel,
                                        color = if (isSelected) Color.White else Color.White.copy(alpha = 0.85f),
                                        fontSize = 14.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (isSelected) {
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = null,
                                            tint = NeonCyan,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Save Settings Button
                val interactionSource = remember { MutableInteractionSource() }
                val isPressed by interactionSource.collectIsPressedAsState()
                val scale by animateFloatAsState(
                    targetValue = if (isPressed) 0.98f else 1.0f,
                    label = "save_btn_scale"
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp)
                        .scale(scale)
                        .clip(RoundedCornerShape(18.dp))
                        .background(
                            Brush.horizontalGradient(
                                listOf(NeonCyan, NeonBlue, NeonViolet)
                            )
                        )
                        .border(
                            BorderStroke(1.dp, Color.White.copy(alpha = 0.4f)),
                            shape = RoundedCornerShape(18.dp)
                        )
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = {
                                viewModel.saveSettings()
                                val savedMessage = context.getString(R.string.settings_saved)
                                scope.launch {
                                    try {
                                        snackbarHostState.showSnackbar(savedMessage)
                                    } catch (e: Exception) {
                                        android.util.Log.e("SettingsScreen", "Failed to display snackbar", e)
                                    }
                                }
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Save,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = stringResource(R.string.save_settings),
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White,
                            fontSize = 16.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))
            }
        }
    }
}
