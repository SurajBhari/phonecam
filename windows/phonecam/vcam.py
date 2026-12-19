"""Sends frames to the UnityCapture DirectShow filter (registered as the "PhoneCam" webcam).

The filter, loaded inside whatever app opens the webcam, creates a named mutex, two events
and a shared-memory block. We open them and copy RGBA frames in. Until some app opens the
webcam those objects do not exist, so `send` simply returns False and we retry later.
Protocol: UnityCapture Source/shared.inl (MIT, Bernhard Schelling).
"""
import ctypes
import time
from ctypes import wintypes

_k32 = ctypes.WinDLL("kernel32", use_last_error=True)

_k32.OpenMutexA.restype = wintypes.HANDLE
_k32.OpenMutexA.argtypes = [wintypes.DWORD, wintypes.BOOL, ctypes.c_char_p]
_k32.CreateEventA.restype = wintypes.HANDLE
_k32.CreateEventA.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.BOOL, ctypes.c_char_p]
_k32.OpenEventA.restype = wintypes.HANDLE
_k32.OpenEventA.argtypes = [wintypes.DWORD, wintypes.BOOL, ctypes.c_char_p]
_k32.OpenFileMappingA.restype = wintypes.HANDLE
_k32.OpenFileMappingA.argtypes = [wintypes.DWORD, wintypes.BOOL, ctypes.c_char_p]
_k32.MapViewOfFile.restype = ctypes.c_void_p
_k32.MapViewOfFile.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.DWORD, wintypes.DWORD, ctypes.c_size_t]
_k32.UnmapViewOfFile.argtypes = [ctypes.c_void_p]
_k32.WaitForSingleObject.restype = wintypes.DWORD
_k32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
_k32.ReleaseMutex.argtypes = [wintypes.HANDLE]
_k32.SetEvent.argtypes = [wintypes.HANDLE]
_k32.CloseHandle.argtypes = [wintypes.HANDLE]

SYNCHRONIZE = 0x00100000
EVENT_MODIFY_STATE = 0x0002
FILE_MAP_WRITE = 0x0002
INFINITE = 0xFFFFFFFF
WAIT_OBJECT_0 = 0

FORMAT_UINT8 = 0
RESIZEMODE_LINEAR = 1
MIRROR_NONE = 0
HEADER = ctypes.c_int32 * 8  # maxSize, width, height, stride, format, resizemode, mirrormode, timeout
HEADER_SIZE = ctypes.sizeof(HEADER)


class VirtualCamera:
    def __init__(self, cap_num: int = 0):
        suffix = b"" if cap_num == 0 else bytes([ord("0") + cap_num])
        self._names = {k: b"UnityCapture_" + k + suffix for k in (b"Mutx", b"Want", b"Sent", b"Data")}
        self._mutex = self._want = self._sent = self._file = None
        self._view = None
        self._last_want = 0.0

    @property
    def in_use(self) -> bool:
        """True while some app is pulling frames from the PhoneCam webcam."""
        return time.monotonic() - self._last_want < 2.0

    def _open(self) -> bool:
        if self._view:
            return True
        n = self._names
        if not self._mutex:
            self._mutex = _k32.OpenMutexA(SYNCHRONIZE, False, n[b"Mutx"])
            if not self._mutex:
                return False
        if not self._want:
            self._want = _k32.CreateEventA(None, False, False, n[b"Want"])
        if not self._sent:
            self._sent = _k32.OpenEventA(EVENT_MODIFY_STATE, False, n[b"Sent"])
            if not self._sent:
                return False
        if not self._file:
            self._file = _k32.OpenFileMappingA(FILE_MAP_WRITE, False, n[b"Data"])
            if not self._file:
                return False
        self._view = _k32.MapViewOfFile(self._file, FILE_MAP_WRITE, 0, 0, 0)
        return bool(self._view)

    def send(self, rgba: bytes, width: int, height: int) -> bool:
        """rgba: tightly packed RGBA rows, bottom row first (DirectShow order)."""
        if not self._open():
            return False
        hdr = HEADER.from_address(self._view)
        if hdr[0] < len(rgba):
            return False
        _k32.WaitForSingleObject(self._mutex, INFINITE)
        try:
            hdr[1], hdr[2], hdr[3] = width, height, width
            hdr[4], hdr[5], hdr[6], hdr[7] = FORMAT_UINT8, RESIZEMODE_LINEAR, MIRROR_NONE, 1000
            ctypes.memmove(self._view + HEADER_SIZE, rgba, len(rgba))
        finally:
            _k32.ReleaseMutex(self._mutex)
        _k32.SetEvent(self._sent)
        if self._want and _k32.WaitForSingleObject(self._want, 0) == WAIT_OBJECT_0:
            self._last_want = time.monotonic()
        return True

    def close(self):
        if self._view:
            _k32.UnmapViewOfFile(self._view)
            self._view = None
        for attr in ("_mutex", "_want", "_sent", "_file"):
            h = getattr(self, attr)
            if h:
                _k32.CloseHandle(h)
                setattr(self, attr, None)
