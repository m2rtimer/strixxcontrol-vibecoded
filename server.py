#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
PC SERVER - Android -> Windows input bridge (UDP + TCP, port 5555)

Протокол (UTF-8, одна или несколько команд в датаграмме / на строку TCP):
    KEY:<NAME>:<1|0>            KEY:W:1, KEY:SPACE:0, KEY:MMB:1
    MOUSE:<dx>:<dy>             MOUSE:12:-5
    WHEEL:<steps>               WHEEL:1 (вверх), WHEEL:-1 (вниз)
    XBTN:<NAME>:<1|0>           XBTN:A:1, XBTN:RB:0
    XAXIS:<NAME>:<-1.0..1.0>    XAXIS:LX:0.75, XAXIS:RT:1.0
    DISCOVER_STRIXX             -> ответ STRIXX_SERVER:<Имя ПК>
    LAYOUT:<JSON>               раскладка для оверлея на ПК
    OVERLAY:ON|OFF              включить/выключить оверлей
    OVERLAY_ALPHA:<0.1..0.9>    прозрачность оверлея
    OVERLAY_MODE:<PC|PHONE>     масштабирование оверлея
    Макросы: KEY:SPACE;DELAY:30;KEY:LCTRL

Транспорты на одном порту 5555:
    UDP - Wi-Fi
    TCP - USB через "adb reverse tcp:5555 tcp:5555"

Режимы:
    1 - Клавиатура/Мышь (SendInput, аппаратные scan codes всех 104 клавиш)
    2 - Геймпад Xbox 360 (vgamepad) + клавиатура/мышь
