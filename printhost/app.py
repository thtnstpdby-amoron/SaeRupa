"""Tkinter user interface: one main window, a settings dialog and an optional tray icon."""
import argparse
import queue
import sys
import time
import tkinter as tk
from tkinter import messagebox, simpledialog, ttk

from PIL import Image, ImageDraw, ImageOps, ImageTk

from . import __version__, printing
from .config import log
from .core import Core
from .store import LABELS, Reject
from .sysutil import SingleInstance, add_firewall_rules, lan_ips, open_path, set_autostart

TITLE = "Photobooth Print Host"
TAG_COLORS = {"failed": "#b00020", "done": "#1b7f3b", "printing": "#0b5cad",
              "cancelled": "#777777", "pending": "#9a6700"}


def tray_image():
    im = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle([4, 20, 60, 50], 6, fill=(40, 90, 220))
    d.rectangle([16, 8, 48, 24], fill="white", outline=(40, 90, 220), width=2)
    d.rectangle([16, 40, 48, 60], fill="white", outline=(30, 30, 30), width=2)
    return im


class App:
    def __init__(self, core: Core, minimized=False):
        self.core = core
        self.root = tk.Tk()
        self.root.title(TITLE)
        self.root.geometry("1000x660")
        self.root.minsize(820, 520)
        self.ui_q = queue.Queue()
        self.thumbs = {}
        self.tray = None
        self.last_version = -1
        self.last_header = None
        self.last_ips_check = 0
        self.ips = []
        self.previews = []

        style = ttk.Style(self.root)
        style.configure("Queue.Treeview", rowheight=66)
        style.configure("Big.TLabel", font=("TkDefaultFont", 11, "bold"))

        self._build()
        self._setup_tray()
        self.root.protocol("WM_DELETE_WINDOW", self.on_close)
        self.tick()
        if minimized:
            self.root.after(100, self.hide)
        self.root.after(600, self.first_run)

    # ------------------------------------------------------------------ layout
    def _build(self):
        r = self.root
        hdr = ttk.Frame(r, padding=8)
        hdr.pack(fill="x")
        hdr.columnconfigure(0, weight=3)
        hdr.columnconfigure(1, weight=2)
        hdr.columnconfigure(2, weight=2)

        self.srv_box = ttk.LabelFrame(hdr, text="Server", padding=6)
        self.srv_box.grid(row=0, column=0, sticky="nsew", padx=(0, 6))
        self.prn_box = ttk.LabelFrame(hdr, text="Printer", padding=6)
        self.prn_box.grid(row=0, column=1, sticky="nsew", padx=(0, 6))
        self.key_box = ttk.LabelFrame(hdr, text="Security", padding=6)
        self.key_box.grid(row=0, column=2, sticky="nsew")

        self.srv_lbl = ttk.Label(self.srv_box, style="Big.TLabel")
        self.srv_lbl.pack(anchor="w")
        self.ip_frame = ttk.Frame(self.srv_box)
        self.ip_frame.pack(anchor="w", fill="x")
        self.disc_lbl = ttk.Label(self.srv_box, foreground="#b00020", wraplength=380)
        self.disc_lbl.pack(anchor="w")

        self.prn_name = ttk.Label(self.prn_box, style="Big.TLabel", wraplength=260)
        self.prn_name.pack(anchor="w")
        self.prn_state = ttk.Label(self.prn_box, wraplength=260)
        self.prn_state.pack(anchor="w")

        self.key_lbl = ttk.Label(self.key_box, style="Big.TLabel", wraplength=240)
        self.key_lbl.pack(anchor="w")
        self.key_btn = ttk.Button(self.key_box, text="Copy key", command=self.copy_key)
        self.key_btn.pack(anchor="w", pady=(4, 0))

        bar = ttk.Frame(r, padding=(8, 0, 8, 6))
        bar.pack(fill="x")
        self.pause_btn = ttk.Button(bar, text="Pause", command=self.toggle_pause)
        self.pause_btn.pack(side="left")
        ttk.Button(bar, text="Test print", command=self.test_print).pack(side="left", padx=6)
        ttk.Button(bar, text="Settings…", command=self.open_settings).pack(side="left")
        ttk.Button(bar, text="Open log", command=lambda: open_path(self.core.logfile)).pack(side="left", padx=6)
        self.banner = ttk.Label(bar, foreground="#9a6700", font=("TkDefaultFont", 10, "bold"))
        self.banner.pack(side="left", padx=12)
        self.counts_lbl = ttk.Label(bar)
        self.counts_lbl.pack(side="right")

        mid = ttk.Frame(r, padding=(8, 0))
        mid.pack(fill="both", expand=True)
        cols = ("time", "session", "copies", "status")
        self.tree = ttk.Treeview(mid, columns=cols, style="Queue.Treeview", selectmode="extended")
        self.tree.heading("#0", text="Photo")
        self.tree.column("#0", width=110, stretch=False)
        for c, t, w in (("time", "Received", 150), ("session", "Session", 110),
                        ("copies", "Copies", 60), ("status", "Status", 420)):
            self.tree.heading(c, text=t)
            self.tree.column(c, width=w, stretch=(c == "status"))
        sb = ttk.Scrollbar(mid, orient="vertical", command=self.tree.yview)
        self.tree.configure(yscrollcommand=sb.set)
        self.tree.pack(side="left", fill="both", expand=True)
        sb.pack(side="right", fill="y")
        for tag, col in TAG_COLORS.items():
            self.tree.tag_configure(tag, foreground=col)
        self.tree.bind("<<TreeviewSelect>>", lambda e: self.update_buttons())
        self.tree.bind("<ButtonRelease-1>", self.on_click)
        self.tree.bind("<Double-1>", lambda e: self.preview_selected())

        btns = ttk.Frame(r, padding=8)
        btns.pack(fill="x")
        self.b = {}
        for key, text, cmd in (("reprint", "Reprint…", self.act_reprint), ("retry", "Retry", self.act_retry),
                               ("approve", "Approve", self.act_approve), ("cancel", "Cancel", self.act_cancel),
                               ("delete", "Delete", self.act_delete)):
            self.b[key] = ttk.Button(btns, text=text, command=cmd)
            self.b[key].pack(side="left", padx=(0, 6))
        ttk.Label(btns, text=f"v{__version__}  ·  click a photo to enlarge", foreground="#777").pack(side="right")
        self.update_buttons()

    # ------------------------------------------------------------------ tray
    def _setup_tray(self):
        try:
            import pystray
            menu = pystray.Menu(
                pystray.MenuItem("Open", lambda i, it: self.ui_q.put("show"), default=True),
                pystray.MenuItem(lambda it: "Resume" if self.core.paused else "Pause",
                                 lambda i, it: self.ui_q.put("pause")),
                pystray.MenuItem("Quit", lambda i, it: self.ui_q.put("quit")))
            self.tray = pystray.Icon("photobooth-print-host", tray_image(), TITLE, menu)
            self.tray.run_detached()
        except Exception as e:
            log.info("No tray icon (%s); the app will minimise to the taskbar instead", e)
            self.tray = None

    def show(self):
        self.root.deiconify()
        self.root.lift()
        self.root.attributes("-topmost", True)
        self.root.after(200, lambda: self.root.attributes("-topmost", False))
        self.root.focus_force()

    def hide(self):
        if self.tray:
            self.root.withdraw()
        else:
            self.root.iconify()

    def on_close(self):
        if self.core.cfg.get("minimize_to_tray"):
            self.hide()
        else:
            self.quit()

    def quit(self):
        pending = self.core.store.counts()
        if pending.get("queued", 0) + pending.get("printing", 0) + pending.get("pending", 0):
            if not messagebox.askyesno(TITLE, "There are jobs waiting to print. They stay saved and resume "
                                       "next time, but nothing prints while the app is closed.\n\nQuit anyway?",
                                       parent=self.root):
                return
        if self.tray:
            try:
                self.tray.stop()
            except Exception:
                pass
        self.core.stop()
        self.root.destroy()

    # ------------------------------------------------------------------ periodic refresh
    def tick(self):
        try:
            while True:
                cmd = self.ui_q.get_nowait()
                if cmd == "show":
                    self.show()
                elif cmd == "pause":
                    self.toggle_pause()
                elif cmd == "quit":
                    self.show()
                    return self.quit()
        except queue.Empty:
            pass
        if time.time() - self.last_ips_check > 10:
            self.last_ips_check = time.time()
            self.ips = lan_ips()
        self.refresh_header()
        if self.core.store.version != self.last_version:
            self.last_version = self.core.store.version
            self.refresh_queue()
        self.root.after(500, self.tick)

    def refresh_header(self):
        c = self.core
        port = c.cfg.get("port")
        prn = c.selected_printer()
        cfg_key = (c.cfg.get("key_required"), c.cfg.get("key"))
        state = (tuple(self.ips), port, c.net.error, c.net.disc_error, c.paused, prn,
                 c.printer_state, bool(c.printers), cfg_key)
        if state == self.last_header:
            return
        self.last_header = state

        # server box
        for w in self.ip_frame.winfo_children():
            w.destroy()
        if c.net.error:
            self.srv_lbl.configure(text="Server is NOT running", foreground="#b00020")
            ttk.Label(self.ip_frame, text=c.net.error, foreground="#b00020", wraplength=400).pack(anchor="w")
        else:
            self.srv_lbl.configure(text=f"Listening on port {port}", foreground="")
            if not self.ips:
                ttk.Label(self.ip_frame, text="No LAN address found. Is this computer on the Wi-Fi?",
                          foreground="#b00020").pack(anchor="w")
            for ip in self.ips:
                row = ttk.Frame(self.ip_frame)
                row.pack(anchor="w", fill="x")
                addr = f"{ip}:{port}"
                ttk.Label(row, text=addr, font=("TkFixedFont", 12)).pack(side="left")
                ttk.Button(row, text="Copy", width=6, command=lambda a=addr: self.copy(a)).pack(side="left", padx=6)
        self.disc_lbl.configure(text=c.net.disc_error)

        # printer box
        if not c.printers:
            self.prn_name.configure(text="No printer installed")
            self.prn_state.configure(text="Jobs are still accepted and queued.", foreground="#9a6700")
        else:
            self.prn_name.configure(text=prn or "(none selected)")
            ok, text = c.printer_state
            self.prn_state.configure(text=("Ready" if ok else f"Not ready: {text}"),
                                     foreground="#1b7f3b" if ok else "#b00020")

        # key box
        if cfg_key[0] and cfg_key[1]:
            self.key_lbl.configure(text="Key required", foreground="#1b7f3b")
            self.key_btn.state(["!disabled"])
        else:
            self.key_lbl.configure(text="No key (anyone on this network can print)", foreground="#b00020")
            self.key_btn.state(["disabled"])

        self.banner.configure(text="PAUSED: new jobs are refused (503)" if c.paused else "")
        self.pause_btn.configure(text="Resume" if c.paused else "Pause")

    # ------------------------------------------------------------------ queue list
    def _thumb(self, job):
        t = self.thumbs.get(job["id"])
        if t is None:
            try:
                with Image.open(self.core.store.thumb_path(job["id"])) as im:
                    im.thumbnail((96, 62))
                    t = ImageTk.PhotoImage(im.copy())
            except Exception:
                t = ImageTk.PhotoImage(Image.new("RGB", (96, 62), "#dddddd"))
            self.thumbs[job["id"]] = t
        return t

    @staticmethod
    def _when(ts):
        lt = time.localtime(ts)
        same_day = time.strftime("%Y%m%d", lt) == time.strftime("%Y%m%d")
        return time.strftime("%H:%M:%S" if same_day else "%d %b %H:%M:%S", lt)

    def refresh_queue(self):
        selected = set(self.tree.selection())
        yview = self.tree.yview()
        self.tree.delete(*self.tree.get_children())
        jobs = self.core.store.snapshot()
        live = {j["id"] for j in jobs}
        for k in [k for k in self.thumbs if k not in live]:
            del self.thumbs[k]
        for j in jobs:
            status = LABELS[j["status"]]
            if j["reason"]:
                status += f": {j['reason']}"
            if j.get("kind") == "test":
                status += "  (test print)"
            elif j.get("kind") == "reprint":
                status += "  (reprint)"
            self.tree.insert("", "end", iid=j["id"], image=self._thumb(j), tags=(j["status"],),
                             values=(self._when(j["received"]), j["session"][:8], j["copies"], status))
        keep = [i for i in selected if self.tree.exists(i)]
        if keep:
            self.tree.selection_set(keep)
        self.tree.yview_moveto(yview[0])
        counts = self.core.store.counts()
        self.counts_lbl.configure(text="Queued: %d   Done: %d   Failed: %d" % (
            counts.get("queued", 0) + counts.get("printing", 0) + counts.get("pending", 0),
            counts.get("done", 0), counts.get("failed", 0)))
        self.update_buttons()

    def selected_jobs(self):
        return [j for j in (self.core.store.get(i) for i in self.tree.selection()) if j]

    def update_buttons(self):
        jobs = self.selected_jobs()
        st = {j["status"] for j in jobs}

        def en(name, on):
            self.b[name].state(["!disabled"] if on else ["disabled"])
        en("reprint", bool(jobs))
        en("retry", "failed" in st)
        en("approve", "pending" in st)
        en("cancel", bool(st & {"queued", "pending"}))
        en("delete", bool(st - {"printing"}))

    def on_click(self, event):
        if self.tree.identify_region(event.x, event.y) == "tree" and self.tree.identify_column(event.x) == "#0":
            row = self.tree.identify_row(event.y)
            if row:
                self.preview(row)

    def preview_selected(self):
        sel = self.tree.selection()
        if sel:
            self.preview(sel[0])

    def preview(self, jid):
        try:
            with Image.open(self.core.store.path(jid)) as im:
                im = ImageOps.exif_transpose(im).convert("RGB")
                im.thumbnail((1000, 760))
                photo = ImageTk.PhotoImage(im)
        except Exception as e:
            return messagebox.showerror(TITLE, f"Cannot open the photo: {e}", parent=self.root)
        top = tk.Toplevel(self.root)
        top.title("Preview")
        lbl = ttk.Label(top, image=photo)
        lbl.image = photo
        lbl.pack()
        top.bind("<Escape>", lambda e: top.destroy())
        top.bind("<Button-1>", lambda e: top.destroy())

    # ------------------------------------------------------------------ actions
    def copy(self, text):
        self.root.clipboard_clear()
        self.root.clipboard_append(text)

    def copy_key(self):
        self.copy(self.core.cfg.get("key"))

    def toggle_pause(self):
        self.core.paused = not self.core.paused
        log.info("Paused" if self.core.paused else "Resumed")
        self.last_header = None

    def test_print(self):
        try:
            self.core.test_print()
        except Reject as r:
            messagebox.showerror(TITLE, f"Could not queue the test print: {r}", parent=self.root)

    def act_reprint(self):
        jobs = self.selected_jobs()
        if not jobs:
            return
        n = simpledialog.askinteger("Reprint", "How many copies?", parent=self.root,
                                    initialvalue=1, minvalue=1, maxvalue=50)
        if not n:
            return
        for j in jobs:
            try:
                self.core.reprint(j["id"], n)
            except Reject as r:
                messagebox.showerror(TITLE, f"Could not queue reprint: {r}", parent=self.root)
                break

    def _each(self, fn):
        for j in self.selected_jobs():
            fn(j["id"])

    def act_retry(self):
        self._each(self.core.store.retry)

    def act_approve(self):
        self._each(self.core.store.approve)

    def act_cancel(self):
        self._each(self.core.store.cancel)

    def act_delete(self):
        jobs = self.selected_jobs()
        if jobs and messagebox.askyesno(TITLE, f"Delete {len(jobs)} job(s) and their photos?", parent=self.root):
            for j in jobs:
                self.core.store.delete(j["id"])

    def open_settings(self):
        SettingsDialog(self)

    def first_run(self):
        if self.core.cfg.get("first_run_done"):
            return
        self.core.cfg.set(first_run_done=True)
        if sys.platform == "win32" and messagebox.askyesno(
                TITLE, "For the tablet to reach this computer, Windows must allow inbound connections "
                       f"on TCP {self.core.cfg.get('port')} and UDP 5081 (private networks only).\n\n"
                       "Add the firewall rules now? (needs administrator approval)", parent=self.root):
            messagebox.showinfo(TITLE, add_firewall_rules(self.core.cfg.get("port")), parent=self.root)
        messagebox.showinfo(
            TITLE, "Type one of the addresses shown at the top (for example 192.168.1.20) into the tablet's "
                   "print host setting, or use 'Find print host on this Wi-Fi'.\n\n"
                   "The key is generated for you. Enter it on the tablet too, or switch it off in Settings.",
            parent=self.root)


