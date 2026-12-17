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
