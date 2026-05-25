$ErrorActionPreference = "Stop"

function K {
    param([int[]]$CodePoints)
    return -join ($CodePoints | ForEach-Object { [string][char]$_ })
}

$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (!$principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw (K @(0xC804,0xCCB4,0x20,0xC2DC,0xC2A4,0xD15C,0x20,0xB4F1,0xB85D,0xC740,0x20,0xAD00,0xB9AC,0xC790,0x20,0x50,0x6F,0x77,0x65,0x72,0x53,0x68,0x65,0x6C,0x6C,0xC5D0,0xC11C,0x20,0xC2E4,0xD589,0xD574,0xC57C,0x20,0xD569,0xB2C8,0xB2E4,0x2E))
}

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$sourceDll = Join-Path $root "x64\Debug\PhoneWebcamSource.dll"
if (!(Test-Path $sourceDll)) {
    throw "PhoneWebcamSource.dll not found: $sourceDll"
}

$installDir = Join-Path $env:ProgramData "PhoneWebcam"
$installedDll = Join-Path $installDir "PhoneWebcamSource.dll"

New-Item -Path $installDir -ItemType Directory -Force | Out-Null

$servicesToStop = @("FrameServer", "FrameServerMonitor")
foreach ($serviceName in $servicesToStop) {
    $service = Get-Service -Name $serviceName -ErrorAction SilentlyContinue
    if ($null -ne $service -and $service.Status -ne "Stopped") {
        Stop-Service -Name $serviceName -Force -ErrorAction SilentlyContinue
        $service.WaitForStatus("Stopped", [TimeSpan]::FromSeconds(5))
    }
}

try {
    Copy-Item -Path $sourceDll -Destination $installedDll -Force
} catch {
    Write-Host (K @(0xD30C,0xC77C,0xC744,0x20,0xBCF5,0xC0AC,0xD560,0x20,0xC218,0x20,0xC5C6,0xC2B5,0xB2C8,0xB2E4,0x2E))
    Write-Host (K @(0x57,0x69,0x6E,0x64,0x6F,0x77,0x73,0x20,0xCE74,0xBA54,0xB77C,0x20,0xC571,0xC744,0x20,0xB2EB,0xACE0,0x2C,0x20,0xC791,0xC5C5,0x20,0xAD00,0xB9AC,0xC790,0xC5D0,0xC11C,0x20,0x46,0x72,0x61,0x6D,0x65,0x53,0x65,0x72,0x76,0x65,0x72,0x20,0xD504,0xB85C,0xC138,0xC2A4,0xAC00,0x20,0xB0A8,0xC544,0x20,0xC788,0xB294,0xC9C0,0x20,0xD655,0xC778,0xD574,0xC8FC,0xC138,0xC694,0x2E))
    Write-Host "Stop-Service FrameServer -Force"
    Write-Host "Stop-Service FrameServerMonitor -Force"
    throw
}

# FrameServerMonitor runs as a Windows service, so keep the COM DLL in a
# service-readable location and grant explicit read/execute access.
& icacls $installDir /grant "*S-1-5-11:(OI)(CI)M" "*S-1-5-19:(OI)(CI)M" "*S-1-5-20:(OI)(CI)M" | Out-Null

$logFile = Join-Path $installDir "source.log"
if (Test-Path $logFile) {
    Remove-Item -Path $logFile -Force -ErrorAction SilentlyContinue
}

$clsid = "HKLM:\Software\Classes\CLSID\{8C58A8F1-17F1-4E91-8E4F-9A9D8A29F43B}"
$inproc = Join-Path $clsid "InprocServer32"
New-Item -Path $inproc -Force | Out-Null
Set-ItemProperty -Path $clsid -Name "(default)" -Value "Phone Webcam Media Source"
Set-ItemProperty -Path $inproc -Name "(default)" -Value $installedDll
Set-ItemProperty -Path $inproc -Name "ThreadingModel" -Value "Both"

Write-Host ((K @(0x50,0x68,0x6F,0x6E,0x65,0x57,0x65,0x62,0x63,0x61,0x6D,0x53,0x6F,0x75,0x72,0x63,0x65,0x2E,0x64,0x6C,0x6C,0xC744,0x20,0x48,0x4B,0x4C,0x4D,0xC5D0,0x20,0xB4F1,0xB85D,0xD588,0xC2B5,0xB2C8,0xB2E4,0x2E)) + " $installedDll")
