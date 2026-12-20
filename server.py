#!/usr/bin/env python3
"""KeyDeck - turn an Android phone (or browser) into a full keyboard + touchpad.

Architecture:
  Phone (native app or browser) --WebSocket text frames (JSON)--> server.py
      --> /dev/uinput virtual keyboard "KeyDeck Keyboard"
      --> /dev/uinput virtual mouse    "KeyDeck Mouse"

Protocol (JSON text messages, one per WebSocket frame; JSON lines over BT):
  {"t":"k","c":<linux key code>,"d":1|0}     key down / up
  {"t":"m","x":<dx>,"y":<dy>}                 relative mouse move
  {"t":"b","k":"l"|"r"|"m","d":1|0}           mouse button down / up
  {"t":"w","y":<steps>}                       vertical wheel (positive = up)
  {"t":"p","x":0..1,"y":0..1,"d":1|0}         absolute pointer + left button (touch on stream)
  {"t":"s","on":1|0}                          start / stop PC screen frames
  {"t":"au","on":1|0}                         start / stop PC audio stream
  {"t":"ao","phone":1|0}                      route laptop audio to the phone only (1) or normal (0)
  {"t":"v","w":<px>,"h":<px>}                 fit PC display aspect to the phone (0,0 = restore)
  {"t":"g","m":<mask>,"x":-1..1,"y":-1..1}   gamepad buttons + left stick (Gamepad mode)
  {"t":"reset"}                               release everything

Server -> phone messages:
  {"t":"f","w":<px>,"h":<px>,"d":"<base64 jpeg>"}   screen frame
  {"t":"a","r":<hz>,"d":"<base64 pcm16le mono>"}   audio chunk

Standard library only (optional OpenCV for the pairing QR code).
"""

import argparse
import atexit
import base64
import hashlib
import html
import http.server
import json
import os
import re
import shutil
import signal
import socket
import struct
import subprocess
import sys
import threading
import time

try:  # Linux only (uinput ioctls); absent on Windows
    import fcntl
except ImportError:  # pragma: no cover - non-Unix platforms
    fcntl = None

# ---------------------------------------------------------------------------
# Linux input / uinput constants (see /usr/include/linux/uinput.h)
# ---------------------------------------------------------------------------

EV_SYN = 0x00
EV_KEY = 0x01
EV_REL = 0x02
EV_ABS = 0x03
SYN_REPORT = 0x00

REL_X = 0x00
REL_Y = 0x01
REL_HWHEEL = 0x06
REL_WHEEL = 0x08

ABS_X = 0x00
ABS_Y = 0x01
ABS_Z = 0x02
ABS_RX = 0x03
ABS_RY = 0x04
ABS_RZ = 0x05
ABS_HAT0X = 0x10
ABS_HAT0Y = 0x11

BTN_LEFT = 0x110
BTN_RIGHT = 0x111
BTN_MIDDLE = 0x112

BUTTON_CODES = {"l": BTN_LEFT, "r": BTN_RIGHT, "m": BTN_MIDDLE}

# Virtual gamepad (Gamepad mode, same layout as MHFU Pad).
BTN_A = 0x130
BTN_B = 0x131
BTN_X = 0x133
BTN_Y = 0x134
BTN_TL = 0x136
BTN_TR = 0x137
BTN_SELECT = 0x13A
BTN_START = 0x13B
BTN_MODE = 0x13C
BTN_THUMBL = 0x13D
BTN_THUMBR = 0x13E

# Button order in the RetroArch udev autoconfig profile (KeyDeck Gamepad.cfg).
GAMEPAD_KEYS = [
    BTN_A, BTN_B, BTN_X, BTN_Y, BTN_TL, BTN_TR,
    BTN_SELECT, BTN_START, BTN_MODE, BTN_THUMBL, BTN_THUMBR,
]
# (code, minimum, maximum)
GAMEPAD_AXES = [
    (ABS_X, -32768, 32767),
    (ABS_Y, -32768, 32767),
    (ABS_Z, 0, 255),
    (ABS_RX, -32768, 32767),
    (ABS_RY, -32768, 32767),
    (ABS_RZ, 0, 255),
    (ABS_HAT0X, -1, 1),
    (ABS_HAT0Y, -1, 1),
]
GAMEPAD_BUTTON_MAP = [
    (1 << 0, BTN_Y),       # Triangle
    (1 << 1, BTN_B),       # Circle
    (1 << 2, BTN_A),       # Cross
    (1 << 3, BTN_X),       # Square
    (1 << 4, BTN_TL),      # L
    (1 << 5, BTN_TR),      # R
    (1 << 6, BTN_SELECT),  # Select
    (1 << 7, BTN_START),   # Start
]
GAMEPAD_BIT_UP = 1 << 8
GAMEPAD_BIT_DOWN = 1 << 9
GAMEPAD_BIT_LEFT = 1 << 10
GAMEPAD_BIT_RIGHT = 1 << 11
GAMEPAD_BIT_FAST_FORWARD = 1 << 12

# Linux key codes used by the on-screen keyboard.
KEY_ESC = 1
KEY_1 = 2
KEY_0 = 11
KEY_MINUS = 12
KEY_EQUAL = 13
KEY_BACKSPACE = 14
KEY_TAB = 15
KEY_Q = 16
KEY_P = 25
KEY_LEFTBRACE = 26
KEY_RIGHTBRACE = 27
KEY_ENTER = 28
KEY_LEFTCTRL = 29
KEY_A = 30
KEY_L = 38
KEY_SEMICOLON = 39
KEY_APOSTROPHE = 40
KEY_GRAVE = 41
KEY_LEFTSHIFT = 42
KEY_BACKSLASH = 43
KEY_Z = 44
KEY_M = 50
KEY_COMMA = 51
KEY_DOT = 52
KEY_SLASH = 53
KEY_RIGHTSHIFT = 54
KEY_LEFTALT = 56
KEY_SPACE = 57
KEY_CAPSLOCK = 58
KEY_F1 = 59
KEY_F10 = 68
KEY_F11 = 87
KEY_F12 = 88
KEY_RIGHTCTRL = 97
KEY_RIGHTALT = 100
KEY_HOME = 102
KEY_UP = 103
KEY_PAGEUP = 104
KEY_LEFT = 105
KEY_RIGHT = 106
KEY_END = 107
KEY_DOWN = 108
KEY_PAGEDOWN = 109
KEY_INSERT = 110
KEY_DELETE = 111
KEY_LEFTMETA = 125
KEY_RIGHTMETA = 126

KEY_CODES = list(range(KEY_ESC, KEY_F10 + 1)) + [
    KEY_F11, KEY_F12, KEY_RIGHTCTRL, KEY_RIGHTALT,
    KEY_HOME, KEY_UP, KEY_PAGEUP, KEY_LEFT, KEY_RIGHT, KEY_END,
    KEY_DOWN, KEY_PAGEDOWN, KEY_INSERT, KEY_DELETE,
    KEY_LEFTMETA, KEY_RIGHTMETA,
]
KEY_CODES = sorted(set(KEY_CODES))


def _ioc(direction, type_char, nr, size):
    return (direction << 30) | (size << 16) | (ord(type_char) << 8) | nr


def _io(type_char, nr):
    return _ioc(0, type_char, nr, 0)


def _iow(type_char, nr, size):
    return _ioc(1, type_char, nr, size)


UINPUT_SETUP_STRUCT = struct.Struct("@HHHH80sI")
UINPUT_ABS_SETUP_STRUCT = struct.Struct("@H2xiiiiii")
INPUT_EVENT_STRUCT = struct.Struct("@llHHi")
if sys.platform.startswith("linux"):
    # Kernel struct layouts; only meaningful on Linux (long is 4 bytes on Windows).
    assert UINPUT_SETUP_STRUCT.size == 92
    assert UINPUT_ABS_SETUP_STRUCT.size == 28
    assert INPUT_EVENT_STRUCT.size == 24

UI_DEV_CREATE = _io("U", 1)
UI_DEV_DESTROY = _io("U", 2)
UI_DEV_SETUP = _iow("U", 3, UINPUT_SETUP_STRUCT.size)
UI_ABS_SETUP = _iow("U", 4, UINPUT_ABS_SETUP_STRUCT.size)
UI_SET_EVBIT = _iow("U", 100, 4)
UI_SET_KEYBIT = _iow("U", 101, 4)
UI_SET_RELBIT = _iow("U", 102, 4)
UI_SET_ABSBIT = _iow("U", 103, 4)
UI_SET_PROPBIT = _iow("U", 110, 4)

INPUT_PROP_POINTER = 0x00

BUS_USB = 0x0003
VENDOR_ID = 0x1D6B
KEYBOARD_PRODUCT_ID = 0x4B44  # "KD"
MOUSE_PRODUCT_ID = 0x4D44     # "MD"
TOUCH_PRODUCT_ID = 0x5444     # "TD"
GAMEPAD_PRODUCT_ID = 0x4744   # "GD"
VERSION = 0x0100

# Optional OpenCV is used only for the pairing QR code.
_qr_import_error = None
try:
    import cv2 as _cv2
    import numpy as _np
except Exception as exc:  # pragma: no cover - optional dependency
    _cv2 = None
    _np = None
    _qr_import_error = str(exc)


# ---------------------------------------------------------------------------
# Input backends for Windows and macOS (Linux uses /dev/uinput below)
# ---------------------------------------------------------------------------

# Linux key code -> Windows virtual-key code
VK_BY_KEYCODE = {
    KEY_ESC: 0x1B, KEY_1: 0x31, 3: 0x32, 4: 0x33, 5: 0x34, 6: 0x35, 7: 0x36,
    8: 0x37, 9: 0x38, 10: 0x39, KEY_0: 0x30, KEY_MINUS: 0xBD, KEY_EQUAL: 0xBB,
    KEY_BACKSPACE: 0x08, KEY_TAB: 0x09,
    KEY_Q: 0x51, 17: 0x57, 18: 0x45, 19: 0x52, 20: 0x54, 21: 0x59, 22: 0x55,
    23: 0x49, 24: 0x4F, KEY_P: 0x50,
    KEY_LEFTBRACE: 0xDB, KEY_RIGHTBRACE: 0xDD, KEY_ENTER: 0x0D, KEY_LEFTCTRL: 0xA2,
    55: 0x6A,
    KEY_A: 0x41, 31: 0x53, 32: 0x44, 33: 0x46, 34: 0x47, 35: 0x48, 36: 0x4A,
    37: 0x4B, KEY_L: 0x4C,
    KEY_SEMICOLON: 0xBA, KEY_APOSTROPHE: 0xDE, KEY_GRAVE: 0xC0, KEY_LEFTSHIFT: 0xA0,
    KEY_BACKSLASH: 0xDC, KEY_Z: 0x5A, 45: 0x58, 46: 0x43, 47: 0x56, 48: 0x42, 49: 0x4E,
    KEY_M: 0x4D,
    KEY_COMMA: 0xBC, KEY_DOT: 0xBE, KEY_SLASH: 0xBF, KEY_RIGHTSHIFT: 0xA1,
    KEY_LEFTALT: 0xA4, KEY_SPACE: 0x20, KEY_CAPSLOCK: 0x14,
    59: 0x70, 60: 0x71, 61: 0x72, 62: 0x73, 63: 0x74, 64: 0x75, 65: 0x76, 66: 0x77,
    67: 0x78, 68: 0x79, KEY_F11: 0x7A, KEY_F12: 0x7B, KEY_RIGHTCTRL: 0xA3,
    KEY_RIGHTALT: 0xA5,
    KEY_HOME: 0x24, KEY_UP: 0x26, KEY_PAGEUP: 0x21, KEY_LEFT: 0x25, KEY_RIGHT: 0x27,
    KEY_END: 0x23, KEY_DOWN: 0x28, KEY_PAGEDOWN: 0x22, KEY_INSERT: 0x2D, KEY_DELETE: 0x2E,
    KEY_LEFTMETA: 0x5B, KEY_RIGHTMETA: 0x5C,
}

