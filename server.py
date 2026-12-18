#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
PC SERVER - Android -> Windows input bridge (UDP + TCP, port 5555)

Protocol (UTF-8, one or more commands per datagram / per TCP line):
    KEY:<NAME>:<1|0>            KEY:W:1, KEY:SPACE:0, KEY:MMB:1
    MOUSE:<dx>:<dy>             MOUSE:12:-5
    WHEEL:<1|-1>                WHEEL:1 (up), WHEEL:-1 (down)
    XBTN:<NAME>:<1|0>           XBTN:A:1, XBTN:RB:0
    XAXIS:<NAME>:<-1.0..1.0>    XAXIS:LX:0.75, XAXIS:RT:1.0

Transports (both on port 5555):
    UDP  - Wi-Fi (192.168.x.x)
    TCP  - USB via "adb reverse tcp:5555 tcp:5555" (127.0.0.1), newline-delimited frames

Modes:
    1 - Keyboard + Mouse via Windows API (ctypes + SendInput, scan codes), works inside games
    2 - Xbox 360 gamepad via vgamepad (ViGEmBus), plus keyboard + mouse

Keyboard: full 104-key scan-code table (letters, digits, F1-F12, modifiers,
navigation, arrows (extended), punctuation, numpad, PrintScreen, Pause).
"""

import ctypes
import socket
import sys
import threading
import time

UDP_PORT = 5555
TCP_PORT = 5555
RECV_BUFFER = 65535
VERBOSE = "--verbose" in sys.argv

# --------------------------------------------------------------- WinAPI ----

INPUT_MOUSE = 0
INPUT_KEYBOARD = 1

KEYEVENTF_EXTENDEDKEY = 0x0001
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_SCANCODE = 0x0008

MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_MIDDLEDOWN = 0x0020
MOUSEEVENTF_MIDDLEUP = 0x0040
MOUSEEVENTF_XDOWN = 0x0080
MOUSEEVENTF_XUP = 0x0100
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_HWHEEL = 0x1000

WHEEL_DELTA = 120
MAX_WHEEL_STEPS = 10


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", ctypes.c_uint16),
        ("wScan", ctypes.c_uint16),
        ("dwFlags", ctypes.c_uint32),
        ("time", ctypes.c_uint32),
        ("dwExtraInfo", ctypes.c_size_t),
    ]


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", ctypes.c_int32),
        ("dy", ctypes.c_int32),
        ("mouseData", ctypes.c_uint32),
        ("dwFlags", ctypes.c_uint32),
        ("time", ctypes.c_uint32),
        ("dwExtraInfo", ctypes.c_size_t),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", ctypes.c_uint32),
        ("wParamL", ctypes.c_uint16),
        ("wParamH", ctypes.c_uint16),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [
        ("ki", KEYBDINPUT),
        ("mi", MOUSEINPUT),
        ("hi", HARDWAREINPUT),
    ]


class INPUT(ctypes.Structure):
    _fields_ = [
        ("type", ctypes.c_uint32),
        ("u", _INPUT_UNION),
    ]


# --------------------------------------------------- SCAN CODE SET 1 TABLE --

def build_scan_map():
    """
    NAME -> (scan_code, is_extended)

    Полная таблица аппаратных Scan Code (Set 1) для 104-клавишной клавиатуры.
    is_extended = True означает префикс E0 (стрелки, навигация, правые модификаторы,
    numpad-divide, numpad-enter, Win-клавиши, PrintScreen).
    """
    scan = {
        # --- Буквы A-Z ---
        "A": (0x1E, False), "B": (0x30, False), "C": (0x2E, False), "D": (0x20, False),
        "E": (0x12, False), "F": (0x21, False), "G": (0x22, False), "H": (0x23, False),
        "I": (0x17, False), "J": (0x24, False), "K": (0x25, False), "L": (0x26, False),
        "M": (0x32, False), "N": (0x31, False), "O": (0x18, False), "P": (0x19, False),
        "Q": (0x10, False), "R": (0x13, False), "S": (0x1F, False), "T": (0x14, False),
        "U": (0x16, False), "V": (0x2F, False), "W": (0x11, False), "X": (0x2D, False),
        "Y": (0x15, False), "Z": (0x2C, False),

        # --- Цифры верхнего ряда ---
        "1": (0x02, False), "2": (0x03, False), "3": (0x04, False), "4": (0x05, False),
        "5": (0x06, False), "6": (0x07, False), "7": (0x08, False), "8": (0x09, False),
        "9": (0x0A, False), "0": (0x0B, False),

        # --- Функциональные клавиши ---
        "F1": (0x3B, False), "F2": (0x3C, False), "F3": (0x3D, False), "F4": (0x3E, False),
        "F5": (0x3F, False), "F6": (0x40, False), "F7": (0x41, False), "F8": (0x42, False),
        "F9": (0x43, False), "F10": (0x44, False), "F11": (0x57, False), "F12": (0x58, False),

        # --- Управляющие и модификаторы ---
        "ESC": (0x01, False),
        "TAB": (0x0F, False),
        "CAPSLOCK": (0x3A, False),
        "LSHIFT": (0x2A, False),
        "RSHIFT": (0x36, False),
        "LCTRL": (0x1D, False),
        "RCTRL": (0x1D, True),
        "LALT": (0x38, False),
        "RALT": (0x38, True),
        "LWIN": (0x5B, True),
        "RWIN": (0x5C, True),
        "MENU": (0x5D, True),
        "SPACE": (0x39, False),
        "ENTER": (0x1C, False),
        "BACKSPACE": (0x0E, False),
        "INSERT": (0x52, True),
        "DELETE": (0x53, True),
        "HOME": (0x47, True),
        "END": (0x4F, True),
        "PAGEUP": (0x49, True),
        "PAGEDOWN": (0x51, True),
        "PRINTSCREEN": (0x37, True),
        "NUMLOCK": (0x45, True),
        "SCROLLLOCK": (0x46, False),

        # --- Стрелки (extended) ---
        "UP": (0x48, True),
        "DOWN": (0x50, True),
        "LEFT": (0x4B, True),
        "RIGHT": (0x4D, True),

        # --- Знаки препинания ---
        "GRAVE": (0x29, False),
        "MINUS": (0x0C, False),
        "EQUALS": (0x0D, False),
        "LBRACKET": (0x1A, False),
        "RBRACKET": (0x1B, False),
        "BACKSLASH": (0x2B, False),
        "SEMICOLON": (0x27, False),
        "APOSTROPHE": (0x28, False),
        "COMMA": (0x33, False),
        "PERIOD": (0x34, False),
        "SLASH": (0x35, False),

        # --- Цифровой блок (Numpad) ---
        "NUM0": (0x52, False), "NUM1": (0x4F, False), "NUM2": (0x50, False),
        "NUM3": (0x51, False), "NUM4": (0x4B, False), "NUM5": (0x4C, False),
        "NUM6": (0x4D, False), "NUM7": (0x47, False), "NUM8": (0x48, False),
        "NUM9": (0x49, False),
        "NUM_DOT": (0x53, False),
        "NUM_SUB": (0x4A, False),
        "NUM_ADD": (0x4E, False),
        "NUM_MUL": (0x37, False),
        "NUM_DIV": (0x35, True),
        "NUM_ENTER": (0x1C, True),
    }

    aliases = {
        "ESCAPE": "ESC",
        "RETURN": "ENTER",
        "CAPS": "CAPSLOCK",
        "SHIFT": "LSHIFT",
        "CTRL": "LCTRL",
        "CONTROL": "LCTRL",
        "LCONTROL": "LCTRL",
        "RCONTROL": "RCTRL",
        "ALT": "LALT",
        "WIN": "LWIN",
        "APPS": "MENU",
        "PRTSC": "PRINTSCREEN",
        "INS": "INSERT",
        "DEL": "DELETE",
        "PGUP": "PAGEUP",
        "PGDN": "PAGEDOWN",
        "TILDE": "GRAVE",
        "DOT": "PERIOD",
        "QUOTE": "APOSTROPHE",
        "PLUS": "EQUALS",
        "NUMPAD0": "NUM0",
        "NUMPAD1": "NUM1",
        "NUMPAD2": "NUM2",
        "NUMPAD3": "NUM3",
        "NUMPAD4": "NUM4",
        "NUMPAD5": "NUM5",
        "NUMPAD6": "NUM6",
        "NUMPAD7": "NUM7",
        "NUMPAD8": "NUM8",
        "NUMPAD9": "NUM9",
        "MULTIPLY": "NUM_MUL",
        "ADD": "NUM_ADD",
        "SUBTRACT": "NUM_SUB",
        "DECIMAL": "NUM_DOT",
        "DIVIDE": "NUM_DIV",
    }

    for alias, target in aliases.items():
        entry = scan.get(target)
        if entry is not None:
            scan[alias] = entry

    return scan


# Клавиши, которые надёжнее отправлять по VK (Pause имеет префикс E1).
VK_ONLY = {
    "PAUSE": 0x13,
}


class WindowsInput:
    """Keyboard + mouse injection through user32!SendInput (scan codes)."""

    def __init__(self):
        if sys.platform != "win32":
            raise RuntimeError("SendInput is available on Windows only")

        self.user32 = ctypes.WinDLL("user32", use_last_error=True)

        self.SendInput = self.user32.SendInput
        self.SendInput.argtypes = (
            ctypes.c_uint,
            ctypes.POINTER(INPUT),
            ctypes.c_int,
        )
        self.SendInput.restype = ctypes.c_uint

        self._scan_map = build_scan_map()
        self._held = set()
        self._lock = threading.RLock()

        self._mouse_buttons = {
            "LMB": (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 0),
            "LEFTBUTTON": (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 0),
            "RMB": (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 0),
            "RIGHTBUTTON": (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 0),
            "MMB": (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 0),
            "MIDDLE": (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 0),
            "MB4": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 1),
            "MB5": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 2),
            "XBUTTON1": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 1),
            "XBUTTON2": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 2),
        }

        self._wheel_aliases = {
            "WHEELUP": 1,
            "WHEELDOWN": -1,
        }

    # ------------------------------------------------------------- raw send --

    def _send(self, inp):
        self.SendInput(1, ctypes.byref(inp), ctypes.sizeof(INPUT))

    def _send_scan(self, scan_code, extended, down):
        flags = KEYEVENTF_SCANCODE
        if extended:
            flags |= KEYEVENTF_EXTENDEDKEY
        if not down:
            flags |= KEYEVENTF_KEYUP

        inp = INPUT()
        inp.type = INPUT_KEYBOARD
        inp.u.ki.wVk = 0
        inp.u.ki.wScan = scan_code
        inp.u.ki.dwFlags = flags
        inp.u.ki.time = 0
        inp.u.ki.dwExtraInfo = 0
        self._send(inp)

    def _send_vk(self, vk, down):
        flags = 0 if down else KEYEVENTF_KEYUP

        inp = INPUT()
        inp.type = INPUT_KEYBOARD
        inp.u.ki.wVk = vk
        inp.u.ki.wScan = 0
        inp.u.ki.dwFlags = flags
        inp.u.ki.time = 0
        inp.u.ki.dwExtraInfo = 0
        self._send(inp)

    def _send_mouse_button(self, flag, data):
        inp = INPUT()
        inp.type = INPUT_MOUSE
        inp.u.mi.dx = 0
        inp.u.mi.dy = 0
        inp.u.mi.mouseData = data & 0xFFFFFFFF
        inp.u.mi.dwFlags = flag
        inp.u.mi.time = 0
        inp.u.mi.dwExtraInfo = 0
        self._send(inp)

    def _send_mouse_wheel(self, flag, delta):
        inp = INPUT()
        inp.type = INPUT_MOUSE
        inp.u.mi.dx = 0
        inp.u.mi.dy = 0
        inp.u.mi.mouseData = delta & 0xFFFFFFFF
        inp.u.mi.dwFlags = flag
        inp.u.mi.time = 0
        inp.u.mi.dwExtraInfo = 0
        self._send(inp)

    # ------------------------------------------------------------- public ----

    def mouse_move(self, dx, dy):
        if dx == 0 and dy == 0:
            return
        if dx > 20000:
            dx = 20000
        if dx < -20000:
            dx = -20000
        if dy > 20000:
            dy = 20000
        if dy < -20000:
            dy = -20000

        inp = INPUT()
        inp.type = INPUT_MOUSE
        inp.u.mi.dx = int(dx)
        inp.u.mi.dy = int(dy)
        inp.u.mi.mouseData = 0
        inp.u.mi.dwFlags = MOUSEEVENTF_MOVE
        inp.u.mi.time = 0
        inp.u.mi.dwExtraInfo = 0
        self._send(inp)

    def wheel(self, steps):
        """
        Прокрутка колесика. steps > 0 — вверх, steps < 0 — вниз.
        Один шаг = WHEEL_DELTA (120) в mouseData.
        """
        if steps == 0:
            return
        if steps > MAX_WHEEL_STEPS:
            steps = MAX_WHEEL_STEPS
        if steps < -MAX_WHEEL_STEPS:
            steps = -MAX_WHEEL_STEPS

        with self._lock:
            self._send_mouse_wheel(MOUSEEVENTF_WHEEL, WHEEL_DELTA * steps)

    def _is_known(self, name):
        if name in VK_ONLY:
            return True
        if name in self._scan_map:
            return True
        if name in self._mouse_buttons:
            return True
        if name in self._wheel_aliases:
            return True
        return False

    def key_down(self, name):
        n = name.upper()
        with self._lock:
            if not self._is_known(n):
                return False

            if n in self._held:
                return True

            vk_only = VK_ONLY.get(n)
            if vk_only is not None:
                self._send_vk(vk_only, True)
                self._held.add(n)
                return True

            entry = self._scan_map.get(n)
            if entry is not None:
                self._send_scan(entry[0], entry[1], True)
                self._held.add(n)
                return True

            button = self._mouse_buttons.get(n)
            if button is not None:
                self._send_mouse_button(button[0], button[2])
                self._held.add(n)
                return True

            wheel_step = self._wheel_aliases.get(n)
            if wheel_step is not None:
                self._send_mouse_wheel(MOUSEEVENTF_WHEEL, WHEEL_DELTA * wheel_step)
                self._held.add(n)
                return True

            return False

    def key_up(self, name):
        n = name.upper()
        with self._lock:
            vk_only = VK_ONLY.get(n)
            if vk_only is not None:
                self._send_vk(vk_only, False)
                self._held.discard(n)
                return True

            entry = self._scan_map.get(n)
            if entry is not None:
                self._send_scan(entry[0], entry[1], False)
                self._held.discard(n)
                return True

            button = self._mouse_buttons.get(n)
            if button is not None:
                self._send_mouse_button(button[1], button[2])
                self._held.discard(n)
                return True

            wheel_step = self._wheel_aliases.get(n)
            if wheel_step is not None:
                self._held.discard(n)
                return True

            return False

    def release_all(self):
        with self._lock:
            for name in list(self._held):
                try:
                    self.key_up(name)
                except Exception:
                    pass
            self._held.clear()

    def held_count(self):
        with self._lock:
            return len(self._held)

    def key_count(self):
        return len(self._scan_map) + len(VK_ONLY)


class GamepadController:
    """Xbox 360 pad through vgamepad (ViGEmBus)."""

    def __init__(self):
        try:
            import vgamepad as vg
        except ImportError as exc:
            raise RuntimeError(
                "vgamepad is not installed. Run: pip install vgamepad"
            ) from exc

        self._vg = vg
        self._pad = vg.VX360Gamepad()

        self._buttons = {
            "A": vg.XUSB_BUTTON.XUSB_GAMEPAD_A,
            "B": vg.XUSB_BUTTON.XUSB_GAMEPAD_B,
            "X": vg.XUSB_BUTTON.XUSB_GAMEPAD_X,
            "Y": vg.XUSB_BUTTON.XUSB_GAMEPAD_Y,
            "LB": vg.XUSB_BUTTON.XUSB_GAMEPAD_LEFT_SHOULDER,
            "RB": vg.XUSB_BUTTON.XUSB_GAMEPAD_RIGHT_SHOULDER,
            "START": vg.XUSB_BUTTON.XUSB_GAMEPAD_START,
            "BACK": vg.XUSB_BUTTON.XUSB_GAMEPAD_BACK,
            "LS": vg.XUSB_BUTTON.XUSB_GAMEPAD_LEFT_THUMB,
            "RS": vg.XUSB_BUTTON.XUSB_GAMEPAD_RIGHT_THUMB,
            "DPAD_UP": vg.XUSB_BUTTON.XUSB_GAMEPAD_DPAD_UP,
            "DPAD_DOWN": vg.XUSB_BUTTON.XUSB_GAMEPAD_DPAD_DOWN,
            "DPAD_LEFT": vg.XUSB_BUTTON.XUSB_GAMEPAD_DPAD_LEFT,
            "DPAD_RIGHT": vg.XUSB_BUTTON.XUSB_GAMEPAD_DPAD_RIGHT,
        }

        guide = getattr(vg.XUSB_BUTTON, "XUSB_GAMEPAD_GUIDE", None)
        if guide is not None:
            self._buttons["GUIDE"] = guide

        self._state = {
            "LX": 0.0,
            "LY": 0.0,
            "RX": 0.0,
            "RY": 0.0,
            "LT": 0.0,
            "RT": 0.0,
        }
        self._held = set()

    def button(self, name, pressed):
        n = name.upper()
        btn = self._buttons.get(n)
        if btn is None:
            return False

        if pressed:
            self._pad.press_button(button=btn)
            self._held.add(n)
        else:
            self._pad.release_button(button=btn)
            self._held.discard(n)

        self._pad.update()
        return True

    def _apply_sticks(self):
        s = self._state
        self._pad.left_joystick(
            x_value=int(round(s["LX"] * 32767.0)),
            y_value=int(round(s["LY"] * 32767.0)),
        )
        self._pad.right_joystick(
            x_value=int(round(s["RX"] * 32767.0)),
            y_value=int(round(s["RY"] * 32767.0)),
        )

    def axis(self, name, value):
        n = name.upper()
        if n not in self._state:
            return False

        try:
            value = float(value)
        except (TypeError, ValueError):
            return False

        if value > 1.0:
            value = 1.0
        if value < -1.0:
            value = -1.0

        if n == "LT":
            self._state[n] = max(0.0, value)
            self._pad.left_trigger(value=int(round(self._state[n] * 255.0)))
            self._pad.update()
            return True

        if n == "RT":
            self._state[n] = max(0.0, value)
            self._pad.right_trigger(value=int(round(self._state[n] * 255.0)))
            self._pad.update()
            return True

        self._state[n] = value
        self._apply_sticks()
        self._pad.update()
        return True

    def reset(self):
        for n in list(self._held):
            btn = self._buttons.get(n)
            if btn is not None:
                self._pad.release_button(button=btn)
        self._held.clear()

        self._state = {
            "LX": 0.0,
            "LY": 0.0,
            "RX": 0.0,
            "RY": 0.0,
            "LT": 0.0,
            "RT": 0.0,
        }
        self._apply_sticks()
        self._pad.left_trigger(value=0)
        self._pad.right_trigger(value=0)
        self._pad.update()


class PcServer:
    def __init__(self, mode):
        self.mode = mode
        self.keyboard = WindowsInput()
        self.gamepad = GamepadController() if mode == 2 else None
        self._warned_gamepad = False
        self._lock = threading.RLock()

    # ------------------------------------------------------------ parsing --

    def _parse_state(self, raw):
        return raw.strip() in ("1", "true", "True", "TRUE", "down", "DOWN")

    def _process_key(self, name, raw_state):
        down = self._parse_state(raw_state)
        if down:
            ok = self.keyboard.key_down(name)
        else:
            ok = self.keyboard.key_up(name)
        if VERBOSE:
            print("  KEY {} {} -> {}".format(name, "DOWN" if down else "UP", ok))

    def _process_mouse(self, raw_dx, raw_dy):
        try:
            dx = int(round(float(raw_dx)))
            dy = int(round(float(raw_dy)))
        except (TypeError, ValueError):
            return
        self.keyboard.mouse_move(dx, dy)
        if VERBOSE:
            print("  MOUSE {} {}".format(dx, dy))

    def _process_wheel(self, raw_steps):
        try:
            steps = int(float(raw_steps))
        except (TypeError, ValueError):
            return
        if steps == 0:
            return
        self.keyboard.wheel(steps)
        if VERBOSE:
            print("  WHEEL {}".format(steps))

    def _process_xbtn(self, name, raw_state):
        if self.gamepad is None:
            if not self._warned_gamepad:
                self._warned_gamepad = True
                print("  [!] Gamepad packet received, but mode 1 is active. "
                      "Restart the server and choose mode 2.")
            return

        down = self._parse_state(raw_state)
        ok = self.gamepad.button(name, down)
        if VERBOSE:
            print("  XBTN {} {} -> {}".format(name, "DOWN" if down else "UP", ok))

    def _process_xaxis(self, name, raw_value):
        if self.gamepad is None:
            if not self._warned_gamepad:
                self._warned_gamepad = True
                print("  [!] Gamepad packet received, but mode 1 is active. "
                      "Restart the server and choose mode 2.")
            return

        ok = self.gamepad.axis(name, raw_value)
        if VERBOSE:
            print("  XAXIS {} {} -> {}".format(name, raw_value, ok))

    # ----------------------------------------------------------- dispatch --

    def process_line(self, line):
        line = line.strip()
        if not line:
            return

        parts = line.split(":")
        tag = parts[0].strip().upper()

        if tag == "KEY" and len(parts) == 3:
            self._process_key(parts[1].strip().upper(), parts[2])
            return

        if tag == "MOUSE" and len(parts) == 3:
            self._process_mouse(parts[1].strip(), parts[2].strip())
            return

        if tag == "WHEEL" and len(parts) == 2:
            self._process_wheel(parts[1].strip())
            return

        if tag == "XBTN" and len(parts) == 3:
            self._process_xbtn(parts[1].strip().upper(), parts[2])
            return

        if tag == "XAXIS" and len(parts) == 3:
            self._process_xaxis(parts[1].strip().upper(), parts[2].strip())
            return

        if VERBOSE:
            print("  [?] Unknown packet: {!r}".format(line))

    def process_packet(self, data):
        if not data:
            return
        text = data.decode("utf-8", errors="ignore")
        text = text.replace("\r", "\n")
        for line in text.split("\n"):
            line = line.strip()
            if not line:
                continue
            with self._lock:
                self.process_line(line)

    def release_all(self):
        with self._lock:
            try:
                self.keyboard.release_all()
            except Exception:
                pass
            if self.gamepad is not None:
                try:
                    self.gamepad.reset()
                except Exception:
                    pass

    def shutdown(self):
        self.release_all()


# ------------------------------------------------------------- listeners ----

class UdpListener(threading.Thread):
    """Приём UDP-пакетов (Wi-Fi)."""

    def __init__(self, port, server, stop_event):
        super().__init__(daemon=True, name="UdpListener")
        self.server = server
        self.stop_event = stop_event
        self.last_client = None
        self.packets = 0

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
        except OSError:
            pass
        self.sock.bind(("0.0.0.0", port))
        self.sock.settimeout(0.5)

    def run(self):
        while not self.stop_event.is_set():
            try:
                data, addr = self.sock.recvfrom(RECV_BUFFER)
            except socket.timeout:
                continue
            except OSError:
                break

            if not data:
                continue

            if addr != self.last_client:
                self.last_client = addr
                print("  [UDP] client connected: {}:{}".format(addr[0], addr[1]))

            self.packets += 1
            try:
                self.server.process_packet(data)
            except Exception as exc:
                print("  [!] UDP packet error: {}".format(exc))

        try:
            self.sock.close()
        except OSError:
            pass


class TcpListener(threading.Thread):
    """Приём TCP-потока (USB через adb reverse), кадры разделены '\\n'."""

    def __init__(self, port, server, stop_event):
        super().__init__(daemon=True, name="TcpListener")
        self.server = server
        self.stop_event = stop_event
        self.packets = 0
        self._count_lock = threading.Lock()

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        self.sock.bind(("0.0.0.0", port))
        self.sock.listen(4)
        self.sock.settimeout(0.5)

    def run(self):
        while not self.stop_event.is_set():
            try:
                conn, addr = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break

            try:
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass

            print("  [TCP] client connected: {}:{} (USB / adb reverse)".format(
                addr[0], addr[1]))

            worker = threading.Thread(
                target=self.handle_client,
                args=(conn, addr),
                daemon=True,
            )
            worker.start()

        try:
            self.sock.close()
        except OSError:
            pass

    def handle_client(self, conn, addr):
        buffer = b""
        conn.settimeout(0.5)
        try:
            while not self.stop_event.is_set():
                try:
                    chunk = conn.recv(8192)
                except socket.timeout:
                    continue
                except OSError:
                    break

                if not chunk:
                    break

                buffer += chunk
                while b"\n" in buffer:
                    line, buffer = buffer.split(b"\n", 1)
                    line = line.strip()
                    if not line:
                        continue
                    with self._count_lock:
                        self.packets += 1
                    try:
                        self.server.process_packet(line)
                    except Exception as exc:
                        print("  [!] TCP packet error: {}".format(exc))

                # Защита от мусора без разделителей.
                if len(buffer) > 16384:
                    buffer = b""
        finally:
            try:
                conn.close()
            except OSError:
                pass
            self.server.release_all()
            print("  [TCP] client disconnected: {}:{}".format(addr[0], addr[1]))


# ------------------------------------------------------------------ main ----

def get_local_ip():
    ip = ""

    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.settimeout(0.3)
        probe.connect(("8.8.8.8", 80))
        ip = probe.getsockname()[0]
    except OSError:
        ip = ""
    finally:
        try:
            probe.close()
        except OSError:
            pass

    if not ip or ip.startswith("127."):
        try:
            for candidate in socket.gethostbyname_ex(socket.gethostname())[2]:
                if not candidate.startswith("127."):
                    ip = candidate
                    break
        except OSError:
            pass

    return ip or "127.0.0.1"


def ask_mode():
    while True:
        try:
            raw = input(
                "  Select mode  [1] Keyboard + Mouse (SendInput, works in games)  "
                "[2] Xbox 360 gamepad (vgamepad): "
            ).strip()
        except (EOFError, KeyboardInterrupt):
            print()
            return None

        if raw == "1":
            return 1
        if raw == "2":
            return 2

        print("  Invalid input. Type 1 or 2.")


def main():
    ip = get_local_ip()

    print("=" * 70)
    print("  PC SERVER - Android -> Windows input bridge")
    print("=" * 70)
    print("  Local IPv4 : {}".format(ip))
    print("  UDP port   : {} (Wi-Fi)".format(UDP_PORT))
    print("  TCP port   : {} (USB via adb reverse tcp:5555 tcp:5555)".format(TCP_PORT))
    print("  Protocol   : KEY:<NAME>:<1|0>    MOUSE:<dx>:<dy>    WHEEL:<1|-1>")
    print("               XBTN:<NAME>:<1|0>   XAXIS:<NAME>:<-1.0..1.0>")
    print("  Verbose    : {} (add --verbose to log every packet)".format(VERBOSE))
    print("=" * 70)

    mode = ask_mode()
    if mode is None:
        print("  Cancelled.")
        return

    try:
        server = PcServer(mode)
    except RuntimeError as exc:
        print("  ERROR: {}".format(exc))
        return

    print("  Scan-code map loaded: {} keys".format(server.keyboard.key_count()))

    stop_event = threading.Event()

    udp_listener = None
    tcp_listener = None

    try:
        udp_listener = UdpListener(UDP_PORT, server, stop_event)
    except OSError as exc:
        print("  ERROR: cannot bind UDP {}: {}".format(UDP_PORT, exc))

    try:
        tcp_listener = TcpListener(TCP_PORT, server, stop_event)
    except OSError as exc:
        print("  ERROR: cannot bind TCP {}: {}".format(TCP_PORT, exc))

    if udp_listener is None and tcp_listener is None:
        print("  ERROR: no listener started, exiting.")
        server.shutdown()
        return

    if udp_listener is not None:
        udp_listener.start()
    if tcp_listener is not None:
        tcp_listener.start()

    if mode == 1:
        print("  Mode 1 active: keyboard + mouse via SendInput (scan codes).")
    else:
        print("  Mode 2 active: Xbox 360 gamepad via vgamepad "
              "(keyboard + mouse also work).")

    print("  Waiting for client...")
    print("    Wi-Fi : connect to {}:{} (UDP)".format(ip, UDP_PORT))
    print("    USB   : run start_usb.bat, then connect to 127.0.0.1:{} (TCP)".format(TCP_PORT))
    print("  Press Ctrl+C to stop.")
    print()

    try:
        while True:
            time.sleep(0.3)
    except KeyboardInterrupt:
        print("\n  Stopping server, releasing all inputs...")
    finally:
        stop_event.set()
        if udp_listener is not None:
            try:
                udp_listener.join(timeout=1.5)
            except Exception:
                pass
        if tcp_listener is not None:
            try:
                tcp_listener.join(timeout=1.5)
            except Exception:
                pass
        server.shutdown()

        udp_packets = udp_listener.packets if udp_listener is not None else 0
        tcp_packets = tcp_listener.packets if tcp_listener is not None else 0

        print("  UDP packets processed: {}".format(udp_packets))
        print("  TCP packets processed: {}".format(tcp_packets))
        print("  Server stopped.")


if __name__ == "__main__":
    main()
