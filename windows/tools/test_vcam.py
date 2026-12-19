"""Plays the driver's side of the UnityCapture shared memory (as shared.inl does when receiving)
and checks that VirtualCamera.send delivers the frame. Run from windows/: python -m tools.test_vcam"""
import ctypes
import sys
from ctypes import wintypes

from phonecam import vcam

k = ctypes.WinDLL("kernel32", use_last_error=True)
k.CreateMutexA.restype = wintypes.HANDLE
k.CreateMutexA.argtypes = [ctypes.c_void_p, wintypes.BOOL, ctypes.c_char_p]
k.CreateEventA.restype = wintypes.HANDLE
k.CreateEventA.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.BOOL, ctypes.c_char_p]
k.OpenEventA.restype = wintypes.HANDLE
k.OpenEventA.argtypes = [wintypes.DWORD, wintypes.BOOL, ctypes.c_char_p]
k.CreateFileMappingA.restype = wintypes.HANDLE
k.CreateFileMappingA.argtypes = [wintypes.HANDLE, ctypes.c_void_p, wintypes.DWORD, wintypes.DWORD, wintypes.DWORD, ctypes.c_char_p]
k.MapViewOfFile.restype = ctypes.c_void_p
k.MapViewOfFile.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.DWORD, wintypes.DWORD, ctypes.c_size_t]
k.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
k.SetEvent.argtypes = [wintypes.HANDLE]

cam = vcam.VirtualCamera()
check = lambda name, ok: (print(("PASS " if ok else "FAIL ") + name), ok or sys.exit(1))
check("send fails while no app has the webcam open", cam.send(b"\0" * 16, 2, 2) is False)

MAX = 3840 * 2160 * 4 * 2
mutex = k.CreateMutexA(None, False, b"UnityCapture_Mutx")
sent = k.CreateEventA(None, False, False, b"UnityCapture_Sent")
fmap = k.CreateFileMappingA(wintypes.HANDLE(-1), None, 4, 0, 32 + MAX, b"UnityCapture_Data")
view = k.MapViewOfFile(fmap, 2, 0, 0, 0)
vcam.HEADER.from_address(view)[0] = MAX  # receiver sets maxSize

# vcam creates the Want event itself; the receiver opens it and signals it each pull
w, h = 1280, 720
frame = bytes(range(256)) * (w * h * 4 // 256)
ok = cam.send(frame, w, h)
want = k.OpenEventA(2, False, b"UnityCapture_Want")
check("send succeeds once driver objects exist", ok and bool(want))
check("Sent event signalled", k.WaitForSingleObject(sent, 0) == 0)
hdr = vcam.HEADER.from_address(view)
check("header w/h/stride/format", list(hdr)[1:5] == [w, h, w, 0])
check("pixels copied", ctypes.string_at(view + 32, len(frame)) == frame)
k.SetEvent(want)
cam.send(frame, w, h)
check("in_use after the driver asks for a frame", cam.in_use)
cam.close()
print("done")
