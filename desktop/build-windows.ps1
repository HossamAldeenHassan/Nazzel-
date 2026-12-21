param(
    [switch]$InstallTools,
    [string]$Python = "python"
)

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

$venv = Join-Path $PSScriptRoot ".venv-build"
if (-not (Test-Path (Join-Path $venv "Scripts\python.exe"))) {
    & $Python -m venv $venv
}
$venvPython = Join-Path $venv "Scripts\python.exe"

& $venvPython -m pip install --upgrade pip
& $venvPython -m pip install "pyinstaller==6.22.3" "customtkinter==5.2.2"
& $venvPython -m unittest -v test_nazzel_desktop.py
if ($LASTEXITCODE -ne 0) { throw "فشلت الاختبارات" }

& $venvPython -m PyInstaller `
    --noconfirm `
    --clean `
    --onefile `
    --windowed `
    --collect-all customtkinter `
    --name "NazzelDesktop" `
    "nazzel_desktop.py"
if ($LASTEXITCODE -ne 0) { throw "فشل بناء NazzelDesktop.exe" }

$package = Join-Path $PSScriptRoot "dist\NazzelDesktop-Windows"
if (Test-Path $package) { Remove-Item $package -Recurse -Force }
New-Item -ItemType Directory -Force -Path $package | Out-Null
Copy-Item "dist\NazzelDesktop.exe" $package
Copy-Item "install-tools.ps1", "README.md", "THIRD_PARTY_NOTICES.md" $package

if ($InstallTools) {
    & (Join-Path $PSScriptRoot "install-tools.ps1") -Destination (Join-Path $package "tools")
}

Write-Host "الحزمة جاهزة في: $package"
Write-Host "شغّل NazzelDesktop.exe من داخل الحزمة. لا تنشر Release قبل تجربة حسام على ويندوز."
