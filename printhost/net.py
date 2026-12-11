"""HTTP print endpoint (TCP) and UDP discovery."""
import hmac
import io
import ipaddress
import json
import os
import socket
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from PIL import Image

from .config import log
from .store import Reject

MAX_BODY = 50 * 1024 * 1024
MAX_COPIES = 50
READ_TIMEOUT = 20            # seconds without data
BODY_DEADLINE = 180          # seconds for the whole upload
DISCOVERY_PORT = int(os.environ.get("PHOTOBOOTH_DISCOVERY_PORT", "5081"))
DISCOVER_MAGIC = b"PHOTOBOOTH_DISCOVER"

Image.MAX_IMAGE_PIXELS = 120_000_000

_PRIVATE = [ipaddress.ip_network(n) for n in (
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "127.0.0.0/8",
    "::1/128", "fe80::/10", "fc00::/7")]


def is_private(addr: str) -> bool:
    try:
        ip = ipaddress.ip_address(addr.split("%")[0])
    except ValueError:
        return False
    if ip.version == 6 and ip.ipv4_mapped:
        ip = ip.ipv4_mapped
    return any(ip.version == n.version and ip in n for n in _PRIVATE)


class _Server(ThreadingHTTPServer):
    daemon_threads = True
    # On Windows SO_REUSEADDR would let a second program share the port silently.
    allow_reuse_address = os.name != "nt"
    request_queue_size = 32

    def __init__(self, addr, handler, core):
        self.core = core
        super().__init__(addr, handler)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "PhotoboothPrintHost"
    timeout = READ_TIMEOUT

    def log_message(self, fmt, *args):
        pass

    # ---- helpers ------------------------------------------------------
    def _send(self, code, obj=None):
        body = json.dumps(obj if obj is not None else {"ok": code < 300},
                          separators=(",", ":")).encode()
        try:
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(body)
        except (OSError, ValueError):
            pass
        self.close_connection = True

    def _reject(self, code, why, drain=None):
        log.warning("Rejected %s from %s: %s", code, self.client_address[0], why)
        if drain:
            self._drain(drain)
        self._send(code, {"ok": False, "error": why})

    def _read_exact(self, n, deadline):
        buf = bytearray()
        while len(buf) < n:
            if time.monotonic() > deadline:
                raise TimeoutError("upload too slow")
            chunk = self.rfile.read(min(262144, n - len(buf)))
            if not chunk:
                raise ConnectionError("client closed early")
            buf += chunk
        return bytes(buf)

    def _drain(self, n):
        """Swallow an unread body so the client sees our status instead of a reset."""
        try:
            self._read_exact(n, time.monotonic() + 30)
        except Exception:
            pass

    def _read_chunked(self, deadline):
        out = bytearray()
        while True:
            line = self.rfile.readline(64).strip().split(b";")[0]
            size = int(line, 16)
            if size == 0:
                while self.rfile.readline(1024).strip():      # trailers
                    pass
                return bytes(out)
            if len(out) + size > MAX_BODY:                    # limit enforced while reading
                raise OverflowError
            out += self._read_exact(size, deadline)
            self.rfile.readline(8)

    # ---- routes ---------------------------------------------------------
    def do_GET(self):
        if not is_private(self.client_address[0]):
            return self._reject(403, "non-private address")
        if self.path.split("?")[0] == "/api/v1/health":
            return self._send(200, {"app": "photobooth-print", "ok": True})
        self._send(404, {"ok": False})

    def do_POST(self):
        core = self.server.core
        ip = self.client_address[0]
        if not is_private(ip):
            return self._reject(403, "non-private address")
        if self.path.split("?")[0] != "/api/v1/print":
            return self._send(404, {"ok": False})

        chunked = "chunked" in self.headers.get("Transfer-Encoding", "").lower()
        try:
            cl = int(self.headers.get("Content-Length", ""))
            if cl < 0:
                raise ValueError
        except ValueError:
            cl = None
        drain = cl if (cl and cl <= MAX_BODY and not chunked) else None

        # 1. authentication
        cfg = core.cfg
        if cfg.get("key_required") and cfg.get("key"):
            auth = self.headers.get("Authorization", "")
            given = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
            if not hmac.compare_digest(given.encode(), cfg.get("key").encode()):
                return self._reject(401, "bad or missing key", drain)

        # 2. paused / copies / size
        if core.paused:
            return self._reject(503, "print host is paused", drain)
        try:
            copies = int(self.headers.get("X-Copies", ""))
        except ValueError:
            copies = 0
        if not 1 <= copies <= MAX_COPIES:
            return self._reject(400, "X-Copies must be 1-50", drain)
        if not chunked:
            if cl is None or cl == 0:
                return self._reject(400, "empty body")
            if cl > MAX_BODY:
                return self._reject(413, "body too large")
        session = self.headers.get("X-Session", "")
        if not (0 < len(session) <= 64 and session.replace("-", "").isalnum()):
            session = "unknown"

        # 3. read the body (limit enforced while reading)
        deadline = time.monotonic() + BODY_DEADLINE
        try:
            data = self._read_chunked(deadline) if chunked else self._read_exact(cl, deadline)
        except OverflowError:
            return self._reject(413, "body too large")
        except (TimeoutError, ConnectionError, OSError, ValueError) as e:
            log.warning("Upload from %s failed: %s", ip, e)
            self.close_connection = True
            return
        if not data:
            return self._reject(400, "empty body")

        # 4. validate: magic bytes + real decode
        if data[:3] != b"\xff\xd8\xff":
            return self._reject(415, "not a JPEG")
        try:
            with Image.open(io.BytesIO(data)) as im:
                if im.format != "JPEG":
                    raise ValueError("not JPEG")
                im.load()
        except Exception as e:
            return self._reject(415, f"JPEG does not decode ({e.__class__.__name__})")

        # 5. store durably, then answer 200 (printing happens in the background)
        status = "pending" if cfg.get("require_approval") else "queued"
        try:
            job = core.store.add(session, copies, data, status=status)
        except Reject as r:
            return self._reject(r.code, str(r))
        log.info("Accepted job %s from %s: %d copies, %d bytes, session %s",
                 job["id"], ip, copies, len(data), session)
        self._send(200, {"ok": True, "jobId": job["id"]})


