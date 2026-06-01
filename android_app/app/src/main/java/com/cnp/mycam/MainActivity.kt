package com.cnp.mycam

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.Image
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private val logTag = "MyCam"
    private val streamFps = 30
    private val streamFrameIntervalNs = 1_000_000_000L / streamFps
    private val jpegFrameIntervalNs = 1_000_000_000L / 10
    private val phonePreviewFrameIntervalNs = 1_000_000_000L / 12
    private val cameraManager by lazy { getSystemService(CameraManager::class.java) }
    private val resolutionOptions = listOf(
        StreamResolution("640 x 360", 640, 360, 4_000_000),
        StreamResolution("960 x 540", 960, 540, 6_000_000),
        StreamResolution("1280 x 720", 1280, 720, 8_000_000),
        StreamResolution("1920 x 1080", 1920, 1080, 8_000_000),
    )
    private val frameStore = FrameStore()
    private val rawFrameStore = FrameStore()
    private val phonePreviewFrameStore = FrameStore()
    private val h264ChunkStore = H264ChunkStore()
    private val server = MjpegServer(
        frameStore = frameStore,
        rawFrameStore = rawFrameStore,
        phonePreviewFrameStore = phonePreviewFrameStore,
        h264ChunkStore = h264ChunkStore,
        onH264ClientConnected = {
            camera2Pipeline?.requestKeyFrame()
            surfaceH264Encoder?.requestKeyFrame()
            h264Encoder?.requestKeyFrame()
        },
        onControlRequest = { requestLine -> handleRemoteControl(requestLine) },
        onStatusRequest = { buildStatusJson() },
    )
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var statusPanel: LinearLayout
    private lateinit var controlsPanel: LinearLayout
    private lateinit var settingsPanel: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var mirrorButton: MyCamIconButton
    private lateinit var flashButton: MyCamIconButton
    private lateinit var switchCameraButton: MyCamIconButton
    private lateinit var orientationIconButton: MyCamIconButton
    private lateinit var settingsIconButton: MyCamIconButton
    private lateinit var resolutionButton: Button
    private lateinit var orientationButton: Button
    private lateinit var cameraButton: Button
    private lateinit var jpegModeButton: Button
    private lateinit var previewView: TextureView
    private lateinit var phonePreviewImage: ImageView
    private lateinit var focusRing: TextView
    private lateinit var gestureDetector: GestureDetector
    private var camera2Pipeline: Camera2Pipeline? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var h264Encoder: H264Encoder? = null
    private var surfaceH264Encoder: SurfaceH264Encoder? = null
    private var h264Error: Throwable? = null
    private var selectedResolutionIndex = 0
    private var usePortraitMode = false
    private var useFrontCamera = false
    private var selectedRearCameraId = ""
    private var jpegMjpegEnabled = false
    private var phonePreviewEnabled = true
    private var mirrorOutput = false
    private var flashEnabled = false
    private var selectedZoomRatio = 1f
    private var minZoomRatio = 1f
    private var maxZoomRatio = 1f
    private var touchFocusLocked = false
    private var encoderWidth = 0
    private var encoderHeight = 0
    private var lastEncodedAtNs = 0L
    private var lastJpegAtNs = 0L
    private var lastPhonePreviewAtNs = 0L
    private var lastRotation = Surface.ROTATION_0
    private var cameraGeneration = 0
    private var gpuPreviewSurface: Surface? = null
    private var gpuPreviewWidth = 0
    private var gpuPreviewHeight = 0
    @Volatile
    private var isDestroying = false

    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startCamera()
        } else {
            statusText.text = "Camera permission is required."
        }
    }

    private val selectedResolution: StreamResolution
        get() = resolutionOptions[selectedResolutionIndex]

    private val currentStreamResolution: StreamResolution
        get() = selectedResolution.forOrientation(usePortraitMode)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        selectedResolutionIndex = loadResolutionIndex()
        usePortraitMode = loadUsePortraitMode()
        useFrontCamera = loadUseFrontCamera()
        selectedRearCameraId = loadSelectedRearCameraId()
        jpegMjpegEnabled = loadJpegMjpegEnabled()
        phonePreviewEnabled = loadPhonePreviewEnabled()
        mirrorOutput = loadMirrorOutput()
        flashEnabled = loadFlashEnabled()
        selectedZoomRatio = loadZoomRatio()
        applyRequestedOrientation()
        cameraExecutor = Executors.newSingleThreadExecutor()
        buildUi()
        server.start()
        updateStatusText()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        isDestroying = true
        super.onDestroy()
        stopCamera2Pipeline()
        server.stop()
        h264Encoder?.stop()
        h264Encoder = null
        stopSurfaceEncoder()
        gpuPreviewSurface?.release()
        gpuPreviewSurface = null
        cameraExecutor.shutdown()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val rotation = previewView.display?.rotation ?: Surface.ROTATION_0
        preview?.targetRotation = rotation
        analysis?.targetRotation = rotation
        lastRotation = rotation
        lastPhonePreviewAtNs = 0L
        lastJpegAtNs = 0L
    }

    private fun buildUi() {
        gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(event: MotionEvent): Boolean {
                    return true
                }

                override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
                    focusAt(event.x, event.y)
                    return true
                }

                override fun onDoubleTap(event: MotionEvent): Boolean {
                    resetAutoFocus()
                    return true
                }

                override fun onScroll(
                    downEvent: MotionEvent?,
                    currentEvent: MotionEvent,
                    distanceX: Float,
                    distanceY: Float,
                ): Boolean {
                    if (kotlin.math.abs(distanceY) > kotlin.math.abs(distanceX)) {
                        changeZoomByDrag(distanceY)
                        return true
                    }
                    return false
                }
            },
        )

        previewView = TextureView(this).apply {
            isOpaque = true
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    gpuPreviewSurface?.release()
                    gpuPreviewSurface = Surface(surface)
                    gpuPreviewWidth = width
                    gpuPreviewHeight = height
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        restartCamera(0)
                    }
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    gpuPreviewWidth = width
                    gpuPreviewHeight = height
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        restartCamera(0)
                    }
                }

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    stopCamera2Pipeline()
                    gpuPreviewSurface?.release()
                    gpuPreviewSurface = null
                    gpuPreviewWidth = 0
                    gpuPreviewHeight = 0
                    if (::phonePreviewImage.isInitialized) {
                        phonePreviewImage.visibility = if (phonePreviewEnabled) View.VISIBLE else View.GONE
                    }
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
            setOnTouchListener { _, event ->
                gestureDetector.onTouchEvent(event)
                if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                    saveZoomRatio()
                }
                true
            }
        }
        phonePreviewImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF000000.toInt())
            visibility = View.GONE
        }
        focusRing = TextView(this).apply {
            text = "□"
            textSize = 56f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            alpha = 0f
        }

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            setShadowLayer(5f, 0f, 2f, 0xCC000000.toInt())
            setPadding(16, 0, 16, 0)
            gravity = Gravity.CENTER
            maxLines = 2
        }
        mirrorButton = MyCamIconButton(this, MyCamIcon.MIRROR).apply {
            active = mirrorOutput
            setOnClickListener { toggleMirrorOutput() }
        }
        flashButton = MyCamIconButton(this, MyCamIcon.FLASH).apply {
            active = flashEnabled
            setOnClickListener { toggleFlash() }
        }
        switchCameraButton = MyCamIconButton(this, MyCamIcon.SWITCH_CAMERA).apply {
            setOnClickListener { toggleCamera() }
        }
        orientationIconButton = MyCamIconButton(this, MyCamIcon.ORIENTATION).apply {
            active = usePortraitMode
            setOnClickListener { toggleStreamOrientation() }
        }
        settingsIconButton = MyCamIconButton(this, MyCamIcon.SETTINGS).apply {
            setOnClickListener { openSettings() }
        }
        resolutionButton = Button(this).apply {
            text = resolutionButtonLabel()
            setOnClickListener { cycleResolution() }
        }
        orientationButton = Button(this).apply {
            text = orientationButtonLabel()
            setOnClickListener { toggleStreamOrientation() }
        }
        cameraButton = Button(this).apply {
            text = cameraButtonLabel()
            setOnClickListener { toggleCamera() }
        }
        jpegModeButton = Button(this).apply {
            text = jpegModeButtonLabel()
            setOnClickListener { toggleJpegMjpeg() }
        }
        statusPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 18, 16, 0)
            gravity = Gravity.CENTER
            addView(
                statusText,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        controlsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 0, 16, 22)
            val itemParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = 4
                rightMargin = 4
            }
            addView(mirrorButton, itemParams)
            addView(flashButton, LinearLayout.LayoutParams(itemParams))
            addView(switchCameraButton, LinearLayout.LayoutParams(itemParams))
            addView(orientationIconButton, LinearLayout.LayoutParams(itemParams))
            addView(settingsIconButton, LinearLayout.LayoutParams(itemParams))
        }
        updateControlButtons()
        settingsPanel = buildSettingsPanel()

        val layout = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(
                previewView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                phonePreviewImage,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                focusRing,
                FrameLayout.LayoutParams(
                    120,
                    120,
                ),
            )
            addView(
                statusPanel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP,
                ),
            )
            addView(
                controlsPanel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ),
            )
            addView(
                settingsPanel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        setContentView(layout)
        applyPhonePreviewVisibility()
        applyBottomInsetPadding()
    }

    private fun applyBottomInsetPadding() {
        statusPanel.setOnApplyWindowInsetsListener { view, insets ->
            val statusBarTop = insets.getInsets(WindowInsets.Type.statusBars()).top
            view.setPadding(16, statusBarTop + 14, 16, 0)
            insets
        }
        controlsPanel.setOnApplyWindowInsetsListener { view, insets ->
            val navigationBarBottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            view.setPadding(16, 0, 16, navigationBarBottom + 18)
            insets
        }
        statusPanel.requestApplyInsets()
        controlsPanel.requestApplyInsets()
    }

    private fun buildSettingsPanel(): LinearLayout {
        val backButton = Button(this).apply {
            text = "미리보기로 돌아가기"
            setOnClickListener { closeSettings() }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xEEFFFFFF.toInt())
            visibility = View.GONE
            setPadding(32, 32, 32, 32)
            addView(
                TextView(context).apply {
                    text = "설정"
                    textSize = 24f
                    setTextColor(0xFF111827.toInt())
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, 24)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                resolutionButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                orientationButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                cameraButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                jpegModeButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                backButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun openSettings() {
        settingsPanel.visibility = View.VISIBLE
    }

    private fun closeSettings() {
        settingsPanel.visibility = View.GONE
    }

    private fun cycleResolution() {
        setResolutionIndex((selectedResolutionIndex + 1) % resolutionOptions.size)
    }

    private fun setResolutionIndex(index: Int) {
        if (index !in resolutionOptions.indices) return
        if (selectedResolutionIndex == index) {
            resolutionButton.text = resolutionButtonLabel()
            updateStatusText()
            return
        }

        selectedResolutionIndex = index
        saveResolutionIndex()
        resolutionButton.text = resolutionButtonLabel()
        updateStatusText()
        closeSettings()
        restartCamera()
    }

    private fun toggleStreamOrientation() {
        usePortraitMode = !usePortraitMode
        saveUsePortraitMode()
        orientationButton.text = orientationButtonLabel()
        resolutionButton.text = resolutionButtonLabel()
        updateControlButtons()
        updateStatusText("방향을 변경하는 중입니다.")
        closeSettings()
        restartCameraForFixedOrientation()
    }

    private fun toggleMirrorOutput() {
        mirrorOutput = !mirrorOutput
        saveMirrorOutput()
        updateControlButtons()
        updateStatusText("좌우반전 설정을 적용하는 중입니다.")
        restartCamera()
    }

    private fun toggleFlash() {
        val next = !flashEnabled
        if (next && useFrontCamera) {
            flashEnabled = false
            saveFlashEnabled()
            updateControlButtons()
            updateStatusText("전면 카메라에서는 플래시를 사용할 수 없습니다.")
            return
        }

        val applied = camera2Pipeline?.setFlashEnabled(next) ?: true
        if (!applied && next) {
            flashEnabled = false
            saveFlashEnabled()
            updateControlButtons()
            updateStatusText("이 카메라에서는 플래시를 사용할 수 없습니다.")
            return
        }

        flashEnabled = next
        saveFlashEnabled()
        updateControlButtons()
        updateStatusText("")
    }

    private fun restartCameraForFixedOrientation() {
        stopCamera2Pipeline()
        applyRequestedOrientation()
        previewView.postDelayed({
            restartCamera(delayMs = 350L)
        }, 450L)
    }

    private fun applyRequestedOrientation() {
        requestedOrientation = if (usePortraitMode) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    private fun changeZoomByDrag(distanceY: Float) {
        val height = previewView.height.takeIf { it > 0 } ?: return
        val zoomRange = maxZoomRatio - minZoomRatio
        val delta = (distanceY / height) * zoomRange * 1.8f
        changeZoom(delta)
    }

    private fun changeZoom(delta: Float) {
        selectedZoomRatio = (selectedZoomRatio + delta).coerceIn(minZoomRatio, maxZoomRatio)
        applyZoom()
    }

    private fun toggleCamera() {
        useFrontCamera = !useFrontCamera
        saveUseFrontCamera()
        mirrorOutput = loadMirrorOutput()
        cameraButton.text = cameraButtonLabel()
        if (useFrontCamera && flashEnabled) {
            flashEnabled = false
            saveFlashEnabled()
        }
        selectedZoomRatio = 1f
        saveZoomRatio()
        resetAutoFocus()
        updateControlButtons()
        updateStatusText()
        closeSettings()
        restartCamera()
    }

    private fun setRearCameraIndex(index: Int): Boolean {
        val options = rearCameraOptions()
        val option = options.getOrNull(index) ?: return false
        selectedRearCameraId = option.id
        saveSelectedRearCameraId()
        useFrontCamera = false
        saveUseFrontCamera()
        mirrorOutput = loadMirrorOutput()
        if (flashEnabled && option.flashAvailable.not()) {
            flashEnabled = false
            saveFlashEnabled()
        }
        selectedZoomRatio = 1f
        saveZoomRatio()
        resetAutoFocus()
        cameraButton.text = cameraButtonLabel()
        updateControlButtons()
        updateStatusText("후면 카메라를 변경합니다.")
        closeSettings()
        restartCamera()
        return true
    }

    private fun toggleJpegMjpeg() {
        jpegMjpegEnabled = !jpegMjpegEnabled
        saveJpegMjpegEnabled()
        jpegModeButton.text = jpegModeButtonLabel()
        if (!jpegMjpegEnabled) {
            frameStore.clear()
        }
        updateStatusText()
        closeSettings()
    }

    private fun setPhonePreviewEnabled(enabled: Boolean) {
        if (phonePreviewEnabled == enabled) {
            updateStatusText("")
            return
        }

        phonePreviewEnabled = enabled
        savePhonePreviewEnabled()
        applyPhonePreviewVisibility()
        updateStatusText(if (phonePreviewEnabled) "폰 미리보기를 켭니다." else "폰 미리보기를 끕니다.")
        restartCamera(0)
    }

    private fun applyPhonePreviewVisibility() {
        if (!::previewView.isInitialized || !::phonePreviewImage.isInitialized) return

        previewView.visibility = if (phonePreviewEnabled) View.VISIBLE else View.INVISIBLE
        if (!phonePreviewEnabled) {
            phonePreviewImage.setImageDrawable(null)
            phonePreviewImage.visibility = View.GONE
            phonePreviewFrameStore.clear()
            focusRing.animate().cancel()
            focusRing.alpha = 0f
        }
    }

    private fun restartCamera(delayMs: Long = 250L) {
        if (isDestroying) return
        val generation = ++cameraGeneration
        server.disconnectH264Clients()
        phonePreviewImage.setImageDrawable(null)
        stopCamera2Pipeline()

        previewView.postDelayed({
            if (generation != cameraGeneration) return@postDelayed
            resetEncoderOnAnalyzerThread()
            stopSurfaceEncoder()
            lastPhonePreviewAtNs = 0L
            lastJpegAtNs = 0L
            startCamera()
        }, delayMs)
    }

    private fun startCamera() {
        if (isDestroying) return
        val streamResolution = currentStreamResolution
        val cpuPreviewResolution = camera2CpuPreviewResolution(streamResolution)
        ++cameraGeneration
        server.disconnectH264Clients()
        resetEncoderOnAnalyzerThread()
        stopSurfaceEncoder()
        h264ChunkStore.resetForNewClient()
        camera2Pipeline?.stop()
        val phonePreviewSurface = gpuPreviewSurface?.takeIf {
            phonePreviewEnabled &&
            it.isValid && gpuPreviewWidth > 0 && gpuPreviewHeight > 0
        }
        val useGpuPhonePreview = phonePreviewSurface != null
        val enableCpuImages = jpegMjpegEnabled || (phonePreviewEnabled && !useGpuPhonePreview)
        previewView.visibility = if (phonePreviewEnabled) View.VISIBLE else View.INVISIBLE
        phonePreviewImage.visibility = if (phonePreviewEnabled && !useGpuPhonePreview) View.VISIBLE else View.GONE
        val streamMirrorHorizontal = effectiveStreamMirrorHorizontal()
        val selectedRearCamera = selectedRearCameraOptionOrNull()
        camera2Pipeline = Camera2Pipeline(
            context = this,
            chunkStore = h264ChunkStore,
            streamFps = streamFps,
            onImage = { image -> handleCamera2Image(image) },
            onStarted = { minZoom, maxZoom ->
                runOnUiThread {
                    minZoomRatio = minZoom
                    maxZoomRatio = maxZoom
                    selectedZoomRatio = selectedZoomRatio.coerceIn(minZoomRatio, maxZoomRatio)
                    updateStatusText("")
                }
            },
            onError = { error ->
                Log.w(logTag, "Camera2 pipeline failed", error)
                runOnUiThread {
                    updateStatusText("Camera2 오류: ${error.message ?: error.javaClass.simpleName}")
                }
            },
        ).also { pipeline ->
            pipeline.start(
                useFrontCamera = useFrontCamera,
                backCameraId = selectedRearCamera?.openCameraId,
                physicalBackCameraId = selectedRearCamera?.physicalCameraId,
                width = streamResolution.width,
                height = streamResolution.height,
                bitRate = streamResolution.bitRate,
                previewWidth = cpuPreviewResolution.width,
                previewHeight = cpuPreviewResolution.height,
                portraitMode = usePortraitMode,
                mirrorHorizontal = streamMirrorHorizontal,
                phonePreviewSurface = phonePreviewSurface,
                phonePreviewWidth = gpuPreviewWidth,
                phonePreviewHeight = gpuPreviewHeight,
                phonePreviewRotationDegrees = phonePreviewRotationDegrees(),
                phonePreviewMirrorHorizontal = effectivePreviewMirrorHorizontal(),
                phonePreviewMirrorVertical = effectivePreviewMirrorVertical(),
                enableImageReader = enableCpuImages,
                enableFlash = flashEnabled,
                initialZoomRatio = selectedZoomRatio,
            )
        }
    }

    private fun camera2CpuPreviewResolution(streamResolution: StreamResolution): StreamResolution {
        val sourceWidth = maxOf(streamResolution.width, streamResolution.height)
        val sourceHeight = minOf(streamResolution.width, streamResolution.height)
        if (jpegMjpegEnabled) {
            return StreamResolution("preview", sourceWidth, sourceHeight, streamResolution.bitRate)
        }

        val previewWidth = sourceWidth.coerceAtMost(640)
        val previewHeight = ((previewWidth * sourceHeight) / sourceWidth)
            .coerceAtLeast(2)
            .let { if (it % 2 == 0) it else it - 1 }
        return StreamResolution("preview", previewWidth, previewHeight, streamResolution.bitRate)
    }

    private fun selectedRearCameraOptionOrNull(): RearCameraOption? {
        val options = rearCameraOptions()
        if (options.isEmpty()) return null
        val selected = options.firstOrNull { it.id == selectedRearCameraId } ?: options.first()
        if (selected.id != selectedRearCameraId) {
            selectedRearCameraId = selected.id
            saveSelectedRearCameraId()
        }
        return selected
    }

    private fun rearCameraOptions(): List<RearCameraOption> {
        return runCatching {
            cameraManager.cameraIdList.flatMap { cameraId ->
                val characteristics = cameraManager.getCameraCharacteristics(cameraId)
                if (characteristics.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) {
                    return@flatMap emptyList()
                }

                val options = mutableListOf(
                    RearCameraOption(
                        id = "open:$cameraId",
                        openCameraId = cameraId,
                        physicalCameraId = null,
                        focalLength = focalLengthOf(characteristics),
                        maxZoom = maxZoomOf(characteristics),
                        flashAvailable = flashAvailableOf(characteristics),
                    ),
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    characteristics.physicalCameraIds.forEach { physicalCameraId ->
                        val physicalCharacteristics = runCatching {
                            cameraManager.getCameraCharacteristics(physicalCameraId)
                        }.getOrNull() ?: return@forEach
                        val physicalFacing = physicalCharacteristics.get(CameraCharacteristics.LENS_FACING)
                        if (physicalFacing != CameraCharacteristics.LENS_FACING_BACK) {
                            return@forEach
                        }
                        options.add(
                            RearCameraOption(
                                id = "physical:$cameraId:$physicalCameraId",
                                openCameraId = cameraId,
                                physicalCameraId = physicalCameraId,
                                focalLength = focalLengthOf(physicalCharacteristics),
                                maxZoom = maxZoomOf(physicalCharacteristics),
                                flashAvailable = flashAvailableOf(physicalCharacteristics),
                            ),
                        )
                    }
                }

                options
            }
                .distinctBy { it.id }
                .sortedWith(compareBy<RearCameraOption> { it.focalLength }.thenBy { it.id })
        }.getOrDefault(emptyList())
    }

    private fun focalLengthOf(characteristics: CameraCharacteristics): Float {
        return characteristics
            .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.maxOrNull() ?: 0f
    }

    private fun maxZoomOf(characteristics: CameraCharacteristics): Float {
        return characteristics
            .get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
            ?.coerceAtLeast(1f) ?: 1f
    }

    private fun flashAvailableOf(characteristics: CameraCharacteristics): Boolean {
        return characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    }

    private fun handleCamera2Image(image: Image) {
        val phonePreviewRotationDegrees = phonePreviewRotationDegrees()
        val jpegRotationDegrees = if (usePortraitMode) 90 else 0
        val now = System.nanoTime()
        val useCpuPhonePreview = phonePreviewEnabled &&
            (gpuPreviewSurface?.isValid != true || gpuPreviewWidth <= 0 || gpuPreviewHeight <= 0)
        if (useCpuPhonePreview && now - lastPhonePreviewAtNs >= phonePreviewFrameIntervalNs) {
            updatePhonePreview(image, phonePreviewRotationDegrees)
            lastPhonePreviewAtNs = now
        }
        if (jpegMjpegEnabled && now - lastJpegAtNs >= jpegFrameIntervalNs) {
            updateJpegFrame(image, jpegRotationDegrees)
            lastJpegAtNs = now
        }
    }

    private fun encodeH264(image: ImageProxy) {
        if (h264Error != null) return

        try {
            if (h264Encoder != null && (encoderWidth != image.width || encoderHeight != image.height)) {
                h264Encoder?.stop()
                h264Encoder = null
                h264Error = null
                encoderWidth = 0
                encoderHeight = 0
                h264ChunkStore.resetForNewClient()
            }

            val encoder = h264Encoder ?: H264Encoder(
                image.width,
                image.height,
                streamFps,
                currentStreamResolution.bitRate,
                h264ChunkStore,
            ).also {
                it.start()
                h264Encoder = it
                encoderWidth = image.width
                encoderHeight = image.height
            }
            encoder.encode(image)
        } catch (error: Throwable) {
            h264Error = error
            h264Encoder?.stop()
            h264Encoder = null
            runOnUiThread {
                statusText.text = "H.264 failed: ${error.message}"
            }
        }
    }

    private fun provideEncoderSurface(request: SurfaceRequest, resolution: StreamResolution, generation: Int) {
        safeCameraExecute {
            try {
                if (isDestroying || generation != cameraGeneration) {
                    request.willNotProvideSurface()
                } else {
                    val current = surfaceH264Encoder
                    val requestedWidth = request.resolution.width
                    val requestedHeight = request.resolution.height
                    if (current == null || encoderWidth != requestedWidth || encoderHeight != requestedHeight) {
                        stopSurfaceEncoder()
                        h264ChunkStore.resetForNewClient()
                        val encoder = SurfaceH264Encoder(
                            requestedWidth,
                            requestedHeight,
                            streamFps,
                            resolution.bitRate,
                            h264ChunkStore,
                        )
                        encoder.start()
                        surfaceH264Encoder = encoder
                        encoderWidth = requestedWidth
                        encoderHeight = requestedHeight
                        request.provideSurface(encoder.inputSurface, ContextCompat.getMainExecutor(this)) {
                            stopSurfaceEncoderIfCurrent(encoder)
                        }
                    } else {
                        request.provideSurface(current.inputSurface, ContextCompat.getMainExecutor(this)) {
                            stopSurfaceEncoderIfCurrent(current)
                        }
                    }
                }
            } catch (error: Throwable) {
                h264Error = error
                runOnUiThread {
                    statusText.text = "Surface H.264 failed: ${error.message}"
                }
                request.willNotProvideSurface()
            }
        }
    }

    private fun safeCameraExecute(block: () -> Unit) {
        if (isDestroying || cameraExecutor.isShutdown) return
        try {
            cameraExecutor.execute(block)
        } catch (error: Throwable) {
            Log.w(logTag, "Camera executor rejected task", error)
        }
    }

    private fun stopSurfaceEncoder() {
        surfaceH264Encoder?.stop()
        surfaceH264Encoder = null
        encoderWidth = 0
        encoderHeight = 0
    }

    private fun stopSurfaceEncoderIfCurrent(encoder: SurfaceH264Encoder) {
        if (surfaceH264Encoder === encoder) {
            stopSurfaceEncoder()
        } else {
            encoder.stop()
        }
    }

    private fun updateJpegFrame(image: ImageProxy) {
        try {
            val nv21 = imageToNv21(image)
            val rawJpeg = ByteArrayOutputStream()
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 85, rawJpeg)

            val bitmap = BitmapFactory.decodeByteArray(rawJpeg.toByteArray(), 0, rawJpeg.size())
                ?: return
            val normalized = normalizeJpegBitmap(bitmap, image.imageInfo.rotationDegrees, currentStreamResolution)
            val output = ByteArrayOutputStream()
            normalized.compress(Bitmap.CompressFormat.JPEG, 82, output)
            frameStore.update(output.toByteArray())

            if (normalized !== bitmap) normalized.recycle()
            bitmap.recycle()
        } catch (error: Throwable) {
            Log.w(logTag, "JPEG frame update failed", error)
            // Keep H.264 streaming alive even if MJPEG fallback frame generation fails.
        }
    }

    private fun updateJpegFrame(image: Image, rotationDegrees: Int) {
        try {
            val nv21 = imageToNv21(image)
            val rawJpeg = ByteArrayOutputStream()
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 85, rawJpeg)

            val bitmap = BitmapFactory.decodeByteArray(rawJpeg.toByteArray(), 0, rawJpeg.size())
                ?: return
            val normalized = normalizeJpegBitmap(bitmap, rotationDegrees, currentStreamResolution)
            val output = ByteArrayOutputStream()
            normalized.compress(Bitmap.CompressFormat.JPEG, 82, output)
            frameStore.update(output.toByteArray())

            if (normalized !== bitmap) normalized.recycle()
            bitmap.recycle()
        } catch (error: Throwable) {
            Log.w(logTag, "Camera2 JPEG frame update failed", error)
        }
    }

    private fun updatePhonePreview(image: ImageProxy) {
        try {
            val nv21 = imageToNv21(image)
            val rawJpeg = ByteArrayOutputStream()
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 60, rawJpeg)
            rawFrameStore.update(rawJpeg.toByteArray())

            val bitmap = BitmapFactory.decodeByteArray(rawJpeg.toByteArray(), 0, rawJpeg.size())
                ?: return
            val normalized = normalizeJpegBitmap(
                bitmap,
                image.imageInfo.rotationDegrees,
                currentStreamResolution,
                scaleToStream = false,
            )
            val previewBitmap = transformPreviewBitmapIfNeeded(normalized)
            val previewJpeg = ByteArrayOutputStream()
            previewBitmap.compress(Bitmap.CompressFormat.JPEG, 85, previewJpeg)
            phonePreviewFrameStore.update(previewJpeg.toByteArray())
            runOnUiThread {
                phonePreviewImage.setImageBitmap(previewBitmap)
            }
            if (previewBitmap !== normalized) {
                normalized.recycle()
            }
            if (normalized !== bitmap) {
                bitmap.recycle()
            }
        } catch (error: Throwable) {
            Log.w(logTag, "Phone preview update failed", error)
            // Phone preview is best-effort and must not interrupt the stream.
        }
    }

    private fun updatePhonePreview(image: Image, rotationDegrees: Int) {
        try {
            val nv21 = imageToNv21(image)
            val rawJpeg = ByteArrayOutputStream()
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 60, rawJpeg)
            rawFrameStore.update(rawJpeg.toByteArray())

            val bitmap = BitmapFactory.decodeByteArray(rawJpeg.toByteArray(), 0, rawJpeg.size())
                ?: return
            val normalized = normalizeJpegBitmap(
                bitmap,
                rotationDegrees,
                currentStreamResolution,
                scaleToStream = false,
            )
            val previewBitmap = transformPreviewBitmapIfNeeded(normalized)
            val previewJpeg = ByteArrayOutputStream()
            previewBitmap.compress(Bitmap.CompressFormat.JPEG, 85, previewJpeg)
            phonePreviewFrameStore.update(previewJpeg.toByteArray())
            runOnUiThread {
                phonePreviewImage.setImageBitmap(previewBitmap)
            }
            if (previewBitmap !== normalized) {
                normalized.recycle()
            }
            if (normalized !== bitmap) {
                bitmap.recycle()
            }
        } catch (error: Throwable) {
            Log.w(logTag, "Camera2 phone preview update failed", error)
        }
    }

    private fun normalizeJpegBitmap(
        source: Bitmap,
        rotationDegrees: Int,
        resolution: StreamResolution,
        scaleToStream: Boolean = true,
    ): Bitmap {
        val rotated = if (rotationDegrees == 0) {
            source
        } else {
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        }

        val portrait = rotated.height >= rotated.width
        val targetRatio = if (portrait) 9f / 16f else 16f / 9f
        val currentRatio = rotated.width.toFloat() / rotated.height.toFloat()

        val cropWidth: Int
        val cropHeight: Int
        if (currentRatio > targetRatio) {
            cropHeight = rotated.height
            cropWidth = (cropHeight * targetRatio).toInt()
        } else {
            cropWidth = rotated.width
            cropHeight = (cropWidth / targetRatio).toInt()
        }

        val cropLeft = ((rotated.width - cropWidth) / 2).coerceAtLeast(0)
        val cropTop = ((rotated.height - cropHeight) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(rotated, cropLeft, cropTop, cropWidth, cropHeight)
        if (rotated !== source && rotated !== cropped) rotated.recycle()

        val outputWidth = if (scaleToStream) {
            if (portrait) resolution.height else resolution.width
        } else {
            cropWidth
        }
        val outputHeight = if (scaleToStream) {
            if (portrait) resolution.width else resolution.height
        } else {
            cropHeight
        }
        if (cropped.width == outputWidth && cropped.height == outputHeight) {
            return cropped
        }

        val scaled = Bitmap.createScaledBitmap(cropped, outputWidth, outputHeight, true)
        cropped.recycle()
        return scaled
    }

    private fun transformPreviewBitmapIfNeeded(source: Bitmap): Bitmap {
        val scaleX = if (effectivePreviewMirrorHorizontal()) -1f else 1f
        val scaleY = if (effectivePreviewMirrorVertical()) 1f else 1f
        if (scaleX == 1f && scaleY == 1f) return source

        val matrix = Matrix().apply { postScale(scaleX, scaleY) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun effectivePreviewMirrorHorizontal(): Boolean {
        return !mirrorOutput
    }

    private fun effectivePreviewMirrorVertical(): Boolean {
        return false
    }

    private fun phonePreviewRotationDegrees(): Int {
        return 90
    }

    private fun effectiveStreamMirrorHorizontal(): Boolean {
        val rearCameraCorrection = !useFrontCamera
        return mirrorOutput xor rearCameraCorrection
    }

    private fun imageToNv21(image: ImageProxy): ByteArray {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        return imagePlanesToNv21(
            image.width,
            image.height,
            yPlane.buffer,
            yPlane.rowStride,
            yPlane.pixelStride,
            uPlane.buffer,
            uPlane.rowStride,
            uPlane.pixelStride,
            vPlane.buffer,
            vPlane.rowStride,
            vPlane.pixelStride,
        )
    }

    private fun imageToNv21(image: Image): ByteArray {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        return imagePlanesToNv21(
            image.width,
            image.height,
            yPlane.buffer,
            yPlane.rowStride,
            yPlane.pixelStride,
            uPlane.buffer,
            uPlane.rowStride,
            uPlane.pixelStride,
            vPlane.buffer,
            vPlane.rowStride,
            vPlane.pixelStride,
        )
    }

    private fun imagePlanesToNv21(
        width: Int,
        height: Int,
        yBuffer: java.nio.ByteBuffer,
        yRowStride: Int,
        yPixelStride: Int,
        uBuffer: java.nio.ByteBuffer,
        uRowStride: Int,
        uPixelStride: Int,
        vBuffer: java.nio.ByteBuffer,
        vRowStride: Int,
        vPixelStride: Int,
    ): ByteArray {
        val ySize = width * height
        val uvSize = width * height / 4
        val nv21 = ByteArray(ySize + uvSize * 2)

        var outputOffset = 0
        for (row in 0 until height) {
            val rowOffset = row * yRowStride
            for (col in 0 until width) {
                nv21[outputOffset++] = yBuffer.get(rowOffset + col * yPixelStride)
            }
        }

        outputOffset = ySize
        for (row in 0 until height / 2) {
            val uRowOffset = row * uRowStride
            val vRowOffset = row * vRowStride
            for (col in 0 until width / 2) {
                nv21[outputOffset++] = vBuffer.get(vRowOffset + col * vPixelStride)
                nv21[outputOffset++] = uBuffer.get(uRowOffset + col * uPixelStride)
            }
        }

        return nv21
    }

    private fun updateStatusText(message: String = "") {
        val focusMode = if (touchFocusLocked) "터치 고정" else "자동"
        val cameraName = if (useFrontCamera) "전면" else "후면"
        val orientationName = if (usePortraitMode) "세로" else "가로"
        val streamMode = if (jpegMjpegEnabled) "H.264 + JPEG" else "H.264 Only"
        val mirrorMode = if (mirrorOutput) "반전 켬" else "반전 끔"
        val flashMode = if (flashEnabled) "플래시 켬" else "플래시 끔"
        val summary = "$cameraName · $orientationName · ${currentStreamResolution.label} · ${String.format("%.2f", selectedZoomRatio)}x · 초점 $focusMode · $mirrorMode · $flashMode · $streamMode"
        statusText.text = if (message.isBlank()) summary else "$message\n$summary"
    }

    private fun updateControlButtons() {
        if (::mirrorButton.isInitialized) mirrorButton.active = mirrorOutput
        if (::flashButton.isInitialized) flashButton.active = flashEnabled
        if (::switchCameraButton.isInitialized) switchCameraButton.active = useFrontCamera
        if (::orientationIconButton.isInitialized) orientationIconButton.active = usePortraitMode
    }

    private fun applyZoom() {
        selectedZoomRatio = camera2Pipeline?.setZoomRatio(selectedZoomRatio)
            ?: selectedZoomRatio.coerceIn(minZoomRatio, maxZoomRatio)
        updateStatusText("")
    }

    private fun setZoomRatio(ratio: Float) {
        selectedZoomRatio = ratio.coerceIn(minZoomRatio, maxZoomRatio)
        applyZoom()
        saveZoomRatio()
    }

    private fun cameraButtonLabel(): String {
        return if (useFrontCamera) "카메라: 전면" else "카메라: 후면"
    }

    private fun orientationButtonLabel(): String {
        return if (usePortraitMode) "방향: 세로" else "방향: 가로"
    }

    private fun resolutionButtonLabel(): String {
        return "해상도: ${currentStreamResolution.label}"
    }

    private fun jpegModeButtonLabel(): String {
        return if (jpegMjpegEnabled) "스트림: H.264 + JPEG/MJPEG" else "스트림: H.264 Only"
    }

    private fun handleRemoteControl(requestLine: String): Boolean {
        return try {
            val path = requestLine.substringAfter("GET ", "").substringBefore(" ")
            val route = path.substringBefore("?")
            val query = parseQuery(path.substringAfter("?", ""))
            when (route) {
                "/control/zoom" -> {
                    val ratio = query["ratio"]?.toFloatOrNull()
                    val delta = query["delta"]?.toFloatOrNull()
                    runOnUiThread {
                        when {
                            ratio != null -> setZoomRatio(ratio)
                            delta != null -> changeZoom(delta)
                        }
                    }
                    ratio != null || delta != null
                }
                "/control/focus" -> {
                    val x = query["x"]?.toFloatOrNull()?.coerceIn(0f, 1f)
                    val y = query["y"]?.toFloatOrNull()?.coerceIn(0f, 1f)
                    if (x == null || y == null) {
                        false
                    } else {
                        runOnUiThread { focusAt(previewView.width * x, previewView.height * y) }
                        true
                    }
                }
                "/control/autofocus" -> {
                    runOnUiThread { resetAutoFocus() }
                    true
                }
                "/control/mirror" -> {
                    val enabled = query["enabled"].toControlBoolean()
                    runOnUiThread {
                        if (enabled == null || enabled != mirrorOutput) {
                            toggleMirrorOutput()
                        } else {
                            updateStatusText("")
                        }
                    }
                    true
                }
                "/control/flash" -> {
                    val enabled = query["enabled"].toControlBoolean()
                    runOnUiThread {
                        if (enabled == null || enabled != flashEnabled) {
                            toggleFlash()
                        } else {
                            updateStatusText("")
                        }
                    }
                    true
                }
                "/control/camera" -> {
                    val front = query["front"].toControlBoolean()
                    runOnUiThread {
                        if (front == null || front != useFrontCamera) {
                            toggleCamera()
                        } else {
                            updateStatusText("")
                        }
                    }
                    true
                }
                "/control/rear-camera" -> {
                    val index = query["index"]?.toIntOrNull()
                    val id = query["id"]
                    val options = rearCameraOptions()
                    val targetIndex = when {
                        index != null -> index
                        id != null -> options.indexOfFirst { it.id == id }
                        else -> -1
                    }
                    if (targetIndex !in options.indices) {
                        false
                    } else {
                        runOnUiThread { setRearCameraIndex(targetIndex) }
                        true
                    }
                }
                "/control/orientation" -> {
                    val portrait = query["portrait"].toControlBoolean()
                    runOnUiThread {
                        if (portrait == null || portrait != usePortraitMode) {
                            toggleStreamOrientation()
                        } else {
                            updateStatusText("")
                        }
                    }
                    true
                }
                "/control/phone-preview" -> {
                    val enabled = query["enabled"].toControlBoolean()
                    runOnUiThread {
                        setPhonePreviewEnabled(enabled ?: !phonePreviewEnabled)
                    }
                    true
                }
                "/control/restart" -> {
                    runOnUiThread { restartCamera(0) }
                    true
                }
                "/control/resolution" -> {
                    val index = query["index"]?.toIntOrNull()
                    val width = query["width"]?.toIntOrNull()
                    val height = query["height"]?.toIntOrNull()
                    val targetIndex = when {
                        index != null -> index
                        width != null && height != null -> resolutionOptions.indexOfFirst {
                            it.width == width && it.height == height
                        }
                        else -> -1
                    }
                    if (targetIndex !in resolutionOptions.indices) {
                        false
                    } else {
                        runOnUiThread { setResolutionIndex(targetIndex) }
                        true
                    }
                }
                else -> false
            }
        } catch (error: Throwable) {
            Log.w(logTag, "Remote control failed", error)
            false
        }
    }

    private fun String?.toControlBoolean(): Boolean? {
        return when (this?.lowercase()) {
            "1", "true", "yes", "on" -> true
            "0", "false", "no", "off" -> false
            else -> null
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split("&")
            .mapNotNull { part ->
                val key = part.substringBefore("=", "")
                if (key.isBlank()) return@mapNotNull null
                val value = part.substringAfter("=", "")
                URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
            }
            .toMap()
    }

    private fun buildStatusJson(): String {
        val streamResolution = currentStreamResolution
        val baseResolution = selectedResolution
        val h264Stats = h264ChunkStore.latestStats()
        val rearCameras = rearCameraOptions()
        val selectedRearCamera = selectedRearCameraOptionOrNull()
        val selectedRearIndex = rearCameras.indexOfFirst { it.id == selectedRearCamera?.id }
        val resolutions = JSONArray()
        resolutionOptions.forEachIndexed { index, resolution ->
            resolutions.put(JSONObject().apply {
                put("index", index)
                put("label", resolution.label)
                put("width", resolution.width)
                put("height", resolution.height)
                put("bitRate", resolution.bitRate)
            })
        }
        val rearCameraArray = JSONArray()
        rearCameras.forEachIndexed { index, camera ->
            rearCameraArray.put(JSONObject().apply {
                put("index", index)
                put("id", camera.id)
                put("openCameraId", camera.openCameraId)
                put("physicalCameraId", camera.physicalCameraId ?: "")
                put("physical", camera.physicalCameraId != null)
                put("label", camera.label(index))
                put("focalLength", camera.focalLength.toDouble())
                put("maxZoom", camera.maxZoom.toDouble())
                put("flashAvailable", camera.flashAvailable)
            })
        }

        return JSONObject().apply {
            put("zoomRatio", selectedZoomRatio.toDouble())
            put("minZoomRatio", minZoomRatio.toDouble())
            put("maxZoomRatio", maxZoomRatio.toDouble())
            put("resolutionIndex", selectedResolutionIndex)
            put("resolutionLabel", streamResolution.label)
            put("width", streamResolution.width)
            put("height", streamResolution.height)
            put("baseResolutionLabel", baseResolution.label)
            put("baseWidth", baseResolution.width)
            put("baseHeight", baseResolution.height)
            put("portrait", usePortraitMode)
            put("frontCamera", useFrontCamera)
            put("rearCameraIndex", selectedRearIndex.coerceAtLeast(0))
            put("rearCameraId", rearCameras.getOrNull(selectedRearIndex)?.id ?: "")
            put("rearCameraLabel", rearCameras.getOrNull(selectedRearIndex)?.label(selectedRearIndex) ?: "후면")
            put("jpegMjpegEnabled", jpegMjpegEnabled)
            put("phonePreviewEnabled", phonePreviewEnabled)
            put("touchFocusLocked", touchFocusLocked)
            put("mirrorOutput", mirrorOutput)
            put("flashEnabled", flashEnabled)
            put("phoneNowElapsedMs", SystemClock.elapsedRealtime())
            put("phoneNowUnixMs", System.currentTimeMillis())
            put("lastH264FrameSequence", h264Stats?.sequence ?: 0L)
            put("lastH264FrameAgeMs", h264Stats?.ageMs ?: -1L)
            put("lastH264FrameEncodeDelayMs", h264Stats?.encodeDelayMs ?: -1L)
            put("lastH264FrameCapturedElapsedMs", h264Stats?.capturedAtElapsedMs ?: 0L)
            put("lastH264FrameEncodedElapsedMs", h264Stats?.encodedAtElapsedMs ?: 0L)
            put("lastH264FrameEncodedUnixMs", h264Stats?.encodedAtUnixMs ?: 0L)
            put("lastH264FrameBytes", h264Stats?.sizeBytes ?: 0)
            put("resolutions", resolutions)
            put("rearCameras", rearCameraArray)
        }.toString()
    }

    private fun handleCameraBindFailure() {
        if (useFrontCamera) {
            useFrontCamera = false
            saveUseFrontCamera()
            mirrorOutput = loadMirrorOutput()
            cameraButton.text = cameraButtonLabel()
            updateControlButtons()
            updateStatusText("전면 카메라를 사용할 수 없어 후면으로 되돌렸습니다.")
            startCamera()
            return
        }

        selectedResolutionIndex = 0
        saveResolutionIndex()
        resolutionButton.text = resolutionButtonLabel()
        updateStatusText("선택한 해상도를 사용할 수 없어 기본 해상도로 되돌렸습니다.")
        startCamera()
    }

    private fun focusAt(x: Float, y: Float) {
        val width = previewView.width.takeIf { it > 0 } ?: return
        val height = previewView.height.takeIf { it > 0 } ?: return
        camera2Pipeline?.focusAt(x / width, y / height)
        touchFocusLocked = true
        updateStatusText("")
        showFocusRing(x, y)
    }

    private fun resetAutoFocus() {
        camera2Pipeline?.resetAutoFocus()
        touchFocusLocked = false
        focusRing.animate().cancel()
        focusRing.alpha = 0f
        updateStatusText("")
    }

    private fun showFocusRing(x: Float, y: Float) {
        focusRing.animate().cancel()
        focusRing.x = x - focusRing.width / 2f
        focusRing.y = y - focusRing.height / 2f
        focusRing.scaleX = 1.35f
        focusRing.scaleY = 1.35f
        focusRing.alpha = 1f
        focusRing.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(0.65f)
            .setStartDelay(450)
            .setDuration(650)
            .start()
    }

    private fun resetEncoderOnAnalyzerThread() {
        val encoderToStop = h264Encoder
        h264Encoder = null
        h264Error = null
        encoderWidth = 0
        encoderHeight = 0
        h264ChunkStore.resetForNewClient()
        safeCameraExecute {
            encoderToStop?.stop()
        }
    }

    private fun stopEncoderOnAnalyzerThread() {
        val encoderToStop = h264Encoder
        h264Encoder = null
        safeCameraExecute {
            encoderToStop?.stop()
        }
    }

    private fun stopCamera2Pipeline() {
        camera2Pipeline?.stop()
        camera2Pipeline = null
    }

    private fun loadResolutionIndex(): Int {
        return getSharedPreferences("mycam", MODE_PRIVATE)
            .getInt("resolution_index", 0)
            .coerceIn(resolutionOptions.indices)
    }

    private fun saveResolutionIndex() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putInt("resolution_index", selectedResolutionIndex)
            .apply()
    }

    private fun loadUsePortraitMode(): Boolean {
        return getSharedPreferences("mycam", MODE_PRIVATE)
            .getBoolean("use_portrait_mode", false)
    }

    private fun saveUsePortraitMode() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putBoolean("use_portrait_mode", usePortraitMode)
            .apply()
    }

    private fun loadUseFrontCamera(): Boolean {
        return getSharedPreferences("mycam", MODE_PRIVATE)
            .getBoolean("use_front_camera", false)
    }

    private fun saveUseFrontCamera() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putBoolean("use_front_camera", useFrontCamera)
            .apply()
    }

    private fun loadSelectedRearCameraId(): String {
        return getSharedPreferences("mycam", MODE_PRIVATE)
            .getString("selected_rear_camera_id", "")
            .orEmpty()
    }

    private fun saveSelectedRearCameraId() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putString("selected_rear_camera_id", selectedRearCameraId)
            .apply()
    }

    private fun loadJpegMjpegEnabled(): Boolean {
        return getSharedPreferences("mycam", MODE_PRIVATE)
            .getBoolean("jpeg_mjpeg_enabled", false)
    }

    private fun saveJpegMjpegEnabled() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putBoolean("jpeg_mjpeg_enabled", jpegMjpegEnabled)
            .apply()
    }

    private fun loadPhonePreviewEnabled(): Boolean {
        return getSharedPreferences("mycam", MODE_PRIVATE)
            .getBoolean("phone_preview_enabled", true)
    }

    private fun savePhonePreviewEnabled() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putBoolean("phone_preview_enabled", phonePreviewEnabled)
            .apply()
    }

    private fun loadMirrorOutput(): Boolean {
        val preferences = getSharedPreferences("mycam", MODE_PRIVATE)
        val key = mirrorPreferenceKey()
        return preferences.getBoolean(key, false)
    }

    private fun saveMirrorOutput() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putBoolean(mirrorPreferenceKey(), mirrorOutput)
            .apply()
    }

    private fun mirrorPreferenceKey(): String {
        return if (useFrontCamera) "mirror_output_front_v2" else "mirror_output_back_v2"
    }

    private fun loadFlashEnabled(): Boolean {
        return getSharedPreferences("mycam", MODE_PRIVATE)
            .getBoolean("flash_enabled", false)
    }

    private fun saveFlashEnabled() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putBoolean("flash_enabled", flashEnabled)
            .apply()
    }

    private fun loadZoomRatio(): Float {
        return getSharedPreferences("mycam", MODE_PRIVATE)
            .getFloat("zoom_ratio", 1f)
    }

    private fun saveZoomRatio() {
        getSharedPreferences("mycam", MODE_PRIVATE)
            .edit()
            .putFloat("zoom_ratio", selectedZoomRatio)
            .apply()
    }

    private data class RearCameraOption(
        val id: String,
        val openCameraId: String,
        val physicalCameraId: String?,
        val focalLength: Float,
        val maxZoom: Float,
        val flashAvailable: Boolean,
    ) {
        fun label(index: Int): String {
            val focal = if (focalLength > 0f) String.format("%.1fmm", focalLength) else "렌즈"
            val source = if (physicalCameraId == null) "기본" else "물리"
            return "후면 ${index + 1} · $focal · ${String.format("%.1f", maxZoom)}x · $source"
        }
    }

    private data class StreamResolution(
        val label: String,
        val width: Int,
        val height: Int,
        val bitRate: Int,
    ) {
        fun forOrientation(portrait: Boolean): StreamResolution {
            if (!portrait || height > width) return this
            return copy(
                label = "$height x $width",
                width = height,
                height = width,
            )
        }
    }
}
