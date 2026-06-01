package com.cnp.mycam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import java.util.concurrent.Executor

class Camera2Pipeline(
    private val context: Context,
    private val chunkStore: H264ChunkStore,
    private val streamFps: Int,
    private val onImage: (Image) -> Unit,
    private val onStarted: (Float, Float) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private val tag = "MyCamCamera2"
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val lock = Any()

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var encoder: GlH264Encoder? = null
    private var cameraInputSurface: Surface? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    private var characteristics: CameraCharacteristics? = null
    private var activeArray: Rect? = null
    private var maxZoomRatio = 1f
    private var zoomRatio = 1f
    private var touchFocusLocked = false
    private var flashEnabled = false
    private var flashAvailable = false
    private var cameraGeneration = 0
    private var sensorOrientation = 0
    private var currentWidth = 0
    private var currentHeight = 0
    private var targetFpsRange: Range<Int>? = null
    private var selectedPhysicalCameraId: String? = null

    @SuppressLint("MissingPermission")
    fun start(
        useFrontCamera: Boolean,
        backCameraId: String?,
        physicalBackCameraId: String?,
        width: Int,
        height: Int,
        bitRate: Int,
        previewWidth: Int,
        previewHeight: Int,
        portraitMode: Boolean,
        mirrorHorizontal: Boolean,
        phonePreviewSurface: Surface?,
        phonePreviewWidth: Int,
        phonePreviewHeight: Int,
        phonePreviewRotationDegrees: Int,
        phonePreviewMirrorHorizontal: Boolean,
        phonePreviewMirrorVertical: Boolean,
        enableImageReader: Boolean,
        enableFlash: Boolean,
        initialZoomRatio: Float,
    ) {
        stop()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onError(SecurityException("카메라 권한이 없습니다."))
            return
        }

        val generation = synchronized(lock) { ++cameraGeneration }
        currentWidth = width
        currentHeight = height
        zoomRatio = initialZoomRatio.coerceAtLeast(1f)
        touchFocusLocked = false
        thread = HandlerThread("MyCam-Camera2").also { it.start() }
        handler = Handler(thread!!.looper)

        try {
            val cameraId = findCameraId(useFrontCamera, backCameraId)
            selectedPhysicalCameraId = if (!useFrontCamera) physicalBackCameraId?.takeIf { it.isNotBlank() } else null
            val openedCharacteristics = cameraManager.getCameraCharacteristics(cameraId)
            val selectedCharacteristics = selectedPhysicalCameraId
                ?.let { physicalId ->
                    runCatching { cameraManager.getCameraCharacteristics(physicalId) }.getOrNull()
                }
                ?: openedCharacteristics
            characteristics = selectedCharacteristics
            activeArray = selectedCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            maxZoomRatio = selectedCharacteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                ?.coerceAtLeast(1f) ?: 1f
            sensorOrientation = selectedCharacteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            targetFpsRange = selectTargetFpsRange(selectedCharacteristics)
            targetFpsRange?.let { range ->
                Log.i(tag, "Camera2 target fps range selected: ${range.lower}-${range.upper}")
            }
            flashAvailable = selectedCharacteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            flashEnabled = enableFlash && flashAvailable && !useFrontCamera
            zoomRatio = zoomRatio.coerceIn(1f, maxZoomRatio)
            Log.i(tag, "Opening camera=$cameraId physical=${selectedPhysicalCameraId ?: "none"}")

            val cameraWidth = max(width, height)
            val cameraHeight = min(width, height)
            val encoderRotationDegrees = if (portraitMode) 0 else 90
            val glEncoder = GlH264Encoder(
                outputWidth = width,
                outputHeight = height,
                cameraWidth = cameraWidth,
                cameraHeight = cameraHeight,
                fps = streamFps,
                bitRate = bitRate,
                rotationDegrees = encoderRotationDegrees,
                mirrorHorizontal = mirrorHorizontal,
                previewSurface = phonePreviewSurface,
                previewWidth = phonePreviewWidth,
                previewHeight = phonePreviewHeight,
                previewRotationDegrees = phonePreviewRotationDegrees,
                previewMirrorHorizontal = phonePreviewMirrorHorizontal,
                previewMirrorVertical = phonePreviewMirrorVertical,
                chunkStore = chunkStore,
            )
            cameraInputSurface = glEncoder.start()
            encoder = glEncoder
            imageReader = if (enableImageReader) {
                ImageReader.newInstance(previewWidth, previewHeight, ImageFormat.YUV_420_888, 1).also { reader ->
                    reader.setOnImageAvailableListener({ availableReader ->
                        val image = availableReader.acquireLatestImage() ?: return@setOnImageAvailableListener
                        try {
                            onImage(image)
                        } finally {
                            image.close()
                        }
                    }, handler)
                }
            } else {
                null
            }

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!isCurrentGeneration(generation)) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    createSession(device, generation)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (isCurrentGeneration(generation)) onError(RuntimeException("카메라 연결이 끊어졌습니다."))
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (isCurrentGeneration(generation)) onError(RuntimeException("Camera2 오류: $error"))
                }
            }, handler)
        } catch (error: Throwable) {
            onError(error)
            stop()
        }
    }

    fun stop() {
        val oldThread: HandlerThread?
        synchronized(lock) {
            cameraGeneration++
            oldThread = thread
            thread = null
            handler = null
        }

        try {
            session?.stopRepeating()
        } catch (_: Throwable) {
        }
        try {
            session?.abortCaptures()
        } catch (_: Throwable) {
        }
        try {
            session?.close()
        } catch (_: Throwable) {
        }
        session = null
        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null
        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null
        try {
            encoder?.stop()
        } catch (_: Throwable) {
        }
        encoder = null
        cameraInputSurface = null
        requestBuilder = null
        targetFpsRange = null
        selectedPhysicalCameraId = null
        flashEnabled = false
        flashAvailable = false
        oldThread?.quitSafely()
    }

    fun requestKeyFrame() {
        encoder?.requestKeyFrame()
    }

    fun setZoomRatio(ratio: Float): Float {
        zoomRatio = ratio.coerceIn(1f, maxZoomRatio)
        updateRepeatingRequest()
        return zoomRatio
    }

    fun setFlashEnabled(enabled: Boolean): Boolean {
        if (enabled && !flashAvailable) return false
        flashEnabled = enabled && flashAvailable
        updateRepeatingRequest()
        return flashEnabled == enabled
    }

    fun focusAt(normalizedX: Float, normalizedY: Float) {
        val sensor = activeArray ?: return
        val builder = requestBuilder ?: return
        val crop = zoomCrop(sensor, zoomRatio)
        val focusRect = meteringRect(crop, normalizedX, normalizedY)
        touchFocusLocked = true

        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(focusRect))
        builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(focusRect))
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        submitRepeating(builder)
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
    }

    fun resetAutoFocus() {
        val builder = requestBuilder ?: return
        touchFocusLocked = false
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
        builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
        submitRepeating(builder)
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
    }

    private fun createSession(device: CameraDevice, generation: Int) {
        val encoderSurface = cameraInputSurface
        val readerSurface = imageReader?.surface
        if (encoderSurface == null) {
            onError(IllegalStateException("카메라 출력 Surface를 만들 수 없습니다."))
            return
        }

        if (createPhysicalSessionIfNeeded(device, generation, encoderSurface, readerSurface)) {
            return
        }

        val outputSurfaces = mutableListOf(encoderSurface)
        if (readerSurface != null) {
            outputSurfaces.add(readerSurface)
        }
        device.createCaptureSession(
            outputSurfaces,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configuredSession: CameraCaptureSession) {
                    if (!isCurrentGeneration(generation)) {
                        configuredSession.close()
                        return
                    }
                    session = configuredSession
                    try {
                        requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(encoderSurface)
                            if (readerSurface != null) {
                                addTarget(readerSurface)
                            }
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                            set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                            set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                            applyTargetFpsRange(this)
                            setFlashMode(this)
                        }
                        updateRepeatingRequest()
                        onStarted(1f, maxZoomRatio)
                    } catch (error: Throwable) {
                        onError(error)
                    }
                }

                override fun onConfigureFailed(configuredSession: CameraCaptureSession) {
                    onError(RuntimeException("Camera2 세션 구성에 실패했습니다."))
                }
            },
            handler,
        )
    }

    private fun createPhysicalSessionIfNeeded(
        device: CameraDevice,
        generation: Int,
        encoderSurface: Surface,
        readerSurface: Surface?,
    ): Boolean {
        val physicalCameraId = selectedPhysicalCameraId
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || physicalCameraId.isNullOrBlank()) {
            return false
        }

        val outputs = mutableListOf(
            OutputConfiguration(encoderSurface).apply {
                setPhysicalCameraId(physicalCameraId)
            },
        )
        if (readerSurface != null) {
            outputs.add(
                OutputConfiguration(readerSurface).apply {
                    setPhysicalCameraId(physicalCameraId)
                },
            )
        }

        val callbackExecutor = Executor { command ->
            val callbackHandler = handler
            if (callbackHandler != null) {
                callbackHandler.post(command)
            } else {
                command.run()
            }
        }

        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configuredSession: CameraCaptureSession) {
                if (!isCurrentGeneration(generation)) {
                    configuredSession.close()
                    return
                }
                session = configuredSession
                try {
                    requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                        addTarget(encoderSurface)
                        if (readerSurface != null) {
                            addTarget(readerSurface)
                        }
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                        set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                        set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                        applyTargetFpsRange(this)
                        setFlashMode(this)
                    }
                    updateRepeatingRequest()
                    onStarted(1f, maxZoomRatio)
                } catch (error: Throwable) {
                    onError(error)
                }
            }

            override fun onConfigureFailed(configuredSession: CameraCaptureSession) {
                onError(RuntimeException("Camera2 세션 구성에 실패했습니다."))
            }
        }

        Log.i(tag, "Creating physical camera session: $physicalCameraId")
        try {
            device.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputs,
                    callbackExecutor,
                    stateCallback,
                ),
            )
        } catch (error: Throwable) {
            onError(error)
        }
        return true
    }

    private fun updateRepeatingRequest() {
        val sensor = activeArray
        val builder = requestBuilder ?: return
        if (sensor != null) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, zoomCrop(sensor, zoomRatio))
        }
        if (!touchFocusLocked) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        applyTargetFpsRange(builder)
        setFlashMode(builder)
        submitRepeating(builder)
    }

    private fun applyTargetFpsRange(builder: CaptureRequest.Builder) {
        targetFpsRange?.let { range ->
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        }
    }

    private fun setFlashMode(builder: CaptureRequest.Builder) {
        builder.set(
            CaptureRequest.FLASH_MODE,
            if (flashEnabled && flashAvailable) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
        )
    }

    private fun submitRepeating(builder: CaptureRequest.Builder) {
        try {
            session?.setRepeatingRequest(builder.build(), null, handler)
        } catch (error: Throwable) {
            Log.w(tag, "setRepeatingRequest failed", error)
            onError(error)
        }
    }

    private fun findCameraId(useFrontCamera: Boolean, preferredBackCameraId: String?): String {
        val targetFacing = if (useFrontCamera) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        if (!useFrontCamera && !preferredBackCameraId.isNullOrBlank()) {
            val preferredFacing = runCatching {
                cameraManager.getCameraCharacteristics(preferredBackCameraId)
                    .get(CameraCharacteristics.LENS_FACING)
            }.getOrNull()
            if (preferredFacing == CameraCharacteristics.LENS_FACING_BACK) {
                return preferredBackCameraId
            }
        }
        return cameraManager.cameraIdList.firstOrNull { cameraId ->
            cameraManager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: cameraManager.cameraIdList.first()
    }

    private fun selectTargetFpsRange(characteristics: CameraCharacteristics): Range<Int>? {
        val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        val desired = streamFps
        return ranges.firstOrNull { it.lower == desired && it.upper == desired }
            ?: ranges.filter { it.upper == desired }.maxByOrNull { it.lower }
            ?: ranges.filter { it.lower <= desired && it.upper >= desired }.maxByOrNull { it.lower }
            ?: ranges.minWithOrNull(
                compareBy<Range<Int>>(
                    { abs(it.upper - desired) },
                    { abs(it.lower - desired) },
                ),
            )
    }

    private fun zoomCrop(sensor: Rect, ratio: Float): Rect {
        val safeRatio = ratio.coerceIn(1f, maxZoomRatio)
        val cropWidth = (sensor.width() / safeRatio).toInt().coerceAtLeast(1)
        val cropHeight = (sensor.height() / safeRatio).toInt().coerceAtLeast(1)
        val left = sensor.left + (sensor.width() - cropWidth) / 2
        val top = sensor.top + (sensor.height() - cropHeight) / 2
        return Rect(left, top, left + cropWidth, top + cropHeight)
    }

    private fun meteringRect(crop: Rect, normalizedX: Float, normalizedY: Float): MeteringRectangle {
        val x = crop.left + (crop.width() * normalizedX.coerceIn(0f, 1f)).toInt()
        val y = crop.top + (crop.height() * normalizedY.coerceIn(0f, 1f)).toInt()
        val size = min(crop.width(), crop.height()) / 8
        val half = max(size / 2, 1)
        val rect = Rect(
            (x - half).coerceIn(crop.left, crop.right - 1),
            (y - half).coerceIn(crop.top, crop.bottom - 1),
            (x + half).coerceIn(crop.left + 1, crop.right),
            (y + half).coerceIn(crop.top + 1, crop.bottom),
        )
        return MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    private fun isCurrentGeneration(generation: Int): Boolean {
        return synchronized(lock) { generation == cameraGeneration }
    }

    data class State(
        val size: Size,
        val minZoomRatio: Float,
        val maxZoomRatio: Float,
    )
}
