import asyncio, struct, tempfile, unittest
import wrist_trackpad as w

DEV, KEY, NC = b"\x01" * 8, b"k" * 32, b"n" * 16


class Rec:
    def __init__(self): self.ev = []
    def move(self, *a): self.ev.append(("move", *a))
    def scroll(self, *a): self.ev.append(("scroll", *a))
    def button(self, c, d): self.ev.append(("button", c, d))


class DaemonTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dev = w.Devices(self.tmp.name)
        self.dev.save({DEV.hex(): {"name": "t", "key": KEY.hex()}})
        self.m = Rec()
        self.s = w.Server(self.m, self.dev, lambda m: None)

    def hello(self):
        r = self.s.handle(w.seal(w.T_HELLO, DEV, NC, KEY))
        ns = r[w.HEADER.size + 16:-w.TAG]
        return w.session_key(KEY, NC, ns), ns[:4]

    def inp(self, sess, seq, x=0, y=0, wh=0, l=0, r=0, held=0):
        k, sid = sess
        return w.seal(w.T_INPUT, DEV, w.INPUT.pack(sid, seq, 7, x, y, wh, l, r, held), k)

    async def test_loss_reorder_replay(self):
        s = self.hello()
        self.s.handle(self.inp(s, 1, x=256))
        late = self.inp(s, 2, x=512)
        p3 = self.inp(s, 3, x=1024, y=-256)
        self.assertIsNotNone(self.s.handle(p3))
        self.s.handle(late); self.s.handle(p3)
        self.assertEqual(self.m.ev, [("move", 1, 0), ("move", 3, -1)])

    async def test_subpixel_and_wrap(self):
        s = self.hello()
        for i in range(1, 9): self.s.handle(self.inp(s, i, x=-64 * i))
        self.assertEqual(sum(e[1] for e in self.m.ev), -2)
        sess = self.s.active[DEV]
        sess.totals = (2**31 - 256, 0, 0, 0, 0); self.m.ev.clear()
        self.s.handle(self.inp(s, 20, x=-2**31))
        self.assertEqual(self.m.ev, [("move", 1, 0)])

    async def test_scroll_notches(self):
        s = self.hello()
        for i, t in enumerate((60, 120, 0, -120), 1): self.s.handle(self.inp(s, i, wh=t))
        self.assertEqual(self.m.ev, [("scroll", 60, 0), ("scroll", 60, 1), ("scroll", -120, -1), ("scroll", -120, -1)])

    async def test_rejects_bad(self):
        s = self.hello()
        good = self.inp(s, 1, x=2560)
        for i in range(len(good)):
            bad = bytearray(good); bad[i] ^= 1
            self.assertIsNone(self.s.handle(bytes(bad)))
        self.assertIsNone(self.s.handle(w.seal(w.T_HELLO, DEV, NC, b"x" * 32)))
        self.assertIsNone(self.s.handle(w.seal(w.T_HELLO, b"\x02" * 8, NC, KEY)))
        self.assertIsNone(self.s.handle(b""))
        self.assertEqual(self.m.ev, [])

    async def test_replayed_hello_keeps_session(self):
        s = self.hello()
        self.s.handle(self.inp(s, 1))
        self.hello()
        self.assertIsNotNone(self.s.handle(self.inp(s, 2, x=256)))
        self.assertEqual(self.m.ev, [("move", 1, 0)])

    async def test_old_session_cannot_be_replayed(self):
        a = self.hello(); self.s.handle(self.inp(a, 1, x=256))
        b = self.hello(); self.s.handle(self.inp(b, 1))
        self.assertIsNone(self.s.handle(self.inp(a, 2, x=9999)))

    async def test_forget_takes_effect_and_releases(self):
        s = self.hello(); self.s.handle(self.inp(s, 1, held=1))
        self.dev.save({})
        self.assertIsNone(self.s.handle(self.inp(s, 2, held=1)))
        self.assertEqual(self.m.ev[-1], ("button", w.BTN_LEFT, False))

    async def test_click_and_hold_watchdog(self):
        self.s.HOLD_TIMEOUT = 0.1
        tasks = [asyncio.create_task(self.s.click_worker()), asyncio.create_task(self.s.watchdog())]
        s = self.hello(); self.s.handle(self.inp(s, 1, l=2))
        await asyncio.sleep(0.15)
        self.assertEqual([e[2] for e in self.m.ev], [True, False, True, False])
        self.m.ev.clear()
        self.s.handle(self.inp(s, 2, l=2, held=1))
        await asyncio.sleep(0.6)
        self.assertEqual([e[2] for e in self.m.ev], [True, False])
        for t in tasks: t.cancel()


if __name__ == "__main__":
    unittest.main()