class Discovery(threading.Thread):
    def __init__(self, core):
        super().__init__(name="discovery", daemon=True)
        self.core = core
        self.stop_event = threading.Event()
        self.error = ""
        self.sock = None

    def bind(self):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if hasattr(socket, "SO_REUSEPORT"):
            try:
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
            except OSError:
                pass
        s.bind(("0.0.0.0", DISCOVERY_PORT))
        s.settimeout(0.5)
        self.sock = s

    def run(self):
        while not self.stop_event.is_set():
            try:
                data, addr = self.sock.recvfrom(512)
            except socket.timeout:
                continue
            except OSError:
                return
            if data.strip() != DISCOVER_MAGIC or not is_private(addr[0]):
                continue
            reply = json.dumps({"app": "photobooth", "port": self.core.cfg.get("port")},
                               separators=(",", ":")).encode()
            try:
                self.sock.sendto(reply, addr)          # unicast to the sender
                log.info("Answered discovery from %s", addr[0])
            except OSError:
                pass

    def stop(self):
        self.stop_event.set()
        if self.sock:
            self.sock.close()


class NetService:
    def __init__(self, core):
        self.core = core
        self.httpd = None
        self.thread = None
        self.disc = None
        self.error = ""              # HTTP problem (e.g. port in use)
        self.disc_error = ""

    @property
    def running(self):
        return self.httpd is not None

    def start(self):
        self.stop()
        port = int(self.core.cfg.get("port"))
        try:
            self.httpd = _Server(("0.0.0.0", port), Handler, self.core)
            self.thread = threading.Thread(target=self.httpd.serve_forever, name="http", daemon=True)
            self.thread.start()
            self.error = ""
            log.info("Listening on 0.0.0.0:%d", port)
        except OSError as e:
            self.httpd = None
            self.error = f"Cannot listen on port {port}: {e.strerror or e}. Is another program (or a second copy) using it?"
            log.error(self.error)
        try:
            self.disc = Discovery(self.core)
            self.disc.bind()
            self.disc.start()
            self.disc_error = ""
        except OSError as e:
            self.disc = None
            self.disc_error = f"Discovery unavailable (UDP {DISCOVERY_PORT}): {e.strerror or e}"
            log.error(self.disc_error)
        return not self.error

    def stop(self):
        if self.httpd:
            self.httpd.shutdown()
            self.httpd.server_close()
            self.httpd = None
        if self.disc:
            self.disc.stop()
            self.disc = None

    restart = start
