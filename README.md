# WWGTR Emoji

تطبيق أندرويد لفهم وتغيير إيموجي هواتف **تكنو / Transsion (HiOS/XOS)** عن طريق **Shizuku**،
مع **سجل عمليات كامل** يسجّل كل أمر يُنفَّذ ومخرجاته ورمز الخروج والوقت — حتى نفهم بالضبط كيف
يتغيّر الإيموجي على الجهاز.

An Android app that uses **Shizuku** to inspect and change the emoji font on
**Tecno / Transsion (HiOS/XOS)** phones, with a **full operation log** of every
command, its output and exit code — so you can see exactly how the device's emoji
system behaves.

## شنو يسوي / What it does

1. **Shizuku** — يطلب صلاحية Shizuku ويربط عامل (worker) يشتغل بصلاحية `shell` (uid 2000) أو
   `root` (uid 0) حسب طريقة تشغيل Shizuku. كل الأوامر تمرّ من هنا وتنسجّل.
2. **Diagnostics** — مسح للقراءة فقط: مكان ملفات الإيموجي (`NotoColorEmoji.ttf` …)، إعدادات
   الخطوط، خدمة الخطوط القابلة للتحديث (Android 12+)، حِزَم الثيم/الخط الخاصة بـTranssion، وهل
   قسم `/system` قابل للكتابة.
3. **رفع ملف إيموجي** — اختَر ملف `.ttf` من الجهاز.
4. **طرق التطبيق**:
   - **Updatable font (بدون روت، Android 12+):** `cmd font update`. غالباً يُرفَض على أجهزة OEM
     لأن `FontManager` يطلب توقيعاً موقّعاً من الشركة — والرفض نفسه جزء من الفهم، ويظهر بالسجل.
   - **استبدال خط النظام (يحتاج روت):** ياخذ نسخة احتياطية ثم يستبدل ملف الإيموجي في `/system`
     (أو `/product`). يشتغل فقط إذا Shizuku مشغّل كـ**روت**.
   - **Restore** — يرجّع النسخة الأصلية من النسخة الاحتياطية.
   - **Reboot** — إعادة تشغيل لتطبيق التغيير.
5. **Log** — تشوف كل شي، تصدّره كملف نصّي، أو تمسحه.

## المحدوديات (بصراحة) / Honest limits

- بصلاحية **shell** (Shizuku عبر ADB/تصحيح لاسلكي): ما يكدر يكتب على `/system`، فالاستبدال الكامل
  **ما يشتغل**. تكدر تسوي التشخيص وتجرّب `cmd font update` (الغالب يُرفَض).
- الاستبدال الكامل للإيموجي يحتاج **روت** (شغّل Shizuku كروت). التطبيق ياخذ نسخة احتياطية قبل أي
  تعديل حتى تكدر ترجّع.
- إذا اسم ملف الإيموجي على جهازك مختلف، راجع مخرجات **Diagnostics** وبلّغني أضيفه.

## التثبيت والتحديث / Install & update

- كل بناء يُوقَّع بـ**نفس المفتاح** (`keystore.jks` داخل المستودع) و`versionCode` **تصاعدي** من رقم
  تشغيل الـCI. يعني التحديثات تنثبت **فوق النسخة القديمة بدون حذف**.
- APK الجاهز ينزل من صفحة **Releases** بالمستودع (أحدث إصدار = Latest).

## البناء / Build

البناء يصير تلقائياً على GitHub Actions عند كل `push` إلى `main`، أو يدوياً من تبويب Actions
(`Build APK` → Run workflow). النتيجة: Release فيه الـAPK + Artifact.

محلياً (إذا عندك Android SDK):

```bash
./gradlew :app:assembleRelease
# الناتج: app/build/outputs/apk/release/app-release.apk
```

## التقنية / Stack

Kotlin · Jetpack Compose (Material 3) · Shizuku API 13 · AIDL user-service · AGP 8.5.2 · Gradle 8.7.

> ملاحظة أمان: `keystore.jks` مرفوع داخل المستودع عمداً حتى يكون التوقيع ثابتاً وبناء CI بدون أسرار.
> هذا مناسب لتطبيق شخصي؛ إذا تريد تحمي المفتاح، خلّي المستودع خاص (private).
