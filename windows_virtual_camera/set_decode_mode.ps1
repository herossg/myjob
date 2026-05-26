param(
    [ValidateSet("cpu", "gpu", "gpu-direct")]
    [string]$Mode = "cpu"
)

$ErrorActionPreference = "Stop"

$installDir = Join-Path $env:ProgramData "PhoneWebcam"
$modePath = Join-Path $installDir "decode_mode.txt"

New-Item -Path $installDir -ItemType Directory -Force | Out-Null
Set-Content -Path $modePath -Value $Mode -Encoding UTF8

if ($Mode -eq "gpu") {
    Write-Host "디코드 모드: GPU 안정 모드"
    Write-Host "DXVA/D3D11 디코딩을 사용하지만, 가상 카메라에는 CPU NV12 버퍼로 전달합니다."
    Write-Host "문제가 있으면 다음 명령으로 CPU 안정 모드로 되돌리세요:"
    Write-Host "powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\set_decode_mode.ps1 cpu"
} elseif ($Mode -eq "gpu-direct") {
    Write-Host "디코드 모드: GPU Direct 실험 모드"
    Write-Host "DXGI Surface를 가상 카메라 샘플로 직접 전달하려고 시도합니다."
    Write-Host "체크무늬/검은 화면/앱 오류가 나오면 다음 명령으로 즉시 되돌리세요:"
    Write-Host "powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\set_decode_mode.ps1 gpu"
} else {
    Write-Host "디코드 모드: CPU 안정 모드"
}

Write-Host "적용하려면 MyCam/카메라 미리보기를 닫았다가 다시 여세요."
