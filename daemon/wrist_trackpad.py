#!/usr/bin/env python3
"""wrist-trackpad daemon: turns authenticated packets from a watch into mouse events.

  wrist_trackpad.py serve     run the daemon (UDP for Wi-Fi, TCP for the via-phone route)
  wrist_trackpad.py pair      pair a new watch
  wrist_trackpad.py devices   list paired watches
  wrist_trackpad.py forget ID remove one

The wire format is described in ../PROTOCOL.md.
"""
import argparse
import asyncio
import hashlib
import hmac
import json
import os
import secrets
import signal
import socket
import struct
import sys
import time
from pathlib import Path

from announce import announce
from mouse import LEFT, MIDDLE, RIGHT, MouseError, PrintMouse, open_mouse

PORT = 47800
PAIR_PORT = 47801

# ---------------------------------------------------------------- wire format

HEADER = struct.Struct(">2sBB8s")
INPUT = struct.Struct(">4sIIiiiHHB")
MAGIC, VERSION = b"WT", 1
T_HELLO, T_WELCOME, T_INPUT, T_ACK = 1, 2, 3, 4
TAG = 16
MAX_PACKET = 128


def seal(ptype, dev, body, key):
    msg = HEADER.pack(MAGIC, VERSION, ptype, dev) + body
    return msg + hmac.new(key, msg, hashlib.sha256).digest()[:TAG]


def tag_ok(packet, key):
    want = hmac.new(key, packet[:-TAG], hashlib.sha256).digest()[:TAG]
    return hmac.compare_digest(want, packet[-TAG:])


def session_key(key, nc, ns):
    return hmac.new(key, b"session" + nc + ns, hashlib.sha256).digest()


def signed(value, bits):
    value &= (1 << bits) - 1
    return value - (1 << bits) if value >> (bits - 1) else value


# ---------------------------------------------------------------- paired devices


def default_config():
    if sys.platform == "win32":
        base = os.environ["APPDATA"]
    else:
        base = os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config"
    return Path(base) / "wrist-trackpad"


def computer_name():
    name = socket.gethostname()
    return name[:-6] if name.endswith(".local") else name  # macOS adds it


class Devices:
    def __init__(self, config_dir):
        self.path = Path(config_dir) / "devices.json"
        self.stamp = None
        self.data = {}

    def load(self):
        try:
            st = self.path.stat()
        except FileNotFoundError:
            self.stamp, self.data = None, {}
            return self.data
        stamp = (st.st_mtime_ns, st.st_ino)
        if stamp != self.stamp:
            self.data = json.loads(self.path.read_text())
            self.stamp = stamp
        return self.data

    def key(self, dev):
        entry = self.load().get(dev.hex())
        return bytes.fromhex(entry["key"]) if entry else None

    def save(self, data):
        self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        tmp = self.path.with_suffix(".tmp")
        tmp.unlink(missing_ok=True)
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(data, f, indent=2)
        tmp.replace(self.path)


# ---------------------------------------------------------------- sessions


class Session:
    """Input fields are running totals, so a lost packet is healed by the next one."""

    def __init__(self, base_key, key, sid):
        self.base_key, self.key, self.sid = base_key, key, sid
        self.seq = 0
        self.totals = (0, 0, 0, 0, 0)
        self.frac_x = self.frac_y = self.wheel = 0
        self.held = 0
        self.last_seen = time.monotonic()


