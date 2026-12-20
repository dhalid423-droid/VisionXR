# VisionXR — multi-language rewrite

A rewrite of the original single-file web app
(phone mixed-reality in the browser — camera passthrough, MediaPipe hand
tracking, floating YouTube/browser/Spotify/stocks screens, 3D objects,
air-draw, pop game, PS5 cast) split by language strength:

| Language | Role in V2 | Why | Location |
|---|---|---|---|
| **C++** | Computer Vision, image processing | High performance | `native/cv-cpp/` |
| **Rust** | Laptop host, networking, system engine | Low memory, high performance | `services/host-rust/` |
| **Kotlin** | Android camera, sensors, ARCore | Native Android access | `apps/android-kotlin/` |
| **TypeScript** | UI, spatial windows, application logic | Fast development | `web-ui/` |

Shared contracts live in
[`protocol/README.md`](protocol/README.md).

```
Android app (Kotlin)                          Browser UI (TypeScript)
 Camera2 frames ─► MediaPipe landmarks        camera + MediaPipe.js landmarks
 SensorManager / ARCore pose                  DeviceOrientation pose
        │                                            │
        ├─► JNI ─► C++ CV core                       ├─► gestures.ts (same thresholds)
        │     (grayscale/blur/Sobel/                 ├─► Three.js CSS3D panels,
        │      gesture classify)                     │   YouTube/weather/clock/…
        └─► HTTP POST /api/hand ─┐                   └─► HTTP /api/cast/signal (poll)
                                 ▼
                    Rust host (laptop): static web server,
                    gesture API, cast signalling relay
                                 ▲
                    cast.html (laptop): getDisplayMedia ──WebRTC──► phone panel
```

## Verification Status Matrix

Status tags used strictly: **IMPLEMENTED** · **BUILD VERIFIED** · **AUTOMATED TEST VERIFIED** · **DEVICE VERIFIED** · **PARTIALLY IMPLEMENTED** · **NOT SUPPORTED**.

| Component | Status | Evidence / Notes |
|---|---|---|
| Rust host (`services/host-rust`) | AUTOMATED TEST VERIFIED + BUILD VERIFIED | `cargo fmt --check`, `cargo clippy -- -D warnings`, 12 unit tests, `cargo build --release` passed (includes loopback-only `/api/browser/*` endpoints) |
| Rust desktop browser (`apps/browser-rust`, `wry` 0.58 + `tao` 0.38) | IMPLEMENTED (build verified locally on Windows) | Open-source dual-WebView shell using system WebView2 (Chromium) with zero IPC on content pages, strict `http`/`https` filtering, HTTPS badge, DevTools, and optional `servo.exe` handoff |
| C++ CV core (`native/cv-cpp`) | AUTOMATED TEST VERIFIED + BUILD VERIFIED | MSVC 19.44 CMake Release build + `ctest` passed (including overflow/NaN/bounds guards) |
| TypeScript spatial UI (`web-ui`) | AUTOMATED TEST VERIFIED + BUILD VERIFIED | `tsc`, 43 `node --test` unit tests, `npm run build` passed; start screen visually inspected via headless Chrome |
| Kotlin pure logic (`BrowserPureUtils`, `SpatialWindowRegistry`, `GestureMath`, `PoseMath`, `HostClient`) | AUTOMATED TEST VERIFIED | Compiled & passed under Kotlin 2.2.10 (`ALL KOTLIN PURE TESTS PASSED`), including window IDs 0/1/5/20 + unique popups |
| Android GeckoView app (`apps/android-kotlin`, GeckoView `145.0.20251124145406`) | IMPLEMENTED (Android SDK/APK build runs in CI) | SDK platforms/NDK/`adb` are not installed on this machine; CI workflow (`.github/workflows/ci.yml`) compiles `:app:assembleDebug` and uploads `visionxr-debug-apk` |
| Spatial GeckoView overlays | PARTIALLY IMPLEMENTED | Live hardware-accelerated axis-aligned 2D overlays synced to projected CSS3D rects (no CSS3D perspective skew; hidden edge-on; no screenshot substitution) |
| ARCore 6DoF world anchors | PARTIALLY IMPLEMENTED | Availability check, session config, pause/resume/close, `updateFrame()` skeleton implemented; full `GLSurfaceView` render loop requires ARCore hardware testing |
| On-device runtime (Google, YouTube, GitHub, Wikipedia, Docs, WebGL, WebRTC, DRM) | NOT YET DEVICE VERIFIED | Requires physical Android device (`adb` unavailable locally); Widevine DRM for Netflix/Prime is **NOT SUPPORTED / NOT CLAIMED** until verified on hardware |
| Desktop Firefox-only WebExtensions | PARTIALLY IMPLEMENTED | Only Mozilla-signed, GeckoView-compatible `.xpi` packages installed over HTTPS are supported |
| Standalone web iframe bypass (X-Frame-Options/CSP/CORS) | NOT SUPPORTED | By security design — sites blocking framing show external-open (`↗`) fallback; Android GeckoView loads them directly |
| PS5 cast relay | AUTOMATED TEST VERIFIED (relay) / PARTIALLY IMPLEMENTED (E2E) | Single-session latest-wins HTTP JSON relay; end-to-end WebRTC needs two devices |

