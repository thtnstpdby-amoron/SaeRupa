"""Page composition, printer backends and the single print worker."""
import os
import shutil
import subprocess
import tempfile
import threading
import time
from pathlib import Path

from PIL import Image, ImageOps

from .config import log

LANCZOS = getattr(Image, "Resampling", Image).LANCZOS

PAPER_PRESETS = {
    "4x6 in (10x15 cm)": (101.6, 152.4),
    "5x7 in (13x18 cm)": (127.0, 177.8),
    "6x8 in (15x20 cm)": (152.4, 203.2),
    "A4": (210.0, 297.0),
    "A5": (148.0, 210.0),
}
CUSTOM_PAPER = "Custom size"
PRINTER_PAPER_PREFIX = "Printer: "
FIT_LABELS = {"fit": "Fit (keep whole image, white borders)", "fill": "Fill (crop to fit)"}


class PrintError(Exception):
    pass


# --------------------------------------------------------------------------
# Composition: fit any aspect ratio to the page, preserving aspect ratio
# --------------------------------------------------------------------------
def compose(img, W, H, fit="fit", margin=0, auto_rotate=True):
    """Return a W x H white page with `img` placed on it.

    fit="fit":  whole image visible, white borders.
    fit="fill": page fully covered, image cropped (centred).
    auto_rotate picks the 90-degree orientation that wastes less paper
    (fit) or crops less (fill).
    """
    img = ImageOps.exif_transpose(img).convert("RGB")
    aw, ah = max(1, W - 2 * margin), max(1, H - 2 * margin)

    def scale(iw, ih):
        sw, sh = aw / iw, ah / ih
        return max(sw, sh) if fit == "fill" else min(sw, sh)

    s = scale(img.width, img.height)
    if auto_rotate and img.width != img.height:
        s2 = scale(img.height, img.width)
        if (fit == "fill" and s2 < s * 0.9999) or (fit != "fill" and s2 > s * 1.0001):
            img = img.rotate(90, expand=True)
            s = s2
    nw, nh = max(1, round(img.width * s)), max(1, round(img.height * s))
    img = img.resize((nw, nh), LANCZOS)          # high quality, never nearest-neighbour
    if nw > aw or nh > ah:                       # fill mode (or 1px rounding): centre crop
        left, top = max(0, (nw - aw) // 2), max(0, (nh - ah) // 2)
        img = img.crop((left, top, left + min(nw, aw), top + min(nh, ah)))
        nw, nh = img.size
    page = Image.new("RGB", (W, H), "white")
    page.paste(img, (margin + (aw - nw) // 2, margin + (ah - nh) // 2))
    return page


def resolve_paper(cfg, backend, printer):
    name = cfg.get("paper")
    if name in PAPER_PRESETS:
        return PAPER_PRESETS[name]
    if name == CUSTOM_PAPER:
        return float(cfg.get("custom_w")), float(cfg.get("custom_h"))
    if name.startswith(PRINTER_PAPER_PREFIX):
        sizes = backend.paper_sizes(printer)
        if name in sizes:
            return sizes[name]
    return PAPER_PRESETS["4x6 in (10x15 cm)"]


# --------------------------------------------------------------------------
# Backends
# --------------------------------------------------------------------------
class Backend:
    name = "base"

    def list_printers(self):
        return []

    def default_printer(self):
        return ""

    def printer_status(self, printer):
        """(ready: bool, text: str)"""
        return True, "Ready"

    def paper_sizes(self, printer):
        """{display name: (w_mm, h_mm)} of sizes the printer itself offers."""
        return {}

    def print_image(self, path, copies, printer, paper_mm, opts):
        raise NotImplementedError


class MockBackend(Backend):
    """Writes the composed pages to <data>/mock_prints instead of printing (tests/demo)."""
    name = "mock"

    def __init__(self, out_dir: Path):
        self.out = out_dir
        self.out.mkdir(parents=True, exist_ok=True)
        self.fail_with = None        # tests can set an error message
        self.delay = float(os.environ.get("PHOTOBOOTH_MOCK_DELAY", "0"))

    def list_printers(self):
        return ["Mock Printer"]

    def default_printer(self):
        return "Mock Printer"

    def printer_status(self, printer):
        return (False, self.fail_with) if self.fail_with else (True, "Ready")

    def print_image(self, path, copies, printer, paper_mm, o):
        if self.fail_with:
            raise PrintError(self.fail_with)
        time.sleep(self.delay)
        dpi = 100
        w, h = (round(v / 25.4 * dpi) for v in (min(paper_mm), max(paper_mm)))
        m = round(o["margin_mm"] / 25.4 * dpi)
        with Image.open(path) as im:
            page = compose(im, w, h, o["fit"], m, o["auto_rotate"])
        for i in range(copies):
            page.save(self.out / f"{Path(path).stem}_{i + 1}of{copies}.png")


class WindowsBackend(Backend):
    """Silent GDI printing through pywin32 with an explicit DEVMODE (printer + paper)."""
    name = "windows"

    STATUS_TEXT = {0x1: "Paused", 0x2: "Error", 0x8: "Paper jam", 0x10: "Out of paper",
                   0x20: "Manual feed needed", 0x40: "Paper problem", 0x80: "Offline",
                   0x1000: "Not available", 0x40000: "Out of toner", 0x100000: "Needs user attention",
                   0x200000: "Out of memory", 0x400000: "Door open"}

    def __init__(self):
        import win32con  # noqa: F401
        import win32gui  # noqa: F401
        import win32print  # noqa: F401
        import win32ui  # noqa: F401
        from PIL import ImageWin  # noqa: F401

    def list_printers(self):
        import win32print as wp
        flags = wp.PRINTER_ENUM_LOCAL | wp.PRINTER_ENUM_CONNECTIONS
        return [p[2] for p in wp.EnumPrinters(flags)]

    def default_printer(self):
        import win32print as wp
        try:
            return wp.GetDefaultPrinter()
        except RuntimeError:
            return ""

    def _info(self, printer):
        import win32print as wp
        h = wp.OpenPrinter(printer)
        try:
            return wp.GetPrinter(h, 2)
        finally:
            wp.ClosePrinter(h)

    def printer_status(self, printer):
        try:
            info = self._info(printer)
        except Exception as e:
            return False, f"Cannot open printer ({e})"
        if info["Attributes"] & 0x400:                       # WORK_OFFLINE
            return False, "Offline"
        problems = [t for bit, t in self.STATUS_TEXT.items() if info["Status"] & bit]
        return (False, ", ".join(problems)) if problems else (True, "Ready")

    def paper_sizes(self, printer):
        import win32print as wp
        try:
            port = self._info(printer)["pPortName"]
            names = wp.DeviceCapabilities(printer, port, 16)     # DC_PAPERNAMES
            sizes = wp.DeviceCapabilities(printer, port, 3)      # DC_PAPERSIZE (tenths of mm)
            out = {}
            for n, (x, y) in zip(names, sizes):
                if x > 0 and y > 0:
                    out[f"{PRINTER_PAPER_PREFIX}{n.strip(chr(0))}"] = (x / 10.0, y / 10.0)
            return dict(list(out.items())[:60])
        except Exception:
            log.debug("could not read printer paper sizes", exc_info=True)
            return {}

    def _find_form(self, hprinter, pw, ph):
        import win32print as wp
        want = sorted((pw, ph))
        try:
            for f in wp.EnumForms(hprinter):
                s = f["Size"]
                got = sorted((s["cx"] / 1000.0, s["cy"] / 1000.0))
                if abs(got[0] - want[0]) <= 1.0 and abs(got[1] - want[1]) <= 1.0:
                    return f["Name"]
        except Exception:
            log.debug("EnumForms failed", exc_info=True)
        return None

    def print_image(self, path, copies, printer, paper_mm, o):
        import win32gui
        import win32print as wp
        import win32ui
        from PIL import ImageWin

        ok, text = self.printer_status(printer)
        if not ok:
            raise PrintError(f"Printer not ready: {text}")

        pw, ph = paper_mm
        hp = wp.OpenPrinter(printer)
        try:
            dm = wp.GetPrinter(hp, 2).get("pDevMode") or wp.DocumentProperties(
                0, hp, printer, None, None, 0)
            lo, hi = sorted((pw, ph))
            dm.Orientation = 1                                   # always portrait; we rotate the image
            dm.Fields |= 0x1
            form = self._find_form(hp, lo, hi)
            if form:
                dm.FormName = form
                dm.Fields |= 0x10000                             # DM_FORMNAME
            else:
                dm.PaperSize = 256                               # DMPAPER_USER
                dm.PaperWidth = int(round(lo * 10))
                dm.PaperLength = int(round(hi * 10))
                dm.Fields |= 0x2 | 0x4 | 0x8
            dm.Copies = 1                                        # copies are printed as pages
            dm.Fields |= 0x100
            dm.Color = 2
            dm.Fields |= 0x800
            try:                                                 # best quality the driver offers
                res = wp.DeviceCapabilities(printer, self._info(printer)["pPortName"], 13)
                if res:
                    best = max(res, key=lambda r: r[0] * r[1])
                    dm.PrintQuality = best[0]
                    dm.YResolution = best[1]
                    dm.Fields |= 0x400 | 0x2000
            except Exception:
                pass
            try:                                                 # let the driver validate / merge
                wp.DocumentProperties(0, hp, printer, dm, dm, 2 | 8)
            except Exception:
                log.debug("DocumentProperties merge failed", exc_info=True)
        finally:
            wp.ClosePrinter(hp)

        hdc = win32gui.CreateDC("WINSPOOL", printer, dm)
        dc = win32ui.CreateDCFromHandle(hdc)
        try:
            PW, PH = dc.GetDeviceCaps(110), dc.GetDeviceCaps(111)      # physical page
            ox, oy = dc.GetDeviceCaps(112), dc.GetDeviceCaps(113)      # unprintable offset
            hr, vr = dc.GetDeviceCaps(8), dc.GetDeviceCaps(10)         # printable size
            dpx, dpy = dc.GetDeviceCaps(88), dc.GetDeviceCaps(90)
            if o["borderless"]:
                x0, y0, x1, y1 = 0, 0, PW, PH
            else:
                mx, my = int(o["margin_mm"] / 25.4 * dpx), int(o["margin_mm"] / 25.4 * dpy)
                x0, y0 = max(ox, mx), max(oy, my)
                x1, y1 = min(ox + hr, PW - mx), min(oy + vr, PH - my)
            rw, rh = x1 - x0, y1 - y0
            if rw < 10 or rh < 10:
                raise PrintError("Margins leave no printable area")
            f = min(1.0, (40e6 / (rw * rh)) ** 0.5)                    # cap memory at very high DPI
            with Image.open(path) as im:
                page = compose(im, max(1, int(rw * f)), max(1, int(rh * f)),
                               o["fit"], 0, o["auto_rotate"])
            rect = (x0 - ox, y0 - oy, x1 - ox, y1 - oy)
            dc.StartDoc("Photobooth")
            try:
                dib = ImageWin.Dib(page)
                for _ in range(copies):
                    dc.StartPage()
                    dib.draw(dc.GetHandleOutput(), rect)
                    dc.EndPage()
                dc.EndDoc()
            except Exception:
                try:
                    dc.AbortDoc()
                except Exception:
                    pass
                raise
        except PrintError:
            raise
        except Exception as e:
            raise PrintError(f"Windows print failed: {e}") from e
        finally:
            try:
                dc.DeleteDC()
            except Exception:
                pass


class CupsBackend(Backend):
    """macOS / Linux through CUPS (`lp`). The page is rendered to a PDF at exact paper size."""
    name = "cups"

    def _run(self, args, timeout=15):
        return subprocess.run(args, capture_output=True, text=True, timeout=timeout)

    def list_printers(self):
        try:
            r = self._run(["lpstat", "-e"])
            return [l.strip() for l in r.stdout.splitlines() if l.strip()]
        except (OSError, subprocess.SubprocessError):
            return []

    def default_printer(self):
        try:
            r = self._run(["lpstat", "-d"])
            if ":" in r.stdout:
                return r.stdout.split(":", 1)[1].strip()
        except (OSError, subprocess.SubprocessError):
            pass
        return ""

    def printer_status(self, printer):
        try:
            r = self._run(["lpstat", "-p", printer])
        except (OSError, subprocess.SubprocessError) as e:
            return False, f"lpstat failed ({e})"
        line = (r.stdout.strip().splitlines() or [r.stderr.strip()])[0]
        if r.returncode != 0:
            return False, line or "Unknown printer"
        if "disabled" in line:
            return False, "Disabled / offline"
        return True, "Ready"

    def print_image(self, path, copies, printer, paper_mm, o):
        ok, text = self.printer_status(printer)
        if not ok:
            raise PrintError(f"Printer not ready: {text}")
        dpi = 300
        lo, hi = sorted(paper_mm)
        w, h = round(lo / 25.4 * dpi), round(hi / 25.4 * dpi)
        m = 0 if o["borderless"] else round(o["margin_mm"] / 25.4 * dpi)
        with Image.open(path) as im:
            page = compose(im, w, h, o["fit"], m, o["auto_rotate"])
        tmpdir = tempfile.mkdtemp(prefix="photobooth-")
        try:
            pdf = os.path.join(tmpdir, "page.pdf")
            page.save(pdf, "PDF", resolution=float(dpi))
            base = ["lp", "-d", printer, "-n", str(copies), "-o", "print-quality=5",
                    "-o", "print-scaling=fill" if o["borderless"] else "fit-to-page"]
            media = ["-o", f"media=Custom.{lo:.1f}x{hi:.1f}mm"]
            r = self._run(base + media + [pdf], timeout=60)
            if r.returncode != 0:                                # driver may not accept custom media
                r = self._run(base + [pdf], timeout=60)
            if r.returncode != 0:
                raise PrintError((r.stderr or r.stdout).strip() or "lp failed")
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)


class UnavailableBackend(Backend):
    name = "unavailable"

    def __init__(self, why):
        self.why = why

    def printer_status(self, printer):
        return False, self.why

    def print_image(self, *a, **k):
        raise PrintError(self.why)


def pick_backend(data_folder: Path, mock=False):
    if mock or os.environ.get("PHOTOBOOTH_MOCK"):
        return MockBackend(data_folder / "mock_prints")
    if os.name == "nt":
        try:
            return WindowsBackend()
        except ImportError:
            return UnavailableBackend("pywin32 is not installed (pip install pywin32)")
    return CupsBackend()


# --------------------------------------------------------------------------
# Worker: one job at a time, FIFO
# --------------------------------------------------------------------------
class PrintWorker(threading.Thread):
    def __init__(self, store, cfg, backend):
        super().__init__(name="print-worker", daemon=True)
        self.store, self.cfg, self.backend = store, cfg, backend
        self.stop_event = threading.Event()

    def stop(self):
        self.stop_event.set()
        with self.store.cond:
            self.store.cond.notify_all()

    def run(self):
        while True:
            job = self.store.claim_next(self.stop_event)
            if job is None:
                return
            try:
                self._print(job)
                self.store.update(job["id"], status="done", reason="", printed_at=time.time())
                log.info("Printed job %s (%d copies, session %s)", job["id"], job["copies"], job["session"])
            except Exception as e:
                reason = str(e) or e.__class__.__name__
                if not isinstance(e, PrintError):
                    log.exception("Unexpected print error")
                else:
                    log.warning("Job %s failed: %s", job["id"], reason)
                self.store.update(job["id"], status="failed", reason=reason[:300])

    def _print(self, job):
        b = self.backend
        installed = b.list_printers()
        if not installed and b.name != "unavailable":
            raise PrintError("No printer installed")
        printer = self.cfg.get("printer") or b.default_printer() or (installed[0] if installed else "")
        if not printer:
            raise PrintError("No printer selected")
        if installed and printer not in installed:
            raise PrintError(f"Printer '{printer}' not found")
        opts = {"fit": self.cfg.get("fit"), "margin_mm": float(self.cfg.get("margin_mm")),
                "borderless": bool(self.cfg.get("borderless")),
                "auto_rotate": bool(self.cfg.get("auto_rotate"))}
        paper = resolve_paper(self.cfg, b, printer)
        b.print_image(str(self.store.path(job["id"])), job["copies"], printer, paper, opts)
