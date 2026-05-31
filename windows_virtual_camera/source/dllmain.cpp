#include <Windows.h>
#include <d3d11.h>
#include <mfapi.h>
#include <mferror.h>
#include <mfidl.h>
#include <mfobjects.h>
#include <mftransform.h>
#include <propvarutil.h>
#include <strsafe.h>
#include <winhttp.h>
#include <wincodec.h>
#include <wmcodecdsp.h>
#include <codecapi.h>
#include <wrl/client.h>
#include <ks.h>
#include <ksmedia.h>
#ifdef _IKsControl_
#undef _IKsControl_
#endif
#include <dmksctrl.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cwctype>
#include <mutex>
#include <new>
#include <thread>
#include <vector>

using Microsoft::WRL::ComPtr;

namespace {

constexpr CLSID CLSID_PhoneWebcamSource = {
    0x8c58a8f1,
    0x17f1,
    0x4e91,
    {0x8e, 0x4f, 0x9a, 0x9d, 0x8a, 0x29, 0xf4, 0x3b},
};

constexpr IID IID_MyCamKsControl = {
    0x28f54685,
    0x06fd,
    0x11d2,
    {0xb2, 0x7a, 0x00, 0xa0, 0xc9, 0x22, 0x31, 0x96},
};

constexpr DWORD kPreviewStreamId = 0;
constexpr DWORD kCaptureStreamId = 1;
constexpr DWORD kPhotoStreamId = 2;
constexpr UINT32 kWidth = 640;
constexpr UINT32 kHeight = 360;
constexpr UINT32 kFps = 30;
constexpr LONGLONG kFrameDuration = 10'000'000 / kFps;
constexpr DWORD kMaxReusableFrameAgeMs = 750;
constexpr DWORD kLumaBytes = kWidth * kHeight;
constexpr DWORD kImageBytes = kWidth * kHeight * 3 / 2;
constexpr DWORD kYuy2Bytes = kWidth * kHeight * 2;
constexpr const wchar_t* kDecodeModePath = L"C:\\ProgramData\\PhoneWebcam\\decode_mode.txt";

DWORD Nv12Bytes(UINT32 width, UINT32 height) {
    return width * height * 3 / 2;
}

DWORD Yuy2Bytes(UINT32 width, UINT32 height) {
    return width * height * 2;
}

long long MicrosBetween(
    const std::chrono::steady_clock::time_point& start,
    const std::chrono::steady_clock::time_point& end) {
    return std::chrono::duration_cast<std::chrono::microseconds>(end - start).count();
}

std::atomic<long> g_objectCount = 0;
std::atomic<long> g_lockCount = 0;
HMODULE g_module = nullptr;

enum class SourceState {
    Stopped,
    Started,
    Shutdown,
};

class PhoneWebcamMediaSource;

constexpr HRESULT kKsNotSupported = HRESULT_FROM_WIN32(ERROR_NOT_SUPPORTED);

class UnsupportedKsControl final : public IKsControl {
public:
    UnsupportedKsControl() {
        ++g_objectCount;
    }

    ~UnsupportedKsControl() {
        --g_objectCount;
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** object) override {
        if (object == nullptr) return E_POINTER;
        *object = nullptr;
        if (riid == IID_IUnknown || riid == IID_MyCamKsControl) {
            *object = static_cast<IKsControl*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    STDMETHODIMP_(ULONG) AddRef() override {
        return InterlockedIncrement(&refCount_);
    }

    STDMETHODIMP_(ULONG) Release() override {
        const ULONG count = InterlockedDecrement(&refCount_);
        if (count == 0) delete this;
        return count;
    }

    STDMETHODIMP KsProperty(PKSPROPERTY, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

    STDMETHODIMP KsMethod(PKSMETHOD, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

    STDMETHODIMP KsEvent(PKSEVENT, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

private:
    volatile long refCount_ = 1;
};

void LogLine(const wchar_t* message) {
    CreateDirectoryW(L"C:\\ProgramData\\PhoneWebcam", nullptr);
    FILE* file = nullptr;
    if (_wfopen_s(&file, L"C:\\ProgramData\\PhoneWebcam\\source.log", L"a, ccs=UTF-8") != 0 || file == nullptr) {
        return;
    }

    SYSTEMTIME now{};
    GetLocalTime(&now);
    fwprintf(
        file,
        L"%04u-%02u-%02u %02u:%02u:%02u %s\n",
        now.wYear,
        now.wMonth,
        now.wDay,
        now.wHour,
        now.wMinute,
        now.wSecond,
        message);
    fclose(file);
}

bool IsGpuDecodeRequested() {
    FILE* file = nullptr;
    if (_wfopen_s(&file, kDecodeModePath, L"r, ccs=UTF-8") != 0 || file == nullptr) {
        return false;
    }

    wchar_t buffer[32]{};
    fgetws(buffer, ARRAYSIZE(buffer), file);
    fclose(file);

    for (wchar_t& ch : buffer) {
        ch = static_cast<wchar_t>(std::towlower(ch));
    }
    return wcsstr(buffer, L"gpu") != nullptr;
}

bool IsDirectDxgiSamplesRequested() {
    FILE* file = nullptr;
    if (_wfopen_s(&file, kDecodeModePath, L"r, ccs=UTF-8") != 0 || file == nullptr) {
        return false;
    }

    wchar_t buffer[64]{};
    fgetws(buffer, ARRAYSIZE(buffer), file);
    fclose(file);

    for (wchar_t& ch : buffer) {
        ch = static_cast<wchar_t>(std::towlower(ch));
    }
    return wcsstr(buffer, L"direct") != nullptr;
}

struct DecodedFrame {
    std::vector<BYTE> cpuNv12;
    UINT32 cpuWidth = 0;
    UINT32 cpuHeight = 0;
    ComPtr<ID3D11Texture2D> gpuTexture;
    UINT gpuSubresource = 0;
    UINT32 gpuWidth = 0;
    UINT32 gpuHeight = 0;
};

template <typename T>
void SafeRelease(T** object) {
    if (object != nullptr && *object != nullptr) {
        (*object)->Release();
        *object = nullptr;
    }
}

HRESULT CreateNv12MediaType(UINT32 width, UINT32 height, IMFMediaType** mediaType) {
    if (mediaType == nullptr) {
        return E_POINTER;
    }
    *mediaType = nullptr;

    ComPtr<IMFMediaType> type;
    HRESULT hr = MFCreateMediaType(&type);
    if (FAILED(hr)) return hr;

    hr = type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    if (FAILED(hr)) return hr;
    hr = type->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_NV12);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_FIXED_SIZE_SAMPLES, TRUE);
    if (FAILED(hr)) return hr;
    hr = MFSetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, width, height);
    if (FAILED(hr)) return hr;
    hr = MFSetAttributeRatio(type.Get(), MF_MT_FRAME_RATE, kFps, 1);
    if (FAILED(hr)) return hr;
    hr = MFSetAttributeRatio(type.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_DEFAULT_STRIDE, width);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_AVG_BITRATE, width * height * 12 * kFps);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_SAMPLE_SIZE, Nv12Bytes(width, height));
    if (FAILED(hr)) return hr;

    *mediaType = type.Detach();
    return S_OK;
}

HRESULT CreateYuy2MediaType(UINT32 width, UINT32 height, IMFMediaType** mediaType) {
    if (mediaType == nullptr) {
        return E_POINTER;
    }
    *mediaType = nullptr;

    ComPtr<IMFMediaType> type;
    HRESULT hr = MFCreateMediaType(&type);
    if (FAILED(hr)) return hr;

    hr = type->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
    if (FAILED(hr)) return hr;
    hr = type->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_YUY2);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_ALL_SAMPLES_INDEPENDENT, TRUE);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_FIXED_SIZE_SAMPLES, TRUE);
    if (FAILED(hr)) return hr;
    hr = MFSetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, width, height);
    if (FAILED(hr)) return hr;
    hr = MFSetAttributeRatio(type.Get(), MF_MT_FRAME_RATE, kFps, 1);
    if (FAILED(hr)) return hr;
    hr = MFSetAttributeRatio(type.Get(), MF_MT_PIXEL_ASPECT_RATIO, 1, 1);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_DEFAULT_STRIDE, width * 2);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_AVG_BITRATE, width * height * 16 * kFps);
    if (FAILED(hr)) return hr;
    hr = type->SetUINT32(MF_MT_SAMPLE_SIZE, Yuy2Bytes(width, height));
    if (FAILED(hr)) return hr;

    *mediaType = type.Detach();
    return S_OK;
}

HRESULT SetCameraStreamAttributes(IMFAttributes* attributes, DWORD streamId, REFGUID category) {
    if (attributes == nullptr) return E_INVALIDARG;
    HRESULT hr = attributes->SetGUID(MF_DEVICESTREAM_STREAM_CATEGORY, category);
    if (FAILED(hr)) return hr;
    hr = attributes->SetUINT32(MF_DEVICESTREAM_STREAM_ID, streamId);
    if (FAILED(hr)) return hr;
    hr = attributes->SetUINT32(MF_DEVICESTREAM_FRAMESERVER_SHARED, 1);
    if (FAILED(hr)) return hr;
    return attributes->SetUINT32(MF_DEVICESTREAM_ATTRIBUTE_FRAMESOURCE_TYPES, MFFrameSourceTypes_Color);
}

HRESULT AddCameraProfile(IMFSensorProfileCollection* profileCollection, REFGUID profileId) {
    if (profileCollection == nullptr) return E_INVALIDARG;

    ComPtr<IMFSensorProfile> profile;
    HRESULT hr = MFCreateSensorProfile(profileId, 0, nullptr, &profile);
    if (FAILED(hr)) return hr;
    hr = profile->AddProfileFilter(kPreviewStreamId, L"((RES==;FRT<=30,1;SUT==))");
    if (FAILED(hr)) return hr;
    hr = profile->AddProfileFilter(kCaptureStreamId, L"((RES==;FRT<=30,1;SUT==))");
    if (FAILED(hr)) return hr;
    hr = profile->AddProfileFilter(kPhotoStreamId, L"((RES==;FRT<=30,1;SUT==))");
    if (FAILED(hr)) return hr;
    return profileCollection->AddProfile(profile.Get());
}

HRESULT CreateSourceAttributes(IMFAttributes** attributes) {
    if (attributes == nullptr) return E_POINTER;
    *attributes = nullptr;

    ComPtr<IMFAttributes> attrs;
    ComPtr<IMFSensorProfileCollection> profileCollection;

    HRESULT hr = MFCreateAttributes(&attrs, 8);
    if (FAILED(hr)) return hr;
    hr = MFCreateSensorProfileCollection(&profileCollection);
    if (FAILED(hr)) return hr;

    const GUID* profileIds[] = {
        &KSCAMERAPROFILE_Legacy,
        &KSCAMERAPROFILE_VideoConferencing,
        &KSCAMERAPROFILE_VideoRecording,
        &KSCAMERAPROFILE_BalancedVideoAndPhoto,
        &KSCAMERAPROFILE_HighQualityPhoto
    };
    for (const GUID* profileId : profileIds) {
        hr = AddCameraProfile(profileCollection.Get(), *profileId);
        if (FAILED(hr)) return hr;
    }

    hr = attrs->SetUnknown(MF_DEVICEMFT_SENSORPROFILE_COLLECTION, profileCollection.Get());
    if (FAILED(hr)) return hr;

    *attributes = attrs.Detach();
    return S_OK;
}

void FillTestPattern(BYTE* data, DWORD length, UINT32 width, UINT32 height, UINT64 frameIndex) {
    if (data == nullptr || length < Nv12Bytes(width, height)) {
        return;
    }

    const UINT32 offset = static_cast<UINT32>((frameIndex * 4) % 256);
    BYTE* yPlane = data;
    BYTE* uvPlane = data + width * height;
    for (UINT32 y = 0; y < height; ++y) {
        for (UINT32 x = 0; x < width; ++x) {
            yPlane[y * width + x] = static_cast<BYTE>((x + y + offset) & 0xff);
        }
    }
    for (UINT32 y = 0; y < height / 2; ++y) {
        for (UINT32 x = 0; x < width; x += 2) {
            const bool block = (((x / 80) + (y / 40)) % 2) != 0;
            uvPlane[y * width + x] = block ? 90 : 170;
            uvPlane[y * width + x + 1] = block ? 240 : 70;
        }
    }
}

BYTE ClampToByte(int value) {
    if (value < 0) return 0;
    if (value > 255) return 255;
    return static_cast<BYTE>(value);
}

