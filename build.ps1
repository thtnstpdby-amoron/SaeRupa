<#
.SYNOPSIS
  Builds PhotoboothPrintHost.exe on Windows, installing everything it needs.

.DESCRIPTION
  1. Finds Python 3.10+ with Tk (installs Python 3.12 with winget if missing)
  2. Creates a virtual environment in .venv
  3. Installs the app's dependencies and PyInstaller
  4. Runs the test suite (skip with -SkipTests)
  5. Builds dist\PhotoboothPrintHost.exe (single file, no console window)
  6. Optionally adds the Windows Firewall rules (-AddFirewall, run as Administrator)

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File .\build.ps1
  powershell -ExecutionPolicy Bypass -File .\build.ps1 -SkipTests -Clean
  powershell -ExecutionPolicy Bypass -File .\build.ps1 -AddFirewall     (from an Administrator PowerShell)
#>
param(
    [switch]$SkipTests,     # do not run the unit tests before building
    [switch]$Clean,         # delete .venv, build and dist first
    [switch]$AddFirewall,   # add inbound firewall rules (needs Administrator)
    [int]$Port = 5080,
    [int]$DiscoveryPort = 5081
)

$ErrorActionPreference = "Stop"
Set-Location -Path $PSScriptRoot

function Step($text) { Write-Host ""; Write-Host "==> $text" -ForegroundColor Cyan }
function Fail($text) { Write-Host "ERROR: $text" -ForegroundColor Red; exit 1 }
function Check($what) { if ($LASTEXITCODE -ne 0) { Fail "$what failed (exit code $LASTEXITCODE)" } }

function Refresh-Path {
    $machine = [Environment]::GetEnvironmentVariable("Path", "Machine")
    $user = [Environment]::GetEnvironmentVariable("Path", "User")
    $env:Path = "$machine;$user"
}

# Returns the full path of a usable python.exe (3.10+, with tkinter) or $null.
function Find-Python {
    $probe = "import sys, tkinter; assert sys.version_info >= (3, 10); print(sys.executable)"
    $candidates = @(
        @{ Cmd = "py";      Args = @("-3") },
        @{ Cmd = "python";  Args = @() },
        @{ Cmd = "python3"; Args = @() }
    )
    foreach ($c in $candidates) {
        if (-not (Get-Command $c.Cmd -ErrorAction SilentlyContinue)) { continue }
        try {
            $out = & $c.Cmd @($c.Args) -c $probe 2>$null
            if ($LASTEXITCODE -eq 0 -and $out -and (Test-Path ($out | Select-Object -Last 1))) {
                return ($out | Select-Object -Last 1)
            }
        } catch { }
    }
    # Typical per-user / system install locations (when PATH is not refreshed yet)
    $globs = @("$env:LOCALAPPDATA\Programs\Python\Python3*\python.exe", "$env:ProgramFiles\Python3*\python.exe")
    foreach ($g in $globs) {
        foreach ($p in (Get-ChildItem $g -ErrorAction SilentlyContinue | Sort-Object FullName -Descending)) {
            try {
                & $p.FullName -c $probe 2>$null | Out-Null
                if ($LASTEXITCODE -eq 0) { return $p.FullName }
            } catch { }
        }
    }
    return $null
}

# ---------------------------------------------------------------- clean
if ($Clean) {
    Step "Cleaning previous build output"
    foreach ($d in @(".venv", "build", "dist")) {
        if (Test-Path $d) { Remove-Item -Recurse -Force $d }
    }
    Get-ChildItem -Filter "*.spec" -ErrorAction SilentlyContinue | Remove-Item -Force
}

# ---------------------------------------------------------------- python
Step "Looking for Python 3.10+ (with Tk)"
$python = Find-Python
if (-not $python) {
    Write-Host "Python 3.10+ with Tk was not found. Installing Python 3.12 with winget..." -ForegroundColor Yellow
    if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
        Fail "winget is not available. Install Python 3.12 from https://www.python.org/downloads/ (keep 'tcl/tk' ticked), then run this script again."
    }
    winget install --id Python.Python.3.12 -e --source winget --accept-package-agreements --accept-source-agreements
    Check "winget install"
    Refresh-Path
    $python = Find-Python
    if (-not $python) {
        Fail "Python was installed but is not visible yet. Close this window, open a new PowerShell and run the script again."
    }
}
Write-Host "Using $python"
& $python --version

# ---------------------------------------------------------------- venv
Step "Creating virtual environment (.venv)"
$venvPython = Join-Path $PSScriptRoot ".venv\Scripts\python.exe"
if (-not (Test-Path $venvPython)) {
    & $python -m venv .venv
    Check "venv creation"
}

Step "Installing dependencies"
& $venvPython -m pip install --upgrade pip
Check "pip upgrade"
& $venvPython -m pip install -r requirements.txt
Check "installing requirements.txt"
& $venvPython -m pip install pyinstaller
Check "installing PyInstaller"

# ---------------------------------------------------------------- tests
if (-not $SkipTests) {
    Step "Running tests"
    & $venvPython -m unittest discover -s tests
    Check "tests"
}

# ---------------------------------------------------------------- build
Step "Building dist\PhotoboothPrintHost.exe"
$piArgs = @(
    "-m", "PyInstaller",
    "--noconfirm", "--clean",
    "--noconsole", "--onefile",
    "--name", "PhotoboothPrintHost",
    "--hidden-import", "pystray._win32",
    "--hidden-import", "win32print",
    "--hidden-import", "win32ui",
    "--hidden-import", "win32gui",
    "--hidden-import", "win32con",
    "--hidden-import", "PIL.ImageWin",
    "--hidden-import", "PIL.ImageTk",
    "run.py"
)
& $venvPython @piArgs
Check "PyInstaller"

$exe = Join-Path $PSScriptRoot "dist\PhotoboothPrintHost.exe"
if (-not (Test-Path $exe)) { Fail "The build finished but $exe was not created." }

# ---------------------------------------------------------------- firewall (optional)
if ($AddFirewall) {
    Step "Adding Windows Firewall rules (private networks)"
    $admin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
             ).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    if (-not $admin) {
        Write-Host "Skipped: -AddFirewall needs an Administrator PowerShell. The app also offers to add the rules on first start." -ForegroundColor Yellow
    } else {
        $tcp = "Photobooth Print Host (TCP)"
        $udp = "Photobooth Print Host (UDP discovery)"
        Get-NetFirewallRule -DisplayName $tcp, $udp -ErrorAction SilentlyContinue | Remove-NetFirewallRule
        New-NetFirewallRule -DisplayName $tcp -Direction Inbound -Action Allow -Protocol TCP -LocalPort $Port -Profile Private | Out-Null
        New-NetFirewallRule -DisplayName $udp -Direction Inbound -Action Allow -Protocol UDP -LocalPort $DiscoveryPort -Profile Private | Out-Null
        Write-Host "Allowed inbound TCP $Port and UDP $DiscoveryPort on Private networks."
    }
}

# ---------------------------------------------------------------- done
$size = [math]::Round((Get-Item $exe).Length / 1MB, 1)
Write-Host ""
Write-Host "Done. $exe ($size MB)" -ForegroundColor Green
Write-Host "Copy that single file to the event laptop and run it. Set the Wi-Fi network to 'Private' in Windows."
