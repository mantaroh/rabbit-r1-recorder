"""Shared-mode WASAPI capture through ctypes: the default microphone, or what
the default output device is playing (loopback).

soundcard would do this, but its cffi calls crash on Windows ARM64 while the
same COM calls through ctypes work, so this is the few calls it needed.
Windows converts to 16 kHz mono 16-bit for us (AUTOCONVERTPCM).
"""
import ctypes
from ctypes import wintypes
import time
import uuid

import numpy as np

SAMPLE_RATE = 16000
_ole32 = ctypes.OleDLL("ole32")
_ole32.CoTaskMemFree.restype = None
_ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]

CLSID_MMDeviceEnumerator = "BCDE0395-E52F-467C-8E3D-C4579291692E"
IID_IMMDeviceEnumerator = "A95664D2-9614-4F35-A746-DE8DB63617E6"
IID_IAudioClient = "1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"
IID_IAudioCaptureClient = "C8ADBD64-E71E-48A0-A4DE-185C395CD317"
E_RENDER, E_CAPTURE, E_CONSOLE = 0, 1, 0
LOOPBACK = 0x00020000
AUTOCONVERTPCM = 0x80000000
SRC_DEFAULT_QUALITY = 0x08000000
BUFFER_SILENT = 0x2
CLSCTX_ALL = 23


class WAVEFORMATEX(ctypes.Structure):
    _fields_ = [("wFormatTag", wintypes.WORD), ("nChannels", wintypes.WORD), ("nSamplesPerSec", wintypes.DWORD),
                ("nAvgBytesPerSec", wintypes.DWORD), ("nBlockAlign", wintypes.WORD),
                ("wBitsPerSample", wintypes.WORD), ("cbSize", wintypes.WORD)]


def _guid(text):
    return (ctypes.c_byte * 16).from_buffer_copy(uuid.UUID(text).bytes_le)


def _method(pointer, index, *argtypes):
    """The index-th entry of a COM object's vtable, callable with `pointer` first."""
    vtable = ctypes.cast(pointer, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents
    prototype = ctypes.WINFUNCTYPE(ctypes.HRESULT, ctypes.c_void_p, *argtypes)
    function = prototype(vtable[index])
    return lambda *args: function(pointer, *args)


def _release(pointer):
    if pointer:
        ctypes.WINFUNCTYPE(wintypes.ULONG, ctypes.c_void_p)(
            ctypes.cast(pointer, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))).contents[2])(pointer)


def silence_to_add(elapsed, delivered):
    """Samples of silence that bring a loopback stream level with the clock.

    Nothing playing means no packets; 200 ms behind is that, not jitter. Far
    behind means the PC slept: -1 says start counting again, because the
    recorder cuts a new segment there rather than storing an hour of nothing.
    """
    behind = int(elapsed * SAMPLE_RATE) - delivered
    if behind > 5 * SAMPLE_RATE:
        return -1
    return behind if behind > SAMPLE_RATE // 5 else 0


def com_init():
    """Once per thread that opens a Capture."""
    try:
        _ole32.CoInitializeEx(None, 0)  # COINIT_MULTITHREADED
    except OSError:
        pass  # already initialised on this thread, possibly as STA; both work


class Capture:
    """Call read() often (every ~100 ms); it returns int16 mono samples so far.

    Loopback delivers nothing while nothing plays, so the gap is filled with
    silence by the clock: the stream must keep pace with the microphone's.
    """

    def __init__(self, loopback=False):
        self._objects, self._client = [], None
        try:
            self._open(loopback)
        except OSError:
            self.close()  # release whatever was acquired before the failure
            raise

    def _open(self, loopback):
        enumerator = ctypes.c_void_p()
        _ole32.CoCreateInstance(_guid(CLSID_MMDeviceEnumerator), None, CLSCTX_ALL,
                                _guid(IID_IMMDeviceEnumerator), ctypes.byref(enumerator))
        self._objects.append(enumerator.value)
        device = ctypes.c_void_p()
        _method(enumerator.value, 4, ctypes.c_int, ctypes.c_int, ctypes.POINTER(ctypes.c_void_p))(
            E_RENDER if loopback else E_CAPTURE, E_CONSOLE, ctypes.byref(device))
        self._objects.append(device.value)
        client = ctypes.c_void_p()
        _method(device.value, 3, ctypes.c_void_p, wintypes.DWORD, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))(
            _guid(IID_IAudioClient), CLSCTX_ALL, None, ctypes.byref(client))
        self._objects.append(client.value)
        self._client = client.value
        fmt = WAVEFORMATEX(1, 1, SAMPLE_RATE, SAMPLE_RATE * 2, 2, 16, 0)
        flags = AUTOCONVERTPCM | SRC_DEFAULT_QUALITY | (LOOPBACK if loopback else 0)
        _method(client.value, 3, ctypes.c_int, wintypes.DWORD, ctypes.c_longlong, ctypes.c_longlong,
                ctypes.POINTER(WAVEFORMATEX), ctypes.c_void_p)(0, flags, 10_000_000, 0, ctypes.byref(fmt), None)
        capture = ctypes.c_void_p()
        _method(client.value, 14, ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p))(
            _guid(IID_IAudioCaptureClient), ctypes.byref(capture))
        self._objects.append(capture.value)
        self._get = _method(capture.value, 3, ctypes.POINTER(ctypes.c_void_p), ctypes.POINTER(wintypes.UINT),
                            ctypes.POINTER(wintypes.DWORD), ctypes.c_void_p, ctypes.c_void_p)
        self._release_buffer = _method(capture.value, 4, wintypes.UINT)
        self._next = _method(capture.value, 5, ctypes.POINTER(wintypes.UINT))
        self.loopback = loopback
        _method(client.value, 10)()
        self._started = time.monotonic()
        self._delivered = 0

    def read(self):
        parts = []
        size = wintypes.UINT()
        self._next(ctypes.byref(size))
        while size.value:
            data, frames, flags = ctypes.c_void_p(), wintypes.UINT(), wintypes.DWORD()
            self._get(ctypes.byref(data), ctypes.byref(frames), ctypes.byref(flags), None, None)
            if flags.value & BUFFER_SILENT or not data.value:
                parts.append(np.zeros(frames.value, dtype=np.int16))
            else:
                parts.append(np.frombuffer(ctypes.string_at(data.value, frames.value * 2), dtype=np.int16).copy())
            self._release_buffer(frames.value)
            self._next(ctypes.byref(size))
        samples = np.concatenate(parts) if parts else np.zeros(0, dtype=np.int16)
        self._delivered += len(samples)
        if self.loopback:
            missing = silence_to_add(time.monotonic() - self._started, self._delivered)
            if missing < 0:
                self._started, self._delivered = time.monotonic(), 0
            elif missing:
                samples = np.concatenate([samples, np.zeros(missing, dtype=np.int16)])
                self._delivered += missing
        return samples

    def close(self):
        if self._client:
            try:
                _method(self._client, 11)()
            except OSError:
                pass
            self._client = None
        for pointer in reversed(self._objects):
            _release(pointer)
        self._objects = []