void BgraToNv12(const BYTE* bgra, BYTE* nv12) {
    BYTE* yPlane = nv12;
    BYTE* uvPlane = nv12 + kLumaBytes;

    for (UINT32 y = 0; y < kHeight; ++y) {
        for (UINT32 x = 0; x < kWidth; ++x) {
            const BYTE* pixel = bgra + ((y * kWidth + x) * 4);
            const int b = pixel[0];
            const int g = pixel[1];
            const int r = pixel[2];
            yPlane[y * kWidth + x] = ClampToByte(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
        }
    }

    for (UINT32 y = 0; y < kHeight; y += 2) {
        for (UINT32 x = 0; x < kWidth; x += 2) {
            int uSum = 0;
            int vSum = 0;
            for (UINT32 dy = 0; dy < 2; ++dy) {
                for (UINT32 dx = 0; dx < 2; ++dx) {
                    const BYTE* pixel = bgra + (((y + dy) * kWidth + (x + dx)) * 4);
                    const int b = pixel[0];
                    const int g = pixel[1];
                    const int r = pixel[2];
                    uSum += ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    vSum += ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                }
            }
            const UINT32 uvIndex = (y / 2) * kWidth + x;
            uvPlane[uvIndex] = ClampToByte(uSum / 4);
            uvPlane[uvIndex + 1] = ClampToByte(vSum / 4);
        }
    }
}

void Nv12ToYuy2(const BYTE* nv12, BYTE* yuy2, UINT32 width, UINT32 height) {
    const BYTE* yPlane = nv12;
    const BYTE* uvPlane = nv12 + width * height;

    for (UINT32 y = 0; y < height; ++y) {
        const BYTE* yRow = yPlane + (y * width);
        const BYTE* uvRow = uvPlane + ((y / 2) * width);
        BYTE* outRow = yuy2 + (y * width * 2);
        for (UINT32 x = 0; x < width; x += 2) {
            const BYTE y0 = yRow[x];
            const BYTE y1 = yRow[x + 1];
            const BYTE u = uvRow[x];
            const BYTE v = uvRow[x + 1];
            const UINT32 out = x * 2;
            outRow[out] = y0;
            outRow[out + 1] = u;
            outRow[out + 2] = y1;
            outRow[out + 3] = v;
        }
    }
}

void ScaleNv12(const BYTE* source, UINT32 sourceWidth, UINT32 sourceHeight, BYTE* destination, UINT32 destWidth, UINT32 destHeight) {
    if (source == nullptr || destination == nullptr || sourceWidth == 0 || sourceHeight == 0 || destWidth == 0 || destHeight == 0) return;

    BYTE* dstY = destination;
    BYTE* dstUV = destination + destWidth * destHeight;
    const BYTE* srcY = source;
    const BYTE* srcUV = source + sourceWidth * sourceHeight;

    memset(dstY, 16, destWidth * destHeight);
    memset(dstUV, 128, destWidth * destHeight / 2);

    UINT32 fitWidth = destWidth;
    UINT32 fitHeight = static_cast<UINT32>((static_cast<UINT64>(destWidth) * sourceHeight) / sourceWidth);
    if (fitHeight > destHeight) {
        fitHeight = destHeight;
        fitWidth = static_cast<UINT32>((static_cast<UINT64>(destHeight) * sourceWidth) / sourceHeight);
    }
    fitWidth = (std::max)(2u, fitWidth & ~1u);
    fitHeight = (std::max)(2u, fitHeight & ~1u);

    const UINT32 offsetX = ((destWidth - fitWidth) / 2) & ~1u;
    const UINT32 offsetY = ((destHeight - fitHeight) / 2) & ~1u;

    for (UINT32 y = 0; y < fitHeight; ++y) {
        const UINT32 srcRow = static_cast<UINT32>((static_cast<UINT64>(y) * sourceHeight) / fitHeight);
        BYTE* dstRow = dstY + (offsetY + y) * destWidth + offsetX;
        for (UINT32 x = 0; x < fitWidth; ++x) {
            const UINT32 srcCol = static_cast<UINT32>((static_cast<UINT64>(x) * sourceWidth) / fitWidth);
            dstRow[x] = srcY[srcRow * sourceWidth + srcCol];
        }
    }

    for (UINT32 y = 0; y < fitHeight / 2; ++y) {
        const UINT32 srcRow = static_cast<UINT32>((static_cast<UINT64>(y) * (sourceHeight / 2)) / (fitHeight / 2));
        BYTE* dstRow = dstUV + ((offsetY / 2) + y) * destWidth + offsetX;
        for (UINT32 x = 0; x < fitWidth; x += 2) {
            const UINT32 srcCol = static_cast<UINT32>((static_cast<UINT64>(x) * sourceWidth) / fitWidth) & ~1u;
            const UINT32 srcIndex = srcRow * sourceWidth + srcCol;
            dstRow[x] = srcUV[srcIndex];
            dstRow[x + 1] = srcUV[srcIndex + 1];
        }
    }
}

UINT32 VisibleSourceHeight(UINT32 sourceWidth, UINT32 sourceHeight, UINT32 requestedWidth, UINT32 requestedHeight) {
    if (sourceWidth == 0 || sourceHeight == 0 || requestedWidth == 0 || requestedHeight == 0) {
        return sourceHeight;
    }

    const UINT32 expectedHeight = static_cast<UINT32>(
        (static_cast<UINT64>(sourceWidth) * requestedHeight + requestedWidth / 2) / requestedWidth);
    if (expectedHeight > 0 && expectedHeight < sourceHeight && sourceHeight - expectedHeight <= 16) {
        return expectedHeight & ~1u;
    }
    return sourceHeight;
}

DWORD VisibleNv12Bytes(UINT32 width, UINT32 height) {
    return width * height * 3 / 2;
}

bool CopyVisibleNv12(
    const BYTE* source,
    UINT32 sourceWidth,
    UINT32 sourceHeight,
    BYTE* destination,
    DWORD destinationLength,
    UINT32 destWidth,
    UINT32 destHeight) {
    if (source == nullptr || destination == nullptr) return false;
    if (sourceWidth == 0 || sourceHeight == 0 || destWidth == 0 || destHeight == 0) return false;
    if (sourceWidth != destWidth) return false;

    const UINT32 visibleHeight = VisibleSourceHeight(sourceWidth, sourceHeight, destWidth, destHeight);
    if (visibleHeight != destHeight) return false;

    const DWORD destBytes = Nv12Bytes(destWidth, destHeight);
    if (destinationLength < destBytes) return false;

    if (sourceHeight == destHeight) {
        memcpy(destination, source, destBytes);
        return true;
    }

    const DWORD destYBytes = destWidth * destHeight;
    const DWORD destUvBytes = destYBytes / 2;
    const DWORD sourceYBytes = sourceWidth * sourceHeight;

    memcpy(destination, source, destYBytes);
    memcpy(destination + destYBytes, source + sourceYBytes, destUvBytes);
    return true;
}

HRESULT CopySampleToCameraNv12(IMFSample* sample, UINT32 sourceWidth, UINT32 sourceHeight, std::vector<BYTE>& frameBuffer) {
    if (sample == nullptr || sourceWidth == 0 || sourceHeight == 0) return E_INVALIDARG;

    ComPtr<IMFMediaBuffer> buffer;
    ComPtr<IMF2DBuffer2> buffer2D;
    HRESULT hr = sample->ConvertToContiguousBuffer(&buffer);
    if (FAILED(hr)) return hr;

    BYTE* data = nullptr;
    DWORD maxLength = 0;
    DWORD currentLength = 0;
    hr = buffer->Lock(&data, &maxLength, &currentLength);
    if (FAILED(hr)) return hr;

    const DWORD sourceBytes = sourceWidth * sourceHeight * 3 / 2;
    if (currentLength >= sourceBytes) {
        frameBuffer.resize(sourceBytes);
        memcpy(frameBuffer.data(), data, sourceBytes);
    }

    buffer->Unlock();
    return currentLength >= sourceBytes ? S_OK : MF_E_BUFFERTOOSMALL;
}

class H264FrameDecoder {
public:
    explicit H264FrameDecoder(bool useGpuDecode) : useGpuDecode_(useGpuDecode) {
    }

    HRESULT Initialize() {
        HRESULT hr = CoCreateInstance(CLSID_CMSH264DecoderMFT, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&decoder_));
        if (FAILED(hr)) return hr;
        if (useGpuDecode_) {
            InitializeD3DManager();
        }
        EnableLowLatencyMode();

        ComPtr<IMFMediaType> inputType;
        hr = MFCreateMediaType(&inputType);
        if (FAILED(hr)) return hr;
        hr = inputType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video);
        if (FAILED(hr)) return hr;
        hr = inputType->SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264);
        if (FAILED(hr)) return hr;
        hr = decoder_->SetInputType(0, inputType.Get(), 0);
        if (FAILED(hr)) return hr;

        decoder_->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
        decoder_->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        decoder_->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        return S_OK;
    }

    HRESULT Decode(const BYTE* data, DWORD length, DecodedFrame& decodedFrame) {
        if (decoder_ == nullptr || data == nullptr || length == 0) return E_INVALIDARG;

        ComPtr<IMFSample> inputSample;
        ComPtr<IMFMediaBuffer> inputBuffer;
        HRESULT hr = MFCreateSample(&inputSample);
        if (FAILED(hr)) return hr;
        hr = MFCreateMemoryBuffer(length, &inputBuffer);
        if (FAILED(hr)) return hr;

        BYTE* inputData = nullptr;
        DWORD maxLength = 0;
        hr = inputBuffer->Lock(&inputData, &maxLength, nullptr);
        if (FAILED(hr)) return hr;
        memcpy(inputData, data, length);
        inputBuffer->Unlock();
        inputBuffer->SetCurrentLength(length);
        inputSample->AddBuffer(inputBuffer.Get());
        inputSample->SetSampleTime(MFGetSystemTime());
        inputSample->SetSampleDuration(kFrameDuration);

        hr = decoder_->ProcessInput(0, inputSample.Get(), 0);
        if (hr == MF_E_NOTACCEPTING) {
            Drain(decodedFrame);
            hr = decoder_->ProcessInput(0, inputSample.Get(), 0);
        }
        if (FAILED(hr)) return hr;

        return Drain(decodedFrame);
    }

