"""Play rehearsal driver input through a named WASAPI/WinMM output."""

import ctypes
import json
import re
import sys
import time
import wave
from ctypes import wintypes


class Device(ctypes.Structure):
    _fields_ = [("manufacturer", wintypes.WORD), ("product", wintypes.WORD), ("version", wintypes.UINT),
                ("name", wintypes.WCHAR * 32), ("formats", wintypes.DWORD), ("channels", wintypes.WORD),
                ("reserved", wintypes.WORD), ("support", wintypes.DWORD)]


class Format(ctypes.Structure):
    _pack_ = 1
    _fields_ = [("tag", wintypes.WORD), ("channels", wintypes.WORD), ("samples", wintypes.DWORD),
                ("bytes_per_second", wintypes.DWORD), ("alignment", wintypes.WORD), ("bits", wintypes.WORD),
                ("extra", wintypes.WORD)]


class Header(ctypes.Structure):
    _fields_ = [("data", ctypes.c_void_p), ("length", wintypes.DWORD), ("written", wintypes.DWORD),
                ("context", ctypes.c_size_t), ("flags", wintypes.DWORD), ("loops", wintypes.DWORD),
                ("next", ctypes.c_void_p), ("reserved", ctypes.c_size_t)]


def require(code):
    if code:
        raise RuntimeError(f"Windows waveOut error {code}")


def main(filename, name):
    winmm = ctypes.WinDLL("winmm")
    handle = ctypes.c_void_p()
    wanted = re.compile(name, re.I)
    for index in range(winmm.waveOutGetNumDevs()):
        device = Device()
        require(winmm.waveOutGetDevCapsW(index, ctypes.byref(device), ctypes.sizeof(device)))
        if wanted.search(device.name):
            break
    else:
        raise RuntimeError(f"Audio output matching {name!r} is missing")
    with wave.open(filename, "rb") as source:
        frames = ctypes.create_string_buffer(source.readframes(source.getnframes()))
        channels, width, rate, count, *_ = source.getparams()
    alignment = channels*width
    format = Format(1, channels, rate, rate*alignment, alignment, width*8, 0)
    require(winmm.waveOutOpen(ctypes.byref(handle), index, ctypes.byref(format), 0, 0, 0))
    header = Header(ctypes.addressof(frames), count*alignment)
    try:
        require(winmm.waveOutPrepareHeader(handle, ctypes.byref(header), ctypes.sizeof(header)))
        try:
            start = round(time.time()*1000)
            require(winmm.waveOutWrite(handle, ctypes.byref(header), ctypes.sizeof(header)))
            deadline = time.monotonic()+7
            while not header.flags & 1 and time.monotonic() < deadline:
                time.sleep(.005)
            if not header.flags & 1:
                raise TimeoutError("Physical driver audio did not finish")
            end = round(time.time()*1000)
        finally:
            require(winmm.waveOutReset(handle))
            require(winmm.waveOutUnprepareHeader(handle, ctypes.byref(header), ctypes.sizeof(header)))
    finally:
        require(winmm.waveOutClose(handle))
    print(json.dumps({"start": start, "end": end, "output": device.name}, ensure_ascii=True))


if __name__ == "__main__":
    main(*sys.argv[1:])
