"""Wires everything together; used by both the UI and the tests."""
import io
import threading
import time
from datetime import datetime

from PIL import Image, ImageDraw, ImageFont

from . import printing
from .config import Config, data_dir, log, setup_logging
from .net import NetService
from .store import JobStore, Reject


def make_test_image():
    W, H = 1800, 1200
    im = Image.new("RGB", (W, H), "white")
    px = im.load()
    for x in range(W):                      # gradient strip
        for y in range(H - 260, H - 180):
            v = int(255 * x / W)
            px[x, y] = (v, v, v)
    d = ImageDraw.Draw(im)
    d.rectangle([0, 0, W - 1, H - 1], outline="black", width=12)           # edge of the image
    d.rectangle([60, 60, W - 61, H - 61], outline=(220, 40, 40), width=6)
    d.line([0, 0, W, H], fill=(40, 90, 220), width=4)
    d.line([0, H, W, 0], fill=(40, 90, 220), width=4)
    d.ellipse([W // 2 - 300, H // 2 - 300, W // 2 + 300, H // 2 + 300], outline=(30, 150, 60), width=8)
    try:
        font = ImageFont.load_default(size=70)
    except TypeError:
        font = ImageFont.load_default()
    d.text((W // 2, 150), "PHOTOBOOTH PRINT TEST", fill="black", font=font, anchor="mm")
    d.text((W // 2, H - 100), datetime.now().strftime("%Y-%m-%d %H:%M"), fill="black", font=font, anchor="mm")
    for i, c in enumerate([(220, 40, 40), (240, 200, 30), (30, 150, 60), (40, 90, 220), (0, 0, 0)]):
        d.rectangle([300 + i * 240, H - 380, 300 + i * 240 + 200, H - 300], fill=c)
    buf = io.BytesIO()
    im.save(buf, "JPEG", quality=95)
    return buf.getvalue()


class Core:
    def __init__(self, mock=False):
        self.folder = data_dir()
        self.logfile = setup_logging(self.folder)
        self.cfg = Config(self.folder / "settings.json")
        self.store = JobStore(self.folder)
        self.backend = printing.pick_backend(self.folder, mock)
        self.worker = printing.PrintWorker(self.store, self.cfg, self.backend)
        self.net = NetService(self)
        self.paused = False
        self.printers = []
        self.printer_state = (True, "")
        self._stop = threading.Event()
        log.info("Starting (backend=%s, data=%s)", self.backend.name, self.folder)

    def start(self):
        self.worker.start()
        self.net.start()
        self.refresh_printer()
        threading.Thread(target=self._monitor, daemon=True, name="monitor").start()

    def stop(self):
        self._stop.set()
        self.net.stop()
        self.worker.stop()

    # ---- printer state (polled in the background; never blocks the UI) ----
    def refresh_printer(self):
        try:
            self.printers = self.backend.list_printers()
            name = self.selected_printer()
            self.printer_state = self.backend.printer_status(name) if name else (False, "No printer installed")
        except Exception as e:
            self.printer_state = (False, f"Printer check failed: {e}")

    def selected_printer(self):
        want = self.cfg.get("printer")
        if want:
            return want
        try:
            return self.backend.default_printer() or (self.printers[0] if self.printers else "")
        except Exception:
            return ""

    def _monitor(self):
        last_clean = 0
        while not self._stop.wait(5):
            self.refresh_printer()
            if time.time() - last_clean > 3600:
                last_clean = time.time()
                try:
                    self.store.cleanup(int(self.cfg.get("retention_days")))
                except Exception:
                    log.exception("cleanup failed")

    def paper_choices(self, printer=None):
        names = list(printing.PAPER_PRESETS)
        try:
            names += list(self.backend.paper_sizes(printer or self.selected_printer()))
        except Exception:
            pass
        return names + [printing.CUSTOM_PAPER]

    # ---- operator actions ----
    def test_print(self):
        return self.store.add("test", 1, make_test_image(), kind="test")

    def reprint(self, jid, copies):
        job = self.store.get(jid)
        if not job:
            raise Reject(404, "job not found")
        data = self.store.path(jid).read_bytes()
        return self.store.add(job["session"], copies, data, kind="reprint")
