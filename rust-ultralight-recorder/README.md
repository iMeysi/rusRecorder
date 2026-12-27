# RustRec v0.6 — Ultra-Low-Overhead Android Screen Recorder (Rust + Pure Android SDK)

نسخه پایدار v0.6 با موتور تک‌ترد همگام (Synchronous Zero-Copy) در Rust:
- حذف کامل `AMediaCodec_setAsyncNotifyCallback` برای رفع قطعی Deadlock هنگام توقف ضبط روی انکودرهای سخت‌افزاری اندروید
- اجرای کل چرخه `AMediaCodec` و `AMediaMuxer` روی یک ترد سبک ۱۲۸ کیلوبایتی با اولویت `nice +10` (هسته‌های کم‌مصرف LITTLE)
- بستن `AMediaMuxer_stop` پیش از `AMediaCodec_stop` برای تضمین کامل نوشتن هدر `moov` و پخش بدون خطای MP4
- اعتبارسنجی خودکار MP4 با بافر پویا در `cacheDir` و انتشار تمیز در گالری (`Movies/RustRec`)
