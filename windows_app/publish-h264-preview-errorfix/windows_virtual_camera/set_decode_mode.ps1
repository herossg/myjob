param(
    [ValidateSet("cpu", "gpu")]
    [string]$Mode = "cpu"
)

$ErrorActionPreference = "Stop"

$installDir = Join-Path $env:ProgramData "PhoneWebcam"
$modePath = Join-Path $installDir "decode_mode.txt"

New-Item -Path $installDir -ItemType Directory -Force | Out-Null
Set-Content -Path $modePath -Value $Mode -Encoding UTF8

if ($Mode -eq "gpu") {
    Write-Host "디코딩 모드: GPU 실험 모드"
    Write-Host "화면이 나오지 않으면 다음 명령으로 CPU 안정 모드로 되돌리세요:"
    Write-Host "powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\set_decode_mode.ps1 cpu"
} else {
    Write-Host "디코딩 모드: CPU 안정 모드"
}

Write-Host "적용하려면 MyCam/카메라 미리보기를 닫았다가 다시 여세요."
