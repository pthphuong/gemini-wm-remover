# Xóa WM Gemini (Android)

Ứng dụng Android xóa biểu tượng ngôi sao (watermark hiển thị) ở góc phải dưới của ảnh do Gemini tạo,
rồi **ghi đè lên chính file ảnh đó**. Thuật toán được chuyển nguyên vẹn từ `remove-gemini-watermark.js`
sang Java (kết quả trùng khớp từng điểm ảnh với bản JS trên ảnh thử).

> Watermark ẩn SynthID **không** bị xóa (giống bản JS).

## Cách lấy file APK (không cần cài Android Studio)

1. Tạo một repo mới trên GitHub (có thể để Private).
2. Đẩy toàn bộ thư mục này lên nhánh `main`:
   ```bash
   git init && git add . && git commit -m "Gemini watermark remover"
   git branch -M main
   git remote add origin https://github.com/<tai-khoan>/<ten-repo>.git
   git push -u origin main
   ```
   (Hoặc trên trang repo GitHub: **Add file → Upload files**, kéo thả toàn bộ nội dung thư mục, kể cả thư mục `.github`.)
3. Vào tab **Actions** của repo, đợi workflow **Build APK** chạy xong (khoảng 3–5 phút).
4. Vào mục **Releases → latest** và tải file `GeminiWatermarkRemover.apk` ngay trên điện thoại
   (hoặc tải trong mục *Artifacts* của lần chạy workflow).

## Cài lên Samsung Z Fold 7

1. Mở file APK vừa tải → Android hỏi *cho phép cài ứng dụng không rõ nguồn gốc* → bật cho trình duyệt / My Files.
2. Nếu Samsung **Auto Blocker** đang bật, vào *Cài đặt → Bảo mật và quyền riêng tư → Auto Blocker* và tắt tạm thời để cài.
3. Mở app **Xóa WM Gemini** → cấp quyền xem ảnh.

## Cách dùng

- **Trong app:** chạm để chọn một hoặc nhiều ảnh (bật *Chỉ hiện ảnh có tên Gemini_…* để lọc nhanh) → bấm **Xóa watermark**.
  App kiểm tra từng ảnh; chỉ ảnh **có** watermark mới được xử lý. Android hiện hộp thoại
  *"Cho phép Xóa WM Gemini sửa ảnh này?"* → bấm **Cho phép** → file gốc được ghi đè.
- **Từ Samsung Gallery:** chọn ảnh → **Chia sẻ** → **Xóa WM Gemini**. Nếu nguồn chia sẻ không cho ghi đè
  (vd. Google Photos), app lưu bản đã xóa vào `Pictures/GeminiClean`.

Ghi chú:
- Hỗ trợ JPG, PNG, WebP; ảnh được lưu lại đúng định dạng gốc (JPG/WebP chất lượng 95, PNG không mất dữ liệu).
- Với JPG, các thẻ EXIF chính (ngày chụp, hướng xoay, GPS…) được giữ lại; metadata khác bị bỏ như bản JS.
- Việc ghi đè **không hoàn tác được**. Hãy thử trên một bản sao trước nếu ảnh quan trọng.

## Build bằng Android Studio (tùy chọn)

Mở thư mục này trong Android Studio → *Build → Build APK(s)*, hoặc chạy `./gradlew assembleRelease`.
File ra ở `app/build/outputs/apk/release/app-release.apk` (đã ký sẵn bằng `app/signing.keystore`).

## Cấu trúc

- `app/src/main/java/com/geminiclean/app/WatermarkRemover.java`: thuật toán dò và xóa (Java thuần, port từ JS).
- `ImageCodec.java`: giải mã / mã hóa ảnh, giữ EXIF.
- `MainActivity.java`: lưới ảnh tự co giãn theo màn hình trong/ngoài của Fold, chọn ảnh, xin quyền, ghi đè.
- `.github/workflows/build-apk.yml`: build APK tự động trên GitHub.
