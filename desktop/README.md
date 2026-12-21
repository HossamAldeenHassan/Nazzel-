# نزّل Desktop

نسخة كمبيوتر محلية من «نزّل»، Windows أولًا. واجهة عربية، بلا حساب وبلا سيرفر، للتنزيل بواسطة `yt-dlp` وضغط فيديو من الجهاز بواسطة `FFmpeg`.

> نزّل وضغط فقط ما تملك حق تنزيله واستخدامه. لا توجد نسخة ويب؛ نسخة الويب العامة ستحتاج سيرفرًا وتكلفة ومخاطر إساءة استخدام.

## ما تفعله النسخة 0.1.7

- تقدير حجم الضغط يتحدث فورًا عند تغيير الجودة أو الدقة أو وضع السرعة أو الحجم المستهدف، مع شرح واضح لفرق سريع/متوازن/أصغر حجم وحلقة واحدة مقابل حلقتين معًا.
- واجهة عربية بخطوات مرقمة مع ضبط RTL/Bidi للأسعار والجودات (`720p`/`360p`/`MP3`) ومنع قص الشريط الجانبي وشريط الحالة والسجل على شاشات اللابتوب (125%/150% DPI).
- تنزيل رابط أو مجموعة روابط مرة واحدة، وقوائم تشغيل بنطاق محدد (مثل `1-10`)، مع تخطي المكرر وصورة مصغرة وترجمة `ar,en` (ولو YouTube عمل حظر مؤقت `429` على الترجمة، يعيد البرنامج تنزيل الفيديو بدون ترجمة تلقائيًا مع تنبيه واضح).
- تقصير أسماء الملفات (`%(title).80B` / `70B`) لتفادي خطأ `MAX_PATH` على ويندوز مع تعليقات تليجرام الطويلة.
- ضغط فيديو محلي أو مجموعة حلقات أو مجلد بمجلدات فرعية مع الحفاظ على بنيتها، مع فحص كارت الشاشة وحساب الحجم المتوقع في الخلفية بدون تجميد الواجهة، وتشغيل `FFmpeg` بأولوية `Below Normal` على ويندوز ليبقى اللابتوب خفيفًا.
- إيقاف مؤقت واستكمال حقيقيين (`NtSuspendProcess`/`NtResumeProcess`) مع حساب الوقت المنقضي بدقة، وإلغاء بتأكيد يحذف الملف الجزئي بعد إغلاق `FFmpeg` دون المساس بالأصل.
- مراقبة مجلد اختيارية للضغط التلقائي بعد استقرار حجم الملف الجديد (الأصل لا يُلمس ولا يُعاد ضغط الناتج).
- البناء والنشر يعملان تلقائيًا عبر `.github/workflows/build-desktop.yml` على `windows-latest` في GitHub Releases.

## التشغيل من المصدر على Windows

المتطلبات: Windows 10/11 بنسخة 64-bit وPython 3.11 أو أحدث من python.org مع تفعيل `py launcher` أو إضافة Python إلى PATH.

افتح PowerShell داخل مجلد `desktop` ثم:

```powershell
powershell -ExecutionPolicy Bypass -File .\run-from-source.ps1
```

أول مرة سيشغّل `install-tools.ps1` لتنزيل `yt-dlp.exe` الرسمي المثبت الإصدار وFFmpeg essentials من gyan.dev، والتحقق من SHA-256 لكل منهما، ووضعهما في `tools\`. بعدها تفتح الواجهة.

لو أردت تثبيت الأدوات فقط:

```powershell
powershell -ExecutionPolicy Bypass -File .\install-tools.ps1
```

## بناء ملف EXE على Windows

من PowerShell داخل مجلد `desktop`:

```powershell
powershell -ExecutionPolicy Bypass -File .\build-windows.ps1 -InstallTools
```

الناتج:

```text
desktop\dist\NazzelDesktop-Windows\
  NazzelDesktop.exe
  tools\yt-dlp.exe
  tools\ffmpeg.exe
  tools\ffprobe.exe
  install-tools.ps1
  README.md
  THIRD_PARTY_NOTICES.md
```

شغّل `NazzelDesktop.exe` من داخل هذا المجلد حتى يجد مجلد `tools`. البناء يستخدم PyInstaller 6.22.3 المثبت الإصدار داخل بيئة افتراضية محلية `.venv-build`.

## البناء على GitHub Actions

ملف `github-workflow-build-desktop.yml` قالب جاهز، لكنه ليس مفعّلًا من داخل مجلد `desktop`. لتفعيله يدويًا:

1. افتح مستودع `HossamAldeenHassan/Nazzel-` على GitHub.
2. أنشئ الملف `.github/workflows/build-desktop.yml` بنفسك.
3. الصق فيه محتوى `desktop/github-workflow-build-desktop.yml` كاملًا.
4. اعمل Commit، ثم افتح تبويب Actions واختر `Build Nazzel Desktop`.
5. نزّل Artifact باسم `nazzel-desktop-windows` وجرّب `NazzelDesktop.exe` على Windows.

لا تنشر Tag أو Release قبل تجربة حسام الحقيقية: فتح البرنامج، تنزيل رابط يملك حقه، وضغط فيديو محلي، والتأكد من الحجم قبل/بعد.

## حدود صريحة

- لم يُبنَ EXE داخل بيئة Linux الحالية؛ PyInstaller يبني لنظام التشغيل الذي يعمل عليه، لذلك إثبات Windows يحتاج Windows أو GitHub Actions Windows.
- الحجم المستهدف تقريبي لأنه ترميز بمرور واحد وحساب من المدة؛ قد يختلف الناتج قليلًا.
- فحص الرابط يرفض العناوين الخاصة الحرفية وlocalhost، لكن إعادة التوجيه وDNS قد تصل لعناوين داخلية في شبكات خاصة؛ لا تستخدمه داخل شبكة حساسة دون ضوابط شبكة.
- تحديث yt-dlp لا يحدث تلقائيًا داخل البرنامج؛ أعد تشغيل `install-tools.ps1` بعد مراجعة الإصدار المثبت فيه.
- فيديو تيليجرام العام الأكبر من حد معاينة الويب (حوالي 20MB)، أو المرفق كـDocument، أو المحمي/الخاص، قد لا يعرض رابط تنزيل عامًا. نزّله من تطبيق تيليجرام نفسه ثم اضغطه محليًا من تبويب «ضغط فيديو».