# Linux key code -> macOS virtual key code (ANSI layout)
MAC_KEYCODE_BY_LINUX = {
    KEY_A: 0, 31: 1, 32: 2, 33: 3, 35: 4, 34: 5, KEY_Z: 6, 45: 7, 46: 8, 47: 9, 48: 11,
    KEY_Q: 12, 17: 13, 18: 14, 19: 15, 20: 17, 21: 16, 22: 32, 23: 34, 24: 31, 25: 35,
    KEY_1: 18, 3: 19, 4: 20, 5: 21, 7: 22, 6: 23, KEY_EQUAL: 24, 9: 25, 8: 26,
    KEY_MINUS: 27, 10: 28, KEY_0: 29, KEY_RIGHTBRACE: 30,
    KEY_LEFTBRACE: 33, 55: 67,
    36: 38, 37: 40, KEY_L: 37, KEY_SEMICOLON: 41, KEY_APOSTROPHE: 39,
    KEY_BACKSLASH: 42, KEY_COMMA: 43, KEY_SLASH: 44, 49: 45, KEY_M: 46, KEY_DOT: 47,
    KEY_GRAVE: 50, KEY_ENTER: 36, KEY_TAB: 48, KEY_SPACE: 49, KEY_BACKSPACE: 51,
    KEY_ESC: 53, KEY_LEFTMETA: 55, KEY_RIGHTSHIFT: 60, KEY_RIGHTALT: 61,
    KEY_LEFTSHIFT: 56, KEY_CAPSLOCK: 57, KEY_LEFTALT: 58, KEY_LEFTCTRL: 59,
    KEY_RIGHTCTRL: 62,
    59: 122, 60: 120, 61: 99, 62: 118, 63: 96, 64: 97, 65: 98, 66: 100, 67: 101,
    68: 109, KEY_F11: 103, KEY_F12: 111,
    KEY_HOME: 115, KEY_PAGEUP: 116, KEY_DELETE: 117, KEY_END: 119, KEY_PAGEDOWN: 121,
    KEY_LEFT: 123, KEY_RIGHT: 124, KEY_DOWN: 125, KEY_UP: 126, KEY_INSERT: 114,
    KEY_RIGHTMETA: 54,
}


class _WindowsInput:
    """Windows input through user32.SendInput (relative + absolute mouse)."""

    def __init__(self):
        import ctypes
        from ctypes import wintypes

        ulong_ptr = ctypes.c_ulonglong if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_ulong

        class MOUSEINPUT(ctypes.Structure):
            _fields_ = [
                ("dx", wintypes.LONG), ("dy", wintypes.LONG),
                ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
                ("time", wintypes.DWORD), ("dwExtraInfo", ulong_ptr),
            ]

        class KEYBDINPUT(ctypes.Structure):
            _fields_ = [
                ("wVk", wintypes.WORD), ("wScan", wintypes.WORD),
                ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD),
                ("dwExtraInfo", ulong_ptr),
            ]

        class INPUTUNION(ctypes.Union):
            _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT)]

        class INPUT(ctypes.Structure):
            _fields_ = [("type", wintypes.DWORD), ("union", INPUTUNION)]

        self.ctypes = ctypes
        self.INPUT = INPUT
        self.user32 = ctypes.windll.user32
        self.keys_down = set()
        self.buttons_down = set()

    INPUT_MOUSE = 0
    INPUT_KEYBOARD = 1
    KEYEVENTF_KEYUP = 0x0002
    MOUSEEVENTF_MOVE = 0x0001
    MOUSEEVENTF_LEFTDOWN = 0x0002
    MOUSEEVENTF_LEFTUP = 0x0004
    MOUSEEVENTF_RIGHTDOWN = 0x0008
    MOUSEEVENTF_RIGHTUP = 0x0010
    MOUSEEVENTF_MIDDLEDOWN = 0x0020
    MOUSEEVENTF_MIDDLEUP = 0x0040
    MOUSEEVENTF_WHEEL = 0x0800
    MOUSEEVENTF_ABSOLUTE = 0x8000

    BUTTON_FLAGS = {
        ("l", True): MOUSEEVENTF_LEFTDOWN, ("l", False): MOUSEEVENTF_LEFTUP,
        ("r", True): MOUSEEVENTF_RIGHTDOWN, ("r", False): MOUSEEVENTF_RIGHTUP,
        ("m", True): MOUSEEVENTF_MIDDLEDOWN, ("m", False): MOUSEEVENTF_MIDDLEUP,
    }

    def _send_mouse(self, flags, dx=0, dy=0, data=0):
        ctypes = self.ctypes
        inp = self.INPUT()
        inp.type = self.INPUT_MOUSE
        inp.union.mi.dx = int(dx)
        inp.union.mi.dy = int(dy)
        inp.union.mi.mouseData = int(data) & 0xFFFFFFFF
        inp.union.mi.dwFlags = flags
        self.user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(inp))

    def _send_key(self, vk, down):
        ctypes = self.ctypes
        inp = self.INPUT()
        inp.type = self.INPUT_KEYBOARD
        inp.union.ki.wVk = vk
        inp.union.ki.wScan = 0
        inp.union.ki.dwFlags = 0 if down else self.KEYEVENTF_KEYUP
        self.user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(inp))

    def key(self, code, down):
        vk = VK_BY_KEYCODE.get(code)
        if vk is None:
            return
        self._send_key(vk, down)
        if down:
            self.keys_down.add(vk)
        else:
            self.keys_down.discard(vk)

    def move(self, dx, dy):
        if dx == 0 and dy == 0:
            return
        self._send_mouse(self.MOUSEEVENTF_MOVE, dx, dy)

    def button(self, name, down):
        flags = self.BUTTON_FLAGS.get((name, bool(down)))
        if flags is None:
            return
        self._send_mouse(flags)
        if down:
            self.buttons_down.add(name)
        else:
            self.buttons_down.discard(name)

    def pointer(self, x, y, down=None):
        flags = self.MOUSEEVENTF_MOVE | self.MOUSEEVENTF_ABSOLUTE
        if down is True:
            flags |= self.MOUSEEVENTF_LEFTDOWN
        elif down is False:
            flags |= self.MOUSEEVENTF_LEFTUP
        self._send_mouse(flags, round(x * 65535), round(y * 65535))

    def wheel(self, steps):
        self._send_mouse(self.MOUSEEVENTF_WHEEL, 0, 0, steps * 120)

    def release_all(self):
        for vk in list(self.keys_down):
            self._send_key(vk, False)
        self.keys_down.clear()
        for name in list(self.buttons_down):
            flags = self.BUTTON_FLAGS.get((name, False))
            if flags:
                self._send_mouse(flags)
        self.buttons_down.clear()

    def close(self):
        self.release_all()


class _MacInput:
    """macOS input through CoreGraphics events (needs Accessibility permission)."""

    def __init__(self):
        import ctypes

        class CGPoint(ctypes.Structure):
            _fields_ = [("x", ctypes.c_double), ("y", ctypes.c_double)]

        cg = ctypes.cdll.LoadLibrary(
            "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics")
        cf = ctypes.cdll.LoadLibrary(
            "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")
        cg.CGEventCreate.restype = ctypes.c_void_p
        cg.CGEventCreate.argtypes = [ctypes.c_void_p]
        cg.CGEventCreateMouseEvent.restype = ctypes.c_void_p
        cg.CGEventCreateMouseEvent.argtypes = [
            ctypes.c_void_p, ctypes.c_uint32, CGPoint, ctypes.c_uint32]
        cg.CGEventCreateKeyboardEvent.restype = ctypes.c_void_p
        cg.CGEventCreateKeyboardEvent.argtypes = [
            ctypes.c_void_p, ctypes.c_uint16, ctypes.c_bool]
        cg.CGEventPost.argtypes = [ctypes.c_uint32, ctypes.c_void_p]
        cg.CGEventGetLocation.restype = CGPoint
        cg.CGEventGetLocation.argtypes = [ctypes.c_void_p]
        cg.CGWarpMouseCursorPosition.restype = ctypes.c_int
        cg.CGWarpMouseCursorPosition.argtypes = [CGPoint]
        cg.CGEventCreateScrollWheelEvent.restype = ctypes.c_void_p
        cg.CGEventCreateScrollWheelEvent.argtypes = [
            ctypes.c_void_p, ctypes.c_uint32, ctypes.c_uint32, ctypes.c_int32]
        cg.CGMainDisplayID.restype = ctypes.c_uint32
        cg.CGDisplayPixelsWide.restype = ctypes.c_size_t
        cg.CGDisplayPixelsWide.argtypes = [ctypes.c_uint32]
        cg.CGDisplayPixelsHigh.restype = ctypes.c_size_t
        cg.CGDisplayPixelsHigh.argtypes = [ctypes.c_uint32]
        cf.CFRelease.argtypes = [ctypes.c_void_p]

        self.ctypes = ctypes
        self.cg = cg
        self.cf = cf
        self.CGPoint = CGPoint
        display = cg.CGMainDisplayID()
        self.screen_w = max(1, int(cg.CGDisplayPixelsWide(display)))
        self.screen_h = max(1, int(cg.CGDisplayPixelsHigh(display)))
        self.keys_down = set()
        self.buttons_down = set()
        self.left_down = False

    def _post(self, event):
        self.cg.CGEventPost(0, event)
        self.cf.CFRelease(event)

    def _mouse_event(self, event_type, x, y, button=0):
        event = self.cg.CGEventCreateMouseEvent(
            None, event_type, self.CGPoint(float(x), float(y)), button)
        if event:
            self._post(event)

    def _current_pos(self):
        event = self.cg.CGEventCreate(None)
        if not event:
            return 0.0, 0.0
        point = self.cg.CGEventGetLocation(event)
        self.cf.CFRelease(event)
        return float(point.x), float(point.y)

    def key(self, code, down):
        keycode = MAC_KEYCODE_BY_LINUX.get(code)
        if keycode is None:
            return
        event = self.cg.CGEventCreateKeyboardEvent(None, keycode, bool(down))
        if event:
            self._post(event)
        if down:
            self.keys_down.add(keycode)
        else:
            self.keys_down.discard(keycode)

    def move(self, dx, dy):
        if dx == 0 and dy == 0:
            return
        x, y = self._current_pos()
        x += dx
        y += dy
        event_type = 6 if self.left_down else 5  # dragged / mouse moved
        self._mouse_event(event_type, x, y)

    def button(self, name, down):
        x, y = self._current_pos()
        if name == "l":
            self._mouse_event(1 if down else 2, x, y, 0)
            self.left_down = bool(down)
        elif name == "r":
            self._mouse_event(3 if down else 4, x, y, 1)
        elif name == "m":
            self._mouse_event(25 if down else 26, x, y, 2)
        else:
            return
        if down:
            self.buttons_down.add(name)
        else:
            self.buttons_down.discard(name)

    def pointer(self, x, y, down=None):
        px = x * (self.screen_w - 1)
        py = y * (self.screen_h - 1)
        self.cg.CGWarpMouseCursorPosition(self.CGPoint(px, py))
        if down is True:
            self._mouse_event(1, px, py, 0)
            self.left_down = True
        elif down is False:
            self._mouse_event(2, px, py, 0)
            self.left_down = False
        else:
            self._mouse_event(5, px, py, 0)

    def wheel(self, steps):
        if steps == 0:
            return
        event = self.cg.CGEventCreateScrollWheelEvent(None, 1, 1, int(steps))
        if event:
            self._post(event)

    def release_all(self):
        x, y = self._current_pos()
        for keycode in list(self.keys_down):
            event = self.cg.CGEventCreateKeyboardEvent(None, keycode, False)
            if event:
                self._post(event)
        self.keys_down.clear()
        if self.left_down:
            self._mouse_event(2, x, y, 0)
            self.left_down = False
        for name in list(self.buttons_down):
            if name == "r":
                self._mouse_event(4, x, y, 1)
            elif name == "m":
                self._mouse_event(26, x, y, 2)
        self.buttons_down.clear()

    def close(self):
        self.release_all()


