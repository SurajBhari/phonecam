"""LAN discovery and the TCP link to the PhoneCam Android app.

Wire format, both directions: [1 byte type][4 byte big-endian length][payload]
  b'J' JSON  - phone -> PC: full state; PC -> phone: {"cmd": "select"|"power"|"hello", ...}
  b'F' frame - phone -> PC: [2 byte rotation degrees clockwise][JPEG]
"""
import json
import socket
import struct
import threading
import time

TCP_PORT = 5757
UDP_PORT = 5758     # phone answers probes here
BEACON_PORT = 5759  # phone announces itself here every 2 s
PROBE = b"PHONECAM?"
MAX_MESSAGE = 8 << 20  # a 1080p JPEG is well under this; anything bigger is corrupt or hostile


def local_ipv4s():
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    try:  # the address of the default route, in case the hostname lookup misses it
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            ips.add(s.getsockname()[0])
    except OSError:
        pass
    return {ip for ip in ips if not ip.startswith(("127.", "169.254."))}


def _parse(data):
    try:
        msg = json.loads(data.decode("utf-8"))
    except ValueError:
        return None
    return msg if isinstance(msg, dict) and msg.get("phonecam") else None


def discover(timeout: float = 1.0, sweep: bool = False) -> list:
    """Probe for phones and return [{"ip", "name", "port"}].
    Broadcast by default; with sweep=True also sends a unicast probe to every address in each
    local /24, which still works on routers that drop broadcast traffic."""
    found = {}
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        sock.bind(("", 0))
        targets = {"255.255.255.255"}
        for ip in local_ipv4s():
            prefix = ip.rsplit(".", 1)[0]
            targets.add(prefix + ".255")
            if sweep:
                targets.update(f"{prefix}.{i}" for i in range(1, 255) if f"{prefix}.{i}" != ip)
        for t in targets:
            try:
                sock.sendto(PROBE, (t, UDP_PORT))
            except OSError:
                pass
        end = time.monotonic() + timeout
        while (left := end - time.monotonic()) > 0:
            sock.settimeout(left)
            try:
                data, (ip, _) = sock.recvfrom(1024)
            except ConnectionResetError:
                continue  # Windows reports ICMP "port unreachable" from swept hosts this way
            except OSError:
                break
            msg = _parse(data)
            if msg:
                found[ip] = {"ip": ip, "name": msg.get("name", ip), "port": int(msg.get("port", TCP_PORT))}
    finally:
        sock.close()
    return list(found.values())


class BeaconListener:
    """Collects the phones' periodic announcements. `recent()` lists phones heard in the last 6 s."""

    def __init__(self):
        self._seen = {}
        self._lock = threading.Lock()
        threading.Thread(target=self._run, daemon=True).start()

    def _run(self):
        while True:
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                sock.bind(("", BEACON_PORT))
                while True:
                    data, (ip, _) = sock.recvfrom(1024)
                    msg = _parse(data)
                    if msg:
                        with self._lock:
                            self._seen[ip] = (time.monotonic(), {"ip": ip, "name": msg.get("name", ip),
                                                                 "port": int(msg.get("port", TCP_PORT))})
            except OSError:
                time.sleep(2)  # port busy or network change: try again

    def recent(self):
        now = time.monotonic()
        with self._lock:
            return [p for t, p in self._seen.values() if now - t < 6]


class PhoneConnection:
    """One TCP connection. Callbacks run on the reader thread."""

    def __init__(self, ip, port, on_state, on_frame, on_closed):
        self.ip, self.port = ip, port
        self._on_state, self._on_frame, self._on_closed = on_state, on_frame, on_closed
        self._sock = None
        self._send_lock = threading.Lock()
        self._closed = False

    def start(self):
        threading.Thread(target=self._run, daemon=True).start()

    def _run(self):
        reason = "Disconnected"
        try:
            self._sock = socket.create_connection((self.ip, self.port), timeout=4)
            self._sock.settimeout(6)  # phone sends at least a keep-alive every second
            self._sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            self._sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.send({"cmd": "hello"})
            f = self._sock.makefile("rb", buffering=1 << 16)
            while not self._closed:
                head = f.read(5)
                if len(head) < 5:
                    break
                kind, length = head[:1], struct.unpack(">I", head[1:])[0]
                if length > MAX_MESSAGE:
                    reason = "Phone sent an invalid message"
                    break
                payload = f.read(length)
                if len(payload) < length:
                    break
                if kind == b"J":
                    self._on_state(json.loads(payload.decode("utf-8")))
                elif kind == b"F" and length > 2:
                    rotation = struct.unpack(">H", payload[:2])[0]
                    self._on_frame(payload[2:], rotation)
        except socket.timeout:
            reason = "Phone stopped responding"
        except OSError as e:
            reason = f"Connection failed: {e.strerror or e}"
        finally:
            self.close()
            self._on_closed(reason)

    def send(self, obj: dict):
        data = json.dumps(obj).encode("utf-8")
        with self._send_lock:
            if self._sock is None:
                return
            try:
                self._sock.sendall(b"J" + struct.pack(">I", len(data)) + data)
            except OSError:
                pass

    def close(self):
        self._closed = True
        s = self._sock
        if s is not None:
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            s.close()