"""

import ctypes
import json
import queue
import socket
import sys
import threading
import time

try:
    import tkinter as tk
except Exception:
    tk = None

PORT = 5555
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


# ------------------------------------------- SCAN CODE SET 1 (104 клавиши) --

def build_scan_map():
    """NAME -> (scan_code, is_extended)"""
    scan = {}

    letters = "QWERTYUIOPASDFGHJKLZXCVBNM"
    letter_codes = [
        0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19,
        0x1E, 0x1F, 0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26,
        0x2C, 0x2D, 0x2E, 0x2F, 0x30, 0x31, 0x32,
    ]
    for ch, code in zip(letters, letter_codes):
        scan[ch] = (code, False)

    digit_codes = [0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B]
    for i, code in enumerate(digit_codes):
        scan[str((i + 1) % 10)] = (code, False)

    f_scan = [0x3B, 0x3C, 0x3D, 0x3E, 0x3F, 0x40, 0x41, 0x42, 0x43, 0x44, 0x57, 0x58]
    for i, code in enumerate(f_scan):
        scan["F%d" % (i + 1)] = (code, False)

    scan.update({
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
        "UP": (0x48, True),
        "DOWN": (0x50, True),
        "LEFT": (0x4B, True),
        "RIGHT": (0x4D, True),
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
        "NUM0": (0x52, False),
        "NUM1": (0x4F, False),
        "NUM2": (0x50, False),
        "NUM3": (0x51, False),
        "NUM4": (0x4B, False),
        "NUM5": (0x4C, False),
        "NUM6": (0x4D, False),
        "NUM7": (0x47, False),
        "NUM8": (0x48, False),
        "NUM9": (0x49, False),
        "NUM_DOT": (0x53, False),
        "NUM_SUB": (0x4A, False),
        "NUM_ADD": (0x4E, False),
        "NUM_MUL": (0x37, False),
        "NUM_DIV": (0x35, True),
        "NUM_ENTER": (0x1C, True),
    })

    return scan


SCAN_MAP = build_scan_map()

MOUSE_BUTTONS = {
    "LMB": (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 0),
    "RMB": (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 0),
    "MMB": (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 0),
    "MB4": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 1),
    "MB5": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 2),
}


# ------------------------------------------------------ Клавиатура и мышь ----

class KeyboardMouse:
    def __init__(self):
        if sys.platform != "win32":
            raise RuntimeError("SendInput доступен только на Windows")

        self.user32 = ctypes.WinDLL("user32", use_last_error=True)

        self.SendInput = self.user32.SendInput
        self.SendInput.argtypes = (
            ctypes.c_uint,
            ctypes.POINTER(INPUT),
            ctypes.c_int,
        )
        self.SendInput.restype = ctypes.c_uint

        self.held = set()
        self.lock = threading.RLock()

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

    def _send_mouse_wheel(self, delta):
        inp = INPUT()
        inp.type = INPUT_MOUSE
        inp.u.mi.dx = 0
        inp.u.mi.dy = 0
        inp.u.mi.mouseData = delta & 0xFFFFFFFF
        inp.u.mi.dwFlags = MOUSEEVENTF_WHEEL
        inp.u.mi.time = 0
        inp.u.mi.dwExtraInfo = 0
        self._send(inp)

    def mouse_move(self, dx, dy):
        if dx == 0 and dy == 0:
            return
        dx = max(-20000, min(20000, int(dx)))
        dy = max(-20000, min(20000, int(dy)))

        inp = INPUT()
        inp.type = INPUT_MOUSE
        inp.u.mi.dx = dx
        inp.u.mi.dy = dy
        inp.u.mi.mouseData = 0
        inp.u.mi.dwFlags = MOUSEEVENTF_MOVE
        inp.u.mi.time = 0
        inp.u.mi.dwExtraInfo = 0
        self._send(inp)

    def wheel(self, steps):
        if steps == 0:
            return
        steps = max(-MAX_WHEEL_STEPS, min(MAX_WHEEL_STEPS, int(steps)))
        with self.lock:
            self._send_mouse_wheel(WHEEL_DELTA * steps)

    def key(self, name, down):
        n = name.upper()
        with self.lock:
            if down and n in self.held:
                return

            if n in MOUSE_BUTTONS:
                down_flag, up_flag, data = MOUSE_BUTTONS[n]
                if down:
                    self._send_mouse_button(down_flag, data)
                    self.held.add(n)
                else:
                    self._send_mouse_button(up_flag, data)
                    self.held.discard(n)
                return

            entry = SCAN_MAP.get(n)
            if entry is not None:
                scan_code, extended = entry
                self._send_scan(scan_code, extended, down)
                if down:
                    self.held.add(n)
                else:
                    self.held.discard(n)
                return

    def release_all(self):
        with self.lock:
            for name in list(self.held):
                try:
                    self.key(name, False)
                except Exception:
                    pass
            self.held.clear()


# ------------------------------------------------------- Геймпад Xbox 360 ----

class GamepadController:
    def __init__(self):
        try:
            import vgamepad as vg
        except ImportError as exc:
            raise RuntimeError(
                "vgamepad не установлен. Выполните: pip install vgamepad"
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

        self._state = {
            "LX": 0.0, "LY": 0.0,
            "RX": 0.0, "RY": 0.0,
            "LT": 0.0, "RT": 0.0,
        }
        self._held = set()
        self._lock = threading.RLock()

    def button(self, name, pressed):
        n = name.upper()
        btn = self._buttons.get(n)
        if btn is None:
            return False

        with self._lock:
            if pressed:
                self._pad.press_button(button=btn)
                self._held.add(n)
            else:
                self._pad.release_button(button=btn)
                self._held.discard(n)
            self._pad.update()
        return True

    def axis(self, name, value):
        n = name.upper()
        if n not in self._state:
            return False

        try:
            value = float(value)
        except (TypeError, ValueError):
            return False

        value = max(-1.0, min(1.0, value))

        with self._lock:
            if n == "LT":
                self._state[n] = max(0.0, value)
                self._pad.left_trigger(value=int(round(self._state[n] * 255.0)))
            elif n == "RT":
                self._state[n] = max(0.0, value)
                self._pad.right_trigger(value=int(round(self._state[n] * 255.0)))
            else:
                self._state[n] = value
                s = self._state
                self._pad.left_joystick(
                    x_value=int(round(s["LX"] * 32767.0)),
                    y_value=int(round(s["LY"] * 32767.0)),
                )
                self._pad.right_joystick(
                    x_value=int(round(s["RX"] * 32767.0)),
                    y_value=int(round(s["RY"] * 32767.0)),
                )
            self._pad.update()
        return True

    def reset(self):
        with self._lock:
            for n in list(self._held):
                btn = self._buttons.get(n)
                if btn is not None:
                    self._pad.release_button(button=btn)
            self._held.clear()

            for key in self._state:
                self._state[key] = 0.0

            self._pad.left_joystick(x_value=0, y_value=0)
            self._pad.right_joystick(x_value=0, y_value=0)
            self._pad.left_trigger(value=0)
            self._pad.right_trigger(value=0)
            self._pad.update()


# --------------------------------------------------------- Оверлей на ПК ----

class Overlay:
    """
    Клик-сквозное окно поверх всех окон (tkinter + WinAPI).

    Особенности:
      - overrideredirect, -topmost, -transparentcolor 'black';
      - WS_EX_LAYERED | WS_EX_TRANSPARENT через SetWindowLongW;
      - LAYOUT:<JSON> — раскладка с телефона;
      - OVERLAY:ON/OFF, OVERLAY_ALPHA:<0.1..0.9>, OVERLAY_MODE:<PC|PHONE>;
      - подсветка кнопок при нажатии (приходит в пакетах KEY/XBTN с ":1");
      - клавиша F9 скрывает/показывает оверлей.
    """

    def __init__(self):
        self.enabled = False
        self.hidden = False
        self.alpha = 0.5
        self.mode = "PC"

        self.layout = None
        self.pressed = set()

        self.q = queue.Queue()
        self.dirty = True

        self.root = None
        self.canvas = None
        self.width = 0
        self.height = 0

        self._f9_down = False
        self._available = tk is not None

    # ---------------------- потокобезопасные методы для сетевых потоков --

    def set_layout(self, payload):
        self.q.put(("layout", payload))

    def set_enabled(self, value):
        self.q.put(("enabled", bool(value)))

    def set_alpha(self, payload):
        self.q.put(("alpha", payload))

    def set_mode(self, payload):
        self.q.put(("mode", payload))

    def set_pressed(self, key, down):
        self.q.put(("press", (key, down)))

    # --------------------------------------------------------------- запуск --

    def run(self):
        if not self._available:
            print("  [!] tkinter недоступен: оверлей на ПК отключён.")
            while True:
                time.sleep(1.0)
            return

        self.root = tk.Tk()
        self.root.overrideredirect(True)
        self.root.attributes("-topmost", True)
        self.root.attributes("-transparentcolor", "black")
        self.root.configure(bg="black")

        self.width = self.root.winfo_screenwidth()
        self.height = self.root.winfo_screenheight()
        self.root.geometry("%dx%d+0+0" % (self.width, self.height))

        self.canvas = tk.Canvas(
            self.root,
            width=self.width,
            height=self.height,
            bg="black",
            highlightthickness=0,
        )
        self.canvas.pack(fill="both", expand=True)

        self.root.update_idletasks()
        self._make_click_through()

        self.root.after(30, self._poll)
        self.root.mainloop()

    def _make_click_through(self):
        try:
            hwnd = ctypes.windll.user32.GetParent(self.root.winfo_id())
            if not hwnd:
                hwnd = self.root.winfo_id()

            GWL_EXSTYLE = -20
            WS_EX_LAYERED = 0x00080000
            WS_EX_TRANSPARENT = 0x00000020

            style = ctypes.windll.user32.GetWindowLongW(hwnd, GWL_EXSTYLE)
            ctypes.windll.user32.SetWindowLongW(
                hwnd, GWL_EXSTYLE, style | WS_EX_LAYERED | WS_EX_TRANSPARENT
            )
        except Exception as exc:
            print("  [!] Не удалось сделать окно клик-сквозным: %s" % exc)

    # ------------------------------------------------------------- цикл --

    def _poll(self):
        try:
            while True:
                kind, payload = self.q.get_nowait()
                self._apply(kind, payload)
        except queue.Empty:
            pass

        try:
            vk = ctypes.windll.user32.GetAsyncKeyState(0x78)  # F9
            down = (vk & 0x8000) != 0
            if down and not self._f9_down:
                self.hidden = not self.hidden
                self.dirty = True
            self._f9_down = down
        except Exception:
            pass

        if self.dirty:
            self.dirty = False
            self._redraw()

        self.root.after(30, self._poll)

    def _apply(self, kind, payload):
        if kind == "layout":
            try:
                parsed = json.loads(payload)
                if isinstance(parsed, dict):
                    self.layout = parsed
                    self.dirty = True
            except Exception as exc:
                print("  [!] LAYOUT: некорректный JSON: %s" % exc)
        elif kind == "enabled":
            self.enabled = bool(payload)
            self.dirty = True
        elif kind == "alpha":
            try:
                value = float(payload)
                self.alpha = max(0.1, min(0.9, value))
            except (TypeError, ValueError):
                pass
            self.dirty = True
        elif kind == "mode":
            text = str(payload).strip().upper()
            self.mode = "PHONE" if text.startswith("PHONE") else "PC"
            self.dirty = True
        elif kind == "press":
            key, down = payload
            if down:
                self.pressed.add(key)
            else:
                self.pressed.discard(key)
            self.dirty = True

    # ---------------------------------------------------------- отрисовка --

    @staticmethod
    def _shade(color, alpha):
        r = int(color[1:3], 16)
        g = int(color[3:5], 16)
        b = int(color[5:7], 16)

        r = int(r * alpha)
        g = int(g * alpha)
        b = int(b * alpha)

        # Чистый чёрный цвет — это transparentcolor, поэтому чуть осветляем.
        if r + g + b < 24:
            r = max(r, 24)
            g = max(g, 24)
            b = max(b, 24)

        return "#%02x%02x%02x" % (r, g, b)

    def _redraw(self):
        if self.canvas is None:
            return

        self.canvas.delete("all")

        if not self.enabled or self.hidden or not self.layout:
            return

        sw = float(self.width)
        sh = float(self.height)

        aspect = 2.22
        try:
            aspect = float(self.layout.get("aspectRatio", 2.22))
        except (TypeError, ValueError):
            aspect = 2.22
        if aspect <= 0.1:
            aspect = 2.22

        if self.mode == "PHONE":
            ph = sh
            pw = sh * aspect
            if pw > sw:
                pw = sw
                ph = sw / aspect
            ox = (sw - pw) / 2.0
            oy = (sh - ph) / 2.0
        else:
            ox = 0.0
            oy = 0.0
            pw = sw
            ph = sh

        elements = self.layout.get("elements") or []
        for el in elements:
            try:
                x = float(el.get("xPct", 0.5))
                y = float(el.get("yPct", 0.5))
                w = float(el.get("widthPct", 0.08))
                h = float(el.get("heightPct", 0.14))
            except (TypeError, ValueError):
                continue

            try:
                a = float(el.get("alpha", 0.5))
            except (TypeError, ValueError):
                a = 0.5
            a = max(0.05, min(1.0, a)) * self.alpha

            cx = ox + x * pw
            cy = oy + y * ph
            ew = w * pw
            eh = h * ph

            x1 = cx - ew / 2.0
            y1 = cy - eh / 2.0
            x2 = cx + ew / 2.0
            y2 = cy + eh / 2.0

            if x2 < 0 or y2 < 0 or x1 > sw or y1 > sh:
                continue

            command = str(el.get("command", "") or "")
            key = command.split(";")[0].strip()
            is_pressed = key in self.pressed

            shape = str(el.get("shape", "CIRCLE")).upper()
            label = str(el.get("label", "") or "")

            if is_pressed:
                fill = self._shade("#00e5ff", max(0.55, a))
                outline = self._shade("#00e5ff", 1.0)
            else:
                fill = self._shade("#ffffff", max(0.18, a * 0.5))
                outline = self._shade("#ffffff", max(0.35, a))

            if shape == "SQUARE":
                self.canvas.create_rectangle(
                    x1, y1, x2, y2, fill=fill, outline=outline, width=2
                )
            else:
                self.canvas.create_oval(
                    x1, y1, x2, y2, fill=fill, outline=outline, width=2
                )

            if label:
                font_size = int(max(8, min(eh * 0.45, 18)))
                self.canvas.create_text(
                    cx,
                    cy,
                    text=label,
                    fill=self._shade("#ffffff", 1.0),
                    font=("Arial", font_size, "bold"),
                )


# ----------------------------------------------------------- PC-сервер ----

class PcServer:
    def __init__(self, mode, overlay):
        self.mode = mode
        self.overlay = overlay

        self.keyboard = KeyboardMouse()
        self.gamepad = GamepadController() if mode == 2 else None

        self._lock = threading.RLock()
        self._warned_gamepad = False

    # --------------------------------------------------------- разбор --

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

    def process_line(self, line):
        if line.startswith("LAYOUT:"):
            self.overlay.set_layout(line[len("LAYOUT:"):])
            return

        if line.startswith("OVERLAY_ALPHA:"):
            self.overlay.set_alpha(line[len("OVERLAY_ALPHA:"):].strip())
            return

        if line.startswith("OVERLAY_MODE:"):
            self.overlay.set_mode(line[len("OVERLAY_MODE:"):].strip())
            return

        if line.startswith("OVERLAY:"):
            value = line[len("OVERLAY:"):].strip().upper()
            self.overlay.set_enabled(value == "ON")
            return

        if ";" in line:
            self._run_macro(line)
            return

        parts = line.split(":")
        tag = parts[0].strip().upper()

        if tag == "KEY" and len(parts) == 3:
            name = parts[1].strip().upper()
            down = self._parse_state(parts[2])
            self.keyboard.key(name, down)
            self.overlay.set_pressed("KEY:" + name, down)
            if VERBOSE:
                print("  KEY %s %s" % (name, "DOWN" if down else "UP"))
            return

        if tag == "MOUSE" and len(parts) == 3:
            try:
                dx = int(round(float(parts[1])))
                dy = int(round(float(parts[2])))
            except ValueError:
                return
            self.keyboard.mouse_move(dx, dy)
            return

        if tag == "WHEEL" and len(parts) == 2:
            try:
                steps = int(float(parts[1]))
            except ValueError:
                return
            self.keyboard.wheel(steps)
            if VERBOSE:
                print("  WHEEL %d" % steps)
            return

        if tag == "XBTN" and len(parts) == 3:
            name = parts[1].strip().upper()
            down = self._parse_state(parts[2])
            if self.gamepad is None:
                if not self._warned_gamepad:
                    self._warned_gamepad = True
                    print("  [!] Пришёл пакет геймпада, но активен режим 1.")
                return
            self.gamepad.button(name, down)
            self.overlay.set_pressed("XBTN:" + name, down)
            if VERBOSE:
                print("  XBTN %s %s" % (name, "DOWN" if down else "UP"))
            return

        if tag == "XAXIS" and len(parts) == 3:
            name = parts[1].strip().upper()
            if self.gamepad is None:
                return
            self.gamepad.axis(name, parts[2].strip())
            return

        if VERBOSE:
            print("  [?] Неизвестный пакет: %r" % line)

    @staticmethod
    def _parse_state(raw):
        return raw.strip() in ("1", "true", "True", "TRUE", "down", "DOWN")

    # --------------------------------------------------------- макросы --

    def _run_macro(self, macro):
        worker = threading.Thread(
            target=self._macro_worker,
            args=(macro,),
            daemon=True,
        )
        worker.start()

        def _macro_worker(self, macro):
        parts = macro.split(";")
        for part in parts:
            token = part.strip()
            if not token:
                continue

            upper = token.upper()
            if upper.startswith("DELAY:"):
                try:
                    ms = int(float(token[len("DELAY:"):].strip()))
                except ValueError:
                    continue
                if ms > 0:
                    time.sleep(ms / 1000.0)
                continue

            try:
                self._macro_step(token)
            except Exception as exc:
                print("  [!] Ошибка макроса '%s': %s" % (token, exc))

    def _macro_step(self, token):
        fields = token.split(":")
        tag = fields[0].strip().upper()

        # KEY:SPACE (без состояния) -> короткий тап
        if tag == "KEY" and len(fields) == 2:
            name = fields[1].strip().upper()
            with self._lock:
                self.keyboard.key(name, True)
                self.overlay.set_pressed("KEY:" + name, True)
            time.sleep(0.03)
            with self._lock:
                self.keyboard.key(name, False)
                self.overlay.set_pressed("KEY:" + name, False)
            return

        # XBTN:A (без состояния) -> короткий тап
        if tag == "XBTN" and len(fields) == 2:
            name = fields[1].strip().upper()
            if self.gamepad is not None:
                with self._lock:
                    self.gamepad.button(name, True)
                    self.overlay.set_pressed("XBTN:" + name, True)
                time.sleep(0.03)
                with self._lock:
                    self.gamepad.button(name, False)
                    self.overlay.set_pressed("XBTN:" + name, False)
            return

        with self._lock:
            self.process_line(token)
    # ---------------------------------------------------------- очистка --

    def shutdown(self):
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


# ------------------------------------------------------ Сетевые слушатели --

class UdpListener(threading.Thread):
    def __init__(self, port, server, stop_event):
        super().__init__(daemon=True, name="UdpListener")
        self.server = server
        self.stop_event = stop_event
        self.packets = 0

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        try:
            self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
        except OSError:
            pass
        self.sock.bind(("0.0.0.0", port))
        self.sock.settimeout(0.3)

    def run(self):
        hostname = socket.gethostname()
        while not self.stop_event.is_set():
            try:
                data, addr = self.sock.recvfrom(RECV_BUFFER)
            except socket.timeout:
                continue
            except OSError:
                break

            if not data:
                continue

            text = data.decode("utf-8", errors="ignore").strip()
            if text.upper() == "DISCOVER_STRIXX":
                try:
                    reply = ("STRIXX_SERVER:" + hostname).encode("utf-8")
                    self.sock.sendto(reply, addr)
                    if VERBOSE:
                        print("  [UDP] DISCOVER_STRIXX from %s:%d -> replied" % (addr[0], addr[1]))
                except OSError as exc:
                    print("  [!] Не удалось ответить на DISCOVER: %s" % exc)
                continue

            self.packets += 1
            try:
                self.server.process_packet(data)
            except Exception as exc:
                print("  [!] UDP ошибка: %s" % exc)

        try:
            self.sock.close()
        except OSError:
            pass


class TcpListener(threading.Thread):
    def __init__(self, port, server, stop_event):
        super().__init__(daemon=True, name="TcpListener")
        self.server = server
        self.stop_event = stop_event
        self.packets = 0

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        self.sock.bind(("0.0.0.0", port))
        self.sock.listen(4)
        self.sock.settimeout(0.3)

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

            print("  [TCP] client connected: %s:%d (USB / adb reverse)" % (addr[0], addr[1]))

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
        conn.settimeout(0.3)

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
                    self.packets += 1
                    try:
                        self.server.process_packet(line)
                    except Exception as exc:
                        print("  [!] TCP ошибка: %s" % exc)

                if len(buffer) > 65536:
                    buffer = b""
        finally:
            try:
                conn.close()
            except OSError:
                pass
            self.server.shutdown()
            print("  [TCP] client disconnected: %s:%d" % (addr[0], addr[1]))


# --------------------------------------------------------------- утилиты ----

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
                "  Выбор режима  [1] Клавиатура + Мышь (SendInput)  "
                "[2] Геймпад Xbox 360 (vgamepad): "
            ).strip()
        except (EOFError, KeyboardInterrupt):
            print()
            return None

        if raw == "1":
            return 1
        if raw == "2":
            return 2

        print("  Неверный ввод. Введите 1 или 2.")


def main():
    ip = get_local_ip()

    print("=" * 70)
    print("  PC SERVER - Android -> Windows input bridge")
    print("=" * 70)
    print("  Локальный IPv4 : %s" % ip)
    print("  UDP порт       : %d (Wi-Fi)" % PORT)
    print("  TCP порт       : %d (USB: adb reverse tcp:%d tcp:%d)" % (PORT, PORT, PORT))
    print("  Протокол       : KEY:<NAME>:<1|0>  MOUSE:<dx>:<dy>  WHEEL:<steps>")
    print("                   XBTN:<NAME>:<1|0> XAXIS:<NAME>:<-1..1>")
    print("                   LAYOUT:<JSON>  OVERLAY:ON|OFF  OVERLAY_ALPHA:x  OVERLAY_MODE:PC|PHONE")
    print("  Макросы        : KEY:SPACE;DELAY:30;KEY:LCTRL")
    print("  Подробный лог  : %s (добавьте --verbose)" % VERBOSE)
    print("=" * 70)

    mode = ask_mode()
    if mode is None:
        print("  Отменено.")
        return

    overlay = Overlay()
    try:
        server = PcServer(mode, overlay)
    except RuntimeError as exc:
        print("  ОШИБКА: %s" % exc)
        return

    print("  Scan-code таблица: %d клавиш" % len(SCAN_MAP))
    print("  Оверлей на ПК: %s" % ("доступен" if overlay._available else "недоступен (нет tkinter)"))
    print("  Клавиша F9 скрывает/показывает оверлей.")
    print()

    stop_event = threading.Event()

    udp_listener = None
    tcp_listener = None

    try:
        udp_listener = UdpListener(PORT, server, stop_event)
    except OSError as exc:
        print("  ОШИБКА: не удалось занять UDP %d: %s" % (PORT, exc))

    try:
        tcp_listener = TcpListener(PORT, server, stop_event)
    except OSError as exc:
        print("  ОШИБКА: не удалось занять TCP %d: %s" % (PORT, exc))

    if udp_listener is None and tcp_listener is None:
        print("  ОШИБКА: ни один слушатель не запущен.")
        server.shutdown()
        return

    if udp_listener is not None:
        udp_listener.start()
    if tcp_listener is not None:
        tcp_listener.start()

    if mode == 1:
        print("  Режим 1: клавиатура + мышь через SendInput (scan codes).")
    else:
        print("  Режим 2: геймпад Xbox 360 через vgamepad (+ клавиатура/мышь).")

    print("  Ожидание клиента:")
    print("    Wi-Fi : %s:%d (UDP)" % (ip, PORT))
    print("    USB   : 127.0.0.1:%d (TCP, запустите start_usb.bat)" % PORT)
    print("  Ctrl+C — остановка сервера.")
    print()

    try:
        overlay.run()
    except KeyboardInterrupt:
        print("\n  Остановка сервера, отпускаю все клавиши...")
    finally:
        stop_event.set()
        server.shutdown()

        if udp_listener is not None:
            try:
                udp_listener.join(timeout=1.0)
            except Exception:
                pass
        if tcp_listener is not None:
            try:
                tcp_listener.join(timeout=1.0)
            except Exception:
                pass

        udp_packets = udp_listener.packets if udp_listener is not None else 0
        tcp_packets = tcp_listener.packets if tcp_listener is not None else 0

        print("  UDP пакетов: %d" % udp_packets)
        print("  TCP пакетов: %d" % tcp_packets)
        print("  Сервер остановлен.")


if __name__ == "__main__":
    main()
