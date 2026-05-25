$ErrorActionPreference = "Stop"

function K {
    param([int[]]$CodePoints)
    return -join ($CodePoints | ForEach-Object { [string][char]$_ })
}

function Say {
    param([string]$Text)
    Write-Host $Text
}

$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
$isAdmin = $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
$clsid = "{8C58A8F1-17F1-4E91-8E4F-9A9D8A29F43B}"
$hklmPath = "HKLM:\Software\Classes\CLSID\$clsid\InprocServer32"
$hkcuPath = "HKCU:\Software\Classes\CLSID\$clsid\InprocServer32"
$cameraConsentPath = "HKCU:\Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\webcam"
$desktopConsentPath = "HKCU:\Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\webcam\NonPackaged"
$machineCameraConsentPath = "HKLM:\Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\webcam"
$policyCameraPath = "HKLM:\Software\Policies\Microsoft\Camera"

$adminLabel = K @(0xAD00,0xB9AC,0xC790,0x20,0xAD8C,0xD55C,0x20,0xC2E4,0xD589,0x20,0xC5EC,0xBD80)
$hklmLabel = "HKLM COM " + (K @(0xB4F1,0xB85D))
$hkcuLabel = "HKCU COM " + (K @(0xB4F1,0xB85D))
$missing = K @(0xC5C6,0xC74C)
$cameraValueLabel = K @(0xCE74,0xBA54,0xB77C,0x20,0xAD8C,0xD55C,0x20,0xAC12)
$machineCameraValueLabel = K @(0xC2DC,0xC2A4,0xD15C,0x20,0xCE74,0xBA54,0xB77C,0x20,0xAD8C,0xD55C,0x20,0xAC12)
$policyLabel = K @(0xCE74,0xBA54,0xB77C,0x20,0xC815,0xCC45)
$desktopStoreLabel = K @(0xB370,0xC2A4,0xD06C,0xD1B1,0x20,0xC571,0x20,0xCE74,0xBA54,0xB77C,0x20,0xAD8C,0xD55C,0x20,0xC800,0xC7A5,0xC18C)
$exists = K @(0xC788,0xC74C)
$notFound = K @(0xCC3E,0xC744,0x20,0xC218,0x20,0xC5C6,0xC74C)

Say "$adminLabel`: $isAdmin"

if (Test-Path $hklmPath) {
    $item = Get-ItemProperty $hklmPath
    Say "$hklmLabel`: $($item.'(default)')"
} else {
    Say "$hklmLabel`: $missing"
}

if (Test-Path $hkcuPath) {
    $item = Get-ItemProperty $hkcuPath
    Say "$hkcuLabel`: $($item.'(default)')"
} else {
    Say "$hkcuLabel`: $missing"
}

if (Test-Path $cameraConsentPath) {
    $item = Get-ItemProperty $cameraConsentPath
    Say "$cameraValueLabel`: $($item.Value)"
} else {
    Say "$cameraValueLabel`: $notFound"
}

if (Test-Path $machineCameraConsentPath) {
    $item = Get-ItemProperty $machineCameraConsentPath
    Say "$machineCameraValueLabel`: $($item.Value)"
} else {
    Say "$machineCameraValueLabel`: $notFound"
}

if (Test-Path $policyCameraPath) {
    $item = Get-ItemProperty $policyCameraPath
    Say "$policyLabel`: $($item | Out-String)"
} else {
    Say "$policyLabel`: $notFound"
}

if (Test-Path $desktopConsentPath) {
    Say "$desktopStoreLabel`: $exists"
} else {
    Say "$desktopStoreLabel`: $notFound"
}

Say ""
Say ((K @(0xD544,0xC694,0xD55C,0x20,0x57,0x69,0x6E,0x64,0x6F,0x77,0x73,0x20,0xC124,0xC815)) + ":")
Say ("  " + (K @(0xC124,0xC815,0x20,0x3E,0x20,0xAC1C,0xC778,0xC815,0xBCF4,0x20,0xBC0F,0x20,0xBCF4,0xC548,0x20,0x3E,0x20,0xCE74,0xBA54,0xB77C)))
Say ("  - " + (K @(0xCE74,0xBA54,0xB77C,0x20,0xC561,0xC138,0xC2A4)) + ": " + (K @(0xCF2C)))
Say ("  - " + (K @(0xC571,0xC5D0,0xC11C,0x20,0xCE74,0xBA54,0xB77C,0xC5D0,0x20,0xC561,0xC138,0xC2A4,0xD558,0xB3C4,0xB85D,0x20,0xD5C8,0xC6A9)) + ": " + (K @(0xCF2C)))
Say ("  - " + (K @(0xB370,0xC2A4,0xD06C,0xD1B1,0x20,0xC571,0xC5D0,0xC11C,0x20,0xCE74,0xBA54,0xB77C,0xC5D0,0x20,0xC561,0xC138,0xC2A4,0xD558,0xB3C4,0xB85D,0x20,0xD5C8,0xC6A9)) + ": " + (K @(0xCF2C)))