def _create_foreign_input():
    if os.name == "nt":
        return _WindowsInput()
    if sys.platform == "darwin":
        return _MacInput()
    raise RuntimeError(f"Unsupported platform: {sys.platform}")


# ---------------------------------------------------------------------------
# Virtual input devices
# ---------------------------------------------------------------------------

class DeckInput:
    KEYBOARD_NAME = "KeyDeck Keyboard"
    MOUSE_NAME = "KeyDeck Mouse"
    TOUCH_NAME = "KeyDeck Touch"
    GAMEPAD_NAME = "KeyDeck Gamepad"

    def __init__(self, dry_run=False):
        self.dry_run = dry_run
        self.lock = threading.Lock()
        self.kb_fd = None
        self.mouse_fd = None
        self.touch_fd = None
        self.gamepad_fd = None
        self.gamepad_prev_keys = {code: 0 for code in GAMEPAD_KEYS}
        self.gamepad_prev_axes = {code: 0 for code, _, _ in GAMEPAD_AXES}
        self.gamepad_prev_ff = False
        self.pointer_down = False
        self.keys_down = set()
        self.buttons_down = set()
        self.backend = None

        if dry_run:
            return

        if not sys.platform.startswith("linux"):
            try:
                self.backend = _create_foreign_input()
            except Exception as exc:
                raise SystemExit(
                    f"Cannot start virtual input on this system: {exc}\n"
                    "On macOS allow Accessibility for your terminal/Python."
                )
            return

        try:
            kb_fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
        except PermissionError:
            raise SystemExit(
                "Cannot open /dev/uinput.\n"
                "Run once (then log out and back in):\n"
                "  sudo usermod -aG input \"$USER\"\n"
                "or install a udev rule granting access to /dev/uinput."
            )
        try:
            self._setup_keyboard(kb_fd)
            mouse_fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
            try:
                self._setup_mouse(mouse_fd)
            except Exception:
                os.close(mouse_fd)
                raise
            self.kb_fd = kb_fd
            self.mouse_fd = mouse_fd
        except Exception:
            try:
                fcntl.ioctl(kb_fd, UI_DEV_DESTROY)
            except OSError:
                pass
            try:
                os.close(kb_fd)
            except OSError:
                pass
            raise
        # Absolute pointer used by the touch input on the streamed screen.
        # Optional: relative mouse and keyboard still work when it fails.
        touch_fd = None
        try:
            touch_fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
            self._setup_touch(touch_fd)
        except Exception as exc:
            print(f"[deck] touch device not created: {exc}", file=sys.stderr)
            if touch_fd is not None:
                try:
                    os.close(touch_fd)
                except OSError:
                    pass
            touch_fd = None
        self.touch_fd = touch_fd
        # Virtual gamepad for Gamepad mode (MHFU Pad layout). Optional.
        gamepad_fd = None
        try:
            gamepad_fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
            self._setup_gamepad(gamepad_fd)
        except Exception as exc:
            print(f"[deck] gamepad device not created: {exc}", file=sys.stderr)
            if gamepad_fd is not None:
                try:
                    os.close(gamepad_fd)
                except OSError:
                    pass
            gamepad_fd = None
        self.gamepad_fd = gamepad_fd
        # Give udev / X time to notice the new devices.
        time.sleep(0.3)

    def _setup_keyboard(self, fd):
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
        for code in KEY_CODES:
            fcntl.ioctl(fd, UI_SET_KEYBIT, code)
        setup = UINPUT_SETUP_STRUCT.pack(
            BUS_USB, VENDOR_ID, KEYBOARD_PRODUCT_ID, VERSION,
            self.KEYBOARD_NAME.encode(), 0,
        )
        fcntl.ioctl(fd, UI_DEV_SETUP, setup)
        fcntl.ioctl(fd, UI_DEV_CREATE)

    def _setup_mouse(self, fd):
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_REL)
        for code in BUTTON_CODES.values():
            fcntl.ioctl(fd, UI_SET_KEYBIT, code)
        for code in (REL_X, REL_Y, REL_WHEEL, REL_HWHEEL):
            fcntl.ioctl(fd, UI_SET_RELBIT, code)
        setup = UINPUT_SETUP_STRUCT.pack(
            BUS_USB, VENDOR_ID, MOUSE_PRODUCT_ID, VERSION,
            self.MOUSE_NAME.encode(), 0,
        )
        fcntl.ioctl(fd, UI_DEV_SETUP, setup)
        fcntl.ioctl(fd, UI_DEV_CREATE)

    def _setup_touch(self, fd):
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_ABS)
        fcntl.ioctl(fd, UI_SET_KEYBIT, BTN_LEFT)
        fcntl.ioctl(fd, UI_SET_ABSBIT, ABS_X)
        fcntl.ioctl(fd, UI_SET_ABSBIT, ABS_Y)
        for code in (ABS_X, ABS_Y):
            info = UINPUT_ABS_SETUP_STRUCT.pack(code, 0, 0, 32767, 0, 0, 0)
            fcntl.ioctl(fd, UI_ABS_SETUP, info)
        try:
            fcntl.ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_POINTER)
        except OSError:
            pass
        setup = UINPUT_SETUP_STRUCT.pack(
            BUS_USB, VENDOR_ID, TOUCH_PRODUCT_ID, VERSION,
            self.TOUCH_NAME.encode(), 0,
        )
        fcntl.ioctl(fd, UI_DEV_SETUP, setup)
        fcntl.ioctl(fd, UI_DEV_CREATE)

    def _setup_gamepad(self, fd):
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_KEY)
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_ABS)
        for code in GAMEPAD_KEYS:
            fcntl.ioctl(fd, UI_SET_KEYBIT, code)
        for code, minimum, maximum in GAMEPAD_AXES:
            fcntl.ioctl(fd, UI_SET_ABSBIT, code)
            info = UINPUT_ABS_SETUP_STRUCT.pack(code, 0, minimum, maximum, 0, 0, 0)
            fcntl.ioctl(fd, UI_ABS_SETUP, info)
        setup = UINPUT_SETUP_STRUCT.pack(
            BUS_USB, VENDOR_ID, GAMEPAD_PRODUCT_ID, VERSION,
            self.GAMEPAD_NAME.encode(), 0,
        )
        fcntl.ioctl(fd, UI_DEV_SETUP, setup)
        fcntl.ioctl(fd, UI_DEV_CREATE)

    @staticmethod
    def _pack(fd, events):
        chunks = [
            INPUT_EVENT_STRUCT.pack(0, 0, ev_type, code, value)
            for ev_type, code, value in events
        ]
        chunks.append(INPUT_EVENT_STRUCT.pack(0, 0, EV_SYN, SYN_REPORT, 0))
        os.write(fd, b"".join(chunks))

    def key(self, code, down):
        if self.backend is not None:
            self.backend.key(code, down)
            return
        if code not in KEY_CODES:
            return
        with self.lock:
            if down:
                self.keys_down.add(code)
            else:
                if code not in self.keys_down:
                    return
                self.keys_down.discard(code)
            if self.kb_fd is not None:
                try:
                    self._pack(self.kb_fd, [(EV_KEY, code, 1 if down else 0)])
                except OSError as exc:
                    print(f"[deck] keyboard write failed: {exc}", file=sys.stderr)

    def move(self, dx, dy):
        dx = max(-32767, min(32767, int(dx)))
        dy = max(-32767, min(32767, int(dy)))
        if dx == 0 and dy == 0:
            return
        if self.dry_run:
            return
        if self.backend is not None:
            self.backend.move(dx, dy)
            return
        events = []
        if dx:
            events.append((EV_REL, REL_X, dx))
        if dy:
            events.append((EV_REL, REL_Y, dy))
        with self.lock:
            if self.mouse_fd is None:
                return
            try:
                self._pack(self.mouse_fd, events)
            except OSError as exc:
                print(f"[deck] mouse write failed: {exc}", file=sys.stderr)

    def button(self, name, down):
        if self.backend is not None:
            if name in BUTTON_CODES:
                self.backend.button(name, bool(down))
            return
        code = BUTTON_CODES.get(name)
        if code is None:
            return
        with self.lock:
            if down:
                self.buttons_down.add(code)
            else:
                if code not in self.buttons_down:
                    return
                self.buttons_down.discard(code)
            if self.mouse_fd is None:
                return
            try:
                self._pack(self.mouse_fd, [(EV_KEY, code, 1 if down else 0)])
            except OSError as exc:
                print(f"[deck] mouse write failed: {exc}", file=sys.stderr)

    def pointer(self, x, y, down=None):
        """Move the absolute pointer to (x, y) in 0..1 screen coordinates."""
        try:
            nx = max(0.0, min(1.0, float(x)))
            ny = max(0.0, min(1.0, float(y)))
        except (TypeError, ValueError):
            return
        if self.dry_run:
            return
        if self.backend is not None:
            self.backend.pointer(nx, ny, down)
            return
        with self.lock:
            if self.touch_fd is None:
                return
            events = [
                (EV_ABS, ABS_X, round(nx * 32767)),
                (EV_ABS, ABS_Y, round(ny * 32767)),
            ]
            if down is not None:
                state = bool(down)
                events.append((EV_KEY, BTN_LEFT, 1 if state else 0))
                self.pointer_down = state
            try:
                self._pack(self.touch_fd, events)
            except OSError as exc:
                print(f"[deck] touch write failed: {exc}", file=sys.stderr)

    def wheel(self, steps):
        steps = max(-50, min(50, int(steps)))
        if steps == 0 or self.dry_run:
            return
        if self.backend is not None:
            self.backend.wheel(steps)
            return
        with self.lock:
            if self.mouse_fd is None:
                return
            try:
                self._pack(self.mouse_fd, [(EV_REL, REL_WHEEL, steps)])
            except OSError as exc:
                print(f"[deck] mouse write failed: {exc}", file=sys.stderr)

    def gamepad(self, mask, axis_x, axis_y):
        """Virtual gamepad state: button bitmask + left stick (-1..1 -> -32768..32767)."""
        try:
            mask = int(mask) & 0x1FFF
            axis_x = max(-32768.0, min(32767.0, float(axis_x) * 32767.0))
            axis_y = max(-32768.0, min(32767.0, float(axis_y) * 32767.0))
        except (TypeError, ValueError):
            return
        if self.dry_run:
            return
        if self.backend is not None:
            return
        fast_forward = bool(mask & GAMEPAD_BIT_FAST_FORWARD)
        with self.lock:
            if self.gamepad_fd is not None:
                events = []
                for bit, code in GAMEPAD_BUTTON_MAP:
                    value = 1 if (mask & bit) else 0
                    if self.gamepad_prev_keys[code] != value:
                        self.gamepad_prev_keys[code] = value
                        events.append((EV_KEY, code, value))
                up = bool(mask & GAMEPAD_BIT_UP)
                down = bool(mask & GAMEPAD_BIT_DOWN)
                left = bool(mask & GAMEPAD_BIT_LEFT)
                right = bool(mask & GAMEPAD_BIT_RIGHT)
                targets = {
                    ABS_X: round(axis_x),
                    ABS_Y: round(axis_y),
                    ABS_Z: 0,
                    ABS_RX: 0,
                    ABS_RY: 0,
                    ABS_RZ: 0,
                    ABS_HAT0X: (1 if right else 0) - (1 if left else 0),
                    ABS_HAT0Y: (1 if down else 0) - (1 if up else 0),
                }
                for code, value in targets.items():
                    if self.gamepad_prev_axes[code] != value:
                        self.gamepad_prev_axes[code] = value
                        events.append((EV_ABS, code, value))
                try:
                    self._pack(self.gamepad_fd, events)
                except OSError as exc:
                    print(f"[deck] gamepad write failed: {exc}", file=sys.stderr)
            ff_changed = self.gamepad_prev_ff != fast_forward
            self.gamepad_prev_ff = fast_forward
        if ff_changed:
            # Fast-forward = hold Space on the KeyDeck Keyboard device.
            self.key(KEY_SPACE, fast_forward)

    def release_all(self):
        if self.backend is not None:
            self.backend.release_all()
            return
        self.gamepad(0, 0.0, 0.0)
        with self.lock:
            keys = sorted(self.keys_down)
            buttons = sorted(self.buttons_down, reverse=True)
        for code in keys:
            self.key(code, False)
        for code in buttons:
            name = next((n for n, c in BUTTON_CODES.items() if c == code), None)
            if name:
                self.button(name, False)
        if self.pointer_down:
            with self.lock:
                self.pointer_down = False
                if self.touch_fd is not None:
                    try:
                        self._pack(self.touch_fd, [(EV_KEY, BTN_LEFT, 0)])
                    except OSError:
                        pass

    def close(self):
        if self.backend is not None:
            try:
                self.backend.close()
            except Exception:
                pass
            self.backend = None
            return
        self.release_all()
        for attr in ("gamepad_fd", "touch_fd", "mouse_fd", "kb_fd"):
            fd = getattr(self, attr)
            if fd is None:
                continue
            setattr(self, attr, None)
            try:
                fcntl.ioctl(fd, UI_DEV_DESTROY)
            except OSError:
                pass
            try:
                os.close(fd)
            except OSError:
                pass


