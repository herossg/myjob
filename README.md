# MyCam

> Current continuation guide: see `HANDOVER.md` first. The notes below are old MVP-era notes and may not fully match the current Camera2 / Windows virtual camera implementation.

# Android Phone Webcam MVP

Android phone camera -> USB or Wi-Fi H.264 stream -> Windows PC preview / virtual camera output.

This project is split into two small apps:

- `android_app`: native Android CameraX app that serves the phone camera as an H.264 stream.
- `pc_app`: Python desktop receiver that previews the stream and can forward frames to a virtual webcam using `pyvirtualcam`.
- `windows_virtual_camera`: production plan for a native Windows virtual camera, removing Python from the final path.

## How It Works

1. The Android app starts a small HTTP server on the phone.
2. The H.264 camera stream is exposed on the phone at:

   ```text
   http://PHONE_IP:8080/h264
   ```

3. During development, USB mode uses ADB to forward PC port `8080` to the phone:

   ```text
   http://127.0.0.1:8080/h264
   ```

4. The PC app connects to that URL, shows the live image, and writes frames to a Windows virtual camera backend.

## PC Camera Output

The PC app can make the phone stream appear as a selectable camera device by sending frames to a Windows virtual camera backend.

The practical development path is:

1. Install OBS Studio.
2. Open OBS once and start `Virtual Camera` if Windows asks to register it.
3. Run this receiver app.
4. Keep `PC Camera Output` checked.
5. In Zoom, Discord, Meet, Teams, or OBS, select `OBS Virtual Camera`.

This does not install a custom Windows camera driver yet. It uses the OBS virtual camera driver as the system-visible camera device.

For the final product goal, see `windows_virtual_camera`. That path removes Python and uses Microsoft's Media Foundation Virtual Camera API so the phone camera can appear directly in the Windows camera device list after installing the Windows component.

## MVP Limitations

- The current PC virtual camera path expects a compatible virtual camera backend, usually OBS Studio with Virtual Camera support installed.
- H.264 is now the default video path. The PC app still understands MJPEG URLs for older test builds.
- The default H.264 stream is tuned for responsiveness at 640x360, 30 FPS, and 4 Mbps. WebRTC can be added later for audio and stronger browser-style transport.
- Wi-Fi mode requires Android and PC to be on the same network.
- USB mode requires Android USB debugging and Android platform-tools `adb`.

## USB Development Mode

USB is the recommended development path because it avoids Wi-Fi discovery and firewall noise.

1. On the phone, enable Developer Options and USB debugging.
2. Connect the phone to the PC with USB.
3. Accept the USB debugging prompt on the phone.
4. Run the Android app on the phone.
5. From `pc_app`, start the ADB tunnel:

   ```powershell
   .\usb_forward.ps1
   ```

6. Use this URL in the PC app:

   ```text
   http://127.0.0.1:8080/h264
   ```

If the Android app is reinstalled or the phone is reconnected, run `.\usb_forward.ps1` again.

## Run The PC App

From `pc_app`:

```powershell
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements.txt
python app.py
```

Paste the phone stream URL, for example:

```text
http://127.0.0.1:8080/h264
```

To use the stream in Zoom, Discord, Meet, or Teams:

1. Install OBS Studio.
2. Start OBS Virtual Camera once if Windows asks to register it.
3. Run this PC app and keep `PC Camera Output` checked.
4. Select `OBS Virtual Camera` in the meeting app.

## Build The Android App

Open `android_app` in Android Studio, let Gradle sync, then run it on a phone.

The app displays the stream URL on screen after the local server starts.

For Wi-Fi mode, use the phone IP shown in the Android app, for example:

```text
http://192.168.0.23:8080/h264
```

If Windows Firewall asks about Python network access, allow private network access so the PC app can receive the phone stream. USB mode usually avoids that prompt.

## Next Good Upgrades

- WebRTC mode for lower latency.
- Camera switching, resolution/FPS controls, torch, autofocus controls.
- Windows installer and automatic OBS Virtual Camera detection.
- Native Windows virtual camera driver for a fully standalone product.
