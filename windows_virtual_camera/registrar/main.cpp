#include <Windows.h>
#include <devpropdef.h>
#include <mfapi.h>
#include <mfvirtualcamera.h>
#include <wrl/client.h>

#include <cstdint>
#include <cstdio>
#include <filesystem>
#include <iostream>
#include <string>
#include <vector>

using Microsoft::WRL::ComPtr;

namespace {

// This CLSID belongs to PhoneWebcamSource.dll. Keep it stable because
// registered virtual cameras are keyed by this value.
constexpr wchar_t kPhoneWebcamSourceClsid[] = L"{8C58A8F1-17F1-4E91-8E4F-9A9D8A29F43B}";
constexpr wchar_t kFriendlyName[] = L"MyCam";
constexpr wchar_t kLegacyFriendlyName[] = L"Phone Webcam";
constexpr wchar_t kInstalledDir[] = L"PhoneWebcam";
constexpr wchar_t kSourceDllName[] = L"PhoneWebcamSource.dll";

const DEVPROPKEY DEVPKEY_DeviceInterface_VCamCreate_SourceId = {
    {0x6ac1fbf7, 0x45f7, 0x4e06, {0xbd, 0xa7, 0xf8, 0x17, 0xeb, 0xfa, 0x04, 0xd1}},
    4};
const DEVPROPKEY DEVPKEY_DeviceInterface_VCamCreate_FriendlyName = {
    {0x6ac1fbf7, 0x45f7, 0x4e06, {0xbd, 0xa7, 0xf8, 0x17, 0xeb, 0xfa, 0x04, 0xd1}},
    5};
const DEVPROPKEY DEVPKEY_DeviceInterface_VCamCreate_Lifetime = {
    {0x6ac1fbf7, 0x45f7, 0x4e06, {0xbd, 0xa7, 0xf8, 0x17, 0xeb, 0xfa, 0x04, 0xd1}},
    6};
const DEVPROPKEY DEVPKEY_DeviceInterface_VCamCreate_Access = {
    {0x6ac1fbf7, 0x45f7, 0x4e06, {0xbd, 0xa7, 0xf8, 0x17, 0xeb, 0xfa, 0x04, 0xd1}},
    7};

void PrintUsage() {
    std::cout
        << u8"PhoneWebcamRegistrar\n\n"
        << u8"사용법:\n"
        << u8"  PhoneWebcamRegistrar.exe status\n"
        << u8"  PhoneWebcamRegistrar.exe install-system\n"
        << u8"  PhoneWebcamRegistrar.exe install-all-users\n"
        << u8"  PhoneWebcamRegistrar.exe uninstall-system\n"
        << u8"  PhoneWebcamRegistrar.exe register-user\n"
        << u8"  PhoneWebcamRegistrar.exe register-system\n"
        << u8"  PhoneWebcamRegistrar.exe register-all-users\n"
        << u8"  PhoneWebcamRegistrar.exe remove-user\n"
        << u8"  PhoneWebcamRegistrar.exe remove-system\n"
        << u8"  PhoneWebcamRegistrar.exe remove-all-users\n"
        << u8"  PhoneWebcamRegistrar.exe remove-all\n\n"
        << u8"메모:\n"
        << u8"  register-system/remove-system/register-all-users는 관리자 PowerShell에서 실행해야 합니다.\n"
        << u8"  PhoneWebcamSource.dll이 등록되어 있어야 가상 카메라가 동작합니다.\n";
}

std::string HrToString(HRESULT hr) {
    char buffer[32]{};
    sprintf_s(buffer, "0x%08X", static_cast<unsigned int>(hr));
    return buffer;
}

std::string NarrowAscii(const wchar_t* text) {
    std::string result;
    while (*text != L'\0') {
        result.push_back(static_cast<char>(*text));
        ++text;
    }
    return result;
}

bool Failed(HRESULT hr, const wchar_t* operation) {
    if (SUCCEEDED(hr)) {
        return false;
    }

    std::cerr << u8"작업 실패: " << HrToString(hr) << "\n";
    std::cerr << u8"실패 위치: " << NarrowAscii(operation) << "\n";
    if (hr == HRESULT_FROM_WIN32(ERROR_ACCESS_DENIED)) {
        std::cerr
            << u8"접근이 거부되었습니다. 아래 항목을 확인하세요:\n"
            << u8"  1. 관리자 PowerShell에서 실행했는지 확인하세요.\n"
            << u8"  2. Windows 설정 > 개인정보 및 보안 > 카메라에서 아래 항목을 켜세요:\n"
            << u8"     - 카메라 액세스\n"
            << u8"     - 앱에서 카메라에 액세스하도록 허용\n"
            << u8"     - 데스크톱 앱에서 카메라에 액세스하도록 허용\n"
            << u8"  3. register_source_machine.ps1로 PhoneWebcamSource.dll을 HKLM에 등록하세요.\n"
            << u8"  4. register-system은 현재 사용자용 영구 등록입니다. 모든 사용자용은 register-all-users입니다.\n";
    }
    return true;
}

HRESULT CreateVirtualCamera(MFVirtualCameraLifetime lifetime, MFVirtualCameraAccess access, IMFVirtualCamera** camera) {
    return MFCreateVirtualCamera(
        MFVirtualCameraType_SoftwareCameraSource,
        lifetime,
        access,
        kFriendlyName,
        kPhoneWebcamSourceClsid,
        nullptr,
        0,
        camera);
}

HRESULT CreateVirtualCameraWithName(
    const wchar_t* friendlyName,
    MFVirtualCameraLifetime lifetime,
    MFVirtualCameraAccess access,
    IMFVirtualCamera** camera) {
    return MFCreateVirtualCamera(
        MFVirtualCameraType_SoftwareCameraSource,
        lifetime,
        access,
        friendlyName,
        kPhoneWebcamSourceClsid,
        nullptr,
        0,
        camera);
}

int PrintStatus() {
    BOOL supported = FALSE;
    HRESULT hr = MFIsVirtualCameraTypeSupported(MFVirtualCameraType_SoftwareCameraSource, &supported);
    if (Failed(hr, L"MFIsVirtualCameraTypeSupported")) {
        return 1;
    }

    std::cout << u8"Media Foundation 소프트웨어 가상 카메라 지원: "
              << (supported ? u8"예" : u8"아니요") << "\n";
    std::cout << u8"가상 카메라 표시 이름: MyCam\n";
    std::cout << u8"Media Source CLSID: {8C58A8F1-17F1-4E91-8E4F-9A9D8A29F43B}\n";
    return supported ? 0 : 2;
}

int RegisterCamera(MFVirtualCameraLifetime lifetime, MFVirtualCameraAccess access) {
    ComPtr<IMFVirtualCamera> camera;
    HRESULT hr = CreateVirtualCamera(lifetime, access, &camera);
    if (Failed(hr, L"MFCreateVirtualCamera")) {
        return 1;
    }

    hr = camera->AddProperty(
        &DEVPKEY_DeviceInterface_VCamCreate_SourceId,
        DEVPROP_TYPE_STRING,
        reinterpret_cast<const BYTE*>(kPhoneWebcamSourceClsid),
        static_cast<ULONG>((wcslen(kPhoneWebcamSourceClsid) + 1) * sizeof(wchar_t)));
    if (Failed(hr, L"IMFVirtualCamera::AddProperty(SourceId)")) {
        return 1;
    }

    hr = camera->AddProperty(
        &DEVPKEY_DeviceInterface_VCamCreate_FriendlyName,
        DEVPROP_TYPE_STRING,
        reinterpret_cast<const BYTE*>(kFriendlyName),
        static_cast<ULONG>((wcslen(kFriendlyName) + 1) * sizeof(wchar_t)));
    if (Failed(hr, L"IMFVirtualCamera::AddProperty(FriendlyName)")) {
        return 1;
    }

    auto lifetimeValue = static_cast<int32_t>(lifetime);
    hr = camera->AddProperty(
        &DEVPKEY_DeviceInterface_VCamCreate_Lifetime,
        DEVPROP_TYPE_INT32,
        reinterpret_cast<const BYTE*>(&lifetimeValue),
        sizeof(lifetimeValue));
    if (Failed(hr, L"IMFVirtualCamera::AddProperty(Lifetime)")) {
        return 1;
    }

    auto accessValue = static_cast<int32_t>(access);
    hr = camera->AddProperty(
        &DEVPKEY_DeviceInterface_VCamCreate_Access,
        DEVPROP_TYPE_INT32,
        reinterpret_cast<const BYTE*>(&accessValue),
        sizeof(accessValue));
    if (Failed(hr, L"IMFVirtualCamera::AddProperty(Access)")) {
        return 1;
    }

    hr = camera->Start(nullptr);
    if (Failed(hr, L"IMFVirtualCamera::Start")) {
        std::cerr << u8"0x80070005라면 관리자 권한과 Windows 카메라 개인정보 설정을 확인하세요.\n";
        std::cerr << u8"관리자 PowerShell이라면 register-system을 먼저 사용하세요. 모든 사용자용은 더 엄격하게 막힐 수 있습니다.\n";
        std::cerr << u8"COM 활성화 오류라면 PhoneWebcamSource.dll 등록 상태를 확인하세요.\n";
        return 1;
    }

    std::cout << u8"가상 카메라를 등록했습니다.\n";
    std::cout << u8"Windows 카메라 목록에서 MyCam을 확인하세요.\n";
    return 0;
}

int RemoveCamera(MFVirtualCameraLifetime lifetime, MFVirtualCameraAccess access) {
    ComPtr<IMFVirtualCamera> camera;
    HRESULT hr = CreateVirtualCamera(lifetime, access, &camera);
    if (Failed(hr, L"MFCreateVirtualCamera")) {
        return 1;
    }

    hr = camera->Remove();
    if (Failed(hr, L"IMFVirtualCamera::Remove")) {
        return 1;
    }

    std::cout << u8"가상 카메라를 제거했습니다.\n";
    return 0;
}

void RemoveCameraIfExists(MFVirtualCameraLifetime lifetime, MFVirtualCameraAccess access) {
    ComPtr<IMFVirtualCamera> camera;
    HRESULT hr = CreateVirtualCamera(lifetime, access, &camera);
    if (SUCCEEDED(hr) && camera != nullptr) {
        camera->Remove();
    }

    camera.Reset();
    hr = CreateVirtualCameraWithName(kLegacyFriendlyName, lifetime, access, &camera);
    if (SUCCEEDED(hr) && camera != nullptr) {
        camera->Remove();
    }
}

int RemoveAllCameras() {
    RemoveCameraIfExists(MFVirtualCameraLifetime_Session, MFVirtualCameraAccess_CurrentUser);
    RemoveCameraIfExists(MFVirtualCameraLifetime_Session, MFVirtualCameraAccess_AllUsers);
    RemoveCameraIfExists(MFVirtualCameraLifetime_System, MFVirtualCameraAccess_CurrentUser);
    RemoveCameraIfExists(MFVirtualCameraLifetime_System, MFVirtualCameraAccess_AllUsers);
    std::cout << u8"MyCam/Phone Webcam 가상 카메라 등록을 모두 제거했습니다.\n";
    return 0;
}

std::filesystem::path ExecutableDirectory() {
    std::vector<wchar_t> buffer(MAX_PATH);
    DWORD length = GetModuleFileNameW(nullptr, buffer.data(), static_cast<DWORD>(buffer.size()));
    while (length == buffer.size()) {
        buffer.resize(buffer.size() * 2);
        length = GetModuleFileNameW(nullptr, buffer.data(), static_cast<DWORD>(buffer.size()));
    }
    if (length == 0) {
        return std::filesystem::current_path();
    }
    return std::filesystem::path(std::wstring(buffer.data(), length)).parent_path();
}

std::filesystem::path ProgramDataDirectory() {
    std::vector<wchar_t> buffer(32768);
    DWORD length = GetEnvironmentVariableW(L"ProgramData", buffer.data(), static_cast<DWORD>(buffer.size()));
    if (length == 0 || length >= buffer.size()) {
        return L"C:\\ProgramData";
    }
    return std::filesystem::path(std::wstring(buffer.data(), length));
}

std::filesystem::path NewInstalledDllPath(const std::filesystem::path& installDir) {
    FILETIME fileTime{};
    GetSystemTimeAsFileTime(&fileTime);
    ULARGE_INTEGER ticks{};
    ticks.LowPart = fileTime.dwLowDateTime;
    ticks.HighPart = fileTime.dwHighDateTime;

    wchar_t fileName[96]{};
    swprintf_s(fileName, L"PhoneWebcamSource_%llu.dll", ticks.QuadPart);
    return installDir / fileName;
}

void DeleteOldUnlockedSourceDlls(const std::filesystem::path& installDir, const std::filesystem::path& keepPath) {
    std::error_code error;
    for (const auto& entry : std::filesystem::directory_iterator(installDir, error)) {
        if (error) break;
        if (!entry.is_regular_file()) continue;
        const auto path = entry.path();
        if (path == keepPath) continue;
        const auto name = path.filename().wstring();
        if (name.rfind(L"PhoneWebcamSource_", 0) == 0 && path.extension() == L".dll") {
            DeleteFileW(path.c_str());
        }
    }
}

void StopServiceIfRunning(const wchar_t* serviceName) {
    SC_HANDLE manager = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
    if (manager == nullptr) return;

    SC_HANDLE service = OpenServiceW(manager, serviceName, SERVICE_STOP | SERVICE_QUERY_STATUS);
    if (service == nullptr) {
        CloseServiceHandle(manager);
        return;
    }

    SERVICE_STATUS_PROCESS status{};
    DWORD bytesNeeded = 0;
    if (QueryServiceStatusEx(service, SC_STATUS_PROCESS_INFO, reinterpret_cast<LPBYTE>(&status), sizeof(status), &bytesNeeded) &&
        status.dwCurrentState != SERVICE_STOPPED &&
        status.dwCurrentState != SERVICE_STOP_PENDING) {
        SERVICE_STATUS stopStatus{};
        ControlService(service, SERVICE_CONTROL_STOP, &stopStatus);
    }

    for (int i = 0; i < 50; ++i) {
        if (!QueryServiceStatusEx(service, SC_STATUS_PROCESS_INFO, reinterpret_cast<LPBYTE>(&status), sizeof(status), &bytesNeeded)) {
            break;
        }
        if (status.dwCurrentState == SERVICE_STOPPED) {
            break;
        }
        Sleep(100);
    }

    CloseServiceHandle(service);
    CloseServiceHandle(manager);
}

void RunHiddenCommand(const std::wstring& commandLine) {
    std::vector<wchar_t> mutableCommand(commandLine.begin(), commandLine.end());
    mutableCommand.push_back(L'\0');

    STARTUPINFOW startup{};
    startup.cb = sizeof(startup);
    startup.dwFlags = STARTF_USESHOWWINDOW;
    startup.wShowWindow = SW_HIDE;
    PROCESS_INFORMATION process{};
    if (!CreateProcessW(nullptr, mutableCommand.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &startup, &process)) {
        return;
    }

    WaitForSingleObject(process.hProcess, 15000);
    CloseHandle(process.hThread);
    CloseHandle(process.hProcess);
}

int SetRegistryString(HKEY key, const wchar_t* valueName, const std::wstring& value) {
    const DWORD bytes = static_cast<DWORD>((value.size() + 1) * sizeof(wchar_t));
    LONG result = RegSetValueExW(key, valueName, 0, REG_SZ, reinterpret_cast<const BYTE*>(value.c_str()), bytes);
    if (result != ERROR_SUCCESS) {
        std::cerr << "Registry write failed: " << result << "\n";
        return 1;
    }
    return 0;
}

int RegisterComServerMachine(const std::filesystem::path& installedDll) {
    std::wstring clsidPath = std::wstring(L"Software\\Classes\\CLSID\\") + kPhoneWebcamSourceClsid;

    HKEY clsidKey = nullptr;
    LONG result = RegCreateKeyExW(
        HKEY_LOCAL_MACHINE,
        clsidPath.c_str(),
        0,
        nullptr,
        REG_OPTION_NON_VOLATILE,
        KEY_WRITE | KEY_WOW64_64KEY,
        nullptr,
        &clsidKey,
        nullptr);
    if (result != ERROR_SUCCESS) {
        std::cerr << "COM CLSID registry key creation failed: " << result << "\n";
        return 1;
    }

    int failed = SetRegistryString(clsidKey, nullptr, L"MyCam Media Source");
    HKEY inprocKey = nullptr;
    result = RegCreateKeyExW(
        clsidKey,
        L"InprocServer32",
        0,
        nullptr,
        REG_OPTION_NON_VOLATILE,
        KEY_WRITE | KEY_WOW64_64KEY,
        nullptr,
        &inprocKey,
        nullptr);
    if (result != ERROR_SUCCESS) {
        RegCloseKey(clsidKey);
        std::cerr << "COM InprocServer32 registry key creation failed: " << result << "\n";
        return 1;
    }

    failed |= SetRegistryString(inprocKey, nullptr, installedDll.wstring());
    failed |= SetRegistryString(inprocKey, L"ThreadingModel", L"Both");

    RegCloseKey(inprocKey);
    RegCloseKey(clsidKey);
    return failed ? 1 : 0;
}

int UnregisterComServerMachine() {
    std::wstring clsidPath = std::wstring(L"Software\\Classes\\CLSID\\") + kPhoneWebcamSourceClsid;
    RegDeleteTreeW(HKEY_LOCAL_MACHINE, clsidPath.c_str());
    return 0;
}

int InstallComServerMachine() {
    const auto sourceDll = ExecutableDirectory() / kSourceDllName;
    if (!std::filesystem::exists(sourceDll)) {
        std::wcerr << L"PhoneWebcamSource.dll not found: " << sourceDll.wstring() << L"\n";
        return 1;
    }

    const auto installDir = ProgramDataDirectory() / kInstalledDir;
    std::error_code error;
    std::filesystem::create_directories(installDir, error);
    if (error) {
        std::wcerr << L"Install directory creation failed: " << installDir.wstring() << L"\n";
        return 1;
    }

    StopServiceIfRunning(L"FrameServerMonitor");
    StopServiceIfRunning(L"FrameServer");

    const auto installedDll = NewInstalledDllPath(installDir);
    if (!CopyFileW(sourceDll.c_str(), installedDll.c_str(), FALSE)) {
        std::cerr << "PhoneWebcamSource.dll copy failed: " << GetLastError() << "\n";
        std::cerr << "Close Windows Camera, OBS, Zoom, and MyCam preview, then try again.\n";
        return 1;
    }
    const auto aclCommand =
        L"icacls.exe \"" + installDir.wstring() +
        L"\" /grant \"*S-1-5-11:(OI)(CI)M\" \"*S-1-5-19:(OI)(CI)M\" \"*S-1-5-20:(OI)(CI)M\"";
    RunHiddenCommand(aclCommand);

    DeleteFileW((installDir / L"source.log").c_str());

    if (RegisterComServerMachine(installedDll) != 0) {
        return 1;
    }
    DeleteOldUnlockedSourceDlls(installDir, installedDll);

    std::wcout << L"PhoneWebcamSource.dll installed: " << installedDll.wstring() << L"\n";
    return 0;
}

int InstallVirtualCamera(MFVirtualCameraAccess access) {
    int result = InstallComServerMachine();
    if (result != 0) return result;
    RemoveAllCameras();
    return RegisterCamera(MFVirtualCameraLifetime_System, access);
}

int UninstallVirtualCamera() {
    RemoveAllCameras();
    UnregisterComServerMachine();
    return 0;
}

}  // namespace

