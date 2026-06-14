# MyCam 인수인계 문서

작성 기준: 2026-06-14  
현재 작업 브랜치: `mf-internal-decoder`  
GitHub 원격 저장소: `https://github.com/herossg/myjob.git`

이 문서는 다른 PC에서 MyCam 개발을 이어받기 위한 기준 문서입니다. 기존 `README.md`에는 초기 MVP 설명이 남아 있으므로, 현재 상태를 파악할 때는 이 파일을 먼저 보세요.

## 프로젝트 목표

Android 폰을 Windows PC용 웹캠처럼 사용하게 만드는 앱입니다.

현재 구조는 다음과 같습니다.

```text
Android MyCam 앱
  Camera2 + OpenGL + MediaCodec Surface H.264
  HTTP 서버 :8080
        |
        | USB 개발 모드: adb forward tcp:8080 tcp:8080
        v
Windows MyCam 앱
  ADB 자동 연결
  폰 제어 UI
  가상 카메라 설치/복구
        |
        v
Windows Media Foundation 가상 카메라
  Windows / OBS / Zoom / cv2.VideoCapture 등에서 MyCam 선택
```

## 다른 PC에서 이어받기

1. Git 설치
2. GitHub 접근 권한이 있는 계정으로 인증
3. 저장소 clone

```powershell
git clone https://github.com/herossg/myjob.git camera
cd camera
git checkout mf-internal-decoder
git pull origin mf-internal-decoder
```

작업 전에는 항상 상태를 확인하세요.

```powershell
git status
git pull --rebase origin mf-internal-decoder
```

작업 후 저장:

```powershell
git add .
git commit -m "작업 내용"
git push origin mf-internal-decoder
```

## 필요한 개발 도구

- Android Studio
- Android SDK Platform Tools (`adb.exe`)
- .NET SDK 9.x
- Visual Studio 2022 또는 Build Tools
  - Desktop development with C++
  - Windows SDK
- Git

폰에서는 개발자 옵션과 USB 디버깅을 켜야 합니다.

## Android 앱

위치:

```text
android_app/
```

주요 파일:

- `android_app/app/src/main/java/com/cnp/mycam/MainActivity.kt`
  - Android UI
  - 해상도/전후면/후면 렌즈/줌/초점/플래시/좌우반전/폰 미리보기 설정
  - HTTP control/status endpoint 처리
- `android_app/app/src/main/java/com/cnp/mycam/Camera2Pipeline.kt`
  - Camera2 세션
  - 물리 렌즈 선택 시도
  - Camera Surface -> GL encoder 입력
- `android_app/app/src/main/java/com/cnp/mycam/GlH264Encoder.kt`
  - OpenGL 렌더링
  - MediaCodec Surface H.264 인코딩
  - 폰 미리보기 Surface 렌더링
- `android_app/app/src/main/java/com/cnp/mycam/MjpegServer.kt`
  - 폰 내부 HTTP 서버
  - `/h264`, `/h264frames`, `/status`, `/control/*`
- `android_app/app/src/main/java/com/cnp/mycam/MyCamIconButton.kt`
  - 폰 앱 하단 아이콘 버튼

빌드:

```powershell
cd android_app
.\gradlew.bat :app:assembleDebug
```

Android Studio에서는 `android_app` 폴더를 열고 폰에 직접 실행하면 됩니다.

현재 패키지명:

```text
com.cnp.mycam
```

## Android HTTP 엔드포인트

USB 연결 중 PC에서는 보통 아래 주소로 접근합니다.

```text
http://127.0.0.1:8080
```

주요 경로:

- `/h264`: Annex-B H.264 스트림
- `/h264frames`: 프레임 단위 H.264 스트림
- `/mjpeg`: JPEG/MJPEG 호환 모드
- `/snapshot.jpg`: JPEG 스냅샷
- `/status`: 현재 해상도, 줌, 카메라, 프레임 통계
- `/control/zoom?ratio=2.0`
- `/control/focus?x=0.5&y=0.5`
- `/control/autofocus`
- `/control/mirror`
- `/control/flash`
- `/control/camera`
- `/control/rear-camera?index=0`
- `/control/orientation`
- `/control/phone-preview`
- `/control/resolution?index=2`

## Windows MyCam 앱

위치:

```text
windows_app/PhoneWebcamControl/
```

주요 파일:

- `windows_app/PhoneWebcamControl/Program.cs`
  - WinForms UI
  - 트레이 아이콘
  - ADB 자동 탐색/forward
  - 폰 상태 조회
  - 줌/초점/좌우반전/플래시/전후면/후면 렌즈/해상도/폰 미리보기 제어
  - 가상 카메라 설치/복구 실행

개발 빌드:

```powershell
dotnet build .\windows_app\PhoneWebcamControl\PhoneWebcamControl.csproj -c Release
```

테스트용 self-contained 배포:

```powershell
dotnet publish .\windows_app\PhoneWebcamControl\PhoneWebcamControl.csproj `
  -c Release `
  -r win-x64 `
  --self-contained true `
  -o .\windows_app\publish-current
```

`windows_app/publish-*` 폴더는 Git에 올리지 않습니다. 다른 PC에서는 위 명령으로 새로 만들면 됩니다.

## Windows 가상 카메라

위치:

```text
windows_virtual_camera/
```

주요 파일:

