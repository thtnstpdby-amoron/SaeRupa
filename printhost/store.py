"""Durable job queue: JPEG files + jobs.json, written before the server answers 200."""
import json
import os
import shutil
import threading
import time
import uuid
from pathlib import Path

from PIL import Image, ImageOps

from .config import log

MAX_QUEUE = 500
MIN_FREE_BYTES = 100 * 1024 * 1024

QUEUED, PRINTING, DONE, FAILED, CANCELLED, PENDING = (
    "queued", "printing", "done", "failed", "cancelled", "pending")
ACTIVE = (QUEUED, PRINTING, PENDING)
LABELS = {QUEUED: "Queued", PRINTING: "Printing", DONE: "Done", FAILED: "Failed",
          CANCELLED: "Cancelled", PENDING: "Awaiting approval"}


class Reject(Exception):
    """Raised when a job cannot be accepted; carries the HTTP status."""
    def __init__(self, code, msg):
        super().__init__(msg)
        self.code = code


class JobStore:
    def __init__(self, root: Path):
        self.root = root
        self.jobs_dir = root / "jobs"
        self.thumbs_dir = root / "thumbs"
        self.jobs_dir.mkdir(exist_ok=True)
        self.thumbs_dir.mkdir(exist_ok=True)
        self.file = root / "jobs.json"
        self.lock = threading.RLock()
        self.cond = threading.Condition(self.lock)
        self.version = 0
        self.seq = 0
        self.jobs = {}
        self._load()

    # ---- persistence -------------------------------------------------
    def _load(self):
        try:
            data = json.loads(self.file.read_text("utf-8"))
        except FileNotFoundError:
            return
        except Exception:
            log.exception("jobs.json unreadable; rebuilding from job files")
            data = {"jobs": [], "seq": 0}
        self.seq = data.get("seq", 0)
        for j in data.get("jobs", []):
            if not (self.jobs_dir / f"{j['id']}.jpg").exists():
                continue
            if j["status"] == PRINTING:      # crashed mid-print: resume
                j["status"] = QUEUED
                j["reason"] = ""
            self.jobs[j["id"]] = j
        log.info("Loaded %d jobs (%d unfinished)", len(self.jobs),
                 sum(1 for j in self.jobs.values() if j["status"] in ACTIVE))

    def _save(self):
        tmp = self.file.with_suffix(".tmp")
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({"seq": self.seq, "jobs": list(self.jobs.values())}, f)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, self.file)

    def _bump(self):
        self.version += 1
        self.cond.notify_all()

    # ---- paths -------------------------------------------------------
    def path(self, jid):
        return self.jobs_dir / f"{jid}.jpg"

    def thumb_path(self, jid):
        return self.thumbs_dir / f"{jid}.jpg"

    # ---- adding ------------------------------------------------------
    def add(self, session, copies, data: bytes, status=QUEUED, kind="tablet"):
        with self.lock:
            if sum(1 for j in self.jobs.values() if j["status"] in ACTIVE) >= MAX_QUEUE:
                raise Reject(503, "queue full")
        try:
            if shutil.disk_usage(self.root).free < len(data) + MIN_FREE_BYTES:
                raise Reject(503, "disk full")
        except OSError:
            pass
        jid = uuid.uuid4().hex[:12]
        path = self.path(jid)
        try:
            tmp = path.with_suffix(".tmp")
            with open(tmp, "wb") as f:
                f.write(data)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp, path)
            self._make_thumb(path, jid)
            with self.lock:
                self.seq += 1
                job = {"id": jid, "seq": self.seq, "received": time.time(), "session": session,
                       "copies": copies, "status": status, "reason": "", "kind": kind,
                       "size": len(data)}
                self.jobs[jid] = job
                try:
                    self._save()
                except OSError:
                    self.jobs.pop(jid, None)
                    raise
                self._bump()
        except OSError as e:
            for p in (path, path.with_suffix(".tmp"), self.thumb_path(jid)):
                p.unlink(missing_ok=True)
            log.error("Could not store job: %s", e)
            raise Reject(503, "storage error")
        return dict(job)

    def _make_thumb(self, path, jid):
        try:
            with Image.open(path) as im:
                im.draft("RGB", (480, 480))
                im = ImageOps.exif_transpose(im).convert("RGB")
                im.thumbnail((200, 200))
                im.save(self.thumb_path(jid), "JPEG", quality=80)
        except Exception:
            log.warning("thumbnail failed for %s", jid)

    # ---- queries -----------------------------------------------------
    def snapshot(self):
        """All jobs, newest first."""
        with self.lock:
            return sorted((dict(j) for j in self.jobs.values()), key=lambda j: -j["seq"])

    def get(self, jid):
        with self.lock:
            j = self.jobs.get(jid)
            return dict(j) if j else None

    def counts(self):
        with self.lock:
            c = {}
            for j in self.jobs.values():
                c[j["status"]] = c.get(j["status"], 0) + 1
            return c

    # ---- worker side -------------------------------------------------
    def claim_next(self, stop_event):
        with self.cond:
            while not stop_event.is_set():
                queued = [j for j in self.jobs.values() if j["status"] == QUEUED]
                if queued:
                    j = min(queued, key=lambda x: x["seq"])      # FIFO
                    j["status"] = PRINTING
                    j["reason"] = ""
                    self._save()
                    self._bump()
                    return dict(j)
                self.cond.wait(1.0)
        return None

    def update(self, jid, **kw):
        with self.lock:
            j = self.jobs.get(jid)
            if not j:
                return
            j.update(kw)
            try:
                self._save()
            except OSError:
                log.exception("could not save job state")
            self._bump()

    # ---- operator actions ---------------------------------------------
    def _transition(self, jid, allowed, new, reason=""):
        with self.lock:
            j = self.jobs.get(jid)
            if not j or j["status"] not in allowed:
                return False
            j["status"] = new
            j["reason"] = reason
            self._save()
            self._bump()
            return True

    def retry(self, jid):
        return self._transition(jid, (FAILED,), QUEUED)

    def cancel(self, jid):
        return self._transition(jid, (QUEUED, PENDING), CANCELLED)

    def approve(self, jid):
        return self._transition(jid, (PENDING,), QUEUED)

    def delete(self, jid):
        with self.lock:
            j = self.jobs.get(jid)
            if not j or j["status"] == PRINTING:
                return False
            del self.jobs[jid]
            self._save()
            self._bump()
        for p in (self.path(jid), self.thumb_path(jid)):
            p.unlink(missing_ok=True)
        return True

    def cleanup(self, days):
        cutoff = time.time() - days * 86400
        with self.lock:
            old = [j["id"] for j in self.jobs.values()
                   if j["status"] in (DONE, FAILED, CANCELLED) and j["received"] < cutoff]
        for jid in old:
            self.delete(jid)
        # orphan files
        with self.lock:
            known = set(self.jobs)
        for folder in (self.jobs_dir, self.thumbs_dir):
            for p in folder.iterdir():
                if p.stem not in known and time.time() - p.stat().st_mtime > 3600:
                    p.unlink(missing_ok=True)
        if old:
            log.info("Retention cleanup removed %d jobs", len(old))
