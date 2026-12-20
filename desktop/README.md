# نزّل Desktop

نسخة كمبيوتر محلية من «نزّل»، Windows أولًا. واجهة عربية، بلا حساب وبلا سيرفر، للتنزيل بواسطة `yt-dlp` وضغط فيديو من الجهاز بواسطة `FFmpeg`.

> نزّل وضغط فقط ما تملك حق تنزيله واستخدامه. لا توجد نسخة ويب؛ نسخة الويب العامة ستحتاج سيرفرًا وتكلفة ومخاطر إساءة استخدام.

## ما تفعله النسخة 0.1.0

- تنزيل فيديو واحد (لا قوائم تشغيل) بأفضل جودة أو حتى 1080p/720p/480p، أو صوت MP3.
- دمج الصوت والصورة عند الحاجة عبر FFmpeg، وحد أقصى 4GB للملف.
- ضغط فيديو محلي بجودة عالية/متوازنة/أصغر، ودقة أصلية أو حتى 1080p/720p/480p، أو حجم مستهدف تقريبي بالميجابايت.
- تقدم وإلغاء وسجل، وحفظ نسخة مضغوطة جديدة دون حذف الأصل أو الكتابة فوقه.
- رفض روابط الشبكة المحلية والخاصة وبيانات الدخول داخل الرابط، وتمرير الرابط والمسارات كوسائط منفصلة بلا Shell لمنع حقن الخيارات.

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
