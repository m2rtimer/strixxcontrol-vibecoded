#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
setup_project.py — разворачивает проект StrixX Gamepad (PC-сервер + Android-клиент).

Запуск:
    python setup_project.py

Скрипт безопасен к повторному запуску: файлы перезаписываются,
существующие каталоги не ломаются (exist_ok=True).
"""

import os

PROJECT_ROOT = os.path.dirname(os.path.abspath(__file__))


def write_file(relative_path: str, content: str) -> None:
    """Создаёт каталоги и записывает файл в UTF-8 с переводами строк LF."""
    normalized = relative_path.replace("/", os.sep)
    full_path = os.path.join(PROJECT_ROOT, normalized)
    directory = os.path.dirname(full_path)

    if directory:
        os.makedirs(directory, exist_ok=True)

    data = content
    if data.startswith("\n"):
        data = data[1:]
    if not data.endswith("\n"):
        data += "\n"

    with open(full_path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(data)

    size = len(data.encode("utf-8"))
    print("  [ok] {:<62} {:>8} байт".format(relative_path, size))


# ---------------------------------------------------------------- server.py ---

SERVER_PY = r'''
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
PC SERVER - Android -> Windows input bridge (UDP, port 5555)

Protocol (UTF-8, one or more commands per datagram, separated by \n):
    KEY:<NAME>:<1|0>            KEY:W:1, KEY:SPACE:0, KEY:LMB:1
    MOUSE:<dx>:<dy>             MOUSE:12:-5
    XBTN:<NAME>:<1|0>           XBTN:A:1, XBTN:RB:0
    XAXIS:<NAME>:<-1.0..1.0>    XAXIS:LX:0.75, XAXIS:RT:1.0

Modes:
    1 - Keyboard + Mouse via Windows API (ctypes + SendInput), works inside games
    2 - Xbox 360 gamepad via vgamepad (ViGEmBus), plus keyboard + mouse
"""

import ctypes
import socket
import sys

UDP_PORT = 5555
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


def build_key_map():
    """NAME -> (virtual_key_code, is_extended_key)"""
    keys = {}

    for ch in "ABCDEFGHIJKLMNOPQRSTUVWXYZ":
        keys[ch] = (ord(ch), False)

    for ch in "0123456789":
        keys[ch] = (ord(ch), False)

    for i in range(1, 25):
        keys["F{}".format(i)] = (0x70 + i - 1, False)

    for i in range(10):
        keys["NUMPAD{}".format(i)] = (0x60 + i, False)

    special = {
        "SPACE": (0x20, False),
        "ENTER": (0x0D, False),
        "RETURN": (0x0D, False),
        "ESC": (0x1B, False),
        "ESCAPE": (0x1B, False),
        "TAB": (0x09, False),
        "BACKSPACE": (0x08, False),
        "CAPSLOCK": (0x14, False),
        "CAPS": (0x14, False),
        "SHIFT": (0xA0, False),
        "LSHIFT": (0xA0, False),
        "RSHIFT": (0xA1, False),
        "CTRL": (0xA2, False),
        "CONTROL": (0xA2, False),
        "LCTRL": (0xA2, False),
        "LCONTROL": (0xA2, False),
        "RCTRL": (0xA3, True),
        "RCONTROL": (0xA3, True),
        "ALT": (0xA4, False),
        "LALT": (0xA4, False),
        "RALT": (0xA5, True),
        "WIN": (0x5B, True),
        "LWIN": (0x5B, True),
        "RWIN": (0x5C, True),
        "MENU": (0x5D, True),
        "APPS": (0x5D, True),
        "PRINTSCREEN": (0x2C, True),
        "PRTSC": (0x2C, True),
        "SCROLLLOCK": (0x91, False),
        "PAUSE": (0x13, False),
        "NUMLOCK": (0x90, True),
        "INSERT": (0x2D, True),
        "INS": (0x2D, True),
        "DELETE": (0x2E, True),
        "DEL": (0x2E, True),
        "HOME": (0x24, True),
        "END": (0x23, True),
        "PAGEUP": (0x21, True),
        "PGUP": (0x21, True),
        "PAGEDOWN": (0x22, True),
        "PGDN": (0x22, True),
        "UP": (0x26, True),
        "DOWN": (0x28, True),
        "LEFT": (0x25, True),
        "RIGHT": (0x27, True),
        "GRAVE": (0xC0, False),
        "TILDE": (0xC0, False),
        "MINUS": (0xBD, False),
        "EQUALS": (0xBB, False),
        "PLUS": (0xBB, False),
        "LBRACKET": (0xDB, False),
        "RBRACKET": (0xDD, False),
        "BACKSLASH": (0xDC, False),
        "SEMICOLON": (0xBA, False),
        "APOSTROPHE": (0xDE, False),
        "QUOTE": (0xDE, False),
        "COMMA": (0xBC, False),
        "PERIOD": (0xBE, False),
        "DOT": (0xBE, False),
        "SLASH": (0xBF, False),
        "MULTIPLY": (0x6A, False),
        "ADD": (0x6B, False),
        "SUBTRACT": (0x6D, False),
        "DECIMAL": (0x6E, False),
        "DIVIDE": (0x6F, True),
        "VOLUMEUP": (0xAF, True),
        "VOLUMEDOWN": (0xAE, True),
        "VOLUMEMUTE": (0xAD, True),
        "MEDIANEXT": (0xB0, True),
        "MEDIAPREV": (0xB1, True),
        "MEDIAPLAY": (0xB3, True),
        "MEDIASTOP": (0xB2, True),
        "BROWSERBACK": (0xA6, True),
        "BROWSERFORWARD": (0xA7, True),
        "BROWSERREFRESH": (0xA8, True),
    }

    keys.update(special)
    return keys


class WindowsInput:
    """Keyboard + mouse injection through user32!SendInput."""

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

        self.MapVirtualKey = self.user32.MapVirtualKeyW
        self.MapVirtualKey.argtypes = (ctypes.c_uint, ctypes.c_uint)
        self.MapVirtualKey.restype = ctypes.c_uint

        self._key_map = build_key_map()
        self._held = set()

        self._mouse_buttons = {
            "LMB": (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 0),
            "LEFT": (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 0),
            "RMB": (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 0),
            "RIGHTBUTTON": (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 0),
            "MMB": (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 0),
            "MIDDLE": (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 0),
            "MB4": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 1),
            "MB5": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 2),
            "XBUTTON1": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 1),
            "XBUTTON2": (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 2),
        }

        self._wheel = {
            "WHEELUP": (MOUSEEVENTF_WHEEL, WHEEL_DELTA),
            "WHEELDOWN": (MOUSEEVENTF_WHEEL, -WHEEL_DELTA),
            "WHEELLEFT": (MOUSEEVENTF_HWHEEL, -WHEEL_DELTA),
            "WHEELRIGHT": (MOUSEEVENTF_HWHEEL, WHEEL_DELTA),
        }

        # "LEFT" / "RIGHT" as arrows vs. mouse buttons: arrows are resolved first below.
        self._arrow_alias = {"LEFT", "RIGHT"}

    def _send(self, inp):
        self.SendInput(1, ctypes.byref(inp), ctypes.sizeof(INPUT))

    def _send_key(self, vk, extended, down):
        scan = self.MapVirtualKey(vk, 0)

        flags = 0
        if scan:
            flags |= KEYEVENTF_SCANCODE
        if extended:
            flags |= KEYEVENTF_EXTENDEDKEY
        if not down:
            flags |= KEYEVENTF_KEYUP

        inp = INPUT()
        inp.type = INPUT_KEYBOARD
        inp.u.ki.wVk = 0 if scan else vk
        inp.u.ki.wScan = scan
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

    def _lookup(self, name):
        """Returns ('key', vk, extended) | ('mouse', down_flag, up_flag, data) | ('wheel', flag, delta) | None"""
        n = name.upper()

        if n in self._wheel:
            flag, delta = self._wheel[n]
            return ("wheel", flag, delta)

        if n in self._arrow_alias:
            vk, ext = self._key_map[n]
            return ("key", vk, ext)

        entry = self._key_map.get(n)
        if entry is not None:
            return ("key", entry[0], entry[1])

        if n in self._mouse_buttons:
            down_flag, up_flag, data = self._mouse_buttons[n]
            return ("mouse", down_flag, up_flag, data)

        return None

    def key_down(self, name):
        n = name.upper()
        desc = self._lookup(n)
        if desc is None:
            return False

        if n in self._held:
            return True

        if desc[0] == "key":
            self._send_key(desc[1], desc[2], True)
        elif desc[0] == "mouse":
            self._send_mouse_button(desc[1], desc[3])
        else:
            self._send_mouse_wheel(desc[1], desc[2])

        self._held.add(n)
        return True

    def key_up(self, name):
        n = name.upper()
        desc = self._lookup(n)
        if desc is None:
            return False

        if desc[0] == "key":
            self._send_key(desc[1], desc[2], False)
        elif desc[0] == "mouse":
            self._send_mouse_button(desc[2], desc[3])

        self._held.discard(n)
        return True

    def release_all(self):
        for name in list(self._held):
            try:
                self.key_up(name)
            except Exception:
                pass
        self._held.clear()

    def held_count(self):
        return len(self._held)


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
        self._client = None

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

    def _process_mouse(self, raw_dx, raw_dy):
        try:
            dx = int(round(float(raw_dx)))
            dy = int(round(float(raw_dy)))
        except (TypeError, ValueError):
            return
        self.keyboard.mouse_move(dx, dy)
        if VERBOSE:
            print("  MOUSE {} {}".format(dx, dy))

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

        if tag == "XBTN" and len(parts) == 3:
            self._process_xbtn(parts[1].strip().upper(), parts[2])
            return

        if tag == "XAXIS" and len(parts) == 3:
            self._process_xaxis(parts[1].strip().upper(), parts[2].strip())
            return

        if VERBOSE:
            print("  [?] Unknown packet: {!r}".format(line))

    def process_packet(self, data):
        text = data.decode("utf-8", errors="ignore")
        text = text.replace("\r", "\n")
        for line in text.split("\n"):
            self.process_line(line)

    def shutdown(self):
        try:
            self.keyboard.release_all()
        except Exception:
            pass
        if self.gamepad is not None:
            try:
                self.gamepad.reset()
            except Exception:
                pass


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
    print("  UDP port   : {}".format(UDP_PORT))
    print("  Protocol   : KEY:<NAME>:<1|0>    MOUSE:<dx>:<dy>")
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

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)

    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
    except OSError:
        pass

    try:
        sock.bind(("0.0.0.0", UDP_PORT))
    except OSError as exc:
        print("  ERROR: cannot bind UDP {}: {}".format(UDP_PORT, exc))
        sock.close()
        return

    sock.settimeout(0.5)

    if mode == 1:
        print("  Mode 1 active: keyboard + mouse via SendInput.")
    else:
        print("  Mode 2 active: Xbox 360 gamepad via vgamepad "
              "(keyboard + mouse also work).")

    print("  Waiting for client on {}:{} ... (Ctrl+C to stop)".format(ip, UDP_PORT))
    print()

    last_client = None
    packets = 0

    try:
        while True:
            try:
                data, addr = sock.recvfrom(RECV_BUFFER)
            except socket.timeout:
                continue
            except KeyboardInterrupt:
                raise
            except OSError:
                continue

            if not data:
                continue

            if addr != last_client:
                last_client = addr
                print("  Client connected: {}:{}".format(addr[0], addr[1]))

            packets += 1
            try:
                server.process_packet(data)
            except KeyboardInterrupt:
                raise
            except Exception as exc:
                print("  [!] Packet error: {}".format(exc))

    except KeyboardInterrupt:
        print("\n  Stopping server, releasing all inputs...")

    finally:
        server.shutdown()
        try:
            sock.close()
        except OSError:
            pass
        print("  Packets processed: {}".format(packets))
        print("  Server stopped.")


if __name__ == "__main__":
    main()
