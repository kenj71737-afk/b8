# Kế hoạch port cấu trúc ALAD 1.2.47 → DubLive v1.0.54

Ngày chốt: 15/12/2026. User chốt: “Làm y như phần trong trình duyệt APK alad”, “Cấu trúc lấy y như alad”, rồi “Build luôn đi”.

## Nguồn đã định vị

- ALAD thật: `~/workspace/alad-fix47-github`, `com.alad.app`, versionCode 52, versionName 1.2.47 (FIX67). Thư mục `~/workspace/alad-fix57-perfect` local là bản cũ 1.2.36, không dùng.
- DubLive hiện tại: `~/workspace/dub-live-moi`, `com.dublive.live`, versionCode 54, versionName 1.0.53, tag `v1.0.53-dublive` giữ nguyên làm đường revert.
- Chỉ lấy phần **trong trình duyệt** của ALAD. Chế độ ngoài app/phát ngay ngoài phạm vi, không đưa vào DubLive v1.0.54.
- Không hồi sinh FIX58 (giọng theo giới tính) hay Mimvox FIX59–60. Không hardcode key. Không dùng `USAGE_ALARM`/`STREAM_ALARM`.

## Cấu trúc ALAD trong trình duyệt được lấy làm nền

```text
MainActivity (Compose)
  ├─ MainScreen / MainViewModel
  ├─ SettingsScreen / SettingsViewModel
  └─ xin RECORD_AUDIO + POST_NOTIFICATIONS + BLUETOOTH_CONNECT
     → xin MediaProjection → AudioDubbingForegroundService

BrowserActivity (WebView)
  ├─ thanh địa chỉ, back, seek video, fullscreen trong app
  ├─ JS trễ hình canvas ring + DelayNode tiếng gốc
  ├─ WebAudio tap PCM 16 kHz qua BrowserAudioBridge
  └─ AUTO/THỦ CÔNG độ trễ 3–20 s (AUTO có thể xuống 1,5 s)

AudioDubbingForegroundService
  ├─ AudioCaptureManager: WebAudio tap → AudioPlaybackCapture → mic fallback
  ├─ SpeechSendGate + SpectralGate: VAD, pre-roll, ngưỡng tự nới, phrase onset
  ├─ ALADWebSocketManager: một model gemini-4-live-translate, prompt mệnh đề/
  │  nguyên câu, transcription vào/ra, PendingAudioQueue
  ├─ RotationPolicy/watchdog: xoay key 5 phút lúc yên, ép 6 phút,
  │  stall output/transcription, idle cùng key, failover có giới hạn
  ├─ LatencyEma + LagTracker + LagLog: segment-lag, seed cap 3 s,
  │  sample cap 8 s, margin 1 s, bước D tối đa 750 ms, deadband 250 ms
  ├─ AudioPlayerManager: giọng Live 24 kHz, hold chunk đầu một lần,
  │  AGC/limiter, tốc độ 0,75–1,35×, HeadphoneRouter
  ├─ BackgroundAudioPlayer + DelayedAudioQueue + VoiceFilterDsp:
  │  tiếng gốc trễ khi tap chết, lọc giọng gốc khi cần
  └─ OverlayWidgetService: bong bóng điều khiển + phụ đề trong lúc xem trình duyệt

UserPreferencesRepository (DataStore) + DubbingSessionRepository (StateFlow)
```

Đổi package/namespace sang `com.dublive.live`, tên hiển thị DubLive, versionName 1.0.54, versionCode 55. Tên module/lớp giữ theo ALAD để cấu trúc không bị vá chắp lên kiến trúc DubLive cũ; `ALADWebSocketManager` đổi tên thành `DubLiveWebSocketManager` và theme `ALADTheme` đổi thành `DubLiveTheme` chỉ để tránh lẫn sản phẩm.

## So sánh ngắn

