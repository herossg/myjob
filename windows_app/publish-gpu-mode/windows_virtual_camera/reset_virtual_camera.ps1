$ErrorActionPreference = "Continue"

function K {
    param([int[]]$CodePoints)
    return -join ($CodePoints | ForEach-Object { [string][char]$_ })
}

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$registrar = Join-Path $root "x64\Debug\PhoneWebcamRegistrar.exe"
$registerMachine = Join-Path $root "register_source_machine.ps1"
$unregisterUser = Join-Path $root "unregister_source_user.ps1"

Write-Host (K @(0x57,0x69,0x6E,0x64,0x6F,0x77,0x73,0x20,0xCE74,0xBA54,0xB77C,0x20,0xC571,0xACFC,0x20,0xAD00,0xB828,0x20,0xC11C,0xBE44,0xC2A4,0xB97C,0x20,0xC815,0xB9AC,0xD569,0xB2C8,0xB2E4,0x2E))

Get-Process WindowsCamera -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
Stop-Service FrameServer -Force -ErrorAction SilentlyContinue
Stop-Service FrameServerMonitor -Force -ErrorAction SilentlyContinue

if (Test-Path $registrar) {
    & $registrar remove-all
}

if (Test-Path $unregisterUser) {
    powershell -ExecutionPolicy Bypass -File $unregisterUser
}

powershell -ExecutionPolicy Bypass -File $registerMachine

if (Test-Path $registrar) {
    & $registrar register-system
}

Write-Host (K @(0xC644,0xB8CC,0xB418,0xC2B5,0xB2C8,0xB2E4,0x2E,0x20,0xC774,0xC81C,0x20,0x57,0x69,0x6E,0x64,0x6F,0x77,0x73,0x20,0xCE74,0xBA54,0xB77C,0x20,0xC571,0xC744,0x20,0xB2E4,0xC2DC,0x20,0xC5F4,0xC5B4,0xBCF4,0xC138,0xC694,0x2E))