# ---------------------------------------------------------------------------
# Minimal WebSocket (RFC 6455) on top of http.server
# ---------------------------------------------------------------------------

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MAX_FRAME_LEN = 8192


def _recv_exact(rfile, size):
    data = b""
    while len(data) < size:
        chunk = rfile.read(size - len(data))
        if not chunk:
            return None
        data += chunk
    return data


def recv_ws_frame(rfile):
    header = _recv_exact(rfile, 2)
    if header is None:
        return None, None
    opcode = header[0] & 0x0F
    masked = bool(header[1] & 0x80)
    length = header[1] & 0x7F
    if length == 126:
        ext = _recv_exact(rfile, 2)
        if ext is None:
            return None, None
        length = struct.unpack("!H", ext)[0]
    elif length == 127:
        ext = _recv_exact(rfile, 8)
        if ext is None:
            return None, None
        length = struct.unpack("!Q", ext)[0]
    if length > MAX_FRAME_LEN:
        return None, None
    mask_key = b"\x00\x00\x00\x00"
    if masked:
        mask_key = _recv_exact(rfile, 4)
        if mask_key is None:
            return None, None
    payload = _recv_exact(rfile, length) if length else b""
    if payload is None:
        return None, None
    if masked:
        payload = bytes(b ^ mask_key[i % 4] for i, b in enumerate(payload))
    return opcode, payload


def send_ws_frame(sock, opcode, payload=b""):
    header = bytearray([0x80 | opcode])
    length = len(payload)
    if length < 126:
        header.append(length)
    elif length < 65536:
        header.append(126)
        header += struct.pack("!H", length)
    else:
        header.append(127)
        header += struct.pack("!Q", length)
    sock.sendall(bytes(header) + payload)


# ---------------------------------------------------------------------------
# Network helpers + QR pairing
# ---------------------------------------------------------------------------

def _primary_ipv4():
    """Best-effort LAN IPv4 address (works on Windows, macOS and Linux)."""
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.connect(("10.255.255.255", 1))
            return sock.getsockname()[0]
        finally:
            sock.close()
    except Exception:
        return None


def detect_ipv4_addresses():
    try:
        output = subprocess.check_output(
            ["ip", "-4", "-o", "addr", "show", "scope", "global"],
            text=True, stderr=subprocess.DEVNULL,
        )
    except Exception:
        ip = _primary_ipv4()
        return [("lan", ip)] if ip else []
    ignored = ("docker", "br-", "veth", "virbr", "lo")
    result = []
    for line in output.splitlines():
        parts = line.split()
        if len(parts) < 4 or parts[2] != "inet":
            continue
        iface = parts[1]
        if iface.startswith(ignored):
            continue
        try:
            with open(f"/sys/class/net/{iface}/operstate", encoding="ascii") as handle:
                if handle.read().strip() == "down":
                    continue
        except OSError:
            pass
        result.append((iface, parts[3].split("/", 1)[0]))
    if not result and not sys.platform.startswith("linux"):
        ip = _primary_ipv4()
        if ip:
            result.append(("lan", ip))
    return result


def _interface_rank(name):
    if name.startswith(("usb", "rndis")):
        return 0
    if name.startswith(("enp", "eth", "en")):
        return 1
    if name.startswith(("wlp", "wlan", "wl")):
        return 2
    if name.startswith("tailscale"):
        return 4
    return 3


def preferred_pair_url(port):
    addresses = detect_ipv4_addresses()
    if not addresses:
        return f"http://127.0.0.1:{port}/"
    addresses.sort(key=lambda item: (_interface_rank(item[0]), item[0]))
    return f"http://{addresses[0][1]}:{port}/"


def build_qr_matrix(text):
    if _cv2 is None or _np is None:
        return None
    try:
        encoder = _cv2.QRCodeEncoder_create()
        qr = _np.asarray(encoder.encode(text))
        if qr.ndim != 2:
            return None
        qr = _np.where(qr > 127, 255, 0).astype(_np.uint8)
        top, bottom = 0, qr.shape[0]
        left, right = 0, qr.shape[1]
        while top < bottom and bool(_np.all(qr[top, left:right] == 255)):
            top += 1
        while bottom > top and bool(_np.all(qr[bottom - 1, left:right] == 255)):
            bottom -= 1
        while left < right and bool(_np.all(qr[top:bottom, left] == 255)):
            left += 1
        while right > left and bool(_np.all(qr[top:bottom, right - 1] == 255)):
            right -= 1
        if bottom <= top or right <= left:
            return None
        qr = qr[top:bottom, left:right]
        return _cv2.copyMakeBorder(qr, 4, 4, 4, 4, _cv2.BORDER_CONSTANT, value=255)
    except Exception:
        return None


def qr_png_bytes(matrix):
    if matrix is None or _cv2 is None or _np is None:
        return None
    try:
        scaled = _cv2.resize(matrix, None, fx=8, fy=8, interpolation=_cv2.INTER_NEAREST)
        ok, encoded = _cv2.imencode(".png", scaled)
        return encoded.tobytes() if ok else None
    except Exception:
        return None


def print_terminal_qr(matrix):
    if matrix is None or not sys.stdout.isatty():
        return
    reset = "\x1b[0m"
    dark = "\x1b[40m  "
    light = "\x1b[47m  "
    lines = [
        "".join(dark if value < 128 else light for value in row) + reset
        for row in matrix
    ]
    print("\n".join(lines))


# ---------------------------------------------------------------------------
# Message handling
# ---------------------------------------------------------------------------

