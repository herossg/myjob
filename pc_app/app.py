import queue
import re
import threading
import time
import tkinter as tk
from dataclasses import dataclass
from tkinter import messagebox, ttk

import cv2
import numpy as np
import requests
from PIL import Image, ImageTk

try:
    import av
except ImportError:  # pragma: no cover - handled at runtime in GUI
    av = None

try:
    import pyvirtualcam
except ImportError:  # pragma: no cover - handled at runtime in GUI
    pyvirtualcam = None


@dataclass
class FramePacket:
    bgr: np.ndarray
    received_at: float


class MjpegReader(threading.Thread):
    def __init__(self, url: str, frame_queue: queue.Queue, stop_event: threading.Event):
        super().__init__(daemon=True)
        self.url = url
        self.frame_queue = frame_queue
        self.stop_event = stop_event
        self.error = None

    def run(self) -> None:
        try:
            with requests.get(self.url, stream=True, timeout=10) as response:
                response.raise_for_status()
                buffer = bytearray()
                for chunk in response.iter_content(chunk_size=8192):
                    if self.stop_event.is_set():
                        return
                    if not chunk:
                        continue
                    buffer.extend(chunk)
                    self._drain_frames(buffer)
        except Exception as exc:  # noqa: BLE001 - shown to the user
            self.error = exc

    def _drain_frames(self, buffer: bytearray) -> None:
        while True:
            start = buffer.find(b"\xff\xd8")
            end = buffer.find(b"\xff\xd9", start + 2)
            if start == -1 or end == -1:
                if len(buffer) > 2_000_000:
                    del buffer[:-1024]
                return

            jpg = bytes(buffer[start : end + 2])
            del buffer[: end + 2]

            image = cv2.imdecode(np.frombuffer(jpg, np.uint8), cv2.IMREAD_COLOR)
            if image is None:
                continue

            packet = FramePacket(bgr=image, received_at=time.time())
            while True:
                try:
                    self.frame_queue.put_nowait(packet)
                    break
                except queue.Full:
                    try:
                        self.frame_queue.get_nowait()
                    except queue.Empty:
                        break


class H264Reader(threading.Thread):
    def __init__(self, url: str, frame_queue: queue.Queue, stop_event: threading.Event):
        super().__init__(daemon=True)
        self.url = url
        self.frame_queue = frame_queue
        self.stop_event = stop_event
        self.error = None

    def run(self) -> None:
        if av is None:
            self.error = RuntimeError("PyAV is not installed. Run pip install -r requirements.txt")
            return

        try:
            codec = av.CodecContext.create("h264", "r")
            with requests.get(self.url, stream=True, timeout=10) as response:
                response.raise_for_status()
                for chunk in response.iter_content(chunk_size=4096):
                    if self.stop_event.is_set():
                        return
                    if not chunk:
                        continue
                    for packet in codec.parse(chunk):
                        try:
                            frames = codec.decode(packet)
                        except Exception as exc:  # noqa: BLE001 - wait for the next keyframe
                            if "invalid data" not in str(exc).lower():
                                raise
                            continue
                        for frame in frames:
                            image = frame.to_ndarray(format="bgr24")
                            self._offer(FramePacket(bgr=image, received_at=time.time()))
        except Exception as exc:  # noqa: BLE001 - shown to the user
            self.error = exc

    def _offer(self, packet: FramePacket) -> None:
        while True:
            try:
                self.frame_queue.put_nowait(packet)
                return
            except queue.Full:
                try:
                    self.frame_queue.get_nowait()
                except queue.Empty:
                    return


class VirtualCameraSink:
    def __init__(self) -> None:
        self.camera = None
        self.size = None

    def enabled(self) -> bool:
        return self.camera is not None

    def start(self, frame: np.ndarray) -> None:
        if pyvirtualcam is None:
            raise RuntimeError("pyvirtualcam is not installed. Run pip install -r requirements.txt")

        height, width = frame.shape[:2]
        self.camera = pyvirtualcam.Camera(width=width, height=height, fps=30, print_fps=False)
        self.size = (width, height)

    def send(self, frame: np.ndarray) -> None:
        if self.camera is None:
            return

        width, height = self.size
        if frame.shape[1] != width or frame.shape[0] != height:
            frame = cv2.resize(frame, (width, height), interpolation=cv2.INTER_AREA)
        rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
        self.camera.send(rgb)

    def stop(self) -> None:
        if self.camera is not None:
            self.camera.close()
        self.camera = None
        self.size = None


