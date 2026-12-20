$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
if (-not (Test-Path "tools\yt-dlp.exe") -or -not (Test-Path "tools\ffmpeg.exe")) {
    & ".\install-tools.ps1"
}
python ".\nazzel_desktop.py"
