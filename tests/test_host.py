"""End-to-end checks of the spec (section 9/10). Run: python -m unittest discover -s tests -v"""
import http.client
import io
import json
import os
import socket
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
TMP = tempfile.mkdtemp(prefix="pbtest-")
os.environ["PHOTOBOOTH_DATA"] = TMP
os.environ["PHOTOBOOTH_DISCOVERY_PORT"] = "15081"

from PIL import Image  # noqa: E402

from printhost.core import Core  # noqa: E402
from printhost.printing import compose  # noqa: E402

PORT = 15080


def jpeg(w=1920, h=1080, color=(200, 80, 40)):
    buf = io.BytesIO()
    Image.new("RGB", (w, h), color).save(buf, "JPEG", quality=95)
    return buf.getvalue()


def post(body, headers=None, path="/api/v1/print", chunked=False):
    c = http.client.HTTPConnection("127.0.0.1", PORT, timeout=10)
    h = {"Content-Type": "image/jpeg", "X-Copies": "2", "X-Session": "0123456789abcdef0123456789abcdef"}
    h.update(headers or {})
    h = {k: v for k, v in h.items() if v is not None}
    c.request("POST", path, body=body, headers=h, encode_chunked=chunked)
    r = c.getresponse()
    data = r.read()
    c.close()
    return r.status, data


def wait_for(pred, timeout=8):
    end = time.time() + timeout
    while time.time() < end:
        if pred():
            return True
        time.sleep(0.05)
    return False


class HostTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.core = Core(mock=True)
        cls.core.cfg.set(port=PORT, key_required=False)
        cls.core.start()
        assert not cls.core.net.error, cls.core.net.error

    @classmethod
    def tearDownClass(cls):
        cls.core.stop()

    def setUp(self):
        self.core.paused = False
        self.core.cfg.set(key_required=False, require_approval=False)
        self.core.backend.fail_with = None

    def test_health_no_key(self):
        self.core.cfg.set(key_required=True)
        c = http.client.HTTPConnection("127.0.0.1", PORT, timeout=3)
        c.request("GET", "/api/v1/health")
        r = c.getresponse()
        self.assertEqual(r.status, 200)
        self.assertTrue(json.loads(r.read())["ok"])

    def test_print_ok_and_copies(self):
        st, body = post(jpeg(), {"X-Copies": "3"})
        self.assertEqual(st, 200)
        jid = json.loads(body)["jobId"]
        self.assertTrue(wait_for(lambda: self.core.store.get(jid)["status"] == "done"))
        outs = list((Path(TMP) / "mock_prints").glob(f"{jid}_*"))
        self.assertEqual(len(outs), 3)

    def test_200_before_printing_finishes(self):
        self.core.backend.delay = 1.0
        try:
            t = time.time()
            st, body = post(jpeg())
            self.assertEqual(st, 200)
            self.assertLess(time.time() - t, 0.8)
            jid = json.loads(body)["jobId"]
            self.assertTrue(wait_for(lambda: self.core.store.get(jid)["status"] == "done"))
        finally:
            self.core.backend.delay = 0

    def test_key(self):
        self.core.cfg.set(key_required=True, key="secret123")
        self.assertEqual(post(jpeg())[0], 401)
        self.assertEqual(post(jpeg(), {"Authorization": "Bearer nope"})[0], 401)
        self.assertEqual(post(jpeg(), {"Authorization": "Bearer secret123"})[0], 200)

    def test_bad_input(self):
        self.assertEqual(post(b"hello this is text", )[0], 415)
        self.assertEqual(post(b"\xff\xd8\xff" + b"garbage" * 50)[0], 415)
        self.assertEqual(post(jpeg(), {"X-Copies": "0"})[0], 400)
        self.assertEqual(post(jpeg(), {"X-Copies": "51"})[0], 400)
        self.assertEqual(post(jpeg(), {"X-Copies": None})[0], 400)
        self.assertEqual(post(jpeg(), {"X-Copies": "abc"})[0], 400)
        self.assertEqual(post(b"")[0], 400)

    def test_413_on_declared_size(self):
        s = socket.create_connection(("127.0.0.1", PORT), timeout=5)
        s.sendall(b"POST /api/v1/print HTTP/1.1\r\nHost: x\r\nContent-Type: image/jpeg\r\n"
                  b"Content-Length: 60000000\r\nX-Copies: 1\r\n\r\n")
        self.assertIn(b" 413 ", s.recv(200).split(b"\r\n")[0])
        s.close()

    def test_paused_503_not_409(self):
        self.core.paused = True
        self.assertEqual(post(jpeg())[0], 503)
        c = http.client.HTTPConnection("127.0.0.1", PORT, timeout=3)
        c.request("GET", "/api/v1/health")
        self.assertEqual(c.getresponse().status, 200)      # health still answers while paused

    def test_chunked(self):
        def gen():
            data = jpeg()
            for i in range(0, len(data), 4000):
                yield data[i:i + 4000]
        self.assertEqual(post(gen(), {"X-Copies": "1"}, chunked=True)[0], 200)

    def test_offline_printer_still_accepts_then_retry(self):
        self.core.backend.fail_with = "Offline"
        st, body = post(jpeg())
        self.assertEqual(st, 200)
        jid = json.loads(body)["jobId"]
        self.assertTrue(wait_for(lambda: self.core.store.get(jid)["status"] == "failed"))
        self.assertIn("Offline", self.core.store.get(jid)["reason"])
        self.core.backend.fail_with = None
        self.assertTrue(self.core.store.retry(jid))
        self.assertTrue(wait_for(lambda: self.core.store.get(jid)["status"] == "done"))

    def test_approval_mode_and_cancel(self):
        self.core.cfg.set(require_approval=True)
        jid = json.loads(post(jpeg())[1])["jobId"]
        time.sleep(0.4)
        self.assertEqual(self.core.store.get(jid)["status"], "pending")
        self.assertTrue(self.core.store.approve(jid))
        self.assertTrue(wait_for(lambda: self.core.store.get(jid)["status"] == "done"))
        j2 = json.loads(post(jpeg())[1])["jobId"]
        self.assertTrue(self.core.store.cancel(j2))
        self.assertEqual(self.core.store.get(j2)["status"], "cancelled")

    def test_fifo(self):
        self.core.backend.delay = 0.3
        try:
            ids = [json.loads(post(jpeg(64 + i, 64)) [1])["jobId"] for i in range(4)]
            self.assertTrue(wait_for(lambda: all(self.core.store.get(i)["status"] == "done" for i in ids)))
            order = [self.core.store.get(i)["printed_at"] for i in ids]
            self.assertEqual(order, sorted(order))
        finally:
            self.core.backend.delay = 0

    def test_discovery(self):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(2)
        s.sendto(b"PHOTOBOOTH_DISCOVER", ("127.0.0.1", 15081))
        data, _ = s.recvfrom(512)
        self.assertEqual(data, b'{"app":"photobooth","port":15080}')
        s.sendto(b"something else", ("127.0.0.1", 15081))
        s.settimeout(0.6)
        with self.assertRaises(socket.timeout):
            s.recvfrom(512)
        s.close()

    def test_persistence_resume(self):
        from printhost.store import JobStore
        jid = self.core.store.add("abc", 1, jpeg(), status="printing")["id"]   # simulate crash mid-print
        reloaded = JobStore(Path(TMP))
        self.assertEqual(reloaded.get(jid)["status"], "queued")

    def test_private_ip_filter(self):
        from printhost.net import is_private
        for ok in ("10.1.2.3", "172.16.0.1", "172.31.255.1", "192.168.1.20", "169.254.1.1", "127.0.0.1", "::1"):
            self.assertTrue(is_private(ok), ok)
        for bad in ("8.8.8.8", "172.32.0.1", "100.64.0.1", "1.2.3.4"):
            self.assertFalse(is_private(bad), bad)

    def test_port_in_use_message(self):
        from printhost.net import NetService
        class Fake:  # a second service on the same port
            cfg = self.core.cfg; store = self.core.store; paused = False
        other = NetService(Fake())
        self.assertFalse(other.start())
        self.assertIn("Cannot listen", other.error)
        other.stop()


