"""Virtual mouse output for Linux (uinput), Windows (SendInput) and macOS (Quartz events)."""
import ctypes
import json
import os
import struct
import sys
import time

LEFT, RIGHT, MIDDLE = 0, 1, 2


class MouseError(Exception):
    """The mouse cannot be controlled; the message says what to do about it."""


class PrintMouse:
    """--dry-run: print events as JSON lines instead of moving the pointer."""

    def _out(self, *event):
        print(json.dumps(event), flush=True)

    def move(self, dx, dy):
        self._out("move", dx, dy)

    def scroll(self, hires, notches):
        self._out("scroll", hires, notches)

    def button(self, button, down):
        self._out("button", button, int(down))

    def close(self):
        pass


class UinputMouse:
    EV_SYN, EV_KEY, EV_REL = 0, 1, 2
    REL_X, REL_Y, REL_WHEEL, REL_WHEEL_HI_RES = 0, 1, 8, 11
    BTN_LEFT = 0x110  # right and middle follow
    SET_EVBIT, SET_KEYBIT, SET_RELBIT = 0x40045564, 0x40045565, 0x40045566
    DEV_SETUP, DEV_CREATE, DEV_DESTROY = 0x405C5503, 0x5501, 0x5502

    def __init__(self):
        from fcntl import ioctl

        self.ioctl = ioctl
        try:
            self.fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
        except OSError as e:
            raise MouseError(f"Cannot open /dev/uinput ({e.strerror}). "
                             "See 'uinput permission' in README.md.") from e
        for ev in (self.EV_KEY, self.EV_REL):
            ioctl(self.fd, self.SET_EVBIT, ev)
        for button in (LEFT, RIGHT, MIDDLE):
            ioctl(self.fd, self.SET_KEYBIT, self.BTN_LEFT + button)
        for rel in (self.REL_X, self.REL_Y, self.REL_WHEEL, self.REL_WHEEL_HI_RES):
            ioctl(self.fd, self.SET_RELBIT, rel)
        setup = struct.pack("HHHH80sI", 0x06, 0x1209, 0x5754, 1, b"Wrist Trackpad", 0)
        ioctl(self.fd, self.DEV_SETUP, setup)
        ioctl(self.fd, self.DEV_CREATE)

    def _emit(self, *events):
        data = b"".join(struct.pack("llHHi", 0, 0, *e) for e in events)
        os.write(self.fd, data + struct.pack("llHHi", 0, 0, self.EV_SYN, 0, 0))

    def move(self, dx, dy):
        self._emit((self.EV_REL, self.REL_X, dx), (self.EV_REL, self.REL_Y, dy))

    def scroll(self, hires, notches):
        events = [(self.EV_REL, self.REL_WHEEL_HI_RES, hires)]
        if notches:
            events.append((self.EV_REL, self.REL_WHEEL, notches))
        self._emit(*events)

    def button(self, button, down):
        self._emit((self.EV_KEY, self.BTN_LEFT + button, int(down)))

    def close(self):
        self.ioctl(self.fd, self.DEV_DESTROY)
        os.close(self.fd)


class WindowsMouse:
    MOVE, WHEEL = 0x0001, 0x0800
    BUTTONS = {LEFT: (0x0002, 0x0004), RIGHT: (0x0008, 0x0010), MIDDLE: (0x0020, 0x0040)}

    def __init__(self):
        class MouseInput(ctypes.Structure):
            _fields_ = [("dx", ctypes.c_int32), ("dy", ctypes.c_int32), ("data", ctypes.c_uint32),
                        ("flags", ctypes.c_uint32), ("time", ctypes.c_uint32),
                        ("extra", ctypes.c_size_t)]

        class Input(ctypes.Structure):
            # The real struct holds a union, of which MOUSEINPUT is the largest member.
            _fields_ = [("type", ctypes.c_uint32), ("mouse", MouseInput)]

        self.Input, self.MouseInput = Input, MouseInput
        self.user32 = ctypes.WinDLL("user32", use_last_error=True)
        self.user32.SendInput.argtypes = [ctypes.c_uint, ctypes.POINTER(Input), ctypes.c_int]
        self.user32.SendInput.restype = ctypes.c_uint

    def _send(self, flags, dx=0, dy=0, data=0):
        event = self.Input(0, self.MouseInput(dx, dy, data & 0xFFFFFFFF, flags, 0, 0))
        # Fails harmlessly while Windows shows a lock or administrator prompt.
        return self.user32.SendInput(1, ctypes.byref(event), ctypes.sizeof(event)) == 1

    def move(self, dx, dy):
        self._send(self.MOVE, dx, dy)

    def scroll(self, hires, notches):
        self._send(self.WHEEL, data=hires)  # same 1/120 notch unit

    def button(self, button, down):
        self._send(self.BUTTONS[button][0 if down else 1])

    def close(self):
        pass


class CGPoint(ctypes.Structure):
    _fields_ = [("x", ctypes.c_double), ("y", ctypes.c_double)]


class CGRect(ctypes.Structure):
    _fields_ = [("x", ctypes.c_double), ("y", ctypes.c_double),
                ("w", ctypes.c_double), ("h", ctypes.c_double)]


