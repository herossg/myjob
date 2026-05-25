$ErrorActionPreference = "Stop"

function K {
    param([int[]]$CodePoints)
    return -join ($CodePoints | ForEach-Object { [string][char]$_ })
}

$outDir = Join-Path $env:ProgramData "PhoneWebcam"
$snapshot = Join-Path $outDir "snapshot-test.jpg"
New-Item -Path $outDir -ItemType Directory -Force | Out-Null

try {
    Invoke-WebRequest -Uri "http://127.0.0.1:8080/snapshot.jpg" -OutFile $snapshot -TimeoutSec 5 | Out-Null
} catch {
    Write-Host (K @(0xD3F0,0x20,0xCE74,0xBA54,0xB77C,0x20,0xC2A4,0xD2B8,0xB9BC,0xC5D0,0x20,0xC811,0xC18D,0xD560,0x20,0xC218,0x20,0xC5C6,0xC2B5,0xB2C8,0xB2E4,0x2E))
    Write-Host "확인: Android 앱 실행, USB 연결, adb forward tcp:8080 tcp:8080"
    throw
}

$bytes = [System.IO.File]::ReadAllBytes($snapshot)
if ($bytes.Length -lt 4 -or $bytes[0] -ne 0xff -or $bytes[1] -ne 0xd8) {
    throw "snapshot.jpg response is not a JPEG file."
}

Write-Host ((K @(0xD3F0,0x20,0xCE74,0xBA54,0xB77C,0x20,0xC2A4,0xD2B8,0xB9BC,0x20,0xC811,0xC18D,0x20,0xC131,0xACF5,0x3A,0x20)) + $snapshot)
