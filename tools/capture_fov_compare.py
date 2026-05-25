import datetime as _dt
from pathlib import Path
from urllib.request import urlopen

import cv2


ROOT = Path(__file__).resolve().parents[1]
OUT_DIR = ROOT / "captures" / _dt.datetime.now().strftime("%Y%m%d_%H%M%S")
PHONE_BASE = "http://127.0.0.1:8080"


def download(name: str, path: Path) -> None:
    with urlopen(f"{PHONE_BASE}/{name}", timeout=5) as response:
        path.write_bytes(response.read())


def capture_pc(path: Path) -> None:
    cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
    if not cap.isOpened():
        raise RuntimeError("PC 가상 카메라를 열 수 없습니다.")

    cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
    cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 360)

    frame = None
    for _ in range(10):
        ok, candidate = cap.read()
        if ok and candidate is not None:
            frame = candidate
    cap.release()

    if frame is None:
        raise RuntimeError("PC 가상 카메라 프레임을 읽을 수 없습니다.")
    ok, encoded = cv2.imencode(".jpg", frame)
    if not ok:
        raise RuntimeError("PC 가상 카메라 프레임을 JPEG로 인코딩할 수 없습니다.")
    path.write_bytes(encoded.tobytes())


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    download("debug/raw.jpg", OUT_DIR / "01_phone_raw.jpg")
    download("debug/phone-preview.jpg", OUT_DIR / "02_phone_preview.jpg")
    capture_pc(OUT_DIR / "03_pc_virtual_camera.jpg")
    print(OUT_DIR)


if __name__ == "__main__":
    main()