## Liquid Glass Design System & Animation Engine

- **Visual language (`web-ui/styles.css`)**: Original macOS Liquid Glass / visionOS-inspired neutral smoked/frosted surfaces, subtle top/bottom specular highlights, adaptive contrast, Dark / Light / Automatic theme modes, and 6 accent palettes (`blue`, `silver`, `indigo`, `emerald`, `amber`, `rose`).
- **CSS3D compositing safety**: `.panel` elements inside `#world` deliberately avoid `backdrop-filter` (prevents 3D flattening/corruption in WebKit/Blink) and use layered optical gradients + inner specular rims + depth shadows instead. Flat 2D HUD chrome (status pill, dock, sheets, compass, toast) uses real `backdrop-filter` and disables it automatically under `.perf-saver` and small viewports.
- **Animation engine (`web-ui/src/animations.ts`)**: Semi-implicit Euler spring solver with clamped `dt`, shared presets (`windowOpen`, `windowClose`, `windowFocus`, `windowSnap`, `sheet`, `dock`, `gesturePulse`, `environment`), `transform`/`opacity`-only Web Animations, and full support for OS `prefers-reduced-motion` plus the in-app Motion toggle.
- **Spatial OS UI**: Centered floating glass Dock (Apps, Browser, Windows Overview, Alerts, Snapshot, Camera, Sound, Controls), 13-app Launcher (Browser, YouTube, Music, Gallery, Files & Downloads, Notes, Calculator, Weather, Maps, Clock, 3D Viewer, Developer Workspace, Settings), Control Center (brightness, volume, theme, accent, environment, performance profile, reduced motion, sensors), Notification Center, and Window Overview.
- **Android Browser (`GeckoBrowserActivity` & `SpatialBrowserHost`)**: Pinned `org.mozilla.geckoview:geckoview:145.0.20251124145406` (newest release line compatible with Kotlin `2.2.10` / `kotlin-stdlib:2.2.20`; GeckoView `148+` pulls `kotlin-stdlib:2.3+`). Features `SpatialWindowRegistry` (fixing positive window ID preservation), `BrowserPureUtils` (Google default search, strict origin checking, filename sanitization & deduplication), bounded 2-thread `BrowserDownloadManager` with progress/cancel/open/share/notifications, `StorageController.clearData` (verified present in GeckoView 145), FIFO runtime permission queue, live desktop/mobile UA+viewport switching, HTTPS security badges, autocomplete suggestions, tab groups, and Extension metadata/permission inspection.

## Feature status (honest matrix)

Legend: ✅ implemented + tested here · 🟡 implemented, not device-tested ·
▦ simplified vs original · ○ interface/stub only

