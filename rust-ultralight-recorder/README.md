# RustRec — Ultra-Low-Overhead Android Screen Recorder (Rust + Pure Android SDK)

یک رکوردر صفحه نمایش فوق‌سبک اندروید با هسته **Rust (Zero-Copy + Async NDK)** و پوسته اندروید **بدون هیچ کتابخانه خارجی** (بدون AndroidX، بدون Material، بدون Compose و بدون WebView).

## ویژگی‌های بهینه‌سازی رم و CPU
- **Zero-Copy Hardware Pipeline**: اتصال مستقیم `VirtualDisplay` به `AMediaCodec_createInputSurface` بدون کپی فریم روی CPU.
- **کاملاً Async (رویدادمحور)**: استفاده از `AMediaCodec_setAsyncNotifyCallback` (حذف ترد اضافه و حذف Polling؛ مصرف CPU نزدیک به ۰٪ هنگام ثابت بودن تصویر).
- **اجرا روی هسته‌های کم‌مصرف (LITTLE Cores)**: تنظیم `setpriority(nice +10)` روی ترد کالبک انکودر تا مزاحم اجرای بازی نشود.
- **Fallback هوشمند انکودر**: در صورت ناسازگاری VPU گوشی با کلیدهای پیشرفته یا HEVC، به‌طور خودکار به تنظیمات استاندارد و H.264 برمی‌گردد تا هیچ‌وقت کرش نکند.
- **حجم باینری ناچیز**: صفر وابستگی در `Cargo.toml` (~۲۵ تا ۳۵ کیلوبایت فایل `.so`) و صفر وابستگی در `build.gradle.kts`.
- **فرایند ایزوله `:rec` و بسته شدن خودکار UI**: پس از شروع ضبط، Activity فوراً با `finishAndRemoveTask()` بسته می‌شود تا تنها سرویس سبک `:rec` (~۱۲–۱۸ مگابایت PSS) در رم بماند.
- **پشتیبانی کامل از اندروید ۹ تا ۱۵ (API 28–35)**، ذخیره مستقیم در گالری (`Movies/RustRec`) و دکمه **Quick Settings Tile**.

---

## روش ۱: ساخت خودکار APK بدون نصب Android Studio (با GitHub Actions — ساده‌ترین روش)
1. این پوشه را در یک مخزن جدید روی GitHub آپلود (Push) کنید.
2. وارد تب **Actions** در مخزن شوید و اجرای ورک‌فلوی **Build RustRec APK** را ببینید (حدود ۲ تا ۳ دقیقه طول می‌کشد).
3. پس از اتمام، فایل آماده نصب **`RustRec-arm64-release-apk`** را از بخش **Artifacts** دانلود و مستقیم روی گوشی نصب کنید.

## روش ۲: ساخت روی سیستم خودتان (ویندوز / لینوکس / مک)
پیش‌نیازها: `Rust` + `cargo-ndk` + `Android SDK/NDK` + `JDK 17` + `Gradle 8.10+`

```bash
rustup target add aarch64-linux-android
cargo install cargo-ndk
export ANDROID_NDK_HOME=/path/to/android-sdk/ndk/27.2.12479018
chmod +x build.sh
./build.sh
```

خروجی نهایی در این مسیر ساخته می‌شود:
`android-app/app/build/outputs/apk/release/app-release.apk`

## اندازه‌گیری واقعی رم و CPU هنگام ضبط
```bash
adb shell dumpsys meminfo -s com.rustrec:rec
adb shell top -H -p $(adb shell pidof com.rustrec:rec)
```