private:
    void InitializeD3DManager() {
        UINT flags = D3D11_CREATE_DEVICE_VIDEO_SUPPORT | D3D11_CREATE_DEVICE_BGRA_SUPPORT;
#if defined(_DEBUG)
        flags |= D3D11_CREATE_DEVICE_DEBUG;
#endif
        D3D_FEATURE_LEVEL featureLevels[] = {
            D3D_FEATURE_LEVEL_11_1,
            D3D_FEATURE_LEVEL_11_0,
            D3D_FEATURE_LEVEL_10_1,
            D3D_FEATURE_LEVEL_10_0,
        };
        D3D_FEATURE_LEVEL featureLevel{};
        HRESULT hr = D3D11CreateDevice(
            nullptr,
            D3D_DRIVER_TYPE_HARDWARE,
            nullptr,
            flags,
            featureLevels,
            ARRAYSIZE(featureLevels),
            D3D11_SDK_VERSION,
            &d3dDevice_,
            &featureLevel,
            nullptr);
        if (FAILED(hr)) {
#if defined(_DEBUG)
            flags &= ~D3D11_CREATE_DEVICE_DEBUG;
            hr = D3D11CreateDevice(
                nullptr,
                D3D_DRIVER_TYPE_HARDWARE,
                nullptr,
                flags,
                featureLevels,
                ARRAYSIZE(featureLevels),
                D3D11_SDK_VERSION,
                &d3dDevice_,
                &featureLevel,
                nullptr);
#endif
        }
        if (FAILED(hr)) {
            LogLine(L"D3D11 hardware decoder device creation failed; using decoder default path.");
            useGpuDecode_ = false;
            return;
        }
        d3dDevice_->GetImmediateContext(&d3dContext_);

        hr = MFCreateDXGIDeviceManager(&dxgiResetToken_, &dxgiDeviceManager_);
        if (FAILED(hr)) {
            LogLine(L"MFCreateDXGIDeviceManager failed; using decoder default path.");
            d3dDevice_.Reset();
            d3dContext_.Reset();
            useGpuDecode_ = false;
            return;
        }
        hr = dxgiDeviceManager_->ResetDevice(d3dDevice_.Get(), dxgiResetToken_);
        if (FAILED(hr)) {
            LogLine(L"DXGI device manager ResetDevice failed; using decoder default path.");
            dxgiDeviceManager_.Reset();
            d3dDevice_.Reset();
            d3dContext_.Reset();
            useGpuDecode_ = false;
            return;
        }

        hr = decoder_->ProcessMessage(MFT_MESSAGE_SET_D3D_MANAGER, reinterpret_cast<ULONG_PTR>(dxgiDeviceManager_.Get()));
        if (SUCCEEDED(hr)) {
            wchar_t message[128]{};
            StringCchPrintfW(message, ARRAYSIZE(message), L"H.264 decoder D3D11/DXVA path requested. featureLevel=0x%X", featureLevel);
            LogLine(message);
            d3dDecodeEnabled_ = true;
        } else {
            LogLine(L"H.264 decoder rejected D3D manager; using decoder default path.");
            dxgiDeviceManager_.Reset();
            d3dDevice_.Reset();
            d3dContext_.Reset();
            useGpuDecode_ = false;
        }
    }

    void EnableLowLatencyMode() {
        ComPtr<ICodecAPI> codecApi;
        if (SUCCEEDED(decoder_.As(&codecApi))) {
            VARIANT value;
            VariantInit(&value);
            value.vt = VT_BOOL;
            value.boolVal = VARIANT_TRUE;
            codecApi->SetValue(&CODECAPI_AVLowLatencyMode, &value);
            VariantClear(&value);
            LogLine(L"H.264 decoder low latency mode requested.");
        }

        ComPtr<IMFAttributes> attributes;
        if (SUCCEEDED(decoder_.As(&attributes))) {
            attributes->SetUINT32(MF_LOW_LATENCY, TRUE);
        }
    }

    HRESULT EnsureOutputType() {
        if (outputTypeSet_) return S_OK;
        if (decoder_ == nullptr) return MF_E_NOT_INITIALIZED;

        for (DWORD index = 0;; ++index) {
            ComPtr<IMFMediaType> type;
            HRESULT hr = decoder_->GetOutputAvailableType(0, index, &type);
            if (hr == MF_E_NO_MORE_TYPES) break;
            if (FAILED(hr)) return hr;

            GUID subtype = GUID_NULL;
            if (SUCCEEDED(type->GetGUID(MF_MT_SUBTYPE, &subtype)) && subtype == MFVideoFormat_NV12) {
                hr = decoder_->SetOutputType(0, type.Get(), 0);
                if (FAILED(hr)) return hr;
                MFGetAttributeSize(type.Get(), MF_MT_FRAME_SIZE, &outputWidth_, &outputHeight_);
                outputTypeSet_ = true;
                LogOutputType();
                return S_OK;
            }
        }
        return MF_E_INVALIDMEDIATYPE;
    }

    HRESULT Drain(DecodedFrame& decodedFrame) {
        if (decoder_ == nullptr) return MF_E_NOT_INITIALIZED;

        HRESULT hr = EnsureOutputType();
        if (hr == MF_E_TRANSFORM_TYPE_NOT_SET || hr == MF_E_INVALIDMEDIATYPE) {
            return S_FALSE;
        }
        if (FAILED(hr)) return hr;

        while (true) {
            MFT_OUTPUT_STREAM_INFO streamInfo{};
            hr = decoder_->GetOutputStreamInfo(0, &streamInfo);
            if (FAILED(hr)) return hr;

            ComPtr<IMFSample> outputSample;
            ComPtr<IMFMediaBuffer> outputBuffer;
            const bool decoderProvidesSamples =
                (streamInfo.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES) != 0 ||
                (streamInfo.dwFlags & MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES) != 0;
            if (!d3dDecodeEnabled_ || !decoderProvidesSamples) {
                hr = MFCreateSample(&outputSample);
                if (FAILED(hr)) return hr;
                hr = MFCreateMemoryBuffer(streamInfo.cbSize ? streamInfo.cbSize : (outputWidth_ * outputHeight_ * 3 / 2), &outputBuffer);
                if (FAILED(hr)) return hr;
                hr = outputSample->AddBuffer(outputBuffer.Get());
                if (FAILED(hr)) return hr;
            }

            MFT_OUTPUT_DATA_BUFFER output{};
            output.dwStreamID = 0;
            output.pSample = outputSample.Get();
            DWORD status = 0;
            hr = decoder_->ProcessOutput(0, 1, &output, &status);
            if (output.pEvents != nullptr) output.pEvents->Release();

            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
                return decodedFrame.cpuNv12.empty() && decodedFrame.gpuTexture == nullptr ? S_FALSE : S_OK;
            }
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                outputTypeSet_ = false;
                hr = EnsureOutputType();
                if (FAILED(hr)) return hr;
                continue;
            }
            if (FAILED(hr)) return hr;

            ComPtr<IMFSample> producedSample;
            if (decoderProvidesSamples && output.pSample != nullptr) {
                producedSample.Attach(output.pSample);
                output.pSample = nullptr;
            } else {
                producedSample = outputSample;
            }
            if (producedSample == nullptr) return MF_E_TRANSFORM_NEED_MORE_INPUT;

            if (d3dDecodeEnabled_) {
                DecodedFrame candidate;
                hr = CopySampleToGpuTexture(producedSample.Get(), candidate, true);
                if (SUCCEEDED(hr)) {
                    decodedFrame = candidate;
                    continue;
                }
                LogLine(L"GPU decoded sample was not a DXGI texture; falling back to CPU copy for this sample.");
            }

            std::vector<BYTE> candidate;
            hr = CopySampleToCameraNv12(producedSample.Get(), outputWidth_, outputHeight_, candidate);
            if (SUCCEEDED(hr)) {
                decodedFrame.cpuNv12.swap(candidate);
                decodedFrame.cpuWidth = outputWidth_;
                decodedFrame.cpuHeight = outputHeight_;
            }
        }
    }

    HRESULT CopySampleToGpuTexture(IMFSample* sample, DecodedFrame& decodedFrame, bool includeCpuCopy) {
        if (sample == nullptr || d3dDevice_ == nullptr || d3dContext_ == nullptr) return E_INVALIDARG;

        ComPtr<IMFMediaBuffer> buffer;
        HRESULT hr = sample->GetBufferByIndex(0, &buffer);
        if (FAILED(hr)) return hr;

        ComPtr<IMFDXGIBuffer> dxgiBuffer;
        hr = buffer.As(&dxgiBuffer);
        if (FAILED(hr)) return hr;

        ComPtr<ID3D11Texture2D> sourceTexture;
        hr = dxgiBuffer->GetResource(IID_PPV_ARGS(&sourceTexture));
        if (FAILED(hr)) return hr;

        UINT subresource = 0;
        dxgiBuffer->GetSubresourceIndex(&subresource);

        if (includeCpuCopy) {
            HRESULT cpuCopyHr = CopyTextureToCpuNv12(sourceTexture.Get(), decodedFrame);
            if (FAILED(cpuCopyHr)) {
                return cpuCopyHr;
            }
            if (!IsDirectDxgiSamplesRequested()) {
                return S_OK;
            }
        }

        D3D11_TEXTURE2D_DESC sourceDesc{};
        sourceTexture->GetDesc(&sourceDesc);

        D3D11_TEXTURE2D_DESC targetDesc = sourceDesc;
        targetDesc.MipLevels = 1;
        targetDesc.ArraySize = 1;
        targetDesc.Usage = D3D11_USAGE_DEFAULT;
        targetDesc.CPUAccessFlags = 0;
        targetDesc.BindFlags = D3D11_BIND_SHADER_RESOURCE;
        targetDesc.MiscFlags = 0;

        if (gpuTextureRing_.size() != kGpuTextureRingSize) {
            gpuTextureRing_.clear();
            gpuTextureRing_.resize(kGpuTextureRingSize);
            gpuTextureIndex_ = 0;
        }

        auto& targetTexture = gpuTextureRing_[gpuTextureIndex_];
        bool recreateTexture = targetTexture == nullptr;
        if (!recreateTexture) {
            D3D11_TEXTURE2D_DESC currentDesc{};
            targetTexture->GetDesc(&currentDesc);
            recreateTexture =
                currentDesc.Width != targetDesc.Width ||
                currentDesc.Height != targetDesc.Height ||
                currentDesc.Format != targetDesc.Format;
        }
        if (recreateTexture) {
            targetTexture.Reset();
            hr = d3dDevice_->CreateTexture2D(&targetDesc, nullptr, &targetTexture);
            if (FAILED(hr)) return hr;
            wchar_t message[160]{};
            StringCchPrintfW(
                message,
                ARRAYSIZE(message),
                L"Created GPU camera texture: %ux%u format=%u",
                targetDesc.Width,
                targetDesc.Height,
                static_cast<unsigned int>(targetDesc.Format));
            LogLine(message);
        }

        D3D11_BOX sourceBox{};
        sourceBox.left = 0;
        sourceBox.top = 0;
        sourceBox.front = 0;
        sourceBox.right = sourceDesc.Width;
        sourceBox.bottom = sourceDesc.Height;
        sourceBox.back = 1;
        d3dContext_->CopySubresourceRegion(targetTexture.Get(), 0, 0, 0, 0, sourceTexture.Get(), subresource, &sourceBox);
        d3dContext_->Flush();

        decodedFrame.gpuTexture = targetTexture;
        decodedFrame.gpuSubresource = 0;
        decodedFrame.gpuWidth = sourceDesc.Width;
        decodedFrame.gpuHeight = sourceDesc.Height;
        gpuTextureIndex_ = (gpuTextureIndex_ + 1) % kGpuTextureRingSize;
        return S_OK;
    }

    HRESULT CopyTextureToCpuNv12(ID3D11Texture2D* texture, DecodedFrame& decodedFrame) {
        if (texture == nullptr || d3dDevice_ == nullptr || d3dContext_ == nullptr) return E_INVALIDARG;

        D3D11_TEXTURE2D_DESC desc{};
        texture->GetDesc(&desc);
        if (desc.Width == 0 || desc.Height == 0) return MF_E_INVALID_FORMAT;

        bool recreate = stagingTexture_ == nullptr;
        if (!recreate) {
            D3D11_TEXTURE2D_DESC current{};
            stagingTexture_->GetDesc(&current);
            recreate =
                current.Width != desc.Width ||
                current.Height != desc.Height ||
                current.Format != desc.Format;
        }
        if (recreate) {
            D3D11_TEXTURE2D_DESC stagingDesc = desc;
            stagingDesc.Usage = D3D11_USAGE_STAGING;
            stagingDesc.BindFlags = 0;
            stagingDesc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
            stagingDesc.MiscFlags = 0;
            stagingTexture_.Reset();
            HRESULT hr = d3dDevice_->CreateTexture2D(&stagingDesc, nullptr, &stagingTexture_);
            if (FAILED(hr)) return hr;
        }

        d3dContext_->CopyResource(stagingTexture_.Get(), texture);
        D3D11_MAPPED_SUBRESOURCE mapped{};
        HRESULT hr = d3dContext_->Map(stagingTexture_.Get(), 0, D3D11_MAP_READ, 0, &mapped);
        if (FAILED(hr)) return hr;

        const DWORD outputBytes = Nv12Bytes(desc.Width, desc.Height);
        decodedFrame.cpuNv12.resize(outputBytes);
        BYTE* destination = decodedFrame.cpuNv12.data();
        const BYTE* source = static_cast<const BYTE*>(mapped.pData);
        for (UINT32 row = 0; row < desc.Height; ++row) {
            memcpy(destination + row * desc.Width, source + row * mapped.RowPitch, desc.Width);
        }
        BYTE* destinationUv = destination + desc.Width * desc.Height;
        const BYTE* sourceUvBase = source + mapped.RowPitch * desc.Height;
        for (UINT32 row = 0; row < desc.Height / 2; ++row) {
            memcpy(destinationUv + row * desc.Width, sourceUvBase + row * mapped.RowPitch, desc.Width);
        }
        d3dContext_->Unmap(stagingTexture_.Get(), 0);
        decodedFrame.cpuWidth = desc.Width;
        decodedFrame.cpuHeight = desc.Height;
        return S_OK;
    }

    void LogOutputType() {
        wchar_t message[160]{};
        StringCchPrintfW(message, ARRAYSIZE(message), L"H.264 decoder output: %ux%u NV12", outputWidth_, outputHeight_);
        LogLine(message);
    }

    ComPtr<IMFTransform> decoder_;
    ComPtr<ID3D11Device> d3dDevice_;
    ComPtr<ID3D11DeviceContext> d3dContext_;
    ComPtr<IMFDXGIDeviceManager> dxgiDeviceManager_;
    static constexpr size_t kGpuTextureRingSize = 3;
    std::vector<ComPtr<ID3D11Texture2D>> gpuTextureRing_;
    ComPtr<ID3D11Texture2D> stagingTexture_;
    size_t gpuTextureIndex_ = 0;
    UINT dxgiResetToken_ = 0;
    bool useGpuDecode_ = false;
    bool d3dDecodeEnabled_ = false;
    bool outputTypeSet_ = false;
    UINT32 outputWidth_ = kWidth;
    UINT32 outputHeight_ = kHeight;
};

class H264Receiver {
public:
    static H264Receiver& Instance() {
        static H264Receiver receiver;
        return receiver;
    }

    void EnsureStarted() {
        bool expected = false;
        if (started_.compare_exchange_strong(expected, true)) {
            LogLine(L"H.264 receiver starting.");
            worker_ = std::thread([this]() { Run(); });
            worker_.detach();
        }
    }

    bool CopyLatestFrame(BYTE* destination, DWORD length, UINT32& width, UINT32& height) {
        if (destination == nullptr) return false;
        std::lock_guard<std::mutex> lock(frameMutex_);
        if (GetLatestFrameAgeMsLocked() > kMaxReusableFrameAgeMs) return false;
        const DWORD bytes = Nv12Bytes(latestFrameWidth_, latestFrameHeight_);
        if (latestFrame_.empty() || latestFrame_.size() != bytes || length < bytes) return false;
        memcpy(destination, latestFrame_.data(), bytes);
        width = latestFrameWidth_;
        height = latestFrameHeight_;
        return true;
    }

    bool WaitForLatestFrame(BYTE* destination, DWORD length, UINT64& lastSeenFrameSequence, DWORD timeoutMs, DWORD& frameAgeMs, UINT32& width, UINT32& height) {
        if (destination == nullptr) return false;
        frameAgeMs = 0;

        std::unique_lock<std::mutex> lock(frameMutex_);
        frameCondition_.wait_for(
            lock,
            std::chrono::milliseconds(timeoutMs),
            [&]() {
                return !latestFrame_.empty() && frameSequence_ != lastSeenFrameSequence;
            });
        frameAgeMs = GetLatestFrameAgeMsLocked();
        if (frameAgeMs > kMaxReusableFrameAgeMs) return false;
        const DWORD bytes = Nv12Bytes(latestFrameWidth_, latestFrameHeight_);
        if (latestFrame_.empty() || latestFrame_.size() != bytes || length < bytes) return false;
        memcpy(destination, latestFrame_.data(), bytes);
        width = latestFrameWidth_;
        height = latestFrameHeight_;
        lastSeenFrameSequence = frameSequence_;
        return true;
    }

    bool WaitForLatestFrameForRequest(
        BYTE* directDestination,
        DWORD directLength,
        BYTE* scratchDestination,
        DWORD scratchLength,
        UINT32 requestedWidth,
        UINT32 requestedHeight,
        UINT64& lastSeenFrameSequence,
        DWORD timeoutMs,
        DWORD& frameAgeMs,
        UINT32& width,
        UINT32& height,
        bool& copiedDirectly) {
        if (directDestination == nullptr || scratchDestination == nullptr) return false;
        frameAgeMs = 0;
        copiedDirectly = false;

        std::unique_lock<std::mutex> lock(frameMutex_);
        frameCondition_.wait_for(
            lock,
            std::chrono::milliseconds(timeoutMs),
            [&]() {
                return !latestFrame_.empty() && frameSequence_ != lastSeenFrameSequence;
            });
        frameAgeMs = GetLatestFrameAgeMsLocked();
        if (frameAgeMs > kMaxReusableFrameAgeMs) return false;
        const DWORD bytes = Nv12Bytes(latestFrameWidth_, latestFrameHeight_);
        if (latestFrame_.empty() || latestFrame_.size() != bytes) return false;

        width = latestFrameWidth_;
        height = latestFrameHeight_;
        if (CopyVisibleNv12(
            latestFrame_.data(),
            width,
            height,
            directDestination,
            directLength,
            requestedWidth,
            requestedHeight)) {
            copiedDirectly = true;
        } else {
            if (scratchLength < bytes) return false;
            memcpy(scratchDestination, latestFrame_.data(), bytes);
        }
        lastSeenFrameSequence = frameSequence_;
        return true;
    }

