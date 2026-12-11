"""Settings, data folder and logging."""
import json
import logging
import os
import secrets
import sys
import threading
from logging.handlers import RotatingFileHandler
from pathlib import Path

APP_NAME = "PhotoboothPrintHost"
log = logging.getLogger("printhost")

DEFAULTS = {
    "port": 5080,
    "key": "",
    "key_required": True,
    "printer": "",                       # "" = system default printer
    "paper": "4x6 in (10x15 cm)",
    "custom_w": 100.0,                   # mm, used when paper == "Custom size"
    "custom_h": 150.0,
    "auto_rotate": True,
    "fit": "fit",                        # "fit" or "fill"
    "margin_mm": 0.0,
    "borderless": False,
    "require_approval": False,           # "approve each job" mode
    "start_with_computer": False,
    "minimize_to_tray": True,
    "retention_days": 7,
    "first_run_done": False,
}


def data_dir() -> Path:
    env = os.environ.get("PHOTOBOOTH_DATA")
    if env:
        p = Path(env)
    elif os.name == "nt":
        p = Path(os.environ.get("APPDATA", str(Path.home()))) / APP_NAME
    elif sys.platform == "darwin":
        p = Path.home() / "Library" / "Application Support" / APP_NAME
    else:
        base = Path(os.environ.get("XDG_DATA_HOME", str(Path.home() / ".local" / "share")))
        p = base / "photobooth-print-host"
    p.mkdir(parents=True, exist_ok=True)
    return p


def new_key() -> str:
    # Easy to type on a tablet: no look-alike characters.
    alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
    return "".join(secrets.choice(alphabet) for _ in range(12))


class Config:
    def __init__(self, path: Path):
        self.path = path
        self._lock = threading.RLock()
        self._d = dict(DEFAULTS)
        try:
            loaded = json.loads(path.read_text("utf-8"))
            self._d.update({k: v for k, v in loaded.items() if k in DEFAULTS})
        except FileNotFoundError:
            pass
        except Exception:
            log.exception("Could not read settings, using defaults")
        if not self._d["key"]:
            self._d["key"] = new_key()      # generated on first run
        self.save()

    def get(self, name):
        with self._lock:
            return self._d[name]

    def set(self, **kw):
        with self._lock:
            for k, v in kw.items():
                if k not in DEFAULTS:
                    raise KeyError(k)
                self._d[k] = v
            self.save()

    def save(self):
        with self._lock:
            tmp = self.path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self._d, indent=2), "utf-8")
            os.replace(tmp, self.path)


def setup_logging(folder: Path) -> Path:
    logfile = folder / "print-host.log"
    log.setLevel(logging.INFO)
    if not log.handlers:
        fh = RotatingFileHandler(logfile, maxBytes=1_000_000, backupCount=3, encoding="utf-8")
        fh.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(message)s"))
        log.addHandler(fh)
        if sys.stderr is not None and sys.stderr.isatty():
            sh = logging.StreamHandler()
            sh.setFormatter(logging.Formatter("%(asctime)s %(levelname)s %(message)s"))
            log.addHandler(sh)
    return logfile
