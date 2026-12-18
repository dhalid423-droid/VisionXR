# VisionXR — phone launcher (one command)
#
# Serves the web UI on your Wi-Fi and opens an HTTPS tunnel so the phone gets
# camera + motion sensors (they need a secure context). Prints a QR code that
# opens the app on the phone.
#
# Usage:
#   .\run-phone.ps1              # build web UI, start host, tunnel + QR
#   .\run-phone.ps1 -NoTunnel    # LAN only (browser will warn: no camera/gyro)
#   .\run-phone.ps1 -SkipBuild   # do not rebuild web-ui
#   .\run-phone.ps1 -NoQr        # do not print the QR code
#
# Tunnels tried in order: cloudflared quick tunnel, then localhost.run (ssh).
# If both fail (offline / rate-limited), the LAN URL is still printed.

param(
  [int]$Port = 18765,
  [switch]$NoTunnel,
  [switch]$SkipBuild,
  [switch]$NoQr,
  # Optional pairing token: when set, the host requires it (header
  # x-visionxr-token) for /api/* — use when exposing via a public tunnel.
  # On the phone append ?castToken=<token> to the URL once; the app stores it.
  [string]$CastToken = ''
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$WebDir = Join-Path $Root 'web-ui'
$DistDir = Join-Path $WebDir 'dist'
$HostExe = Join-Path $Root 'services\host-rust\target\release\visionxr-host.exe'

function Read-Shared([string]$Path) {
  if (-not (Test-Path -LiteralPath $Path)) { return '' }
  try {
    $fs = [System.IO.File]::Open($Path, 'Open', 'Read', 'ReadWrite')
    try {
      $sr = New-Object System.IO.StreamReader($fs)
      $txt = $sr.ReadToEnd()
      $sr.Dispose()
      return $txt
    } finally {
      $fs.Dispose()
    }
  } catch {
    return ''
  }
}

function Test-Health([string]$Url, [int]$TimeoutSec = 4) {
  try {
    # Header skips localtunnel's browser reminder page for these checks.
    $r = Invoke-WebRequest -UseBasicParsing -Headers @{ 'bypass-tunnel-reminder' = 'true' } "$($Url.TrimEnd('/'))/healthz" -TimeoutSec $TimeoutSec
    return ($r.StatusCode -eq 200)
  } catch {
    return $false
  }
}

# Checks the app page itself (not just /healthz): catches a host started with a
# wrong/missing web root, which answers /healthz but 404s every page.
function Test-App([string]$Url, [int]$TimeoutSec = 5) {
  try {
    $r = Invoke-WebRequest -UseBasicParsing -Headers @{ 'bypass-tunnel-reminder' = 'true' } "$($Url.TrimEnd('/'))/" -TimeoutSec $TimeoutSec
    return ($r.StatusCode -eq 200 -and $r.Content -match 'id="go"')
  } catch {
    return $false
  }
}

function Show-Qr([string]$Text) {
  if ($NoQr) { return }
  $py = Get-Command python -ErrorAction SilentlyContinue
  if (-not $py) {
    Write-Host '(python not found - open the URL above on the phone manually)' -ForegroundColor DarkGray
    return
  }
  $script = @'
import sys, qrcode
url = sys.argv[1]
qr = qrcode.QRCode(border=1)
qr.add_data(url)
qr.make(fit=True)
# 2-char ANSI blocks: black background = dark module, white = light module.
# Pure spaces, so no Unicode/encoding issues in any Windows console.
dark = "\x1b[40m  "
light = "\x1b[47m  "
reset = "\x1b[0m"
for row in qr.get_matrix():
    sys.stdout.write("".join(dark if c else light for c in row) + reset + "\n")
sys.stdout.flush()
try:
    img = qr.make_image(fill_color="black", back_color="white")
    out = sys.argv[2]
    img.save(out)
    print("QR image saved: " + out)
except Exception:
    pass
'@
  $tmpPy = Join-Path $env:TEMP 'visionxr-qr.py'
  $tmpPng = Join-Path $env:TEMP 'visionxr-phone-qr.png'
  Set-Content -LiteralPath $tmpPy -Value $script -Encoding ASCII
  $oldEnc = $env:PYTHONIOENCODING
  $env:PYTHONIOENCODING = 'utf-8'
  try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
  & python $tmpPy $Text $tmpPng
  $env:PYTHONIOENCODING = $oldEnc
}

# ---------------------------------------------------------------- 1) build UI
if (-not $SkipBuild) {
  $npm = Get-Command npm.cmd -ErrorAction SilentlyContinue
  if (-not $npm) { $npm = Get-Command npm -ErrorAction SilentlyContinue }
  if ($npm) {
    Write-Host '[1/3] Building web UI...' -ForegroundColor Cyan
    Push-Location $WebDir
    try { & $npm.Source run build | Out-Host } finally { Pop-Location }
    if ($LASTEXITCODE -ne 0) { throw 'web-ui build failed' }
  } elseif (-not (Test-Path (Join-Path $DistDir 'index.html'))) {
    throw "npm not found and web-ui/dist is missing. Install Node.js or build web-ui first."
  }
} elseif (-not (Test-Path (Join-Path $DistDir 'index.html'))) {
  throw "web-ui/dist is missing - run without -SkipBuild"
}

# --------------------------------------------------------------- 2) host
if (-not (Test-Path -LiteralPath $HostExe)) {
  Write-Host "Host binary not found: $HostExe" -ForegroundColor Red
  Write-Host 'Build it once with:' -ForegroundColor Yellow
  Write-Host '  cmd /c """C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat"" >nul 2>&1 && cargo build --release --manifest-path services/host-rust/Cargo.toml"'
  exit 1
}

$localUrl = "http://127.0.0.1:$Port/"
$hostProc = $null
$reuseHost = $false
if (Test-Health $localUrl 3) {
  # A host bound only to 127.0.0.1 makes the Wi-Fi URL refuse connections,
  # and a host with a bad web root 404s the app. Ours is stateless, so
  # restart it on 0.0.0.0 when either check fails.
  $listen = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
  $lanBound = [bool]($listen | Where-Object { $_.LocalAddress -in @('0.0.0.0', '::') })
  if ($lanBound -and (Test-App $localUrl 6) -and -not $CastToken) {
    $reuseHost = $true
    Write-Host "[2/3] Host already running on 0.0.0.0:$Port" -ForegroundColor Green
  } else {
    $ownerPid = ($listen | Select-Object -First 1).OwningProcess
    $ownerProc = if ($ownerPid) { Get-Process -Id $ownerPid -ErrorAction SilentlyContinue } else { $null }
    if ($ownerProc -and $ownerProc.ProcessName -eq 'visionxr-host') {
      Write-Host "[2/3] Restarting host on 0.0.0.0:$Port (old one was localhost-only, served no UI, or a cast token was requested)..." -ForegroundColor Cyan
      Stop-Process -Id $ownerProc.Id -Force -ErrorAction SilentlyContinue
      for ($i = 0; $i -lt 24 -and (Test-Health $localUrl 1); $i++) { Start-Sleep -Milliseconds 250 }
    }
  }
}
if (-not $reuseHost -and -not (Test-Health $localUrl 2)) {
  Write-Host "[2/3] Starting VisionXR host on 0.0.0.0:$Port ..." -ForegroundColor Cyan
  # No --root here: Start-Process joins arguments with spaces, so a root path
  # containing spaces ("...\AI studio\...") gets split. WorkingDirectory
  # makes the host pick <cwd>\web-ui\dist as its default root.
  $hostArgs = @('--host', '0.0.0.0', '--port', "$Port")
  if ($CastToken) { $hostArgs += @('--token', $CastToken) }
  $hostProc = Start-Process -FilePath $HostExe `
    -ArgumentList $hostArgs `
    -WorkingDirectory $Root -WindowStyle Hidden -PassThru
  $ok = $false
  for ($i = 0; $i -lt 30; $i++) {
    Start-Sleep -Milliseconds 300
    if (Test-Health $localUrl 2) { $ok = $true; break }
    if ($hostProc.HasExited) { break }
  }
  if (-not $ok) { throw "Host did not start on port $Port" }
  Write-Host "      Host ready (PID $($hostProc.Id))" -ForegroundColor Green
  if ($CastToken) {
    Write-Host "      Cast token ON: phone-e URL-er seshe ?castToken=<token> jog korun (ekbar), /api/* lock thakbe." -ForegroundColor Yellow
  }
}
if (-not (Test-App $localUrl 6)) {
  throw "Host answers /healthz but does not serve the web UI at $localUrl (web-ui/dist missing or wrong root)"
}

# LAN address (for the same Wi-Fi backup / demo)
$lanIps = @()
try {
  $lanIps = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
    Where-Object { $_.IPAddress -match '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[01])\.)' } |
    Sort-Object { if ($_.InterfaceAlias -match 'Wi-?Fi|WLAN|Wireless') { 0 } else { 1 } } |
    Select-Object -ExpandProperty IPAddress -Unique
} catch { }
$lanUrl = if ($lanIps.Count -gt 0) { "http://$($lanIps[0]):$Port/" } else { $null }

# --------------------------------------------------------------- 3) tunnel
$publicUrl = $null
$tunnelProc = $null
$tunnelKind = $null

if (-not $NoTunnel) {
  Write-Host '[3/3] Opening HTTPS tunnel...' -ForegroundColor Cyan

  # --- localtunnel (installed `lt` package): fast and reliable here. The
  #     phone browser gets a one-time loca.lt "Tunnel website ahead!" page;
  #     entering the shown laptop public IP sets a cookie and opens the app.
  $node = Get-Command node -ErrorAction SilentlyContinue
  $ltJs = Join-Path $env:APPDATA 'npm\node_modules\localtunnel\bin\lt.js'
  if ($node -and (Test-Path -LiteralPath $ltJs)) {
    $ltOut = Join-Path $env:TEMP "visionxr-lt-$Port.log"
    $ltErr = "$ltOut.err"
    Remove-Item -LiteralPath $ltOut, $ltErr -ErrorAction SilentlyContinue
    $p = Start-Process -FilePath $node.Source -ArgumentList "`"$ltJs`"", '--port', "$Port" `
      -RedirectStandardOutput $ltOut -RedirectStandardError $ltErr -WindowStyle Hidden -PassThru
    $candidate = $null
    for ($i = 0; $i -lt 25; $i++) {
      Start-Sleep -Seconds 1
      $txt = (Read-Shared $ltOut) + (Read-Shared $ltErr)
      $m = [regex]::Match($txt, 'https://[a-z0-9-]+\.loca\.lt')
      if ($m.Success) { $candidate = $m.Value; break }
      if ($p.HasExited) { break }
    }
    if ($candidate) {
      for ($j = 0; $j -lt 5; $j++) {
        Start-Sleep -Seconds 2
        if ($p.HasExited) { break }
        if ((Test-Health $candidate 8) -and (Test-App $candidate 10)) {
          $publicUrl = $candidate
          $tunnelProc = $p
          $tunnelKind = 'localtunnel'
          break
        }
      }
    }
    if (-not $publicUrl -and -not $p.HasExited) {
      Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue
    }
  }

  # --- cloudflared quick tunnel (second choice: needs trycloudflare DNS)
  $cf = $null
  $cfCmd = Get-Command cloudflared -ErrorAction SilentlyContinue
  if ($cfCmd) { $cf = $cfCmd.Source }
  elseif (Test-Path 'C:\Program Files (x86)\cloudflared\cloudflared.exe') {
    $cf = 'C:\Program Files (x86)\cloudflared\cloudflared.exe'
  }
  if ($cf -and -not $publicUrl) {
    for ($attempt = 1; $attempt -le 1 -and -not $publicUrl; $attempt++) {
      $errLog = Join-Path $env:TEMP "visionxr-tunnel-$Port-$attempt.err.log"
      $outLog = Join-Path $env:TEMP "visionxr-tunnel-$Port-$attempt.out.log"
      Remove-Item -LiteralPath $errLog, $outLog -ErrorAction SilentlyContinue
      $p = Start-Process -FilePath $cf `
        -ArgumentList 'tunnel', '--url', "http://127.0.0.1:$Port", '--no-autoupdate' `
        -RedirectStandardError $errLog -RedirectStandardOutput $outLog -WindowStyle Hidden -PassThru
      $candidate = $null
      for ($i = 0; $i -lt 26; $i++) {
        Start-Sleep -Seconds 1
        $txt = (Read-Shared $errLog) + (Read-Shared $outLog)
        $m = [regex]::Match($txt, 'https://[a-z0-9-]+\.trycloudflare\.com')
        if ($m.Success) { $candidate = $m.Value; break }
        if ($p.HasExited) { break }
      }
      if ($candidate) {
        Write-Host "      Tunnel allocated, waiting for DNS/health: $candidate" -ForegroundColor DarkGray
        # New trycloudflare hostnames normally resolve within 10-25 s.
        for ($j = 0; $j -lt 12; $j++) {
          Start-Sleep -Seconds 2
          if ($p.HasExited) { break }
          if ((Test-Health $candidate 5) -and (Test-App $candidate 7)) {
            $publicUrl = $candidate
            $tunnelProc = $p
            $tunnelKind = 'cloudflared'
            break
          }
        }
      }
      if (-not $publicUrl -and -not $p.HasExited) {
        Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue
      }
      if ($publicUrl) { break }
      Start-Sleep -Seconds 2
    }
  }

  # --- localhost.run over ssh (fallback)
  if (-not $publicUrl) {
    $sshCmd = Get-Command ssh -ErrorAction SilentlyContinue
    if ($sshCmd) {
      $outLog = Join-Path $env:TEMP "visionxr-lhr-$Port.log"
      $errLog = "$outLog.err"
      Remove-Item -LiteralPath $outLog, $errLog -ErrorAction SilentlyContinue
      $p = Start-Process -FilePath $sshCmd.Source `
        -ArgumentList '-T', '-o', 'StrictHostKeyChecking=no', '-o', 'UserKnownHostsFile=NUL', `
          '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=10', '-o', 'ServerAliveInterval=20', `
          '-R', "80:127.0.0.1:$Port", 'nokey@localhost.run' `
        -RedirectStandardOutput $outLog -RedirectStandardError $errLog -WindowStyle Hidden -PassThru
      $candidate = $null
      for ($i = 0; $i -lt 26; $i++) {
        Start-Sleep -Seconds 1
        $txt = (Read-Shared $outLog) + (Read-Shared $errLog)
        $m = [regex]::Match($txt, '([a-z0-9-]+\.(?:app\.)?lhr\.life)')
        if ($m.Success) { $candidate = "https://$($m.Groups[1].Value)"; break }
        if ($p.HasExited) { break }
      }
      if ($candidate) {
        for ($j = 0; $j -lt 6; $j++) {
          Start-Sleep -Seconds 3
          if ($p.HasExited) { break }
          if ((Test-Health $candidate 8) -and (Test-App $candidate 12)) {
            $publicUrl = $candidate
            $tunnelProc = $p
            $tunnelKind = 'localhost.run'
            break
          }
        }
      }
      if (-not $tunnelProc -and -not $p.HasExited) {
        Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue
      }
    }
  }

  if (-not $publicUrl) {
    Write-Host 'Could not open an HTTPS tunnel right now (network / tunnel service).' -ForegroundColor Yellow
    Write-Host 'Try again in a minute, or use the LAN URL (camera/gyro need HTTPS).' -ForegroundColor Yellow
  }
}

# ------------------------------------------------------------------ banner
Write-Host ''
Write-Host '==================== VisionXR - PHONE ====================' -ForegroundColor Cyan
Write-Host "Laptop : $localUrl"
if ($lanUrl) {
  if ((Test-Health $lanUrl 3) -and (Test-App $lanUrl 5)) {
    Write-Host "Wi-Fi  : $lanUrl  (HTTP - UI only; camera/gyro need HTTPS)"
  } else {
    Write-Host "Wi-Fi  : $lanUrl  (not reachable - Windows Firewall may block visionxr-host.exe)"
  }
}
if ($publicUrl) {
  try { Set-Content -LiteralPath (Join-Path $env:TEMP 'visionxr-phone-url.txt') -Value $publicUrl } catch { }
  Write-Host "PHONE  : $publicUrl" -ForegroundColor Green
  if ($tunnelKind) { Write-Host "Tunnel : $tunnelKind" -ForegroundColor DarkGray }
  if ($tunnelKind -eq 'localtunnel') {
    $ltPass = $null
    try { $ltPass = (Invoke-WebRequest -UseBasicParsing 'https://loca.lt/mytunnelpassword' -TimeoutSec 8).Content.Trim() } catch { }
    Write-Host ''
    Write-Host 'Phone-e prothom page "Tunnel website ahead!" ashbe: page-e dekhano IP ta box e likhe Continue chapun.' -ForegroundColor Yellow
    if ($ltPass) { Write-Host "Tunnel password (laptop-er public IP): $ltPass" -ForegroundColor Yellow }
  }
  Write-Host ''
  Write-Host 'Scan this QR with the phone camera:' -ForegroundColor Green
  Show-Qr $publicUrl
} else {
  Write-Host ''
  Write-Host 'No HTTPS tunnel active. On the laptop test with: ?demo=1' -ForegroundColor Yellow
}
Write-Host ''
Write-Host 'Phone tips: Start -> allow camera + motion -> app khollei 360° ring-e. + Open diye jekono kichu khulun.' -ForegroundColor DarkGray
Write-Host 'Press Ctrl+C to stop.' -ForegroundColor DarkGray

try {
  while ($true) {
    Start-Sleep -Seconds 1
    if ($tunnelProc -and $tunnelProc.HasExited) {
      Write-Host 'Tunnel process exited.' -ForegroundColor Yellow
      break
    }
    if ($hostProc -and $hostProc.HasExited) {
      Write-Host 'Host process exited.' -ForegroundColor Yellow
      break
    }
  }
} finally {
  if ($tunnelProc -and -not $tunnelProc.HasExited) {
    Stop-Process -Id $tunnelProc.Id -Force -ErrorAction SilentlyContinue
  }
  if ($hostProc -and -not $hostProc.HasExited) {
    Stop-Process -Id $hostProc.Id -Force -ErrorAction SilentlyContinue
  }
}
