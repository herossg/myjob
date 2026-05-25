$ErrorActionPreference = "Stop"

$adb = Get-Command adb -ErrorAction SilentlyContinue
if ($null -eq $adb) {
    $androidHome = $env:ANDROID_HOME
    if ([string]::IsNullOrWhiteSpace($androidHome)) {
        $androidHome = $env:ANDROID_SDK_ROOT
    }

    if (![string]::IsNullOrWhiteSpace($androidHome)) {
        $candidate = Join-Path $androidHome "platform-tools\adb.exe"
        if (Test-Path $candidate) {
            $adb = Get-Item $candidate
        }
    }
}

if ($null -eq $adb) {
    throw "adb was not found. Install Android Studio platform-tools or add adb.exe to PATH."
}

& $adb.Source devices
& $adb.Source forward tcp:8080 tcp:8080

Write-Host ""
Write-Host "USB forwarding is ready."
Write-Host "Use this URL in the PC app:"
Write-Host "http://127.0.0.1:8080/h264"
