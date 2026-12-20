param(
    [string]$Destination = (Join-Path $PSScriptRoot "tools")
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
New-Item -ItemType Directory -Force -Path $Destination | Out-Null
$work = Join-Path ([System.IO.Path]::GetTempPath()) ("nazzel-tools-" + [guid]::NewGuid())
New-Item -ItemType Directory -Force -Path $work | Out-Null

try {
    # yt-dlp: إصدار مثبت من المستودع الرسمي، مع التحقق من SHA-256 المنشور.
    $ytVersion = "2026.12.12"
    $ytBase = "https://github.com/yt-dlp/yt-dlp/releases/download/$ytVersion"
    $ytExe = Join-Path $work "yt-dlp.exe"
    $ytSums = Join-Path $work "SHA2-256SUMS"
    Invoke-WebRequest "$ytBase/yt-dlp.exe" -OutFile $ytExe
    Invoke-WebRequest "$ytBase/SHA2-256SUMS" -OutFile $ytSums
    $expected = ((Get-Content $ytSums | Where-Object { $_ -match '\s\*?yt-dlp\.exe$' } | Select-Object -First 1) -split '\s+')[0].ToLowerInvariant()
    $actual = (Get-FileHash $ytExe -Algorithm SHA256).Hash.ToLowerInvariant()
    if (-not $expected -or $actual -ne $expected) { throw "فشل التحقق من بصمة yt-dlp.exe" }
    Copy-Item $ytExe (Join-Path $Destination "yt-dlp.exe") -Force

    # FFmpeg: نسخة essentials من gyan.dev، وهي إحدى الجهتين اللتين يشير إليهما ffmpeg.org لويندوز.
    $ffmpegZip = Join-Path $work "ffmpeg-release-essentials.zip"
    $ffmpegSha = Join-Path $work "ffmpeg-release-essentials.zip.sha256"
    Invoke-WebRequest "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip" -OutFile $ffmpegZip
    Invoke-WebRequest "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip.sha256" -OutFile $ffmpegSha
    $expectedFfmpeg = ((Get-Content $ffmpegSha -Raw).Trim() -split '\s+')[0].ToLowerInvariant()
    $actualFfmpeg = (Get-FileHash $ffmpegZip -Algorithm SHA256).Hash.ToLowerInvariant()
    if (-not $expectedFfmpeg -or $actualFfmpeg -ne $expectedFfmpeg) { throw "فشل التحقق من بصمة FFmpeg" }

    $extract = Join-Path $work "ffmpeg"
    Expand-Archive $ffmpegZip -DestinationPath $extract -Force
    $ffmpegExe = Get-ChildItem $extract -Recurse -Filter "ffmpeg.exe" | Select-Object -First 1
    $ffprobeExe = Get-ChildItem $extract -Recurse -Filter "ffprobe.exe" | Select-Object -First 1
    if (-not $ffmpegExe -or -not $ffprobeExe) { throw "حزمة FFmpeg لا تحتوي ffmpeg.exe وffprobe.exe" }
    Copy-Item $ffmpegExe.FullName (Join-Path $Destination "ffmpeg.exe") -Force
    Copy-Item $ffprobeExe.FullName (Join-Path $Destination "ffprobe.exe") -Force

    $license = Get-ChildItem $extract -Recurse -Filter "LICENSE*" | Select-Object -First 1
    if ($license) { Copy-Item $license.FullName (Join-Path $Destination "FFMPEG-LICENSE.txt") -Force }
    $readme = Get-ChildItem $extract -Recurse -Filter "README.txt" | Select-Object -First 1
    if ($readme) { Copy-Item $readme.FullName (Join-Path $Destination "FFMPEG-README.txt") -Force }

    Write-Host "تم تثبيت yt-dlp وFFmpeg والتحقق من بصماتهما في: $Destination"
}
finally {
    Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
}
