# Phone Webcam Control

Windows용 Phone Webcam 제어 앱입니다.

## 실행 파일

- 개발 PC용: `windows_app\publish\PhoneWebcamControl.exe`
- 배포용 단일 파일: `windows_app\publish-self-contained\PhoneWebcamControl.exe`

## 기능

- Android 폰 USB 연결 감지
- `adb forward tcp:8080 tcp:8080` 자동 실행
- Android 앱 실행 명령 전송
- `http://127.0.0.1:8080/snapshot.jpg` 기반 미리보기
- Windows 카메라 앱 열기
- 최소화 또는 닫기 버튼 클릭 시 트레이로 숨김
- 트레이 메뉴에서 열기, USB 연결, Windows 카메라 열기, 종료

## 사용 순서

1. Android 앱을 폰에 설치합니다.
2. 폰에서 USB 디버깅을 허용합니다.
3. `PhoneWebcamControl.exe`를 실행합니다.
4. `폰 앱 실행` 또는 폰에서 직접 Android 앱을 실행합니다.
5. Zoom, OBS, YouTube Live, Windows 카메라 앱에서 `Phone Webcam`을 선택합니다.

ADB가 PATH에 없으면 Android Studio 기본 SDK 위치인
`%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe`를 자동으로 찾습니다.