- `windows_virtual_camera/PhoneWebcamWindows.sln`
  - Visual Studio 솔루션
- `windows_virtual_camera/registrar/main.cpp`
  - MyCam 가상 카메라 등록/삭제 도구
  - `PhoneWebcamRegistrar.exe`
- `windows_virtual_camera/source/dllmain.cpp`
  - Media Foundation 가상 카메라 Source DLL
  - `PhoneWebcamSource.dll`
- `windows_virtual_camera/build_debug.ps1`
  - C++ Debug 빌드 스크립트

빌드:

```powershell
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\build_debug.ps1
```

수동 등록이 필요할 때:

```powershell
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\register_source_machine.ps1
.\windows_virtual_camera\x64\Debug\PhoneWebcamRegistrar.exe install-system
```

일반 사용 흐름에서는 Windows MyCam 앱의 `드라이버 설치/복구` 버튼을 먼저 사용하세요.

## 현재 구현된 주요 기능

- Android Camera2 기반 송출
- OpenGL + MediaCodec Surface H.264 경로
- H.264 Only 기본 모드
- JPEG/MJPEG 호환 모드 선택 가능
- USB ADB forward 자동 실행
- PC에서 폰 줌 제어
- PC에서 터치 초점/자동 초점 제어
- PC에서 해상도 변경
- PC에서 좌우반전, 플래시, 전/후면, 가로/세로, 폰 미리보기 켬/끔 제어
- 후면 카메라 렌즈 목록 선택
- Android의 `physicalCameraIds`를 이용한 숨겨진 물리 렌즈 선택 시도
- Windows Media Foundation 가상 카메라 등록
- OBS, Windows 설정 미리보기, OpenCV `cv2.VideoCapture` 계열 테스트 경로

## 주의할 점

1. 빌드 산출물은 GitHub에 올리지 않습니다.
   - `.exe`, `.dll`, `.apk`, `x64/`, `bin/`, `obj/`, `windows_app/publish-*`는 대부분 무시됩니다.
   - 다른 PC에서는 소스 clone 후 직접 빌드하세요.

2. `windows_app/publish-*` 폴더에 파일이 많은 것은 정상입니다.
   - `.NET self-contained` 배포라서 .NET 런타임, WinForms, OpenCV, 언어 리소스가 같이 들어갑니다.
   - 최종 배포 단계에서는 설치 프로그램으로 묶는 것이 좋습니다.

3. Samsung S22 Ultra 같은 기기는 렌즈가 여러 개 보여도 Android Camera2가 모두 직접 열어주지 않을 수 있습니다.
   - 직접 열리는 카메라 ID와 논리 카메라 안의 physical ID는 다릅니다.
   - MyCam은 physical ID 선택을 시도하지만, 제조사 HAL이 막으면 해당 렌즈는 실패할 수 있습니다.

4. Windows Camera 앱은 Media Foundation 가상 카메라 구현에 민감합니다.
   - 문제가 생기면 먼저 OBS, Windows 설정의 카메라 미리보기, OpenCV 테스트로 비교하세요.
   - 로그는 `C:\ProgramData\PhoneWebcam\source.log`를 확인합니다.

5. Android 폰 미리보기는 발열과 지연에 영향을 줄 수 있습니다.
   - PC MyCam에서 폰 미리보기를 끌 수 있습니다.

## 자주 쓰는 진단 명령

폰 스트림 확인:

```powershell
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\test_phone_stream.ps1
```

가상 카메라 로그:

```powershell
Get-Content C:\ProgramData\PhoneWebcam\source.log -Tail 100
```

디코드 모드 변경:

```powershell
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\set_decode_mode.ps1 gpu
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\set_decode_mode.ps1 cpu
```

Android logcat에서 MyCam만 보기:

```powershell
adb logcat | Select-String "MyCam|MyCamCamera2|MyCamEncoder|MyCamHttpServer"
```

ADB 상태가 이상할 때:

```powershell
adb kill-server
adb start-server
adb devices
```

## 다음 작업 후보

- 실제 배포용 설치 프로그램 만들기
  - `MyCamSetup.exe` 하나로 Windows 앱, 가상 카메라 DLL, 등록 도구 설치
- GitHub Releases에 빌드 산출물 업로드
  - 소스는 Git, 실행 파일은 Release artifact로 관리
- Windows 가상 카메라의 해상도/프레임 협상 더 안정화
- Android 물리 렌즈 실패 시 자동 fallback UI 개선
- 폰/PC 간 실제 end-to-end 지연 측정 도구 추가
- 최종 사용자용 README 새로 작성

## 현재 기준으로 제일 중요한 실행 순서

개발 PC에서:

```powershell
git pull --rebase origin mf-internal-decoder
powershell -ExecutionPolicy Bypass -File .\windows_virtual_camera\build_debug.ps1
dotnet publish .\windows_app\PhoneWebcamControl\PhoneWebcamControl.csproj -c Release -r win-x64 --self-contained true -o .\windows_app\publish-current
```

그 다음:

1. Android Studio에서 `android_app` 실행
2. 폰 USB 연결 및 USB 디버깅 허용
3. `windows_app\publish-current\MyCam.exe` 실행
4. 필요한 경우 `드라이버 설치/복구`
5. OBS/Zoom/Windows 설정/테스트 앱에서 `MyCam` 선택