class DeckSession:
    """Applies JSON input events from one or more clients to DeckInput."""

    def __init__(self, deck, streamer=None):
        self.deck = deck
        self.streamer = streamer

    def handle(self, text, peer, client=None):
        try:
            msg = json.loads(text)
        except ValueError:
            return
        if not isinstance(msg, dict):
            return
        kind = msg.get("t")
        if kind == "k":
            code = msg.get("c")
            down = bool(msg.get("d"))
            if isinstance(code, int):
                self.deck.key(code, down)
        elif kind == "m":
            try:
                dx = float(msg.get("x", 0))
                dy = float(msg.get("y", 0))
            except (TypeError, ValueError):
                return
            self.deck.move(round(dx), round(dy))
        elif kind == "b":
            name = msg.get("k")
            down = bool(msg.get("d"))
            if name in BUTTON_CODES:
                self.deck.button(name, down)
                print(f"[deck] button {name} {'down' if down else 'up'}", flush=True)
        elif kind == "w":
            try:
                steps = int(msg.get("y", 0))
            except (TypeError, ValueError):
                return
            self.deck.wheel(steps)
        elif kind == "p":
            try:
                x = float(msg.get("x", 0))
                y = float(msg.get("y", 0))
            except (TypeError, ValueError):
                return
            down = msg.get("d")
            self.deck.pointer(x, y, None if down is None else bool(down))
        elif kind == "s":
            if client is not None:
                client.set_stream(bool(msg.get("on")))
        elif kind == "au":
            if client is not None:
                client.set_audio(bool(msg.get("on")))
        elif kind == "ao":
            if client is not None:
                client.set_phone_only(bool(msg.get("phone")))
        elif kind == "v":
            if client is not None:
                try:
                    width = int(msg.get("w", 0))
                    height = int(msg.get("h", 0))
                except (TypeError, ValueError):
                    return
                client.set_screen_fit(width, height)
        elif kind == "g":
            try:
                mask = int(msg.get("m", 0))
                x = float(msg.get("x", 0))
                y = float(msg.get("y", 0))
            except (TypeError, ValueError):
                return
            self.deck.gamepad(mask, x, y)
        elif kind == "reset":
            self.deck.release_all()


# ---------------------------------------------------------------------------
# Screen streaming (PC -> phone) + absolute pointer for touch input
# ---------------------------------------------------------------------------

def _run(cmd, timeout=4):
    """Run a command and return its stdout (empty string on any failure)."""
    try:
        return subprocess.run(
            cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            text=True, timeout=timeout, check=False,
        ).stdout or ""
    except Exception:
        return ""


# ---------------------------------------------------------------------------
# PC display resize (match the phone aspect ratio while streaming fullscreen)
# ---------------------------------------------------------------------------

class DisplaySizer:
    """Changes the laptop display mode to match the phone's aspect ratio.

    Uses xrandr custom modes (cvt). Never stretches or crops: the PC resolution
    gets the same aspect ratio as the phone screen, inside the laptop panel.
    """

    def __init__(self, on_resize=None):
        self.lock = threading.Lock()
        self.on_resize = on_resize
        self.owners = {}
        self.output = None
        self.native = None
        self.orig_mode = None
        self.active = None       # (width, height) currently applied, None = native
        self.error = None
        self._detect()

    def _detect(self):
        if not sys.platform.startswith("linux"):
            self.error = "xrandr display resize is Linux/X11 only"
            return
        if not os.environ.get("DISPLAY"):
            self.error = "no X11 display"
            return
        if not shutil.which("xrandr") or not shutil.which("cvt"):
            self.error = "xrandr/cvt not available"
            return
        out = _run(["xrandr"])
        chosen = None
        for line in out.splitlines():
            match = re.match(r"^(\S+) connected (?:primary )?([0-9]+)x([0-9]+)\+", line)
            if not match:
                continue
            entry = (match.group(1), int(match.group(2)), int(match.group(3)))
            if " primary " in line:
                chosen = entry
                break
            if chosen is None:
                chosen = entry
        if chosen is None:
            self.error = "no connected output"
            return
        self.output = chosen[0]
        self.native = (chosen[1], chosen[2])
        match = re.search(r"^\s+([0-9]+x[0-9]+)\s+[0-9.]+\*", out, re.M)
        self.orig_mode = match.group(1) if match else f"{chosen[1]}x{chosen[2]}"

    @property
    def available(self):
        return self.native is not None

    def describe(self):
        if not self.available:
            return "unavailable (" + (self.error or "xrandr missing") + ")"
        return f"xrandr {self.output} {self.native[0]}x{self.native[1]}"

    def acquire(self, key, phone_w, phone_h):
        with self.lock:
            if phone_w <= 0 or phone_h <= 0:
                self.owners.pop(key, None)
            else:
                self.owners[key] = (phone_w, phone_h)
            self._apply_locked()

    def release(self, key):
        self.acquire(key, 0, 0)

    def close(self):
        with self.lock:
            self.owners.clear()
            self._apply_locked()

    def _target_size(self, phone_w, phone_h):
        screen_w, screen_h = self.native
        if phone_w <= 0 or phone_h <= 0:
            return screen_w, screen_h
        if phone_w * screen_h >= phone_h * screen_w:
            width = screen_w
            height = int(round(screen_w * phone_h / phone_w))
        else:
            height = screen_h
            width = int(round(screen_h * phone_w / phone_h))
        width = max(320, min(screen_w, width - width % 2))
        height = max(200, min(screen_h, height - height % 2))
        return width, height

    def _apply_locked(self):
        if not self.available:
            return
        if self.owners:
            phone_w, phone_h = next(iter(self.owners.values()))
            target = self._target_size(phone_w, phone_h)
        else:
            target = self.native
        if target == self.native:
            self._restore_locked()
            return
        if self.active == target:
            return
        target_w, target_h = target
        cvt = _run(["cvt", str(target_w), str(target_h), "60"])
        match = re.search(r'Modeline\s+"[^"]+"\s+(.*)', cvt)
        if not match:
            self.error = f"cvt failed for {target_w}x{target_h}"
            print(f"[display] {self.error}", flush=True)
            return
        mode_name = f"KeyDeck-{target_w}x{target_h}"
        _run(["xrandr", "--newmode", mode_name, *match.group(1).split()])
        _run(["xrandr", "--addmode", self.output, mode_name])
        _run(["xrandr", "--output", self.output, "--mode", mode_name])
        check = _run(["xrandr"])
        if not re.search(r"\b" + re.escape(f"{target_w}x{target_h}") + r"\+0\+0", check):
            self.error = f"could not set mode {target_w}x{target_h}"
            print(f"[display] {self.error}", flush=True)
            return
        self.active = target
        print(f"[display] laptop screen set to {target_w}x{target_h} (phone aspect)", flush=True)
        if self.on_resize is not None:
            self.on_resize(target_w, target_h)

    def _restore_locked(self):
        if self.active is None:
            return
        _run(["xrandr", "--output", self.output, "--mode", self.orig_mode])
        self.active = None
        print(f"[display] laptop screen restored to {self.native[0]}x{self.native[1]}", flush=True)
        if self.on_resize is not None:
            self.on_resize(*self.native)


# ---------------------------------------------------------------------------
# Audio streaming (PC -> phone) + "phone only" output routing
# ---------------------------------------------------------------------------

def _pw_default_sink_name():
    out = _run(["pw-metadata", "-n", "default"])
    match = re.search(r"key:'default\.audio\.sink'\s+value:'([^']*)'", out)
    if not match:
        return None
    try:
        return json.loads(match.group(1)).get("name")
    except Exception:
        return None


def _pw_audio_sinks():
    out = _run(["pw-dump"], timeout=6)
    try:
        data = json.loads(out)
    except Exception:
        return []
    sinks = []
    for obj in data:
        props = (obj.get("info") or {}).get("props") or {}
        if props.get("media.class") == "Audio/Sink":
            sinks.append((obj.get("id"), props.get("node.name", "")))
    return sinks


class AudioRouter:
    """Sends all laptop audio to a null sink (so only the phone hears it)."""

    PHONE_SINK = "keydeck_phone"

    def __init__(self):
        self.lock = threading.Lock()
        self.enabled = False
        self.backend = None
        self.error = None
        self.prev_default_name = None
        self.prev_default_id = None
        self.node_id = None
        self.module_id = None
        if not sys.platform.startswith("linux"):
            self.error = "audio capture/routing is Linux only (PipeWire/PulseAudio)"
        elif shutil.which("pw-cli") and shutil.which("wpctl") and shutil.which("pw-dump"):
            self.backend = "pipewire"
        elif shutil.which("pactl"):
            self.backend = "pulse"
        else:
            self.error = "no PipeWire (pw-cli/wpctl) or pactl"

    def describe(self):
        if not self.backend:
            return "unavailable (" + (self.error or "no audio server tools") + ")"
        return self.backend

    def monitor_source(self):
        """Pulse source name to capture the current laptop output."""
        if self.enabled:
            return self.PHONE_SINK + ".monitor"
        if self.backend == "pulse":
            name = _run(["pactl", "get-default-sink"]).strip()
            return (name or "@DEFAULT_SINK@") + ".monitor"
        name = _pw_default_sink_name()
        return (name or "@DEFAULT_SINK@") + ".monitor"

    def set_phone_only(self, on):
        with self.lock:
            if not self.backend:
                return False
            if on == self.enabled:
                return True
            if on:
                ok = self._enable_locked()
            else:
                ok = self._disable_locked()
            if ok:
                self.enabled = on
                print(f"[audio] phone only: {'on' if on else 'off'}", flush=True)
            else:
                print(f"[audio] phone only failed: {self.error}", flush=True)
            return ok

    # -- PipeWire -------------------------------------------------------
    def _enable_locked(self):
        if self.backend == "pulse":
            return self._pulse_enable()
        self.prev_default_name = _pw_default_sink_name()
        self.prev_default_id = None
        for sink_id, name in _pw_audio_sinks():
            if name == self.prev_default_name:
                self.prev_default_id = sink_id
                break
        _run([
            "pw-cli", "create-node", "adapter",
            '{ factory.name = support.null-audio-sink node.name = keydeck_phone '
            'node.description = "KeyDeck Phone" media.class = Audio/Sink '
            'object.linger = true audio.position = [ FL FR ] }',
        ], timeout=6)
        for _ in range(10):
            for sink_id, name in _pw_audio_sinks():
                if name == self.PHONE_SINK:
                    self.node_id = sink_id
                    break
            if self.node_id is not None:
                break
            time.sleep(0.2)
        if self.node_id is None:
            self.error = "could not create KeyDeck Phone sink"
            return False
        _run(["wpctl", "set-default", str(self.node_id)])
        return True

    def _disable_locked(self):
        if self.backend == "pulse":
            return self._pulse_disable()
        if self.prev_default_id is not None:
            _run(["wpctl", "set-default", str(self.prev_default_id)])
        if self.node_id is not None:
            _run(["pw-cli", "destroy", str(self.node_id)])
        self.node_id = None
        self.prev_default_id = None
        return True

    # -- PulseAudio / pactl fallback -----------------------------------
    def _pulse_enable(self):
        self.prev_default_name = _run(["pactl", "get-default-sink"]).strip()
        module_id = _run([
            "pactl", "load-module", "module-null-sink",
            "sink_name=keydeck_phone",
            "sink_properties=device.description=KeyDeckPhone",
        ]).strip()
        if not module_id.isdigit():
            self.error = "cannot load module-null-sink"
            return False
        self.module_id = module_id
        for line in _run(["pactl", "list", "short", "sink-inputs"]).splitlines():
            parts = line.split()
            if parts:
                _run(["pactl", "move-sink-input", parts[0], self.PHONE_SINK])
        _run(["pactl", "set-default-sink", self.PHONE_SINK])
        return True

    def _pulse_disable(self):
        prev = self.prev_default_name
        if prev:
            for line in _run(["pactl", "list", "short", "sink-inputs"]).splitlines():
                parts = line.split()
                if parts:
                    _run(["pactl", "move-sink-input", parts[0], prev])
            _run(["pactl", "set-default-sink", prev])
        if self.module_id:
            _run(["pactl", "unload-module", self.module_id])
        self.module_id = None
        return True