class SettingsDialog(tk.Toplevel):
    def __init__(self, app: App):
        super().__init__(app.root)
        self.app, self.core = app, app.core
        cfg = self.core.cfg
        self.title("Settings")
        self.transient(app.root)
        self.resizable(False, False)
        f = ttk.Frame(self, padding=12)
        f.pack(fill="both", expand=True)
        f.columnconfigure(1, weight=1)

        self.v = {
            "printer": tk.StringVar(value=cfg.get("printer") or "(system default)"),
            "paper": tk.StringVar(value=cfg.get("paper")),
            "custom_w": tk.StringVar(value=str(cfg.get("custom_w"))),
            "custom_h": tk.StringVar(value=str(cfg.get("custom_h"))),
            "auto_rotate": tk.BooleanVar(value=cfg.get("auto_rotate")),
            "fit": tk.StringVar(value=printing.FIT_LABELS[cfg.get("fit")]),
            "margin_mm": tk.StringVar(value=str(cfg.get("margin_mm"))),
            "borderless": tk.BooleanVar(value=cfg.get("borderless")),
            "require_approval": tk.BooleanVar(value=cfg.get("require_approval")),
            "port": tk.StringVar(value=str(cfg.get("port"))),
            "key_required": tk.BooleanVar(value=cfg.get("key_required")),
            "key": tk.StringVar(value=cfg.get("key")),
            "start_with_computer": tk.BooleanVar(value=cfg.get("start_with_computer")),
            "minimize_to_tray": tk.BooleanVar(value=cfg.get("minimize_to_tray")),
            "retention_days": tk.StringVar(value=str(cfg.get("retention_days"))),
        }
        v = self.v
        row = [0]

        def add(label, widget):
            ttk.Label(f, text=label).grid(row=row[0], column=0, sticky="w", pady=3, padx=(0, 10))
            widget.grid(row=row[0], column=1, sticky="ew", pady=3)
            row[0] += 1
            return widget

        printers = ["(system default)"] + list(self.core.printers)
        self.printer_cb = add("Printer", ttk.Combobox(f, textvariable=v["printer"], values=printers, state="readonly", width=44))
        self.printer_cb.bind("<<ComboboxSelected>>", lambda e: self.refresh_papers())
        self.paper_cb = add("Paper size", ttk.Combobox(f, textvariable=v["paper"], state="readonly", width=44))
        self.paper_cb.bind("<<ComboboxSelected>>", lambda e: self.toggle_custom())
        sz = ttk.Frame(f)
        self.cw = ttk.Entry(sz, textvariable=v["custom_w"], width=7)
        self.ch = ttk.Entry(sz, textvariable=v["custom_h"], width=7)
        self.cw.pack(side="left")
        ttk.Label(sz, text=" × ").pack(side="left")
        self.ch.pack(side="left")
        ttk.Label(sz, text=" mm (custom size)").pack(side="left")
        add("", sz)
        add("Orientation", ttk.Checkbutton(f, text="Automatic: rotate 90° when that wastes less paper", variable=v["auto_rotate"]))
        add("Fit mode", ttk.Combobox(f, textvariable=v["fit"], values=list(printing.FIT_LABELS.values()), state="readonly", width=44))
        mg = ttk.Frame(f)
        ttk.Entry(mg, textvariable=v["margin_mm"], width=7).pack(side="left")
        ttk.Label(mg, text=" mm   ").pack(side="left")
        ttk.Checkbutton(mg, text="Borderless (if the printer supports it)", variable=v["borderless"]).pack(side="left")
        add("Margins", mg)
        add("Printing", ttk.Checkbutton(f, text="Approve each job before it prints", variable=v["require_approval"]))
        ttk.Separator(f).grid(row=row[0], column=0, columnspan=2, sticky="ew", pady=6)
        row[0] += 1
        add("Port", ttk.Entry(f, textvariable=v["port"], width=8))
        kf = ttk.Frame(f)
        ttk.Checkbutton(kf, text="Require key", variable=v["key_required"]).grid(row=0, column=0, columnspan=3, sticky="w")
        ttk.Entry(kf, textvariable=v["key"], width=24, font=("TkFixedFont", 11)).grid(row=1, column=0, sticky="w")
        ttk.Button(kf, text="Copy", width=6, command=lambda: app.copy(v["key"].get())).grid(row=1, column=1, padx=4)
        ttk.Button(kf, text="Regenerate", command=self.regen).grid(row=1, column=2)
        add("Print host key", kf)
        ttk.Separator(f).grid(row=row[0], column=0, columnspan=2, sticky="ew", pady=6)
        row[0] += 1
        add("Startup", ttk.Checkbutton(f, text="Start with the computer (minimised)", variable=v["start_with_computer"]))
        add("", ttk.Checkbutton(f, text="Minimise to tray on close", variable=v["minimize_to_tray"]))
        rt = ttk.Frame(f)
        ttk.Entry(rt, textvariable=v["retention_days"], width=5).pack(side="left")
        ttk.Label(rt, text=" days").pack(side="left")
        add("Keep history for", rt)
        add("Network", ttk.Button(f, text="Allow through firewall…", command=self.firewall))

        bb = ttk.Frame(f)
        bb.grid(row=row[0], column=0, columnspan=2, sticky="e", pady=(12, 0))
        ttk.Button(bb, text="Cancel", command=self.destroy).pack(side="right")
        ttk.Button(bb, text="Save", command=self.save).pack(side="right", padx=6)

        self.refresh_papers()
        self.grab_set()
        self.focus_set()

    def current_printer(self):
        p = self.v["printer"].get()
        return "" if p == "(system default)" else p

    def refresh_papers(self):
        names = self.core.paper_choices(self.current_printer() or None)
        self.paper_cb.configure(values=names)
        if self.v["paper"].get() not in names:
            self.v["paper"].set(names[0])
        self.toggle_custom()

    def toggle_custom(self):
        st = "normal" if self.v["paper"].get() == printing.CUSTOM_PAPER else "disabled"
        self.cw.configure(state=st)
        self.ch.configure(state=st)

    def regen(self):
        from .config import new_key
        self.v["key"].set(new_key())

    def firewall(self):
        messagebox.showinfo("Firewall", add_firewall_rules(int(self.v["port"].get() or 5080)), parent=self)

    def save(self):
        v, cfg = self.v, self.core.cfg
        try:
            port = int(v["port"].get())
            assert 1024 <= port <= 65535, "Port must be between 1024 and 65535"
            cw, ch = float(v["custom_w"].get()), float(v["custom_h"].get())
            assert cw >= 20 and ch >= 20, "Custom paper must be at least 20 mm each way"
            margin = float(v["margin_mm"].get())
            assert 0 <= margin <= 50, "Margin must be between 0 and 50 mm"
            days = int(v["retention_days"].get())
            assert days >= 1, "History must be kept for at least 1 day"
            key = v["key"].get().strip()
            assert not (v["key_required"].get() and not key), "Enter a key or untick 'Require key'"
        except (ValueError, AssertionError) as e:
            return messagebox.showerror("Settings", str(e) if isinstance(e, AssertionError) else "Please enter valid numbers.", parent=self)
        fit = next(k for k, t in printing.FIT_LABELS.items() if t == v["fit"].get())
        old_port = cfg.get("port")
        cfg.set(printer=self.current_printer(), paper=v["paper"].get(), custom_w=cw, custom_h=ch,
                auto_rotate=v["auto_rotate"].get(), fit=fit, margin_mm=margin,
                borderless=v["borderless"].get(), require_approval=v["require_approval"].get(),
                port=port, key_required=v["key_required"].get(), key=key,
                start_with_computer=v["start_with_computer"].get(),
                minimize_to_tray=v["minimize_to_tray"].get(), retention_days=days)
        set_autostart(v["start_with_computer"].get())
        if port != old_port:
            if not self.core.net.restart():
                messagebox.showerror("Settings", self.core.net.error, parent=self)
        self.core.refresh_printer()
        self.app.last_header = None
        self.destroy()


def main(argv=None):
    ap = argparse.ArgumentParser(description=TITLE)
    ap.add_argument("--minimized", action="store_true", help="start hidden in the tray")
    ap.add_argument("--mock", action="store_true", help="do not print; write pages to <data>/mock_prints")
    args = ap.parse_args(argv)

    inst = SingleInstance()
    if not inst.acquire():
        return 0                                   # first window was asked to show itself
    core = Core(mock=args.mock)
    core.start()
    app = App(core, minimized=args.minimized)
    inst.on_focus = lambda: app.ui_q.put("show")
    try:
        app.root.mainloop()
    finally:
        core.stop()
    return 0