| Feature (original) | C++ | Rust | Kotlin | TypeScript |
|---|---|---|---|---|
| Camera passthrough | | | 🟡 Camera2 preview + YUV frames | ✅ getUserMedia |
| Orientation pose | | | 🟡 SensorManager rotation-vector | ✅ DeviceOrientation |
| ARCore pose | | | ○ availability + session skeleton; GL frame loop TODO | — |
| Hand landmarks | | | 🟡 MediaPipe Tasks Android | ✅ MediaPipe.js (GPU→CPU) |
| Gesture classification (pinch/point/palm/fist, dwell) | ✅ | ✅ | ✅ pure-tested | ✅ |
| Image ops (gray/blur/Sobel/motion) | ✅ | | 🟡 via JNI `nativeGrayscale` | |
| Floating panels: YouTube, browser, stocks, Spotify, keyboard, clock, weather, info | | | | ✅ (Spotify: plain embed iframe ▦) |
| 3D objects (planet/rocket/knot/crystal/donut) | | | | ✅ Three.js |
| Air draw | | | | ▦ screen-space strokes (original: 3D/panel-local) |
| Pop game (60 s) | | | | ▦ screen-space balloons (original: WebGL 3D) |
| Palm app-ring (Weather, Time, Browser) | | | | ✅ |
| **360° VR display** (world-anchored ring, phone gyro look-around) | | | | ✅ WebGL procedural 360° sky: Aurora / Sunset / Deep space / Studio + camera passthrough |
| **Open anything** floating 360° windows (URL/search, nav history, resize, minimize, touch mode, persisted) | | | | ✅ external sites that refuse iframes fall back to ↗ tab (Flash/Puter proxy removed for security) |
| **360° compass HUD + environment picker + fullscreen/wake lock** | | | | ✅ |
| **Phone launcher** (`run-phone.ps1`: host + HTTPS tunnel + QR) | | | | ✅ localtunnel → cloudflared → localhost.run fallback → LAN URL |
| Touch drag / double-tap focus / flat touch mode | | | | ✅ |
| Snapshot + share | | | | ✅ |
| Layout persistence (localStorage) | | | | ✅ `visionxr-layout-v2` |
| Space world (stars) | | | | ✅ yaw/pitch projection |
| PS5 cast | | ✅ signalling relay | | 🟡 WebRTC both sides; needs real PS5 + two devices |
| Host health/status API | | ✅ | 🟡 client | |

## Build & run

### C++ (`native/cv-cpp/`) — needs a C++17 compiler (MSVC or GCC/Clang)

```powershell
cmake -S native/cv-cpp -B native/cv-cpp/build -G "Visual Studio 17 2022" -A x64
cmake --build native/cv-cpp/build --config Release
ctest --test-dir native/cv-cpp/build -C Release --output-on-failure
native\cv-cpp\build\Release\visionxr_cv_demo.exe   # optional JNI: add -DVISIONXR_BUILD_JNI=ON (needs a JDK)
```

Verified on this machine: MSVC 14.44 via VS2022 BuildTools — test suite passes.

### Rust host (`services/host-rust/`) — std-only, no crates to download

Windows note: a Git `link.exe` can shadow MSVC's linker in PATH. Activate
the VS environment first, then cargo:

```powershell
cmd /c '"C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" >nul 2>&1 && cargo test --manifest-path services/host-rust/Cargo.toml'
cmd /c '"C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" >nul 2>&1 && cargo build --release --manifest-path services/host-rust/Cargo.toml'
# run (from repo root — web root auto-detects web-ui/dist):
services\host-rust\target\release\visionxr-host.exe --host=0.0.0.0 --port=18765
# or: $env:VISIONXR_WEB_ROOT = "web-ui/dist"; visionxr-host
```

Verified: 7 unit tests pass; endpoints curled live (health/index/main.js 200,
hand API classifies the test hand, cast signal round-trips, traversal → 404).

### TypeScript UI (`web-ui/`)

```powershell
cd web-ui
npm install
npm test          # tsc + node --test (25 tests)
npm run build     # tsc -> dist/ + copies index.html/cast.html/browser-app into dist/
```

Serve `web-ui/dist/` with the Rust host above, or any static server on
localhost (`python -m http.server 18765 --directory web-ui/dist`) —
localhost is a secure context, so camera works on the PC. Any URL with
`?demo=1` skips the camera/hand tracking so you can test the 360° UI and
Open-anything windows on a laptop without a camera.

### Phone (one command)

```powershell
.\run-phone.ps1              # builds web-ui, starts host on 0.0.0.0:18765, opens HTTPS tunnel + QR
.\run-phone.ps1 -NoTunnel    # LAN only (HTTP: UI works, camera/gyro need HTTPS)
.\run-phone.ps1 -SkipBuild   # reuse existing dist
```