| Hạng mục | ALAD 1.2.47 trong trình duyệt | DubLive 1.0.53 |
|---|---|---|
| Cấu trúc | BrowserActivity + service + core/audio/network/util + DataStore + Compose | MainActivity WebView + DubbingService nguyên khối + Prefs SharedPreferences + XML UI |
| Vào dịch | Một combo `gemini-4-live-translate`; audio chờ setup được xếp hàng/drain | 3 model × 2 key × retry; combo im lặng có thể chờ watchdog ~15–20 s |
| Câu/mệnh đề | Tắt nguyên câu = trọn mệnh đề một hơi (FIX66); bật = chờ hết câu | Tắt nguyên câu = cụm ngắn; pipeline chữ chờ hết lượt VAD |
| VAD | Span 150 ms, pre-roll ~500 ms, đóng 450 ms, ngưỡng tự nới sống qua reconnect | Mở 80 ms, pre-roll 500 ms, đóng 700 ms, ngưỡng cố định theo Settings |
| Đồng bộ | Segment-lag EMA, D bước ≤750 ms, hold chunk đầu một lần | Tracker lát/marker/tx phức tạp, D seed 5 s, hold từng burst, valve/stretch |
| Giọng | Gemini speech-to-speech, giọng cố định/persona, AGC/limiter, tai nghe pin | Live + Google TTS/Edge TTS tùy pipeline, voice picker/rate/pitch |
| Chẩn đoán | Lag log chia sẻ được, heartbeat, SUMMARY median/p90 | HUD diagnostics sâu nhưng không xuất log phiên |
| Riêng DubLive | Không có | Hub PC, OCR, phụ đề track, file ExoPlayer, DeepSeek/Groq, dịch chuẩn |

## Quyết định giữ/bỏ phần riêng DubLive trong v1.0.54

Nguyên tắc user/parent đã chốt: cấu trúc ALAD thắng khi xung đột; không âm thầm xóa, lịch sử ở tag v1.0.53 vẫn còn.

| Phần DubLive | v1.0.54 | Lý do/hệ quả |
|---|---|---|
| Hub PC | **Tắt/bỏ khỏi bản này** | Cần pipeline segment HTTP + Edge TTS + hàng chờ riêng, phá cấu trúc Live một đường của ALAD; Hồng Quả qua Hub PC tạm mất, quay lại v1.0.53 nếu cần |
| OCR phụ đề cháy cứng | **Tắt/bỏ khỏi bản này** | Cần MediaProjection chụp hình + ML Kit + vùng chọn + pipeline chữ/TTS; xung đột service ALAD; phụ đề cháy cứng không còn đường OCR |
| File video ExoPlayer | **Tắt/bỏ khỏi bản này** | ALAD không có local player; giữ sẽ thêm Activity/player/tap riêng và đường đồng bộ thứ hai |
| Chuỗi Gemini → DeepSeek → Groq, dịch chuẩn/ép Groq | **Tắt/bỏ khỏi bản này** | ALAD chỉ một đường Gemini Live; chuỗi chữ tuần tự là một nguyên nhân vào dịch chậm |
| Phụ đề track YouTube/Bilibili | **Tắt/bỏ khỏi bản này** | Pipeline chữ/TTS riêng, không thuộc cấu trúc ALAD |
| Google TTS picker/rate/pitch | **Bỏ** | Thay bằng giọng cố định/persona + tốc độ giọng của ALAD |
| HUD diagnostics DubLive | **Thay** | Dùng status/diagnostics + lag log của ALAD; số chính khi thử máy là lệch hình/môi khớp và thời gian giọng đầu |
| Icon/tên/package/version DubLive | **Giữ** | `com.dublive.live`, DubLive, v1.0.54/versionCode 55 |

Các phần bị bỏ không bị xóa khỏi lịch sử: tag `v1.0.53-dublive` và APK v1.0.53 giữ nguyên để revert. Muốn đưa Hub PC/OCR/file trở lại sau này phải làm như module phụ quanh lõi ALAD và kiểm chứng riêng, không trộn vào bản port cấu trúc đầu tiên.

## Package, chữ ký và key đã nhập