class AudioStreamer:
    """Captures the PC output monitor and sends PCM chunks to subscribers.

    Audio message: {"t":"a","r":<rate>,"d":"<base64 pcm16le mono>"}
    """

    WIFI_RATE = 16000
    WIFI_CHUNK = 2560   # bytes, 80 ms of mono 16-bit
    BT_RATE = 8000
    BT_CHUNK = 1280     # bytes, 80 ms of mono 16-bit

    def __init__(self, router):
        self.router = router
        self.lock = threading.Lock()
        self.subscribers = {}
        self.thread = None
        self.proc = None
        self.proc_key = None
        self.buffer = b""
        self.error = None
        self.available = bool(shutil.which("ffmpeg")) and router is not None \
            and router.backend is not None
        if not self.available:
            self.error = "ffmpeg or audio server tools missing"

    def describe(self):
        if not self.available:
            return "unavailable (" + (self.error or "no capture") + ")"
        return f"ffmpeg ({self.router.backend} monitor)"

    def subscribe(self, key, kind, send):
        if not self.available:
            return
        with self.lock:
            self.subscribers[key] = (kind, send)
            if self.thread is None:
                self.thread = threading.Thread(target=self._loop,
                                               name="keydeck-audio", daemon=True)
                self.thread.start()

    def unsubscribe(self, key):
        with self.lock:
            self.subscribers.pop(key, None)

    def close(self):
        with self.lock:
            self.subscribers.clear()
            thread = self.thread
        if thread is not None:
            thread.join(timeout=2.0)
        self._stop_capture()

    def _stop_capture(self):
        proc = self.proc
        self.proc = None
        self.proc_key = None
        self.buffer = b""
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=1)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass

    def _loop(self):
        try:
            while True:
                with self.lock:
                    if not self.subscribers:
                        break
                    kinds = {kind for kind, _ in self.subscribers.values()}
                    subs = list(self.subscribers.items())
                if "wifi" in kinds:
                    rate, chunk = self.WIFI_RATE, self.WIFI_CHUNK
                else:
                    rate, chunk = self.BT_RATE, self.BT_CHUNK
                source = self.router.monitor_source()
                key = (rate, chunk, source)
                if self.proc is None or self.proc_key != key or self.proc.poll() is not None:
                    self._stop_capture()
                    cmd = [
                        "ffmpeg", "-loglevel", "error", "-nostdin",
                        "-f", "pulse", "-i", source,
                        "-ac", "1", "-ar", str(rate),
                        "-f", "s16le", "-acodec", "pcm_s16le", "pipe:1",
                    ]
                    try:
                        self.proc = subprocess.Popen(
                            cmd, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, bufsize=0,
                        )
                        self.proc_key = key
                        self.buffer = b""
                    except Exception as exc:
                        self.error = str(exc)
                        time.sleep(0.5)
                        continue
                proc = self.proc
                if proc is None or proc.stdout is None:
                    time.sleep(0.2)
                    continue
                while len(self.buffer) < chunk:
                    try:
                        data = proc.stdout.read(chunk - len(self.buffer))
                    except Exception:
                        data = b""
                    if not data:
                        break
                    self.buffer += data
                if len(self.buffer) < chunk:
                    self._stop_capture()
                    time.sleep(0.2)
                    continue
                pcm = self.buffer[:chunk]
                self.buffer = self.buffer[chunk:]
                payload = json.dumps({
                    "t": "a", "r": rate,
                    "d": base64.b64encode(pcm).decode("ascii"),
                })
                for key_item, (_kind, send) in subs:
                    try:
                        send(payload)
                    except Exception:
                        with self.lock:
                            self.subscribers.pop(key_item, None)
        finally:
            with self.lock:
                self.thread = None
            self._stop_capture()


def _jpeg_size(data):
    """Return (width, height) from a JPEG SOF marker, or (0, 0)."""
    i = 2
    n = len(data)
    while i + 9 < n:
        if data[i] != 0xFF:
            i += 1
            continue
        marker = data[i + 1]
        if marker in (0xC0, 0xC1, 0xC2):
            height = (data[i + 5] << 8) | data[i + 6]
            width = (data[i + 7] << 8) | data[i + 8]
            return width, height
        if marker in (0xD8, 0xD9) or 0xD0 <= marker <= 0xD7 or marker == 0xFF:
            i += 1 if marker == 0xFF else 2
            continue
        if i + 3 >= n:
            break
        seg_len = (data[i + 2] << 8) | data[i + 3]
        if seg_len < 2:
            break
        i += 2 + seg_len
    return 0, 0


class ScreenStreamer:
    """Captures the PC screen and sends JPEG frames to subscribed clients.

    Frame message: {"t":"f","w":<width>,"h":<height>,"d":"<base64 jpeg>"}
    Capture uses ffmpeg (x11grab) when available, with Pillow ImageGrab as a
    fallback. Only runs while at least one client asked for the stream.
    """

    WIFI_WIDTH = 800
    WIFI_FPS = 8
    WIFI_Q = 7
    BT_WIDTH = 360
    BT_FPS = 2
    BT_Q = 9

    def __init__(self):
        self.lock = threading.Lock()
        self.subscribers = {}
        self.thread = None
        self.proc = None
        self.proc_key = None
        self.buffer = b""
        self.backend = None
        self.screen = None
        self.display = None
        self.error = None
        self._detect()

    def _detect(self):
        if os.name == "nt":
            self.platform = "windows"
        elif sys.platform == "darwin":
            self.platform = "macos"
        else:
            self.platform = "linux"
        display = None
        if self.platform == "linux":
            display = os.environ.get("DISPLAY")
            if not display and os.environ.get("XDG_SESSION_TYPE", "").lower() == "x11":
                display = ":0"
        self.display = display
        size = None
        if self.platform == "linux" and display:
            try:
                out = subprocess.check_output(
                    ["xrandr", "--current"], text=True,
                    stderr=subprocess.DEVNULL, timeout=3,
                )
                match = re.search(r"current (\d+) x (\d+)", out)
                if match:
                    size = (int(match.group(1)), int(match.group(2)))
            except Exception:
                pass
            if size is None:
                try:
                    from PIL import ImageGrab
                    size = ImageGrab.grab(xdisplay=display).size
                except Exception:
                    size = None
        else:
            size = self._screen_size_native()
            if size is None:
                try:
                    from PIL import ImageGrab
                    size = ImageGrab.grab().size
                except Exception:
                    size = None
        self.screen = size
        if self.platform == "linux":
            if not display or not size:
                self.error = "no X11 display found"
                return
            if shutil.which("ffmpeg"):
                self.backend = "ffmpeg"
            else:
                try:
                    from PIL import ImageGrab  # noqa: F401
                    self.backend = "pil"
                except Exception as exc:
                    self.error = f"ffmpeg missing and Pillow ImageGrab failed: {exc}"
        elif self.platform == "windows":
            if not size:
                self.error = "cannot read the screen size"
                return
            if shutil.which("ffmpeg"):
                self.backend = "ffmpeg"
            else:
                try:
                    from PIL import ImageGrab  # noqa: F401
                    self.backend = "pil"
                except Exception as exc:
                    self.error = f"ffmpeg missing and Pillow ImageGrab failed: {exc}"
        else:
            # macOS: Pillow ImageGrab works when Screen Recording is allowed.
            try:
                from PIL import ImageGrab
                if not size:
                    size = ImageGrab.grab().size
                self.backend = "pil"
            except Exception as exc:
                self.error = f"Pillow required for screen capture on macOS (pip install pillow): {exc}"
            if self.backend is None and shutil.which("ffmpeg"):
                self.backend = "ffmpeg"
                if not size:
                    size = (1920, 1080)
        if self.backend is not None and not size:
            self.backend = None
            self.error = "cannot read the screen size"

    def _screen_size_native(self):
        if self.platform == "windows":
            try:
                import ctypes
                user32 = ctypes.windll.user32
                width = int(user32.GetSystemMetrics(0))
                height = int(user32.GetSystemMetrics(1))
                if width > 0 and height > 0:
                    return width, height
            except Exception:
                pass
        elif self.platform == "macos":
            try:
                import ctypes
                cg = ctypes.cdll.LoadLibrary(
                    "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics")
                cg.CGMainDisplayID.restype = ctypes.c_uint32
                cg.CGDisplayPixelsWide.restype = ctypes.c_size_t
                cg.CGDisplayPixelsWide.argtypes = [ctypes.c_uint32]
                cg.CGDisplayPixelsHigh.restype = ctypes.c_size_t
                cg.CGDisplayPixelsHigh.argtypes = [ctypes.c_uint32]
                display = cg.CGMainDisplayID()
                width = int(cg.CGDisplayPixelsWide(display))
                height = int(cg.CGDisplayPixelsHigh(display))
                if width > 0 and height > 0:
                    return width, height
            except Exception:
                pass
        return None

    @property
    def available(self):
        return self.backend is not None and self.screen is not None

    def describe(self):
        if not self.available:
            return "unavailable (" + (self.error or "no capture backend") + ")"
        width, height = self.screen
        return f"{self.backend} ({width}x{height})"

    # -- subscriptions -------------------------------------------------
    def subscribe(self, key, kind, send):
        if not self.available:
            return
        with self.lock:
            self.subscribers[key] = (kind, send)
            if self.thread is None:
                self.thread = threading.Thread(target=self._loop,
                                               name="keydeck-stream", daemon=True)
                self.thread.start()

    def unsubscribe(self, key):
        with self.lock:
            self.subscribers.pop(key, None)

    def close(self):
        with self.lock:
            self.subscribers.clear()
            thread = self.thread
        if thread is not None:
            thread.join(timeout=2.0)
        self._stop_capture()

    # -- capture loop --------------------------------------------------
    def _loop(self):
        try:
            while True:
                with self.lock:
                    if not self.subscribers:
                        break
                    kinds = {kind for kind, _ in self.subscribers.values()}
                    subs = list(self.subscribers.items())
                if "wifi" in kinds:
                    profile = "wifi"
                    width, fps, quality = self.WIFI_WIDTH, self.WIFI_FPS, self.WIFI_Q
                else:
                    profile = "bt"
                    width, fps, quality = self.BT_WIDTH, self.BT_FPS, self.BT_Q
                started = time.time()
                frame = self._capture(profile, width, fps, quality)
                if frame is not None:
                    width_px, height_px, jpeg = frame
                    payload = json.dumps({
                        "t": "f", "w": width_px, "h": height_px,
                        "d": base64.b64encode(jpeg).decode("ascii"),
                    })
                    for key, (_kind, send) in subs:
                        try:
                            send(payload)
                        except Exception:
                            with self.lock:
                                self.subscribers.pop(key, None)
                delay = 1.0 / fps - (time.time() - started)
                if delay > 0:
                    time.sleep(delay)
        finally:
            with self.lock:
                self.thread = None
            self._stop_capture()

    def set_screen(self, width, height):
        """Update the captured screen size after the laptop display changed."""
        if width <= 0 or height <= 0:
            return
        with self.lock:
            self.screen = (width, height)

    def _stop_capture(self):
        proc = self.proc
        self.proc = None
        self.proc_key = None
        self.buffer = b""
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=1)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass

    def _capture(self, profile, width, fps, quality):
        if self.backend == "ffmpeg":
            return self._capture_ffmpeg(profile, width, fps, quality)
        if self.backend == "pil":
            return self._capture_pil(width, quality)
        return None

    def _capture_ffmpeg(self, profile, width, fps, quality):
        screen_w, screen_h = self.screen
        key = (profile, width, fps, quality, screen_w, screen_h)
        if self.proc is None or self.proc_key != key or self.proc.poll() is not None:
            self._stop_capture()
            if self.platform == "windows":
                input_args = [
                    "-f", "gdigrab", "-draw_mouse", "1",
                    "-framerate", str(fps), "-i", "desktop",
                ]
            elif self.platform == "macos":
                input_args = [
                    "-f", "avfoundation", "-capture_cursor", "1",
                    "-framerate", str(fps), "-i", "1",
                ]
            else:
                input_args = [
                    "-f", "x11grab", "-draw_mouse", "1",
                    "-framerate", str(fps),
                    "-video_size", f"{screen_w}x{screen_h}",
                    "-i", f"{self.display}+0,0",
                ]
            cmd = [
                "ffmpeg", "-loglevel", "error", "-nostdin",
                *input_args,
                "-vf", f"scale={width}:-2",
                "-c:v", "mjpeg", "-q:v", str(quality),
                "-f", "image2pipe", "pipe:1",
            ]
            try:
                self.proc = subprocess.Popen(
                    cmd, stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL, bufsize=0,
                )
                self.proc_key = key
                self.buffer = b""
            except Exception as exc:
                self.error = str(exc)
                self.backend = None
                return None
        proc = self.proc
        if proc is None or proc.stdout is None:
            return None
        deadline = time.time() + 2.5
        while time.time() < deadline:
            start = self.buffer.find(b"\xff\xd8")
            if start >= 0:
                end = self.buffer.find(b"\xff\xd9", start + 2)
                if end >= 0:
                    jpeg = self.buffer[start:end + 2]
                    self.buffer = self.buffer[end + 2:]
                    width_px, height_px = _jpeg_size(jpeg)
                    return width_px, height_px, jpeg
            try:
                chunk = proc.stdout.read(65536)
            except Exception:
                chunk = b""
            if not chunk:
                break
            self.buffer += chunk
            if len(self.buffer) > 8 * 1024 * 1024:
                self.buffer = self.buffer[-1024 * 1024:]
        return None

    def _capture_pil(self, width, quality):
        try:
            import io as _io
            from PIL import ImageGrab
            if self.platform == "linux":
                image = ImageGrab.grab(xdisplay=self.display)
            else:
                image = ImageGrab.grab()
            src_w, src_h = image.size
            out_h = max(1, round(src_h * width / src_w))
            image = image.resize((width, out_h))
            buf = _io.BytesIO()
            jpeg_quality = max(25, min(90, 100 - quality * 5))
            image.save(buf, format="JPEG", quality=jpeg_quality)
            return width, out_h, buf.getvalue()
        except Exception as exc:
            self.error = str(exc)
            return None