'''


# ----------------------------------------------------------------- Gradle ---

SETTINGS_GRADLE = r"""
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.9.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "StrixXGamepad"
include(":app")
"""


ROOT_BUILD_GRADLE = r"""
plugins {
    id("com.android.application") version "8.13.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.0" apply false
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
"""


GRADLE_PROPERTIES = r"""
org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
android.useAndroidX=true
"""


APP_BUILD_GRADLE = r"""
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.strixx.gamepad"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.strixx.gamepad"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.addAll("-Xjvm-default=all")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.code.gson:gson:2.11.0")

    debugImplementation("androidx.lifecycle:lifecycle-repository:2.8.7")
}
"""


# ------------------------------------------------------------ AndroidManifest ---

ANDROID_MANIFEST = r"""
<?xml version="1.0" encoding="utf-8"?>
<manifest
    xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <!-- Сетевой доступ по UDP к PC-серверу (порт 5555) -->
    <uses-permission android:name="android.permission.INTERNET" />

    <!-- Определение локального IP / статуса сети для подсказки адреса ПК -->
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />

    <!-- Гироскоп и акселерометр на высокой частоте (>200 Гц) для мыши/обзора -->
    <uses-permission android:name="android.permission.HIGH_SAMPLING_RATE_SENSORS" />

    <!-- Экран обязательно сенсорный; гироскоп и акселерометр — опционально -->
    <uses-feature
        android:name="android.hardware.touchscreen"
        android:required="true" />
    <uses-feature
        android:name="android.hardware.sensor.gyroscope"
        android:required="false" />
    <uses-feature
        android:name="android.hardware.sensor.accelerometer"
        android:required="false" />
    <uses-feature
        android:name="android.hardware.gamepad"
        android:required="false" />

    <application
        android:allowBackup="true"
        android:dataExtractionRules="@xml/data_extraction_rules"
        android:enableOnBackInvokedCallback="true"
        android:fullBackupContent="@xml/backup_rules"
        android:hardwareAccelerated="true"
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name"
        android:roundIcon="@mipmap/ic_launcher_round"
        android:supportsRtl="true"
        android:theme="@style/Theme.StrixXGamepad"
        tools:targetApi="37">

        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:label="@string/app_name"
            android:launchMode="singleTask"
            android:screenOrientation="sensorLandscape"
            android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden|density|uiMode|fontScale"
            android:theme="@style/Theme.StrixXGamepad"
            android:windowSoftInputMode="stateAlwaysHidden|adjustNothing">

            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>

        </activity>

    </application>

</manifest>
"""


# ------------------------------------------------------------- Kotlin: net ---

UDP_CLIENT_KT = r"""
package com.strixx.gamepad

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Неблокирующий UDP-отправитель.
 *
 * Все операции ввода-вывода выполняются в одном фоновом потоке (ExecutorService),
 * поэтому вызовы [send] безопасны с UI-потока: NetworkOnMainThreadException невозможен.
 *
 * Особенности:
 *  - очередь пакетов ограничена [MAX_QUEUE]; при переполнении выбрасывается самый старый
 *    пакет, а не самый свежий (для управления в реальном времени важнее актуальность);
 *  - один вызов [send] не создаёт задачу в executor-е, если задача-дренажер уже запланирована
 *    (coalescing) — при 100+ пакетах/с это снижает накладные расходы;
 *  - сокет создаётся лениво в фоновом потоке, при ошибке отправки закрывается и
 *    пересоздаётся автоматически;
 *  - адрес назначения кэшируется (DNS не дёргается на каждый пакет) и может быть
 *    изменён на лету из UI через [setTarget].
 */
class UdpClient(
    host: String = DEFAULT_HOST,
    port: Int = DEFAULT_PORT
) {

    companion object {
        const val DEFAULT_HOST: String = "127.0.0.1"
        const val DEFAULT_PORT: Int = 5555
        const val MAX_QUEUE: Int = 256
        private const val SEND_BUFFER_SIZE: Int = 1 shl 16
        private const val TAG: String = "UdpClient"
    }

    private val lock = Any()
    private val queue = ArrayDeque<String>()
    private var drainScheduled = false

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "UdpClient-TX").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 2
        }
    }

    @Volatile
    private var targetHost: String = host.trim()

    @Volatile
    private var targetPort: Int = port

    @Volatile
    private var closed: Boolean = false

    // Доступ к сокету и кэшу адреса происходит только из потока executor-а.
    private var socket: DatagramSocket? = null
    private var cachedAddress: InetAddress? = null
    private var cachedAddressHost: String? = null

    val packetsSent: AtomicLong = AtomicLong(0L)
    val packetsDropped: AtomicLong = AtomicLong(0L)
    val bytesSent: AtomicLong = AtomicLong(0L)
    val sendErrors: AtomicLong = AtomicLong(0L)

    val host: String
        get() = targetHost

    val port: Int
        get() = targetPort

    val isClosed: Boolean
        get() = closed

    /**
     * Меняет адрес назначения на лету. Уже стоящие в очереди пакеты отбрасываются,
     * чтобы старый адрес не получил мусор после переключения.
     */
    fun setTarget(host: String, port: Int = targetPort) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            Log.w(TAG, "setTarget: пустой адрес, отклонено")
            return
        }
        val validPort = if (port in 1..65535) port else DEFAULT_PORT
        targetHost = cleanHost
        targetPort = validPort
        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }
    }

    /** Ставит пакет в очередь на отправку. Не блокирует вызывающий поток. */
    fun send(message: String) {
        if (closed || message.isEmpty()) return

        var dropped = false
        synchronized(lock) {
            if (queue.size >= MAX_QUEUE) {
                queue.pollFirst()
                dropped = true
            }
            queue.addLast(message)
        }
        if (dropped) {
            packetsDropped.incrementAndGet()
        }
        scheduleDrain()
    }

    /** Атомарно (в рамках одного сообщения) отправляет несколько строк. */
    fun sendAll(messages: List<String>) {
        if (closed || messages.isEmpty()) return
        var dropped = false
        synchronized(lock) {
            for (message in messages) {
                if (message.isEmpty()) continue
                if (queue.size >= MAX_QUEUE) {
                    queue.pollFirst()
                    dropped = true
                }
                queue.addLast(message)
            }
        }
        if (dropped) {
            packetsDropped.incrementAndGet()
        }
        scheduleDrain()
    }

    fun pendingCount(): Int = synchronized(lock) { queue.size }

    fun clearQueue() {
        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }
    }

    /**
     * Ожидает, пока очередь будет отправлена.
     * Возвращает true, если все пакеты успели уйти за [timeoutMs].
     */
    fun flush(timeoutMs: Long = 300L): Boolean {
        if (closed) return false
        return try {
            val future = executor.submit { }
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (e: Exception) {
            Log.w(TAG, "flush: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /**
     * Останавливает отправитель. Вызывать из onDestroy/onStop.
     * Поток — daemon, поэтому даже при отмене он не удержит процесс.
     */
    fun close() {
        if (closed) return
        closed = true
        synchronized(lock) {
            queue.clear()
            drainScheduled = false
        }
        try {
            executor.execute { closeSocketInternal() }
        } catch (e: RejectedExecutionException) {
            closeSocketInternal()
        }
        executor.shutdown()
    }

    // ------------------------------------------------------------- internal --

    private fun scheduleDrain() {
        var needSchedule = false
        synchronized(lock) {
            if (!drainScheduled) {
                drainScheduled = true
                needSchedule = true
            }
        }
        if (!needSchedule) return

        try {
            executor.execute { drain() }
        } catch (e: RejectedExecutionException) {
            synchronized(lock) { drainScheduled = false }
        }
    }

    private fun drain() {
        while (true) {
            val message = synchronized(lock) {
                if (queue.isEmpty()) {
                    drainScheduled = false
                    null
                } else {
                    queue.pollFirst()
                }
            } ?: return

            transmit(message)
        }
    }

    private fun transmit(message: String) {
        if (closed) return

        val hostSnapshot = targetHost
        val portSnapshot = targetPort

        try {
            val address = resolve(hostSnapshot)
            val payload = message.toByteArray(StandardCharsets.UTF_8)
            val packet = DatagramPacket(payload, payload.size, address, portSnapshot)

            val sock = ensureSocket()
            sock.send(packet)

            packetsSent.incrementAndGet()
            bytesSent.addAndGet(payload.size.toLong())
        } catch (e: Exception) {
            sendErrors.incrementAndGet()
            Log.w(TAG, "Ошибка отправки в $hostSnapshot:$portSnapshot — ${e.message}")
            closeSocketInternal()
        }
    }

    private fun resolve(host: String): InetAddress {
        val cached = cachedAddress
        if (cached != null && cachedAddressHost == host) {
            return cached
        }
        val resolved = InetAddress.getByName(host)
        cachedAddress = resolved
        cachedAddressHost = host
        return resolved
    }

    private fun ensureSocket(): DatagramSocket {
        val existing = socket
        if (existing != null && !existing.isClosed) {
            return existing
        }
        val created = DatagramSocket()
        try {
            created.sendBufferSize = SEND_BUFFER_SIZE
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось выставить SO_SNDBUF: ${e.message}")
        }
        try {
            created.broadcast = false
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось выставить broadcast: ${e.message}")
        }
        socket = created
        return created
    }

    private fun closeSocketInternal() {
        val current = socket
        socket = null
        if (current != null) {
            try {
                current.close()
            } catch (e: Exception) {
                Log.w(TAG, "Ошибка закрытия сокета: ${e.message}")
            }
        }
    }
}
"""


GYRO_CONTROLLER_KT = r"""
package com.strixx.gamepad

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Гироскоп -> пакеты протокола.
 *
 * Два режима ([Mode]):
 *  - MOUSE   : интегрирует угловую скорость по времени и отправляет относительный сдвиг
 *              "MOUSE:<dx>:<dy>" (с накоплением дробной части, чтобы не терять мелкие движения);
 *  - GAMEPAD : отправляет "XAXIS:RX:<float>" и "XAXIS:RY:<float>" (правый стик Xbox).
 *
 * Обработка сигнала:
 *  1) калибровка нуля (bias) по N сэмплам в покое — [startCalibration];
 *  2) low-pass фильтр (коэффициент [smoothing], 0.01..1.0 — меньше = сильнее сглаживание);
 *  3) deadzone с ремасштабированием ([deadZone] в рад/с) — убирает дрожание, не съедая диапазон;
 *  4) чувствительность по осям ([sensitivityX], [sensitivityY]) и инверсия ([invertX], [invertY]);
 *  5) опциональная перестановка осей ([swapAxes]) — для тех, кому удобнее "yaw -> X".
 *
 * Потокобезопасность: [start], [stop], сеттеры можно вызывать с UI-потока;
 * [onSensorChanged] вызывается системой в основном потоке (listener зарегистрирован без Handler),
 * поэтому гонок с UI нет. Счётчики/состояние помечены @Volatile для чтения из UI.
 */
class GyroController(
    context: Context,
    private val sink: (String) -> Unit = {}
) : SensorEventListener {

    enum class Mode {
        MOUSE,
        GAMEPAD
    }

    companion object {
        private const val TAG: String = "GyroController"
        private const val MIN_DT: Float = 0.001f
        private const val MAX_DT: Float = 0.100f
        private const val DEFAULT_CALIBRATION_SAMPLES: Int = 60
        private const val MAX_ACCUMULATOR: Float = 4000f
    }

    private val appContext: Context = context.applicationContext

    private val sensorManager: SensorManager? =
        appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val gyroscope: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val calibrationLock = Any()

    val isAvailable: Boolean
        get() = sensorManager != null && gyroscope != null

    // ------------------------------------------------------------- настройки --

    var mode: Mode = Mode.MOUSE
        set(value) {
            if (field == value) return
            val wasGamepad = field == Mode.GAMEPAD
            field = value
            resetFilterState()
            if (wasGamepad) {
                sendNeutralGamepad()
            }
        }

    /** Множитель чувствительности по оси X гироскопа. */
    var sensitivityX: Float = 1.0f

    /** Множитель чувствительности по оси Y гироскопа. */
    var sensitivityY: Float = 1.0f

    var invertX: Boolean = false

    var invertY: Boolean = false

    /** Меняет оси местами (гироскоп Y -> горизонталь, гироскоп X -> вертикаль). */
    var swapAxes: Boolean = false

    /** Порог мёртвой зоны в рад/с (0..0.99). */
    var deadZone: Float = 0.020f
        set(value) {
            field = value.coerceIn(0f, 0.99f)
        }

    /** Коэффициент low-pass фильтра (0.01 — максимальное сглаживание, 1.0 — выключен). */
    var smoothing: Float = 0.35f
        set(value) {
            field = value.coerceIn(0.01f, 1f)
        }

    /** Пикселей на радиан для режима MOUSE. */
    var mousePixelsPerRadian: Float = 1100f
        set(value) {
            field = value.coerceIn(50f, 20000f)
        }

    /** Максимальный сдвиг мыши за один пакет, пикселей. */
    var maxMousePerPacket: Int = 90
        set(value) {
            field = value.coerceIn(1, 2000)
        }

    /** Множитель рад/с -> значение стика для режима GAMEPAD. */
    var gamepadScale: Float = 1.60f
        set(value) {
            field = value.coerceIn(0.1f, 10f)
        }

    /** Минимальное изменение значения стика, при котором отправляется XAXIS. */
    var gamepadEpsilon: Float = 0.015f
        set(value) {
            field = value.coerceIn(0.001f, 0.5f)
        }

    /** Частота опроса: SensorManager.SENSOR_DELAY_FASTEST / _GAME / _UI. */
    var sensorDelay: Int = SensorManager.SENSOR_DELAY_GAME

    /** Необязательный колбэк для отрисовки индикаторов в UI. */
    var onSample: ((Float, Float) -> Unit)? = null

    // --------------------------------------------------------------- state ---

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var calibrating: Boolean = false

    @Volatile
    private var biasX: Float = 0f

    @Volatile
    private var biasY: Float = 0f

    @Volatile
    private var lastOutputX: Float = 0f

    @Volatile
    private var lastOutputY: Float = 0f

    private var filteredX: Float = 0f
    private var filteredY: Float = 0f
    private var accumulatorX: Float = 0f
    private var accumulatorY: Float = 0f
    private var lastTimestampNs: Long = 0L
    private var lastSentRX: Float = Float.NaN
    private var lastSentRY: Float = Float.NaN

    private var calibrationTarget: Int = DEFAULT_CALIBRATION_SAMPLES
    private var calibrationLeft: Int = 0
    private var calibrationSumX: Float = 0f
    private var calibrationSumY: Float = 0f

    val isRunning: Boolean
        get() = running

    val isCalibrating: Boolean
        get() = calibrating

    val outputX: Float
        get() = lastOutputX

    val outputY: Float
        get() = lastOutputY

    // ------------------------------------------------------------ управление --

    /** Регистрирует слушатель. Возвращает false, если гироскопа нет. */
    @Synchronized
    fun start(): Boolean {
        if (running) return true

        val manager = sensorManager
        val sensor = gyroscope
        if (manager == null || sensor == null) {
            Log.w(TAG, "Гироскоп недоступен на этом устройстве")
            return false
        }

        resetFilterState()
        val registered = manager.registerListener(this, sensor, sensorDelay)
        running = registered

        if (!registered) {
            Log.w(TAG, "registerListener вернул false")
        }
        return registered
    }

    /** Снимает регистрацию и обнуляет состояние стиков. */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        try {
            sensorManager?.unregisterListener(this)
        } catch (e: Exception) {
            Log.w(TAG, "unregisterListener: ${e.message}")
        }
        if (mode == Mode.GAMEPAD) {
            sendNeutralGamepad()
        }
        resetFilterState()
    }

    /**
     * Запускает оценку нуля. На время калибровки пакеты не отправляются:
     * устройство должно лежать неподвижно ~1–2 секунды.
     */
    fun startCalibration(samples: Int = DEFAULT_CALIBRATION_SAMPLES) {
        val count = if (samples < 10) 10 else samples
        synchronized(calibrationLock) {
            calibrationTarget = count
            calibrationLeft = count
            calibrationSumX = 0f
            calibrationSumY = 0f
            calibrating = true
        }
        Log.d(TAG, "Калибровка запущена: $count сэмплов")
    }

    fun cancelCalibration() {
        synchronized(calibrationLock) {
            calibrating = false
            calibrationLeft = 0
            calibrationSumX = 0f
            calibrationSumY = 0f
        }
    }

    fun resetBias() {
        biasX = 0f
        biasY = 0f
        Log.d(TAG, "Bias сброшен")
    }

    fun getBiasX(): Float = biasX

    fun getBiasY(): Float = biasY

    /** Принудительно отправляет нейтральное положение правого стика. */
    fun sendNeutralGamepad() {
        sink("XAXIS:RX:0.000")
        sink("XAXIS:RY:0.000")
        lastSentRX = 0f
        lastSentRY = 0f
        lastOutputX = 0f
        lastOutputY = 0f
    }

    fun release() {
        stop()
        cancelCalibration()
        onSample = null
    }

    // ---------------------------------------------------------- SensorEventListener --

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        val sensor = event.sensor ?: return
        if (sensor.type != Sensor.TYPE_GYROSCOPE) return
        if (!running) return

        val values = event.values ?: return
        if (values.size < 2) return

        val rawX = values[0]
        val rawY = values[1]

        if (calibrating) {
            handleCalibrationSample(rawX, rawY)
            return
        }

        val nowNs = event.timestamp
        val dtSeconds: Float = if (lastTimestampNs == 0L) {
            MIN_DT
        } else {
            ((nowNs - lastTimestampNs) / 1_000_000_000.0).toFloat()
        }
        lastTimestampNs = nowNs
        val safeDt = dtSeconds.coerceIn(MIN_DT, MAX_DT)

        val gx = rawX - biasX
        val gy = rawY - biasY

        // Low-pass фильтр первого порядка.
        filteredX += smoothing * (gx - filteredX)
        filteredY += smoothing * (gy - filteredY)

        // Deadzone + ремасштабирование.
        var vx = applyDeadZone(filteredX, deadZone) * sensitivityX
        var vy = applyDeadZone(filteredY, deadZone) * sensitivityY

        if (invertX) vx = -vx
        if (invertY) vy = -vy

        if (swapAxes) {
            val tmp = vx
            vx = vy
            vy = tmp
        }

        lastOutputX = vx
        lastOutputY = vy
        onSample?.invoke(vx, vy)

        when (mode) {
            Mode.MOUSE -> emitMouse(vx, vy, safeDt)
            Mode.GAMEPAD -> emitGamepad(vx, vy)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Не используется: TYPE_GYROSCOPE не требует реакции на изменение точности.
    }

    // ------------------------------------------------------------- processing --

    private fun handleCalibrationSample(rawX: Float, rawY: Float) {
        val finished: Boolean
        val computedBiasX: Float
        val computedBiasY: Float

        synchronized(calibrationLock) {
            calibrationSumX += rawX
            calibrationSumY += rawY
            calibrationLeft -= 1

            if (calibrationLeft <= 0) {
                val divisor = calibrationTarget.coerceAtLeast(1).toFloat()
                computedBiasX = calibrationSumX / divisor
                computedBiasY = calibrationSumY / divisor
                biasX = computedBiasX
                biasY = computedBiasY
                calibrating = false
                finished = true
            } else {
                computedBiasX = biasX
                computedBiasY = biasY
                finished = false
            }
        }

        filteredX = 0f
        filteredY = 0f
        accumulatorX = 0f
        accumulatorY = 0f
        lastTimestampNs = 0L

        if (finished) {
            Log.d(
                TAG,
                String.format(
                    Locale.US,
                    "Калибровка завершена: biasX=%.5f biasY=%.5f",
                    computedBiasX,
                    computedBiasY
                )
            )
        }
    }

    private fun applyDeadZone(value: Float, threshold: Float): Float {
        val dz = threshold.coerceIn(0f, 0.99f)
        if (dz <= 0f) return value

        val magnitude = abs(value)
        if (magnitude <= dz) return 0f

        val rescaled = (magnitude - dz) / (1f - dz)
        return sign(value) * rescaled
    }

    private fun emitMouse(vx: Float, vy: Float, dtSeconds: Float) {
        val limit = maxMousePerPacket.coerceAtLeast(1)

        accumulatorX += vx * mousePixelsPerRadian * dtSeconds
        accumulatorY += vy * mousePixelsPerRadian * dtSeconds

        accumulatorX = accumulatorX.coerceIn(-MAX_ACCUMULATOR, MAX_ACCUMULATOR)
        accumulatorY = accumulatorY.coerceIn(-MAX_ACCUMULATOR, MAX_ACCUMULATOR)

        var dx = accumulatorX.toInt()
        var dy = accumulatorY.toInt()

        if (dx > limit) dx = limit
        if (dx < -limit) dx = -limit
        if (dy > limit) dy = limit
        if (dy < -limit) dy = -limit

        accumulatorX -= dx
        accumulatorY -= dy

        if (dx != 0 || dy != 0) {
            sink("MOUSE:$dx:$dy")
        }
    }

    private fun emitGamepad(vx: Float, vy: Float) {
        val epsilon = gamepadEpsilon.coerceAtLeast(0.001f)

        val rx = roundToMilli((vx * gamepadScale).coerceIn(-1f, 1f))
        if (shouldEmit(rx, lastSentRX, epsilon)) {
            lastSentRX = rx
            sink("XAXIS:RX:" + formatAxis(rx))
        }

        val ry = roundToMilli((vy * gamepadScale).coerceIn(-1f, 1f))
        if (shouldEmit(ry, lastSentRY, epsilon)) {
            lastSentRY = ry
            sink("XAXIS:RY:" + formatAxis(ry))
        }
    }

    private fun shouldEmit(value: Float, last: Float, epsilon: Float): Boolean {
        if (last.isNaN()) return true
        if (value == 0f && last != 0f) return true
        if (last == 0f && value != 0f) return true
        return abs(value - last) >= epsilon
    }

    private fun roundToMilli(value: Float): Float {
        return (value * 1000f).roundToInt() / 1000f
    }

    private fun formatAxis(value: Float): String {
        return String.format(Locale.US, "%.3f", value)
    }

    private fun resetFilterState() {
        filteredX = 0f
        filteredY = 0f
        accumulatorX = 0f
        accumulatorY = 0f
        lastTimestampNs = 0L
        lastSentRX = Float.NaN
        lastSentRY = Float.NaN
        lastOutputX = 0f
        lastOutputY = 0f
    }
}
"""


# --------------------------------------------------------- Kotlin: модели ---

CONTROL_MODELS_KT = r"""
package com.strixx.gamepad

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import java.util.Locale
import kotlin.math.abs

/** Типы элементов управления, которые умеет рисовать и обрабатывать GamepadCanvasView. */
enum class ControlType {
    /** Обычная кнопка: KEY:LMB:1 / XBTN:A:1. */
    BUTTON,

    /** Виртуальный стик: WASD (KEY:W:1 ...) или оси Xbox (XAXIS:LX:0.75). */
    STICK,

    /** Тачпад: свайп -> MOUSE:<dx>:<dy>. */
    TAPZONE,

    /** Триггер/бампер: аналоговый (XAXIS:RT:1.000) или цифровой (XBTN:RB:1). */
    TRIGGER,

    /** Индикатор состояния гироскопа (только отображение). */
    GYRO_INDICATOR
}

/** Режим работы виртуального стика. */
enum class StickMode {
    /** Клавиатура: 8 направлений с порогом 22.5°. */
    KEYBOARD,

    /** Оси геймпада: XAXIS:<axisXName> и XAXIS:<axisYName>. */
    AXIS
}

/**
 * Короткое имя команды протокола для подписи на экране.
 * "KEY:SPACE" -> "SPACE", "XBTN:A" -> "A", "XAXIS:LX" -> "LX".
 */
fun protocolShort(command: String): String {
    val trimmed = command.trim()
    if (trimmed.isEmpty()) return ""
    val parts = trimmed.split(":")
    if (parts.size >= 2) {
        val head = parts[0].uppercase(Locale.US)
        if (head == "KEY" || head == "XBTN" || head == "XAXIS" || head == "MOUSE") {
            val second = parts[1].trim()
            if (second.isNotEmpty()) return second
        }
    }
    return trimmed
}

/**
 * Элемент раскладки.
 *
 * Координаты [xPercent]/[yPercent] — центр элемента в процентах от ширины/высоты экрана.
 * [radiusPercent] — радиус (для TAPZONE/TRIGGER — полувысота) в процентах от меньшей стороны экрана.
 * [alpha] — прозрачность заливки, 0.05..1.0.
 *
 * Для BUTTON/TRIGGER команда задаётся в [command] ("KEY:LMB", "XBTN:RB", "KEY:SHIFT"),
 * во время нажатия к ней добавляется ":1" / ":0".
 * Для STICK в режиме KEYBOARD используются [upCommand]/[downCommand]/[leftCommand]/[rightCommand],
 * в режиме AXIS — [axisXName]/[axisYName] ("LX"/"LY").
 * Для TRIGGER с [axisCommand] ("RT"/"LT") отправляется XAXIS:<axisCommand>:<value>,
 * иначе используется цифровая [command].
 */
data class ControlElement(
    var id: String = "",
    var type: ControlType = ControlType.BUTTON,
    var label: String = "",
    var xPercent: Float = 50f,
    var yPercent: Float = 50f,
    var radiusPercent: Float = 7f,
    var alpha: Float = 0.35f,
    var command: String = "",
    var upCommand: String = "",
    var downCommand: String = "",
    var leftCommand: String = "",
    var rightCommand: String = "",
    var axisCommand: String = "",
    var axisXName: String = "",
    var axisYName: String = "",
    var stickMode: StickMode = StickMode.KEYBOARD,
    var tapSensitivity: Float = 1f,
    var deadZonePercent: Float = 12f,
    var invertX: Boolean = false,
    var invertY: Boolean = false,
    var locked: Boolean = false
) {

    /** Приводит числовые поля в допустимые диапазоны. Вызывать после загрузки/редактирования. */
    fun normalize() {
        xPercent = safe(xPercent, 50f).coerceIn(0f, 100f)
        yPercent = safe(yPercent, 50f).coerceIn(0f, 100f)
        radiusPercent = safe(radiusPercent, 7f).coerceIn(2f, 40f)
        alpha = safe(alpha, 0.35f).coerceIn(0.05f, 1f)
        tapSensitivity = safe(tapSensitivity, 1f).coerceIn(0.05f, 5f)
        deadZonePercent = safe(deadZonePercent, 12f).coerceIn(0f, 60f)
        command = command.trim()
        upCommand = upCommand.trim()
        downCommand = downCommand.trim()
        leftCommand = leftCommand.trim()
        rightCommand = rightCommand.trim()
        axisCommand = axisCommand.trim()
        axisXName = axisXName.trim()
        axisYName = axisYName.trim()
        id = id.trim()
        label = label.trim()
    }

    /** Подпись для отрисовки: либо заданная вручную, либо выведенная из команд. */
    fun displayLabel(): String {
        val manual = label.trim()
        if (manual.isNotEmpty()) return manual

        return when (type) {
            ControlType.BUTTON -> {
                val short = protocolShort(command)
                if (short.isEmpty()) "BTN" else short
            }
            ControlType.TRIGGER -> {
                val axis = protocolShort(axisCommand)
                if (axis.isNotEmpty()) return axis
                val short = protocolShort(command)
                if (short.isEmpty()) "TRG" else short
            }
            ControlType.STICK -> {
                if (stickMode == StickMode.AXIS) {
                    val x = protocolShort(axisXName)
                    val y = protocolShort(axisYName)
                    when {
                        x.isNotEmpty() && y.isNotEmpty() -> "$x/$y"
                        x.isNotEmpty() -> x
                        y.isNotEmpty() -> y
                        else -> "STICK"
                    }
                } else {
                    val joined = protocolShort(upCommand) +
                        protocolShort(leftCommand) +
                        protocolShort(downCommand) +
                        protocolShort(rightCommand)
                    if (joined.isEmpty()) "STICK" else joined
                }
            }
            ControlType.TAPZONE -> "LOOK"
            ControlType.GYRO_INDICATOR -> "GYRO"
        }
    }

    /** Аналоговый ли это триггер (XAXIS:RT:...). */
    fun isAnalogTrigger(): Boolean = type == ControlType.TRIGGER && axisCommand.isNotBlank()

    private fun safe(value: Float, fallback: Float): Float {
        return if (value.isNaN() || value.isInfinite() || abs(value) > 1.0e6f) fallback else value
    }
}

/** Профиль раскладки: набор элементов + общие настройки. */
data class LayoutProfile(
    var name: String = "Shooter (WASD)",
    var version: Int = 1,
    var touchSensitivity: Float = 1.0f,
    var gyroEnabled: Boolean = false,
    var gyroMouseSensitivity: Float = 1.0f,
    var elements: MutableList<ControlElement> = ArrayList(),
    var updatedAt: Long = 0L
) {

    fun normalize() {
        if (touchSensitivity.isNaN() || touchSensitivity.isInfinite() || touchSensitivity <= 0f) {
            touchSensitivity = 1.0f
        }
        touchSensitivity = touchSensitivity.coerceIn(0.1f, 5f)

        if (gyroMouseSensitivity.isNaN() || gyroMouseSensitivity.isInfinite() ||
            gyroMouseSensitivity <= 0f
        ) {
            gyroMouseSensitivity = 1.0f
        }
        gyroMouseSensitivity = gyroMouseSensitivity.coerceIn(0.1f, 5f)

        if (version <= 0) version = 1
        for (element in elements) element.normalize()
    }

    fun findById(id: String?): ControlElement? {
        if (id == null) return null
        for (element in elements) {
            if (element.id == id) return element
        }
        return null
    }

    /** Глубокая копия (для отмены правок и переключения профилей без общих ссылок). */
    fun copyDeep(): LayoutProfile {
        val list = ArrayList<ControlElement>(elements.size)
        for (element in elements) list.add(element.copy())
        return copy(elements = list)
    }
}

/** Сериализация профилей в JSON и обратно. */
object ProfileJson {

    private val gson: Gson = GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()

    fun toJson(profile: LayoutProfile): String {
        profile.normalize()
        return gson.toJson(profile)
    }

    fun fromJson(json: String?): LayoutProfile? {
        if (json == null || json.isBlank()) return null
        return try {
            val parsed: LayoutProfile? = gson.fromJson(json, LayoutProfile::class.java)
            if (parsed == null) null else LayoutFactory.sanitize(parsed)
        } catch (e: JsonParseException) {
            null
        } catch (e: RuntimeException) {
            null
        }
    }
}

/** Фабрика профилей и «лечение» профилей после Gson. */
object LayoutFactory {

    const val NAME_SHOOTER: String = "Shooter (WASD)"
    const val NAME_XBOX: String = "Xbox 360"
    const val NAME_EMPTY: String = "Пустой"

    fun defaultProfile(): LayoutProfile = shooterProfile()

    /** Стартовая раскладка для шутеров: стик WASD, LMB, RMB, SPACE, R, SHIFT + зона обзора и индикатор гиро. */
    fun shooterProfile(): LayoutProfile {
        val elements = ArrayList<ControlElement>()

        // 1. Зона обзора (тачпад) — первой в списке, чтобы кнопки рисовались и нажимались поверх неё.
        elements.add(
            ControlElement(
                id = "tap_1",
                type = ControlType.TAPZONE,
                label = "LOOK",
                xPercent = 45f,
                yPercent = 40f,
                radiusPercent = 15f,
                alpha = 0.12f,
                tapSensitivity = 1.0f
            )
        )

        // 2. Индикатор гироскопа.
        elements.add(
            ControlElement(
                id = "gyro_1",
                type = ControlType.GYRO_INDICATOR,
                label = "GYRO",
                xPercent = 8f,
                yPercent = 12f,
                radiusPercent = 5f,
                alpha = 0.55f
            )
        )

        // 3. Стик WASD.
        elements.add(
            ControlElement(
                id = "stick_1",
                type = ControlType.STICK,
                label = "WASD",
                xPercent = 13f,
                yPercent = 62f,
                radiusPercent = 13f,
                alpha = 0.32f,
                stickMode = StickMode.KEYBOARD,
                upCommand = "KEY:W",
                downCommand = "KEY:S",
                leftCommand = "KEY:A",
                rightCommand = "KEY:D",
                deadZonePercent = 12f
            )
        )

        // 4. Кнопки.
        elements.add(button("btn_1", "LMB", 88f, 68f, 8.5f, 0.40f, "KEY:LMB"))
        elements.add(button("btn_2", "RMB", 76f, 34f, 7.5f, 0.35f, "KEY:RMB"))
        elements.add(button("btn_3", "SPACE", 92f, 30f, 7f, 0.35f, "KEY:SPACE"))
        elements.add(button("btn_4", "R", 68f, 78f, 6f, 0.32f, "KEY:R"))
        elements.add(button("btn_5", "SHIFT", 86f, 88f, 6f, 0.32f, "KEY:SHIFT"))

        val profile = LayoutProfile(
            name = NAME_SHOOTER,
            elements = elements,
            touchSensitivity = 1.0f,
            gyroEnabled = false,
            gyroMouseSensitivity = 1.0f
        )
        profile.normalize()
        return profile
    }

    /** Альтернативная раскладка под режим 2 сервера (Xbox 360): 2 стика, триггеры, бамперы, A/B/X/Y. */
    fun xboxProfile(): LayoutProfile {
        val elements = ArrayList<ControlElement>()

        elements.add(
            ControlElement(
                id = "gyro_1",
                type = ControlType.GYRO_INDICATOR,
                label = "GYRO",
                xPercent = 6f,
                yPercent = 34f,
                radiusPercent = 4.5f,
                alpha = 0.55f
            )
        )

        // Левый стик -> LX/LY.
        elements.add(
            ControlElement(
                id = "stick_1",
                type = ControlType.STICK,
                label = "LX/LY",
                xPercent = 13f,
                yPercent = 64f,
                radiusPercent = 12f,
                alpha = 0.32f,
                stickMode = StickMode.AXIS,
                axisXName = "LX",
                axisYName = "LY",
                deadZonePercent = 14f
            )
        )

        // Правый стик -> RX/RY.
        elements.add(
            ControlElement(
                id = "stick_2",
                type = ControlType.STICK,
                label = "RX/RY",
                xPercent = 70f,
                yPercent = 74f,
                radiusPercent = 9.5f,
                alpha = 0.28f,
                stickMode = StickMode.AXIS,
                axisXName = "RX",
                axisYName = "RY",
                deadZonePercent = 14f
            )
        )

        // Триггеры (аналоговые).
        elements.add(trigger("trg_1", "LT", 8f, 12f, 6.5f, "LT"))
        elements.add(trigger("trg_2", "RT", 92f, 12f, 6.5f, "RT"))

        // Бамперы.
        elements.add(button("btn_1", "LB", 21f, 12f, 5.5f, 0.38f, "XBTN:LB"))
        elements.add(button("btn_2", "RB", 79f, 12f, 5.5f, 0.38f, "XBTN:RB"))

        // START / BACK.
        elements.add(button("btn_3", "START", 50f, 9f, 4.5f, 0.38f, "XBTN:START"))
        elements.add(button("btn_4", "BACK", 41f, 9f, 4.5f, 0.38f, "XBTN:BACK"))

        // A / B / X / Y.
        elements.add(button("btn_5", "A", 89f, 70f, 6f, 0.40f, "XBTN:A"))
        elements.add(button("btn_6", "B", 82f, 60f, 6f, 0.40f, "XBTN:B"))
        elements.add(button("btn_7", "X", 94f, 60f, 5.5f, 0.40f, "XBTN:X"))
        elements.add(button("btn_8", "Y", 88f, 50f, 6f, 0.40f, "XBTN:Y"))

        val profile = LayoutProfile(name = NAME_XBOX, elements = elements)
        profile.normalize()
        return profile
    }

    fun emptyProfile(): LayoutProfile {
        val profile = LayoutProfile(name = NAME_EMPTY, elements = ArrayList())
        profile.normalize()
        return profile
    }

    private fun button(
        id: String,
        label: String,
        x: Float,
        y: Float,
        radius: Float,
        alpha: Float,
        command: String
    ): ControlElement {
        return ControlElement(
            id = id,
            type = ControlType.BUTTON,
            label = label,
            xPercent = x,
            yPercent = y,
            radiusPercent = radius,
            alpha = alpha,
            command = command
        )
    }

    private fun trigger(
        id: String,
        label: String,
        x: Float,
        y: Float,
        radius: Float,
        axisName: String
    ): ControlElement {
        return ControlElement(
            id = id,
            type = ControlType.TRIGGER,
            label = label,
            xPercent = x,
            yPercent = y,
            radiusPercent = radius,
            alpha = 0.42f,
            axisCommand = axisName,
            command = ""
        )
    }

    /**
     * Приводит профиль, полученный из Gson (который обходит null-безопасность Kotlin),
     * в гарантированно корректное состояние: убирает null-элементы, чинит строки,
     * выставляет уникальные id, нормализует числа.
     */
    fun sanitize(profile: LayoutProfile): LayoutProfile {
        val rawName: String? = profile.name
        profile.name = if (rawName == null || rawName.isBlank()) "Profile" else rawName.trim()

        val rawElements: MutableList<ControlElement>? = profile.elements
        val cleaned = ArrayList<ControlElement>()
        val used = HashSet<String>()

        if (rawElements != null) {
            for (raw in rawElements) {
                val element: ControlElement? = raw
                if (element == null) continue

                val type: ControlType? = element.type
                if (type == null) element.type = ControlType.BUTTON

                val mode: StickMode? = element.stickMode
                if (mode == null) element.stickMode = StickMode.KEYBOARD

                element.id = str(element.id).trim()
                element.label = str(element.label)
                element.command = str(element.command)
                element.upCommand = str(element.upCommand)
                element.downCommand = str(element.downCommand)
                element.leftCommand = str(element.leftCommand)
                element.rightCommand = str(element.rightCommand)
                element.axisCommand = str(element.axisCommand)
                element.axisXName = str(element.axisXName)
                element.axisYName = str(element.axisYName)

                if (element.id.isNotEmpty()) {
                    if (used.contains(element.id)) {
                        element.id = ""
                    } else {
                        used.add(element.id)
                    }
                }

                cleaned.add(element)
            }
        }

        for (element in cleaned) {
            if (element.id.isBlank()) element.id = uniqueId(element.type, used)
            element.normalize()
        }

        profile.elements = cleaned
        profile.normalize()
        return profile
    }

    private fun str(value: String?): String = value ?: ""

    private fun typePrefix(type: ControlType): String {
        return when (type) {
            ControlType.BUTTON -> "btn"
            ControlType.STICK -> "stick"
            ControlType.TAPZONE -> "tap"
            ControlType.TRIGGER -> "trg"
            ControlType.GYRO_INDICATOR -> "gyro"
        }
    }

    private fun uniqueId(type: ControlType, used: MutableSet<String>): String {
        val prefix = typePrefix(type)
        var index = 1
        while (true) {
            val candidate = prefix + "_" + index
            if (used.add(candidate)) return candidate
            index++
        }
    }
}
"""


# ------------------------------------------------------ Kotlin: canvas view ---

GAMEPAD_CANVAS_VIEW_KT = r"""
package com.strixx.gamepad

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Полностью канвасный контроллер с мультитачем.
 *
 * Возможности:
 *  - рисует чёрный фон #000000 и полупрозрачные серо-белые элементы в стиле мобильных шутеров;
 *  - поддерживает 5 типов элементов: BUTTON, STICK (WASD или оси Xbox), TAPZONE (свайпы),
 *    TRIGGER (аналоговый/цифровой), GYRO_INDICATOR (индикатор);
 *  - полноценный мультитач (ACTION_POINTER_DOWN / ACTION_POINTER_UP), один палец на элемент;
 *  - режим редактирования ([isEditMode]): перетаскивание элементов пальцем, выделение рамкой,
 *    удаление через [deleteSelected] / [deleteElement].
 *
 * Пакеты протокола отдаются наружу через [onPacket] (вызывается в UI-потоке, отправка в сеть
 * должна быть неблокирующей — см. UdpClient.send).
 */
class GamepadCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG: String = "GamepadCanvasView"

        /** Порог направления для клавиатурного стика: sin(22.5°) ≈ 0.38. */
        private const val STICK_KEY_THRESHOLD: Float = 0.38f

        /** Минимальное изменение оси стика, отправляемое на сервер. */
        private const val STICK_AXIS_EPSILON: Float = 0.02f

        /** Ограничение размера одного пакета MOUSE за одно событие. */
        private const val MAX_TAP_PACKET: Int = 220

        /** Ограничение накопителя тачпада. */
        private const val MAX_TAP_ACCUM: Float = 6000f

        private const val COLOR_ACCENT: Int = 0xFF00E5FF.toInt()
    }

    // ----------------------------------------------------------------- поля ---

    private val density: Float = resources.displayMetrics.density

    private val scaledDensity: Float =
        resources.displayMetrics.density * resources.configuration.fontScale

    private val fillPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val crossPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gridCenterPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selectPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cornerPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dashPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bannerFillPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bannerTextPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hintPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val textFillPaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textOutlinePaint: Paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val rect: RectF = RectF()
    private val scratch: RectF = RectF()
    private val selectRect: RectF = RectF()
    private val barRect: RectF = RectF()
    private val bannerRect: RectF = RectF()

    private var lastHalfW: Float = 0f
    private var lastHalfH: Float = 0f

    /** Профиль раскладки. null — элементов нет, показывается подсказка. */
    var profile: LayoutProfile? = null
        private set

    /** Куда уходят готовые пакеты протокола. Вызывается в UI-потоке. */
    var onPacket: ((String) -> Unit)? = null

    /** Профиль изменён в режиме редактирования (перетаскивание, удаление, добавление). */
    var onProfileChanged: ((LayoutProfile) -> Unit)? = null

    /** Изменилось выделение в режиме редактирования. */
    var onSelectionChanged: ((ControlElement?) -> Unit)? = null

    /** Шаг сетки привязки в процентах в режиме редактирования (0 — без привязки). */
    var snapStepPercent: Float = 1f

    /** Показывать сетку в режиме редактирования. */
    var showGridInEditMode: Boolean = true

    private var selectedId: String? = null

    /** Режим редактирования: элементы перетаскиваются, пакеты не отправляются. */
    var isEditMode: Boolean = false
        set(value) {
            if (field == value) return
            releaseAllTouches()
            field = value
            if (!value) {
                selectElement(null)
            }
            invalidate()
        }

    val selectedElementId: String?
        get() = selectedId

    val selectedElement: ControlElement?
        get() = findElement(selectedId)

    // --- мультитач ---

    private class TouchSlot(
        val elementId: String,
        val type: ControlType,
        var lastX: Float,
        var lastY: Float
    ) {
        var editDrag: Boolean = false
        var dragOffsetX: Float = 0f
        var dragOffsetY: Float = 0f
        val heldKeys: MutableSet<String> = HashSet()
        var axisXSent: Float = Float.NaN
        var axisYSent: Float = Float.NaN
        var accumX: Float = 0f
        var accumY: Float = 0f
    }

    private class RuntimeState {
        var pressed: Boolean = false
        var active: Boolean = false
        var value: Float = 0f
        var knobX: Float = 0f
        var knobY: Float = 0f
    }

    private val activePointers: HashMap<Int, TouchSlot> = HashMap()

    private val runtime: HashMap<String, RuntimeState> = HashMap()

    // --- гироскоп (для индикатора) ---

    private var gyroActive: Boolean = false
    private var gyroX: Float = 0f
    private var gyroY: Float = 0f

    init {
        isClickable = true
        setBackgroundColor(Color.BLACK)

        fillPaint.style = Paint.Style.FILL
        ringPaint.style = Paint.Style.STROKE
        crossPaint.style = Paint.Style.STROKE
        gridPaint.style = Paint.Style.STROKE
        gridPaint.strokeWidth = max(1f, 1f * density)
        gridPaint.color = Color.argb(26, 255, 255, 255)
        gridCenterPaint.style = Paint.Style.STROKE
        gridCenterPaint.strokeWidth = max(1f, 1.5f * density)
        gridCenterPaint.color = Color.argb(58, 0, 229, 255)

        selectPaint.style = Paint.Style.STROKE
        selectPaint.color = COLOR_ACCENT
        selectPaint.strokeWidth = 2f * density
        selectPaint.pathEffect = DashPathEffect(floatArrayOf(10f * density, 8f * density), 0f)

        cornerPaint.style = Paint.Style.STROKE
        cornerPaint.color = COLOR_ACCENT
        cornerPaint.strokeWidth = 3f * density

        dashPaint.style = Paint.Style.STROKE
        dashPaint.pathEffect = DashPathEffect(floatArrayOf(14f * density, 10f * density), 0f)

        bannerFillPaint.style = Paint.Style.FILL

        bannerTextPaint.textAlign = Paint.Align.LEFT
        bannerTextPaint.typeface = Typeface.DEFAULT_BOLD
        bannerTextPaint.style = Paint.Style.FILL

        hintPaint.textAlign = Paint.Align.CENTER
        hintPaint.style = Paint.Style.FILL
        hintPaint.typeface = Typeface.DEFAULT_BOLD

        textFillPaint.textAlign = Paint.Align.CENTER
        textFillPaint.typeface = Typeface.DEFAULT_BOLD
        textFillPaint.style = Paint.Style.FILL

        textOutlinePaint.textAlign = Paint.Align.CENTER
        textOutlinePaint.typeface = Typeface.DEFAULT_BOLD
        textOutlinePaint.style = Paint.Style.STROKE
    }

    // ------------------------------------------------------------ публичное ---

    fun setProfile(newProfile: LayoutProfile?) {
        releaseAllTouches()
        runtime.clear()
        profile = newProfile
        selectedId = null
        onSelectionChanged?.invoke(null)
        invalidate()
    }

    /** Обновить состояние индикатора гироскопа (вызывать из UI-потока). */
    fun setGyroState(active: Boolean, x: Float, y: Float) {
        val nx = if (x.isNaN() || x.isInfinite()) 0f else x.coerceIn(-1f, 1f)
        val ny = if (y.isNaN() || y.isInfinite()) 0f else y.coerceIn(-1f, 1f)
        if (active == gyroActive && nx == gyroX && ny == gyroY) return
        gyroActive = active
        gyroX = nx
        gyroY = ny
        invalidate()
    }

    fun hasGyroIndicator(): Boolean {
        val p = profile ?: return false
        for (element in p.elements) {
            if (element.type == ControlType.GYRO_INDICATOR) return true
        }
        return false
    }

    fun findElement(id: String?): ControlElement? {
        if (id == null) return null
        val p = profile ?: return null
        for (element in p.elements) {
            if (element.id == id) return element
        }
        return null
    }

    fun selectElement(id: String?) {
        if (selectedId == id) return
        selectedId = id
        onSelectionChanged?.invoke(findElement(id))
        invalidate()
    }

    /** Добавляет элемент в профиль (в конец = рисуется и ловится сверху). */
    fun addElement(element: ControlElement): ControlElement {
        val p = profile ?: return element
        element.normalize()
        if (element.id.isBlank()) {
            val used = HashSet<String>()
            for (existing in p.elements) used.add(existing.id)
            element.id = generateId(element.type, used)
        }
        p.elements.add(element)
        onProfileChanged?.invoke(p)
        invalidate()
        return element
    }

    fun deleteSelected(): Boolean {
        val id = selectedId ?: return false
        return deleteElement(id)
    }

    fun deleteElement(id: String): Boolean {
        val p = profile ?: return false
        releaseTouchesForElement(id)
        var index = -1
        for (i in p.elements.indices) {
            if (p.elements[i].id == id) {
                index = i
                break
            }
        }
        if (index < 0) return false

        p.elements.removeAt(index)
        runtime.remove(id)
        if (selectedId == id) {
            selectedId = null
            onSelectionChanged?.invoke(null)
        }
        onProfileChanged?.invoke(p)
        invalidate()
        return true
    }

    /** Отпускает все пальцы: отправляет ":0" для всех зажатых команд и обнуляет оси стиков. */
    fun releaseAllTouches() {
        if (activePointers.isEmpty()) return
        val slots = ArrayList<TouchSlot>(activePointers.values)
        activePointers.clear()
        for (slot in slots) {
            if (slot.editDrag) continue
            val element = findElement(slot.elementId) ?: continue
            endControl(element, slot)
        }
        invalidate()
    }

    fun resetRuntime() {
        runtime.clear()
        invalidate()
    }

    // -------------------------------------------------------------- геометрия ---

    private fun unitPx(): Float {
        if (width <= 0 || height <= 0) return 0f
        return min(width, height) / 100f
    }

    private fun radiusPx(element: ControlElement): Float {
        return element.radiusPercent.coerceIn(2f, 40f) * unitPx()
    }

    private fun halfExtentsPx(element: ControlElement) {
        val r = radiusPx(element)
        when (element.type) {
            ControlType.TAPZONE -> {
                lastHalfW = r * 1.85f
                lastHalfH = r * 1.05f
            }
            ControlType.TRIGGER -> {
                lastHalfW = r * 1.35f
                lastHalfH = r * 0.80f
            }
            else -> {
                lastHalfW = r
                lastHalfH = r
            }
        }
    }

    private fun boundsFor(element: ControlElement, out: RectF) {
        halfExtentsPx(element)
        val cx = element.xPercent / 100f * width
        val cy = element.yPercent / 100f * height
        out.set(cx - lastHalfW, cy - lastHalfH, cx + lastHalfW, cy + lastHalfH)
    }

    private fun hitTest(x: Float, y: Float): ControlElement? {
        val p = profile ?: return null
        val slop = 8f * density
        for (i in p.elements.size - 1 downTo 0) {
            val element = p.elements[i]
            boundsFor(element, scratch)
            val hit: Boolean = if (element.type == ControlType.TAPZONE ||
                element.type == ControlType.TRIGGER
            ) {
                val inflatedLeft = scratch.left - slop
                val inflatedTop = scratch.top - slop
                val inflatedRight = scratch.right + slop
                val inflatedBottom = scratch.bottom + slop
                x >= inflatedLeft && x <= inflatedRight &&
                    y >= inflatedTop && y <= inflatedBottom
            } else {
                val cx = (scratch.left + scratch.right) / 2f
                val cy = (scratch.top + scratch.bottom) / 2f
                val r = (scratch.right - scratch.left) / 2f + slop
                hypot(x - cx, y - cy) <= r
            }
            if (hit) return element
        }
        return null
    }

    // ---------------------------------------------------------------- touch ---

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (profile == null) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> handleDown(event, event.actionIndex)
            MotionEvent.ACTION_POINTER_DOWN -> handleDown(event, event.actionIndex)
            MotionEvent.ACTION_MOVE -> handleMove(event)
            MotionEvent.ACTION_POINTER_UP -> handleUp(event, event.actionIndex)
            MotionEvent.ACTION_UP -> handleUp(event, event.actionIndex)
            MotionEvent.ACTION_CANCEL -> releaseAllTouches()
            else -> {
                // прочие действия игнорируем
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onDetachedFromWindow() {
        releaseAllTouches()
        super.onDetachedFromWindow()
    }

    private fun handleDown(event: MotionEvent, index: Int) {
        val p = profile ?: return

        val pointerId = event.getPointerId(index)
        if (activePointers.containsKey(pointerId)) return

        val x = event.getX(index)
        val y = event.getY(index)

        val element = hitTest(x, y)
        if (element == null) {
            if (isEditMode) selectElement(null)
            return
        }

        // Один палец на элемент.
        for (slot in activePointers.values) {
            if (slot.elementId == element.id) return
        }

        val slot = TouchSlot(element.id, element.type, x, y)

        if (isEditMode) {
            selectElement(element.id)
            if (element.locked) return

            halfExtentsPx(element)
            val cx = element.xPercent / 100f * width
            val cy = element.yPercent / 100f * height
            slot.editDrag = true
            slot.dragOffsetX = cx - x
            slot.dragOffsetY = cy - y
            activePointers[pointerId] = slot
            invalidate()
            return
        }

        activePointers[pointerId] = slot
        beginControl(element, slot, x, y, p)
        invalidate()
    }

    private fun handleMove(event: MotionEvent) {
        if (profile == null) return

        var changed = false
        val count = event.pointerCount

        for (i in 0 until count) {
            val pointerId = event.getPointerId(i)
            val slot = activePointers[pointerId] ?: continue
            val x = event.getX(i)
            val y = event.getY(i)

            if (slot.editDrag) {
                val element = findElement(slot.elementId) ?: continue
                moveElementTo(element, x + slot.dragOffsetX, y + slot.dragOffsetY)
                changed = true
                continue
            }

            val element = findElement(slot.elementId) ?: continue

            when (element.type) {
                ControlType.STICK -> {
                    updateStick(element, slot, x, y)
                    changed = true
                }
                ControlType.TAPZONE -> {
                    updateTapZone(element, slot, x, y)
                    changed = true
                }
                else -> {
                    slot.lastX = x
                    slot.lastY = y
                }
            }
        }

        if (changed) invalidate()
    }

    private fun handleUp(event: MotionEvent, index: Int) {
        val pointerId = event.getPointerId(index)
        val slot = activePointers.remove(pointerId) ?: return

        if (slot.editDrag) {
            val element = findElement(slot.elementId)
            if (element != null) {
                moveElementTo(element, event.getX(index) + slot.dragOffsetX,
                    event.getY(index) + slot.dragOffsetY)
                val p = profile
                if (p != null) onProfileChanged?.invoke(p)
            }
            invalidate()
            return
        }

        val element = findElement(slot.elementId)
        if (element != null) {
            endControl(element, slot)
        }
        invalidate()
    }

    // --------------------------------------------------------- логика ввода ---

    private fun beginControl(
        element: ControlElement,
        slot: TouchSlot,
        x: Float,
        y: Float,
        profileRef: LayoutProfile
    ) {
        slot.lastX = x
        slot.lastY = y
        slot.accumX = 0f
        slot.accumY = 0f

        val state = stateOf(element.id)
        state.active = true

        when (element.type) {
            ControlType.BUTTON -> {
                state.pressed = true
                emit(element.command, true)
            }
            ControlType.TRIGGER -> {
                state.pressed = true
                state.value = 1f
                emitTrigger(element, 1f)
            }
            ControlType.STICK -> {
                updateStick(element, slot, x, y)
            }
            ControlType.TAPZONE -> {
                state.pressed = true
            }
            ControlType.GYRO_INDICATOR -> {
                state.pressed = false
            }
        }

        // profileRef оставлен в сигнатуре для будущих глобальных настроек (touchSensitivity).
        if (profileRef.touchSensitivity <= 0f) {
            Log.w(TAG, "touchSensitivity <= 0, будет использовано значение 1.0")
        }
    }

    private fun endControl(element: ControlElement, slot: TouchSlot) {
        when (element.type) {
            ControlType.BUTTON -> {
                emit(element.command, false)
                val state = stateOf(element.id)
                state.pressed = false
                state.active = false
            }
            ControlType.TRIGGER -> {
                emitTrigger(element, 0f)
                val state = stateOf(element.id)
                state.value = 0f
                state.pressed = false
                state.active = false
            }
            ControlType.STICK -> {
                for (key in slot.heldKeys.toList()) {
                    emit(key, false)
                }
                slot.heldKeys.clear()

                if (!slot.axisXSent.isNaN() && slot.axisXSent != 0f) {
                    emitAxis(element.axisXName, 0f)
                }
                if (!slot.axisYSent.isNaN() && slot.axisYSent != 0f) {
                    emitAxis(element.axisYName, 0f)
                }
                slot.axisXSent = Float.NaN
                slot.axisYSent = Float.NaN

                val state = stateOf(element.id)
                state.knobX = 0f
                state.knobY = 0f
                state.pressed = false
                state.active = false
            }
            ControlType.TAPZONE -> {
                val state = stateOf(element.id)
                state.pressed = false
                state.active = false
                slot.accumX = 0f
                slot.accumY = 0f
            }
            ControlType.GYRO_INDICATOR -> {
                val state = stateOf(element.id)
                state.active = false
            }
        }
    }

    private fun updateStick(element: ControlElement, slot: TouchSlot, x: Float, y: Float) {
        if (width <= 0 || height <= 0) return

        val cx = element.xPercent / 100f * width
        val cy = element.yPercent / 100f * height
        val r = radiusPx(element)
        if (r <= 0f) return

        var dx = (x - cx) / r
        var dy = (y - cy) / r

        var magnitude = hypot(dx, dy)
        if (magnitude > 1f) {
            dx /= magnitude
            dy /= magnitude
            magnitude = 1f
        }

        val dead = element.deadZonePercent.coerceIn(0f, 90f) / 100f

        val state = stateOf(element.id)
        state.knobX = dx
        state.knobY = dy
        state.active = true
        state.pressed = magnitude > dead

        var nx = 0f
        var ny = 0f
        if (magnitude > dead) {
            val denom = magnitude * (1f - dead)
            if (denom > 0f) {
                val k = (magnitude - dead) / denom
                nx = dx * k
                ny = dy * k
            }
        }

        if (element.stickMode == StickMode.KEYBOARD) {
            emitStickKeys(element, slot, nx, ny)
        } else {
            emitStickAxes(element, slot, nx, ny)
        }
    }

    private fun emitStickKeys(
        element: ControlElement,
        slot: TouchSlot,
        nx: Float,
        ny: Float
    ) {
        val desired = ArrayList<String>(4)

        val magnitude = hypot(nx, ny)
        if (magnitude > 0f) {
            val ux = nx / magnitude
            val uy = ny / magnitude

            val upCommand = if (element.invertY) element.downCommand else element.upCommand
            val downCommand = if (element.invertY) element.upCommand else element.downCommand
            val leftCommand = if (element.invertX) element.rightCommand else element.leftCommand
            val rightCommand = if (element.invertX) element.leftCommand else element.rightCommand

            if (uy <= -STICK_KEY_THRESHOLD && upCommand.isNotBlank()) {
                desired.add(upCommand.trim())
            }
            if (uy >= STICK_KEY_THRESHOLD && downCommand.isNotBlank()) {
                desired.add(downCommand.trim())
            }
            if (ux <= -STICK_KEY_THRESHOLD && leftCommand.isNotBlank()) {
                desired.add(leftCommand.trim())
            }
            if (ux >= STICK_KEY_THRESHOLD && rightCommand.isNotBlank()) {
                desired.add(rightCommand.trim())
            }
        }

        val iterator = slot.heldKeys.iterator()
        while (iterator.hasNext()) {
            val held = iterator.next()
            if (!desired.contains(held)) {
                emit(held, false)
                iterator.remove()
            }
        }

        for (command in desired) {
            if (!slot.heldKeys.contains(command)) {
                emit(command, true)
                slot.heldKeys.add(command)
            }
        }
    }

    private fun emitStickAxes(
        element: ControlElement,
        slot: TouchSlot,
        nx: Float,
        ny: Float
    ) {
        // Экран: вверх = -Y. Стик Xbox: вверх = +Y.
        var vx = if (element.invertX) -nx else nx
        var vy = if (element.invertY) ny else -ny

        vx = vx.coerceIn(-1f, 1f)
        vy = vy.coerceIn(-1f, 1f)

        val rx = roundThree(vx)
        val ry = roundThree(vy)

        if (shouldSendAxis(rx, slot.axisXSent)) {
            slot.axisXSent = rx
            emitAxis(element.axisXName, rx)
        }
        if (shouldSendAxis(ry, slot.axisYSent)) {
            slot.axisYSent = ry
            emitAxis(element.axisYName, ry)
        }
    }

    private fun updateTapZone(element: ControlElement, slot: TouchSlot, x: Float, y: Float) {
        val profileRef = profile
        val globalScale = if (profileRef != null && profileRef.touchSensitivity > 0f) {
            profileRef.touchSensitivity.coerceIn(0.1f, 5f)
        } else {
            1f
        }
        val localScale = element.tapSensitivity.coerceIn(0.05f, 5f)
        val scale = globalScale * localScale

        slot.accumX += (x - slot.lastX) * scale
        slot.accumY += (y - slot.lastY) * scale
        slot.lastX = x
        slot.lastY = y

        slot.accumX = slot.accumX.coerceIn(-MAX_TAP_ACCUM, MAX_TAP_ACCUM)
        slot.accumY = slot.accumY.coerceIn(-MAX_TAP_ACCUM, MAX_TAP_ACCUM)

        var dx = slot.accumX.toInt()
        var dy = slot.accumY.toInt()
        if (dx == 0 && dy == 0) return

        if (dx > MAX_TAP_PACKET) dx = MAX_TAP_PACKET
        if (dx < -MAX_TAP_PACKET) dx = -MAX_TAP_PACKET
        if (dy > MAX_TAP_PACKET) dy = MAX_TAP_PACKET
        if (dy < -MAX_TAP_PACKET) dy = -MAX_TAP_PACKET

        slot.accumX -= dx
        slot.accumY -= dy

        val mouseX = if (element.invertX) -dx else dx
        val mouseY = if (element.invertY) -dy else dy

        emitMouse(mouseX, mouseY)
    }

    private fun shouldSendAxis(value: Float, last: Float): Boolean {
        if (last.isNaN()) return true
        if (value == 0f && last != 0f) return true
        if (last == 0f && value != 0f) return true
        return abs(value - last) >= STICK_AXIS_EPSILON
    }

    private fun roundThree(value: Float): Float {
        return (value * 1000f).roundToInt() / 1000f
    }

    private fun emitTrigger(element: ControlElement, value: Float) {
        if (element.axisCommand.isNotBlank()) {
            emitAxis(element.axisCommand, value.coerceIn(0f, 1f))
        } else {
            emit(element.command, value >= 0.5f)
        }
    }

    // ----------------------------------------------------------- протокол ---

    private fun emit(baseCommand: String, pressed: Boolean) {
        val base = baseCommand.trim()
        if (base.isEmpty()) return
        val packet = base + if (pressed) ":1" else ":0"
        deliver(packet)
    }

    private fun emitAxis(axisName: String, rawValue: Float) {
        val name = axisName.trim()
        if (name.isEmpty()) return
        val value = rawValue.coerceIn(-1f, 1f)
        val formatted = String.format(Locale.US, "%.3f", value)
        deliver("XAXIS:" + name + ":" + formatted)
    }

    private fun emitMouse(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        deliver("MOUSE:" + dx + ":" + dy)
    }

    private fun deliver(packet: String) {
        if (packet.isEmpty()) return
        try {
            onPacket?.invoke(packet)
        } catch (e: Exception) {
            Log.w(TAG, "onPacket: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // -------------------------------------------------- редактирование ---

    private fun moveElementTo(element: ControlElement, cxPx: Float, cyPx: Float) {
        if (width <= 0 || height <= 0) return

        halfExtentsPx(element)
        val hw = lastHalfW
        val hh = lastHalfH

        val minX = hw
        val maxX = width - hw
        val minY = hh
        val maxY = height - hh

        val px = if (maxX < minX) width / 2f else cxPx.coerceIn(minX, maxX)
        val py = if (maxY < minY) height / 2f else cyPx.coerceIn(minY, maxY)

        var xPercent = px / width * 100f
        var yPercent = py / height * 100f

        val step = snapStepPercent
        if (step > 0f) {
            xPercent = (xPercent / step).roundToInt() * step
            yPercent = (yPercent / step).roundToInt() * step
        }

        element.xPercent = xPercent.coerceIn(0f, 100f)
        element.yPercent = yPercent.coerceIn(0f, 100f)
    }

    private fun releaseTouchesForElement(id: String) {
        val iterator = activePointers.entries.iterator()
        val slots = ArrayList<TouchSlot>()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.elementId == id) {
                slots.add(entry.value)
                iterator.remove()
            }
        }
        for (slot in slots) {
            if (slot.editDrag) continue
            val element = findElement(slot.elementId) ?: continue
            endControl(element, slot)
        }
    }

    private fun generateId(type: ControlType, used: MutableSet<String>): String {
        val prefix = when (type) {
            ControlType.BUTTON -> "btn"
            ControlType.STICK -> "stick"
            ControlType.TAPZONE -> "tap"
            ControlType.TRIGGER -> "trg"
            ControlType.GYRO_INDICATOR -> "gyro"
        }
        var index = 1
        while (true) {
            val candidate = prefix + "_" + index
            if (used.add(candidate)) return candidate
            index++
        }
    }

    private fun stateOf(id: String): RuntimeState {
        var state = runtime[id]
        if (state == null) {
            state = RuntimeState()
            runtime[id] = state
        }
        return state
    }

    // ------------------------------------------------------------ отрисовка ---

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        canvas.drawColor(Color.BLACK)

        if (width <= 0 || height <= 0) return

        val p = profile
        if (p == null) {
            drawCenteredHint(canvas, "Профиль не загружен")
            return
        }

        if (isEditMode && showGridInEditMode) {
            drawGrid(canvas)
        }

        for (element in p.elements) {
            drawElement(canvas, element)
        }

        if (isEditMode) {
            val selected = findElement(selectedId)
            if (selected != null) {
                drawSelection(canvas, selected)
            }
            drawEditBanner(canvas)
        }
    }

    private fun drawGrid(canvas: Canvas) {
        val stepX = width / 10f
        val stepY = height / 10f

        for (i in 1..9) {
            val x = i * stepX
            val y = i * stepY
            canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint)
            canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
        }

        canvas.drawLine(width / 2f, 0f, width / 2f, height.toFloat(), gridCenterPaint)
        canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, gridCenterPaint)
    }

    private fun drawCenteredHint(canvas: Canvas, text: String) {
        hintPaint.textSize = 14f * scaledDensity
        hintPaint.color = Color.argb(170, 255, 255, 255)
        canvas.drawText(text, width / 2f, height / 2f, hintPaint)
    }

    private fun drawEditBanner(canvas: Canvas) {
        val text = "РЕЖИМ РЕДАКТИРОВАНИЯ"
        bannerTextPaint.textSize = 11f * scaledDensity
        val textWidth = bannerTextPaint.measureText(text)

        val padH = 10f * density
        val padV = 6f * density
        val left = 12f * density
        val top = 12f * density

        bannerRect.set(
            left,
            top,
            left + textWidth + padH * 2f,
            top + bannerTextPaint.textSize + padV * 2f
        )

        bannerFillPaint.color = Color.argb(160, 8, 18, 22)
        canvas.drawRoundRect(bannerRect, padV * 1.5f, padV * 1.5f, bannerFillPaint)

        bannerTextPaint.color = COLOR_ACCENT
        canvas.drawText(text, left + padH, top + padV + bannerTextPaint.textSize, bannerTextPaint)
    }

    private fun drawElement(canvas: Canvas, element: ControlElement) {
        val alpha = element.alpha.coerceIn(0.05f, 1f)
        val a = (alpha * 255f).toInt().coerceIn(13, 255)
        val state = runtime[element.id]

        boundsFor(element, rect)
        if (rect.width() <= 0f || rect.height() <= 0f) return

        val cx = (rect.left + rect.right) / 2f
        val cy = (rect.top + rect.bottom) / 2f

        when (element.type) {
            ControlType.BUTTON -> drawButton(canvas, element, state, a, cx, cy)
            ControlType.STICK -> drawStick(canvas, element, state, a, cx, cy)
            ControlType.TRIGGER -> drawTrigger(canvas, element, state, a, cx, cy)
            ControlType.TAPZONE -> drawTapZone(canvas, element, alpha, a, cx, cy)
            ControlType.GYRO_INDICATOR -> drawGyroIndicator(canvas, element, a, cx, cy)
        }
    }

    private fun drawButton(
        canvas: Canvas,
        element: ControlElement,
        state: RuntimeState?,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val pressed = state != null && state.pressed
        val r = rect.width() / 2f

        fillPaint.color = if (pressed) {
            Color.argb((a * 0.62f).toInt().coerceIn(0, 255), 255, 255, 255)
        } else {
            Color.argb((a * 0.28f).toInt().coerceIn(0, 255), 220, 226, 232)
        }
        canvas.drawCircle(cx, cy, r, fillPaint)

        ringPaint.color = if (pressed) {
            Color.argb(a, 0, 229, 255)
        } else {
            Color.argb((a * 0.85f).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        ringPaint.strokeWidth = max(2f * density, r * 0.07f)
        canvas.drawCircle(cx, cy, r - ringPaint.strokeWidth / 2f, ringPaint)

        drawLabel(canvas, element.displayLabel(), cx, cy, r * 1.62f, r * 0.48f, 0.94f, Color.WHITE)
    }

    private fun drawStick(
        canvas: Canvas,
        element: ControlElement,
        state: RuntimeState?,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val r = rect.width() / 2f
        val knobX = if (state != null) state.knobX else 0f
        val knobY = if (state != null) state.knobY else 0f
        val active = state != null && state.active

        fillPaint.color = Color.argb(
            (a * (if (active) 0.44f else 0.26f)).toInt().coerceIn(0, 255),
            208, 214, 220
        )
        canvas.drawCircle(cx, cy, r, fillPaint)

        crossPaint.color = Color.argb((a * 0.30f).toInt().coerceIn(0, 255), 255, 255, 255)
        crossPaint.strokeWidth = max(1f * density, r * 0.02f)
        canvas.drawLine(cx - r * 0.82f, cy, cx + r * 0.82f, cy, crossPaint)
        canvas.drawLine(cx, cy - r * 0.82f, cx, cy + r * 0.82f, crossPaint)

        ringPaint.color = Color.argb((a * 0.9f).toInt().coerceIn(0, 255), 255, 255, 255)
        ringPaint.strokeWidth = max(2f * density, r * 0.07f)
        canvas.drawCircle(cx, cy, r - ringPaint.strokeWidth / 2f, ringPaint)

        val travel = r * 0.56f
        val knobRadius = r * 0.38f
        val knobCx = cx + knobX * travel
        val knobCy = cy + knobY * travel

        fillPaint.color = if (active) {
            Color.argb((a * 0.96f).toInt().coerceIn(0, 255), 255, 255, 255)
        } else {
            Color.argb((a * 0.62f).toInt().coerceIn(0, 255), 236, 240, 245)
        }
        canvas.drawCircle(knobCx, knobCy, knobRadius, fillPaint)

        ringPaint.color = if (active) {
            Color.argb(a, 0, 229, 255)
        } else {
            Color.argb((a * 0.7f).toInt().coerceIn(0, 255), 40, 44, 48)
        }
        ringPaint.strokeWidth = max(1.5f * density, r * 0.035f)
        canvas.drawCircle(knobCx, knobCy, knobRadius, ringPaint)

        if (r > 22f * density) {
            drawStickDirectionLabels(canvas, element, cx, cy, r, a)
        }
    }

    private fun drawStickDirectionLabels(
        canvas: Canvas,
        element: ControlElement,
        cx: Float,
        cy: Float,
        r: Float,
        a: Int
    ) {
        val labelSize = r * 0.30f
        val labelAlpha = (a * 0.02f).coerceIn(0.35f, 0.85f)
        val offset = r * 0.72f
        val maxWidth = r * 1.05f

        if (element.stickMode == StickMode.AXIS) {
            val vertical = protocolShort(element.axisYName)
            val horizontal = protocolShort(element.axisXName)

            if (vertical.isNotEmpty()) {
                drawLabel(canvas, vertical + "+", cx, cy - offset, maxWidth, labelSize,
                    labelAlpha, Color.WHITE)
                drawLabel(canvas, vertical + "-", cx, cy + offset, maxWidth, labelSize,
                    labelAlpha, Color.WHITE)
            }
            if (horizontal.isNotEmpty()) {
                drawLabel(canvas, horizontal + "-", cx - offset, cy, maxWidth, labelSize,
                    labelAlpha, Color.WHITE)
                drawLabel(canvas, horizontal + "+", cx + offset, cy, maxWidth, labelSize,
                    labelAlpha, Color.WHITE)
            }
        } else {
            val up = protocolShort(element.upCommand)
            val down = protocolShort(element.downCommand)
            val left = protocolShort(element.leftCommand)
            val right = protocolShort(element.rightCommand)

            if (up.isNotEmpty()) {
                drawLabel(canvas, up, cx, cy - offset, maxWidth, labelSize, labelAlpha, Color.WHITE)
            }
            if (down.isNotEmpty()) {
                drawLabel(canvas, down, cx, cy + offset, maxWidth, labelSize, labelAlpha,
                    Color.WHITE)
            }
            if (left.isNotEmpty()) {
                drawLabel(canvas, left, cx - offset, cy, maxWidth, labelSize, labelAlpha,
                    Color.WHITE)
            }
            if (right.isNotEmpty()) {
                drawLabel(canvas, right, cx + offset, cy, maxWidth, labelSize, labelAlpha,
                    Color.WHITE)
            }
        }
    }

    private fun drawTrigger(
        canvas: Canvas,
        element: ControlElement,
        state: RuntimeState?,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val value = if (state != null) state.value.coerceIn(0f, 1f) else 0f
        val radius = rect.height() * 0.42f

        fillPaint.color = Color.argb((a * 0.30f).toInt().coerceIn(0, 255), 220, 226, 232)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        if (value > 0.001f) {
            barRect.set(rect)
            val height = rect.height() * value
            barRect.top = rect.bottom - height
            val barRadius = min(radius, barRect.height() / 2f)
            fillPaint.color = Color.argb((a * 0.88f).toInt().coerceIn(0, 255), 0, 229, 255)
            canvas.drawRoundRect(barRect, barRadius, barRadius, fillPaint)
        }

        ringPaint.color = Color.argb((a * 0.90f).toInt().coerceIn(0, 255), 255, 255, 255)
        ringPaint.strokeWidth = max(1.8f * density, rect.height() * 0.055f)
        canvas.drawRoundRect(rect, radius, radius, ringPaint)

        drawLabel(canvas, element.displayLabel(), cx, cy, rect.width() * 0.80f,
            rect.height() * 0.62f, 0.95f, Color.WHITE)
    }

    private fun drawTapZone(
        canvas: Canvas,
        element: ControlElement,
        alpha: Float,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val radius = min(rect.width(), rect.height()) * 0.22f

        fillPaint.color = Color.argb((a * 0.45f).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        dashPaint.color = Color.argb(
            (alpha * 200f).toInt().coerceIn(30, 210),
            255, 255, 255
        )
        dashPaint.strokeWidth = max(1.5f * density, min(rect.width(), rect.height()) * 0.02f)
        canvas.drawRoundRect(rect, radius, radius, dashPaint)

        val tick = 16f * density
        cornerPaint.color = Color.argb((alpha * 255f).toInt().coerceIn(30, 255), 255, 255, 255)
        cornerPaint.strokeWidth = max(2f * density, min(rect.width(), rect.height()) * 0.025f)

        canvas.drawLine(rect.left, rect.top, rect.left + tick, rect.top, cornerPaint)
        canvas.drawLine(rect.left, rect.top, rect.left, rect.top + tick, cornerPaint)
        canvas.drawLine(rect.right, rect.top, rect.right - tick, rect.top, cornerPaint)
        canvas.drawLine(rect.right, rect.top, rect.right, rect.top + tick, cornerPaint)
        canvas.drawLine(rect.left, rect.bottom, rect.left + tick, rect.bottom, cornerPaint)
        canvas.drawLine(rect.left, rect.bottom, rect.left, rect.bottom - tick, cornerPaint)
        canvas.drawLine(rect.right, rect.bottom, rect.right - tick, rect.bottom, cornerPaint)
        canvas.drawLine(rect.right, rect.bottom, rect.right, rect.bottom - tick, cornerPaint)

        drawLabel(canvas, element.displayLabel(), cx, cy, rect.width() * 0.70f,
            min(rect.width(), rect.height()) * 0.20f, 0.58f, Color.WHITE)
    }

    private fun drawGyroIndicator(
        canvas: Canvas,
        element: ControlElement,
        a: Int,
        cx: Float,
        cy: Float
    ) {
        val r = rect.width() / 2f
        val active = gyroActive

        fillPaint.color = if (active) {
            Color.argb((a * 0.30f).toInt().coerceIn(0, 255), 0, 229, 255)
        } else {
            Color.argb((a * 0.22f).toInt().coerceIn(0, 255), 220, 224, 228)
        }
        canvas.drawCircle(cx, cy, r, fillPaint)

        ringPaint.color = if (active) {
            Color.argb((a * 0.95f).toInt().coerceIn(0, 255), 0, 229, 255)
        } else {
            Color.argb((a * 0.80f).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        ringPaint.strokeWidth = max(1.5f * density, r * 0.08f)
        canvas.drawCircle(cx, cy, r - ringPaint.strokeWidth / 2f, ringPaint)

        if (active) {
            val dotRadius = r * 0.26f
            val travel = max(0f, r - dotRadius - ringPaint.strokeWidth)
            val dotCx = cx + gyroX.coerceIn(-1f, 1f) * travel
            val dotCy = cy + gyroY.coerceIn(-1f, 1f) * travel
            fillPaint.color = Color.argb(255, 0, 229, 255)
            canvas.drawCircle(dotCx, dotCy, dotRadius, fillPaint)
        }

        val caption = element.displayLabel() + if (active) " ON" else " OFF"
        drawLabel(canvas, caption, cx, cy + r + 12f * density, r * 2.6f,
            9.5f * scaledDensity, 0.86f, Color.WHITE)
    }

    private fun drawSelection(canvas: Canvas, element: ControlElement) {
        boundsFor(element, rect)
        selectRect.set(rect)
        val inflate = 7f * density
        selectRect.inset(-inflate, -inflate)

        selectPaint.strokeWidth = 2f * density
        canvas.drawRoundRect(selectRect, 10f * density, 10f * density, selectPaint)

        val tick = 16f * density
        cornerPaint.color = COLOR_ACCENT
        cornerPaint.strokeWidth = 3f * density

        canvas.drawLine(selectRect.left, selectRect.top, selectRect.left + tick, selectRect.top,
            cornerPaint)
        canvas.drawLine(selectRect.left, selectRect.top, selectRect.left, selectRect.top + tick,
            cornerPaint)

        canvas.drawLine(selectRect.right, selectRect.top, selectRect.right - tick, selectRect.top,
            cornerPaint)
        canvas.drawLine(selectRect.right, selectRect.top, selectRect.right, selectRect.top + tick,
            cornerPaint)

        canvas.drawLine(selectRect.left, selectRect.bottom, selectRect.left + tick,
            selectRect.bottom, cornerPaint)
        canvas.drawLine(selectRect.left, selectRect.bottom, selectRect.left,
            selectRect.bottom - tick, cornerPaint)

        canvas.drawLine(selectRect.right, selectRect.bottom, selectRect.right - tick,
            selectRect.bottom, cornerPaint)
        canvas.drawLine(selectRect.right, selectRect.bottom, selectRect.right,
            selectRect.bottom - tick, cornerPaint)

        val caption = element.displayLabel()
        val captionCy = if (selectRect.top > 34f * density) {
            selectRect.top - 12f * density
        } else {
            selectRect.bottom + 14f * density
        }
        drawLabel(canvas, caption, (selectRect.left + selectRect.right) / 2f, captionCy,
            selectRect.width() + 40f * density, 10f * scaledDensity, 1f, COLOR_ACCENT)
    }

    /**
     * Рисует текст по центру (cx, cy) с тёмной обводкой.
     * Размер шрифта автоматически уменьшается, если текст не влезает в maxWidth.
     */
    private fun drawLabel(
        canvas: Canvas,
        text: String,
        cx: Float,
        cy: Float,
        maxWidth: Float,
        desiredSize: Float,
        alpha01: Float,
        color: Int
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || maxWidth <= 0f) return

        val minSize = 8f * scaledDensity
        var size = desiredSize.coerceAtLeast(minSize)

        textFillPaint.textSize = size
        val width = textFillPaint.measureText(trimmed)
        if (width > maxWidth && width > 0f) {
            size *= maxWidth / width
            if (size < 4f) size = 4f
            textFillPaint.textSize = size
        }

        val clampedAlpha = alpha01.coerceIn(0f, 1f)
        val fillAlpha = (clampedAlpha * 255f).toInt().coerceIn(0, 255)
        val outlineAlpha = (clampedAlpha * 140f).toInt().coerceIn(0, 200)

        textFillPaint.color = Color.argb(
            fillAlpha,
            Color.red(color),
            Color.green(color),
            Color.blue(color)
        )
        textOutlinePaint.textSize = size
        textOutlinePaint.strokeWidth = max(2f, size * 0.16f)
        textOutlinePaint.color = Color.argb(outlineAlpha, 0, 0, 0)

        val baseline = cy - (textFillPaint.descent() + textFillPaint.ascent()) / 2f

        canvas.drawText(trimmed, cx, baseline, textOutlinePaint)
        canvas.drawText(trimmed, cx, baseline, textFillPaint)
    }
}
"""


# ------------------------------------------------------------ Kotlin: activity ---

MAIN_ACTIVITY_KT = r"""
package com.strixx.gamepad

import android.app.AlertDialog
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Главная и единственная Activity приложения.
 *
 * Вся разметка строится программно — классические View, без Jetpack Compose.
 * Слои:
 *   GamepadCanvasView (весь экран) -> оверлей подключения -> кнопка Edit -> панель правки.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"

        private const val PREF_NAME = "strixx_prefs"
        private const val KEY_IP = "ip"
        private const val KEY_PROFILES = "profiles"
        private const val KEY_ACTIVE = "active_profile"
        private const val KEY_GYRO_ENABLED = "gyro_enabled"
        private const val KEY_GYRO_SENS = "gyro_sens"
        private const val KEY_INVERT_X = "invert_x"
        private const val KEY_INVERT_Y = "invert_y"
        private const val KEY_GYRO_GAMEPAD = "gyro_gamepad"

        private const val PORT = 5555
        private const val BASE_PIXELS_PER_RADIAN = 1100f

        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        private const val COLOR_ACCENT = 0xFF0A84FF.toInt()
        private const val COLOR_TEXT = 0xFFFFFFFF.toInt()
        private const val COLOR_HINT = 0xFF9AA4B2.toInt()
    }

    // ------------------------------------------------------------- команды ---

    private val commandValues = arrayOf(
        "KEY:LMB", "KEY:RMB", "KEY:MMB", "KEY:MB4", "KEY:MB5",
        "KEY:W", "KEY:A", "KEY:S", "KEY:D", "KEY:SPACE", "KEY:LSHIFT", "KEY:LCTRL",
        "KEY:C", "KEY:R", "KEY:E", "KEY:F", "KEY:G", "KEY:Q", "KEY:TAB", "KEY:ESC",
        "KEY:1", "KEY:2", "KEY:3", "KEY:4", "KEY:5",
        "XBTN:A", "XBTN:B", "XBTN:X", "XBTN:Y", "XBTN:LB", "XBTN:RB",
        "XBTN:LT", "XBTN:RT", "XBTN:LS", "XBTN:RS", "XBTN:START", "XBTN:BACK"
    )

    private val commandLabels = arrayOf(
        "Мышь: ЛКМ", "Мышь: ПКМ", "Мышь: Колесико", "Мышь: Боковая 1", "Мышь: Боковая 2",
        "Клавиша W", "Клавиша A", "Клавиша S", "Клавиша D",
        "Space / Прыжок", "Left Shift / Бег", "Left Ctrl / Присед",
        "Клавиша C", "Клавиша R", "Клавиша E", "Клавиша F", "Клавиша G", "Клавиша Q",
        "Tab", "Esc",
        "Цифра 1", "Цифра 2", "Цифра 3", "Цифра 4", "Цифра 5",
        "Xbox A", "Xbox B", "Xbox X", "Xbox Y", "Xbox LB", "Xbox RB",
        "Xbox LT", "Xbox RT", "Xbox LS", "Xbox RS", "Xbox Start", "Xbox Back"
    )

    private val triggerValues = arrayOf(
        "XAXIS:RT", "XAXIS:LT", "XBTN:RB", "XBTN:LB", "XBTN:RT", "XBTN:LT"
    )

    private val triggerLabels = arrayOf(
        "Xbox RT (аналоговый триггер)", "Xbox LT (аналоговый триггер)",
        "Xbox RB (бампер)", "Xbox LB (бампер)",
        "Xbox RT (как кнопка)", "Xbox LT (как кнопка)"
    )

    private val stickValues = arrayOf("WASD", "ARROWS", "LXLY", "RXRY")
    private val stickLabels = arrayOf(
        "WASD (KEY:W/A/S/D)", "Стрелки (KEY:UP/LEFT/DOWN/RIGHT)",
        "Xbox левый стик (XAXIS:LX/LY)", "Xbox правый стик (XAXIS:RX/RY)"
    )

    // --------------------------------------------------------------- поля ---

    private lateinit var prefs: SharedPreferences
    private lateinit var gson: Gson

    private lateinit var root: FrameLayout
    private lateinit var canvasView: GamepadCanvasView
    private lateinit var connectOverlay: FrameLayout
    private lateinit var editButton: Button
    private lateinit var editBar: LinearLayout

    private lateinit var ipEdit: EditText
    private lateinit var profileSpinner: Spinner
    private lateinit var gyroCheck: CheckBox
    private lateinit var connectButton: Button
    private lateinit var statusTextView: TextView

    private lateinit var udp: UdpClient
    private lateinit var gyro: GyroController

    private val profiles: ArrayList<LayoutProfile> = ArrayList()
    private var activeIndex: Int = 0

    private var editMode: Boolean = false
    private var connected: Boolean = false
    private var suppressSpinnerCallback: Boolean = false

    private var gyroEnabledActive: Boolean = false
    private var gyroSens: Float = 1.0f
    private var invertX: Boolean = false
    private var invertY: Boolean = false
    private var gyroGamepadMode: Boolean = false

    // ------------------------------------------------------------- lifecycle ---

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
        gson = GsonBuilder().disableHtmlEscaping().create()

        applyImmersiveFlags()
        loadSettings()
        loadProfiles()

        val initialHost = prefs.getString(KEY_IP, "")?.trim().orEmpty()
        udp = UdpClient(
            if (initialHost.isEmpty()) UdpClient.DEFAULT_HOST else initialHost,
            PORT
        )

        gyro = GyroController(this) { packet -> udp.send(packet) }
        gyro.onSample = { x, y ->
            if (canvasView.hasGyroIndicator()) {
                canvasView.setGyroState(gyro.isRunning, x, y)
            }
        }
        applyGyroSettings()

        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        setContentView(root)

        canvasView = GamepadCanvasView(this)
        canvasView.onPacket = { packet -> udp.send(packet) }
        canvasView.onProfileChanged = { saveProfiles() }
        canvasView.onSelectionChanged = { _ -> }
        root.addView(canvasView, FrameLayout.LayoutParams(MATCH, MATCH))

        buildConnectOverlay()
        buildEditButton()
        buildEditBar()

        applyActiveProfileToCanvas()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (editMode) {
                    setEditMode(false)
                } else {
                    finish()
                }
            }
        })

        Log.d(TAG, "MainActivity создана, профилей: ${profiles.size}")
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFlags()
        if (connected) {
            applyGyroSettings()
            applyGyroRunState()
        }
    }

    override fun onPause() {
        gyro.stop()
        canvasView.setGyroState(false, 0f, 0f)
        super.onPause()
    }

    override fun onDestroy() {
        gyro.release()
        udp.close()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFlags()
    }

    // -------------------------------------------------------------- immersive ---

    private fun applyImmersiveFlags() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    // ------------------------------------------------------------- настройки ---

    private fun loadSettings() {
        gyroEnabledActive = prefs.getBoolean(KEY_GYRO_ENABLED, false)
        gyroSens = prefs.getFloat(KEY_GYRO_SENS, 1.0f).coerceIn(0.2f, 4.0f)
        invertX = prefs.getBoolean(KEY_INVERT_X, false)
        invertY = prefs.getBoolean(KEY_INVERT_Y, false)
        gyroGamepadMode = prefs.getBoolean(KEY_GYRO_GAMEPAD, false)
    }

    private fun saveSettings() {
        prefs.edit()
            .putBoolean(KEY_GYRO_ENABLED, gyroEnabledActive)
            .putFloat(KEY_GYRO_SENS, gyroSens)
            .putBoolean(KEY_INVERT_X, invertX)
            .putBoolean(KEY_INVERT_Y, invertY)
            .putBoolean(KEY_GYRO_GAMEPAD, gyroGamepadMode)
            .apply()
    }

    private fun applyGyroSettings() {
        gyro.sensitivityX = gyroSens
        gyro.sensitivityY = gyroSens
        gyro.invertX = invertX
        gyro.invertY = invertY
        gyro.mousePixelsPerRadian = BASE_PIXELS_PER_RADIAN * gyroSens
        gyro.mode = if (gyroGamepadMode) {
            GyroController.Mode.GAMEPAD
        } else {
            GyroController.Mode.MOUSE
        }
    }

    private fun applyGyroRunState() {
        if (gyroEnabledActive && connected) {
            if (!gyro.isAvailable) {
                toast("Гироскоп недоступен на этом устройстве")
                canvasView.setGyroState(false, 0f, 0f)
                return
            }
            applyGyroSettings()
            gyro.start()
            canvasView.setGyroState(gyro.isRunning, gyro.outputX, gyro.outputY)
        } else {
            gyro.stop()
            canvasView.setGyroState(false, 0f, 0f)
        }
    }

    // ------------------------------------------------------------- профили ---

    private fun loadProfiles() {
        profiles.clear()
        val json = prefs.getString(KEY_PROFILES, null)
        if (!json.isNullOrBlank()) {
            try {
                val type = object : TypeToken<ArrayList<LayoutProfile?>>() {}.type
                val loaded: List<LayoutProfile?>? = gson.fromJson(json, type)
                if (loaded != null) {
                    for (item in loaded) {
                        val candidate: LayoutProfile? = item
                        if (candidate == null) continue
                        profiles.add(LayoutFactory.sanitize(candidate))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось прочитать профили: ${e.message}")
            }
        }

        if (profiles.isEmpty()) {
            profiles.add(LayoutFactory.shooterProfile())
            profiles.add(LayoutFactory.xboxProfile())
        }

        activeIndex = prefs.getInt(KEY_ACTIVE, 0).coerceIn(0, profiles.size - 1)
    }

    private fun saveProfiles() {
        for (p in profiles) p.normalize()
        prefs.edit()
            .putString(KEY_PROFILES, gson.toJson(profiles))
            .putInt(KEY_ACTIVE, activeIndex)
            .apply()
    }

    private fun activeProfile(): LayoutProfile? {
        if (profiles.isEmpty()) return null
        activeIndex = activeIndex.coerceIn(0, profiles.size - 1)
        return profiles[activeIndex]
    }

    private fun applyActiveProfileToCanvas() {
        val profile = activeProfile() ?: return
        profile.normalize()
        canvasView.setProfile(profile)
        canvasView.onPacket = { packet -> udp.send(packet) }
        canvasView.onProfileChanged = { saveProfiles() }
    }

    private fun refreshProfileSpinner() {
        val names = ArrayList<String>()
        for (p in profiles) names.add(p.name)

        suppressSpinnerCallback = true
        profileSpinner.adapter = darkAdapter(names)
        profileSpinner.setSelection(activeIndex.coerceIn(0, profiles.size - 1), false)
        suppressSpinnerCallback = false

        profileSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (suppressSpinnerCallback) return
                if (position !in profiles.indices) return
                if (position == activeIndex) return

                activeIndex = position
                prefs.edit().putInt(KEY_ACTIVE, activeIndex).apply()
                setEditMode(false)
                applyActiveProfileToCanvas()
                saveProfiles()
                toast("Профиль: " + profiles[activeIndex].name)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // Ничего не делаем.
            }
        }
    }

    // --------------------------------------------------- программная разметка ---

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun panelBackground(): GradientDrawable {
        val bg = GradientDrawable()
        bg.cornerRadius = dp(16f)
        bg.setColor(Color.argb(228, 12, 14, 18))
        bg.setStroke(dp(1f).toInt(), Color.argb(80, 255, 255, 255))
        return bg
    }

    private fun fieldBackground(): GradientDrawable {
        val bg = GradientDrawable()
        bg.cornerRadius = dp(8f)
        bg.setColor(Color.argb(255, 24, 28, 34))
        bg.setStroke(dp(1f).toInt(), Color.argb(120, 255, 255, 255))
        return bg
    }

    private fun styleButton(button: Button, filled: Boolean) {
        button.isAllCaps = false
        button.textSize = 15f
        button.setTextColor(Color.WHITE)
        button.minimumHeight = dp(48f).toInt()
        button.stateListAnimator = null

        val bg = GradientDrawable()
        bg.cornerRadius = dp(10f)
        if (filled) {
            bg.setColor(COLOR_ACCENT)
        } else {
            bg.setColor(Color.argb(190, 32, 38, 46))
            bg.setStroke(dp(1f).toInt(), Color.argb(110, 255, 255, 255))
        }
        button.background = bg
        button.setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
    }

    private fun dialogLabel(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(COLOR_TEXT)
        tv.textSize = 14f
        tv.setPadding(0, dp(10f).toInt(), 0, dp(4f).toInt())
        return tv
    }

    private fun darkAdapter(items: List<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            items
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                if (view is TextView) {
                    view.setTextColor(COLOR_TEXT)
                    view.textSize = 15f
                }
                return view
            }

            override fun getDropDownView(
                position: Int,
                convertView: View?,
                parent: ViewGroup
            ): View {
                val view = super.getDropDownView(position, convertView, parent)
                if (view is TextView) {
                    view.setTextColor(Color.BLACK)
                    view.textSize = 15f
                }
                return view
            }
        }
    }

    private fun buildSeekBlock(
        title: String,
        min: Float,
        max: Float,
        initial: Float,
        out: (Float) -> Unit
    ): LinearLayout {
        val clamped = initial.coerceIn(min, max)
        out(clamped)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.VERTICAL
        row.setPadding(0, dp(6f).toInt(), 0, 0)

        val label = TextView(this)
        label.setTextColor(COLOR_TEXT)
        label.textSize = 14f
        label.text = String.format(Locale.US, "%s: %.2f", title, clamped)
        row.addView(label)

        val steps = 100
        val seek = SeekBar(this)
        seek.max = steps
        val startProgress = (((clamped - min) / (max - min)) * steps).roundToInt()
            .coerceIn(0, steps)
        seek.progress = startProgress

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = min + (max - min) * (progress.toFloat() / steps.toFloat())
                label.text = String.format(Locale.US, "%s: %.2f", title, value)
                out(value)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                // Не используется.
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                // Не используется.
            }
        })

        row.addView(seek)
        return row
    }

    private fun buildCheckRow(text: String, checked: Boolean, out: (Boolean) -> Unit): CheckBox {
        val box = CheckBox(this)
        box.text = text
        box.setTextColor(COLOR_TEXT)
        box.textSize = 14f
        box.isChecked = checked
        out(checked)
        box.setOnCheckedChangeListener { _, isChecked -> out(isChecked) }
        return box
    }

    private fun createCommandSpinner(
        labels: Array<String>,
        values: Array<String>,
        current: String,
        onPick: (String) -> Unit
    ): Spinner {
        val spinner = Spinner(this)
        spinner.background = fieldBackground()
        spinner.adapter = darkAdapter(labels.toList())

        var index = 0
        for (i in values.indices) {
            if (values[i] == current) {
                index = i
                break
            }
        }
        spinner.setSelection(index, false)

        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (position in values.indices) onPick(values[position])
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                // Не используется.
            }
        }
        return spinner
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // -------------------------------------------------- оверлей подключения ---

    private fun buildConnectOverlay() {
        val overlay = FrameLayout(this)
        overlay.setBackgroundColor(Color.argb(175, 0, 0, 0))

        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.background = panelBackground()
        panel.setPadding(dp(18f).toInt(), dp(14f).toInt(), dp(18f).toInt(), dp(14f).toInt())

        val title = TextView(this)
        title.text = "STRIXX GAMEPAD"
        title.setTextColor(COLOR_TEXT)
        title.textSize = 20f
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        title.gravity = Gravity.CENTER
        panel.addView(title)

        val subtitle = TextView(this)
        subtitle.text = "Клиент ввода для PC-сервера (UDP 5555)"
        subtitle.setTextColor(COLOR_HINT)
        subtitle.textSize = 12f
        subtitle.gravity = Gravity.CENTER
        subtitle.setPadding(0, dp(2f).toInt(), 0, dp(8f).toInt())
        panel.addView(subtitle)

        panel.addView(dialogLabel("IP-адрес ПК"))

        val ip = EditText(this)
        ip.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        ip.singleLine = true
        ip.setTextColor(COLOR_TEXT)
        ip.setHintTextColor(COLOR_HINT)
        ip.hint = "192.168.1.50"
        ip.background = fieldBackground()
        ip.setPadding(dp(10f).toInt(), dp(9f).toInt(), dp(10f).toInt(), dp(9f).toInt())
        ip.setText(prefs.getString(KEY_IP, ""))
        panel.addView(ip)
        ipEdit = ip

        panel.addView(dialogLabel("Профиль раскладки"))

        val spinner = Spinner(this)
        spinner.background = fieldBackground()
        panel.addView(spinner)
        profileSpinner = spinner

        val gyroBox = CheckBox(this)
        gyroBox.text = "Включить гироскоп (обзор поворотом устройства)"
        gyroBox.setTextColor(COLOR_TEXT)
        gyroBox.textSize = 14f
        gyroBox.isChecked = gyroEnabledActive
        gyroBox.setPadding(0, dp(10f).toInt(), 0, dp(4f).toInt())
        gyroBox.setOnCheckedChangeListener { _, checked ->
            gyroEnabledActive = checked
            prefs.edit().putBoolean(KEY_GYRO_ENABLED, checked).apply()
            applyGyroRunState()
        }
        panel.addView(gyroBox)
        gyroCheck = gyroBox

        val connect = Button(this)
        connect.text = "Connect"
        styleButton(connect, filled = true)
        connect.textSize = 18f
        connect.minimumHeight = dp(56f).toInt()
        connect.setOnClickListener { doConnect() }
        panel.addView(
            connect,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12f).toInt() }
        )
        connectButton = connect

        val status = TextView(this)
        status.setTextColor(COLOR_HINT)
        status.textSize = 12f
        status.gravity = Gravity.CENTER
        status.text = "Введите IP-адрес ПК и нажмите Connect"
        panel.addView(
            status,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8f).toInt() }
        )
        statusTextView = status

        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.addView(panel)

        val lp = FrameLayout.LayoutParams(dp(420f).toInt(), MATCH)
        lp.gravity = Gravity.CENTER
        lp.setMargins(0, dp(10f).toInt(), 0, dp(10f).toInt())
        overlay.addView(scroll, lp)

        root.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
        connectOverlay = overlay

        refreshProfileSpinner()
    }

    // ------------------------------------------------------------ кнопка Edit ---

    private fun buildEditButton() {
        val button = Button(this)
        button.text = "Edit"
        styleButton(button, filled = false)
        button.visibility = View.GONE
        button.setOnClickListener { setEditMode(!editMode) }
        button.setOnLongClickListener {
            setEditMode(false)
            editButton.visibility = View.GONE
            connectOverlay.visibility = View.VISIBLE
            refreshProfileSpinner()
            true
        }

        val lp = FrameLayout.LayoutParams(WRAP, WRAP)
        lp.gravity = Gravity.TOP or Gravity.END
        lp.setMargins(0, dp(10f).toInt(), dp(10f).toInt(), 0)
        root.addView(button, lp)
        editButton = button
    }

    // ------------------------------------------------------------- панель правки ---

    private fun buildEditBar() {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.setBackgroundColor(Color.argb(220, 10, 12, 16))
        bar.setPadding(dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt())
        bar.visibility = View.GONE

        val addBtn = Button(this)
        addBtn.text = "Add"
        styleButton(addBtn, filled = false)
        addBtn.setOnClickListener { showAddDialog() }

        val editBtn = Button(this)
        editBtn.text = "Edit"
        styleButton(editBtn, filled = false)
        editBtn.setOnClickListener { showEditDialog() }

        val delBtn = Button(this)
        delBtn.text = "Delete"
        styleButton(delBtn, filled = false)
        delBtn.setOnClickListener {
            if (canvasView.deleteSelected()) {
                saveProfiles()
                toast("Элемент удалён")
            } else {
                toast("Сначала выделите элемент")
            }
        }

        val setBtn = Button(this)
        setBtn.text = "Settings"
        styleButton(setBtn, filled = false)
        setBtn.setOnClickListener { showSettingsDialog() }

        val btnParams = LinearLayout.LayoutParams(0, WRAP, 1f)
        val margin = dp(4f).toInt()
        btnParams.setMargins(margin, 0, margin, 0)

        bar.addView(addBtn, btnParams)
        bar.addView(editBtn, LinearLayout.LayoutParams(btnParams))
        bar.addView(delBtn, LinearLayout.LayoutParams(btnParams))
        bar.addView(setBtn, LinearLayout.LayoutParams(btnParams))

        val lp = FrameLayout.LayoutParams(MATCH, WRAP)
        lp.gravity = Gravity.BOTTOM
        root.addView(bar, lp)
        editBar = bar
    }

    private fun setEditMode(on: Boolean) {
        if (editMode == on) return
        editMode = on
        canvasView.isEditMode = on
        editButton.text = if (on) "Done" else "Edit"
        editBar.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) {
            saveProfiles()
        }
    }

    // ----------------------------------------------------------- подключение ---

    private fun doConnect() {
        val ip = ipEdit.text.toString().trim()
        if (ip.isEmpty()) {
            statusTextView.text = "Укажите IP-адрес ПК"
            toast("Укажите IP-адрес ПК")
            return
        }

        prefs.edit().putString(KEY_IP, ip).apply()
        udp.setTarget(ip, PORT)

        saveSettings()
        saveProfiles()

        connected = true
        applyGyroSettings()
        applyActiveProfileToCanvas()
        applyGyroRunState()

        connectOverlay.visibility = View.GONE
        editButton.visibility = View.VISIBLE
        setEditMode(false)

        toast("Подключение к " + ip + ":" + PORT)
    }

    // ------------------------------------------------------------- диалоги ---

    private fun showAddDialog() {
        if (canvasView.profile == null) {
            toast("Сначала подключитесь к ПК")
            return
        }

        val items = arrayOf(
            "Кнопка",
            "Стик (WASD / оси Xbox)",
            "Тачпад (обзор)",
            "Триггер / бампер"
        )

        AlertDialog.Builder(this)
            .setTitle("Добавить элемент")
            .setItems(items) { _, which ->
                val element: ControlElement = when (which) {
                    0 -> ControlElement(
                        type = ControlType.BUTTON,
                        label = "LMB",
                        xPercent = 50f,
                        yPercent = 50f,
                        radiusPercent = 8f,
                        alpha = 0.40f,
                        command = "KEY:LMB"
                    )
                    1 -> ControlElement(
                        type = ControlType.STICK,
                        label = "WASD",
                        xPercent = 22f,
                        yPercent = 62f,
                        radiusPercent = 13f,
                        alpha = 0.32f,
                        stickMode = StickMode.KEYBOARD,
                        upCommand = "KEY:W",
                        downCommand = "KEY:S",
                        leftCommand = "KEY:A",
                        rightCommand = "KEY:D"
                    )
                    2 -> ControlElement(
                        type = ControlType.TAPZONE,
                        label = "LOOK",
                        xPercent = 50f,
                        yPercent = 50f,
                        radiusPercent = 14f,
                        alpha = 0.12f,
                        tapSensitivity = 1.0f
                    )
                    else -> ControlElement(
                        type = ControlType.TRIGGER,
                        label = "RT",
                        xPercent = 88f,
                        yPercent = 15f,
                        radiusPercent = 6f,
                        alpha = 0.42f,
                        axisCommand = "RT"
                    )
                }

                val count = canvasView.profile?.elements?.size ?: 0
                val offset = (count % 5) * 4f
                element.xPercent = (element.xPercent + offset).coerceIn(6f, 94f)
                element.yPercent = (element.yPercent + offset).coerceIn(6f, 94f)

                val added = canvasView.addElement(element)
                canvasView.selectElement(added.id)
                setEditMode(true)
                saveProfiles()
                toast("Добавлен элемент: " + added.displayLabel())
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showEditDialog() {
        val element = canvasView.selectedElement
        if (element == null) {
            toast("Сначала выделите элемент на экране")
            return
        }

        val scroll = ScrollView(this)
        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(18f).toInt(), dp(10f).toInt(), dp(18f).toInt(), dp(10f).toInt())
        scroll.addView(content)

        content.addView(dialogLabel("Подпись элемента"))
        val labelEdit = EditText(this)
        labelEdit.setText(element.label)
        labelEdit.setTextColor(COLOR_TEXT)
        labelEdit.setHintTextColor(COLOR_HINT)
        labelEdit.hint = "Например: LMB"
        labelEdit.background = fieldBackground()
        labelEdit.setPadding(dp(10f).toInt(), dp(8f).toInt(), dp(10f).toInt(), dp(8f).toInt())
        content.addView(labelEdit)

        var newRadius = element.radiusPercent
        content.addView(
            buildSeekBlock("Размер (радиус, %)", 2f, 40f, element.radiusPercent) { v ->
                newRadius = v
            }
        )

        var newAlpha = element.alpha
        content.addView(
            buildSeekBlock("Прозрачность", 0.10f, 1.00f, element.alpha) { v ->
                newAlpha = v
            }
        )

        var pickedCommand = element.command
        var pickedTrigger = if (element.axisCommand.isNotBlank()) {
            "XAXIS:" + element.axisCommand
        } else {
            element.command
        }
        var pickedStick = detectStickPreset(element)

        when (element.type) {
            ControlType.BUTTON -> {
                content.addView(dialogLabel("Привязанная команда"))
                val options = commandOptions(element.command)
                content.addView(
                    createCommandSpinner(options.first, options.second, element.command) { v ->
                        pickedCommand = v
                    }
                )
            }

            ControlType.TRIGGER -> {
                content.addView(dialogLabel("Триггер / бампер"))
                val options = triggerOptions(pickedTrigger)
                content.addView(
                    createCommandSpinner(options.first, options.second, pickedTrigger) { v ->
                        pickedTrigger = v
                    }
                )
            }

            ControlType.STICK -> {
                content.addView(dialogLabel("Режим стика"))
                content.addView(
                    createCommandSpinner(
                        stickLabels,
                        stickValues,
                        detectStickPreset(element)
                    ) { v ->
                        pickedStick = v
                    }
                )
            }

            ControlType.TAPZONE -> {
                content.addView(
                    dialogLabel("Тачпад отправляет MOUSE:<dx>:<dy>. Скорость задаётся в Settings.")
                )
            }

            ControlType.GYRO_INDICATOR -> {
                content.addView(
                    dialogLabel("Индикатор гироскопа. Отображает состояние и вектор наклона.")
                )
            }
        }

        AlertDialog.Builder(this)
            .setTitle("Настройка элемента")
            .setView(scroll)
            .setPositiveButton("Сохранить") { _, _ ->
                element.label = labelEdit.text.toString().trim()
                element.radiusPercent = newRadius
                element.alpha = newAlpha

                when (element.type) {
                    ControlType.BUTTON -> {
                        element.command = pickedCommand
                    }

                    ControlType.TRIGGER -> {
                        if (pickedTrigger.startsWith("XAXIS:")) {
                            element.axisCommand = pickedTrigger
                                .substringAfter("XAXIS:")
                                .trim()
                            element.command = ""
                        } else {
                            element.axisCommand = ""
                            element.command = pickedTrigger
                        }
                    }

                    ControlType.STICK -> {
                        applyStickPreset(element, pickedStick)
                    }

                    ControlType.TAPZONE -> {
                        // Команда не требуется.
                    }

                    ControlType.GYRO_INDICATOR -> {
                        // Команда не требуется.
                    }
                }

                element.normalize()
                canvasView.invalidate()
                saveProfiles()
                toast("Элемент обновлён")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showSettingsDialog() {
        val profile = activeProfile()
        if (profile == null) {
            toast("Профиль не загружен")
            return
        }

        val scroll = ScrollView(this)
        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(18f).toInt(), dp(10f).toInt(), dp(18f).toInt(), dp(10f).toInt())
        scroll.addView(content)

        content.addView(dialogLabel("Скорость тачпада (обзор)"))
        var newTouch = profile.touchSensitivity
        content.addView(
            buildSeekBlock("Тачпад", 0.20f, 4.00f, profile.touchSensitivity) { v ->
                newTouch = v
            }
        )

        content.addView(dialogLabel("Чувствительность гироскопа"))
        var newSens = gyroSens
        content.addView(
            buildSeekBlock("Гироскоп", 0.20f, 4.00f, gyroSens) { v ->
                newSens = v
            }
        )

        var newInvertX = invertX
        content.addView(
            buildCheckRow("Инверсия оси X гироскопа", invertX) { v ->
                newInvertX = v
            }
        )

        var newInvertY = invertY
        content.addView(
            buildCheckRow("Инверсия оси Y гироскопа", invertY) { v ->
                newInvertY = v
            }
        )

        var newGamepad = gyroGamepadMode
        content.addView(
            buildCheckRow(
                "Гироскоп как правый стик Xbox (XAXIS:RX / XAXIS:RY)",
                gyroGamepadMode
            ) { v ->
                newGamepad = v
            }
        )

        AlertDialog.Builder(this)
            .setTitle("Настройки")
            .setView(scroll)
            .setPositiveButton("Сохранить") { _, _ ->
                profile.touchSensitivity = newTouch
                profile.normalize()

                gyroSens = newSens
                invertX = newInvertX
                invertY = newInvertY
                gyroGamepadMode = newGamepad

                applyGyroSettings()
                saveSettings()
                saveProfiles()
                applyGyroRunState()

                toast("Настройки сохранены")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    // ------------------------------------------------------ списки команд ---

    private fun commandOptions(current: String): Pair<Array<String>, Array<String>> {
        val labels = ArrayList<String>()
        val values = ArrayList<String>()

        labels.add("— Не назначено —")
        values.add("")

        labels.addAll(commandLabels.toList())
        values.addAll(commandValues.toList())

        if (current.isNotEmpty() && !values.contains(current)) {
            labels.add(current + " (текущая)")
            values.add(current)
        }

        return Pair(labels.toTypedArray(), values.toTypedArray())
    }

    private fun triggerOptions(current: String): Pair<Array<String>, Array<String>> {
        val labels = ArrayList<String>()
        val values = ArrayList<String>()

        labels.addAll(triggerLabels.toList())
        values.addAll(triggerValues.toList())

        if (current.isNotEmpty() && !values.contains(current)) {
            labels.add(current + " (текущая)")
            values.add(current)
        }

        return Pair(labels.toTypedArray(), values.toTypedArray())
    }

    // --------------------------------------------------------- пресеты стика ---

    private fun detectStickPreset(element: ControlElement): String {
        if (element.stickMode == StickMode.AXIS) {
            val x = element.axisXName.uppercase(Locale.US)
            val y = element.axisYName.uppercase(Locale.US)
            if (x == "RX" || y == "RY") return "RXRY"
            return "LXLY"
        }
        val up = element.upCommand.uppercase(Locale.US)
        if (up.endsWith("UP")) return "ARROWS"
        return "WASD"
    }

    private fun applyStickPreset(element: ControlElement, preset: String) {
        when (preset) {
            "WASD" -> {
                element.stickMode = StickMode.KEYBOARD
                element.upCommand = "KEY:W"
                element.downCommand = "KEY:S"
                element.leftCommand = "KEY:A"
                element.rightCommand = "KEY:D"
                element.axisXName = ""
                element.axisYName = ""
            }

            "ARROWS" -> {
                element.stickMode = StickMode.KEYBOARD
                element.upCommand = "KEY:UP"
                element.downCommand = "KEY:DOWN"
                element.leftCommand = "KEY:LEFT"
                element.rightCommand = "KEY:RIGHT"
                element.axisXName = ""
                element.axisYName = ""
            }

            "LXLY" -> {
                element.stickMode = StickMode.AXIS
                element.axisXName = "LX"
                element.axisYName = "LY"
            }

            "RXRY" -> {
                element.stickMode = StickMode.AXIS
                element.axisXName = "RX"
                element.axisYName = "RY"
            }
        }
    }
}
"""


# --------------------------------------------------------------- ресурсы ---

STRINGS_XML = r"""
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">StrixX Gamepad</string>
</resources>
"""


COLORS_XML = r"""
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <color name="ic_launcher_background">#0A0E14</color>
</resources>
"""


THEMES_XML = r"""
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <style name="Theme.StrixXGamepad" parent="Theme.AppCompat.NoActionBar">
        <item name="android:windowBackground">@android:color/black</item>
        <item name="android:statusBarColor">@android:color/black</item>
        <item name="android:navigationBarColor">@android:color/black</item>
        <item name="colorAccent">#0A84FF</item>
        <item name="android:textColorPrimary">#FFFFFF</item>
        <item name="android:textColorSecondary">#9AA4B2</item>
    </style>
</resources>
"""


BACKUP_RULES_XML = r"""
<?xml version="1.0" encoding="utf-8"?>
<full-backup-content>
    <include domain="sharedpref" path="." />
</full-backup-content>
"""


DATA_EXTRACTION_RULES_XML = r"""
<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
    <cloud-backup>
        <include domain="sharedpref" path="." />
    </cloud-backup>
    <device-transfer>
        <include domain="sharedpref" path="." />
    </device-transfer>
</data-extraction-rules>
"""


IC_LAUNCHER_FOREGROUND_XML = r"""
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#0A84FF"
        android:pathData="M34,46 h40 a8,8 0 0 1 8,8 v8 a8,8 0 0 1 -8,8 h-40 a8,8 0 0 1 -8,-8 v-8 a8,8 0 0 1 8,-8 z" />
    <path
        android:fillColor="#FFFFFF"
        android:pathData="M42,54 h8 v4 h4 v8 h-4 v4 h-8 v-4 h-4 v-8 h4 z" />
    <path
        android:fillColor="#0A0E14"
        android:pathData="M68,54 m-5,0 a5,5 0 1,0 10,0 a5,5 0 1,0 -10,0" />
</vector>
"""


IC_LAUNCHER_XML = r"""
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
</adaptive-icon>
"""


IC_LAUNCHER_ROUND_XML = r"""
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
</adaptive-icon>
"""


PROGUARD_RULES_PRO = r"""
# Gson
-keep class com.strixx.gamepad.ControlElement { *; }
-keep class com.strixx.gamepad.LayoutProfile { *; }
-keep class com.strixx.gamepad.ControlType { *; }
-keep class com.strixx.gamepad.StickMode { *; }
-keepattributes Signature
-keepattributes *Annotation*
-dontwarn sun.misc.**
"""


# ----------------------------------------------------------- GitHub Actions ---

WORKFLOW_YML = r"""
name: Build Debug APK

on:
  push:
    branches:
      - "**"
  pull_request:
    branches:
      - "**"
  workflow_dispatch:

permissions:
  contents: read

jobs:
  build:
    runs-on: ubuntu-latest

    steps:
      - name: Checkout repository
        uses: actions/checkout@v4

      - name: Set up JDK 21
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: "21"

      - name: Set up Android SDK
        uses: android-actions/setup-android@v3

      - name: Install Android SDK 37 and build-tools
        run: |
          yes | sdkmanager --licenses || true
          sdkmanager "platform-tools" "platforms;android-37"
          BUILD_TOOLS=$(sdkmanager --list 2>/dev/null | grep -o 'build-tools;3[0-9][0-9.]*' | sort -V | tail -1 | cut -d';' -f2)
          echo "Detected build-tools: ${BUILD_TOOLS}"
          if [ -n "${BUILD_TOOLS}" ]; then
            sdkmanager "build-tools;${BUILD_TOOLS}"
          fi
          sdkmanager --list_installed

      - name: Set up Gradle 8.10.2
        uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: "8.10.2"

      - name: Build debug APK
        run: gradle assembleDebug --no-daemon --stacktrace

      - name: Upload debug APK
        uses: actions/upload-artifact@v4
        with:
          name: app-debug-apk
          path: app/build/outputs/apk/debug/app-debug.apk
          if-no-files-found: error
          retention-days: 14
"""


# ------------------------------------------------------------------- main ---

def main() -> None:
    print("Развертывание проекта StrixX Gamepad в каталог:")
    print("  " + PROJECT_ROOT)
    print()

    write_file("server.py", SERVER_PY)

    write_file("settings.gradle.kts", SETTINGS_GRADLE)
    write_file("build.gradle.kts", ROOT_BUILD_GRADLE)
    write_file("gradle.properties", GRADLE_PROPERTIES)
    write_file("app/build.gradle.kts", APP_BUILD_GRADLE)
    write_file("app/proguard-rules.pro", PROGUARD_RULES_PRO)

    write_file("app/src/main/AndroidManifest.xml", ANDROID_MANIFEST)

    write_file("app/src/main/java/com/strixx/gamepad/UdpClient.kt", UDP_CLIENT_KT)
    write_file("app/src/main/java/com/strixx/gamepad/GyroController.kt", GYRO_CONTROLLER_KT)
    write_file("app/src/main/java/com/strixx/gamepad/ControlModels.kt", CONTROL_MODELS_KT)
    write_file("app/src/main/java/com/strixx/gamepad/GamepadCanvasView.kt", GAMEPAD_CANVAS_VIEW_KT)
    write_file("app/src/main/java/com/strixx/gamepad/MainActivity.kt", MAIN_ACTIVITY_KT)

    write_file("app/src/main/res/values/strings.xml", STRINGS_XML)
    write_file("app/src/main/res/values/colors.xml", COLORS_XML)
    write_file("app/src/main/res/values/themes.xml", THEMES_XML)
    write_file("app/src/main/res/xml/backup_rules.xml", BACKUP_RULES_XML)
    write_file("app/src/main/res/xml/data_extraction_rules.xml", DATA_EXTRACTION_RULES_XML)
    write_file("app/src/main/res/drawable/ic_launcher_foreground.xml", IC_LAUNCHER_FOREGROUND_XML)
    write_file("app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml", IC_LAUNCHER_XML)
    write_file("app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml", IC_LAUNCHER_ROUND_XML)

    write_file(".github/workflows/build.yml", WORKFLOW_YML)

    print()
    print("Проект успешно развернут!")


if __name__ == "__main__":
    main()