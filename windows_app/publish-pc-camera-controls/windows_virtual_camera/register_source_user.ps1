$ErrorActionPreference = "Stop"

function K {
    param([int[]]$CodePoints)
    return -join ($CodePoints | ForEach-Object { [string][char]$_ })
}

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$dll = Join-Path $root "x64\Debug\PhoneWebcamSource.dll"

if (!(Test-Path $dll)) {
    throw "PhoneWebcamSource.dll not found. Run .\build_debug.ps1 first."
}

$clsid = "HKCU:\Software\Classes\CLSID\{8C58A8F1-17F1-4E91-8E4F-9A9D8A29F43B}"
$inproc = Join-Path $clsid "InprocServer32"
New-Item -Path $inproc -Force | Out-Null
Set-ItemProperty -Path $clsid -Name "(default)" -Value "Phone Webcam Media Source"
Set-ItemProperty -Path $inproc -Name "(default)" -Value $dll
Set-ItemProperty -Path $inproc -Name "ThreadingModel" -Value "Both"

Write-Host (K @(0x50,0x68,0x6F,0x6E,0x65,0x57,0x65,0x62,0x63,0x61,0x6D,0x53,0x6F,0x75,0x72,0x63,0x65,0x2E,0x64,0x6C,0x6C,0xC744,0x20,0xD604,0xC7AC,0x20,0xC0AC,0xC6A9,0xC790,0x28,0x48,0x4B,0x43,0x55,0x29,0xC5D0,0x20,0xB4F1,0xB85D,0xD588,0xC2B5,0xB2C8,0xB2E4,0x2E))
