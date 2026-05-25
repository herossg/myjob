[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$logPath = "C:\ProgramData\PhoneWebcam\ffmpeg-virtual-camera-test.log"
$outPath = "C:\ProgramData\PhoneWebcam\ffmpeg-virtual-camera-test.out"

Write-Host "Starting MyCam DirectShow test."

if (-not (Get-Command ffmpeg -ErrorAction SilentlyContinue)) {
    Write-Host "ffmpeg was not found. Install it with: winget install Gyan.FFmpeg"
    exit 1
}

Write-Host ""
Write-Host "[1/2] Device list"
$deviceLines = ffmpeg -hide_banner -list_devices true -f dshow -i dummy 2>&1
$deviceLines |
    Select-String -Pattern "MyCam|Alternative name|Error opening input file dummy" |
    ForEach-Object { Write-Host $_.Line }

$myCamLineIndex = -1
for ($i = 0; $i -lt $deviceLines.Count; $i++) {
    if ($deviceLines[$i] -match 'MyCam') {
        $myCamLineIndex = $i
        break
    }
}

$deviceName = 'MyCam (Windows 가상 카메라)'
if ($myCamLineIndex -ge 0 -and ($myCamLineIndex + 1) -lt $deviceLines.Count) {
    $nextLine = [string]$deviceLines[$myCamLineIndex + 1]
    if ($nextLine -match 'Alternative name "([^"]+)"') {
        $deviceName = $Matches[1]
    }
}

Write-Host ""
Write-Host "[2/2] Receiving frames for 3 seconds"
Remove-Item $logPath, $outPath -ErrorAction SilentlyContinue

$inputName = "video=$deviceName"
$process = Start-Process -FilePath ffmpeg `
    -ArgumentList @("-hide_banner", "-loglevel", "verbose", "-y", "-f", "dshow", "-video_size", "640x480", "-framerate", "30", "-i", $inputName, "-t", "3", "-an", "-f", "null", "NUL") `
    -RedirectStandardError $logPath `
    -RedirectStandardOutput $outPath `
    -PassThru `
    -WindowStyle Hidden

Wait-Process -Id $process.Id -Timeout 12 -ErrorAction SilentlyContinue
$process.Refresh()
if (-not $process.HasExited) {
    Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
    Write-Host "FAILED: ffmpeg did not finish within 12 seconds."
    Write-Host "Log: $logPath"
    exit 1
}

$logText = if (Test-Path $logPath) { Get-Content $logPath -Raw } else { "" }
$ok = ($logText -match 'Exiting with exit code 0') -and ($logText -match 'frames decoded|packets read|Output file')
if ($ok) {
    Write-Host "OK: MyCam frames were received successfully."
    ($logText -split "`r?`n") |
        Select-String -Pattern "Input stream|Output stream|frames decoded|packets read|frame=.*Lsize|decode errors" |
        ForEach-Object { Write-Host $_.Line }
    exit 0
}

Write-Host "FAILED: ffmpeg could not receive MyCam frames."
Write-Host "Log: $logPath"
exit 1