    bool WaitForLatestGpuFrame(
        ID3D11Texture2D** texture,
        UINT& subresource,
        UINT64& lastSeenFrameSequence,
        DWORD timeoutMs,
        DWORD& frameAgeMs,
        UINT32& width,
        UINT32& height) {
        if (texture == nullptr) return false;
        *texture = nullptr;
        subresource = 0;
        frameAgeMs = 0;

        std::unique_lock<std::mutex> lock(frameMutex_);
        frameCondition_.wait_for(
            lock,
            std::chrono::milliseconds(timeoutMs),
            [&]() {
                return latestGpuTexture_ != nullptr && frameSequence_ != lastSeenFrameSequence;
            });
        frameAgeMs = GetLatestFrameAgeMsLocked();
        if (frameAgeMs > kMaxReusableFrameAgeMs) return false;
        if (latestGpuTexture_ == nullptr) return false;
        *texture = latestGpuTexture_.Get();
        (*texture)->AddRef();
        subresource = latestGpuSubresource_;
        width = latestGpuWidth_;
        height = latestGpuHeight_;
        lastSeenFrameSequence = frameSequence_;
        return true;
    }

    bool CopyLatestGpuFrame(
        ID3D11Texture2D** texture,
        UINT& subresource,
        DWORD& frameAgeMs,
        UINT32& width,
        UINT32& height) {
        if (texture == nullptr) return false;
        *texture = nullptr;
        subresource = 0;
        frameAgeMs = 0;

        std::lock_guard<std::mutex> lock(frameMutex_);
        frameAgeMs = GetLatestFrameAgeMsLocked();
        if (frameAgeMs > kMaxReusableFrameAgeMs) return false;
        if (latestGpuTexture_ == nullptr) return false;
        *texture = latestGpuTexture_.Get();
        (*texture)->AddRef();
        subresource = latestGpuSubresource_;
        width = latestGpuWidth_;
        height = latestGpuHeight_;
        return true;
    }

private:
    H264Receiver() = default;

    void Run() {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        MFStartup(MF_VERSION);

        for (;;) {
            HRESULT hr = ReadH264Frames();
            if (FAILED(hr)) {
                wchar_t message[160]{};
                StringCchPrintfW(message, ARRAYSIZE(message), L"H.264 stream failed: 0x%08X", static_cast<unsigned int>(hr));
                LogLine(message);
                ClearLatestFrame();
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(800));
        }
    }

    HRESULT ReadH264Frames() {
        const bool useGpuDecode = IsGpuDecodeRequested();
        LogLine(useGpuDecode ? L"H.264 receiver decode mode: GPU experimental." : L"H.264 receiver decode mode: CPU fallback.");
        H264FrameDecoder decoder(useGpuDecode);
        HRESULT hr = decoder.Initialize();
        if (FAILED(hr)) return hr;

        HINTERNET session = WinHttpOpen(
            L"PhoneWebcamSource/1.0",
            WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
            WINHTTP_NO_PROXY_NAME,
            WINHTTP_NO_PROXY_BYPASS,
            0);
        if (session == nullptr) return HRESULT_FROM_WIN32(GetLastError());
        LogLine(L"Connecting to http://127.0.0.1:8080/h264frames");

        HINTERNET connect = WinHttpConnect(session, L"127.0.0.1", 8080, 0);
        if (connect == nullptr) {
            hr = HRESULT_FROM_WIN32(GetLastError());
            WinHttpCloseHandle(session);
            return hr;
        }

        HINTERNET request = WinHttpOpenRequest(connect, L"GET", L"/h264frames", nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, 0);
        if (request == nullptr) {
            hr = HRESULT_FROM_WIN32(GetLastError());
            WinHttpCloseHandle(connect);
            WinHttpCloseHandle(session);
            return hr;
        }

        WinHttpSetTimeouts(request, 3000, 3000, 3000, 3000);
        BOOL ok = WinHttpSendRequest(request, WINHTTP_NO_ADDITIONAL_HEADERS, 0, nullptr, 0, 0, 0);
        if (ok) ok = WinHttpReceiveResponse(request, nullptr);
        if (!ok) {
            hr = HRESULT_FROM_WIN32(GetLastError());
            WinHttpCloseHandle(request);
            WinHttpCloseHandle(connect);
            WinHttpCloseHandle(session);
            return hr;
        }
        LogLine(L"H.264 HTTP response received.");

        while (true) {
            BYTE lengthBytes[4]{};
            hr = ReadExact(request, lengthBytes, sizeof(lengthBytes));
            if (FAILED(hr)) break;
            const DWORD frameLength =
                (static_cast<DWORD>(lengthBytes[0]) << 24) |
                (static_cast<DWORD>(lengthBytes[1]) << 16) |
                (static_cast<DWORD>(lengthBytes[2]) << 8) |
                static_cast<DWORD>(lengthBytes[3]);
            if (frameLength == 0 || frameLength > 2 * 1024 * 1024) {
                hr = MF_E_INVALID_FORMAT;
                break;
            }

            if (encodedFrameBuffer_.size() < frameLength) {
                encodedFrameBuffer_.resize(frameLength);
            }
            const auto readStart = std::chrono::steady_clock::now();
            hr = ReadExact(request, encodedFrameBuffer_.data(), frameLength);
            const auto readEnd = std::chrono::steady_clock::now();
            if (FAILED(hr)) break;

            DecodedFrame decoded;
            const auto decodeStart = std::chrono::steady_clock::now();
            hr = decoder.Decode(encodedFrameBuffer_.data(), frameLength, decoded);
            const auto decodeEnd = std::chrono::steady_clock::now();
            const DWORD decodedCpuBytes = Nv12Bytes(decoded.cpuWidth, decoded.cpuHeight);
            if (SUCCEEDED(hr) && ((decodedCpuBytes > 0 && decoded.cpuNv12.size() == decodedCpuBytes) || decoded.gpuTexture != nullptr)) {
                const auto storeStart = std::chrono::steady_clock::now();
                std::lock_guard<std::mutex> lock(frameMutex_);
                if (decoded.gpuTexture != nullptr) {
                    latestGpuTexture_ = decoded.gpuTexture;
                    latestGpuSubresource_ = decoded.gpuSubresource;
                    latestGpuWidth_ = decoded.gpuWidth;
                    latestGpuHeight_ = decoded.gpuHeight;
                    const DWORD gpuCpuBytes = Nv12Bytes(decoded.cpuWidth, decoded.cpuHeight);
                    if (gpuCpuBytes > 0 && decoded.cpuNv12.size() == gpuCpuBytes) {
                        latestFrame_ = std::move(decoded.cpuNv12);
                        latestFrameWidth_ = decoded.cpuWidth;
                        latestFrameHeight_ = decoded.cpuHeight;
                    } else {
                        latestFrame_.clear();
                        latestFrameWidth_ = 0;
                        latestFrameHeight_ = 0;
                    }
                    latestFrameSourceIsGpu_ = true;
                } else {
                    latestFrame_ = std::move(decoded.cpuNv12);
                    latestFrameWidth_ = decoded.cpuWidth;
                    latestFrameHeight_ = decoded.cpuHeight;
                    latestGpuTexture_.Reset();
                    latestGpuSubresource_ = 0;
                    latestGpuWidth_ = 0;
                    latestGpuHeight_ = 0;
                    latestFrameSourceIsGpu_ = false;
                }
                latestFrameTime_ = std::chrono::steady_clock::now();
                frameSequence_++;
                frameCondition_.notify_all();
                const auto storeEnd = std::chrono::steady_clock::now();
                decodedFrames_++;
                readMicrosAccum_ += MicrosBetween(readStart, readEnd);
                decodeMicrosAccum_ += MicrosBetween(decodeStart, decodeEnd);
                storeMicrosAccum_ += MicrosBetween(storeStart, storeEnd);
                encodedBytesAccum_ += frameLength;
                if (decodedFrames_ == 1 || decodedFrames_ % 60 == 0) {
                    const auto now = std::chrono::steady_clock::now();
                    double fps = 0.0;
                    if (lastDecodeLogTime_.time_since_epoch().count() != 0) {
                        const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(now - lastDecodeLogTime_).count();
                        if (elapsedMs > 0) fps = 60000.0 / static_cast<double>(elapsedMs);
                    }
                    lastDecodeLogTime_ = now;
                    const unsigned long long framesForAverage = decodedFrames_ == 1 ? 1 : 60;
                    const double readMs = readMicrosAccum_ / 1000.0 / framesForAverage;
                    const double decodeMs = decodeMicrosAccum_ / 1000.0 / framesForAverage;
                    const double storeMs = storeMicrosAccum_ / 1000.0 / framesForAverage;
                    const double avgKb = encodedBytesAccum_ / 1024.0 / framesForAverage;
                    readMicrosAccum_ = 0;
                    decodeMicrosAccum_ = 0;
                    storeMicrosAccum_ = 0;
                    encodedBytesAccum_ = 0;
                    wchar_t message[256]{};
                    StringCchPrintfW(
                        message,
                        ARRAYSIZE(message),
                        L"H.264 decoded frames: %llu, fps=%.1f, avgMs read=%.2f decode=%.2f store=%.2f, avgKB=%.1f",
                        decodedFrames_,
                        fps,
                        readMs,
                        decodeMs,
                        storeMs,
                        avgKb);
                    LogLine(message);
                }
            }
        }

        WinHttpCloseHandle(request);
        WinHttpCloseHandle(connect);
        WinHttpCloseHandle(session);
        return hr;
    }

    DWORD GetLatestFrameAgeMsLocked() const {
        if (latestFrameTime_.time_since_epoch().count() == 0) {
            return DWORD_MAX;
        }

        const auto ageMs = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - latestFrameTime_).count();
        if (ageMs < 0) {
            return 0;
        }
        if (ageMs > static_cast<long long>(DWORD_MAX)) {
            return DWORD_MAX;
        }
        return static_cast<DWORD>(ageMs);
    }

    void ClearLatestFrame() {
        std::lock_guard<std::mutex> lock(frameMutex_);
        latestFrame_.clear();
        latestFrameWidth_ = 0;
        latestFrameHeight_ = 0;
        latestGpuTexture_.Reset();
        latestGpuSubresource_ = 0;
        latestGpuWidth_ = 0;
        latestGpuHeight_ = 0;
        latestFrameSourceIsGpu_ = false;
        latestFrameTime_ = {};
        frameSequence_++;
        frameCondition_.notify_all();
    }

    HRESULT ReadExact(HINTERNET request, BYTE* destination, DWORD length) {
        DWORD total = 0;
        while (total < length) {
            DWORD read = 0;
            if (!WinHttpReadData(request, destination + total, length - total, &read)) {
                return HRESULT_FROM_WIN32(GetLastError());
            }
            if (read == 0) return HRESULT_FROM_WIN32(ERROR_HANDLE_EOF);
            total += read;
        }
        return S_OK;
    }

    std::atomic<bool> started_ = false;
    std::thread worker_;
    std::mutex frameMutex_;
    std::condition_variable frameCondition_;
    std::vector<BYTE> latestFrame_;
    UINT32 latestFrameWidth_ = 0;
    UINT32 latestFrameHeight_ = 0;
    ComPtr<ID3D11Texture2D> latestGpuTexture_;
    UINT latestGpuSubresource_ = 0;
    UINT32 latestGpuWidth_ = 0;
    UINT32 latestGpuHeight_ = 0;
    bool latestFrameSourceIsGpu_ = false;
    std::chrono::steady_clock::time_point latestFrameTime_{};
    UINT64 frameSequence_ = 0;
    unsigned long long decodedFrames_ = 0;
    std::chrono::steady_clock::time_point lastDecodeLogTime_{};
    std::vector<BYTE> encodedFrameBuffer_;
    long long readMicrosAccum_ = 0;
    long long decodeMicrosAccum_ = 0;
    long long storeMicrosAccum_ = 0;
    unsigned long long encodedBytesAccum_ = 0;
};

class MjpegReceiver {
public:
    static MjpegReceiver& Instance() {
        static MjpegReceiver receiver;
        return receiver;
    }

    void EnsureStarted() {
        bool expected = false;
        if (started_.compare_exchange_strong(expected, true)) {
            LogLine(L"MJPEG receiver starting.");
            worker_ = std::thread([this]() { Run(); });
            worker_.detach();
        }
    }

    bool CopyLatestFrame(BYTE* destination, DWORD length) {
        if (destination == nullptr || length < kImageBytes) return false;

        std::lock_guard<std::mutex> lock(frameMutex_);
        if (latestFrame_.size() != kImageBytes) return false;
        memcpy(destination, latestFrame_.data(), kImageBytes);
        return true;
    }

private:
    MjpegReceiver() = default;

    void Run() {
        CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        for (;;) {
            HRESULT hr = ReadMjpegStream();
            if (FAILED(hr)) {
                wchar_t message[128]{};
                StringCchPrintfW(message, ARRAYSIZE(message), L"MJPEG stream failed: 0x%08X", static_cast<unsigned int>(hr));
                LogLine(message);
                OutputDebugStringW(L"PhoneWebcamSource: MJPEG stream disconnected, retrying.\n");
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(800));
        }
    }

