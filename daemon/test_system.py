"""Runs the real daemon process, and with WT_REAL_MOUSE=1 the real pointer (it will move)."""
import json, os, socket, struct, subprocess, sys, tempfile, threading, time, unittest
from pathlib import Path

import mouse
import wrist_trackpad as w

HERE = Path(__file__).parent
REAL = os.environ.get("WT_REAL_MOUSE") == "1"
DEV, KEY, NC = b"\x01" * 8, b"k" * 32, b"n" * 16


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Daemon:
    def __init__(self, test, *flags):
        tmp = tempfile.TemporaryDirectory()
        w.Devices(tmp.name).save({DEV.hex(): {"name": "t", "key": KEY.hex()}})
        self.port, self.lines = free_port(), []
        self.p = subprocess.Popen(
            [sys.executable, "-u", str(HERE / "wrist_trackpad.py"), "--config", tmp.name,
             "serve", "--port", str(self.port), *flags],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        threading.Thread(target=lambda: [self.lines.append(l.strip()) for l in self.p.stdout], daemon=True).start()
        def stop():
            self.p.kill(); self.p.wait(); self.p.stdout.close(); tmp.cleanup()
        test.addCleanup(stop)
        self.wait(lambda: any("listening" in l for l in self.lines))

    def wait(self, check, seconds=15):
        end = time.time() + seconds
        while not check():
            if time.time() > end or self.p.poll() is not None and not check():
                raise AssertionError(f"timed out; daemon said {self.lines}")
            time.sleep(0.02)

    def events(self):
        return [json.loads(l) for l in list(self.lines) if l.startswith("[")]


class Client:
    def __init__(self, exchange):
        self.exchange, self.seq = exchange, 0
        reply = exchange(w.seal(w.T_HELLO, DEV, NC, KEY))
        ns = reply[w.HEADER.size + 16:-w.TAG]
        self.key, self.sid = w.session_key(KEY, NC, ns), ns[:4]

    def send(self, x=0, y=0, wheel=0, left=0, right=0, held=0):
        self.seq += 1
        body = w.INPUT.pack(self.sid, self.seq, 5, x * 256, y * 256, wheel, left, right, held)
        assert w.tag_ok(self.exchange(w.seal(w.T_INPUT, DEV, body, self.key)), self.key)


def udp(test, port):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.settimeout(5); s.connect(("127.0.0.1", port)); test.addCleanup(s.close)
    def exchange(p):
        s.send(p); return s.recv(256)
    return exchange


def tcp(test, port):
    s = socket.create_connection(("127.0.0.1", port), 5); test.addCleanup(s.close)
    f = s.makefile("rb"); test.addCleanup(f.close)
    def exchange(p):
        s.sendall(struct.pack(">H", len(p)) + p)
        return f.read(struct.unpack(">H", f.read(2))[0])
    return exchange


class ProcessTest(unittest.TestCase):
    def check(self, transport):
        d = Daemon(self, "--dry-run", "--no-mdns")
        c = Client(transport(self, d.port))
        c.send(x=5, y=-3); c.send(x=5, y=-3, wheel=120); c.send(x=5, y=-3, wheel=120, right=1)
        d.wait(lambda: len(d.events()) == 4)
        self.assertEqual(d.events(), [["move", 5, -3], ["scroll", 120, 1], ["button", 1, 1], ["button", 1, 0]])

    def test_udp(self): self.check(udp)
    def test_tcp(self): self.check(tcp)

    def test_survives_a_watch_that_vanishes(self):
        d = Daemon(self, "--dry-run", "--no-mdns")
        for _ in range(5):  # replies go to a closed port
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.sendto(w.seal(w.T_HELLO, DEV, NC, KEY), ("127.0.0.1", d.port))
        time.sleep(0.3)
        Client(udp(self, d.port)).send(x=1)
        d.wait(lambda: d.events() == [["move", 1, 0]])

    @unittest.skipUnless(os.environ.get("WT_MDNS") == "1", "set WT_MDNS=1")
    def test_announcement_is_visible(self):
        if sys.platform == "darwin":  # ask the system's own mDNS service
            d = Daemon(self, "--dry-run")
            p = subprocess.Popen(["dns-sd", "-L", w.computer_name(), "_wristtrackpad._udp", "local"],
                                 stdout=subprocess.PIPE, text=True)
            self.addCleanup(p.stdout.close); self.addCleanup(p.wait); self.addCleanup(p.kill)
            seen = []
            threading.Thread(target=lambda: seen.extend(iter(p.stdout.readline, "")), daemon=True).start()
            d.wait(lambda: any(f":{d.port} " in l for l in seen), 20)
            print("announced:", seen[-1].strip())
            return
        from zeroconf import ServiceBrowser, Zeroconf
        d = Daemon(self, "--dry-run")
        seen = {}
        class Listener:
            def add_service(self, z, kind, name):
                info = z.get_service_info(kind, name, 3000)
                if info: seen[name] = (info.port, info.parsed_addresses())
            update_service = add_service
            def remove_service(self, *a): pass
        z = Zeroconf(); self.addCleanup(z.close)
        ServiceBrowser(z, "_wristtrackpad._udp.local.", Listener())
        d.wait(lambda: any(port == d.port for port, _ in seen.values()), 25)
        print("announced:", seen, d.lines)


@unittest.skipUnless(REAL, "set WT_REAL_MOUSE=1 to move the real pointer")
class RealMouseTest(unittest.TestCase):
    def setUp(self):
        if sys.platform == "win32":
            import ctypes
            from ctypes import wintypes
            user32 = ctypes.WinDLL("user32")
            def where():
                p = wintypes.POINT(); assert user32.GetCursorPos(ctypes.byref(p)); return p.x, p.y
            self.where = where
            self.pressed = lambda b: bool(user32.GetAsyncKeyState((1, 2, 4)[b]) & 0x8000)
        elif sys.platform == "darwin":
            m = mouse.MacMouse()
            state = m.cg.CGEventSourceButtonState
            state.restype, state.argtypes = mouse.ctypes.c_bool, [mouse.ctypes.c_int32, mouse.ctypes.c_uint32]
            self.where = lambda: (lambda p: (p.x, p.y))(m.location())
            self.pressed = lambda b: state(0, b)
        else:
            self.skipTest("no readback here")

    def test_pointer_and_buttons(self):
        d = Daemon(self, "--no-mdns")
        c = Client(udp(self, d.port))
        c.send(x=-3000, y=-3000); time.sleep(0.3)
        corner = self.where()
        c.send(x=-2800, y=-2900); time.sleep(0.3)
        a = self.where()
        print("corner", corner, "then", a)
        self.assertGreater(a[0], corner[0] + 40); self.assertGreater(a[1], corner[1] + 20)
        for i in range(1, 51): c.send(x=-2800 + i, y=-2900)  # quick small steps add up
        time.sleep(0.3)
        b = self.where()
        print("after 50 steps", b)
        self.assertGreater(b[0], a[0] + 20); self.assertEqual(b[1], a[1])
        for bit, button in ((4, mouse.MIDDLE), (1, mouse.LEFT)):
            c.send(x=-2750, y=-2900, held=bit); time.sleep(0.15)
            self.assertTrue(self.pressed(button), button)
            c.send(x=-2750, y=-2900); time.sleep(0.15)
            self.assertFalse(self.pressed(button), button)
        c.send(x=-2750, y=-2900, wheel=-60); c.send(x=-2750, y=-2900, wheel=60, left=2)
        time.sleep(0.3)
        self.assertIsNone(d.p.poll(), d.lines)
        self.assertEqual([l for l in d.lines if "Traceback" in l], [])


if __name__ == "__main__":
    unittest.main()
