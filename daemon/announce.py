"""Announces the daemon over mDNS with whatever the operating system already provides."""
import ctypes
import shutil
import subprocess
import sys

SERVICE = "_wristtrackpad._udp"


class CommandAnnouncer:
    def __init__(self, *command):
        self.process = subprocess.Popen(
            command, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def close(self):
        self.process.terminate()
        self.process.wait()


class WindowsAnnouncer:
    """DnsServiceRegister, in Windows 10 and later. Withdrawn when the process ends."""

    PENDING = 9506

    def __init__(self, name, port, log):
        ptr, u32, u16, wstr = ctypes.c_void_p, ctypes.c_uint32, ctypes.c_uint16, ctypes.c_wchar_p
        callback_type = ctypes.WINFUNCTYPE(None, u32, ptr, ptr)

        class Request(ctypes.Structure):
            _fields_ = [("version", u32), ("interface", u32), ("instance", ptr),
                        ("callback", callback_type), ("context", ptr), ("credentials", ptr),
                        ("unicast", ctypes.c_int)]

        self.dns = ctypes.WinDLL("dnsapi")
        construct = self.dns.DnsServiceConstructInstance
        construct.restype = ptr
        construct.argtypes = [wstr, wstr, ptr, ptr, u16, u16, u16, u32, ptr, ptr]
        for f in (self.dns.DnsServiceRegister, self.dns.DnsServiceDeRegister):
            f.restype, f.argtypes = u32, [ctypes.POINTER(Request), ptr]

        def done(status, context, instance):
            if status:
                log(f"could not announce this computer (error {status}): the watch will need the IP address")

        instance = construct(f"{name}.{SERVICE}.local", f"{name}.local", None, None, port, 0, 0, 0, None, None)
        if not instance:
            raise OSError("DnsServiceConstructInstance failed")
        self.callback = callback_type(done)  # keep these alive while Windows uses them
        self.request = Request(1, 0, instance, self.callback, None, None, 0)
        status = self.dns.DnsServiceRegister(ctypes.byref(self.request), None)
        if status != self.PENDING:
            raise OSError(f"DnsServiceRegister failed ({status})")

    def close(self):
        self.dns.DnsServiceDeRegister(ctypes.byref(self.request), None)


def announce(name, port, log):
    """Returns something with close(), or None if this computer cannot be announced."""
    try:
        if sys.platform == "win32":
            return WindowsAnnouncer(name, port, log)
        if sys.platform == "darwin":
            return CommandAnnouncer("dns-sd", "-R", name, SERVICE, "local", str(port))
        if shutil.which("avahi-publish"):
            return CommandAnnouncer("avahi-publish", "-s", name, SERVICE, str(port))
        log("avahi-publish not found (package avahi-utils): the watch will need the IP address")
    except (OSError, AttributeError) as e:
        log(f"could not announce this computer ({e}): the watch will need the IP address")
    return None