class StreamClient:
    """Per-connection subscriptions (screen, audio, audio route, display fit)."""

    def __init__(self, streamer, kind, send, audio=None, router=None, display=None):
        self.streamer = streamer
        self.kind = kind
        self.send = send
        self.audio = audio
        self.router = router
        self.display = display
        self.key = object()
        self.active = False
        self.audio_key = object()
        self.audio_active = False
        self.phone_owner = False
        self.display_key = object()

    def set_stream(self, on):
        if self.streamer is None or not self.streamer.available:
            return
        if on and not self.active:
            self.active = True
            self.streamer.subscribe(self.key, self.kind, self.send)
        elif not on and self.active:
            self.active = False
            self.streamer.unsubscribe(self.key)

    def set_audio(self, on):
        if self.audio is None or not self.audio.available:
            return
        if on and not self.audio_active:
            self.audio_active = True
            self.audio.subscribe(self.audio_key, self.kind, self.send)
        elif not on and self.audio_active:
            self.audio_active = False
            self.audio.unsubscribe(self.audio_key)

    def set_phone_only(self, on):
        if self.router is None:
            return
        if on:
            if self.router.set_phone_only(True):
                self.phone_owner = True
        elif self.phone_owner:
            self.phone_owner = False
            self.router.set_phone_only(False)

    def set_screen_fit(self, width, height):
        if self.display is None:
            return
        self.display.acquire(self.display_key, width, height)

    def close(self):
        if self.active:
            self.active = False
            self.streamer.unsubscribe(self.key)
        if self.audio_active:
            self.audio_active = False
            self.audio.unsubscribe(self.audio_key)
        if self.phone_owner:
            self.phone_owner = False
            if self.router is not None:
                self.router.set_phone_only(False)
        if self.display is not None:
            self.display.release(self.display_key)


# ---------------------------------------------------------------------------
# HTTP + WebSocket server
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# Bluetooth RFCOMM transport (Serial Port Profile channel)
# ---------------------------------------------------------------------------

BT_CHANNEL_DEFAULT = 1
BT_PAIR_REFRESH_S = 100


def _bluetoothctl(*args, timeout=4):
    try:
        subprocess.run(["bluetoothctl", *args], stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, timeout=timeout, check=False)
        return True
    except Exception:
        return False


def detect_bluetooth_adapter():
    """Return (name, address) of the first Bluetooth adapter, or (None, None)."""
    try:
        output = subprocess.check_output(
            ["bluetoothctl", "show"], text=True,
            stderr=subprocess.DEVNULL, timeout=4,
        )
    except Exception:
        return None, None
    address = None
    name = None
    for line in output.splitlines():
        line = line.strip()
        if line.startswith("Controller "):
            address = line.split()[1]
        elif line.startswith("Name:") and name is None:
            name = line.split(":", 1)[1].strip()
    if not address:
        return None, None
    return (name or address), address


