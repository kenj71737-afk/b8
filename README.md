# DubLive — lồng tiếng live trong trình duyệt

DubLive v1.0.54 (`com.dublive.live`, versionCode 55) lấy **cấu trúc phần
trong trình duyệt của ALAD 1.2.47 (FIX67)** làm nền, theo chốt của user
ngày 15/12/2026. Chế độ ngoài app/phát ngay của ALAD không được đưa vào.

## Cấu trúc

- `MainActivity` + Compose `MainScreen`/`SettingsScreen`: cài đặt, bắt đầu/
  dừng lồng tiếng, xin quyền ghi âm/thông báo/Bluetooth rồi MediaProjection.
- `BrowserActivity`: WebView YouTube/web phim, thanh địa chỉ, seek, fullscreen
  trong app, JS trễ hình canvas + `DelayNode` tiếng gốc, WebAudio tap PCM.
- `AudioDubbingForegroundService`: điều phối phiên lồng tiếng.
  - `AudioCaptureManager`: WebAudio tap → AudioPlaybackCapture → mic fallback.
  - `SpeechSendGate` + `SpectralGate`: VAD, pre-roll, ngưỡng tự nới.
  - `DubLiveWebSocketManager`: một model `gemini-4-live-translate`, tắt dịch
    nguyên câu thì nói trọn mệnh đề, bật thì chờ hết câu.
  - `LatencyEma` + `LagTracker` + `LagLog`: đo segment-lag, trễ hình AUTO,
    log chẩn đoán chia sẻ được.
  - `AudioPlayerManager` + `BackgroundAudioPlayer` + `HeadphoneRouter`:
    giọng lồng, tiếng gốc trễ khi tap chết, pin tai nghe.
  - `OverlayWidgetService`: bong bóng phụ đề/điều khiển khi xem trình duyệt.
- `UserPreferencesRepository` (DataStore) + `DubbingSessionRepository`.

Không dùng alarm stream. Khi WebAudio tap chết và phải phát tiếng gốc trễ
qua kênh thông báo, app mute `STREAM_MUSIC` và dùng `USAGE_NOTIFICATION`
như ALAD FIX49.

## Phần riêng DubLive cũ

Hub PC, OCR phụ đề cháy cứng, file video ExoPlayer, phụ đề track và chuỗi
dịch Gemini → DeepSeek → Groq/dịch chuẩn **không có trong v1.0.54** vì xung
đột với cấu trúc một đường Gemini Live của ALAD. Lịch sử nguồn và APK
v1.0.53 (tag `v1.0.53-dublive`) được giữ nguyên để quay lại nếu cần.
Chi tiết: `PORT_ALAD_1.2.47_PLAN.md`.

## Key và cài đặt

Key Gemini 1/2 do user nhập trong Settings, chỉ lưu trên máy, không hardcode.
DubLive trước v1.0.54 không có khóa ký cố định nên lần chuyển từ v1.0.53
phải gỡ bản cũ, cài v1.0.54 và nhập lại key một lần. Từ v1.0.54, debug
keystore được ghim (`dublive-debug.jks`, khóa debug cho app sideload cá nhân,
không phải khóa release) để các bản sau cài đè giữ key/cài đặt.

## Build

GitHub Actions nhánh `dublive-v1`, tag `v1.0.54-dublive`. Giao Debug APK;
Release unsigned không dùng để cài. Xem `BUILD_NOTES.md`.
