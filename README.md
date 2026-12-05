# NotiSync Dual — Đồng bộ Thông báo 2 Chiều Bảo mật (POCO X4 GT ↔ Xiaomi 15 Pro Nội địa)

Ứng dụng đồng bộ thông báo thời gian thực 2 chiều giữa **POCO X4 GT (HyperOS Global, Android 14)** và **Xiaomi 15 Pro (HyperOS 2 Nội địa CN, Android 15)** với mã hóa đầu cuối **AES-256-GCM (Zero-Knowledge)**, chống lặp vô hạn (Anti-Loop), chống nhân đôi thông báo (Deduplication 3 phút) và hàng đợi bù khi mất mạng (Offline Queue 24h).

---

## 1. Kiến trúc Hybrid Dual-Transport (Tối ưu riêng cho ROM Nội địa & Global)

* **WebSocket Keep-Alive (`SyncKeepAliveService` - `foregroundServiceType="specialUse"`):**
  * Duy trì kết nối thời gian thực (`< 300ms`) và tránh giới hạn 6 giờ của `dataSync` trên Android 15.
  * Giải quyết triệt để vấn đề **FCM bị đóng băng/trễ trên Xiaomi 15 Pro nội địa (China ROM)**.
* **FCM HTTP v1 Data-Only (`priority: "HIGH"`):**
  * Chạy song song để đánh thức **POCO X4 GT** ngay lập tức trong Deep Sleep (Doze Mode) kể cả khi socket tạm ngủ.
* **Offline Queue 2 chiều:**
  * Máy gửi lưu Outbox mã hóa trong **Room DB** + tự đẩy lại qua **WorkManager** / `ConnectivityManager.NetworkCallback`.
  * Server **Cloudflare Durable Object (SQLite)** giữ các gói tin chưa ACK tối đa 24h và tự động đổ bù theo đúng thứ tự ngay khi máy nhận tắt Chế độ máy bay.
* **Quét QR Offline không phụ thuộc GMS:**
  * Sử dụng **CameraX + ZXing** hoạt động 100% độc lập trên Xiaomi 15 Pro nội địa mà không cần Google Play Services / MLKit.

---

## 2. Triển khai Backend Cloudflare Worker (Chi phí \$0)

```bash
cd backend-worker
npm install
npx wrangler login
npx wrangler deploy
```

### (Tùy chọn) Bật kênh dự phòng FCM HTTP v1
Nếu bạn muốn bật thêm FCM đánh thức Doze cho POCO X4 GT:
1. Tạo project tại [Firebase Console](https://console.firebase.google.com/), thêm app Android `com.personal.notisync`, tải `google-services.json` bỏ vào `android-app/app/google-services.json` (tham khảo `google-services.json.example`).
2. Tạo Service Account Private Key JSON trong Firebase Console → Project Settings → Service Accounts, sau đó cấu hình secret trên Cloudflare:
```bash
cd backend-worker
npx wrangler secret put FCM_PROJECT_ID
npx wrangler secret put FCM_CLIENT_EMAIL
npx wrangler secret put FCM_PRIVATE_KEY
```
*(Nếu chưa cấu hình Firebase/FCM, ứng dụng vẫn build và chạy bình thường 100% qua kênh WebSocket Keep-Alive.)*

---

## 3. Build & Cài đặt APK lên 2 Điện thoại

### Build Debug APK (không cần keystore)
```bash
cd android-app
./gradlew assembleDebug
```
File APK đầu ra: `android-app/app/build/outputs/apk/debug/app-debug.apk`

### Build Release APK (cần tạo keystore riêng, vì `*.jks` không đẩy lên Git)
Tạo file `android-app/keystore/noti-sync-release.jks` (và `keystore.properties` nếu muốn tùy biến mật khẩu/alias), sau đó chạy:
```bash
cd android-app
./gradlew assembleRelease
```
File APK đầu ra: `android-app/app/build/outputs/apk/release/app-release.apk`

### Cài đặt qua ADB hoặc chép trực tiếp file APK
```bash
adb install -r android-app/app/build/outputs/apk/debug/app-debug.apk
```

---

## 4. Checklist Chống giết App trên 2 Máy Thực tế (Bắt buộc)

### A. Trên POCO X4 GT (HyperOS Global - Android 14)
1. **Cho phép Cài đặt bị hạn chế (Restricted Settings):** Mở *Cài đặt → Ứng dụng → NotiSync Dual* → Bấm dấu 3 chấm góc phải trên → **Cho phép cài đặt bị hạn chế**.
2. **Quyền đọc thông báo:** Mở tab **HyperOS** trong app → Bật **NotiSync Dual Listener**.
3. **Tự khởi chạy (Autostart):** Bật **Autostart**.
4. **Tiết kiệm pin (Battery Saver):** Chọn **Không hạn chế (No restrictions)**.
5. **Khóa đa nhiệm:** Vuốt mở Đa nhiệm → Nhấn giữ thẻ **NotiSync Dual** → Bấm biểu tượng **Ổ khóa 🔒**.

### B. Trên Xiaomi 15 Pro Nội địa (HyperOS 2 CN - Android 15)
1. Thực hiện đầy đủ 5 bước trên (trong ROM nội địa: *Quản lý ứng dụng / 应用管理 → Quyền khác / 其他权限* → Bật **Khởi chạy nền (Autostart / 自启动)**, **Hiển thị trên màn hình khóa (锁屏显示)** và **Cửa sổ pop-up nền (后台弹出界面)**).
2. Ở tab **Ghép đôi**, chọn preset **Mi 15 Pro CN** để bật chế độ heartbeat WebSocket 20 giây cho ROM nội địa.
3. Khóa ứng dụng trong Đa nhiệm và tắt tối ưu hóa pin (*无限制*).

---

## 5. Chạy Toàn bộ Mô phỏng & Kiểm thử Tự động (TC00 – TC08)

Trên Linux / macOS / GitHub Actions:
```bash
bash scripts/run_e2e_simulation.sh
```

Trên Windows PowerShell:
```powershell
powershell -ExecutionPolicy Bypass -File scripts/run_e2e_simulation.ps1
```
Lệnh này tự động chạy:
1. Typecheck & Vitest cho `backend-worker` (Durable Object + FCM RS256 JWT).
2. Khởi chạy `wrangler dev` cục bộ thật và mô phỏng 2 máy POCO X4 GT ↔ Xiaomi 15 Pro CN (`scripts/simulate_dual_phone.mjs`).
3. Chạy bộ kiểm thử Android Kotlin thật (Robolectric + Room + OkHttp + Ktor/Wrangler) cho toàn bộ **TC00–TC06**.
4. Build & xác minh chữ ký APK Release bằng `aapt2` và `apksigner`.