    HRESULT ReadMjpegStream() {
        HINTERNET session = WinHttpOpen(
            L"PhoneWebcamSource/1.0",
            WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
            WINHTTP_NO_PROXY_NAME,
            WINHTTP_NO_PROXY_BYPASS,
            0);
        if (session == nullptr) return HRESULT_FROM_WIN32(GetLastError());
        LogLine(L"Connecting to http://127.0.0.1:8080/mjpeg");

        HINTERNET connect = WinHttpConnect(session, L"127.0.0.1", 8080, 0);
        if (connect == nullptr) {
            HRESULT hr = HRESULT_FROM_WIN32(GetLastError());
            WinHttpCloseHandle(session);
            return hr;
        }

        HINTERNET request = WinHttpOpenRequest(
            connect,
            L"GET",
            L"/mjpeg",
            nullptr,
            WINHTTP_NO_REFERER,
            WINHTTP_DEFAULT_ACCEPT_TYPES,
            0);
        if (request == nullptr) {
            HRESULT hr = HRESULT_FROM_WIN32(GetLastError());
            WinHttpCloseHandle(connect);
            WinHttpCloseHandle(session);
            return hr;
        }

        DWORD timeoutMs = 3000;
        WinHttpSetTimeouts(request, timeoutMs, timeoutMs, timeoutMs, timeoutMs);

        BOOL ok = WinHttpSendRequest(request, WINHTTP_NO_ADDITIONAL_HEADERS, 0, nullptr, 0, 0, 0);
        if (ok) ok = WinHttpReceiveResponse(request, nullptr);
        if (!ok) {
            HRESULT hr = HRESULT_FROM_WIN32(GetLastError());
            WinHttpCloseHandle(request);
            WinHttpCloseHandle(connect);
            WinHttpCloseHandle(session);
            return hr;
        }
        LogLine(L"MJPEG HTTP response received.");

        std::vector<BYTE> buffer;
        buffer.reserve(1024 * 1024);
        BYTE chunk[8192]{};

        for (;;) {
            DWORD bytesRead = 0;
            if (!WinHttpReadData(request, chunk, sizeof(chunk), &bytesRead)) {
                HRESULT hr = HRESULT_FROM_WIN32(GetLastError());
                WinHttpCloseHandle(request);
                WinHttpCloseHandle(connect);
                WinHttpCloseHandle(session);
                return hr;
            }
            if (bytesRead == 0) break;

            buffer.insert(buffer.end(), chunk, chunk + bytesRead);
            DrainJpegFrames(buffer);
        }

        WinHttpCloseHandle(request);
        WinHttpCloseHandle(connect);
        WinHttpCloseHandle(session);
        return S_OK;
    }

    void DrainJpegFrames(std::vector<BYTE>& buffer) {
        for (;;) {
            auto start = std::search(buffer.begin(), buffer.end(), kJpegStart, kJpegStart + 2);
            if (start == buffer.end()) {
                TrimBuffer(buffer);
                return;
            }

            auto end = std::search(start + 2, buffer.end(), kJpegEnd, kJpegEnd + 2);
            if (end == buffer.end()) {
                if (start != buffer.begin()) buffer.erase(buffer.begin(), start);
                TrimBuffer(buffer);
                return;
            }

            end += 2;
            std::vector<BYTE> jpeg(start, end);
            buffer.erase(buffer.begin(), end);
            DecodeJpegToFrame(jpeg);
        }
    }

    void TrimBuffer(std::vector<BYTE>& buffer) {
        constexpr size_t kMaxBufferedBytes = 2 * 1024 * 1024;
        if (buffer.size() > kMaxBufferedBytes) {
            buffer.erase(buffer.begin(), buffer.end() - 1024);
        }
    }

    HRESULT DecodeJpegToFrame(const std::vector<BYTE>& jpeg) {
        ComPtr<IWICImagingFactory> factory;
        HRESULT hr = CoCreateInstance(
            CLSID_WICImagingFactory,
            nullptr,
            CLSCTX_INPROC_SERVER,
            IID_PPV_ARGS(&factory));
        if (FAILED(hr)) return hr;

        ComPtr<IWICStream> stream;
        hr = factory->CreateStream(&stream);
        if (FAILED(hr)) return hr;
        hr = stream->InitializeFromMemory(const_cast<BYTE*>(jpeg.data()), static_cast<DWORD>(jpeg.size()));
        if (FAILED(hr)) return hr;

        ComPtr<IWICBitmapDecoder> decoder;
        hr = factory->CreateDecoderFromStream(stream.Get(), nullptr, WICDecodeMetadataCacheOnLoad, &decoder);
        if (FAILED(hr)) return hr;

        ComPtr<IWICBitmapFrameDecode> frame;
        hr = decoder->GetFrame(0, &frame);
        if (FAILED(hr)) return hr;

        ComPtr<IWICBitmapSource> source = frame;
        ComPtr<IWICBitmapScaler> scaler;
        hr = factory->CreateBitmapScaler(&scaler);
        if (SUCCEEDED(hr)) {
            hr = scaler->Initialize(frame.Get(), kWidth, kHeight, WICBitmapInterpolationModeFant);
            if (SUCCEEDED(hr)) {
                source = scaler;
            }
        }

        ComPtr<IWICFormatConverter> converter;
        hr = factory->CreateFormatConverter(&converter);
        if (FAILED(hr)) return hr;
        hr = converter->Initialize(
            source.Get(),
            GUID_WICPixelFormat32bppBGRA,
            WICBitmapDitherTypeNone,
            nullptr,
            0.0,
            WICBitmapPaletteTypeCustom);
        if (FAILED(hr)) return hr;

        std::vector<BYTE> bgra(kWidth * kHeight * 4);
        hr = converter->CopyPixels(nullptr, kWidth * 4, static_cast<UINT>(bgra.size()), bgra.data());
        if (FAILED(hr)) return hr;

        std::vector<BYTE> frameBuffer(kImageBytes);
        BgraToNv12(bgra.data(), frameBuffer.data());

        {
            std::lock_guard<std::mutex> lock(frameMutex_);
            latestFrame_.swap(frameBuffer);
        }
        decodedFrames_++;
        if (decodedFrames_ == 1 || decodedFrames_ % 60 == 0) {
            wchar_t message[128]{};
            StringCchPrintfW(message, ARRAYSIZE(message), L"MJPEG decoded frames: %llu", decodedFrames_);
            LogLine(message);
        }
        return S_OK;
    }

    static constexpr BYTE kJpegStart[2] = {0xff, 0xd8};
    static constexpr BYTE kJpegEnd[2] = {0xff, 0xd9};

    std::atomic<bool> started_ = false;
    std::thread worker_;
    std::mutex frameMutex_;
    std::vector<BYTE> latestFrame_;
    unsigned long long decodedFrames_ = 0;
};

class PhoneWebcamMediaStream final : public IMFMediaStream2, public IKsControl {
public:
    PhoneWebcamMediaStream(PhoneWebcamMediaSource* parent, IMFStreamDescriptor* descriptor, const wchar_t* logName)
        : parent_(parent), descriptor_(descriptor), logName_(logName) {
        ++g_objectCount;
    }

