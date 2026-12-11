# Photobooth Print Host

Receives framed JPEGs from the photobooth tablet over the LAN and prints them silently.
Implements `Photobooth Print Host Specification.docx`: HTTP on TCP 5080, UDP discovery on 5081,
optional bearer key, durable FIFO queue, tray app.

## Run

    pip install -r requirements.txt
    python run.py              # add --minimized to start in the tray

Windows needs Python 3.10+ with Tk (included in the python.org installer). On Linux install
`python3-tk` and CUPS. macOS: `brew install python-tk`.

On first start the app generates a **key**, shows every LAN address (copy buttons), and on Windows offers to
add the firewall rules (TCP 5080 and UDP 5081, private networks). The Wi-Fi network must be marked
**Private** in Windows. Type the address (and key) into the tablet, or use "Find print host on this Wi-Fi".

Build a single exe (Windows): run `build.ps1`. It installs Python 3.12 via winget if needed, creates `.venv`,
installs all dependencies, runs the tests and writes `dist\PhotoboothPrintHost.exe`.

    powershell -ExecutionPolicy Bypass -File .\build.ps1
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -SkipTests -Clean
    powershell -ExecutionPolicy Bypass -File .\build.ps1 -AddFirewall     # from an Administrator PowerShell

## Where things are

| What | Where |
| --- | --- |
| Settings, jobs, photos, log | `%APPDATA%\PhotoboothPrintHost` (Windows), `~/Library/Application Support/PhotoboothPrintHost` (macOS), `~/.local/share/photobooth-print-host` (Linux) |
| Network (HTTP, UDP discovery, auth, hardening) | `printhost/net.py` |
| Durable queue | `printhost/store.py` |
| Page layout (fit/fill/rotate) and printer backends | `printhost/printing.py` |
| UI | `printhost/app.py` |

## How printing works

- **Windows:** GDI through pywin32 with an explicit DEVMODE (chosen printer, matching paper form or custom size,
  best resolution). No dialog. Copies are N pages in one spool job. Printer offline / out of paper / paused is
  detected before sending and the job is marked *Failed* with the reason, ready for Retry.
- **macOS / Linux:** the page is rendered to a PDF at exact paper size and sent with `lp`.
- The image is always scaled with Lanczos, aspect ratio preserved. *Fit* (default) never crops; *Fill* crops.
  Automatic rotation picks the orientation that wastes the least paper.

## Test without the tablet

    python -m unittest discover -s tests -v     # 19 checks of spec sections 4, 5, 7, 9 using a mock printer
    python run.py --mock                        # run the whole app without printing (pages go to mock_prints/)

    curl -i http://<ip>:5080/api/v1/health
    curl -i -X POST http://<ip>:5080/api/v1/print -H "Content-Type: image/jpeg" -H "X-Copies: 2" \
         -H "X-Session: 0123456789abcdef0123456789abcdef" -H "Authorization: Bearer <key>" --data-binary @photo.jpg

## Notes

- Never forward the port on your router. Non-private source addresses get 403.
- The status codes follow the spec: 200/400/401/403/413/415/503, never 409.
- Not verified here: real printers (Windows GDI and CUPS paths) and the Tk window, because the build sandbox had
  no printer or display. Run "Test print" on the event laptop once and adjust margins/borderless if needed.