int wmain(int argc, wchar_t* argv[]) {
    SetConsoleOutputCP(CP_UTF8);
    SetConsoleCP(CP_UTF8);

    if (argc != 2) {
        PrintUsage();
        return 1;
    }

    const std::wstring command = argv[1];

    HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (Failed(hr, L"CoInitializeEx")) {
        return 1;
    }

    hr = MFStartup(MF_VERSION);
    if (Failed(hr, L"MFStartup")) {
        CoUninitialize();
        return 1;
    }

    int result = 1;
    if (command == L"status") {
        result = PrintStatus();
    } else if (command == L"install-system") {
        result = InstallVirtualCamera(MFVirtualCameraAccess_CurrentUser);
    } else if (command == L"install-all-users") {
        result = InstallVirtualCamera(MFVirtualCameraAccess_AllUsers);
    } else if (command == L"uninstall-system") {
        result = UninstallVirtualCamera();
    } else if (command == L"register-user") {
        result = RegisterCamera(MFVirtualCameraLifetime_Session, MFVirtualCameraAccess_CurrentUser);
    } else if (command == L"register-system") {
        result = RegisterCamera(MFVirtualCameraLifetime_System, MFVirtualCameraAccess_CurrentUser);
    } else if (command == L"register-all-users") {
        result = RegisterCamera(MFVirtualCameraLifetime_System, MFVirtualCameraAccess_AllUsers);
    } else if (command == L"remove-user") {
        result = RemoveCamera(MFVirtualCameraLifetime_Session, MFVirtualCameraAccess_CurrentUser);
    } else if (command == L"remove-system") {
        result = RemoveCamera(MFVirtualCameraLifetime_System, MFVirtualCameraAccess_CurrentUser);
    } else if (command == L"remove-all-users") {
        result = RemoveCamera(MFVirtualCameraLifetime_System, MFVirtualCameraAccess_AllUsers);
    } else if (command == L"remove-all") {
        result = RemoveAllCameras();
    } else {
        PrintUsage();
        result = 1;
    }

    MFShutdown();
    CoUninitialize();
    return result;
}