class WebcamReceiverApp(tk.Tk):
    def __init__(self) -> None:
        super().__init__()
        self.title("Phone Webcam Receiver")
        self.geometry("980x680")
        self.minsize(760, 520)

        self.frame_queue: queue.Queue[FramePacket] = queue.Queue(maxsize=2)
        self.stop_event = threading.Event()
        self.reader = None
        self.virtual_camera = VirtualCameraSink()
        self.latest_frame = None
        self.preview_image = None
        self.frame_count = 0
        self.last_fps_time = time.time()
        self.virtual_camera_error_shown = False

        self._build_ui()
        self.after(16, self._render_loop)
        self.protocol("WM_DELETE_WINDOW", self._on_close)

    def _build_ui(self) -> None:
        self.columnconfigure(0, weight=1)
        self.rowconfigure(1, weight=1)

        toolbar = ttk.Frame(self, padding=12)
        toolbar.grid(row=0, column=0, sticky="ew")
        toolbar.columnconfigure(1, weight=1)

        ttk.Label(toolbar, text="Stream URL").grid(row=0, column=0, padx=(0, 8))
        self.url_var = tk.StringVar(value="http://127.0.0.1:8080/h264")
        ttk.Entry(toolbar, textvariable=self.url_var).grid(row=0, column=1, sticky="ew", padx=(0, 8))

        ttk.Button(toolbar, text="USB", command=self._use_usb_url).grid(row=0, column=2, padx=(0, 8))
        ttk.Button(toolbar, text="Wi-Fi", command=self._use_wifi_url).grid(row=0, column=3, padx=(0, 8))

        self.connect_button = ttk.Button(toolbar, text="Connect", command=self._toggle_connection)
        self.connect_button.grid(row=0, column=4, padx=(0, 8))

        self.virtual_enabled = tk.BooleanVar(value=True)
        ttk.Checkbutton(
            toolbar,
            text="PC Camera Output",
            variable=self.virtual_enabled,
            command=self._toggle_virtual_camera,
        ).grid(row=0, column=5)

        self.preview = ttk.Label(self, anchor="center", background="#171717")
        self.preview.grid(row=1, column=0, sticky="nsew", padx=12, pady=(0, 8))

        self.status_var = tk.StringVar(value="Ready")
        ttk.Label(self, textvariable=self.status_var, anchor="w", padding=(12, 0, 12, 10)).grid(
            row=2,
            column=0,
            sticky="ew",
        )

    def _toggle_connection(self) -> None:
        if self.reader and self.reader.is_alive():
            self._disconnect()
        else:
            self._connect()

    def _use_usb_url(self) -> None:
        self.url_var.set("http://127.0.0.1:8080/h264")

    def _use_wifi_url(self) -> None:
        self.url_var.set("http://PHONE_IP:8080/h264")

    def _connect(self) -> None:
        url = self.url_var.get().strip()
        if not url.startswith(("http://", "https://")):
            messagebox.showerror("Invalid URL", "URL must start with http:// or https://")
            return

        self.stop_event.clear()
        if url.rstrip("/").endswith("h264"):
            self.reader = H264Reader(url, self.frame_queue, self.stop_event)
        else:
            self.reader = MjpegReader(url, self.frame_queue, self.stop_event)
        self.reader.start()
        self.connect_button.configure(text="Disconnect")
        self.status_var.set(f"Connecting to {url}")

    def _disconnect(self) -> None:
        self.stop_event.set()
        self.virtual_camera.stop()
        self.virtual_enabled.set(False)
        self.connect_button.configure(text="Connect")
        self.status_var.set("Disconnected")

    def _toggle_virtual_camera(self) -> None:
        if not self.virtual_enabled.get():
            self.virtual_camera.stop()
            return

        if self.latest_frame is None:
            self.virtual_enabled.set(False)
            messagebox.showinfo("No frame yet", "Connect to the phone stream first.")
            return

        try:
            self.virtual_camera.start(self.latest_frame)
        except Exception as exc:  # noqa: BLE001 - useful for driver/backend errors
            self.virtual_enabled.set(False)
            messagebox.showerror("Virtual camera failed", str(exc))

    def _render_loop(self) -> None:
        packet = None
        try:
            while True:
                packet = self.frame_queue.get_nowait()
        except queue.Empty:
            pass

        if packet is not None:
            self.latest_frame = packet.bgr
            self.frame_count += 1
            self._ensure_virtual_camera_started(packet.bgr)
            self._show_frame(packet.bgr)
            if self.virtual_camera.enabled():
                self.virtual_camera.send(packet.bgr)

        now = time.time()
        if now - self.last_fps_time >= 1:
            fps = self.frame_count / (now - self.last_fps_time)
            self.frame_count = 0
            self.last_fps_time = now
            state = "virtual camera on" if self.virtual_camera.enabled() else "preview only"
            self.status_var.set(f"{fps:.1f} FPS - {state}")

        if self.reader and self.reader.error:
            self.status_var.set(f"Stream error: {self._friendly_stream_error(self.reader.error)}")
            self.connect_button.configure(text="Connect")
            self.stop_event.set()

        self.after(16, self._render_loop)

    def _show_frame(self, frame: np.ndarray) -> None:
        rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
        image = Image.fromarray(rgb)

        max_width = max(self.preview.winfo_width(), 320)
        max_height = max(self.preview.winfo_height(), 240)
        image.thumbnail((max_width, max_height), Image.Resampling.LANCZOS)

        self.preview_image = ImageTk.PhotoImage(image)
        self.preview.configure(image=self.preview_image)

    def _ensure_virtual_camera_started(self, frame: np.ndarray) -> None:
        if not self.virtual_enabled.get() or self.virtual_camera.enabled():
            return

        try:
            self.virtual_camera.start(frame)
            self.virtual_camera_error_shown = False
        except Exception as exc:  # noqa: BLE001 - useful for driver/backend errors
            self.virtual_enabled.set(False)
            if not self.virtual_camera_error_shown:
                self.virtual_camera_error_shown = True
                messagebox.showerror(
                    "PC camera output failed",
                    f"{exc}\n\nInstall OBS Studio and enable OBS Virtual Camera support.",
                )

    def _friendly_stream_error(self, error: Exception) -> str:
        message = str(error)
        url = self.url_var.get().strip()
        if re.search(r"connection refused|failed to establish a new connection", message, re.IGNORECASE):
            if "127.0.0.1" in url or "localhost" in url:
                return "USB tunnel is not open. Run: adb forward tcp:8080 tcp:8080"
            return "Phone stream is unreachable. Check the phone IP, Wi-Fi, and firewall."
        return message

    def _on_close(self) -> None:
        self._disconnect()
        self.destroy()


if __name__ == "__main__":
    app = WebcamReceiverApp()
    app.mainloop()
