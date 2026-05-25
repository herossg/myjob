[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

Write-Host "Windows 移대찓???깆쓣 珥덇린?뷀빀?덈떎."
Write-Host "移대찓?????ㅼ젙怨?罹먯떆媛 珥덇린?붾맆 ???덉뒿?덈떎."

Get-Process WindowsCamera -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue

$cameraPackage = Get-AppxPackage Microsoft.WindowsCamera -ErrorAction SilentlyContinue
if ($null -eq $cameraPackage) {
    Write-Host "Microsoft.WindowsCamera ?⑦궎吏瑜?李얠쓣 ???놁뒿?덈떎."
    exit 1
}

if (Get-Command Reset-AppxPackage -ErrorAction SilentlyContinue) {
    $cameraPackage | Reset-AppxPackage
    Write-Host "Windows 移대찓???깆쓣 珥덇린?뷀뻽?듬땲??"
} else {
    Write-Host "??Windows 踰꾩쟾?먯꽌??Reset-AppxPackage 紐낅졊???ъ슜?????놁뒿?덈떎."
    Write-Host "?ㅼ젙 > ??> ?ㅼ튂????> 移대찓??> 怨좉툒 ?듭뀡 > 珥덇린?붾? ?ъ슜?섏꽭??"
    exit 1
}

Stop-Service FrameServer -ErrorAction SilentlyContinue
Stop-Service FrameServerMonitor -ErrorAction SilentlyContinue

Write-Host "?꾨즺?섏뿀?듬땲?? MyCam??耳???Windows 移대찓???깆쓣 ?ㅼ떆 ?ㅽ뻾?섏꽭??"