class DeckBluetoothServer:
    """RFCOMM listener; feeds newline-delimited JSON lines to DeckSession."""

    def __init__(self, deck, session, channel=BT_CHANNEL_DEFAULT, bind_addr="",
                 streamer=None, audio=None, router=None, display=None):
        self.deck = deck
        self.session = session
        self.streamer = streamer
        self.audio = audio
        self.router = router
        self.display = display
        self.channel = channel
        self.bind_addr = bind_addr
        self.active = False
        self.error = None
        self.sock = None
        self._clients = set()
        self._lock = threading.Lock()
        self._agent = None

    def start(self):
        if not sys.platform.startswith("linux"):
            self.error = "Bluetooth RFCOMM listener is Linux only (use Wi-Fi)"
            return False
        if not hasattr(socket, "AF_BLUETOOTH"):
            self.error = "Python has no Bluetooth socket support"
            return False
        try:
            sock = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM,
                                 socket.BTPROTO_RFCOMM)
            # Python needs a real BD address string; all-zero means any adapter.
            sock.bind((self.bind_addr or "00:00:00:00:00:00", self.channel))
            sock.listen(1)
        except OSError as exc:
            self.error = str(exc) or exc.__class__.__name__
            return False
        self.sock = sock
        self.active = True
        threading.Thread(target=self._accept_loop, name="keydeck-bt",
                         daemon=True).start()
        self._enable_pairing()
        return True

    def _enable_pairing(self):
        """Open pairing while the server runs: discoverable, pairable, auto-accept."""
        _bluetoothctl("pairable", "on")
        _bluetoothctl("discoverable", "on")
        try:
            self._agent = subprocess.Popen(
                ["bluetoothctl", "--agent", "NoInputNoOutput"],
                stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        except Exception:
            self._agent = None
        threading.Thread(target=self._pairing_loop, name="keydeck-bt-pair",
                         daemon=True).start()

    def _pairing_loop(self):
        # Android's discoverable window is 180 s, so refresh before it closes.
        while self.active:
            time.sleep(BT_PAIR_REFRESH_S)
            if not self.active:
                break
            _bluetoothctl("pairable", "on")
            _bluetoothctl("discoverable", "on")

    def _accept_loop(self):
        while self.active:
            try:
                conn, address = self.sock.accept()
            except OSError:
                break
            with self._lock:
                self._clients.add(conn)
            threading.Thread(target=self._serve_client, args=(conn, address),
                             name="keydeck-bt-client", daemon=True).start()

    def _serve_client(self, conn, address):
        peer = address[0] if isinstance(address, (tuple, list)) else str(address)
        print(f"[bt] client connected from {peer}", flush=True)
        self.deck.release_all()
        write_lock = threading.Lock()

        def send_text(text):
            with write_lock:
                conn.sendall((text + "\n").encode("utf-8"))

        client = StreamClient(self.streamer, "bt", send_text, audio=self.audio,
                              router=self.router, display=self.display)
        buffer = ""
        try:
            while True:
                data = conn.recv(4096)
                if not data:
                    break
                buffer += data.decode("utf-8", "ignore")
                while "\n" in buffer:
                    line, buffer = buffer.split("\n", 1)
                    line = line.strip()
                    if line:
                        self.session.handle(line, "bt:" + peer, client)
        except (ConnectionError, OSError):
            pass
        finally:
            client.close()
            self.deck.release_all()
            with self._lock:
                self._clients.discard(conn)
            try:
                conn.close()
            except OSError:
                pass
            print(f"[bt] client disconnected ({peer})", flush=True)

    def stop(self):
        self.active = False
        agent = self._agent
        self._agent = None
        if agent is not None:
            try:
                agent.terminate()
                agent.wait(timeout=2)
            except Exception:
                pass
        _bluetoothctl("discoverable", "off")
        _bluetoothctl("pairable", "off")
        if self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass
            self.sock = None
        with self._lock:
            clients = list(self._clients)
            self._clients.clear()
        for conn in clients:
            try:
                conn.close()
            except OSError:
                pass


class DeckHTTPHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _send_bytes(self, status, content_type, data):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(data)

    def _bt_hint(self):
        name = getattr(self.server, "bluetooth_name", None)
        if not name:
            return ""
        channel = getattr(self.server, "bluetooth_channel", BT_CHANNEL_DEFAULT)
        return (f"<p>Bluetooth: pair this PC (<b>{html.escape(name)}</b>) with your phone, "
                f"then pick it in the KeyDeck app (channel {channel}).</p>")

    def _pair_page(self):
        url = preferred_pair_url(self.server.server_port)
        matrix = build_qr_matrix(url)
        bt_hint = self._bt_hint()
        if matrix is None:
            return (
                "<!doctype html><meta charset='utf-8'>"
                "<title>KeyDeck Pair</title>"
                "<body style='background:#1b1b1b;color:#f2f2f2;font-family:sans-serif;padding:24px'>"
                "<h1>KeyDeck Pairing</h1>"
                f"<p>QR unavailable (OpenCV missing: {_qr_import_error}).</p>"
                f"<p style='font-size:20px'>{url}</p>{bt_hint}</body>"
            ).encode()
        stamp = int(time.time())
        html = f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="refresh" content="5">
<title>KeyDeck Pairing</title>
<style>
  body {{ margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center;
          background:radial-gradient(circle at 30% 20%, #2d2d2d 0%, #1b1b1b 60%);
          color:#f2f2f2; font-family:"Segoe UI", system-ui, sans-serif; }}
  .box {{ text-align:center; padding:30px 34px; border:1px solid #3a3a3a;
          border-radius:22px; background:#2d2d2dee; box-shadow:0 18px 40px #0007; }}
  h1 {{ margin:0 0 4px; font-size:22px; letter-spacing:.14em; text-transform:uppercase; color:#fed001; }}
  p {{ margin:6px 0 16px; color:#b5b5b5; font-size:14px; }}
  img {{ width:min(340px, 70vw); height:auto; image-rendering:pixelated;
         background:#fff; padding:10px; border-radius:14px; }}
  code {{ display:inline-block; margin-top:14px; padding:8px 14px; border-radius:10px;
          background:#1b1b1b; color:#fed001; font-size:16px; }}
</style>
</head>
<body>
  <div class="box">
    <h1>KeyDeck</h1>
    <p>Scan with the KeyDeck Android app, or open the URL in a browser.</p>
    {bt_hint}
    <img src="/qr.png?ts={stamp}" alt="Pairing QR code">
    <br><code>{url}</code>
  </div>
</body>
</html>"""
        return html.encode()

    def do_GET(self):
        path = self.path.split("?", 1)[0]

        if path in ("/", "/index.html", "/pair"):
            self._send_bytes(200, "text/html; charset=utf-8", self._pair_page())
            return

        if path == "/status":
            port = self.server.server_port
            streamer = getattr(self.server, "streamer", None)
            audio = getattr(self.server, "audio", None)
            display = getattr(self.server, "display", None)
            payload = {
                "app": "keydeck",
                "port": port,
                "pairing_url": preferred_pair_url(port),
                "bluetooth_name": getattr(self.server, "bluetooth_name", None),
                "bluetooth_channel": getattr(self.server, "bluetooth_channel", BT_CHANNEL_DEFAULT),
                "gamepad": DeckInput.GAMEPAD_NAME if sys.platform.startswith("linux") else None,
                "screen_stream": streamer.describe() if streamer is not None else None,
                "audio_stream": audio.describe() if audio is not None else None,
                "display": display.describe() if display is not None else None,
            }
            self._send_bytes(200, "application/json; charset=utf-8",
                             json.dumps(payload).encode())
            return

        if path == "/qr.png":
            url = preferred_pair_url(self.server.server_port)
            png = qr_png_bytes(build_qr_matrix(url))
            if png is None:
                self._send_bytes(503, "text/plain; charset=utf-8",
                                 b"QR code unavailable (OpenCV is not installed).")
                return
            self._send_bytes(200, "image/png", png)
            return

        if path == "/favicon.ico":
            self._send_bytes(204, "image/x-icon", b"")
            return

        if path == "/ws":
            self._handle_websocket()
            return

        self._send_bytes(404, "text/plain; charset=utf-8", b"not found")

    def _handle_websocket(self):
        key = self.headers.get("Sec-WebSocket-Key")
        upgrade = self.headers.get("Upgrade", "").lower()
        if not key or upgrade != "websocket":
            self._send_bytes(400, "text/plain; charset=utf-8", b"bad websocket request")
            return

        accept = base64.b64encode(
            hashlib.sha1((key + WS_GUID).encode()).digest()
        ).decode()
        response = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n"
            "\r\n"
        )
        self.connection.sendall(response.encode())
        self.close_connection = True

        deck = self.server.deck
        session = self.server.session
        streamer = getattr(self.server, "streamer", None)
        audio = getattr(self.server, "audio", None)
        router = getattr(self.server, "router", None)
        display = getattr(self.server, "display", None)
        peer = self.client_address[0]
        print(f"[ws] client connected from {peer}", flush=True)
        deck.release_all()

        write_lock = threading.Lock()

        def send_text(text):
            with write_lock:
                send_ws_frame(self.connection, 0x1, text.encode("utf-8"))

        client = StreamClient(streamer, "wifi", send_text, audio=audio,
                              router=router, display=display)
        try:
            while True:
                opcode, payload = recv_ws_frame(self.rfile)
                if opcode is None:
                    break
                if opcode == 0x8:
                    try:
                        with write_lock:
                            send_ws_frame(self.connection, 0x8)
                    except OSError:
                        pass
                    break
                if opcode == 0x9:
                    with write_lock:
                        send_ws_frame(self.connection, 0xA, payload)
                    continue
                if opcode == 0x1:
                    try:
                        text = payload.decode("utf-8")
                    except UnicodeDecodeError:
                        continue
                    session.handle(text, peer, client)
        except (ConnectionError, OSError):
            pass
        finally:
            client.close()
            deck.release_all()
            print(f"[ws] client disconnected ({peer})", flush=True)


class DeckHTTPServer(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def watch_parent_pipe(server):
    """Stop the server once stdin reaches EOF.

    The desktop receiver keeps the write end of our stdin open and closes it to
    stop us. The OS also closes it when the receiver exits or crashes, so the
    server cannot be left running in the background. This works through the
    PyInstaller one-file launcher too, because the real Python process inherits
    the same pipe.
    """
    stream = getattr(sys.stdin, "buffer", None)
    if stream is None:
        return

    def wait_for_eof():
        try:
            while stream.read(4096):
                pass
        except (OSError, ValueError):
            pass
        print("[deck] receiver closed the control pipe; stopping.")
        server.shutdown()

    threading.Thread(target=wait_for_eof, name="parent-pipe", daemon=True).start()


def main():
    try:
        sys.stdout.reconfigure(line_buffering=True)
    except AttributeError:
        pass

    parser = argparse.ArgumentParser(description="KeyDeck keyboard + touchpad server")
    parser.add_argument("--port", type=int, default=8090)
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--no-qr", action="store_true",
                        help="do not print the pairing QR code in the terminal")
    parser.add_argument("--dry-run", action="store_true",
                        help="do not create /dev/uinput devices (test the protocol only)")
    parser.add_argument("--no-bluetooth", action="store_true",
                        help="do not start the Bluetooth RFCOMM listener")
    parser.add_argument("--bt-channel", type=int, default=BT_CHANNEL_DEFAULT,
                        help="RFCOMM channel for Bluetooth (default 1)")
    parser.add_argument("--exit-on-stdin-close", action="store_true",
                        help="stop when stdin closes (used by the desktop receiver, so the "
                             "server never outlives it)")
    args = parser.parse_args()

    deck = DeckInput(dry_run=args.dry_run)
    streamer = ScreenStreamer()
    router = AudioRouter()
    audio = AudioStreamer(router)
    display = DisplaySizer(on_resize=streamer.set_screen)
    session = DeckSession(deck, streamer)

    bt_server = None
    bt_name = None
    bt_addr = None
    if not args.no_bluetooth:
        bt_name, bt_addr = detect_bluetooth_adapter()
        bt_server = DeckBluetoothServer(deck, session, args.bt_channel,
                                        bind_addr=bt_addr or "", streamer=streamer,
                                        audio=audio, router=router, display=display)
        if not bt_server.start():
            print(f"[bt] Bluetooth listener not started: {bt_server.error}")

    server = DeckHTTPServer((args.bind, args.port), DeckHTTPHandler)
    server.deck = deck
    server.session = session
    server.streamer = streamer
    server.audio = audio
    server.router = router
    server.display = display
    server.bluetooth_name = bt_name if bt_server is not None and bt_server.active else None
    server.bluetooth_channel = args.bt_channel

    def handle_signal(signum, frame):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, handle_signal)
    signal.signal(signal.SIGINT, handle_signal)

    pair_url = preferred_pair_url(args.port)
    addresses = detect_ipv4_addresses()
    qr_matrix = build_qr_matrix(pair_url)

    print("=" * 62)
    print(" KeyDeck is ready")
    if sys.platform.startswith("linux"):
        print(f" Virtual keyboard : {DeckInput.KEYBOARD_NAME} (udev)")
        print(f" Virtual mouse    : {DeckInput.MOUSE_NAME} (udev)")
        print(f" Virtual gamepad  : {DeckInput.GAMEPAD_NAME} (udev)")
    elif os.name == "nt":
        print(" Virtual input    : Windows SendInput")
    else:
        print(" Virtual input    : macOS Quartz events")
    if args.no_bluetooth:
        print(" Bluetooth        : off (--no-bluetooth)")
    elif bt_server is not None and bt_server.active:
        print(f" Bluetooth        : {bt_name} ({bt_addr}) channel {args.bt_channel}")
    else:
        reason = bt_server.error if bt_server is not None else "off"
        print(f" Bluetooth        : unavailable ({reason})")
    print(f" Screen stream    : {streamer.describe()}")
    print(f" Audio stream     : {audio.describe()}")
    print(f" Phone-only audio : {router.describe()}")
    print(f" Display resize   : {display.describe()}")
    if args.dry_run:
        print(" Mode             : dry-run (no uinput devices)")
    print(f" Server           : http://{args.bind}:{args.port}")
    print(f" Pairing URL      : {pair_url}")
    print(f" Pairing page     : http://127.0.0.1:{args.port}/pair")
    if addresses:
        print(" PC IP addresses (up):")
        for iface, address in addresses:
            print(f"   {iface:<12} http://{address}:{args.port}")
    print(" Press Ctrl+C to stop.")
    print("=" * 62)

    if not args.no_qr:
        if qr_matrix is None:
            print("[qr] QR generation unavailable (OpenCV missing). Use /pair or type the URL.")
        else:
            print("\nScan this QR code with the KeyDeck Android app:\n")
            print_terminal_qr(qr_matrix)
            print()

    atexit.register(deck.close)
    if args.exit_on_stdin_close:
        watch_parent_pipe(server)
    try:
        server.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        pass
    finally:
        if bt_server is not None:
            bt_server.stop()
        streamer.close()
        audio.close()
        display.close()
        server.server_close()
        deck.close()
        print("\n[deck] virtual devices removed. Bye.")


if __name__ == "__main__":
    main()