class MacMouse:
    # Event types: (down, up, dragged) per button.
    BUTTONS = {LEFT: (1, 2, 6), RIGHT: (3, 4, 7), MIDDLE: (25, 26, 27)}
    MOVED = 5
    CLICK_STATE, DELTA_X, DELTA_Y = 1, 4, 5  # event fields
    PIXELS_PER_NOTCH = 40
    DOUBLE_CLICK_S = 0.5

    def __init__(self):
        cg = self.cg = ctypes.CDLL(
            "/System/Library/Frameworks/ApplicationServices.framework/ApplicationServices")
        cf = self.cf = ctypes.CDLL(
            "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")
        ptr, u32, i32 = ctypes.c_void_p, ctypes.c_uint32, ctypes.c_int32
        for lib, name, result, args in (
            (cg, "CGEventCreate", ptr, [ptr]),
            (cg, "CGEventGetLocation", CGPoint, [ptr]),
            (cg, "CGEventCreateMouseEvent", ptr, [ptr, u32, CGPoint, u32]),
            (cg, "CGEventCreateScrollWheelEvent2", ptr, [ptr, u32, u32, i32, i32, i32]),
            (cg, "CGEventSetIntegerValueField", None, [ptr, u32, ctypes.c_int64]),
            (cg, "CGEventPost", None, [u32, ptr]),
            (cg, "CGGetDisplaysWithPoint", i32, [CGPoint, u32, ctypes.POINTER(u32), ctypes.POINTER(u32)]),
            (cg, "CGMainDisplayID", u32, []),
            (cg, "CGDisplayBounds", CGRect, [u32]),
            (cg, "CGRequestPostEventAccess", ctypes.c_bool, []),
            (cf, "CFRelease", None, [ptr]),
        ):
            f = getattr(lib, name)
            f.restype, f.argtypes = result, args
        self.position, self.moved_at = self.location(), 0.0
        self.held = []
        self.click_at, self.click_position, self.click_count = 0.0, self.position, 0
        self.scroll_rest = 0
        if not cg.CGRequestPostEventAccess():  # also opens the system's own prompt
            raise MouseError(
                "macOS has not allowed this program to control the pointer. Turn it on in System "
                "Settings > Privacy & Security > Accessibility. The installed service then starts by itself "
                "within a few seconds.")

    def location(self):
        event = self.cg.CGEventCreate(None)
        try:
            return self.cg.CGEventGetLocation(event)
        finally:
            self.cf.CFRelease(event)

    def _display(self, point):
        ids, count = (ctypes.c_uint32 * 1)(), ctypes.c_uint32()
        self.cg.CGGetDisplaysWithPoint(point, 1, ids, ctypes.byref(count))
        return ids[0] if count.value else None

    def _current(self):
        # Events take a moment to land, so during a movement trust our own position.
        if time.monotonic() - self.moved_at > 0.1:
            self.position = self.location()
        return self.position

    def _post(self, event, **fields):
        for name, value in fields.items():
            self.cg.CGEventSetIntegerValueField(event, getattr(self, name), value)
        self.cg.CGEventPost(0, event)
        self.cf.CFRelease(event)

    def move(self, dx, dy):
        old = self._current()
        new = CGPoint(old.x + dx, old.y + dy)
        if self._display(new) is None:  # keep to the edge of the screen it was on
            r = self.cg.CGDisplayBounds(self._display(old) or self.cg.CGMainDisplayID())
            new = CGPoint(min(max(new.x, r.x), r.x + r.w - 1), min(max(new.y, r.y), r.y + r.h - 1))
        button = self.held[-1] if self.held else LEFT
        kind = self.BUTTONS[button][2] if self.held else self.MOVED
        self._post(self.cg.CGEventCreateMouseEvent(None, kind, new, button), DELTA_X=dx, DELTA_Y=dy)
        self.position, self.moved_at = new, time.monotonic()

    def button(self, button, down):
        at, now = self._current(), time.monotonic()
        if down:
            near = abs(at.x - self.click_position.x) < 5 and abs(at.y - self.click_position.y) < 5
            # macOS leaves it to the sender to say that a click is a double click.
            again = near and now - self.click_at < self.DOUBLE_CLICK_S and self.last_button == button
            self.click_count = self.click_count + 1 if again else 1
            self.click_at, self.click_position, self.last_button = now, at, button
            self.held.append(button)
        elif button in self.held:
            self.held.remove(button)
        kind = self.BUTTONS[button][0 if down else 1]
        self._post(self.cg.CGEventCreateMouseEvent(None, kind, at, button), CLICK_STATE=self.click_count)

    last_button = None

    def scroll(self, hires, notches):
        self.scroll_rest += hires * self.PIXELS_PER_NOTCH
        pixels = int(self.scroll_rest / 120)
        self.scroll_rest -= pixels * 120
        if pixels:
            self._post(self.cg.CGEventCreateScrollWheelEvent2(None, 0, 1, pixels, 0, 0))

    def close(self):
        pass


def open_mouse():
    if sys.platform == "win32":
        return WindowsMouse()
    if sys.platform == "darwin":
        return MacMouse()
    return UinputMouse()
