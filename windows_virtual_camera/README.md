# Windows 네이티브 가상 카메라

목표는 최종 제품에서 Python 수신 앱을 제거하고, Android 폰 카메라를 Windows의 실제 카메라 장치 목록에 보이게 하는 것입니다.

## 목표 구조

```text
Android 앱
  -> USB ADB 포워딩 또는 Wi-Fi H.264 스트림
  -> Windows 네이티브 수신기/서비스
  -> Media Foundation 가상 카메라 Media Source
  -> Windows 카메라 장치 목록
  -> Zoom / Discord / Meet / Teams / YouTube / OBS
```

`pc_app`의 Python 앱은 이제 프로토타입과 디버깅용입니다. 최종 Windows 쪽은 C++ 네이티브로 가는 방향입니다.

## 선택한 방식

Microsoft의 Media Foundation Virtual Camera API를 사용합니다.

- `MFCreateVirtualCamera`
- `IMFVirtualCamera`
- Windows 카메라 파이프라인이 로드하는 COM `IMFMediaSource`

처음부터 커널 드라이버를 만드는 것보다 이 방식이 제품 초기 버전에 훨씬 현실적입니다.

## 현재 만든 것

- `PhoneWebcamRegistrar.exe`: 가상 카메라 등록/삭제 도구
- `PhoneWebcamSource.dll`: Windows Frame Server가 로드할 Media Foundation Source DLL
- 현재 DLL은 Android 영상 대신 640x480 RGB32 테스트 패턴을 내보내는 최소 구현입니다.

## 빌드

Visual Studio에서 열기:

```text
windows_virtual_camera/PhoneWebcamWindows.sln
```

또는 PowerShell:

```powershell
.\windows_virtual_camera\build_debug.ps1
```

## 등록 순서

가상 카메라 등록은 관리자 PowerShell에서 진행하세요.

```powershell
cd C:\Users\heros\개발\camera
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\register_source_machine.ps1
.\windows_virtual_camera\x64\Debug\PhoneWebcamRegistrar.exe register-user
```

성공하면 Windows 카메라 앱이나 브라우저 카메라 선택 목록에서 `Phone Webcam`을 확인합니다.

`register-user`가 `0x80070005`로 막히고 관리자 PowerShell에서 실행 중이라면 아래도 시도합니다.

```powershell
.\windows_virtual_camera\x64\Debug\PhoneWebcamRegistrar.exe register-system
```

## 삭제

```powershell
.\windows_virtual_camera\x64\Debug\PhoneWebcamRegistrar.exe remove-user
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\unregister_source_machine.ps1
```

## 0x80070005 오류

`IMFVirtualCamera::Start failed: 0x80070005`는 접근 거부입니다.

확인:

```powershell
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\check_environment.ps1
```

Windows 설정도 확인하세요.

```text
설정 > 개인정보 및 보안 > 카메라
```

아래 항목을 켜야 합니다.

- 카메라 액세스
- 앱에서 카메라에 액세스하도록 허용
- 데스크톱 앱에서 카메라에 액세스하도록 허용

## 다음 단계

1. 테스트 패턴 가상 카메라가 Windows 카메라 목록에 뜨는지 확인
2. `PhoneWebcamReceiver.exe` 추가
3. Android `/h264` 스트림 수신
4. H.264를 NV12/RGB32로 디코딩
5. 공유 메모리로 최신 프레임 전달
6. `PhoneWebcamSource.dll`이 테스트 패턴 대신 공유 메모리 프레임 출력
7. 설치 프로그램과 코드 서명 추가

## 참고

- Microsoft `MFCreateVirtualCamera`: https://learn.microsoft.com/en-us/windows/win32/api/mfvirtualcamera/nf-mfvirtualcamera-mfcreatevirtualcamera
- Microsoft `IMFVirtualCamera`: https://learn.microsoft.com/en-us/windows/win32/api/mfvirtualcamera/nn-mfvirtualcamera-imfvirtualcamera
- Microsoft Windows Camera samples: https://github.com/microsoft/Windows-Camera
