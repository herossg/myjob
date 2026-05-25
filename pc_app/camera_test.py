import cv2

for index in range(5):
    cap = cv2.VideoCapture(index, cv2.CAP_DSHOW)
    if not cap.isOpened():
        print(index, "열기 실패")
        continue

    ret, frame = cap.read()
    print(index, "열림", "프레임:", ret, None if frame is None else frame.shape)

    cap.release()