class Server:
    HOLD_TIMEOUT = 1.0

    def __init__(self, mouse, devices, log):
        self.mouse, self.devices, self.log = mouse, devices, log
        self.active, self.pending = {}, {}
        self.clicks = asyncio.Queue(maxsize=32)

    def handle(self, packet):
        """Process one packet and return the reply, or None. Bad packets are ignored."""
        if not HEADER.size + TAG <= len(packet) <= MAX_PACKET:
            return None
        magic, version, ptype, dev = HEADER.unpack_from(packet)
        if magic != MAGIC or version != VERSION:
            return None
        body = packet[HEADER.size:-TAG]
        if ptype == T_HELLO and len(body) == 16:
            return self._hello(packet, dev, body)
        if ptype == T_INPUT and len(body) == INPUT.size:
            return self._input(packet, dev, body)
        return None

    def _hello(self, packet, dev, nc):
        key = self.devices.key(dev)
        if key is None or not tag_ok(packet, key):
            return None
        ns = secrets.token_bytes(16)
        # Only becomes active once the watch proves it knows the new session key,
        # so a replayed HELLO cannot knock out a live session.
        self.pending[dev] = Session(key, session_key(key, nc, ns), ns[:4])
        return seal(T_WELCOME, dev, nc + ns, key)

    def _find(self, packet, dev, sid):
        for table in (self.active, self.pending):
            s = table.get(dev)
            if s and hmac.compare_digest(s.sid, sid) and tag_ok(packet, s.key):
                return s
        return None

    def _input(self, packet, dev, body):
        sid, seq, ts, x, y, wheel, left, right, held = INPUT.unpack(body)
        s = self._find(packet, dev, sid)
        if s is None:
            return None
        if self.devices.key(dev) != s.base_key:  # forgotten or re-paired since
            self._drop(dev)
            return None
        if s is self.pending.get(dev):
            old = self.active.get(dev)
            if old:
                self._hold(old, 0)
            self.active[dev] = self.pending.pop(dev)
            self.log(f"watch {dev.hex()} connected")
        if seq > s.seq:
            s.seq = seq
            s.last_seen = time.monotonic()
            self._apply(s, x, y, wheel, left, right, held)
        return seal(T_ACK, dev, sid + struct.pack(">I", ts), s.key)

    def _apply(self, s, x, y, wheel, left, right, held):
        ox, oy, ow, ol, orr = s.totals
        s.totals = (x, y, wheel, left, right)
        s.frac_x += signed(x - ox, 32)
        s.frac_y += signed(y - oy, 32)
        dx, dy = s.frac_x >> 8, s.frac_y >> 8
        s.frac_x -= dx << 8
        s.frac_y -= dy << 8
        if dx or dy:
            self.mouse.move(dx, dy)
        dw = signed(wheel - ow, 32)
        if dw:
            s.wheel += dw
            notches = int(s.wheel / 120)
            s.wheel -= notches * 120
            self.mouse.scroll(dw, notches)
        for code, count in ((LEFT, left - ol), (RIGHT, right - orr)):
            for _ in range(min(count & 0xFFFF, 4)):
                if not self.clicks.full():
                    self.clicks.put_nowait(code)
        self._hold(s, held)

    def _hold(self, s, held):
        for bit, code in ((1, LEFT), (2, RIGHT), (4, MIDDLE)):
            if (held ^ s.held) & bit:
                self.mouse.button(code, bool(held & bit))
        s.held = held

    def _drop(self, dev):
        s = self.active.pop(dev, None)
        if s:
            self._hold(s, 0)
        self.pending.pop(dev, None)

    async def click_worker(self):
        # A zero-length click can be swallowed as switch bounce, so give it some width.
        while True:
            code = await self.clicks.get()
            self.mouse.button(code, True)
            try:
                await asyncio.sleep(0.02)
            finally:
                self.mouse.button(code, False)
            await asyncio.sleep(0.02)

    async def watchdog(self):
        """Never leave a button stuck down because the watch went away."""
        while True:
            await asyncio.sleep(0.25)
            now = time.monotonic()
            for s in self.active.values():
                if s.held and now - s.last_seen > self.HOLD_TIMEOUT:
                    self._hold(s, 0)


class Udp(asyncio.DatagramProtocol):
    def __init__(self, server):
        self.server = server

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data, addr):
        reply = self.server.handle(data)
        if reply:
            self.transport.sendto(reply, addr)


class Tcp:
    MAX_CONNECTIONS = 8

    def __init__(self, server):
        self.server, self.count = server, 0

    async def client(self, reader, writer):
        if self.count >= self.MAX_CONNECTIONS:
            writer.close()
            return
        self.count += 1
        try:
            writer.get_extra_info("socket").setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            while True:
                size = await asyncio.wait_for(reader.readexactly(2), 10)
                size = int.from_bytes(size, "big")
                if size > MAX_PACKET:
                    break
                reply = self.server.handle(await asyncio.wait_for(reader.readexactly(size), 10))
                if reply is None:
                    break
                writer.write(len(reply).to_bytes(2, "big") + reply)
                await writer.drain()
        except (asyncio.IncompleteReadError, asyncio.TimeoutError, OSError):
            pass
        finally:
            self.count -= 1
            writer.close()


async def serve(args):
    def log(msg):
        print(msg, file=sys.stderr, flush=True)

    try:
        mouse = PrintMouse() if args.dry_run else open_mouse()
    except MouseError as e:
        sys.exit(str(e))
    server = Server(mouse, Devices(args.config), log)
    loop = asyncio.get_running_loop()
    stop = asyncio.Event()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop.set)
        except NotImplementedError:  # Windows
            signal.signal(sig, lambda *_: loop.call_soon_threadsafe(stop.set))
    announcer = None
    tasks = []
    try:
        udp, _ = await loop.create_datagram_endpoint(
            lambda: Udp(server), local_addr=("0.0.0.0", args.port))
        tcp = await asyncio.start_server(Tcp(server).client, "0.0.0.0", args.port)
        tasks = [asyncio.create_task(server.click_worker()), asyncio.create_task(server.watchdog())]
        if not args.no_mdns:
            announcer = announce(computer_name(), args.port, log)
        log(f"listening on port {args.port}")
        await stop.wait()
        udp.close()
        tcp.close()
    finally:
        for t in tasks:
            t.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)
        for s in server.active.values():
            server._hold(s, 0)
        if announcer:
            announcer.close()
        mouse.close()


# ---------------------------------------------------------------- pairing


def lp(*parts):
    return b"".join(len(p).to_bytes(2, "big") + p for p in parts)