Tunnel order: **localtunnel** (`lt`, fast, no DNS wait) → **cloudflared**
quick tunnel → **localhost.run** over ssh. The script restarts a host that is
bound only to `127.0.0.1` so the Wi-Fi URL also works, verifies the app page
itself (not just `/healthz`) before printing, prints the HTTPS URL, an ANSI QR
code (plus a PNG saved to `%TEMP%\visionxr-phone-qr.png`) and saves the URL to
`%TEMP%\visionxr-phone-url.txt`. With localtunnel the phone browser first shows a
loca.lt **"Tunnel website ahead!"** page: type the IP shown on that page (the
laptop's public IP, also printed by the script) and tap Continue — the app
opens after that (one-time cookie per browser).

On the phone: **Start** → allow camera + motion → fullscreen + wake lock are
requested. The app is **always 360°** from the first frame: every panel sits
in a world-anchored ring around you, the compass strip (top) and
**＋ Open anything** are always visible — there is no separate "VR mode" to
enter. Turn the phone (or drag empty background) to look around; the compass
marks every panel/window. **＋ Open anything** opens a floating window in
front of you: type a URL/search or pick a chip (Browser,
Wikipedia, Maps, YouTube, Notes, Calculator, Gallery, Weather, Clock, Stocks, Spotify, PS5 Cast…).
Windows have ←/→/⟳/address/Go, ↗ (new tab), 👆 Touch (full-size flat mode for
typing/interaction), −/+, — (minimize: iframe suspends, URL kept), ✕, and stay anchored where you opened them.
Windows + environment persist in `visionxr-layout-v2`. Panels are always
world-anchored (never screen-locked), so the layout stays put while the
phone turns; dragging a panel re-anchors just that panel.

Performance: MediaPipe hand tracking runs in a Web Worker off the render
thread, the phone renders at 1× DPR (sky at 0.72×), backdrop blur and empty
full-screen canvas clears are skipped on phones, and hover hit-testing runs
at ~18 Hz instead of every frame — the goal is a steady 60 fps render loop
with hand tracking following at ~15 Hz. The status chip shows the live
render fps.

Camera behaviour: if camera permission is denied / no camera is found, Start
explains the reason and turns into **Continue without camera** (the app still
opens). In that camera-off state — and with `?demo=1` — tapping **🏠 My room**
or **📷 Real room** asks for the camera again and switches it on if allowed;
the status chip shows `📷 Camera off` until then.

### Test from any device (laptop / other phone / tablet)

Camera + DeviceOrientation need a **secure context** (HTTPS or localhost),
so plain-HTTP LAN URLs can never use the camera — by browser design, not an
app bug. Two ways for anyone to test with a working camera:

1. **Share the tunnel link.** Run `.\run-phone.ps1` on the laptop, send the
   printed `https://…loca.lt` link (or the QR) to the tester. Any device with
   internet + a browser opens it (**Start** → allow camera/motion; laptop
   webcams work too — front camera auto-mirrors). With localtunnel the tester
   first confirms the IP shown on the loca.lt page. The link lives only
   while the laptop launcher runs.
2. **GitHub Pages (permanent, no laptop needed).** Push this repo to GitHub,
   then Settings → Pages → Source: **GitHub Actions**. Every push to `main`
   builds `web-ui/dist` and deploys it (`.github/workflows/pages.yml`) to
   `https://<user>.github.io/<repo>/` — share that URL with anyone; camera,
   hand tracking and all panels work on their device. Only the PS5-cast
   relay needs the laptop host (`cast.html` + code); everything else is
   static. Internal paths are relative, so the same build works at domain
   root and under a Pages subpath.

### Browsers in VisionXR

Two browser surfaces, each honest about its engine:

- **Android app — primary browser: Mozilla GeckoView** (`apps/android-kotlin/.../browser/gecko/`,
  pinned `org.mozilla.geckoview:geckoview:145.0.20251124145406`, MPL-2.0;
  newest line compatible with the project's Kotlin 2.2.10 toolchain —
  GeckoView 150+ requires kotlin-stdlib 2.3/2.4 and fails to compile
  here, so 145 is the latest *appropriate* stable for this build):
  a real Firefox-engine `GeckoView` in a dedicated immersive activity
  (launched from the 🌐 Browser button in `MainActivity`; the older
  Android System WebView activity remains as an automatic fallback if
  Gecko cannot initialise). One GeckoRuntime per process
  (`GeckoRuntimeManager`), one GeckoSession per tab
  (`BrowserTabManager`: active/background/discarded with saved
  GeckoSessionState restore), popups become real child tabs
  (`onNewSession`), downloads stream via `onExternalResponse` to the
  public Downloads folder (`BrowserDownloadManager`), file uploads via
  SAF prompts, find-in-page via `SessionFinder`, desktop-site mode via
  session settings, private tabs via Gecko private sessions (never
  persisted/recorded), and WebExtensions install/enable/disable/remove
  via `ExtensionManager` (Mozilla-signed .xpi only — GeckoView rejects
  unsigned packages). Tabs keep metadata in `BrowserStore` (shared with
  the WebView fallback); exactly one GeckoView is attached at a time.
  Site camera/mic/location/notification requests require explicit
  prompt dialogs (`BrowserPermissionManager`; OS runtime permission
  still applies), SSL errors fail closed (GeckoView error pages — no
  bypass is offered), tracking protection is on, and no JavaScript
  bridge is exposed to web content. A compact floating-window mode
  shrinks the browser into a draggable card over the spatial shell;
  the GeckoView itself is a native Android View and is deliberately
  NOT composited into the camera/Three.js view (no screenshot/bitmap
  substitution). Limitations: popup windows open as tabs (not separate
  OS windows), reader mode has no GeckoView API (not offered), DRM
  playback depends on device/Gecko Widevine support and is not claimed
  for Netflix/Prime until device-tested, extension permission prompts
  use GeckoView's default handling (no custom prompt UI yet), and
  on-device runtime behaviour is compile-verified by CI only — CI
  uploads an installable debug APK (`visionxr-debug-apk` artifact) on
  every push for exactly that test.
- **Android app — WebView fallback browser** (`.../browser/BrowserActivity.kt`):
  a real Chromium-backed `WebView` in a dedicated immersive activity,
  used only when GeckoView fails to initialise. Tabs keep
  metadata + in-memory saved-state; exactly one WebView is alive and
  inactive tabs restore lazily. Persistent cookies/storage (WebView
  profile), history/bookmarks/downloads in `BrowserStore`, SAF file
  uploads, DownloadManager downloads, fullscreen video, find-in-page,
  SSL errors are hard-cancelled (never proceeded past), file/content
  access is off, Safe Browsing is on, mixed content is never allowed,
  only http/https/about load in-page (tel/mailto/sms/geo/market go
  external; javascript:/data:/file:/blob:/content: and unknown schemes
  are blocked), and site camera/mic/location requests require an
  explicit per-origin prompt dialog (dismiss = deny; the OS runtime
  permission still applies). No JavaScript bridge is exposed; there is
  no reader mode or private-profile WebView (platform has neither API
  for an embedded WebView). A WebView cannot be composited into the camera/Three.js view
  without per-frame pixel copying, so it presents full-screen over the
  spatial shell instead of pretending to be a 3D texture. Limitations:
  popup/`target=_blank` windows are not adopted (no supported transport
  in current SDKs), Google sign-in blocks some embedded-WebView flows,
  DRM playback is limited — the toolbar's ↗ always opens the page in the
  external browser. On-device behaviour is compile-verified by CI;
  runtime behaviour needs a physical device/emulator to confirm — CI
  uploads an installable debug APK (`visionxr-debug-apk` artifact) on
  every push for exactly that test.
- **Spatial browser windows — one UI, two backends** (TypeScript +
  Android native): the 360° panels are the spatial window manager
  (drag/resize/minimize/persist in Three.js). On the **standalone web
  build** they iframe sites inside floating windows — sites that send
  `X-Frame-Options`/`frame-ancestors` refuse to embed, nothing bypasses
  that; use ↗ (new tab). In the **Android app**, the same TS UI runs
  embedded in a trusted WebView (`MainActivity` + WebViewAssetLoader
  serving `assets/web` on the secure `visionxr.local` origin) and a
  v2 bridge (`window.VisionXRNative`, `native-bridge.ts` ⇄
  `SpatialBrowserBridge`/`SpatialBrowserHost`) drives **real GeckoView
  overlays**: each spatial window maps to a GeckoSession, the TS side
  streams the panel's projected screen rect (~11 Hz, change-only), and
  the host positions a live GeckoView there. Toolbar back/forward/
  reload/go, minimize/restore/close and navigation state all round-trip
  through correlated bridge requests; popups from websites arrive as new
  spatial windows. Rendering limitation (honest): a native Android
  View is axis-aligned 2D — it follows the panel's screen rect but
  cannot take the CSS3D perspective skew, so overlays hide while a
  panel is turned edge-on (ratio check) and reappear facing the user.
  No screenshots/bitmaps are ever used. At most N windows stay loaded
  (Menu → Browser: 1/2/3 active tabs, default 2); older ones suspend
  (iframe unloaded / native session minimized) and reload on reopen.
  Navigation history, bookmarks and the search engine
  (Wikipedia/DuckDuckGo/Google/Bing) live in the pure, unit-tested
  `browser-core.ts` module and persist across sessions.

### Open-source Rust desktop browser (`apps/browser-rust/`)

Uses `wry` `0.58` + `tao` `0.38` (Apache-2.0/MIT) backed by Windows' Microsoft Edge WebView2 Runtime (Chromium) — full modern browsing (Google, YouTube, GitHub, WebGL, WebRTC, logins) with zero iframe restrictions, zero `X-Frame-Options` bypasses, and zero IPC bridge exposed to web content. Optionally hands off URLs to the pure-Rust [Servo](https://github.com/servo/servo/releases) engine (`servo.exe` in `PATH` or `apps/browser-rust/servo/`).

```powershell
cmd /c 'call "C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" >nul 2>&1 && cargo build --release --manifest-path apps/browser-rust/Cargo.toml'
apps\browser-rust\target\release\visionxr-browser.exe --check
apps\browser-rust\target\release\visionxr-browser.exe --url https://www.google.com/
# optional Servo handoff (when servo.exe is installed):
apps\browser-rust\target\release\visionxr-browser.exe --engine servo --url https://servo.org/
```

When `visionxr-host` runs locally on the laptop, the web UI's **Rust** button (on both the main Browser panel and floating windows) calls the loopback-only `POST /api/browser/open` endpoint (`403` for non-loopback LAN/tunnel clients). In standalone iframe mode, default search stays on **Wikipedia** (embed-friendly; Bing also embeds) because Google and DuckDuckGo block iframes via `X-Frame-Options`.

Windows desktop has no native WebView2 shell (VisionXR's Windows side was originally only the Rust host + browser UI) — `apps/browser-rust/` now provides that optional standalone Rust browser without adding dependencies to `services/host-rust`.

### Kotlin Android (`apps/android-kotlin/`)

Pure logic (desktop, no SDK — this is how it was verified here):

```powershell
kotlinc GestureMath.kt PoseMath.kt HostClient.kt PureTests.kt -include-runtime -d tests.jar
java -jar tests.jar   # ALL KOTLIN PURE TESTS PASSED
# (paths: app/src/main/java/com/visionxr/{gesture,pose,host}/ + pure-tests/)
```

Full app (needs Android Studio / SDK platform 36 + internet for
ARCore/MediaPipe once):

1. Drop `hand_landmarker.task` into `app/src/main/assets/`
   (URL in `assets/README.md`).
2. Open `apps/android-kotlin/` in Android Studio, let it sync
   (AGP 9.1.0 / Kotlin 2.2.10 pins are in the root `build.gradle.kts`).
3. Set your laptop LAN IP in `MainActivity.DEFAULT_HOST_URL`.
4. Run on a real phone (ARCore + camera behaviour can't be judged on an
   emulator). Not compiled in this repo's dev environment — no SDK
   platform was installed there; first Studio sync is the compile check.

## Tests summary

| Layer | Suite | Result here |
|---|---|---|
| C++ | `visionxr_cv_tests` (image ops + 5 gesture scenarios + filters + size guards) | ✅ `ctest` passed |
| Rust | 8 unit tests (gestures, JSON number scan, path traversal incl. Windows drive escapes) | ✅ `cargo test` |
| TypeScript | 25 node tests (gestures/dwell/palm, geometry, YT, weather, game, layout + 360 windows, 360° ring/compass/env, H.264) | ✅ `npm test` |
| Kotlin pure | `PureTests.kt` main() assertions (same scenarios) | ✅ kotlinc + run (CI; kotlinc not installed on this machine) |

All four layers classify the *same* synthetic hands with the *same*
thresholds (pinch <.33/>.50, extend ×1.12, open >0.60, point >0.42).

CI: `.github/workflows/ci.yml` runs every layer's suite on push/PR
(web-ui, host-rust with clippy + fmt, cv-cpp, and the Android Gradle
build plus the Kotlin pure tests).

Windows helper scripts (avoid the spaced-path / MSVC-linker pitfalls):

```powershell
tools\rust-test.bat     # vcvars64 + cargo test
tools\rust-build.bat    # vcvars64 + cargo build
```

## Hardening (production notes)

- The Rust host caps every request at 1 MiB, rejects lying
  `Content-Length`, refuses chunked bodies, applies 10 s read/write
  timeouts (slow-loris safe), serves HEAD headers-only, and refuses
  path parts containing `\` or `:` (Windows drive-escape guard on top of
  the `..` check).
- `parseLayout` validates every field of the stored layout, so a
  corrupted `localStorage` entry degrades to defaults instead of
  crashing the restore path.
- Bookmark chips escape names/URLs before `innerHTML` (no markup
  injection from stored data).
- `toGrayscale`/`sobelMagnitude` guard null/zero/undersized inputs, and
  the JNI grayscale bridge rejects an RGB buffer smaller than
  `width*height*3`.
- The Android frame pipeline identifies YUV chroma planes by
  pixelStride (not index), releases the camera in `onPause`, and closes
  every Image exactly once.
- **Web camera path is now robust on phones**:
  * Ordered fallback: preferred lens → other lens → bare request (laptop webcam, single-camera phones).
  * Dead-stream detection: a track that silently ends (Android revokes camera when another app grabs it) triggers an automatic one-time retry.
  * Insecure-context message tells the user exactly why the camera is unavailable (`https://` required).
  * Flip button (🔄) and torch (🔦) in the HUD + menu; both work on any device that exposes the capability.
  * Clear error strings distinguish "permission denied" (user said no) from "not found" (no camera) from "busy" (another app holds it).
- **Android camera pipeline fixed**:
  * YUV→Bitmap identifies chroma planes by `pixelStride` (not index), bounds every row/column read against the actual buffer limit, rotates the bitmap upright using `SENSOR_ORIENTATION` + display rotation (back and front cameras).
  * Preview-only fallback: devices with no YUV analysis output open the camera for the viewfinder instead of failing.
  * Frame rotation exposed to the detector so MediaPipe sees an upright image (landscape sensor → portrait activity).
  * Camera released in `onPause`, reopened in `onResume` (freed for other apps, no leak).
  * HandlerThread/ImageReader/surface leaks fixed on every bail-out path; `frameRotationDegrees` is `@Volatile` for thread visibility.
  * `android.useAndroidX=true` (ARCore/MediaPipe pull AndroidX), cleartext traffic allowed for the LAN host, unsigned release build installs on your own phone.

## Known limitations / next steps

- Android app not yet compiled with the SDK (see above); ARCore frame loop
  is a skeleton around a real availability/session implementation.
- Web air-draw + pop game render in screen space, not true 3D strokes.
- Cast relay stores one signal blob (latest wins) — fine for one
  laptop+phone; move to WebSocket rooms if multi-cast is needed.
- No auth on the host API: LAN/trusted networks only.
- 360° VR is phone-browser based (WebGL sky + CSS3D panels, no WebXR
  headset/stereo yet); external sites that send `X-Frame-Options`/CSP frame
  blocks cannot be embedded directly — use ↗ new tab (the Insecure
  Flash/Puter proxy UI was removed; the vendored files remain dormant).
- Free HTTPS tunnels are best-effort: localtunnel adds a one-time IP
  confirmation page in the phone browser, cloudflared quick tunnels can hit
  429 or fail DNS registration on some networks, and localhost.run throttles
  free traffic. `run-phone.ps1` falls back in that order and prints the LAN
  URL; use a stable named Cloudflare tunnel / your own HTTPS reverse proxy
  for daily use.
- `run-phone.ps1` QR needs Python's `qrcode` module (`pip install qrcode`);
  without it the URL is still printed.
