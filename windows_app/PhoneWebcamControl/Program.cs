using System.Diagnostics;
using System.ComponentModel;
using System.Drawing.Drawing2D;
using System.Globalization;
using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using OpenCvSharp.Extensions;
using CvCapture = OpenCvSharp.VideoCapture;
using CvMat = OpenCvSharp.Mat;
using CvProps = OpenCvSharp.VideoCaptureProperties;
using CvApis = OpenCvSharp.VideoCaptureAPIs;
using Cv2 = OpenCvSharp.Cv2;

namespace MyCam;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        ApplicationConfiguration.Initialize();
        Application.Run(new MyCamForm());
    }
}

internal sealed class MyCamForm : Form
{
    private const string DriverVersion = "mycam-2026-05-31-frame-server-interfaces-1";
    private static readonly string InstallDir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData),
        "PhoneWebcam");
    private static readonly string ControlLogPath = Path.Combine(InstallDir, "control.log");

    private readonly Label titleLabel = new();
    private readonly Label statusLabel = new();
    private readonly Panel headerPanel = new();
    private readonly Panel previewPanel = new();
    private readonly Panel footerPanel = new();
    private readonly PictureBox previewBox = new();
    private readonly Label previewOverlay = new();
    private readonly Button chromeToggleButton = new();
    private readonly Button usbButton = new();
    private readonly Button phoneButton = new();
    private readonly Button cameraButton = new();
    private readonly Button installButton = new();
    private readonly Button testButton = new();
    private readonly Label zoomControlLabel = new();
    private readonly TrackBar zoomSlider = new();
    private readonly Button autoFocusButton = new();
    private readonly Button mirrorControlButton = new();
    private readonly Button flashControlButton = new();
    private readonly Button switchPhoneCameraButton = new();
    private readonly Button orientationControlButton = new();
    private readonly Button phonePreviewControlButton = new();
    private readonly ComboBox rearCameraBox = new();
    private readonly ComboBox resolutionBox = new();
    private readonly ComboBox decodeModeBox = new();
    private readonly CheckBox autoUsbCheck = new();
    private readonly Label bottomLabel = new();
    private readonly System.Windows.Forms.Timer monitorTimer = new();
    private readonly System.Windows.Forms.Timer previewTimer = new();
    private readonly System.Windows.Forms.Timer zoomCommitTimer = new();
    private readonly NotifyIcon trayIcon = new();
    private readonly HttpClient http = new() { Timeout = TimeSpan.FromMilliseconds(800) };
    private readonly CvMat virtualPreviewFrame = new();
    private readonly object directPreviewLock = new();
    private readonly string[] decodeModeValues = { "cpu", "gpu", "gpu-direct" };
    private readonly string[] decodeModeLabels = { "CPU 안정 모드", "GPU 안정 모드", "GPU Direct 실험" };
    private static readonly TimeSpan PhoneFrameStaleThreshold = TimeSpan.FromMilliseconds(2500);
    private static readonly TimeSpan PhoneStreamRestartInterval = TimeSpan.FromSeconds(8);

    private string? adbPath;
    private CvCapture? virtualPreviewCapture;
    private CancellationTokenSource? directPreviewCancel;
    private Task? directPreviewTask;
    private Bitmap? directPreviewBitmap;
    private DateTime directPreviewAt = DateTime.MinValue;
    private bool streamOk;
    private bool installing;
    private bool allowExit;
    private bool updatingResolutionBox;
    private bool updatingRearCameraBox;
    private bool controlsHidden;
    private Rectangle restoreBounds;
    private FormWindowState restoreWindowState;
    private FormBorderStyle restoreBorderStyle;
    private int phoneStreamWidth = 640;
    private int phoneStreamHeight = 360;
    private int virtualPreviewFailures;
    private int virtualPreviewBlackFrames;
    private bool updatingZoomSlider;
    private double phoneMinZoomRatio = 1.0;
    private double phoneMaxZoomRatio = 1.0;
    private double phoneZoomRatio = 1.0;
    private long lastLatencyEstimateMs = -1;
    private long lastStatusRoundTripMs = -1;
    private long lastPhoneFrameAgeMs = -1;
    private long lastPhoneEncodeDelayMs = -1;
    private DateTime virtualPreviewDisabledUntil = DateTime.MinValue;
    private DateTime lastHttpPreviewAttempt = DateTime.MinValue;
    private DateTime lastPhoneStreamRestartAttempt = DateTime.MinValue;

    public MyCamForm()
    {
        LogControl("MyCam control app starting.");
        Text = "MyCam";
        StartPosition = FormStartPosition.CenterScreen;
        MinimumSize = new Size(880, 560);
        Size = new Size(1040, 690);
        BackColor = Color.FromArgb(245, 247, 250);
        Icon = CreateAppIcon();

        BuildUi();
        BuildTray();
        Environment.SetEnvironmentVariable(
            "OPENCV_FFMPEG_CAPTURE_OPTIONS",
            "fflags;nobuffer|flags;low_delay|probesize;32|analyzeduration;0");

        adbPath = FindAdb();
        SetDecodeModeSelection(LoadDecodeMode());
        UpdateBottomText();

        Shown += async (_, _) =>
        {
            await EnsureVirtualCameraInstalledAsync(false);
            if (autoUsbCheck.Checked)
            {
                await ConnectUsbAsync(false);
            }
        };

        FormClosing += (_, e) =>
        {
            if (allowExit) return;
            if (e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                HideToTray();
            }
        };
        FormClosed += (_, _) =>
        {
            DisposePreviewCapture();
        };

        monitorTimer.Interval = 2500;
        monitorTimer.Tick += async (_, _) => await MonitorAsync();
        monitorTimer.Start();

        zoomCommitTimer.Interval = 140;
        zoomCommitTimer.Tick += async (_, _) =>
        {
            zoomCommitTimer.Stop();
            await CommitZoomSliderAsync();
        };

        previewTimer.Interval = 33;
        previewTimer.Tick += async (_, _) => await RefreshPreviewAsync();
        previewTimer.Start();
        StartDirectPreviewWorker();
    }

    private void BuildUi()
    {
        headerPanel.Dock = DockStyle.Top;
        headerPanel.Height = 108;
        headerPanel.BackColor = Color.White;
        headerPanel.Padding = new Padding(28, 16, 28, 12);

        titleLabel.Text = "MyCam";
        titleLabel.Font = new Font("Segoe UI", 22, FontStyle.Bold);
        titleLabel.AutoSize = true;
        titleLabel.Location = new Point(28, 22);

        statusLabel.Text = "준비 중";
        statusLabel.Font = new Font("Segoe UI", 10);
        statusLabel.ForeColor = Color.FromArgb(20, 112, 92);
        statusLabel.AutoSize = true;
        statusLabel.Location = new Point(31, 63);

        autoUsbCheck.Text = "자동 USB 연결";
        autoUsbCheck.Checked = true;
        autoUsbCheck.AutoSize = true;
        autoUsbCheck.Location = new Point(590, 26);

        usbButton.Text = "USB 연결";
        usbButton.Size = new Size(92, 32);
        usbButton.Location = new Point(710, 20);
        usbButton.Click += async (_, _) => await ConnectUsbAsync(true);

        phoneButton.Text = "폰 앱 실행";
        phoneButton.Size = new Size(98, 32);
        phoneButton.Location = new Point(810, 20);
        phoneButton.Click += async (_, _) => await LaunchPhoneAppAsync();

        cameraButton.Text = "Windows 카메라";
        cameraButton.Size = new Size(120, 32);
        cameraButton.Location = new Point(710, 58);
        cameraButton.Click += (_, _) => OpenWindowsCamera();

        testButton.Text = "카메라 테스트";
        testButton.Size = new Size(108, 32);
        testButton.Location = new Point(838, 58);
        testButton.Click += async (_, _) => await TestVirtualCameraAsync();

        headerPanel.Controls.AddRange(new Control[]
        {
            titleLabel, statusLabel, autoUsbCheck, usbButton, phoneButton, cameraButton, testButton
        });

        previewBox.Dock = DockStyle.Fill;
        previewBox.BackColor = Color.FromArgb(18, 21, 27);
        previewBox.SizeMode = PictureBoxSizeMode.Zoom;
        previewBox.MouseClick += async (_, e) => await FocusFromPreviewClickAsync(e);

        previewOverlay.Text = "H.264 Only 모드에서는 이 창의 직접 미리보기가 제한될 수 있습니다.\nWindows/OBS/Zoom에서 MyCam 카메라를 선택해서 확인하세요.";
        previewOverlay.ForeColor = Color.White;
        previewOverlay.BackColor = Color.FromArgb(18, 21, 27);
        previewOverlay.TextAlign = ContentAlignment.MiddleCenter;
        previewOverlay.Dock = DockStyle.Fill;
        previewOverlay.Font = new Font("Segoe UI", 12);

        chromeToggleButton.Text = "UI 숨김";
        chromeToggleButton.Size = new Size(78, 28);
        chromeToggleButton.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        chromeToggleButton.FlatStyle = FlatStyle.System;
        chromeToggleButton.Click += (_, _) => ToggleControls();

        previewPanel.Dock = DockStyle.Fill;
        previewPanel.BackColor = Color.FromArgb(18, 21, 27);
        previewPanel.Padding = new Padding(16, 12, 16, 12);
        previewPanel.Resize += (_, _) => ApplyPreviewLayout();
        previewPanel.Controls.Add(previewBox);
        previewPanel.Controls.Add(previewOverlay);
        previewPanel.Controls.Add(chromeToggleButton);
        previewOverlay.BringToFront();
        chromeToggleButton.BringToFront();
        ApplyPreviewLayout();

        footerPanel.Dock = DockStyle.Bottom;
        footerPanel.Height = 142;
        footerPanel.BackColor = Color.White;
        footerPanel.Padding = new Padding(24, 10, 24, 10);

        installButton.Text = "드라이버 설치/복구";
        installButton.Size = new Size(138, 32);
        installButton.Location = new Point(24, 18);
        installButton.Click += async (_, _) => await EnsureVirtualCameraInstalledAsync(true);

        decodeModeBox.DropDownStyle = ComboBoxStyle.DropDownList;
        decodeModeBox.Items.AddRange(decodeModeLabels.Cast<object>().ToArray());
        decodeModeBox.Size = new Size(150, 32);
        decodeModeBox.Location = new Point(172, 19);
        decodeModeBox.SelectedIndexChanged += (_, _) => SaveDecodeMode();

        zoomControlLabel.Text = "줌 1.00x";
        zoomControlLabel.AutoSize = false;
        zoomControlLabel.TextAlign = ContentAlignment.MiddleLeft;
        zoomControlLabel.Location = new Point(334, 18);
        zoomControlLabel.Size = new Size(86, 32);

        zoomSlider.Minimum = 0;
        zoomSlider.Maximum = 1000;
        zoomSlider.TickFrequency = 100;
        zoomSlider.SmallChange = 10;
        zoomSlider.LargeChange = 50;
        zoomSlider.Location = new Point(420, 15);
        zoomSlider.Size = new Size(222, 40);
        zoomSlider.ValueChanged += (_, _) => QueueZoomSliderCommit();
        zoomSlider.MouseUp += async (_, _) => await CommitZoomSliderAsync();
        zoomSlider.KeyUp += async (_, _) => await CommitZoomSliderAsync();

        autoFocusButton.Text = "자동 초점";
        autoFocusButton.Size = new Size(92, 32);
        autoFocusButton.Location = new Point(650, 18);
        autoFocusButton.Click += async (_, _) => await SendControlAsync("/control/autofocus");

        resolutionBox.DropDownStyle = ComboBoxStyle.DropDownList;
        resolutionBox.Size = new Size(150, 32);
        resolutionBox.Location = new Point(752, 19);
        resolutionBox.SelectedIndexChanged += async (_, _) => await ChangePhoneResolutionAsync();

        mirrorControlButton.Text = "좌우반전";
        mirrorControlButton.Size = new Size(96, 32);
        mirrorControlButton.Location = new Point(24, 58);
        mirrorControlButton.Click += async (_, _) => await SendControlAsync("/control/mirror");

        flashControlButton.Text = "플래시";
        flashControlButton.Size = new Size(86, 32);
        flashControlButton.Location = new Point(128, 58);
        flashControlButton.Click += async (_, _) => await SendControlAsync("/control/flash");

        switchPhoneCameraButton.Text = "전/후면";
        switchPhoneCameraButton.Size = new Size(96, 32);
        switchPhoneCameraButton.Location = new Point(222, 58);
        switchPhoneCameraButton.Click += async (_, _) => await SendControlAndResetPreviewAsync("/control/camera");

        orientationControlButton.Text = "가로/세로";
        orientationControlButton.Size = new Size(100, 32);
        orientationControlButton.Location = new Point(326, 58);
        orientationControlButton.Click += async (_, _) => await SendControlAndResetPreviewAsync("/control/orientation");

        phonePreviewControlButton.Text = "폰 미리보기";
        phonePreviewControlButton.Size = new Size(118, 32);
        phonePreviewControlButton.Location = new Point(434, 58);
        phonePreviewControlButton.Click += async (_, _) => await SendControlAndResetPreviewAsync("/control/phone-preview");

        rearCameraBox.DropDownStyle = ComboBoxStyle.DropDownList;
        rearCameraBox.Size = new Size(210, 32);
        rearCameraBox.Location = new Point(560, 59);
        rearCameraBox.SelectedIndexChanged += async (_, _) => await ChangeRearCameraAsync();

        bottomLabel.AutoSize = false;
        bottomLabel.TextAlign = ContentAlignment.MiddleLeft;
        bottomLabel.Location = new Point(24, 94);
        bottomLabel.Size = new Size(950, 40);
        bottomLabel.Font = new Font("Segoe UI", 9);
        bottomLabel.ForeColor = Color.FromArgb(63, 70, 82);

        footerPanel.Controls.AddRange(new Control[]
        {
            installButton, decodeModeBox, zoomControlLabel, zoomSlider, autoFocusButton, resolutionBox,
            mirrorControlButton, flashControlButton, switchPhoneCameraButton, orientationControlButton, phonePreviewControlButton, rearCameraBox,
            bottomLabel
        });

        Controls.Add(previewPanel);
        Controls.Add(footerPanel);
        Controls.Add(headerPanel);
    }

    private void PositionChromeToggleButton()
    {
        chromeToggleButton.Location = new Point(
            Math.Max(8, previewPanel.ClientSize.Width - chromeToggleButton.Width - 18),
            14);
    }

    private void ToggleControls()
    {
        controlsHidden = !controlsHidden;
        if (controlsHidden)
        {
            restoreBounds = Bounds;
            restoreWindowState = WindowState;
            restoreBorderStyle = FormBorderStyle;
            FormBorderStyle = FormBorderStyle.None;
            WindowState = FormWindowState.Maximized;
        }
        else
        {
            WindowState = restoreWindowState;
            FormBorderStyle = restoreBorderStyle;
            if (restoreWindowState == FormWindowState.Normal && !restoreBounds.IsEmpty)
            {
                Bounds = restoreBounds;
            }
        }

        headerPanel.Visible = !controlsHidden;
        footerPanel.Visible = !controlsHidden;
        previewPanel.Padding = controlsHidden ? Padding.Empty : new Padding(16, 12, 16, 12);
        chromeToggleButton.Text = controlsHidden ? "UI 표시" : "UI 숨김";
        chromeToggleButton.BringToFront();
        ApplyPreviewLayout();
    }

    private void ApplyPreviewLayout()
    {
        if (!controlsHidden)
        {
            previewBox.Dock = DockStyle.Fill;
            previewBox.SizeMode = PictureBoxSizeMode.Zoom;
            previewBox.Location = Point.Empty;
            PositionChromeToggleButton();
            return;
        }

        previewBox.Dock = DockStyle.None;
        previewBox.SizeMode = PictureBoxSizeMode.Normal;

        var targetWidth = Math.Max(1, phoneStreamWidth);
        var targetHeight = Math.Max(1, phoneStreamHeight);
        previewBox.Size = new Size(targetWidth, targetHeight);
        previewBox.Location = new Point(
            (previewPanel.ClientSize.Width - targetWidth) / 2,
            (previewPanel.ClientSize.Height - targetHeight) / 2);

        PositionChromeToggleButton();
        chromeToggleButton.BringToFront();
    }

    private void BuildTray()
    {
        var menu = new ContextMenuStrip();
        menu.Items.Add("열기", null, (_, _) => RestoreFromTray());
        menu.Items.Add("USB 연결", null, async (_, _) => await ConnectUsbAsync(true));
        menu.Items.Add("Windows 카메라 열기", null, (_, _) => OpenWindowsCamera());
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("종료", null, (_, _) =>
        {
            allowExit = true;
            trayIcon.Visible = false;
            Application.Exit();
        });

        trayIcon.Text = "MyCam";
        trayIcon.Icon = Icon;
        trayIcon.ContextMenuStrip = menu;
        trayIcon.DoubleClick += (_, _) => RestoreFromTray();
        trayIcon.Visible = true;
    }

    private async Task MonitorAsync()
    {
        adbPath ??= FindAdb();
        streamOk = await IsStreamHealthyAsync();
        SetStatus(streamOk ? "준비됨. Windows 앱에서 MyCam을 선택하세요." : "폰 앱 실행 또는 USB 연결을 기다리는 중입니다.", streamOk);
        if (streamOk)
        {
            await RefreshPhoneStatusAsync();
        }
        else
        {
            UpdateBottomText();
        }

        if (!streamOk && autoUsbCheck.Checked)
        {
            await ConnectUsbAsync(false);
        }
    }

    private async Task RefreshPreviewAsync()
    {
        if (installing) return;

        if (TryRefreshDirectH264Preview())
        {
            return;
        }

        if (TryRefreshVirtualCameraPreview())
        {
            return;
        }

        if (DateTime.UtcNow - lastHttpPreviewAttempt < TimeSpan.FromMilliseconds(90))
        {
            return;
        }

        lastHttpPreviewAttempt = DateTime.UtcNow;

        try
        {
            var bytes = await GetPreviewJpegAsync();
            using var ms = new MemoryStream(bytes);
            var image = Image.FromStream(ms);
            var old = previewBox.Image;
            previewBox.Image = new Bitmap(image);
            old?.Dispose();
            previewOverlay.Visible = false;
        }
        catch
        {
            previewOverlay.Visible = true;
        }
    }

    private bool TryRefreshVirtualCameraPreview()
    {
        try
        {
            virtualPreviewCapture ??= OpenVirtualPreviewCapture();
            if (virtualPreviewCapture == null)
            {
                return false;
            }

            if (!virtualPreviewCapture.Read(virtualPreviewFrame) || virtualPreviewFrame.Empty())
            {
                virtualPreviewFailures++;
                if (virtualPreviewFailures >= 15)
                {
                    ResetVirtualPreviewCapture();
                }
                return false;
            }

            if (IsProbablyBlackFrame(virtualPreviewFrame))
            {
                virtualPreviewBlackFrames++;
                if (virtualPreviewBlackFrames >= 5)
                {
                    virtualPreviewDisabledUntil = DateTime.UtcNow.AddSeconds(5);
                    ResetVirtualPreviewCapture();
                }
                return false;
            }

            virtualPreviewFailures = 0;
            virtualPreviewBlackFrames = 0;
            using var bitmap = BitmapConverter.ToBitmap(virtualPreviewFrame);
            if (!IsExpectedPreviewAspect(bitmap.Width, bitmap.Height))
            {
                virtualPreviewDisabledUntil = DateTime.UtcNow.AddSeconds(5);
                ResetVirtualPreviewCapture();
                LogControl($"Virtual preview aspect mismatch: {bitmap.Width}x{bitmap.Height}, expected={phoneStreamWidth}x{phoneStreamHeight}. Falling back to phone preview.");
                return false;
            }
            var old = previewBox.Image;
            previewBox.Image = new Bitmap(bitmap);
            old?.Dispose();
            previewOverlay.Visible = false;
            return true;
        }
        catch
        {
            ResetVirtualPreviewCapture();
            return false;
        }
    }

    private bool TryRefreshDirectH264Preview()
    {
        Bitmap? bitmap = null;
        lock (directPreviewLock)
        {
            if (directPreviewBitmap == null ||
                DateTime.UtcNow - directPreviewAt > TimeSpan.FromMilliseconds(450))
            {
                return false;
            }
            bitmap = new Bitmap(directPreviewBitmap);
        }

        if (!IsExpectedPreviewAspect(bitmap.Width, bitmap.Height))
        {
            bitmap.Dispose();
            return false;
        }

        var old = previewBox.Image;
        previewBox.Image = bitmap;
        old?.Dispose();
        previewOverlay.Visible = false;
        return true;
    }

    private void StartDirectPreviewWorker()
    {
        if (directPreviewTask != null) return;
        directPreviewCancel = new CancellationTokenSource();
        var token = directPreviewCancel.Token;
        directPreviewTask = Task.Run(() => DirectPreviewLoop(token), token);
    }

    private void StopDirectPreviewWorker()
    {
        directPreviewCancel?.Cancel();
        try
        {
            directPreviewTask?.Wait(500);
        }
        catch
        {
        }

        directPreviewCancel?.Dispose();
        directPreviewCancel = null;
        directPreviewTask = null;

        lock (directPreviewLock)
        {
            directPreviewBitmap?.Dispose();
            directPreviewBitmap = null;
            directPreviewAt = DateTime.MinValue;
        }
    }

    private void DirectPreviewLoop(CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            try
            {
                using var capture = new CvCapture("http://127.0.0.1:8080/h264", CvApis.FFMPEG);
                if (!capture.IsOpened())
                {
                    SleepForPreviewRetry(token);
                    continue;
                }

                capture.Set(CvProps.BufferSize, 1);
                capture.Set(CvProps.Fps, 30);
                capture.Set(CvProps.FrameWidth, phoneStreamWidth);
                capture.Set(CvProps.FrameHeight, phoneStreamHeight);

                using var frame = new CvMat();
                var failures = 0;
                while (!token.IsCancellationRequested)
                {
                    if (!capture.Read(frame) || frame.Empty())
                    {
                        if (++failures >= 15) break;
                        Thread.Sleep(5);
                        continue;
                    }

                    failures = 0;
                    using var converted = BitmapConverter.ToBitmap(frame);
                    var latest = new Bitmap(converted);
                    lock (directPreviewLock)
                    {
                        var old = directPreviewBitmap;
                        directPreviewBitmap = latest;
                        directPreviewAt = DateTime.UtcNow;
                        old?.Dispose();
                    }
                }
            }
            catch
            {
                SleepForPreviewRetry(token);
            }
        }
    }

    private static void SleepForPreviewRetry(CancellationToken token)
    {
        try
        {
            Task.Delay(250, token).Wait(token);
        }
        catch
        {
            // Ignore cancellation and retry sleep interruptions.
        }
    }

    private CvCapture? OpenVirtualPreviewCapture()
    {
        if (DateTime.UtcNow < virtualPreviewDisabledUntil)
        {
            return null;
        }

        var capture = new CvCapture(0, CvApis.DSHOW);
        if (!capture.IsOpened())
        {
            capture.Dispose();
            return null;
        }

        capture.Set(CvProps.BufferSize, 1);
        capture.Set(CvProps.Fps, 30);
        capture.Set(CvProps.FrameWidth, phoneStreamWidth);
        capture.Set(CvProps.FrameHeight, phoneStreamHeight);
        return capture;
    }

    private void ResetVirtualPreviewCapture()
    {
        virtualPreviewCapture?.Dispose();
        virtualPreviewCapture = null;
        virtualPreviewFailures = 0;
        virtualPreviewBlackFrames = 0;
    }

    private static bool IsProbablyBlackFrame(CvMat frame)
    {
        var mean = Cv2.Mean(frame);
        var average = (mean.Val0 + mean.Val1 + mean.Val2) / 3.0;
        return average < 2.0;
    }

    private bool IsExpectedPreviewAspect(int width, int height)
    {
        if (width <= 0 || height <= 0 || phoneStreamWidth <= 0 || phoneStreamHeight <= 0)
        {
            return true;
        }

        var actual = width / (double)height;
        var expected = phoneStreamWidth / (double)phoneStreamHeight;
        return Math.Abs(actual - expected) <= 0.05;
    }

    private void DisposePreviewCapture()
    {
        previewTimer.Stop();
        StopDirectPreviewWorker();
        ResetVirtualPreviewCapture();
        virtualPreviewFrame.Dispose();
    }

    private void PausePreview()
    {
        previewTimer.Stop();
        StopDirectPreviewWorker();
        ResetVirtualPreviewCapture();
    }

    private void ResumePreview()
    {
        if (!previewTimer.Enabled)
        {
            previewTimer.Start();
        }
        StartDirectPreviewWorker();
    }

    private async Task PausePreviewForDriverInstallAsync()
    {
        PausePreview();

        var old = previewBox.Image;
        previewBox.Image = null;
        old?.Dispose();
        previewOverlay.Visible = true;
        SetStatus("드라이버 설치를 위해 MyCam 미리보기를 잠시 중지했습니다.", true);
        await Task.Delay(500);
    }

    private void ResumePreviewAfterDriverInstall()
    {
        ResumePreview();
    }

    private async Task<byte[]> GetPreviewJpegAsync()
    {
        try
        {
            return await http.GetByteArrayAsync("http://127.0.0.1:8080/snapshot.jpg");
        }
        catch
        {
            return await http.GetByteArrayAsync("http://127.0.0.1:8080/debug/phone-preview.jpg");
        }
    }

    private async Task<bool> IsStreamHealthyAsync()
    {
        try
        {
            using var response = await http.GetAsync("http://127.0.0.1:8080/health");
            return response.IsSuccessStatusCode;
        }
        catch
        {
            return false;
        }
    }

    private async Task SendControlAsync(string path, bool refreshStatus = true)
    {
        try
        {
            using var response = await http.GetAsync("http://127.0.0.1:8080" + path);
            SetStatus(response.IsSuccessStatusCode ? "폰 카메라 제어 명령을 보냈습니다." : "폰 카메라 제어 명령이 실패했습니다.", response.IsSuccessStatusCode);
            if (response.IsSuccessStatusCode && refreshStatus)
            {
                await RefreshPhoneStatusAsync();
            }
        }
        catch
        {
            SetStatus("폰 카메라 제어 연결을 확인하세요.", false);
        }
    }

    private async Task SendControlAndResetPreviewAsync(string path)
    {
        await SendControlAsync(path);
        ResetVirtualPreviewCapture();
        lock (directPreviewLock)
        {
            directPreviewBitmap?.Dispose();
            directPreviewBitmap = null;
            directPreviewAt = DateTime.MinValue;
        }
    }

    private void QueueZoomSliderCommit()
    {
        if (updatingZoomSlider) return;
        phoneZoomRatio = ZoomRatioFromSlider();
        UpdateZoomLabel(phoneZoomRatio);
        zoomCommitTimer.Stop();
        zoomCommitTimer.Start();
    }

    private async Task CommitZoomSliderAsync()
    {
        if (updatingZoomSlider) return;
        zoomCommitTimer.Stop();
        var ratio = ZoomRatioFromSlider();
        phoneZoomRatio = ratio;
        UpdateZoomLabel(ratio);
        await SendControlAsync(
            "/control/zoom?ratio=" + ratio.ToString("F3", CultureInfo.InvariantCulture),
            refreshStatus: false);
    }

    private async Task FocusFromPreviewClickAsync(MouseEventArgs e)
    {
        if (previewBox.Width <= 0 || previewBox.Height <= 0 || previewBox.Image == null) return;

        var imageRect = GetDisplayedImageRectangle();
        if (!imageRect.Contains(e.Location)) return;

        var x = Math.Clamp((e.X - imageRect.Left) / (double)imageRect.Width, 0.0, 1.0);
        var y = Math.Clamp((e.Y - imageRect.Top) / (double)imageRect.Height, 0.0, 1.0);
        var path =
            "/control/focus?x=" + x.ToString("F4", CultureInfo.InvariantCulture) +
            "&y=" + y.ToString("F4", CultureInfo.InvariantCulture);
        await SendControlAsync(path);
    }

    private async Task ChangePhoneResolutionAsync()
    {
        if (updatingResolutionBox || resolutionBox.SelectedItem is not ResolutionOptionItem item) return;
        await SendControlAsync("/control/resolution?index=" + item.Index.ToString(CultureInfo.InvariantCulture));
        ResetVirtualPreviewCapture();
    }

    private async Task ChangeRearCameraAsync()
    {
        if (updatingRearCameraBox || rearCameraBox.SelectedItem is not CameraOptionItem item) return;
        await SendControlAndResetPreviewAsync("/control/rear-camera?index=" + item.Index.ToString(CultureInfo.InvariantCulture));
    }

    private async Task RefreshPhoneStatusAsync()
    {
        try
        {
            var stopwatch = Stopwatch.StartNew();
            var json = await http.GetStringAsync("http://127.0.0.1:8080/status");
            stopwatch.Stop();
            var status = JsonSerializer.Deserialize<PhoneStatus>(json, JsonOptions);
            if (status == null) return;

            UpdateLatencyStats(status, stopwatch.ElapsedMilliseconds);
            await RecoverStalePhoneStreamAsync(status);

            if (phoneStreamWidth != status.Width || phoneStreamHeight != status.Height)
            {
                phoneStreamWidth = status.Width;
                phoneStreamHeight = status.Height;
                ResetVirtualPreviewCapture();
                ApplyPreviewLayout();
            }

            UpdateResolutionBox(status);
            UpdateRearCameraBox(status);
            UpdateZoomControls(status);
            UpdatePhoneControlButtons(status);
            var focus = status.TouchFocusLocked ? "터치 고정" : "자동";
            var camera = status.FrontCamera ? "전면" : (string.IsNullOrWhiteSpace(status.RearCameraLabel) ? "후면" : status.RearCameraLabel);
            var mode = status.JpegMjpegEnabled ? "H.264 + JPEG/MJPEG" : "H.264 Only";
            bottomLabel.Text =
                $"ADB: {adbPath ?? "찾는 중"}   스트림: {(streamOk ? "연결됨" : "대기")}   " +
                $"폰: {status.Width}x{status.Height} / {status.ZoomRatio:F2}x / {camera} / 초점 {focus} / {mode}   " +
                LatencyText();
        }
        catch
        {
            UpdateBottomText();
        }
    }

    private async Task RecoverStalePhoneStreamAsync(PhoneStatus status)
    {
        var frameAgeMs = status.LastH264FrameAgeMs ?? -1;
        if (frameAgeMs < (long)PhoneFrameStaleThreshold.TotalMilliseconds)
        {
            return;
        }

        var now = DateTime.UtcNow;
        if (now - lastPhoneStreamRestartAttempt < PhoneStreamRestartInterval)
        {
            return;
        }

        lastPhoneStreamRestartAttempt = now;
        LogControl($"H.264 frame stale. ageMs={frameAgeMs}. Restarting phone camera pipeline.");
        SetStatus("폰 영상이 멈춰 카메라를 재시작합니다.", false);
        await SendControlAsync("/control/restart", refreshStatus: false);
        ResetVirtualPreviewCapture();
    }

    private void UpdateLatencyStats(PhoneStatus status, long roundTripMs)
    {
        lastStatusRoundTripMs = roundTripMs;
        lastPhoneFrameAgeMs = status.LastH264FrameAgeMs ?? -1;
        lastPhoneEncodeDelayMs = status.LastH264FrameEncodeDelayMs ?? -1;

        if (lastPhoneFrameAgeMs >= 0)
        {
            lastLatencyEstimateMs = lastPhoneFrameAgeMs + Math.Max(0, roundTripMs / 2);
        }
        else
        {
            lastLatencyEstimateMs = -1;
        }
    }

    private string LatencyText()
    {
        if (lastLatencyEstimateMs < 0)
        {
            return "지연: 측정 중";
        }

        var text = $"지연≈{lastLatencyEstimateMs}ms";
        if (lastPhoneEncodeDelayMs >= 0)
        {
            text += $" / 인코딩 {lastPhoneEncodeDelayMs}ms";
        }
        if (lastStatusRoundTripMs >= 0)
        {
            text += $" / RTT {lastStatusRoundTripMs}ms";
        }
        return text;
    }

    private void UpdateResolutionBox(PhoneStatus status)
    {
        updatingResolutionBox = true;
        try
        {
            resolutionBox.BeginUpdate();
            resolutionBox.Items.Clear();
            foreach (var resolution in status.Resolutions)
            {
                resolutionBox.Items.Add(new ResolutionOptionItem(
                    resolution.Index,
                    $"{resolution.Label}"
                ));
            }
            resolutionBox.SelectedIndex = Math.Clamp(status.ResolutionIndex, 0, Math.Max(0, resolutionBox.Items.Count - 1));
        }
        finally
        {
            resolutionBox.EndUpdate();
            updatingResolutionBox = false;
        }
    }

    private void UpdateRearCameraBox(PhoneStatus status)
    {
        updatingRearCameraBox = true;
        try
        {
            rearCameraBox.BeginUpdate();
            rearCameraBox.Items.Clear();
            foreach (var camera in status.RearCameras)
            {
                rearCameraBox.Items.Add(new CameraOptionItem(camera.Index, camera.Label));
            }
            if (rearCameraBox.Items.Count > 0)
            {
                rearCameraBox.SelectedIndex = Math.Clamp(status.RearCameraIndex, 0, rearCameraBox.Items.Count - 1);
            }
            rearCameraBox.Enabled = !status.FrontCamera && rearCameraBox.Items.Count > 1;
        }
        finally
        {
            rearCameraBox.EndUpdate();
            updatingRearCameraBox = false;
        }
    }

    private void UpdateZoomControls(PhoneStatus status)
    {
        phoneMinZoomRatio = Math.Max(0.01, status.MinZoomRatio);
        phoneMaxZoomRatio = Math.Max(phoneMinZoomRatio, status.MaxZoomRatio);
        phoneZoomRatio = Math.Clamp(status.ZoomRatio, phoneMinZoomRatio, phoneMaxZoomRatio);

        updatingZoomSlider = true;
        try
        {
            zoomSlider.Enabled = phoneMaxZoomRatio > phoneMinZoomRatio + 0.01;
            zoomSlider.Value = SliderValueFromZoomRatio(phoneZoomRatio);
            UpdateZoomLabel(phoneZoomRatio);
        }
        finally
        {
            updatingZoomSlider = false;
        }
    }

    private void UpdateZoomLabel(double ratio)
    {
        zoomControlLabel.Text = $"줌 {ratio:F2}x";
    }

    private int SliderValueFromZoomRatio(double ratio)
    {
        if (phoneMaxZoomRatio <= phoneMinZoomRatio) return zoomSlider.Minimum;
        var normalized = (ratio - phoneMinZoomRatio) / (phoneMaxZoomRatio - phoneMinZoomRatio);
        var value = zoomSlider.Minimum + normalized * (zoomSlider.Maximum - zoomSlider.Minimum);
        return (int)Math.Clamp(Math.Round(value), zoomSlider.Minimum, zoomSlider.Maximum);
    }

    private double ZoomRatioFromSlider()
    {
        if (phoneMaxZoomRatio <= phoneMinZoomRatio) return phoneMinZoomRatio;
        var normalized = (zoomSlider.Value - zoomSlider.Minimum) /
            (double)(zoomSlider.Maximum - zoomSlider.Minimum);
        return phoneMinZoomRatio + normalized * (phoneMaxZoomRatio - phoneMinZoomRatio);
    }

    private void UpdatePhoneControlButtons(PhoneStatus status)
    {
        mirrorControlButton.Text = status.MirrorOutput ? "좌우반전 켬" : "좌우반전 끔";
        flashControlButton.Text = status.FlashEnabled ? "플래시 켬" : "플래시 끔";
        flashControlButton.Enabled = !status.FrontCamera;
        switchPhoneCameraButton.Text = status.FrontCamera ? "전면 카메라" : "후면 카메라";
        orientationControlButton.Text = status.Portrait ? "세로 모드" : "가로 모드";
        phonePreviewControlButton.Text = status.PhonePreviewEnabled ? "폰 미리보기 켬" : "폰 미리보기 끔";

        SetButtonActive(mirrorControlButton, status.MirrorOutput);
        SetButtonActive(flashControlButton, status.FlashEnabled && !status.FrontCamera);
        SetButtonActive(switchPhoneCameraButton, status.FrontCamera);
        SetButtonActive(orientationControlButton, status.Portrait);
        SetButtonActive(phonePreviewControlButton, status.PhonePreviewEnabled);
    }

    private static void SetButtonActive(Button button, bool active)
    {
        button.BackColor = active ? Color.FromArgb(218, 244, 238) : SystemColors.Control;
        button.ForeColor = active ? Color.FromArgb(20, 112, 92) : SystemColors.ControlText;
        button.UseVisualStyleBackColor = !active;
    }

    private Rectangle GetDisplayedImageRectangle()
    {
        if (previewBox.Image == null) return previewBox.ClientRectangle;

        var boxWidth = previewBox.ClientSize.Width;
        var boxHeight = previewBox.ClientSize.Height;
        var imageWidth = previewBox.Image.Width;
        var imageHeight = previewBox.Image.Height;
        if (boxWidth <= 0 || boxHeight <= 0 || imageWidth <= 0 || imageHeight <= 0)
        {
            return previewBox.ClientRectangle;
        }

        if (previewBox.SizeMode == PictureBoxSizeMode.Normal)
        {
            return new Rectangle(0, 0, Math.Min(boxWidth, imageWidth), Math.Min(boxHeight, imageHeight));
        }

        var scale = Math.Min(boxWidth / (double)imageWidth, boxHeight / (double)imageHeight);
        var width = (int)Math.Round(imageWidth * scale);
        var height = (int)Math.Round(imageHeight * scale);
        var left = (boxWidth - width) / 2;
        var top = (boxHeight - height) / 2;
        return new Rectangle(left, top, width, height);
    }

    private async Task ConnectUsbAsync(bool showMessage)
    {
        adbPath ??= FindAdb();
        if (adbPath == null)
        {
            if (showMessage) MessageBox.Show(this, "adb.exe를 찾지 못했습니다. Android Studio platform-tools를 설치하세요.", "MyCam");
            return;
        }

        var result = await RunProcessAsync(adbPath, "forward tcp:8080 tcp:8080", 6000);
        var ok = result.ExitCode == 0;
        SetStatus(ok ? "USB 연결이 완료되었습니다." : "USB 연결에 실패했습니다.", ok);
        if (showMessage)
        {
            MessageBox.Show(this, ok ? "USB 연결이 완료되었습니다." : $"USB 연결에 실패했습니다.\n\n{Shorten(result.Output + result.Error)}", "MyCam");
        }
    }

    private async Task LaunchPhoneAppAsync()
    {
        adbPath ??= FindAdb();
        if (adbPath == null)
        {
            MessageBox.Show(this, "adb.exe를 찾지 못했습니다.", "MyCam");
            return;
        }

        await RunProcessAsync(adbPath, "shell monkey -p com.cnp.mycam 1", 6000);
        await ConnectUsbAsync(false);
    }

    private async Task EnsureVirtualCameraInstalledAsync(bool ask)
    {
        if (installing) return;
        Directory.CreateDirectory(InstallDir);
        var versionPath = Path.Combine(InstallDir, "driver.version");
        var installed = File.Exists(versionPath) &&
            File.ReadAllText(versionPath).Trim().Equals(DriverVersion, StringComparison.Ordinal);

        if (installed && !ask) return;
        if (ask || !installed)
        {
            var message = installed
                ? "MyCam 가상 카메라 드라이버를 다시 설치하시겠습니까?"
                : "MyCam 가상 카메라가 아직 설치되어 있지 않습니다.\n\n관리자 권한으로 설치하시겠습니까?";
            if (MessageBox.Show(this, message, "MyCam", MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes)
            {
                return;
            }
        }

        installing = true;
        try
        {
            await PausePreviewForDriverInstallAsync();

            var root = FindComponentRoot();
            var script = Path.Combine(root, "windows_virtual_camera", "x64", "Debug", "PhoneWebcamRegistrar.exe");
            if (!File.Exists(script))
            {
                MessageBox.Show(this, $"설치 스크립트를 찾지 못했습니다.\n\n{script}", "MyCam");
                return;
            }

            var startInfo = new ProcessStartInfo(script, "install-system")
            {
                Verb = "runas",
                UseShellExecute = true,
                WorkingDirectory = Path.GetDirectoryName(script) ?? root,
            };
            using var process = Process.Start(startInfo);
            if (process == null)
            {
                MessageBox.Show(this, "드라이버 설치 프로그램을 실행하지 못했습니다.", "MyCam");
                return;
            }
            await process.WaitForExitAsync();
            if (process.ExitCode != 0)
            {
                MessageBox.Show(
                    this,
                    "드라이버 설치/복구가 완료되지 않았습니다.\n\nWindows 카메라 앱, OBS, Zoom, MyCam 미리보기를 모두 닫고 다시 시도하세요.",
                    "MyCam",
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Warning);
                return;
            }

            File.WriteAllText(versionPath, DriverVersion, Encoding.UTF8);
            MessageBox.Show(this, "MyCam 가상 카메라 설치/복구가 완료되었습니다.", "MyCam");
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            MessageBox.Show(this, "관리자 권한 요청이 취소되어 드라이버 설치를 중단했습니다.", "MyCam");
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, "드라이버 설치 중 오류가 발생했습니다.\n\n" + ex.Message, "MyCam");
        }
        finally
        {
            installing = false;
            ResumePreviewAfterDriverInstall();
        }
    }

    private async Task TestVirtualCameraAsync()
    {
        await Task.Yield();
        using var capture = OpenVirtualPreviewCapture();
        if (capture == null)
        {
            MessageBox.Show(this, "MyCam 가상 카메라를 열 수 없습니다.", "MyCam");
            return;
        }

        MessageBox.Show(this, "MyCam 가상 카메라를 정상적으로 열었습니다.", "MyCam");
    }

    private void SaveDecodeMode()
    {
        Directory.CreateDirectory(InstallDir);
        var selectedIndex = decodeModeBox.SelectedIndex;
        if (selectedIndex < 0 || selectedIndex >= decodeModeValues.Length)
        {
            selectedIndex = 0;
        }

        var mode = decodeModeValues[selectedIndex];
        File.WriteAllText(Path.Combine(InstallDir, "decode_mode.txt"), mode, Encoding.UTF8);
        UpdateBottomText();
        SetStatus($"{DecodeModeLabel(mode)}가 선택되었습니다. 미리보기를 다시 열어 적용하세요.", true);
    }

    private static string LoadDecodeMode()
    {
        try
        {
            var path = Path.Combine(InstallDir, "decode_mode.txt");
            if (!File.Exists(path))
            {
                return "cpu";
            }

            var mode = File.ReadAllText(path).Trim().ToLowerInvariant();
            return mode switch
            {
                "gpu" => "gpu",
                "gpu-direct" => "gpu-direct",
                _ => "cpu",
            };
        }
        catch
        {
            return "cpu";
        }
    }

    private void SetDecodeModeSelection(string mode)
    {
        var index = Array.IndexOf(decodeModeValues, mode);
        decodeModeBox.SelectedIndex = index >= 0 ? index : 0;
    }

    private string DecodeModeLabel(string mode)
    {
        var index = Array.IndexOf(decodeModeValues, mode);
        return decodeModeLabels[index >= 0 ? index : 0];
    }

    private void OpenWindowsCamera()
    {
        try
        {
            Process.Start(new ProcessStartInfo("microsoft.windows.camera:") { UseShellExecute = true });
        }
        catch
        {
            MessageBox.Show(this, "Windows 카메라 앱을 열 수 없습니다.", "MyCam");
        }
    }

    private void SetStatus(string text, bool ok)
    {
        statusLabel.Text = text;
        statusLabel.ForeColor = ok ? Color.FromArgb(20, 112, 92) : Color.FromArgb(172, 92, 20);
    }

    private void UpdateBottomText()
    {
        var mode = DecodeModeLabel(LoadDecodeMode());
        bottomLabel.Text = $"ADB: {adbPath ?? "찾지 못함"}    스트림: {(streamOk ? "연결됨" : "대기 중")}    디코딩: {mode}    {LatencyText()}";
    }

    private void HideToTray()
    {
        PausePreview();
        Hide();
        trayIcon.ShowBalloonTip(1200, "MyCam", "트레이에서 계속 실행 중입니다.", ToolTipIcon.Info);
    }

    private void RestoreFromTray()
    {
        Show();
        WindowState = FormWindowState.Normal;
        ResumePreview();
        Activate();
    }

    private static string? FindAdb()
    {
        var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        var candidates = new[]
        {
            Path.Combine(local, "Android", "Sdk", "platform-tools", "adb.exe"),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Android", "android-sdk", "platform-tools", "adb.exe"),
        };

        foreach (var candidate in candidates)
        {
            if (File.Exists(candidate)) return candidate;
        }

        var path = Environment.GetEnvironmentVariable("PATH") ?? "";
        foreach (var dir in path.Split(Path.PathSeparator))
        {
            try
            {
                var candidate = Path.Combine(dir.Trim(), "adb.exe");
                if (File.Exists(candidate)) return candidate;
            }
            catch
            {
            }
        }
        return null;
    }

    private static string FindComponentRoot()
    {
        var current = new DirectoryInfo(AppContext.BaseDirectory);
        while (current != null)
        {
            if (Directory.Exists(Path.Combine(current.FullName, "windows_virtual_camera")))
            {
                return current.FullName;
            }
            if (Directory.Exists(Path.Combine(current.FullName, "..", "windows_virtual_camera")))
            {
                return Path.GetFullPath(Path.Combine(current.FullName, ".."));
            }
            current = current.Parent;
        }
        return Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "..", ".."));
    }

    private static async Task<ProcessResult> RunProcessAsync(string fileName, string arguments, int timeoutMs)
    {
        var output = new StringBuilder();
        var error = new StringBuilder();
        using var process = new Process();
        process.StartInfo = new ProcessStartInfo(fileName, arguments)
        {
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
        };
        process.OutputDataReceived += (_, e) => { if (e.Data != null) output.AppendLine(e.Data); };
        process.ErrorDataReceived += (_, e) => { if (e.Data != null) error.AppendLine(e.Data); };
        process.Start();
        process.BeginOutputReadLine();
        process.BeginErrorReadLine();

        using var cts = new CancellationTokenSource(timeoutMs);
        try
        {
            await process.WaitForExitAsync(cts.Token);
        }
        catch (OperationCanceledException)
        {
            try { process.Kill(true); } catch { }
        }

        return new ProcessResult(process.HasExited ? process.ExitCode : -1, output.ToString(), error.ToString());
    }

    private static string Shorten(string text)
    {
        text = text.Trim();
        return text.Length <= 1200 ? text : text[..1200] + "\n...";
    }

    private static void LogControl(string message, Exception? error = null)
    {
        try
        {
            Directory.CreateDirectory(InstallDir);
            var line = DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff", CultureInfo.InvariantCulture) +
                " " + message;
            if (error != null)
            {
                line += Environment.NewLine + error;
            }
            File.AppendAllText(ControlLogPath, line + Environment.NewLine, Encoding.UTF8);
        }
        catch
        {
        }
    }

    private static Icon CreateAppIcon()
    {
        using var bitmap = new Bitmap(64, 64);
        using var g = Graphics.FromImage(bitmap);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        using var bg = new LinearGradientBrush(new Rectangle(0, 0, 64, 64), Color.FromArgb(0, 198, 220), Color.FromArgb(0, 218, 130), 45);
        g.FillRoundedRectangle(bg, new Rectangle(4, 4, 56, 56), 14);
        using var pen = new Pen(Color.FromArgb(20, 82, 120), 4);
        using var white = new SolidBrush(Color.White);
        using var dark = new SolidBrush(Color.FromArgb(20, 82, 120));
        g.FillRoundedRectangle(white, new Rectangle(15, 14, 23, 36), 5);
        g.DrawRoundedRectangle(pen, new Rectangle(15, 14, 23, 36), 5);
        g.FillEllipse(white, 31, 21, 22, 22);
        g.DrawEllipse(pen, 31, 21, 22, 22);
        g.FillEllipse(dark, 38, 28, 8, 8);
        return Icon.FromHandle(bitmap.GetHicon());
    }

    private readonly record struct ProcessResult(int ExitCode, string Output, string Error);

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNameCaseInsensitive = true,
    };
}