    ~PhoneWebcamMediaStream() {
        Shutdown();
        --g_objectCount;
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** object) override {
        if (object == nullptr) return E_POINTER;
        *object = nullptr;

        if (riid == IID_IUnknown ||
            riid == __uuidof(IMFMediaEventGenerator) ||
            riid == __uuidof(IMFMediaStream) ||
            riid == __uuidof(IMFMediaStream2)) {
            *object = static_cast<IMFMediaStream2*>(this);
            AddRef();
            return S_OK;
        }
        if (riid == IID_MyCamKsControl) {
            *object = static_cast<IKsControl*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    STDMETHODIMP_(ULONG) AddRef() override {
        return InterlockedIncrement(&refCount_);
    }

    STDMETHODIMP_(ULONG) Release() override {
        const ULONG count = InterlockedDecrement(&refCount_);
        if (count == 0) delete this;
        return count;
    }

    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* callback, IUnknown* state) override {
        if (eventQueue_ == nullptr) return MF_E_SHUTDOWN;
        return eventQueue_->BeginGetEvent(callback, state);
    }

    STDMETHODIMP EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** event) override {
        if (eventQueue_ == nullptr) return MF_E_SHUTDOWN;
        return eventQueue_->EndGetEvent(result, event);
    }

    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** event) override {
        if (eventQueue_ == nullptr) return MF_E_SHUTDOWN;
        return eventQueue_->GetEvent(flags, event);
    }

    STDMETHODIMP QueueEvent(MediaEventType type, REFGUID extendedType, HRESULT status, const PROPVARIANT* value) override {
        if (eventQueue_ == nullptr) return MF_E_SHUTDOWN;
        return eventQueue_->QueueEventParamVar(type, extendedType, status, value);
    }

    STDMETHODIMP GetMediaSource(IMFMediaSource** mediaSource) override;

    STDMETHODIMP GetStreamDescriptor(IMFStreamDescriptor** descriptor) override {
        if (descriptor == nullptr) return E_POINTER;
        *descriptor = nullptr;
        if (isShutdown_) return MF_E_SHUTDOWN;
        if (descriptor_ == nullptr) return MF_E_NOT_INITIALIZED;
        *descriptor = descriptor_.Get();
        (*descriptor)->AddRef();
        return S_OK;
    }

    STDMETHODIMP RequestSample(IUnknown* token) override {
        if (isShutdown_) return MF_E_SHUTDOWN;
        if (!isRunning_) return MF_E_INVALIDREQUEST;

        ComPtr<IMFSample> sample;
        ComPtr<IMFMediaBuffer> buffer;
        ComPtr<IMFMediaTypeHandler> handler;
        ComPtr<IMFMediaType> currentMediaType;
        BYTE* data = nullptr;
        DWORD maxLength = 0;
        GUID subtype = MFVideoFormat_NV12;
        UINT32 requestedWidth = kWidth;
        UINT32 requestedHeight = kHeight;
        DWORD outputBytes = kImageBytes;

        HRESULT hr = descriptor_->GetMediaTypeHandler(&handler);
        if (SUCCEEDED(hr)) {
            hr = handler->GetCurrentMediaType(&currentMediaType);
        }
        if (SUCCEEDED(hr) && currentMediaType != nullptr) {
            GUID selectedSubtype = GUID_NULL;
            if (SUCCEEDED(currentMediaType->GetGUID(MF_MT_SUBTYPE, &selectedSubtype))) {
                subtype = selectedSubtype;
            }
            UINT32 mediaWidth = 0;
            UINT32 mediaHeight = 0;
            if (SUCCEEDED(MFGetAttributeSize(currentMediaType.Get(), MF_MT_FRAME_SIZE, &mediaWidth, &mediaHeight)) &&
                mediaWidth > 0 && mediaHeight > 0) {
                requestedWidth = mediaWidth;
                requestedHeight = mediaHeight;
            }
        }
        const bool outputYuy2 = subtype == MFVideoFormat_YUY2;
        if (subtype != MFVideoFormat_NV12 && !outputYuy2) {
            subtype = MFVideoFormat_NV12;
        }
        outputBytes = outputYuy2 ? Yuy2Bytes(requestedWidth, requestedHeight) : Nv12Bytes(requestedWidth, requestedHeight);

        hr = MFCreateSample(&sample);
        if (FAILED(hr)) return hr;
        H264Receiver::Instance().EnsureStarted();

        if (IsGpuDecodeRequested() && IsDirectDxgiSamplesRequested() && subtype == MFVideoFormat_NV12) {
            ComPtr<ID3D11Texture2D> gpuTexture;
            UINT gpuSubresource = 0;
            DWORD gpuFrameAgeMs = 0;
            UINT32 gpuWidth = 0;
            UINT32 gpuHeight = 0;
            bool usedGpuFrame = H264Receiver::Instance().CopyLatestGpuFrame(
                &gpuTexture,
                gpuSubresource,
                gpuFrameAgeMs,
                gpuWidth,
                gpuHeight);
            if (usedGpuFrame && gpuTexture != nullptr && gpuWidth == requestedWidth && gpuHeight == requestedHeight) {
                hr = MFCreateDXGISurfaceBuffer(
                    __uuidof(ID3D11Texture2D),
                    gpuTexture.Get(),
                    gpuSubresource,
                    FALSE,
                    &buffer);
                if (SUCCEEDED(hr)) {
                    buffer->SetCurrentLength(Nv12Bytes(requestedWidth, requestedHeight));
                    hr = sample->AddBuffer(buffer.Get());
                    if (FAILED(hr)) return hr;
                    hr = sample->SetSampleTime(MFGetSystemTime());
                    if (FAILED(hr)) return hr;
                    hr = sample->SetSampleDuration(kFrameDuration);
                    if (FAILED(hr)) return hr;
                    hr = sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE);
                    if (FAILED(hr)) return hr;
                    if (token != nullptr) {
                        hr = sample->SetUnknown(MFSampleExtension_Token, token);
                        if (FAILED(hr)) return hr;
                    }

                    ++frameIndex_;
                    if (frameIndex_ == 1 || frameIndex_ % 30 == 0) {
                        const auto now = std::chrono::steady_clock::now();
                        double fps = 0.0;
                        if (lastSampleLogTime_.time_since_epoch().count() != 0) {
                            const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(now - lastSampleLogTime_).count();
                            if (elapsedMs > 0) fps = 30000.0 / static_cast<double>(elapsedMs);
                        }
                        lastSampleLogTime_ = now;
                        wchar_t message[192]{};
                        StringCchPrintfW(
                            message,
                            ARRAYSIZE(message),
                            L"%s RequestSample queued frame: %llu, fps=%.1f, source=h264-gpu, format=NV12, ageMs=%lu",
                            logName_,
                            frameIndex_,
                            fps,
                            gpuFrameAgeMs);
                        LogLine(message);
                    }
                    return eventQueue_->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, sample.Get());
                }
                LogLine(L"MFCreateDXGISurfaceBuffer failed; falling back to CPU sample.");
            }
        }

        hr = MFCreateMemoryBuffer(outputBytes, &buffer);
        if (FAILED(hr)) return hr;
        hr = buffer->Lock(&data, &maxLength, nullptr);
        if (FAILED(hr)) return hr;

        const auto sampleStart = std::chrono::steady_clock::now();
        DWORD h264FrameAgeMs = 0;
        const DWORD nv12OutputBytes = Nv12Bytes(requestedWidth, requestedHeight);
        BYTE* nv12Destination = data;
        if (outputYuy2) {
            if (nv12OutputBuffer_.size() != nv12OutputBytes) {
                nv12OutputBuffer_.resize(nv12OutputBytes);
            }
            nv12Destination = nv12OutputBuffer_.data();
        }
        const DWORD maxSourceBytes = Nv12Bytes(4096, 2304);
        if (sourceFrameBuffer_.size() != maxSourceBytes) {
            sourceFrameBuffer_.resize(maxSourceBytes);
        }
        UINT32 sourceWidth = kWidth;
        UINT32 sourceHeight = kHeight;
        bool copiedH264Directly = false;
        const auto waitStart = std::chrono::steady_clock::now();
        bool usedH264Frame = H264Receiver::Instance().WaitForLatestFrameForRequest(
            nv12Destination,
            nv12OutputBytes,
            sourceFrameBuffer_.data(),
            static_cast<DWORD>(sourceFrameBuffer_.size()),
            requestedWidth,
            requestedHeight,
            lastH264FrameSequence_,
            50,
            h264FrameAgeMs,
            sourceWidth,
            sourceHeight,
            copiedH264Directly);
        const auto waitEnd = std::chrono::steady_clock::now();
        bool usedPhoneFrame = usedH264Frame;
        if (!usedPhoneFrame) {
            usedPhoneFrame = MjpegReceiver::Instance().CopyLatestFrame(sourceFrameBuffer_.data(), kImageBytes);
            sourceWidth = kWidth;
            sourceHeight = kHeight;
        }
        if (!usedPhoneFrame) {
            FillTestPattern(sourceFrameBuffer_.data(), kImageBytes, kWidth, kHeight, frameIndex_);
            sourceWidth = kWidth;
            sourceHeight = kHeight;
        }
        const UINT32 visibleSourceHeight = VisibleSourceHeight(sourceWidth, sourceHeight, requestedWidth, requestedHeight);
        const auto transformStart = std::chrono::steady_clock::now();
        bool scaledFrame = false;
        if (copiedH264Directly) {
            // The H.264 receiver already copied or cropped the NV12 frame into the MF buffer.
        } else if (requestedWidth == sourceWidth && requestedHeight == visibleSourceHeight) {
            CopyVisibleNv12(
                sourceFrameBuffer_.data(),
                sourceWidth,
                sourceHeight,
                nv12Destination,
                nv12OutputBytes,
                requestedWidth,
                requestedHeight);
        } else {
            ScaleNv12(sourceFrameBuffer_.data(), sourceWidth, visibleSourceHeight, nv12Destination, requestedWidth, requestedHeight);
            scaledFrame = true;
        }
        if (outputYuy2) {
            Nv12ToYuy2(nv12Destination, data, requestedWidth, requestedHeight);
        }
        const auto transformEnd = std::chrono::steady_clock::now();
        hr = buffer->Unlock();
        if (FAILED(hr)) return hr;
        hr = buffer->SetCurrentLength(outputBytes);
        if (FAILED(hr)) return hr;
        hr = sample->AddBuffer(buffer.Get());
        if (FAILED(hr)) return hr;
        hr = sample->SetSampleTime(MFGetSystemTime());
        if (FAILED(hr)) return hr;
        hr = sample->SetSampleDuration(kFrameDuration);
        if (FAILED(hr)) return hr;
        hr = sample->SetUINT32(MFSampleExtension_CleanPoint, TRUE);
        if (FAILED(hr)) return hr;
        if (token != nullptr) {
            hr = sample->SetUnknown(MFSampleExtension_Token, token);
            if (FAILED(hr)) return hr;
        }

        ++frameIndex_;
        sampleMicrosAccum_ += MicrosBetween(sampleStart, std::chrono::steady_clock::now());
        sampleWaitMicrosAccum_ += MicrosBetween(waitStart, waitEnd);
        sampleTransformMicrosAccum_ += MicrosBetween(transformStart, transformEnd);
        if (scaledFrame) {
            scaledFrameCount_++;
        }
        if (frameIndex_ == 1 || frameIndex_ % 30 == 0) {
            const auto now = std::chrono::steady_clock::now();
            double fps = 0.0;
            if (lastSampleLogTime_.time_since_epoch().count() != 0) {
                const auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(now - lastSampleLogTime_).count();
                if (elapsedMs > 0) fps = 30000.0 / static_cast<double>(elapsedMs);
            }
            lastSampleLogTime_ = now;
            const unsigned long long framesForAverage = frameIndex_ == 1 ? 1 : 30;
            const double sampleMs = sampleMicrosAccum_ / 1000.0 / framesForAverage;
            const double waitMs = sampleWaitMicrosAccum_ / 1000.0 / framesForAverage;
            const double transformMs = sampleTransformMicrosAccum_ / 1000.0 / framesForAverage;
            const unsigned long long scaledFrames = scaledFrameCount_;
            sampleMicrosAccum_ = 0;
            sampleWaitMicrosAccum_ = 0;
            sampleTransformMicrosAccum_ = 0;
            scaledFrameCount_ = 0;
            wchar_t message[256]{};
            StringCchPrintfW(
                message,
                ARRAYSIZE(message),
                L"%s RequestSample queued frame: %llu, fps=%.1f, source=%s, format=%s, ageMs=%lu, avgMs sample=%.2f wait=%.2f transform=%.2f, scaled=%llu/%llu, direct=%s, src=%ux%u req=%ux%u",
                logName_,
                frameIndex_,
                fps,
                usedH264Frame ? L"h264" : (usedPhoneFrame ? L"mjpeg" : L"fallback"),
                outputYuy2 ? L"YUY2" : L"NV12",
                usedH264Frame ? h264FrameAgeMs : 0,
                sampleMs,
                waitMs,
                transformMs,
                scaledFrames,
                framesForAverage,
                copiedH264Directly ? L"yes" : L"no",
                sourceWidth,
                visibleSourceHeight,
                requestedWidth,
                requestedHeight);
            LogLine(message);
        }
        return eventQueue_->QueueEventParamUnk(MEMediaSample, GUID_NULL, S_OK, sample.Get());
    }

    STDMETHODIMP SetStreamState(MF_STREAM_STATE value) override {
        if (isShutdown_) return MF_E_SHUTDOWN;
        streamState_ = value;
        isRunning_ = value == MF_STREAM_STATE_RUNNING;
        return S_OK;
    }

    STDMETHODIMP GetStreamState(MF_STREAM_STATE* value) override {
        if (value == nullptr) return E_POINTER;
        if (isShutdown_) return MF_E_SHUTDOWN;
        *value = streamState_;
        return S_OK;
    }

    STDMETHODIMP KsProperty(PKSPROPERTY, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

    STDMETHODIMP KsMethod(PKSMETHOD, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

    STDMETHODIMP KsEvent(PKSEVENT, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

    HRESULT Initialize() {
        return MFCreateEventQueue(&eventQueue_);
    }

    HRESULT Start() {
        if (isShutdown_) return MF_E_SHUTDOWN;
        isRunning_ = true;
        streamState_ = MF_STREAM_STATE_RUNNING;
        frameIndex_ = 0;
        lastH264FrameSequence_ = 0;
        lastSampleLogTime_ = {};
        H264Receiver::Instance().EnsureStarted();
        wchar_t message[96]{};
        StringCchPrintfW(message, ARRAYSIZE(message), L"%s media stream started.", logName_);
        LogLine(message);
        HRESULT hr = QueueEvent(MEStreamStarted, GUID_NULL, S_OK, nullptr);
        if (FAILED(hr)) return hr;
        return S_OK;
    }

    HRESULT Stop() {
        if (isShutdown_) return MF_E_SHUTDOWN;
        isRunning_ = false;
        streamState_ = MF_STREAM_STATE_STOPPED;
        return QueueEvent(MEStreamStopped, GUID_NULL, S_OK, nullptr);
    }

    HRESULT Shutdown() {
        isShutdown_ = true;
        isRunning_ = false;
        streamState_ = MF_STREAM_STATE_STOPPED;
        descriptor_.Reset();
        if (eventQueue_ != nullptr) {
            eventQueue_->Shutdown();
            eventQueue_.Reset();
        }
        return S_OK;
    }

private:
    volatile long refCount_ = 1;
    PhoneWebcamMediaSource* parent_ = nullptr;
    ComPtr<IMFMediaEventQueue> eventQueue_;
    ComPtr<IMFStreamDescriptor> descriptor_;
    const wchar_t* logName_ = L"Unknown";
    bool isShutdown_ = false;
    bool isRunning_ = false;
    MF_STREAM_STATE streamState_ = MF_STREAM_STATE_STOPPED;
    UINT64 frameIndex_ = 0;
    UINT64 lastH264FrameSequence_ = 0;
    std::chrono::steady_clock::time_point lastSampleLogTime_{};
    std::vector<BYTE> sourceFrameBuffer_;
    std::vector<BYTE> nv12OutputBuffer_;
    long long sampleMicrosAccum_ = 0;
    long long sampleWaitMicrosAccum_ = 0;
    long long sampleTransformMicrosAccum_ = 0;
    unsigned long long scaledFrameCount_ = 0;
};

class PhoneWebcamMediaSource final : public IMFMediaSourceEx, public IMFGetService, public IMFSampleAllocatorControl, public IKsControl {
public:
    PhoneWebcamMediaSource() {
        ++g_objectCount;
    }

    ~PhoneWebcamMediaSource() {
        Shutdown();
        --g_objectCount;
    }

    HRESULT Initialize() {
        ComPtr<IMFMediaType> nv12_640;
        ComPtr<IMFMediaType> yuy2_640;
        ComPtr<IMFMediaType> nv12_640_480;
        ComPtr<IMFMediaType> yuy2_640_480;
        ComPtr<IMFMediaType> nv12_960;
        ComPtr<IMFMediaType> yuy2_960;
        ComPtr<IMFMediaType> nv12_1280;
        ComPtr<IMFMediaType> yuy2_1280;
        ComPtr<IMFMediaType> nv12_1920;
        ComPtr<IMFMediaType> yuy2_1920;
        HRESULT hr = CreateNv12MediaType(640, 360, &nv12_640);
        if (FAILED(hr)) return hr;
        hr = CreateYuy2MediaType(640, 360, &yuy2_640);
        if (FAILED(hr)) return hr;
        hr = CreateNv12MediaType(640, 480, &nv12_640_480);
        if (FAILED(hr)) return hr;
        hr = CreateYuy2MediaType(640, 480, &yuy2_640_480);
        if (FAILED(hr)) return hr;
        hr = CreateNv12MediaType(960, 540, &nv12_960);
        if (FAILED(hr)) return hr;
        hr = CreateYuy2MediaType(960, 540, &yuy2_960);
        if (FAILED(hr)) return hr;
        hr = CreateNv12MediaType(1280, 720, &nv12_1280);
        if (FAILED(hr)) return hr;
        hr = CreateYuy2MediaType(1280, 720, &yuy2_1280);
        if (FAILED(hr)) return hr;
        hr = CreateNv12MediaType(1920, 1080, &nv12_1920);
        if (FAILED(hr)) return hr;
        hr = CreateYuy2MediaType(1920, 1080, &yuy2_1920);
        if (FAILED(hr)) return hr;
        hr = CreateSourceAttributes(&sourceAttributes_);
        if (FAILED(hr)) return hr;
        ComPtr<IKsControl> filterKsControl;
        filterKsControl.Attach(new (std::nothrow) UnsupportedKsControl());
        if (filterKsControl == nullptr) return E_OUTOFMEMORY;
        hr = sourceAttributes_->SetUnknown(MF_DEVICESTREAM_FILTER_KSCONTROL, filterKsControl.Get());
        if (FAILED(hr)) return hr;
        hr = MFCreateAttributes(&previewStreamAttributes_, 4);
        if (FAILED(hr)) return hr;
        hr = SetCameraStreamAttributes(previewStreamAttributes_.Get(), kPreviewStreamId, PINNAME_VIDEO_CAPTURE);
        if (FAILED(hr)) return hr;
        hr = MFCreateAttributes(&captureStreamAttributes_, 4);
        if (FAILED(hr)) return hr;
        hr = SetCameraStreamAttributes(captureStreamAttributes_.Get(), kCaptureStreamId, PINNAME_VIDEO_CAPTURE);
        if (FAILED(hr)) return hr;
        hr = MFCreateAttributes(&photoStreamAttributes_, 4);
        if (FAILED(hr)) return hr;
        hr = SetCameraStreamAttributes(photoStreamAttributes_.Get(), kPhotoStreamId, PINNAME_VIDEO_CAPTURE);
        if (FAILED(hr)) return hr;

        IMFMediaType* mediaTypes[] = {
            nv12_640.Get(),
            yuy2_640.Get(),
            nv12_640_480.Get(),
            yuy2_640_480.Get(),
            nv12_960.Get(),
            yuy2_960.Get(),
            nv12_1280.Get(),
            yuy2_1280.Get(),
            nv12_1920.Get(),
            yuy2_1920.Get(),
        };
        DWORD mediaTypeCount = ARRAYSIZE(mediaTypes);
        ComPtr<IMFStreamDescriptor> previewDescriptor;
        hr = MFCreateStreamDescriptor(kPreviewStreamId, mediaTypeCount, mediaTypes, &previewDescriptor);
        if (FAILED(hr)) return hr;
        hr = SetCameraStreamAttributes(previewDescriptor.Get(), kPreviewStreamId, PINNAME_VIDEO_CAPTURE);
        if (FAILED(hr)) return hr;

        ComPtr<IMFMediaTypeHandler> handler;
        hr = previewDescriptor->GetMediaTypeHandler(&handler);
        if (FAILED(hr)) return hr;
        hr = handler->SetCurrentMediaType(nv12_1280.Get());
        if (FAILED(hr)) return hr;

        ComPtr<IMFStreamDescriptor> captureDescriptor;
        hr = MFCreateStreamDescriptor(kCaptureStreamId, mediaTypeCount, mediaTypes, &captureDescriptor);
        if (FAILED(hr)) return hr;
        hr = SetCameraStreamAttributes(captureDescriptor.Get(), kCaptureStreamId, PINNAME_VIDEO_CAPTURE);
        if (FAILED(hr)) return hr;

        handler.Reset();
        hr = captureDescriptor->GetMediaTypeHandler(&handler);
        if (FAILED(hr)) return hr;
        hr = handler->SetCurrentMediaType(nv12_1280.Get());
        if (FAILED(hr)) return hr;

        ComPtr<IMFStreamDescriptor> photoDescriptor;
        hr = MFCreateStreamDescriptor(kPhotoStreamId, mediaTypeCount, mediaTypes, &photoDescriptor);
        if (FAILED(hr)) return hr;
        hr = SetCameraStreamAttributes(photoDescriptor.Get(), kPhotoStreamId, PINNAME_VIDEO_CAPTURE);
        if (FAILED(hr)) return hr;

        handler.Reset();
        hr = photoDescriptor->GetMediaTypeHandler(&handler);
        if (FAILED(hr)) return hr;
        hr = handler->SetCurrentMediaType(nv12_1280.Get());
        if (FAILED(hr)) return hr;

        IMFStreamDescriptor* descriptors[] = { previewDescriptor.Get(), captureDescriptor.Get(), photoDescriptor.Get() };
        hr = MFCreatePresentationDescriptor(ARRAYSIZE(descriptors), descriptors, &presentationDescriptor_);
        if (FAILED(hr)) return hr;
        hr = presentationDescriptor_->SelectStream(0);
        if (FAILED(hr)) return hr;
        hr = presentationDescriptor_->DeselectStream(1);
        if (FAILED(hr)) return hr;
        hr = presentationDescriptor_->DeselectStream(2);
        if (FAILED(hr)) return hr;

        previewStream_.Attach(new (std::nothrow) PhoneWebcamMediaStream(this, previewDescriptor.Get(), L"Preview"));
        if (previewStream_ == nullptr) return E_OUTOFMEMORY;
        hr = previewStream_->Initialize();
        if (FAILED(hr)) return hr;
        ComPtr<IKsControl> previewPinKsControl;
        previewPinKsControl.Attach(new (std::nothrow) UnsupportedKsControl());
        if (previewPinKsControl == nullptr) return E_OUTOFMEMORY;
        hr = previewDescriptor->SetUnknown(MF_DEVICESTREAM_PIN_KSCONTROL, previewPinKsControl.Get());
        if (FAILED(hr)) return hr;
        captureStream_.Attach(new (std::nothrow) PhoneWebcamMediaStream(this, captureDescriptor.Get(), L"Capture"));
        if (captureStream_ == nullptr) return E_OUTOFMEMORY;
        hr = captureStream_->Initialize();
        if (FAILED(hr)) return hr;
        ComPtr<IKsControl> capturePinKsControl;
        capturePinKsControl.Attach(new (std::nothrow) UnsupportedKsControl());
        if (capturePinKsControl == nullptr) return E_OUTOFMEMORY;
        hr = captureDescriptor->SetUnknown(MF_DEVICESTREAM_PIN_KSCONTROL, capturePinKsControl.Get());
        if (FAILED(hr)) return hr;
        photoStream_.Attach(new (std::nothrow) PhoneWebcamMediaStream(this, photoDescriptor.Get(), L"Photo"));
        if (photoStream_ == nullptr) return E_OUTOFMEMORY;
        hr = photoStream_->Initialize();
        if (FAILED(hr)) return hr;
        ComPtr<IKsControl> photoPinKsControl;
        photoPinKsControl.Attach(new (std::nothrow) UnsupportedKsControl());
        if (photoPinKsControl == nullptr) return E_OUTOFMEMORY;
        hr = photoDescriptor->SetUnknown(MF_DEVICESTREAM_PIN_KSCONTROL, photoPinKsControl.Get());
        if (FAILED(hr)) return hr;

        hr = MFCreateEventQueue(&eventQueue_);
        if (FAILED(hr)) return hr;

        state_ = SourceState::Stopped;
        return S_OK;
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** object) override {
        if (object == nullptr) return E_POINTER;
        *object = nullptr;

        if (riid == IID_IUnknown ||
            riid == __uuidof(IMFMediaEventGenerator) ||
            riid == __uuidof(IMFMediaSource) ||
            riid == __uuidof(IMFMediaSourceEx)) {
            *object = static_cast<IMFMediaSourceEx*>(this);
            AddRef();
            return S_OK;
        }
        if (riid == __uuidof(IMFGetService)) {
            *object = static_cast<IMFGetService*>(this);
            AddRef();
            return S_OK;
        }
        if (riid == __uuidof(IMFSampleAllocatorControl)) {
            *object = static_cast<IMFSampleAllocatorControl*>(this);
            AddRef();
            return S_OK;
        }
        if (riid == IID_MyCamKsControl) {
            *object = static_cast<IKsControl*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    STDMETHODIMP_(ULONG) AddRef() override {
        return InterlockedIncrement(&refCount_);
    }

    STDMETHODIMP_(ULONG) Release() override {
        const ULONG count = InterlockedDecrement(&refCount_);
        if (count == 0) delete this;
        return count;
    }

    STDMETHODIMP BeginGetEvent(IMFAsyncCallback* callback, IUnknown* state) override {
        if (eventQueue_ == nullptr) return MF_E_SHUTDOWN;
        return eventQueue_->BeginGetEvent(callback, state);
    }

    STDMETHODIMP EndGetEvent(IMFAsyncResult* result, IMFMediaEvent** event) override {
        if (eventQueue_ == nullptr) return MF_E_SHUTDOWN;
        return eventQueue_->EndGetEvent(result, event);
    }

    STDMETHODIMP GetEvent(DWORD flags, IMFMediaEvent** event) override {
        if (eventQueue_ == nullptr) return MF_E_SHUTDOWN;
        return eventQueue_->GetEvent(flags, event);
    }

    STDMETHODIMP QueueEvent(MediaEventType type, REFGUID extendedType, HRESULT status, const PROPVARIANT* value) override {
        if (eventQueue_ == nullptr) return MF_E_SHUTDOWN;
        return eventQueue_->QueueEventParamVar(type, extendedType, status, value);
    }

    STDMETHODIMP GetCharacteristics(DWORD* characteristics) override {
        if (characteristics == nullptr) return E_POINTER;
        if (state_ == SourceState::Shutdown) return MF_E_SHUTDOWN;
        *characteristics = MFMEDIASOURCE_IS_LIVE;
        return S_OK;
    }

    STDMETHODIMP CreatePresentationDescriptor(IMFPresentationDescriptor** descriptor) override {
        if (descriptor == nullptr) return E_POINTER;
        *descriptor = nullptr;
        if (state_ == SourceState::Shutdown) return MF_E_SHUTDOWN;
        if (presentationDescriptor_ == nullptr) return MF_E_NOT_INITIALIZED;
        LogLine(L"CreatePresentationDescriptor called.");
        return presentationDescriptor_->Clone(descriptor);
    }

    STDMETHODIMP Start(IMFPresentationDescriptor* descriptor, const GUID* timeFormat, const PROPVARIANT*) override {
        LogLine(L"Media source Start called.");
        if (state_ == SourceState::Shutdown) return MF_E_SHUTDOWN;
        if (timeFormat != nullptr && *timeFormat != GUID_NULL) return MF_E_UNSUPPORTED_TIME_FORMAT;
        if (previewStream_ == nullptr || captureStream_ == nullptr || photoStream_ == nullptr) return MF_E_NOT_INITIALIZED;
        if (descriptor == nullptr) {
            LogLine(L"Media source Start failed: presentation descriptor is null.");
            return E_INVALIDARG;
        }

        const bool wasStopped = state_ == SourceState::Stopped;
        state_ = SourceState::Started;

        PROPVARIANT startTime;
        PropVariantInit(&startTime);
        HRESULT hr = InitPropVariantFromInt64(MFGetSystemTime(), &startTime);
        if (FAILED(hr)) return hr;
        hr = QueueEvent(MESourceStarted, GUID_NULL, S_OK, &startTime);
        PropVariantClear(&startTime);
        if (FAILED(hr)) return hr;

        DWORD streamCount = 0;
        hr = descriptor->GetStreamDescriptorCount(&streamCount);
        if (FAILED(hr)) return hr;
        {
            wchar_t message[128]{};
            StringCchPrintfW(message, ARRAYSIZE(message), L"Media source Start stream count: %lu", streamCount);
            LogLine(message);
        }

        bool startedAny = false;
        for (DWORD index = 0; index < streamCount; ++index) {
            BOOL selected = FALSE;
            ComPtr<IMFStreamDescriptor> streamDescriptor;
            hr = descriptor->GetStreamDescriptorByIndex(index, &selected, &streamDescriptor);
            if (FAILED(hr)) return hr;
            if (!selected) continue;

            DWORD streamId = 0;
            hr = streamDescriptor->GetStreamIdentifier(&streamId);
            if (FAILED(hr)) return hr;
            {
                wchar_t message[160]{};
                StringCchPrintfW(
                    message,
                    ARRAYSIZE(message),
                    L"Media source Start stream index=%lu selected=%lu id=%lu",
                    index,
                    selected ? 1UL : 0UL,
                    streamId);
                LogLine(message);
            }

            PhoneWebcamMediaStream* stream = nullptr;
            if (streamId == kPreviewStreamId) {
                stream = previewStream_.Get();
            } else if (streamId == kCaptureStreamId) {
                stream = captureStream_.Get();
            } else if (streamId == kPhotoStreamId) {
                stream = photoStream_.Get();
            } else {
                return MF_E_INVALIDSTREAMNUMBER;
            }

            hr = eventQueue_->QueueEventParamUnk(
                wasStopped ? MENewStream : MEUpdatedStream,
                GUID_NULL,
                S_OK,
                static_cast<IMFMediaStream*>(stream));
            if (FAILED(hr)) return hr;
            hr = stream->Start();
            if (FAILED(hr)) return hr;
            startedAny = true;
        }

        if (!startedAny) {
            hr = eventQueue_->QueueEventParamUnk(
                wasStopped ? MENewStream : MEUpdatedStream,
                GUID_NULL,
                S_OK,
                static_cast<IMFMediaStream*>(previewStream_.Get()));
            if (FAILED(hr)) return hr;
            return previewStream_->Start();
        }

        return S_OK;
    }

    STDMETHODIMP Stop() override {
        if (state_ == SourceState::Shutdown) return MF_E_SHUTDOWN;
        if (previewStream_ != nullptr) {
            HRESULT hr = previewStream_->Stop();
            if (FAILED(hr)) return hr;
        }
        if (captureStream_ != nullptr) {
            HRESULT hr = captureStream_->Stop();
            if (FAILED(hr)) return hr;
        }
        if (photoStream_ != nullptr) {
            HRESULT hr = photoStream_->Stop();
            if (FAILED(hr)) return hr;
        }
        state_ = SourceState::Stopped;
        return QueueEvent(MESourceStopped, GUID_NULL, S_OK, nullptr);
    }

    STDMETHODIMP Pause() override {
        return MF_E_INVALID_STATE_TRANSITION;
    }

    STDMETHODIMP Shutdown() override {
        if (state_ == SourceState::Shutdown) return S_OK;
        state_ = SourceState::Shutdown;
        if (previewStream_ != nullptr) {
            previewStream_->Shutdown();
            previewStream_.Reset();
        }
        if (captureStream_ != nullptr) {
            captureStream_->Shutdown();
            captureStream_.Reset();
        }
        if (photoStream_ != nullptr) {
            photoStream_->Shutdown();
            photoStream_.Reset();
        }
        presentationDescriptor_.Reset();
        sourceAttributes_.Reset();
        previewStreamAttributes_.Reset();
        photoStreamAttributes_.Reset();
        if (eventQueue_ != nullptr) {
            eventQueue_->Shutdown();
            eventQueue_.Reset();
        }
        return S_OK;
    }

    STDMETHODIMP GetSourceAttributes(IMFAttributes** attributes) override {
        if (attributes == nullptr) return E_POINTER;
        *attributes = nullptr;
        if (sourceAttributes_ == nullptr) return MF_E_NOT_INITIALIZED;
        return sourceAttributes_.CopyTo(attributes);
    }

    STDMETHODIMP GetStreamAttributes(DWORD streamIdentifier, IMFAttributes** attributes) override {
        if (attributes == nullptr) return E_POINTER;
        *attributes = nullptr;
        if (streamIdentifier == kPreviewStreamId) {
            if (previewStreamAttributes_ == nullptr) return MF_E_NOT_INITIALIZED;
            return previewStreamAttributes_.CopyTo(attributes);
        }
        if (streamIdentifier == kCaptureStreamId) {
            if (captureStreamAttributes_ == nullptr) return MF_E_NOT_INITIALIZED;
            return captureStreamAttributes_.CopyTo(attributes);
        }
        if (streamIdentifier == kPhotoStreamId) {
            if (photoStreamAttributes_ == nullptr) return MF_E_NOT_INITIALIZED;
            return photoStreamAttributes_.CopyTo(attributes);
        }
        return MF_E_INVALIDSTREAMNUMBER;
    }

    STDMETHODIMP SetD3DManager(IUnknown*) override {
        return S_OK;
    }

    STDMETHODIMP GetService(REFGUID, REFIID, LPVOID* object) override {
        if (object == nullptr) return E_POINTER;
        *object = nullptr;
        return MF_E_UNSUPPORTED_SERVICE;
    }

    STDMETHODIMP SetDefaultAllocator(DWORD, IUnknown*) override {
        return S_OK;
    }

    STDMETHODIMP GetAllocatorUsage(DWORD outputStreamId, DWORD* inputStreamId, MFSampleAllocatorUsage* usage) override {
        if (inputStreamId == nullptr || usage == nullptr) return E_POINTER;
        if (outputStreamId != kPreviewStreamId && outputStreamId != kCaptureStreamId && outputStreamId != kPhotoStreamId) {
            return MF_E_INVALIDSTREAMNUMBER;
        }
        *inputStreamId = outputStreamId;
        *usage = MFSampleAllocatorUsage_DoesNotAllocate;
        return S_OK;
    }

    STDMETHODIMP KsProperty(PKSPROPERTY, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

    STDMETHODIMP KsMethod(PKSMETHOD, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

    STDMETHODIMP KsEvent(PKSEVENT, ULONG, PVOID, ULONG, ULONG* bytesReturned) override {
        if (bytesReturned != nullptr) {
            *bytesReturned = 0;
        }
        return kKsNotSupported;
    }

private:
    volatile long refCount_ = 1;
    SourceState state_ = SourceState::Stopped;
    ComPtr<IMFMediaEventQueue> eventQueue_;
    ComPtr<IMFPresentationDescriptor> presentationDescriptor_;
    ComPtr<IMFAttributes> sourceAttributes_;
    ComPtr<IMFAttributes> previewStreamAttributes_;
    ComPtr<IMFAttributes> captureStreamAttributes_;
    ComPtr<IMFAttributes> photoStreamAttributes_;
    ComPtr<PhoneWebcamMediaStream> previewStream_;
    ComPtr<PhoneWebcamMediaStream> captureStream_;
    ComPtr<PhoneWebcamMediaStream> photoStream_;
};

STDMETHODIMP PhoneWebcamMediaStream::GetMediaSource(IMFMediaSource** mediaSource) {
    if (mediaSource == nullptr) return E_POINTER;
    *mediaSource = nullptr;
    if (isShutdown_) return MF_E_SHUTDOWN;
    if (parent_ == nullptr) return MF_E_NOT_INITIALIZED;
    *mediaSource = static_cast<IMFMediaSource*>(parent_);
    (*mediaSource)->AddRef();
    return S_OK;
}

class PhoneWebcamActivate final : public IMFActivate {
public:
    PhoneWebcamActivate() {
        ++g_objectCount;
        MFCreateAttributes(&attributes_, 8);
    }

    ~PhoneWebcamActivate() {
        --g_objectCount;
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** object) override {
        if (object == nullptr) return E_POINTER;
        *object = nullptr;
        if (riid == IID_IUnknown || riid == __uuidof(IMFAttributes) || riid == __uuidof(IMFActivate)) {
            *object = static_cast<IMFActivate*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    STDMETHODIMP_(ULONG) AddRef() override {
        return InterlockedIncrement(&refCount_);
    }

    STDMETHODIMP_(ULONG) Release() override {
        const ULONG count = InterlockedDecrement(&refCount_);
        if (count == 0) delete this;
        return count;
    }

    STDMETHODIMP ActivateObject(REFIID riid, void** object) override {
        if (object == nullptr) return E_POINTER;
        *object = nullptr;
        LogLine(L"ActivateObject called.");

        PhoneWebcamMediaSource* source = new (std::nothrow) PhoneWebcamMediaSource();
        if (source == nullptr) return E_OUTOFMEMORY;
        HRESULT hr = source->Initialize();
        if (SUCCEEDED(hr)) {
            hr = source->QueryInterface(riid, object);
        }
        source->Release();
        return hr;
    }

    STDMETHODIMP ShutdownObject() override {
        return S_OK;
    }

    STDMETHODIMP DetachObject() override {
        return S_OK;
    }

    STDMETHODIMP GetItem(REFGUID key, PROPVARIANT* value) override {
        return attributes_->GetItem(key, value);
    }

    STDMETHODIMP GetItemType(REFGUID key, MF_ATTRIBUTE_TYPE* type) override {
        return attributes_->GetItemType(key, type);
    }

    STDMETHODIMP CompareItem(REFGUID key, REFPROPVARIANT value, BOOL* result) override {
        return attributes_->CompareItem(key, value, result);
    }

    STDMETHODIMP Compare(IMFAttributes* theirs, MF_ATTRIBUTES_MATCH_TYPE matchType, BOOL* result) override {
        return attributes_->Compare(theirs, matchType, result);
    }

    STDMETHODIMP GetUINT32(REFGUID key, UINT32* value) override {
        return attributes_->GetUINT32(key, value);
    }

    STDMETHODIMP GetUINT64(REFGUID key, UINT64* value) override {
        return attributes_->GetUINT64(key, value);
    }

    STDMETHODIMP GetDouble(REFGUID key, double* value) override {
        return attributes_->GetDouble(key, value);
    }

    STDMETHODIMP GetGUID(REFGUID key, GUID* value) override {
        return attributes_->GetGUID(key, value);
    }

    STDMETHODIMP GetStringLength(REFGUID key, UINT32* length) override {
        return attributes_->GetStringLength(key, length);
    }

    STDMETHODIMP GetString(REFGUID key, LPWSTR value, UINT32 size, UINT32* length) override {
        return attributes_->GetString(key, value, size, length);
    }

    STDMETHODIMP GetAllocatedString(REFGUID key, LPWSTR* value, UINT32* length) override {
        return attributes_->GetAllocatedString(key, value, length);
    }

    STDMETHODIMP GetBlobSize(REFGUID key, UINT32* size) override {
        return attributes_->GetBlobSize(key, size);
    }

    STDMETHODIMP GetBlob(REFGUID key, UINT8* buffer, UINT32 bufferSize, UINT32* blobSize) override {
        return attributes_->GetBlob(key, buffer, bufferSize, blobSize);
    }

    STDMETHODIMP GetAllocatedBlob(REFGUID key, UINT8** buffer, UINT32* size) override {
        return attributes_->GetAllocatedBlob(key, buffer, size);
    }

    STDMETHODIMP GetUnknown(REFGUID key, REFIID riid, LPVOID* value) override {
        return attributes_->GetUnknown(key, riid, value);
    }

    STDMETHODIMP SetItem(REFGUID key, REFPROPVARIANT value) override {
        return attributes_->SetItem(key, value);
    }

    STDMETHODIMP DeleteItem(REFGUID key) override {
        return attributes_->DeleteItem(key);
    }

    STDMETHODIMP DeleteAllItems() override {
        return attributes_->DeleteAllItems();
    }

    STDMETHODIMP SetUINT32(REFGUID key, UINT32 value) override {
        return attributes_->SetUINT32(key, value);
    }

    STDMETHODIMP SetUINT64(REFGUID key, UINT64 value) override {
        return attributes_->SetUINT64(key, value);
    }

    STDMETHODIMP SetDouble(REFGUID key, double value) override {
        return attributes_->SetDouble(key, value);
    }

    STDMETHODIMP SetGUID(REFGUID key, REFGUID value) override {
        return attributes_->SetGUID(key, value);
    }

    STDMETHODIMP SetString(REFGUID key, LPCWSTR value) override {
        return attributes_->SetString(key, value);
    }

    STDMETHODIMP SetBlob(REFGUID key, const UINT8* buffer, UINT32 size) override {
        return attributes_->SetBlob(key, buffer, size);
    }

    STDMETHODIMP SetUnknown(REFGUID key, IUnknown* unknown) override {
        return attributes_->SetUnknown(key, unknown);
    }

    STDMETHODIMP LockStore() override {
        return attributes_->LockStore();
    }

    STDMETHODIMP UnlockStore() override {
        return attributes_->UnlockStore();
    }

    STDMETHODIMP GetCount(UINT32* items) override {
        return attributes_->GetCount(items);
    }

    STDMETHODIMP GetItemByIndex(UINT32 index, GUID* key, PROPVARIANT* value) override {
        return attributes_->GetItemByIndex(index, key, value);
    }

    STDMETHODIMP CopyAllItems(IMFAttributes* destination) override {
        return attributes_->CopyAllItems(destination);
    }

private:
    volatile long refCount_ = 1;
    ComPtr<IMFAttributes> attributes_;
};

class ClassFactory final : public IClassFactory {
public:
    ClassFactory() {
        ++g_objectCount;
    }

    ~ClassFactory() {
        --g_objectCount;
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** object) override {
        if (object == nullptr) return E_POINTER;
        *object = nullptr;
        if (riid == IID_IUnknown || riid == IID_IClassFactory) {
            *object = static_cast<IClassFactory*>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    STDMETHODIMP_(ULONG) AddRef() override {
        return InterlockedIncrement(&refCount_);
    }

    STDMETHODIMP_(ULONG) Release() override {
        const ULONG count = InterlockedDecrement(&refCount_);
        if (count == 0) delete this;
        return count;
    }

    STDMETHODIMP CreateInstance(IUnknown* outer, REFIID riid, void** object) override {
        if (object == nullptr) return E_POINTER;
        *object = nullptr;
        if (outer != nullptr) return CLASS_E_NOAGGREGATION;

        PhoneWebcamActivate* activate = new (std::nothrow) PhoneWebcamActivate();
        if (activate == nullptr) return E_OUTOFMEMORY;
        const HRESULT hr = activate->QueryInterface(riid, object);
        activate->Release();
        return hr;
    }

    STDMETHODIMP LockServer(BOOL lock) override {
        if (lock) {
            ++g_lockCount;
        } else {
            --g_lockCount;
        }
        return S_OK;
    }

private:
    volatile long refCount_ = 1;
};

HRESULT ModulePath(wchar_t* path, DWORD pathCount) {
    const DWORD length = GetModuleFileNameW(g_module, path, pathCount);
    if (length == 0 || length >= pathCount) {
        return HRESULT_FROM_WIN32(GetLastError());
    }
    return S_OK;
}

HRESULT SetRegistryString(HKEY root, const wchar_t* subkey, const wchar_t* valueName, const wchar_t* value) {
    HKEY key = nullptr;
    LSTATUS status = RegCreateKeyExW(root, subkey, 0, nullptr, 0, KEY_WRITE, nullptr, &key, nullptr);
    if (status != ERROR_SUCCESS) return HRESULT_FROM_WIN32(status);

    status = RegSetValueExW(
        key,
        valueName,
        0,
        REG_SZ,
        reinterpret_cast<const BYTE*>(value),
        static_cast<DWORD>((wcslen(value) + 1) * sizeof(wchar_t)));
    RegCloseKey(key);
    return HRESULT_FROM_WIN32(status);
}

HRESULT RegisterComServer(HKEY root) {
    wchar_t modulePath[MAX_PATH]{};
    HRESULT hr = ModulePath(modulePath, ARRAYSIZE(modulePath));
    if (FAILED(hr)) return hr;

    constexpr wchar_t clsidKey[] = L"Software\\Classes\\CLSID\\{8C58A8F1-17F1-4E91-8E4F-9A9D8A29F43B}";
    constexpr wchar_t inprocKey[] = L"Software\\Classes\\CLSID\\{8C58A8F1-17F1-4E91-8E4F-9A9D8A29F43B}\\InprocServer32";

    hr = SetRegistryString(root, clsidKey, nullptr, L"MyCam Media Source");
    if (FAILED(hr)) return hr;
    hr = SetRegistryString(root, inprocKey, nullptr, modulePath);
    if (FAILED(hr)) return hr;
    return SetRegistryString(root, inprocKey, L"ThreadingModel", L"Both");
}

HRESULT UnregisterComServer(HKEY root) {
    constexpr wchar_t clsidKey[] = L"Software\\Classes\\CLSID\\{8C58A8F1-17F1-4E91-8E4F-9A9D8A29F43B}";
    const LSTATUS status = RegDeleteTreeW(root, clsidKey);
    if (status == ERROR_FILE_NOT_FOUND) return S_OK;
    return HRESULT_FROM_WIN32(status);
}

}  // namespace

BOOL APIENTRY DllMain(HMODULE module, DWORD reason, LPVOID) {
    if (reason == DLL_PROCESS_ATTACH) {
        g_module = module;
        DisableThreadLibraryCalls(module);
        LogLine(L"PhoneWebcamSource.dll loaded.");
    }
    return TRUE;
}

extern "C" HRESULT __stdcall DllCanUnloadNow() {
    return (g_objectCount == 0 && g_lockCount == 0) ? S_OK : S_FALSE;
}

extern "C" HRESULT __stdcall DllGetClassObject(REFCLSID clsid, REFIID riid, void** object) {
    if (object == nullptr) return E_POINTER;
    *object = nullptr;
    if (clsid != CLSID_PhoneWebcamSource) return CLASS_E_CLASSNOTAVAILABLE;

    ClassFactory* factory = new (std::nothrow) ClassFactory();
    if (factory == nullptr) return E_OUTOFMEMORY;
    const HRESULT hr = factory->QueryInterface(riid, object);
    factory->Release();
    return hr;
}

extern "C" HRESULT __stdcall DllRegisterServer() {
    return RegisterComServer(HKEY_LOCAL_MACHINE);
}

extern "C" HRESULT __stdcall DllUnregisterServer() {
    return UnregisterComServer(HKEY_LOCAL_MACHINE);
}
