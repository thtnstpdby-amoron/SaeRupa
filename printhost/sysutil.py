"""OS helpers: LAN addresses, single instance, autostart, firewall, opening files."""
import os
import socket
import subprocess
import sys
import threading
from pathlib import Path

from .config import APP_NAME, log

INSTANCE_PORT = int(os.environ.get("PHOTOBOOTH_INSTANCE_PORT", "50817"))


def lan_ips():
    ips = []
    try:
        import psutil
        for addrs in psutil.net_if_addrs().values():
            for a in addrs:
                if a.family == socket.AF_INET and not a.address.startswith(("127.", "169.254.")):
                    ips.append(a.address)
    except Exception:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))        # no packet is sent
        ips.append(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for ai in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.append(ai[4][0])
    except OSError:
        pass
    seen, out = set(), []
    for ip in ips:
        if ip not in seen and not ip.startswith(("127.", "0.")):
            seen.add(ip)
            out.append(ip)
    return out


class SingleInstance:
    """Only one running copy; a second launch asks the first to show its window."""

    def __init__(self):
        self.sock = None
        self.on_focus = None

    def acquire(self) -> bool:
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            s.bind(("127.0.0.1", INSTANCE_PORT))
            s.listen(2)
        except OSError:
            s.close()
            try:
                c = socket.create_connection(("127.0.0.1", INSTANCE_PORT), timeout=2)
                c.sendall(b"FOCUS\n")
                c.close()
            except OSError:
                pass
            return False
        self.sock = s
        threading.Thread(target=self._serve, daemon=True, name="instance").start()
        return True

    def _serve(self):
        while True:
            try:
                c, _ = self.sock.accept()
            except OSError:
                return
            try:
                c.settimeout(1)
                if c.recv(16).startswith(b"FOCUS") and self.on_focus:
                    self.on_focus()
            except OSError:
                pass
            finally:
                c.close()


def _launch_args(minimized=True):
    if getattr(sys, "frozen", False):
        args = [sys.executable]
    else:
        exe = sys.executable
        if os.name == "nt" and exe.lower().endswith("python.exe"):
            exe = exe[:-10] + "pythonw.exe"
        args = [exe, str(Path(sys.argv[0]).resolve())]
    return args + (["--minimized"] if minimized else [])


def set_autostart(enabled: bool):
    try:
        if os.name == "nt":
            import winreg
            k = winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                               r"Software\Microsoft\Windows\CurrentVersion\Run", 0, winreg.KEY_SET_VALUE)
            if enabled:
                winreg.SetValueEx(k, APP_NAME, 0, winreg.REG_SZ, subprocess.list2cmdline(_launch_args()))
            else:
                try:
                    winreg.DeleteValue(k, APP_NAME)
                except FileNotFoundError:
                    pass
            winreg.CloseKey(k)
        elif sys.platform == "darwin":
            plist = Path.home() / "Library/LaunchAgents/com.photobooth.printhost.plist"
            if enabled:
                items = "".join(f"<string>{a}</string>" for a in _launch_args())
                plist.write_text('<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>'
                                 '<key>Label</key><string>com.photobooth.printhost</string>'
                                 f'<key>ProgramArguments</key><array>{items}</array>'
                                 '<key>RunAtLoad</key><true/></dict></plist>')
            else:
                plist.unlink(missing_ok=True)
        else:
            f = Path.home() / ".config/autostart/photobooth-print-host.desktop"
            if enabled:
                f.parent.mkdir(parents=True, exist_ok=True)
                f.write_text("[Desktop Entry]\nType=Application\nName=Photobooth Print Host\n"
                             f"Exec={subprocess.list2cmdline(_launch_args())}\n")
            else:
                f.unlink(missing_ok=True)
        return True
    except Exception:
        log.exception("autostart change failed")
        return False


def add_firewall_rules(port: int, discovery_port: int = 5081) -> str:
    """Windows: open TCP/UDP inbound on private networks (asks for admin rights)."""
    if os.name != "nt":
        return (f"Allow inbound TCP {port} and UDP {discovery_port} on your LAN, e.g. "
                f"'sudo ufw allow from 192.168.0.0/16 to any port {port} proto tcp' and the same "
                f"for UDP {discovery_port}. macOS asks on first run.")
    import ctypes
    n1, n2 = "Photobooth Print Host (TCP)", "Photobooth Print Host (UDP discovery)"
    cmds = [
        f'netsh advfirewall firewall delete rule name="{n1}"',
        f'netsh advfirewall firewall delete rule name="{n2}"',
        f'netsh advfirewall firewall add rule name="{n1}" dir=in action=allow protocol=TCP localport={port} profile=private',
        f'netsh advfirewall firewall add rule name="{n2}" dir=in action=allow protocol=UDP localport={discovery_port} profile=private',
    ]
    rc = ctypes.windll.shell32.ShellExecuteW(None, "runas", "cmd.exe", "/c " + " & ".join(cmds), None, 0)
    return ("Firewall rules requested (accept the administrator prompt). "
            "The Wi-Fi network must be set to 'Private' in Windows." if rc > 32
            else "Firewall change was cancelled or failed.")


def open_path(path):
    try:
        if os.name == "nt":
            os.startfile(str(path))                     # noqa: S606
        elif sys.platform == "darwin":
            subprocess.Popen(["open", str(path)])
        else:
            subprocess.Popen(["xdg-open", str(path)])
    except Exception:
        log.exception("could not open %s", path)