class ComposeTests(unittest.TestCase):
    def test_fit_never_crops(self):
        for (w, h) in ((1920, 1080), (1080, 1920), (1080, 1080), (3840, 2160)):
            page = compose(Image.new("RGB", (w, h), (0, 0, 0)), 1200, 1800, "fit")
            self.assertEqual(page.size, (1200, 1800))
            px = page.load()
            # whole image visible: black bounding box has same aspect as the source
            bbox = page.convert("L").point(lambda v: 255 if v < 128 else 0).getbbox()
            bw, bh = bbox[2] - bbox[0], bbox[3] - bbox[1]
            src = max(w, h) / min(w, h)
            self.assertAlmostEqual(max(bw, bh) / min(bw, bh), src, delta=0.02)

    def test_landscape_rotates_on_portrait_paper(self):
        page = compose(Image.new("RGB", (1920, 1080), (0, 0, 0)), 1200, 1800, "fit")
        bbox = page.convert("L").point(lambda v: 255 if v < 128 else 0).getbbox()
        self.assertEqual(bbox[3] - bbox[1], 1800)                # rotated: uses the full paper height
        self.assertGreater(bbox[3] - bbox[1], bbox[2] - bbox[0])  # (unrotated would be only 675 px tall)

    def test_fill_covers_page(self):
        page = compose(Image.new("RGB", (1920, 1080), (0, 0, 0)), 1200, 1800, "fill")
        self.assertEqual(page.convert("L").getextrema()[1], 0)    # no white anywhere

    def test_margin(self):
        page = compose(Image.new("RGB", (1000, 1500), (0, 0, 0)), 1200, 1800, "fit", margin=50)
        self.assertEqual(page.getpixel((10, 10)), (255, 255, 255))
        self.assertEqual(page.getpixel((600, 900)), (0, 0, 0))


if __name__ == "__main__":
    unittest.main()