- Giữ package `com.dublive.live` và tăng versionCode 54 → 55.
- Kiểm chứng thực tế: DubLive **không có khóa ký cố định** trong `app/build.gradle.kts`; mỗi build CI trước đây dùng debug keystore ngẫu nhiên của runner. Cert v1.0.53 là `9222559039c321b296efb140aa907f5d4a2e5d538acc1ddde4c81d02b513e9b9`, khác các bản trước. Vì vậy không tồn tại “khóa DubLive cũ” để giữ và không thể cài đè v1.0.54 lên v1.0.53 mà giữ dữ liệu bằng bất kỳ khóa nào còn trong tay.
- ALAD ghim `alad-debug.jks` từ FIX61, cert `f09e70e8d35e256c31309b6bc5e2f21ba39df22836838ec147ab30a0afd6a557`, nên các bản ALAD cài đè giữ key.
- Cách làm cho DubLive: ghim cùng cơ chế debug keystore cố định (file `dublive-debug.jks`) để **từ v1.0.54 trở đi** cài đè giữ key/cài đặt. Lần chuyển v1.0.53 → v1.0.54 vẫn phải gỡ bản cũ rồi cài mới và nhập lại key Gemini một lần; phải báo rõ cho user trước khi cài. Đây là khóa debug cho app sideload cá nhân, không phải khóa release; repo công khai nên không dùng cho phát hành thương mại.
- Cài đặt chuyển từ SharedPreferences `dublive_prefs` sang DataStore theo ALAD. Thêm import một lần từ `dublive_prefs` nếu dữ liệu còn tồn tại (key Gemini 1/2, nguyên câu, âm lượng) để không mất key trong trường hợp dữ liệu được giữ; không ghi key vào log.

## Thứ tự triển khai và cổng kiểm chứng

1. **Port cấu trúc lõi**: copy module ALAD trong trình duyệt, đổi package/tên/version, bỏ external/catch-up/phát ngay, bỏ dead code TVB/Mimvox/neural TTS, giữ overlay chỉ cho điều khiển/phụ đề khi xem trình duyệt.
   - Cổng: grep không còn external mode/catch-up/immediate/FIX58/Mimvox/`USAGE_ALARM`; manifest chỉ còn Browser/Main/TransparentCapture + service/overlay/FileProvider.
2. **Cài đặt + import key cũ**: DataStore ALAD, import một lần từ `dublive_prefs`, không hardcode key.
   - Cổng: mở Settings thấy key đã import nếu dữ liệu cũ còn; lag log không chứa key.
3. **Build GitHub Actions** nhánh `dublive-v1`, tag `v1.0.54-dublive`, tối đa 3 lần build; tải Debug APK bằng `gh.py download-artifact`.
   - Cổng: aapt2 package/version đúng; MD5 ghi lại; dex có dấu vết BrowserActivity/SpeechSendGate/LatencyEma/LagLog/gemini-4-live-translate và không có Hub/OCR/ExoPlayer/external.
4. **Thử máy thật là verdict**: mở YouTube/web phim trong trình duyệt DubLive, bật lồng tiếng, đo thời gian tới giọng đầu; xem 3–5 phút thoại dày giữa phiên; lệch hình/môi khớp là số chính (mục tiêu gần khớp, p90 khoảng <1 s nếu đo được), không tối ưu cuối-burst p90 thay cho lệch hình; thử công tắc dịch nguyên câu bật/tắt; nghe giọng có ngắt/méo/mất câu không; chụp diagnostics/dòng “Âm thanh: …” và gửi lag log nếu lệch.
   - Nếu máy thật bác bỏ: revert về v1.0.53, nêu rõ Hub PC/OCR/file quay lại nhưng điểm vào dịch chậm của kiến trúc cũ cũng quay lại.

## Rủi ro chính

- Đây là thay đổi cấu trúc lớn, không phải vá nhỏ: giao diện/luồng bấm/cài đặt sẽ giống ALAD, các tính năng riêng DubLive nêu trên tạm mất ở v1.0.54.
- MediaProjection được xin mỗi lần bắt đầu như ALAD; site DRM/CORS có thể làm mất WebAudio tap/trễ hình và phải fallback capture/mic.
- Khi tap chết, ALAD dùng delayed background + kênh thông báo và mute `STREAM_MUSIC`; không dùng alarm stream, nhưng hành vi volume hệ thống khác DubLive cũ và phải thử trên máy thật/tai nghe.
- Emulator/CI chỉ chứng minh build/cài/mở; đồng bộ môi, tốc độ giọng đầu và chất giọng chỉ máy iQOO của user quyết định.