internal sealed class PhoneStatus
{
    public double ZoomRatio { get; set; }
    public double MinZoomRatio { get; set; }
    public double MaxZoomRatio { get; set; }
    public int ResolutionIndex { get; set; }
    public string ResolutionLabel { get; set; } = "";
    public int Width { get; set; }
    public int Height { get; set; }
    public bool Portrait { get; set; }
    public bool FrontCamera { get; set; }
    public int RearCameraIndex { get; set; }
    public string RearCameraId { get; set; } = "";
    public string RearCameraLabel { get; set; } = "";
    public bool JpegMjpegEnabled { get; set; }
    public bool PhonePreviewEnabled { get; set; } = true;
    public bool TouchFocusLocked { get; set; }
    public bool MirrorOutput { get; set; }
    public bool FlashEnabled { get; set; }
    public long PhoneNowElapsedMs { get; set; }
    public long PhoneNowUnixMs { get; set; }
    public long LastH264FrameSequence { get; set; }
    public long? LastH264FrameAgeMs { get; set; }
    public long? LastH264FrameEncodeDelayMs { get; set; }
    public long LastH264FrameCapturedElapsedMs { get; set; }
    public long LastH264FrameEncodedElapsedMs { get; set; }
    public long LastH264FrameEncodedUnixMs { get; set; }
    public int LastH264FrameBytes { get; set; }
    public List<PhoneResolution> Resolutions { get; set; } = [];
    public List<PhoneCameraOption> RearCameras { get; set; } = [];
}