def derive(shared, pub_w, nonce_w, pub_d, nonce_d):
    transcript = hashlib.sha256(lp(pub_w, nonce_w, pub_d, nonce_d)).digest()
    prk = hmac.new(b"wrist-trackpad v1", shared, hashlib.sha256).digest()
    key = hmac.new(prk, transcript + b"\x01", hashlib.sha256).digest()
    sas = hashlib.sha256(b"sas" + transcript).digest()
    return key, f"{int.from_bytes(sas[:4], 'big') % 1_000_000:06d}"


def confirm_tag(key, who):
    return hmac.new(key, b"confirm " + who, hashlib.sha256).hexdigest()


def local_ip():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            s.connect(("192.0.2.1", 9))  # sends nothing, just picks a route
            return s.getsockname()[0]
        except OSError:
            return "unknown"


def pair(args):
    from cryptography.hazmat.primitives import serialization as ser
    from cryptography.hazmat.primitives.asymmetric import ec

    with socket.create_server(("0.0.0.0", args.pair_port)) as listener:
        listener.settimeout(180)
        print(f"Open Wrist Trackpad on the watch and choose this computer ({computer_name()}).")
        print(f"If it is not listed, enter this address on the watch: {local_ip()}", flush=True)
        try:
            conn, addr = listener.accept()
        except socket.timeout:
            sys.exit("No watch connected within three minutes.")
    with conn:
        conn.settimeout(120)
        f = conn.makefile("rwb")

        def recv():
            line = f.readline(2048)
            if not line.endswith(b"\n"):
                raise ValueError("connection closed")
            return json.loads(line)

        def send(**msg):
            f.write(json.dumps(msg).encode() + b"\n")
            f.flush()

        try:
            commit = bytes.fromhex(recv()["commit"])
            private = ec.generate_private_key(ec.SECP256R1())
            pub_d = private.public_key().public_bytes(
                ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)
            nonce_d = secrets.token_bytes(16)
            send(pub=pub_d.hex(), nonce=nonce_d.hex(), name=computer_name())
            msg = recv()
            pub_w, nonce_w = bytes.fromhex(msg["pub"]), bytes.fromhex(msg["nonce"])
            name = "".join(c for c in str(msg.get("name", "watch"))[:40] if c.isprintable())
            if not hmac.compare_digest(hashlib.sha256(lp(pub_w, nonce_w)).digest(), commit):
                raise ValueError("commitment mismatch")
            peer = ser.load_der_public_key(pub_w)
            if not isinstance(peer, ec.EllipticCurvePublicKey) or peer.curve.name != "secp256r1":
                raise ValueError("wrong key type")
            key, code = derive(private.exchange(ec.ECDH(), peer), pub_w, nonce_w, pub_d, nonce_d)

            print(f"\n  {name} at {addr[0]}\n  Code: {code[:3]} {code[3:]}\n")
            answer = input("Does the watch show the same code? [y/N] ")
            if answer.strip().lower() not in ("y", "yes"):
                sys.exit("Not paired.")
            send(confirm=confirm_tag(key, b"daemon"))
            print("Now confirm on the watch.", flush=True)
            if not hmac.compare_digest(str(recv()["confirm"]), confirm_tag(key, b"watch")):
                raise ValueError("confirmation mismatch")
        except (ValueError, KeyError, TypeError, OSError, EOFError) as e:
            sys.exit(f"Pairing failed: {e}")
    devices = Devices(args.config)
    data = dict(devices.load())
    data[hashlib.sha256(pub_w).digest()[:8].hex()] = {"name": name, "key": key.hex()}
    devices.save(data)
    print(f"Paired with {name}.")


def main():
    p = argparse.ArgumentParser(description="Use a Wear OS watch as a trackpad")
    p.add_argument("--config", type=Path, default=default_config())
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("serve", help="run the daemon")
    s.add_argument("--port", type=int, default=PORT)
    s.add_argument("--dry-run", action="store_true", help="print events, do not move the pointer")
    s.add_argument("--no-mdns", action="store_true")
    s = sub.add_parser("pair", help="pair a new watch")
    s.add_argument("--pair-port", type=int, default=PAIR_PORT)
    sub.add_parser("devices", help="list paired watches")
    s = sub.add_parser("forget", help="remove a paired watch")
    s.add_argument("id")
    args = p.parse_args()

    devices = Devices(args.config)
    if args.cmd == "serve":
        # Windows' default loop stops receiving UDP after one unreachable reply address.
        loop = asyncio.SelectorEventLoop()
        asyncio.set_event_loop(loop)
        try:
            loop.run_until_complete(serve(args))
        finally:
            loop.close()
    elif args.cmd == "pair":
        pair(args)
    elif args.cmd == "devices":
        for dev, entry in devices.load().items():
            print(dev, entry["name"])
    else:
        data = dict(devices.load())
        if data.pop(args.id, None) is None:
            sys.exit("No such device.")
        devices.save(data)


if __name__ == "__main__":
    main()