internal sealed class PhoneResolution
{
    public int Index { get; set; }
    public string Label { get; set; } = "";
    public int Width { get; set; }
    public int Height { get; set; }
    public int BitRate { get; set; }
}

internal sealed class PhoneCameraOption
{
    public int Index { get; set; }
    public string Id { get; set; } = "";
    public string OpenCameraId { get; set; } = "";
    public string PhysicalCameraId { get; set; } = "";
    public bool Physical { get; set; }
    public string Label { get; set; } = "";
    public double FocalLength { get; set; }
    public double MaxZoom { get; set; }
    public bool FlashAvailable { get; set; }
}

internal sealed class ResolutionOptionItem(int index, string label)
{
    public int Index { get; } = index;
    public override string ToString() => label;
}

internal sealed class CameraOptionItem(int index, string label)
{
    public int Index { get; } = index;
    public override string ToString() => label;
}

internal static class GraphicsExtensions
{
    public static void FillRoundedRectangle(this Graphics graphics, Brush brush, Rectangle bounds, int radius)
    {
        using var path = Rounded(bounds, radius);
        graphics.FillPath(brush, path);
    }

    public static void DrawRoundedRectangle(this Graphics graphics, Pen pen, Rectangle bounds, int radius)
    {
        using var path = Rounded(bounds, radius);
        graphics.DrawPath(pen, path);
    }

    private static GraphicsPath Rounded(Rectangle bounds, int radius)
    {
        var diameter = radius * 2;
        var path = new GraphicsPath();
        path.AddArc(bounds.Left, bounds.Top, diameter, diameter, 180, 90);
        path.AddArc(bounds.Right - diameter, bounds.Top, diameter, diameter, 270, 90);
        path.AddArc(bounds.Right - diameter, bounds.Bottom - diameter, diameter, diameter, 0, 90);
        path.AddArc(bounds.Left, bounds.Bottom - diameter, diameter, diameter, 90, 90);
        path.CloseFigure();
        return path;
    }
}
