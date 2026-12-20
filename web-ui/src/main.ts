// VisionXR browser app (TypeScript).
// Port of the original single-file app, split
// into modules: gestures.ts / geometry.ts / panels.ts / youtube.ts /
// weather.ts / drawGame.ts / cast.ts hold the pure logic; this file wires
// Three.js CSS3D panels, MediaPipe hands, camera and the main loop.
//
// Known intentional simplification vs the original: air-draw strokes are
// screen-space on the V2 web build (the original kept 3D strokes, including
// panel-local ones). The gesture maths and thresholds are unchanged.

import {
  CursorSmoother,
  DwellClicker,
  GestureStabilizer,
  PalmHoldDetector,
  PinchDetector,
  classifyGesture,
  dist2d,
  fingerExtended,
  isFist,
  isOpenPalm,
  isPointing,
  landmarkToScreen,
  smoothLandmarks,
  mouseLookAngles,
  panelDistanceFromSpan,
  decideMirror,
  isPhoneLikeDevice,
  pinchRatio,
  scaleFromSpan,
  type Hand,
  type Pt,
} from './gestures.js';
import {
  clamp,
  focalFromFov,
  inQuad,
  penDepth,
  resizePanelDistance,
  rotateAroundY,
  yawOf,
  type Vec3,
} from './geometry.js';
import {
  LAYOUT_KEY,
  PANEL_DEFS,
  RING360_LAYOUT,
  RING_APPS,
  buildSavedLayout,
  parseLayout,
  serializeLayout,
  worldPosFromSaved,
  type PanelId,
} from './panels.js';
import { embedUrl, isYouTubeOrigin, parseYouTubeId, ytCommand, YT_PLAYING } from './youtube.js';
import { forecastUrl, nextHours, wmoInfo } from './weather.js';
import {
  BROWSER_SHORTCUTS,
  DEFAULT_BROWSER_URL,
  bookmarkName,
  defaultHostAddr,
  resolveServiceUrl,
  pickSuspendVictims,
} from './browser.js';
import {
  NavStack,
  resolveBrowserInput,
  parseBrowserSettings,
  serializeBrowserSettings,
  parseBookmarks,
  toggleBookmark,
  isBookmarked,
  suggestAddresses,
  isIframeBlockedEngine,
  type BrowserSettings,
} from './browser-core.js';
import {
  animateClose,
  animateOpen,
  animatePulse,
  isReducedMotion,
  setManualReducedMotion,
} from './animations.js';
import { ICONS } from './icons.js';
import {
  calcInitial,
  calcPress,
  parseNotes,
  serializeNotes,
  noteWordCount,
  type CalcState,
} from './apps.js';
import { parseVoiceCommand, type VoiceCommand } from './voice.js';
import {
  NativeBridgeClient,
  type NativeDownloadItem,
  type NativeStateEvent,
} from './native-bridge.js';
import {
  PERF_PROFILES,
  perfById,
  nextPerf,
  perfLabel,
  defaultPerfForDevice,
  effectiveDpr,
  type PerfProfile,
} from './perf.js';
import {
  balloonPopped,
  bestScore,
  burst,
  shouldAddStrokePoint,
  spawnInterval,
  stepParticles,
  type Balloon,
  type Particle,
} from './drawGame.js';
import { connectCast } from './cast.js';
import {
  cameraAttempts,
  facingLabel,
  isFatalCameraError,
  otherFacing,
  type CameraFacing,
} from './camera.js';
import { compassX, pickWinSlot, relativeYaw, vrEnvById, type VrEnvId } from './vr.js';
import { createVrSky, type VrSky } from './env360.js';

// @ts-ignore - three is loaded through the import map in index.html
import * as THREE from 'three';
// @ts-ignore - three addons via import map
import { CSS3DRenderer, CSS3DObject } from 'three/addons/renderers/CSS3DRenderer.js';

const $ = <T extends HTMLElement = HTMLElement>(s: string): T =>
  document.querySelector(s) as T;
const $$ = (s: string): HTMLElement[] => Array.from(document.querySelectorAll(s));

const cam = $<HTMLVideoElement>('#cam');
const env = $<HTMLCanvasElement>('#env');
const hc = $<HTMLCanvasElement>('#hands');
const fxc = $<HTMLCanvasElement>('#fx');
const hx = hc.getContext('2d') as CanvasRenderingContext2D;
const ex = env.getContext('2d') as CanvasRenderingContext2D;
const fx = fxc.getContext('2d') as CanvasRenderingContext2D;

// Front/selfie cameras are preview-mirrored so hand motion matches the
// screen; back (environment) cameras are shown raw. Auto-detected from
// the camera track after getUserMedia, overridable via Menu -> Mirror.
let mirrorCamera = true;
function applyMirror(): void {
  cam.style.transform = mirrorCamera ? 'scaleX(-1)' : '';
  const b = document.querySelector('#bMirror');
  if (b) b.textContent = mirrorCamera ? 'Mirror: On' : 'Mirror: Off';
}

// Opens a camera and auto-picks mirroring. Used by Start, and on demand when
// My room / Real room is selected while the camera is off (?demo=1 or after
// "Continue without camera").
// Tries the preferred lens, then the other lens, then a bare request: a phone
// with one camera or a laptop webcam never ends in a dead end, and a track
// that silently ends (Android revokes the camera when another app grabs it)
// is retried once instead of leaving a frozen black frame.
let camFacing: CameraFacing = 'environment';
/** True when a stream is attached AND at least one video track is live. */
function camLive(): boolean {
  return ((cam.srcObject as MediaStream | null)?.getVideoTracks() ?? []).some(
    (t) => t.readyState === 'live',
  );
}
let camGen = 0;
let openingCam: Promise<void> | null = null;
let camOpenedAt = 0;
let camReopenStreak = 0;
/** Single-flight: concurrent callers (Start, flip, auto-reopen) share one request. */
function openCamera(): Promise<void> {
  if (!openingCam) {
    openingCam = openCameraOnce().finally(() => {
      openingCam = null;
    });
  }
  return openingCam;
}
async function openCameraOnce(): Promise<void> {
  const gen = camGen;
  if (camLive()) return;
  if (cam.srcObject) {
    // Attached but dead (camera taken by another app): release the corpse
    // so the fresh request below is not fighting a zombie stream.
    stopCamera();
  }
  let stream: MediaStream | null = null;
  let lastErr: any = null;
  for (const constraints of cameraAttempts(camFacing)) {
    try {
      stream = await navigator.mediaDevices.getUserMedia({ audio: false, video: constraints });
      break;
    } catch (err) {
      lastErr = err;
      if (isFatalCameraError((err as any)?.name)) throw err;
    }
  }
  if (!stream) throw lastErr ?? new Error('No camera found');
  if (gen !== camGen) {
    // stopCamera()/flip ran while getUserMedia was in flight: do not attach.
    stream.getTracks().forEach((t) => t.stop());
    return;
  }
  cam.srcObject = stream;
  cam.style.background = '';
  try {
    await cam.play();
  } catch {
    /* autoplay may need a gesture; the tap that opened it counts */
  }
  if (gen !== camGen) return; // flipped/stopped during play()
  camOpenedAt = performance.now();
  const track = stream.getVideoTracks()[0];
  if (track) {
    const fMode = track.getSettings().facingMode;
    if (fMode === 'user' || fMode === 'environment') camFacing = fMode;
    // Surface a camera that dies later (unplugged, revoked) and reopen it —
    // with a budget: a device flapping dead↔alive must not loop forever.
    track.addEventListener('ended', () => {
      // Identity guard: stopCamera() (flip / manual stop) ends tracks too,
      // and those 'ended' events must not reopen the camera just closed.
      if (cam.srcObject !== stream) return;
      cam.srcObject = null;
      if (performance.now() - camOpenedAt > 10000) camReopenStreak = 0;
      if (camReopenStreak >= 3) {
        toast('📷 Camera bar-bar bondho hocche — 🏠 My room theke abar try korun');
        return;
      }
      camReopenStreak++;
      toast('📷 Camera bondho hoye gelo — abar chesta korchi…');
      void openCamera().catch((err) => toast(camErrText(err, true)));
    });
  }
  const facing = track?.getSettings().facingMode;
  const uaMobile = (navigator as any).userAgentData?.mobile === true;
  const phoneLike =
    uaMobile ||
    isPhoneLikeDevice(
      navigator.userAgent,
      matchMedia('(pointer: coarse)').matches,
      Math.min(screen.width, screen.height) < 820,
    );
  const mirrorParam = urlParams.get('mirror');
  mirrorCamera =
    mirrorParam === '1' ? true : mirrorParam === '0' ? false : decideMirror(facing, phoneLike);
  applyMirror();
  syncVrVisuals();
  void beginHands(() => {});
}

/** Stop every track and drop the preview (camera freed for other apps). */
function stopCamera(): void {
  camGen++;
  const s = cam.srcObject as MediaStream | null;
  s?.getTracks().forEach((t) => t.stop());
  cam.srcObject = null;
}

/** Switch between the back and front lens (phones with both cameras). */
async function flipCamera(): Promise<void> {
  const prev = camFacing;
  camFacing = otherFacing(prev);
  stopCamera();
  try {
    await openCamera();
    if (!camLive()) throw new Error('Camera switch incomplete');
    toast(`📷 Camera: ${facingLabel(camFacing)}`);
  } catch (err) {
    // Roll back: reopen the previous lens so a failed flip never leaves
    // the user camera-less with the wrong preferred facing.
    camFacing = prev;
    try {
      await openCamera();
    } catch {
      /* camera stays off; My room / Real room can retry */
    }
    toast(camErrText(err, true));
  }
}

/** Toggle the torch (flashlight) when the active track supports it. */
async function toggleTorch(): Promise<void> {
  if (!camLive()) return toast('📷 Camera off');
  const track = (cam.srcObject as MediaStream | null)?.getVideoTracks()[0];
  if (!track) return toast('📷 Camera off');
  const caps = (track.getCapabilities?.() ?? {}) as MediaTrackCapabilities & { torch?: boolean };
  if (!caps.torch) return toast('🔦 Torch nei ei camera-e');
  const on = (track.getSettings() as any).torch === true;
  try {
    await track.applyConstraints({ advanced: [{ torch: !on }] } as any);
    toast(on ? '🔦 Torch off' : '🔦 Torch on');
  } catch {
    toast('🔦 Torch chalu holo na');
  }
}

function camErrText(err: any, short = false): string {
  // An insecure context has no navigator.mediaDevices at all: the most common
  // phone dead end is opening the LAN http:// URL instead of the tunnel one.
  if (!window.isSecureContext) {
    return short
      ? '📷 HTTPS lagbe camera-r jonno'
      : 'Camera only HTTPS-e cholbe (ba localhost). run-phone.ps1 chalie tunnel link (https://…) diye kholun, ba ?demo=1 diye UI dekhen.';
  }
  const n = err?.name || '';
  if (n === 'NotAllowedError' || n === 'SecurityError')
    return short
      ? '📷 Camera permission nei — site settings-e Allow korun'
      : 'Camera permission denied. Address bar-er 🔒 / site settings → Camera → Allow korun, tarpor abar Start chapun — ba niche "Continue without camera" chapun.';
  if (n === 'NotFoundError' || n === 'OverconstrainedError')
    return short
      ? '📷 Ei device-e camera pawa jayni'
      : 'Ei device-e kono camera pawa jayni. "Continue without camera" chapun.';
  if (n === 'NotReadableError' || n === 'AbortError')
    return short
      ? '📷 Camera onno app-e bondho ache'
      : 'Camera onno app-e bondho/vyasto ache. Oi app bondho kore abar Start chapun.';
  return short
    ? `📷 Camera khola gelo na (${n || 'error'})`
    : `Camera khola gelo na${n ? ` (${n})` : ''}. HTTPS link (run-phone.ps1) use korun ba "Continue without camera" chapun.`;
}

async function ensureCameraForView(): Promise<void> {
  if (camLive()) return;
  if (!navigator.mediaDevices?.getUserMedia) {
    toast('📷 Camera only HTTPS/localhost-e cholbe — tunnel link use korun');
    return;
  }
  try {
    toast('📷 Camera permission din…');
    await openCamera();
    toast('📷 Camera on — real room dekhacche');
  } catch (err) {
    cam.style.background = '#05070f';
    toast(camErrText(err, true));
  }
}

let W = innerWidth;
let H = innerHeight;
// Phone-like device (same heuristic as the camera-mirror decision, usable
// before camera start). Drives DPR, detection size and portrait FOV.
const PHONE_LIKE = isPhoneLikeDevice(
  navigator.userAgent,
  matchMedia('(pointer: coarse)').matches,
  Math.min(screen.width, screen.height) < 820,
);
const urlParams = new URLSearchParams(location.search);
const DEMO = urlParams.get('demo') === '1';
const insecureWarn = document.querySelector('#insecureWarn') as HTMLElement | null;
if (insecureWarn && !isSecureContext) insecureWarn.hidden = false;
const demoNote = document.querySelector('#demoNote') as HTMLElement | null;
if (demoNote && DEMO) demoNote.hidden = false;
// Performance profile (Menu -> Performance): decides DPR caps, sky
// resolution, hand-detection rate/size and HUD blur. Phones default to
// Balanced (1x DPR was the single biggest fps win); the choice persists.
let perfProfile: PerfProfile = ((): PerfProfile => {
  try {
    const stored = localStorage.getItem('visionxr-perf');
    if (stored) return perfById(stored);
  } catch {
    /* storage unavailable */
  }
  return defaultPerfForDevice(PHONE_LIKE, navigator.hardwareConcurrency || 4);
})();
let PERF = PERF_PROFILES[perfProfile];
let DPR = effectiveDpr(devicePixelRatio || 1, PERF, PHONE_LIKE);
// Laptop host for service shortcuts (127.0.0.1:5678 etc. mean THIS device —
// on a phone they must point at the laptop). Stored choice wins; otherwise
// derived from the page hostname (localhost/LAN serve = laptop).
let laptopHost = '';
try {
  laptopHost = localStorage.getItem('visionxr-host') || defaultHostAddr(location.hostname);
} catch {
  laptopHost = defaultHostAddr(location.hostname);
}
const UP = new THREE.Vector3(0, 1, 0);

// -------------------------------------------------------------- renderers
const camera = new THREE.PerspectiveCamera(66, W / H, 1, 20000);
const scene = new THREE.Scene();
const glScene = new THREE.Scene();
const css = new CSS3DRenderer();
$('#world').appendChild(css.domElement);
const gl = new THREE.WebGLRenderer({
  canvas: $('#gl'),
  alpha: true,
  antialias: !PHONE_LIKE,
  powerPreference: 'high-performance',
});
gl.setPixelRatio(DPR);
gl.setClearColor(0x000000, 0);
glScene.add(new THREE.HemisphereLight(0xffffff, 0x445566, 1.6));
const sun = new THREE.DirectionalLight(0xffffff, 2.2);
sun.position.set(800, 1600, 900);
glScene.add(sun);

let vrSky: VrSky | null = null;
function resize(): void {
  W = innerWidth;
  H = innerHeight;
  camera.aspect = W / H;
  // Portrait phones get a wider vertical FOV so floating panels stay a
  // comfortable size instead of filling the whole narrow screen.
  camera.fov = PHONE_LIKE && W / H < 0.85 ? 78 : 66;
  camera.updateProjectionMatrix();
  css.setSize(W, H);
  gl.setSize(W, H, false);
  vrSky?.setSize(W, H);
  for (const c of [hc, env, fxc]) {
    c.width = W * DPR;
    c.height = H * DPR;
  }
  for (const x of [hx, ex, fx]) x.setTransform(DPR, 0, 0, DPR, 0, 0);
}
addEventListener('resize', resize);
resize();

const focal = (): number => focalFromFov(H, camera.fov);

// ------------------------------------------------- phone motion -> camera
let ori: DeviceOrientationEvent | null = null;
let motionOK: boolean | string = false;
const qT = new THREE.Quaternion();
const qz = new THREE.Quaternion();
const E = new THREE.Euler();
const q1 = new THREE.Quaternion(-Math.SQRT1_2, 0, 0, Math.SQRT1_2);
const ZAX = new THREE.Vector3(0, 0, 1);
const XAX = new THREE.Vector3(1, 0, 0);
const qTarget = new THREE.Quaternion();
const qLook = new THREE.Quaternion();
// Look-around offsets: drag on empty background rotates the view, so
// panels placed outside the initial screen come into view (on laptop
// there is no gyro; on phone these add on top of deviceorientation).
let lookYaw = 0;
let lookPitch = 0;
let lookDrag: { x: number; y: number } | null = null;
// Motion source: gyro (phone) when available, mouse look on laptop/desktop.
type MotionMode = 'auto' | 'mouse' | 'off';
let motionMode: MotionMode = 'auto';
let mouseYaw = 0;
let mousePitch = 0;
let mouseMoved = false;
addEventListener('deviceorientation', (e: DeviceOrientationEvent) => {
  if (e.alpha != null) ori = e;
});

function updCam(dt = 1 / 60): void {
  qTarget.identity();
  if (ori && motionMode !== 'off') {
    const d = Math.PI / 180;
    const so =
      (((screen.orientation && screen.orientation.angle) || 0) * d);
    E.set((ori.beta ?? 0) * d, (ori.alpha ?? 0) * d, -(ori.gamma ?? 0) * d, 'YXZ');
    qTarget.setFromEuler(E);
    qTarget.multiply(q1);
    qTarget.multiply(qz.setFromAxisAngle(ZAX, -so));
  }
  // Passive mouse-look is OPT-IN only (when explicitly set to Mouse):
  // in Auto, laptop view stays still so panels never slide away while
  // the user moves the mouse to click — panels stay put until dragged.
  const useMouse = motionMode === 'mouse';
  const effYaw = lookYaw + (useMouse ? mouseYaw : 0);
  const effPitch = lookPitch + (useMouse ? mousePitch : 0);
  qTarget.multiply(qLook.setFromAxisAngle(UP, effYaw));
  qTarget.multiply(qLook.setFromAxisAngle(XAX, effPitch));
  // Gyro jitter fix: phone orientation sensors quiver by ~±0.2° even when
  // the phone is held still, and with world-anchored panels that quiver
  // passes 1:1 into every floating app (they tremble). Time-based slerp
  // smoothing low-passes the noise, and the deadband freezes the camera
  // completely for micro-movements — hold still, world stays still.
  const ang = camera.quaternion.angleTo(qTarget);
  if (ang > 0.003) {
    const k = Math.min(0.5, 1 - Math.exp(-Math.max(dt, 0.001) * 14));
    camera.quaternion.slerp(qTarget, k);
  }
  camera.updateMatrixWorld();
}

const tv = new THREE.Vector3();
function scrOf(v: any): [number, number, number] {
  tv.copy(v).project(camera);
  return [((tv.x + 1) / 2) * W, (1 - tv.y) / 2 * H, tv.z];
}
function rayDir(x: number, y: number): any {
  return new THREE.Vector3((x / W) * 2 - 1, -(y / H) * 2 + 1, 0.5)
    .unproject(camera)
    .sub(camera.position)
    .normalize();
}
function fwd(): any {
  return new THREE.Vector3(0, 0, -1).applyQuaternion(camera.quaternion);
}
function flatFwd(): any {
  const f = fwd();
  f.y *= 0.5;
  return f.normalize();
}

// ------------------------------------------------------------------ panels
type PanelObj = any; // CSS3DObject with userData.dist / element
const panels = new Map<PanelId, PanelObj>();
const panelList: PanelObj[] = [];

// Panel lock: when ON, every panel keeps its screen position relative
// to the camera (re-anchored each frame) — camera moves do not shift
// panels; they stay exactly where placed until the user drags one
// (dragging auto-unlocks). When OFF, panels are world-fixed in the room.
let panelsLocked = false;
function setPanelsLocked(on: boolean): void {
  panelsLocked = on;
  const b = document.querySelector('#bLock') as HTMLElement | null;
  if (b) {
    b.textContent = on ? 'Lock: On' : 'Lock: Off';
    b.classList.toggle('sel', on);
  }
  if (on) {
    const inv = camera.quaternion.clone().invert();
    for (const o of panelList) {
      o.userData.lockOff = o.position.clone().normalize().applyQuaternion(inv);
    }
  }
}
function updateLockedPanels(): void {
  if (!panelsLocked) return;
  const inv = camera.quaternion.clone().invert();
  for (const o of panelList) {
    // The panel being dragged follows the hand; its lock offset is
    // refreshed from the drag position so it stays there after release
    // (other panels stay locked — dragging never unlocks everything).
    if (drag?.kind === 'panel' && drag.o === o) {
      o.userData.lockOff = o.position.clone().normalize().applyQuaternion(inv);
      continue;
    }
    const off = o.userData.lockOff;
    if (!off) continue;
    const dir = off.clone().applyQuaternion(camera.quaternion);
    o.position.copy(dir.multiplyScalar(o.userData.dist));
    o.lookAt(0, 0, 0);
  }
}

function makePanel(id: PanelId, html: string): PanelObj {
  const def = PANEL_DEFS.find((d) => d.id === id) as (typeof PANEL_DEFS)[number];
  const el = document.createElement('div');
  el.className = 'panel';
  el.style.width = `${def.width}px`;
  el.innerHTML = html;
  const o = new CSS3DObject(el);
  o.userData.dist = def.dist;
  (el as any)._obj = o;
  (o as any).panelId = id;
  scene.add(o);
  panels.set(id, o);
  panelList.push(o);
  return o;
}
const q = (o: PanelObj, s: string): any => o.element.querySelector(s);

const vid = makePanel(
  'vid',
  `<div class="scr"><iframe class="yt" referrerpolicy="strict-origin-when-cross-origin" allow="autoplay; encrypted-media; picture-in-picture" allowfullscreen></iframe></div>
   <div class="grab"></div>
   <div class="bar">
     <button data-act="back">⏪ −10s</button><button data-act="play" class="playB">▶ Play</button><button data-act="fwd">⏩ +10s</button>
     <button data-act="flat" data-p="vid">👆 Touch</button><button data-act="mute" class="muteB">🔊 Sound on</button><button data-act="closer">⤢ Bigger</button><button data-act="farther">⤡ Smaller</button>
   </div>`,
);
const info = makePanel(
  'info',
  `<h2>Hand controls</h2>
   <p><b>Point</b> your index finger at a button and hold still to click</p>
   <p><b>Pinch</b> thumb + index also clicks</p>
   <p><b>Pinch + hold</b> on a screen to move it, on a 3D object to spin it</p>
   <p><b>Both hands pinching</b>, pull apart to resize</p>
   <p><b>Open palm, hold still</b> for the menu</p>`,
);
info.element.classList.add('info');
const web = makePanel(
  'web',
  `<div class="wbar wnav">
     <button data-act="wHome" title="Home" aria-label="Home">${ICONS.home}</button>
     <button data-act="wBack" title="Back" aria-label="Back">${ICONS.back}</button>
     <button data-act="wFwd" title="Forward" aria-label="Forward">${ICONS.fwd}</button>
     <button data-act="wReload" title="Reload" aria-label="Reload">${ICONS.reload}</button>
     <span class="wsecBadge" aria-label="Connection security">Local</span>
     <input class="waddr" placeholder="Search Google or enter URL" autocomplete="off" autocapitalize="off" spellcheck="false" aria-label="Browser address bar">
     <button data-act="wAddrGo" class="primary">Go</button>
     <button data-act="wStar" class="wStarB" title="Bookmark" aria-label="Toggle bookmark">${ICONS.star}</button>
     <button data-act="rustBrowser" class="wRustB" title="Open in Rust Browser (no iframe limits)">Rust</button>
     <a class="btn wOpen" target="_blank" rel="noopener" title="Open externally" aria-label="Open externally">${ICONS.external}</a>
     <button data-act="flat" data-p="web" title="Touch mode" aria-label="Touch mode">${ICONS.touch}</button>
     <button data-act="wClose" title="Close" aria-label="Close browser">${ICONS.close}</button>
   </div>
   <div class="wsuggest" hidden></div>
   <div class="wbox"><iframe class="wf" referrerpolicy="no-referrer"></iframe><div class="wload"><span class="wspin"></span>Loading…</div><div class="wtip">Site refused iframe embedding. Use ${ICONS.external} to open externally, or the Android GeckoView browser.</div><div class="wnative" hidden><span>GeckoView live surface</span><small class="sub">Hardware-accelerated native browser overlay</small></div><div class="wstart show"><div class="wstartTitle">VisionXR Browser</div><p>Search with Google or enter a URL. Shortcuts below open instantly.</p><div class="tiles">${BROWSER_SHORTCUTS.map((s) => `<button data-act="wGo" data-u="${s.url}">${s.name}</button>`).join('')}</div></div></div>
   <div class="wlinks svcLinks">${shortcutLinksHtml()}</div>
   <div class="wlinks wmarks" hidden></div>`,
);
web.element.hidden = true;

// Browser settings (search engine + how many embedded windows stay
// loaded). Persisted; Menu -> Browser selects write here.
const BROWSER_SETTINGS_KEY = 'visionxr-browser-settings';
let browserSettings: BrowserSettings = parseBrowserSettings(
  (() => {
    try {
      return localStorage.getItem(BROWSER_SETTINGS_KEY);
    } catch {
      return null;
    }
  })(),
);
function saveBrowserSettings(): void {
  try {
    localStorage.setItem(BROWSER_SETTINGS_KEY, serializeBrowserSettings(browserSettings));
  } catch {
    /* storage unavailable */
  }
}
// Menu selects mirror the settings (elements exist: module scripts run
// after parsing). Changes persist immediately; lowering the active-tab
// cap re-applies the suspension budget right away.
{
  const engineSel = document.querySelector<HTMLSelectElement>('#bSearchEngine');
  const winsSel = document.querySelector<HTMLSelectElement>('#bMaxWins');
  if (engineSel) engineSel.value = browserSettings.engineId;
  if (winsSel) winsSel.value = String(browserSettings.maxActiveWins);
  engineSel?.addEventListener('change', () => {
    browserSettings = { ...browserSettings, engineId: engineSel.value };
    saveBrowserSettings();
    const note = isIframeBlockedEngine(engineSel.value)
      ? ' (works in Native GeckoView / Rust Browser; iframes block it)'
      : '';
    toast('Search engine: ' + engineSel.options[engineSel.selectedIndex].text + note);
  });
  winsSel?.addEventListener('change', () => {
    browserSettings = { ...browserSettings, maxActiveWins: Number(winsSel.value) };
    saveBrowserSettings();
    const keep = wins[wins.length - 1];
    if (keep) enforceWinBudget(keep);
    toast(`🌐 Active tabs: ${browserSettings.maxActiveWins} loaded, rest suspended`);
  });
}

// ------------------------------------------- open anything: 360° windows
// Every URL can become its own spatial window. In 360° VR the window is
// anchored where it was opened (turn away and back — it stays there); in
// room mode with Panel Lock on it keeps its screen spot like every panel.
interface WinRec {
  o: PanelObj;
  url: string;
  nav: NavStack;
  title: string;
  /** Iframe unloaded by the budget (URL kept; overlay offers reopen). */
  suspended: boolean;
  lastUsed: number;
  id: number;
  /** Driven by the native GeckoView host instead of the iframe. */
  native?: boolean;
  nativeOpened?: boolean;
  loading?: boolean;
  isSecure?: boolean;
  desktopMode?: boolean;
}
const wins: WinRec[] = [];
let winSeq = 0;

const WIN_HTML = `
  <div class="wbar wnav">
    <button data-wact="back" title="Back" aria-label="Back">${ICONS.back}</button>
    <button data-wact="fwd" title="Forward" aria-label="Forward">${ICONS.fwd}</button>
    <button data-wact="reload" title="Reload" aria-label="Reload">${ICONS.reload}</button>
    <span class="wsecBadge" aria-label="Security status">—</span>
    <input class="waddr winaddr" placeholder="Search or enter URL" autocomplete="off" autocapitalize="off" spellcheck="false" aria-label="Window address bar">
    <button data-wact="go" class="primary">Go</button>
    <button data-wact="desk" title="Desktop site" aria-label="Toggle desktop site">Desk</button>
    <button data-wact="rust" title="Open in Rust Browser">Rust</button>
    <a class="btn winopen" target="_blank" rel="noopener" title="Open externally" aria-label="Open externally">${ICONS.external}</a>
    <button data-wact="touch" title="Touch mode" aria-label="Touch mode">${ICONS.touch}</button>
    <button data-wact="min" title="Minimize" aria-label="Minimize">${ICONS.minimize}</button>
    <button data-wact="small" title="Smaller" aria-label="Smaller">${ICONS.minus}</button>
    <button data-wact="big" title="Bigger" aria-label="Bigger">${ICONS.plus}</button>
    <button data-wact="close" class="primary" title="Close" aria-label="Close window">${ICONS.close}</button>
  </div>
  <div class="wsuggest" hidden></div>
  <div class="wbox winbox"><iframe class="wf" referrerpolicy="strict-origin-when-cross-origin" allow="autoplay; encrypted-media; fullscreen; picture-in-picture" allowfullscreen></iframe><div class="wload"><span class="wspin"></span>Loading…</div><div class="wtip">Site blocked iframe embedding — use ${ICONS.external} to open externally.</div><div class="wnative" hidden><span>GeckoView live surface</span><small class="sub">Hardware-accelerated native browser overlay</small></div><div class="wsusp" hidden><p>Tab suspended to conserve memory</p><button data-wact="resume" class="primary">Resume tab</button></div></div>
  <div class="grab"></div>`;

function winOf(el: HTMLElement | null): WinRec | null {
  if (!el) return null;
  const panel = el.closest('.panel') as HTMLElement | null;
  return wins.find((w) => w.o.element === panel) ?? null;
}

/** Horizontal camera forward, used for ring / compass / spawn maths. */
function horizFwd(): any {
  const f = new THREE.Vector3(0, 0, -1).applyQuaternion(camera.quaternion);
  f.y = 0;
  if (f.lengthSq() < 1e-6) f.set(0, 0, -1);
  return f.normalize();
}
function relYawOf(o: PanelObj): number {
  const f = horizFwd();
  return relativeYaw(f.x, f.z, o.position.x, o.position.z);
}

let rustBrowserAvailable = false;
let rustBrowserEngines: string[] = [];

async function probeRustBrowser(): Promise<void> {
  if (nativeBridge) return;
  try {
    const token = localStorage.getItem('visionxr-cast-token') || '';
    const r = await fetch('/api/browser/status', {
      cache: 'no-store',
      headers: token ? { 'x-visionxr-token': token } : {},
    });
    if (!r.ok) return;
    const data = await r.json();
    rustBrowserAvailable = data?.available === true;
    rustBrowserEngines = Array.isArray(data?.engines) ? data.engines : [];
    const btn = document.querySelector('#bNativeBrowser');
    if (btn && rustBrowserAvailable) {
      btn.textContent = `Open Rust Browser (${rustBrowserEngines.join(', ')})`;
    }
    if (!devP.element.hidden) renderDevStats();
  } catch {
    rustBrowserAvailable = false;
  }
}
void probeRustBrowser();

async function openRustBrowser(rawUrl: string): Promise<boolean> {
  const url = /^https?:\/\//i.test(rawUrl)
    ? rawUrl
    : resolveBrowserInput(rawUrl || DEFAULT_BROWSER_URL, {
        ...browserSettings,
        engineId: 'google',
      });
  if (!/^https?:\/\//i.test(url)) return false;
  try {
    const token = localStorage.getItem('visionxr-cast-token') || '';
    const r = await fetch('/api/browser/open', {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        ...(token ? { 'x-visionxr-token': token } : {}),
      },
      body: JSON.stringify({ url }),
    });
    if (r.ok) {
      toast('Opened in Rust Browser (visionxr-browser)');
      return true;
    }
  } catch {
    /* host unreachable or remote LAN caller */
  }
  return false;
}

function isLikelyIframeBlocked(url: string): boolean {
  return /^https?:\/\/(www\.)?(google\.com\/search|duckduckgo\.com|github\.com|youtube\.com\/watch)/i.test(
    url,
  );
}

function setSecurityBadge(el: HTMLElement | null, url: string, isSecure?: boolean): void {
  if (!el) return;
  const https = isSecure === true || /^https:\/\//i.test(url);
  const http = /^http:\/\//i.test(url);
  el.classList.toggle('secure', https);
  el.classList.toggle('insecure', !https && http);
  el.textContent = https ? 'HTTPS' : http ? 'HTTP' : 'Local';
}

function updateAddrSuggestions(container: HTMLElement | null, query: string, onPick: (url: string) => void): void {
  if (!container) return;
  const items = suggestAddresses(query, loadBookmarks(), browserHistory, 5);
  if (!items.length) {
    container.hidden = true;
    container.innerHTML = '';
    return;
  }
  container.innerHTML = items
    .map((b) => `<button type="button" data-url="${escHtml(b.url)}">${escHtml(b.name)} — ${escHtml(b.url)}</button>`)
    .join('');
  container.hidden = false;
  container.querySelectorAll('button').forEach((btn) => {
    btn.addEventListener('click', () => {
      const u = btn.getAttribute('data-url') || '';
      container.hidden = true;
      onPick(u);
    });
  });
}

function winLoad(w: WinRec, input: string, push = true): void {
  let u = resolveBrowserInput(input, browserSettings);
  // YouTube watch/shorts links cannot be framed — swap to the embed URL so
  // the video actually plays inside the floating 360° window. (Native
  // GeckoView loads the watch page directly, no swap needed there.)
  if (!nativeBridge) {
    const ytId = parseYouTubeId(u);
    if (ytId) u = embedUrl(ytId, location.origin);
  }
  w.url = u;
  w.suspended = false;
  w.lastUsed = performance.now();
  recordHistory(u, bookmarkName(u));
  const susp = w.o.element.querySelector('.wsusp') as HTMLElement | null;
  if (susp) susp.hidden = true;
  if (push) w.nav.push(u);
  const f = q(w.o, '.wf') as HTMLIFrameElement;
  const addr = q(w.o, '.winaddr') as HTMLInputElement;
  const load = q(w.o, '.wload') as HTMLElement;
  const sug = w.o.element.querySelector('.wsuggest') as HTMLElement | null;
  if (sug) sug.hidden = true;
  setSecurityBadge(w.o.element.querySelector('.wsecBadge'), u, w.isSecure);
  if (nativeBridge) {
    w.native = true;
    f.style.display = 'none';
    (q(w.o, '.wnative') as HTMLElement).hidden = false;
    addr.value = u;
    (q(w.o, '.winopen') as HTMLAnchorElement).href = u;
    load.style.display = 'flex';
    w.loading = true;
    const first = !w.nativeOpened;
    w.nativeOpened = true;
    void nativeBridge
      .request({ type: first ? 'open' : 'navigate', windowId: w.id, url: u })
      .then((ok) => {
        if (!ok) {
          w.loading = false;
          load.style.display = 'none';
          toast('GeckoView could not open this page — use external open or retry.');
        }
      });
    w.title = bookmarkName(u);
    w.o.element.title = w.title;
    return;
  }
  f.src = u;
  addr.value = u;
  (q(w.o, '.winopen') as HTMLAnchorElement).href = u;
  load.style.display = 'flex';
  f.onload = () => (load.style.display = 'none');
  if (isLikelyIframeBlocked(u)) {
    toast(
      rustBrowserAvailable
        ? 'Site blocks iframes — click "Rust" to open in full Rust Browser'
        : 'Site blocks iframes — click external open',
    );
  }
  w.title = bookmarkName(u);
  w.o.element.title = w.title;
}

function spawnWindow(
  input: string,
  opts: { push?: boolean; pos?: Vec3; dist?: number; silent?: boolean; title?: string } = {},
): WinRec | null {
  const u = resolveBrowserInput(input, browserSettings);
  if (!u) return null;
  const el = document.createElement('div');
  el.className = 'panel winpanel';
  el.style.width = '760px';
  el.innerHTML = WIN_HTML;
  const o = new CSS3DObject(el);
  o.userData.dist = opts.dist ?? 1250;
  o.userData.isWindow = true;
  (el as any)._obj = o;
  scene.add(o);
  panelList.push(o);
  const w: WinRec = {
    o,
    url: u,
    nav: new NavStack(),
    title: opts.title || bookmarkName(u),
    suspended: false,
    lastUsed: performance.now(),
    id: ++winSeq,
  };
  wins.push(w);

  if (opts.pos) {
    o.position.set(opts.pos.x, opts.pos.y, opts.pos.z);
  } else {
    // Spawn where the user is looking, at the next free 360° slot.
    const f = horizFwd();
    const rels = panelList
      .filter((p) => p !== o && !p.element.hidden)
      .map((p) => relativeYaw(f.x, f.z, p.position.x, p.position.z));
    // Spawn near where the user is looking. Crowded ring (all 8 panels
    // visible): a tighter 0.34 rad step keeps the new window inside the
    // forward view instead of pushing it behind the user.
    const off = pickWinSlot(rels, 0.34, 0.3);
    place(o, f.clone().applyAxisAngle(UP, off), o.userData.dist);
  }
  o.lookAt(0, 0, 0);
  if (panelsLocked) {
    o.userData.lockOff = o.position
      .clone()
      .normalize()
      .applyQuaternion(camera.quaternion.clone().invert());
  }

  winLoad(w, u, true);
  enforceWinBudget(w);
  const winAddr = q(o, '.winaddr') as HTMLInputElement;
  const winSug = o.element.querySelector('.wsuggest') as HTMLElement | null;
  winAddr.addEventListener('keydown', (ev: KeyboardEvent) => {
    if (ev.key === 'Enter') {
      ev.preventDefault();
      winLoad(w, winAddr.value);
    }
  });
  winAddr.addEventListener('input', () => {
    updateAddrSuggestions(winSug, winAddr.value, (picked) => winLoad(w, picked));
  });
  if (!opts.silent) {
    o.element.hidden = false;
    animateOpen(o.element, 260);
    toggleMenu(false);
    toggleLauncher(false);
    toast(`Opened window: ${bookmarkName(u)}`);
  }
  renderOverview();
  return w;
}

function closeWin(w: WinRec): void {
  const i = wins.indexOf(w);
  if (i < 0) return;
  if (w.native) nativeBridge?.fire({ type: 'close', windowId: w.id });
  if (flatO === w.o) flatOff();
  wins.splice(i, 1);
  const pi = panelList.indexOf(w.o);
  if (pi >= 0) panelList.splice(pi, 1);
  scene.remove(w.o);
  w.o.element.remove();
  saveLayout();
  renderOverview();
  toast('Window closed');
}
function closeAllWins(): void {
  for (const w of [...wins]) closeWin(w);
}

/** Unload a window's iframe (URL/history kept) to free memory/CPU. */
function suspendWin(w: WinRec): void {
  if (w.suspended) return;
  if (w.native) {
    nativeBridge?.fire({ type: 'minimize', windowId: w.id });
  }
  const f = q(w.o, '.wf') as HTMLIFrameElement;
  f.removeAttribute('src');
  w.suspended = true;
  const s = w.o.element.querySelector('.wsusp') as HTMLElement | null;
  if (s) s.hidden = false;
  (q(w.o, '.wload') as HTMLElement).style.display = 'none';
}

/** Reload a suspended window at its kept URL, then re-apply the budget. */
function resumeWin(w: WinRec): void {
  w.suspended = false;
  w.lastUsed = performance.now();
  const s = w.o.element.querySelector('.wsusp') as HTMLElement | null;
  if (s) s.hidden = true;
  if (w.native) {
    nativeBridge?.fire({ type: 'restore', windowId: w.id });
    void nativeBridge?.request({ type: 'setActive', windowId: w.id });
    enforceWinBudget(w);
    return;
  }
  winLoad(w, w.url, false);
  enforceWinBudget(w);
}

/** Keep at most browserSettings.maxActiveWins iframes loaded, oldest-used unload first. */
function enforceWinBudget(keep: WinRec): void {
  const loaded = wins
    .filter((x) => !x.suspended)
    .sort((a, b) => a.lastUsed - b.lastUsed);
  const victims = pickSuspendVictims(
    loaded.map((x) => x.id),
    keep.id,
    browserSettings.maxActiveWins,
  );
  for (const id of victims) {
    const w = wins.find((x) => x.id === id);
    if (w) suspendWin(w);
  }
}

// ------------------------------------------------- native GeckoView bridge
// When the Android app embeds this UI, window.VisionXRNative drives real
// GeckoView overlays (SpatialBrowserHost) instead of iframes. Absent
// bridge = standalone web build = iframe fallback (labelled in-panel).
let nativeBridge: NativeBridgeClient | null = null;
let webNativeActive = false;
const nativeRectKeys = new Map<number, string>();
let lastNativeRectSync = 0;
const WEB_PANEL_WIN_ID = 0;

function spawnNativeWindow(nativeId: number, url: string): void {
  const saved = nativeBridge;
  nativeBridge = null; // avoid winLoad opening a duplicate native session
  const w = spawnWindow(url, { silent: true });
  nativeBridge = saved;
  if (!w) return;
  const at = wins.indexOf(w);
  if (at >= 0) wins.splice(at, 1);
  w.id = nativeId;
  winSeq = Math.max(winSeq, nativeId);
  wins.push(w);
  w.native = true;
  w.nativeOpened = true;
  w.url = url;
  const f = q(w.o, '.wf') as HTMLIFrameElement;
  f.style.display = 'none';
  f.removeAttribute('src');
  (q(w.o, '.wnative') as HTMLElement).hidden = false;
  (q(w.o, '.wload') as HTMLElement).style.display = 'none';
  (q(w.o, '.winaddr') as HTMLInputElement).value = url;
  setSecurityBadge(w.o.element.querySelector('.wsecBadge'), url, w.isSecure);
  front(w.o);
  renderOverview();
  toast('Popup opened in a spatial GeckoView window');
}

let nativeDownloads: NativeDownloadItem[] = [];

function onNativeEvent(e: NativeStateEvent): void {
  if (e.type === 'popup' && e.windowId != null) {
    spawnNativeWindow(e.windowId, e.url || 'about:blank');
    return;
  }
  if (e.type === 'closed' && e.windowId != null) {
    const target = wins.find((x) => x.id === e.windowId);
    if (target) closeWin(target);
    return;
  }
  if (e.type === 'download') {
    if (e.status === 'progress') return;
    const msg = e.ok ? `Downloaded: ${e.name ?? 'file'}` : `Download failed: ${e.name ?? 'file'}`;
    pushNotif('Download', msg);
    toast(msg);
    if (nativeBridge) void nativeBridge.request({ type: 'listDownloads', windowId: WEB_PANEL_WIN_ID });
    return;
  }
  if (e.type === 'downloads' && e.items) {
    nativeDownloads = e.items;
    renderFilesList();
    return;
  }
  if (e.type === 'find') {
    if (e.found === false) toast('No matches found');
    else if (typeof e.current === 'number' && typeof e.total === 'number' && e.total >= 0) {
      toast(`Match ${e.current} of ${e.total}`);
    }
    return;
  }
  if (e.type !== 'state' || e.windowId == null) return;
  if (e.windowId === WEB_PANEL_WIN_ID) {
    const addr = q(web, '.waddr') as HTMLInputElement | null;
    if (addr && e.url) addr.value = e.url;
    if (e.url) setSecurityBadge(web.element.querySelector('.wsecBadge'), e.url, e.isSecure);
    const load = q(web, '.wload') as HTMLElement | null;
    if (load) load.style.display = e.loading ? 'flex' : 'none';
    if (e.error) {
      pushNotif('Browser', e.error);
      toast(e.error);
    }
    return;
  }
  const w = wins.find((x) => x.id === e.windowId);
  if (!w) return;
  if (e.url) {
    w.url = e.url;
    (q(w.o, '.winaddr') as HTMLInputElement).value = e.url;
    (q(w.o, '.winopen') as HTMLAnchorElement).href = e.url;
    setSecurityBadge(w.o.element.querySelector('.wsecBadge'), e.url, e.isSecure);
  }
  if (e.title) {
    w.title = e.title;
    w.o.element.title = e.title;
  }
  if (typeof e.isSecure === 'boolean') {
    w.isSecure = e.isSecure;
    setSecurityBadge(w.o.element.querySelector('.wsecBadge'), w.url, w.isSecure);
  }
  if (typeof e.desktopMode === 'boolean') {
    w.desktopMode = e.desktopMode;
    const deskBtn = w.o.element.querySelector('[data-wact="desk"]');
    deskBtn?.classList.toggle('sel', e.desktopMode);
  }
  w.loading = e.loading === true;
  (q(w.o, '.wload') as HTMLElement).style.display = w.loading ? 'flex' : 'none';
  if (e.error) {
    pushNotif('Browser', e.error);
    toast(e.error);
  }
  renderOverview();
}

nativeBridge = NativeBridgeClient.connect(onNativeEvent);

/** Mirror each native window's projected screen rect to its GeckoView
 *  overlay (~11 Hz, only when changed). Edge-on panels (rect much
 *  narrower than layout width) hide the overlay — a 2D native view
 *  cannot follow CSS3D perspective skew (documented limitation). */
function syncNativeRects(now: number): void {
  if (!nativeBridge || now - lastNativeRectSync < 90) return;
  lastNativeRectSync = now;
  const send = (id: number, panelEl: HTMLElement, hidden: boolean): void => {
    const box = panelEl.querySelector('.wbox') as HTMLElement | null;
    if (!box) return;
    const r = box.getBoundingClientRect();
    const layoutW = box.offsetWidth || r.width;
    const ratio = layoutW > 0 ? r.width / layoutW : 0;
    const visible =
      !hidden && !panelEl.classList.contains('minwin') && r.width > 24 && r.height > 24 && ratio > 0.45;
    const rect = {
      left: Math.round(r.left),
      top: Math.round(r.top),
      width: Math.max(0, Math.round(r.width)),
      height: Math.max(0, Math.round(r.height)),
      visible,
    };
    const key = `${rect.left},${rect.top},${rect.width},${rect.height},${visible ? 1 : 0}`;
    if (nativeRectKeys.get(id) === key) return;
    nativeRectKeys.set(id, key);
    nativeBridge!.fire({ type: 'rect', windowId: id, rect });
  };
  for (const w of wins) {
    if (w.native) send(w.id, w.o.element, w.o.element.hidden || w.suspended);
  }
  if (webNativeActive) send(WEB_PANEL_WIN_ID, web.element, web.element.hidden);
}

function runWinAct(b: HTMLElement): void {
  const w = winOf(b);
  if (!w) return;
  b.classList.add('flash');
  setTimeout(() => b.classList.remove('flash'), 180);
  const act = b.dataset.wact;
  if (act === 'back') {
    if (w.native) {
      void nativeBridge?.request({ type: 'goBack', windowId: w.id });
    } else {
      const prev = w.nav.back();
      if (prev) winLoad(w, prev, false);
      else toast('Nothing to go back to');
    }
  } else if (act === 'fwd') {
    if (w.native) {
      void nativeBridge?.request({ type: 'goForward', windowId: w.id });
    } else {
      const nxt = w.nav.forward();
      if (nxt) winLoad(w, nxt, false);
      else toast('Nothing to go forward to');
    }
  } else if (act === 'reload') {
    if (w.native) {
      void nativeBridge?.request({ type: w.loading ? 'stopLoading' : 'reload', windowId: w.id });
    } else {
      const f = q(w.o, '.wf') as HTMLIFrameElement;
      if (f.src) f.src = f.src;
    }
  } else if (act === 'go') {
    winLoad(w, (q(w.o, '.winaddr') as HTMLInputElement).value);
  } else if (act === 'desk') {
    if (w.native) {
      const next = !w.desktopMode;
      w.desktopMode = next;
      b.classList.toggle('sel', next);
      void nativeBridge?.request({ type: 'setDesktopMode', windowId: w.id, enabled: next });
      toast(next ? 'Desktop site enabled' : 'Mobile site enabled');
    } else {
      toast('Desktop user-agent toggle requires Android GeckoView');
    }
  } else if (act === 'rust') {
    const target = (q(w.o, '.winaddr') as HTMLInputElement).value.trim() || w.url || DEFAULT_BROWSER_URL;
    void openRustBrowser(target).then((ok) => {
      if (!ok) {
        const opened = window.open(target, '_blank', 'noopener');
        if (!opened) toast('Rust Browser is available on the laptop host (localhost).');
      }
    });
  } else if (act === 'min') {
    // Minimize = collapse the panel body AND suspend the tab (URL kept).
    const el = w.o.element;
    const min = el.classList.toggle('minwin');
    b.innerHTML = min ? ICONS.expand : ICONS.minimize;
    if (min) {
      suspendWin(w);
      toast('Window minimized — session suspended');
    } else {
      resumeWin(w);
    }
    renderOverview();
  } else if (act === 'resume') {
    resumeWin(w);
  } else if (act === 'touch') {
    flatOn(w.o);
  } else if (act === 'small') {
    resizeP(w.o, 1.18);
  } else if (act === 'big') {
    resizeP(w.o, 0.85);
  } else if (act === 'close') {
    closeWin(w);
  }
}

const KROWS = ['1234567890', 'qwertyuiop', 'asdfghjkl', 'zxcvbnm'];
const kb = makePanel(
  'kb',
  `<div class="kout"><span class="ktext"></span><i class="kcar"></i></div>
   ${KROWS.map((r) => `<div class="krow">${[...r].map((c) => `<button class="key" data-act="key" data-k="${c}">${c}</button>`).join('')}</div>`).join('')}
   <div class="krow"><button class="key" data-act="key" data-k=".">.</button><button class="key" data-act="key" data-k="/">/</button><button class="key wide" data-act="key" data-k=" ">space</button><button class="key" data-act="key" data-k="-">-</button><button data-act="bksp">⌫</button></div>
   <div class="krow"><button data-act="kClear">Clear</button><button data-act="kGo" class="kgo">Search / Go</button><button data-act="kYT">Play YT link</button><button data-act="kStock">Stock chart</button><button data-act="kClose">Close</button></div>`,
);
kb.element.hidden = true;

const PLAYLISTS: Array<[string, string]> = [
  ['Top Hits', '37i9dQZF1DXcBWIGoYBM5M'],
  ['Top 50 India', '37i9dQZEVXbLZ52XmnySJg'],
  ['Top 50 Global', '37i9dQZEVXbMDoHDwVN2F'],
  ['Lofi beats', '37i9dQZF1DWWQRwui0ExPn'],
];
const sp = makePanel(
  'sp',
  `<div class="wbar"><b style="font-size:22px;align-self:center;margin-right:auto;padding-left:6px">♫ Spotify</b><button data-act="flat" data-p="sp">👆 Touch</button><button data-act="spClose">Close</button></div>
   <div class="wbox" style="height:380px;background:#121212"><iframe class="spf" style="width:100%;height:100%;border:0" allow="autoplay; clipboard-write; encrypted-media; fullscreen; picture-in-picture" loading="lazy"></iframe></div>
   <div class="wlinks">${PLAYLISTS.map(([n, id]) => `<button data-act="spList" data-id="${id}">${n}</button>`).join('')}</div>`,
);
sp.element.hidden = true;
let spStarted = false;
function spInit(): void {
  if (spStarted) return;
  spStarted = true;
  q(sp, '.spf').src = `https://open.spotify.com/embed/playlist/${PLAYLISTS[0][1]}`;
}

const ps = makePanel(
  'ps',
  `<div class="wbar"><b style="font-size:22px;align-self:center;margin-right:auto;padding-left:6px">🎮 PS5</b>
    <button data-act="psCode">Enter code</button><button data-act="psClose">Close</button></div>
   <div class="scr"><canvas class="castC" width="1280" height="720"></canvas></div>
   <p class="sub psSt" style="margin:10px 6px 0">On your laptop open <b>cast.html</b> (served by the Rust host), start casting, then Menu → PS5 cast → type the code.</p>`,
);
ps.element.hidden = true;
const castV = document.createElement('video');
castV.playsInline = true;
castV.muted = true;
castV.autoplay = true;
castV.setAttribute('playsinline', '');
castV.style.cssText =
  'position:fixed;left:0;top:0;width:2px;height:2px;opacity:.01;pointer-events:none;z-index:-1';
document.body.appendChild(castV);
const castC = q(ps, '.castC') as HTMLCanvasElement;
const castX = castC.getContext('2d') as CanvasRenderingContext2D;
const psSt = (t: string): void => {
  q(ps, '.psSt').textContent = t;
};
let castPainting = false;
function paintCast(): void {
  if (castPainting) return;
  castPainting = true;
  const step = (): void => {
    if (ps.element.hidden) {
      // Panel hidden: stop burning video frames; cheap poll until reopened
      // (castConnect() re-entry is guarded by castPainting, so no dup loops).
      setTimeout(step, 400);
      return;
    }
    if (castV.readyState >= 2) {
      const vw = castV.videoWidth || 16;
      const vh = castV.videoHeight || 9;
      const k = Math.min(1280 / vw, 720 / vh);
      const w = vw * k;
      const h = vh * k;
      castX.fillStyle = '#000';
      castX.fillRect(0, 0, 1280, 720);
      castX.drawImage(castV, (1280 - w) / 2, (720 - h) / 2, w, h);
    }
    const av = castV as any;
    if (av.requestVideoFrameCallback) av.requestVideoFrameCallback(step);
    else requestAnimationFrame(step);
  };
  step();
}
async function castConnect(code: string): Promise<void> {
  if (!/^\d{4}$/.test(code)) return toast('Type the 4-digit code shown on the laptop');
  front(ps);
  psSt('Connecting via Rust host…');
  await connectCast(code, castV, psSt);
  paintCast();
}

const SYMS: Array<[string, string]> = [
  ['Apple', 'NASDAQ:AAPL'],
  ['Nvidia', 'NASDAQ:NVDA'],
  ['Tesla', 'NASDAQ:TSLA'],
  ['Bitcoin', 'BITSTAMP:BTCUSD'],
  ['Ethereum', 'BITSTAMP:ETHUSD'],
  ['USD/INR', 'FX_IDC:USDINR'],
  ['Gold', 'TVC:GOLD'],
  ['Crude oil', 'TVC:USOIL'],
];
const stocks = makePanel(
  'stocks',
  `<div class="wbar"><b class="stTitle" style="font-size:22px;align-self:center;margin-right:auto;padding-left:6px">Markets</b>
    <button data-act="stOverview">Market overview</button><button data-act="stClose">Close</button></div>
   <div class="wbox" style="background:#131722"><iframe class="stf" referrerpolicy="strict-origin-when-cross-origin"></iframe></div>
   <div class="wlinks">${SYMS.map(([n, s]) => `<button data-act="stSym" data-s="${s}" data-n="${n}">${n}</button>`).join('')}</div>`,
);
stocks.element.hidden = true;
function stockChart(sym: string, name: string): void {
  q(stocks, '.stTitle').textContent = name || sym;
  q(stocks, '.stf').src =
    'https://s.tradingview.com/widgetembed/?symbol=' +
    encodeURIComponent(sym) +
    '&interval=D&theme=dark&style=1&locale=in&hidesidetoolbar=1&symboledit=1&saveimage=0&withdateranges=1';
}
function stockOverview(): void {
  q(stocks, '.stTitle').textContent = 'Markets';
  const cfg = {
    colorTheme: 'dark',
    dateRange: '1D',
    showChart: true,
    locale: 'en',
    isTransparent: false,
    width: '100%',
    height: '100%',
    tabs: [
      {
        title: 'US',
        symbols: [
          { s: 'NASDAQ:AAPL', d: 'Apple' },
          { s: 'NASDAQ:NVDA', d: 'Nvidia' },
          { s: 'NASDAQ:MSFT', d: 'Microsoft' },
          { s: 'NASDAQ:TSLA', d: 'Tesla' },
        ],
      },
      {
        title: 'Crypto',
        symbols: [
          { s: 'BITSTAMP:BTCUSD', d: 'Bitcoin' },
          { s: 'BITSTAMP:ETHUSD', d: 'Ethereum' },
        ],
      },
    ],
  };
  q(stocks, '.stf').src =
    'https://s.tradingview.com/embed-widget/market-overview/?locale=en#' +
    encodeURIComponent(JSON.stringify(cfg));
}

const clockP = makePanel('clock', `<div class="clk"><b class="t">--:--</b><span class="d"></span></div>`);
const wxP = makePanel(
  'wx',
  `<div class="wx"><div class="wxTop"><b class="wxT">--°</b><span class="wxI">⛅</span></div>
   <div id="wxC" class="wxC">Getting weather…</div><div class="sub wxL"></div><div class="hrs wxH"></div></div>`,
);

// ---------------------------------------------------------- Notes app
const NOTES_KEY = 'visionxr-notes';
const notesP = makePanel(
  'notes',
  `<div class="noteWrap"><textarea class="noteText" rows="7" placeholder="Notes likhun… auto-save (ei device-e)" spellcheck="false"></textarea>
   <div class="row" style="margin-top:8px"><span class="sub noteCount" style="align-self:center">0 words</span><button data-act="noteClear">Clear</button><button data-act="noteDone" class="kgo">Done</button></div></div>`,
);
notesP.element.hidden = true;
{
  const ta = q(notesP, '.noteText') as HTMLTextAreaElement;
  const count = q(notesP, '.noteCount') as HTMLElement;
  try {
    ta.value = parseNotes(localStorage.getItem(NOTES_KEY));
  } catch {
    ta.value = '';
  }
  const upd = (): void => {
    count.textContent = `${noteWordCount(ta.value)} words`;
  };
  upd();
  ta.addEventListener('input', () => {
    upd();
    try {
      localStorage.setItem(NOTES_KEY, serializeNotes(ta.value));
    } catch {
      /* storage unavailable */
    }
  });
}

// ------------------------------------------------------ Calculator app
let calcState: CalcState = calcInitial();
const calcP = makePanel(
  'calc',
  `<div class="calcWrap"><div class="calcDisp">0</div>
   ${[
     [['C', 'C'], ['⌫', 'back'], ['÷', '/']],
     [['7', '7'], ['8', '8'], ['9', '9'], ['×', '*']],
     [['4', '4'], ['5', '5'], ['6', '6'], ['−', '-']],
     [['1', '1'], ['2', '2'], ['3', '3'], ['+', '+']],
     [['0', '0'], ['.', '.'], ['=', '=']],
   ]
     .map(
       (r) =>
         `<div class="krow">${r.map(([label, k]) => `<button class="key calcKey${k === '=' ? ' kgo' : ''}" data-act="calcKey" data-k="${k}">${label}</button>`).join('')}</div>`,
     )
     .join('')}</div>`,
);
calcP.element.hidden = true;
function renderCalc(): void {
  (q(calcP, '.calcDisp') as HTMLElement).textContent = calcState.display;
}

// --------------------------------------------------------- Gallery app
const galP = makePanel(
  'gal',
  `<input type="file" class="galInput" accept="image/*" multiple hidden>
   <div class="row"><button data-act="galPick" class="kgo">🖼 Pick photos</button><span class="sub galCount" style="align-self:center">No photos yet</span></div>
   <div class="galGrid"></div>`,
);
galP.element.hidden = true;
(q(galP, '.galInput') as HTMLInputElement).addEventListener('change', (ev: Event) => {
  const input = ev.target as HTMLInputElement;
  const grid = q(galP, '.galGrid') as HTMLElement;
  const files = Array.from(input.files ?? []).filter((f) => f.type.startsWith('image/'));
  for (const f of files.slice(0, 24)) {
    const img = document.createElement('img');
    img.src = URL.createObjectURL(f);
    img.alt = f.name;
    img.className = 'galImg';
    grid.prepend(img);
  }
  const n = grid.querySelectorAll('img').length;
  (q(galP, '.galCount') as HTMLElement).textContent = n ? `${n} photo(s) — session only` : 'No photos yet';
  input.value = '';
});

// ------------------------------------------------------ Files / Downloads app
const filesP = makePanel(
  'files',
  `<div class="panelHeader"><b>${ICONS.folder} Files &amp; Downloads</b><div class="row" style="gap:6px"><button data-act="filesPick" class="primary">Inspect local</button><button class="iconBtn" data-act="filesClose" aria-label="Close files">×</button></div></div>
   <input type="file" class="filesInput" multiple hidden>
   <div class="fileList"></div>`,
);
filesP.element.hidden = true;
let localInspectedFiles: Array<{ name: string; meta: string }> = [];
function renderFilesList(): void {
  const list = filesP.element.querySelector('.fileList') as HTMLElement | null;
  if (!list) return;
  const rows: string[] = [];
  for (const d of nativeDownloads) {
    const kb = d.sizeBytes && d.sizeBytes > 0 ? `${(d.sizeBytes / 1024).toFixed(1)} KB` : '';
    rows.push(`<div class="fileRow"><div><strong>${escHtml(d.name)}</strong><small>${escHtml([d.status || 'completed', kb].filter(Boolean).join(' · '))}</small></div><span class="wsecBadge">Download</span></div>`);
  }
  for (const f of localInspectedFiles) {
    rows.push(`<div class="fileRow"><div><strong>${escHtml(f.name)}</strong><small>${escHtml(f.meta)}</small></div><span class="wsecBadge">Local</span></div>`);
  }
  list.innerHTML = rows.length
    ? rows.join('')
    : '<p class="sub" style="margin:6px 2px">No downloads or selected files yet. Downloads from Android GeckoView appear here automatically.</p>';
}
renderFilesList();
(q(filesP, '.filesInput') as HTMLInputElement).addEventListener('change', (ev: Event) => {
  const input = ev.target as HTMLInputElement;
  const picked = Array.from(input.files ?? []);
  localInspectedFiles = picked.slice(0, 30).map((f) => ({
    name: f.name,
    meta: `${f.type || 'file'} · ${(f.size / 1024).toFixed(1)} KB`,
  }));
  renderFilesList();
  input.value = '';
});

// --------------------------------------------------- Developer Workspace app
const devP = makePanel(
  'dev',
  `<div class="panelHeader"><b>${ICONS.terminal} Developer Workspace</b><button class="iconBtn" data-act="devClose" aria-label="Close developer workspace">×</button></div>
   <div class="listStack devStats"></div>
   <div class="row" style="margin-top:10px">
     <button data-act="openChip" data-mode="win" data-u="http://127.0.0.1:3000/">Local :3000</button>
     <button data-act="openChip" data-mode="win" data-u="http://127.0.0.1:5173/">Vite :5173</button>
     <button data-act="openChip" data-mode="win" data-u="http://127.0.0.1:8080/">Server :8080</button>
   </div>`,
);
devP.element.hidden = true;
function renderDevStats(): void {
  const box = devP.element.querySelector('.devStats') as HTMLElement | null;
  if (!box) return;
  const items: Array<[string, string]> = [
    [
      'Browser engine',
      nativeBridge
        ? 'Mozilla GeckoView 145 (native overlay)'
        : rustBrowserAvailable
          ? `Rust Browser (${rustBrowserEngines.join(', ')}) + iframe panel`
          : 'Web iframe fallback (standalone)',
    ],
    ['Native bridge', nativeBridge ? 'Connected (v2)' : 'Not detected'],
    ['Spatial windows', `${wins.length} open · ${wins.filter((w) => !w.suspended).length} active`],
    ['Performance', `${perfLabel(perfProfile)} · ${fps} fps · DPR ${DPR}`],
    ['Environment', `${vrEnvById(vrEnv).name} · ${camLive() ? 'Camera live' : 'Camera off'}`],
    ['Origin', `${location.origin || 'unknown'} (${isSecureContext ? 'Secure' : 'Insecure'})`],
  ];
  box.innerHTML = items
    .map(([k, v]) => `<div class="fileRow"><strong>${escHtml(k)}</strong><small>${escHtml(v)}</small></div>`)
    .join('');
}

function tickClock(): void {
  const d = new Date();
  q(clockP, '.t').textContent = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  q(clockP, '.d').textContent = d.toLocaleDateString([], {
    weekday: 'long',
    day: 'numeric',
    month: 'short',
  });
}
tickClock();
setInterval(tickClock, 5000);

function place(o: PanelObj, dir: any, dist: number): void {
  o.position.copy(dir).normalize().multiplyScalar(dist);
  o.lookAt(0, 0, 0);
}
function layout(): void {
  const f = flatFwd();
  const yaw = (base: any, a: number): any => base.clone().applyAxisAngle(UP, a);
  place(vid, fwd(), vid.userData.dist);
  place(info, yaw(f, -1.3), info.userData.dist);
  place(web, yaw(f, -0.7), web.userData.dist);
  place(clockP, yaw(f, 0.6).add(new THREE.Vector3(0, 0.22, 0)), clockP.userData.dist);
  place(wxP, yaw(f, 0.6).add(new THREE.Vector3(0, -0.2, 0)), wxP.userData.dist);
}
/**
 * 360° display layout: every panel is anchored in the world around the
 * user (not on the screen), so turning the phone reveals them all.
 * Fixed panels only — spawned "open anything" windows keep their place.
 */
function layout360(): void {
  const f = new THREE.Vector3(0, 0, -1).applyQuaternion(camera.quaternion);
  f.y = 0;
  if (f.lengthSq() < 1e-6) f.set(0, 0, -1);
  f.normalize();
  // Heavy optional screens (stocks/spotify/PS5) stay hidden until opened
  // from the menu: fewer live iframes composited while the phone turns is
  // the single biggest GPU win on a phone.
  const optional = new Set<PanelId>(['stocks', 'sp', 'ps']);
  for (const slot of RING360_LAYOUT) {
    const o = panels.get(slot.id);
    if (!o) continue;
    o.element.hidden = optional.has(slot.id);
    o.userData.prev = null;
    const dir = f.clone().applyAxisAngle(UP, slot.yaw);
    dir.y = slot.y ?? 0;
    place(o, dir, o.userData.dist);
  }
  kb.element.hidden = true;
}
function resizeP(o: PanelObj, k: number): void {
  o.userData.dist = resizePanelDistance(o.userData.dist, k);
  place(o, o.position.clone(), o.userData.dist);
}
function front(o: PanelObj): void {
  o.element.hidden = false;
  toggleMenu(false);
  if ((o as any) === web && webNativeActive) {
    nativeBridge?.fire({ type: 'restore', windowId: WEB_PANEL_WIN_ID });
  }
  const w = wins.find((x) => x.o === o);
  if (w && w.suspended) resumeWin(w);
  else if (w) {
    w.lastUsed = performance.now();
    enforceWinBudget(w);
  }
  place(o, flatFwd(), o.userData.dist);
}

// ------------------------------------------------------------------ weather
async function loadWeather(): Promise<void> {
  let lat = 11.0168;
  let lon = 76.9558;
  let name = 'Coimbatore';
  try {
    const p = await new Promise<GeolocationPosition>((ok, no) =>
      navigator.geolocation.getCurrentPosition(ok, no, { timeout: 8000, maximumAge: 600000 }),
    );
    lat = p.coords.latitude;
    lon = p.coords.longitude;
    name = '';
  } catch {
    /* keep default */
  }
  try {
    const r = await fetch(forecastUrl(lat, lon));
    const d = await r.json();
    const c = d.current;
    const info = wmoInfo(c.weather_code);
    q(wxP, '.wxT').textContent = `${Math.round(c.temperature_2m)}°`;
    q(wxP, '.wxI').textContent = info.icon;
    q(wxP, '.wxC').textContent = `${info.label} · H ${Math.round(d.daily.temperature_2m_max[0])}° L ${Math.round(d.daily.temperature_2m_min[0])}°`;
    const hrs = nextHours(d.hourly.time, d.hourly.weather_code, d.hourly.temperature_2m, c.time);
    q(wxP, '.wxH').innerHTML = hrs
      .map((h) => `<div>${h.hour}<i>${h.icon}</i>${h.tempC}°</div>`)
      .join('');
    if (!name) {
      try {
        const g = await (
          await fetch(
            `https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=${lat}&longitude=${lon}&localityLanguage=en`,
          )
        ).json();
        name = g.city || g.locality || g.principalSubdivision || 'Your location';
      } catch {
        name = 'Your location';
      }
    }
    q(wxP, '.wxL').textContent = `${name} · Humidity ${c.relative_humidity_2m}% · Wind ${Math.round(c.wind_speed_10m)} km/h`;
  } catch {
    q(wxP, '.wxC').textContent = 'Weather unavailable right now';
  }
}

// ------------------------------------------------------------------ YouTube
let ytState = -1;
let ytTime = 0;
let muted = true;
let ytId = '';
const yt = (): HTMLIFrameElement => q(vid, '.yt') as HTMLIFrameElement;
function ytCmd(func: string, args: unknown[] = []): void {
  yt().contentWindow?.postMessage(ytCommand(func, args), '*');
}
function syncBtns(): void {
  q(vid, '.playB').textContent = ytState === YT_PLAYING ? '⏸ Pause' : '▶ Play';
  q(vid, '.muteB').textContent = muted ? '🔊 Sound on' : '🔇 Mute';
}
function loadYT(id: string): void {
  ytId = id;
  muted = true;
  ytState = -1;
  ytTime = 0;
  const f = yt();
  f.onload = () =>
    f.contentWindow?.postMessage(JSON.stringify({ event: 'listening', id: 1, channel: 'widget' }), '*');
  f.src = embedUrl(id, location.origin);
  syncBtns();
}
addEventListener('message', (e: MessageEvent) => {
  if (!isYouTubeOrigin(e.origin)) return;
  let d: any;
  try {
    d = typeof e.data === 'string' ? JSON.parse(e.data) : null;
  } catch {
    return;
  }
  const i = d?.info;
  if (!i || typeof i !== 'object') return;
  if ('playerState' in i) ytState = i.playerState;
  if ('currentTime' in i) ytTime = i.currentTime;
  if ('muted' in i) muted = i.muted;
  syncBtns();
});

// -------------------------------------------------------------------- space
// 360° is the only mode now: panels always live in a world-anchored ring.
// The old screen-locked room / VR toggle / separate space world are gone;
// the environment picker (camera pass, Aurora, Sunset, space, studio) is
// what changes the surroundings.
let world: 'room' | 'space' | 'vr' = 'vr';
const stars = Array.from({ length: 900 }, () => ({
  az: Math.random() * Math.PI * 2,
  el: (Math.random() - 0.5) * Math.PI,
  a: Math.random() * 0.7 + 0.3,
  s: Math.random() * 1.6 + 0.3,
}));
function drawEnv(): void {
  ex.fillStyle = '#03050b';
  ex.fillRect(0, 0, W, H);
  const yaw = camera.quaternion ? yawOfVec(fwd()) : 0;
  const pitch = Math.asin(clamp(fwd().y, -1, 1));
  const fl = focal();
  ex.fillStyle = '#fff';
  for (const s of stars) {
    let dAz = s.az - yaw;
    while (dAz > Math.PI) dAz -= Math.PI * 2;
    while (dAz < -Math.PI) dAz += Math.PI * 2;
    const x = W / 2 + Math.tan(dAz) * fl;
    const y = H / 2 - Math.tan(s.el - pitch) * fl;
    if (x < -5 || x > W + 5 || y < -5 || y > H + 5) continue;
    ex.globalAlpha = s.a;
    ex.fillRect(x, y, s.s, s.s);
  }
  ex.globalAlpha = 1;
}
function yawOfVec(v: any): number {
  const p: Vec3 = { x: v.x, y: v.y, z: v.z };
  return yawOf(p);
}
// --------------------------------------------------------------- 360° VR
// Apple-Vision-style spatial display: the phone becomes a window into a
// 360° environment (real room passthrough or a procedural sky), with every
// panel and opened window anchored around the user in world space.
let vrEnv: VrEnvId = 'pass';
try {
  const storedEnv = localStorage.getItem('visionxr-vr-env');
  if (storedEnv) vrEnv = vrEnvById(storedEnv).id;
} catch {
  /* storage unavailable */
}
let wakeLock: any = null;

function syncVrVisuals(): void {
  const virtual = world === 'vr' && vrEnv !== 'pass';
  cam.style.opacity = world === 'space' || virtual ? '0' : '1';
  env.style.display = world === 'space' ? 'block' : 'none';
  const bg = $('#bg3d');
  bg.style.display = virtual ? 'block' : 'none';
  if (virtual) {
    if (!vrSky)
      vrSky = createVrSky(
        bg as HTMLCanvasElement,
        PHONE_LIKE ? PERF.skyRatioPhone : PERF.skyRatioDesktop,
      );
    vrSky?.setEnv(vrEnv);
    vrSky?.setSize(W, H);
  }
  for (const b of $$('[data-act="vrEnv"]')) {
    b.classList.toggle('sel', (b as HTMLElement).dataset.e === vrEnv);
  }
}

function setWorld(m: 'room' | 'space' | 'vr'): void {
  world = m;
  syncVrVisuals();
  const bRoom = document.querySelector('#bRoom');
  if (bRoom) bRoom.classList.toggle('sel', m === 'room' && vrEnv === 'pass');
  const bSpace = document.querySelector('#bSpace');
  if (bSpace) bSpace.classList.toggle('sel', m === 'space');
  const compass = document.querySelector('#compass') as HTMLElement | null;
  // The compass is a permanent 360° HUD element; the launcher lives in the Dock.
  if (compass) compass.hidden = false;
  toggleLauncher(false);
}

// Compass: one marker per visible panel/window on a 360° strip, so the user
// always knows where the screens are around them.
const cMarks = document.querySelector('#cMarks') as HTMLElement;
const compassMarks: Array<{ o: PanelObj; el: HTMLElement }> = [];
let compassSig = '';
let compassT = 0;
function compassIconFor(o: PanelObj): string {
  if (wins.some((w) => w.o === o)) return '🌐';
  switch (o.panelId as PanelId) {
    case 'vid': return '▶';
    case 'web': return '🌐';
    case 'clock': return '🕐';
    case 'wx': return '☀';
    case 'stocks': return '📈';
    case 'sp': return '♫';
    case 'ps': return '🎮';
    case 'info': return '🖐';
    default: return '▫';
  }
}
function updateCompass(): void {
  if (world !== 'vr') return;
  // Moving DOM markers is cheap but not free; 10 Hz is plenty for a strip.
  const now = performance.now();
  if (now - compassT < 100) return;
  compassT = now;
  const visible = panelList.filter((o) => !(o.element as HTMLElement).hidden);
  const sig = visible.map((o) => (wins.some((w) => w.o === o) ? 'w' : String(o.panelId))).join('|');
  if (sig !== compassSig) {
    compassSig = sig;
    cMarks.innerHTML = '';
    compassMarks.length = 0;
    for (const o of visible) {
      const el = document.createElement('span');
      el.className = 'cmark';
      el.textContent = compassIconFor(o);
      cMarks.appendChild(el);
      compassMarks.push({ o, el });
    }
  }
  for (const m of compassMarks) {
    const rel = relYawOf(m.o);
    m.el.style.left = `${(compassX(rel) * 100).toFixed(1)}%`;
    m.el.classList.toggle('off', Math.abs(rel) > Math.PI * 0.72);
  }
}

async function requestWakeLock(): Promise<void> {
  try {
    const nav = navigator as any;
    if ('wakeLock' in nav && document.visibilityState === 'visible') {
      wakeLock = await nav.wakeLock.request('screen');
    }
  } catch {
    /* unsupported / denied */
  }
}

function requestImmersive(): void {
  if (!PHONE_LIKE) return;
  try {
    if (!document.fullscreenElement) {
      const p = document.documentElement.requestFullscreen?.();
      if (p) void p.catch(() => undefined);
    }
  } catch {
    /* iOS Safari has no fullscreen */
  }
}

function enterVr(): void {
  if (flatO) flatOff();
  // Recenter look offsets so the ring is built around where the phone is
  // actually pointing, and snap the camera so the layout is exact.
  lookYaw = 0;
  lookPitch = 0;
  mouseYaw = 0;
  mousePitch = 0;
  updCam();
  camera.quaternion.copy(qTarget);
  camera.updateMatrixWorld();
  setWorld('vr');
  layout360();
  setPanelsLocked(false);
  syncVrVisuals();
  requestImmersive();
  void requestWakeLock();
  toast(`360° display (${vrEnvById(vrEnv).name}) — phone ghuriye charidike dekhen · ＋ Open diye jekono kichu khulun`);
}

function setVrEnv(id: VrEnvId): void {
  vrEnv = id;
  try {
    localStorage.setItem('visionxr-vr-env', id);
  } catch {
    /* storage unavailable */
  }
  if (world !== 'vr') enterVr();
  else syncVrVisuals();
  const e = vrEnvById(id);
  toast(`360° environment: ${e.icon} ${e.name}`);
}

// ------------------------------------------------------------- 3D objects
const objects: any[] = [];
const std = (color: number, o: any = {}): any =>
  new THREE.MeshStandardMaterial({ color, roughness: 0.35, metalness: 0.2, ...o });
const MAKERS: Array<[string, () => any]> = [
  [
    'Planet',
    () => {
      const g = new THREE.Group();
      g.add(new THREE.Mesh(new THREE.SphereGeometry(100, 48, 32), std(0x3d7cff, { roughness: 0.6 })));
      const ring = new THREE.Mesh(
        new THREE.RingGeometry(140, 205, 72),
        std(0xffc46b, { side: THREE.DoubleSide, transparent: true, opacity: 0.75 }),
      );
      ring.rotation.x = -1.2;
      g.add(ring);
      const moon = new THREE.Mesh(new THREE.SphereGeometry(22, 24, 16), std(0xdddddd));
      moon.userData.orbit = 260;
      g.add(moon);
      g.userData.moon = moon;
      return g;
    },
  ],
  [
    'Rocket',
    () => {
      const g = new THREE.Group();
      const red = std(0xff3b4e);
      g.add(new THREE.Mesh(new THREE.CylinderGeometry(42, 42, 190, 32), std(0xf2f4f8, { metalness: 0.4 })));
      const nose = new THREE.Mesh(new THREE.ConeGeometry(42, 95, 32), red);
      nose.position.y = 142;
      g.add(nose);
      const win = new THREE.Mesh(new THREE.SphereGeometry(17, 20, 14), std(0x5ee0ff, { metalness: 0.6, roughness: 0.1 }));
      win.position.set(0, 40, 36);
      g.add(win);
      for (let i = 0; i < 3; i++) {
        const fin = new THREE.Mesh(new THREE.BoxGeometry(6, 70, 55), red);
        const a = (i * Math.PI * 2) / 3;
        fin.position.set(Math.sin(a) * 52, -80, Math.cos(a) * 52);
        fin.rotation.y = a;
        g.add(fin);
      }
      const flame = new THREE.Mesh(
        new THREE.ConeGeometry(30, 80, 24),
        new THREE.MeshBasicMaterial({ color: 0xffa531 }),
      );
      flame.position.y = -135;
      flame.rotation.x = Math.PI;
      g.add(flame);
      g.userData.flame = flame;
      return g;
    },
  ],
  ['Knot', () => new THREE.Group().add(new THREE.Mesh(new THREE.TorusKnotGeometry(85, 26, 180, 24), std(0xff4fd8, { metalness: 0.7, roughness: 0.2 })))],
  ['Crystal', () => new THREE.Group().add(new THREE.Mesh(new THREE.IcosahedronGeometry(115, 0), std(0x5ee0ff, { flatShading: true, metalness: 0.3, roughness: 0.1, transparent: true, opacity: 0.9 })))],
  [
    'Donut',
    () => {
      const g = new THREE.Group();
      g.add(new THREE.Mesh(new THREE.TorusGeometry(90, 45, 32, 64), std(0xc98a4b, { roughness: 0.8 })));
      const icing = new THREE.Mesh(new THREE.TorusGeometry(90, 47, 32, 64, Math.PI * 2), std(0xff7eb8, { roughness: 0.4 }));
      icing.scale.z = 0.55;
      icing.position.z = 14;
      g.add(icing);
      return g;
    },
  ],
];
let nextObj = 0;
function addObject(kind?: number): any {
  const k = kind === undefined ? nextObj++ % MAKERS.length : kind;
  const [name, make] = MAKERS[k];
  const g = make();
  g.userData.isRoot = true;
  g.userData.spin = true;
  g.userData.kind = k;
  if (kind !== undefined) {
    glScene.add(g);
    objects.push(g);
    return g;
  }
  const dir = fwd().applyAxisAngle(UP, ((objects.length % 3) - 1) * 0.12);
  g.position.copy(dir.normalize()).multiplyScalar(850);
  g.scale.setScalar(0.7);
  g.rotation.set(0.3, 0, 0);
  glScene.add(g);
  objects.push(g);
  toast(`${name} added. Pinch + hold to spin it`);
  return g;
}
const ray = new THREE.Raycaster();
function objAt(x: number, y: number): any | null {
  if (!objects.length) return null;
  ray.setFromCamera(new THREE.Vector2((x / W) * 2 - 1, -(y / H) * 2 + 1), camera);
  const hit = ray.intersectObjects(objects, true)[0];
  if (!hit) return null;
  let o = hit.object;
  while (o && !o.userData.isRoot) o = o.parent;
  return o;
}
function animObjects(dt: number, t: number): void {
  for (const o of objects) {
    if (o.userData.spin) o.rotation.y += dt * 0.5;
    const m = o.userData.moon;
    if (m) m.position.set(Math.cos(t * 0.8) * 260, Math.sin(t * 0.8) * 40, Math.sin(t * 0.8) * 260);
    const f = o.userData.flame;
    if (f) f.scale.y = 0.8 + Math.sin(t * 30) * 0.2;
  }
}

// --------------------------------------------------------------------- modes
type Mode = 'ui' | 'draw' | 'game';
let mode: Mode = 'ui';
function setMode(m: Mode): void {
  if (mode === 'game' && m !== 'game') endGame();
  mode = m;
  $('#drawBar').hidden = m !== 'draw';
  $('#gameBar').hidden = m !== 'game';
  toggleMenu(false);
}

// Air draw (V2 web: screen-space strokes on the fx canvas)
interface Stroke {
  color: string;
  line: boolean;
  pts: Pt[];
}
const strokes: Stroke[] = [];
let stroke: Stroke | null = null;
let penColor = '#5ee0ff';
let penLine = false;

// Pop game (V2 web: screen-space balloons on fx; logic from drawGame.ts)
interface GameBalloon extends Balloon {
  vy: number;
}
const balloons: GameBalloon[] = [];
let particles: Particle[] = [];
let game: { t: number; score: number; spawn: number } | null = null;
function startGame(): void {
  setMode('game');
  balloons.length = 0;
  game = { t: 60, score: 0, spawn: 0 };
  toast('Touch balloons with your fingertip!');
}
function spawnBalloon(): void {
  balloons.push({
    x: 40 + Math.random() * (W - 80),
    y: H + 40,
    r: 26 + Math.random() * 16,
    hue: Math.random() * 360,
    life: 0,
    vy: 45 + Math.random() * 50,
  });
}
function updGame(dt: number, tips: Pt[]): void {
  if (!game) return;
  const elapsed = 60 - game.t;
  game.t -= dt;
  game.spawn -= dt;
  if (game.spawn <= 0) {
    spawnBalloon();
    game.spawn = spawnInterval(elapsed);
  }
  for (let i = balloons.length - 1; i >= 0; i--) {
    const b = balloons[i];
    b.life += dt;
    b.y -= b.vy * dt;
    b.x += Math.sin(b.life * 2 + b.hue) * 12 * dt;
    if (b.y < -60 || b.life > 12) {
      balloons.splice(i, 1);
      continue;
    }
    if (balloonPopped(b, tips)) {
      game.score++;
      particles.push(...burst(b.x, b.y, `hsl(${b.hue} 85% 58%)`, Math.random));
      balloons.splice(i, 1);
    }
  }
  $('#score').textContent = `${game.score} popped · ${Math.ceil(game.t)}s`;
  if (game.t <= 0) setMode('ui');
}
function endGame(): void {
  if (!game) return;
  let best = 0;
  try {
    best = bestScore(Number(localStorage.getItem('visionxr-best') || 0), game.score);
    localStorage.setItem('visionxr-best', String(best));
  } catch {
    best = game.score;
  }
  toast(`Game over! ${game.score} popped · Best ${best}`);
  balloons.length = 0;
  game = null;
}
let fxPainted = false;
function drawFx(dt: number): void {
  const active = strokes.length > 0 || (mode === 'game' && balloons.length > 0) || particles.length > 0;
  if (!active) {
    // Animating an empty full-screen canvas every frame is pure fill-rate
    // waste on a phone; clear once when the last stroke/particle disappears.
    if (fxPainted) {
      fx.clearRect(0, 0, W, H);
      fxPainted = false;
    }
    return;
  }
  fxPainted = true;
  fx.clearRect(0, 0, W, H);
  fx.lineCap = 'round';
  fx.lineJoin = 'round';
  for (const s of strokes) {
    if (s.pts.length < 2) continue;
    for (const [lw, alpha, col] of [
      [22, 0.25, s.color],
      [8, 1, s.color],
      [3, 0.9, '#fff'],
    ] as Array<[number, number, string]>) {
      fx.globalAlpha = alpha;
      fx.strokeStyle = col;
      fx.lineWidth = lw;
      fx.beginPath();
      s.pts.forEach((p, i) => (i ? fx.lineTo(p.x, p.y) : fx.moveTo(p.x, p.y)));
      fx.stroke();
    }
  }
  fx.globalAlpha = 1;
  if (mode === 'game') {
    for (const b of balloons) {
      fx.fillStyle = `hsl(${b.hue} 85% 58%)`;
      fx.beginPath();
      fx.arc(b.x, b.y, b.r, 0, 7);
      fx.fill();
      fx.strokeStyle = 'rgba(255,255,255,.7)';
      fx.beginPath();
      fx.moveTo(b.x, b.y + b.r);
      fx.lineTo(b.x + 6, b.y + b.r + 22);
      fx.stroke();
    }
  }
  particles = stepParticles(particles, dt);
  for (const p of particles) {
    fx.globalAlpha = Math.max(0, p.life / p.maxLife);
    fx.fillStyle = p.color;
    fx.beginPath();
    fx.arc(p.x, p.y, 4, 0, 7);
    fx.fill();
  }
  fx.globalAlpha = 1;
}

// -------------------------------------------------------------------- actions
// --------------------------------------------------------- OS sheets & state
interface NotifEntry {
  id: number;
  title: string;
  body: string;
  time: string;
  read: boolean;
}
const notifs: NotifEntry[] = [];
let notifSeq = 0;

function pushNotif(title: string, body: string): void {
  notifs.unshift({
    id: ++notifSeq,
    title,
    body,
    time: new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
    read: false,
  });
  while (notifs.length > 30) notifs.pop();
  renderNotifs();
}

function renderNotifs(): void {
  const list = document.querySelector('#notifList') as HTMLElement | null;
  const dot = document.querySelector('#notifDot') as HTMLElement | null;
  const unread = notifs.some((n) => !n.read);
  if (dot) dot.hidden = !unread;
  if (!list) return;
  if (!notifs.length) {
    list.innerHTML = '<p class="sub" style="margin:4px 2px">No notifications yet.</p>';
    return;
  }
  list.innerHTML = notifs
    .map(
      (n) =>
        `<div class="notifItem"><div><strong>${escHtml(n.title)}</strong><small>${escHtml(n.body)}</small></div><small>${escHtml(n.time)}</small></div>`,
    )
    .join('');
}

function renderOverview(): void {
  const list = document.querySelector('#overviewList') as HTMLElement | null;
  if (!list) return;
  const rows: string[] = [];
  for (const w of wins) {
    rows.push(
      `<div class="ovItem"><div><strong>${escHtml(w.title || bookmarkName(w.url))}</strong><small>${escHtml(w.suspended ? 'Suspended' : w.native ? 'GeckoView live' : 'Web iframe')}</small></div><div class="row" style="flex:0 0 auto;gap:6px"><button data-ov="focus" data-id="${w.id}">Focus</button><button data-ov="close" data-id="${w.id}">Close</button></div></div>`,
    );
  }
  const openPanels = PANEL_DEFS.filter((d) => {
    const o = panels.get(d.id);
    return o && !o.element.hidden;
  });
  for (const d of openPanels) {
    rows.push(
      `<div class="ovItem"><div><strong>${escHtml(d.title || d.id)}</strong><small>Spatial panel</small></div><div class="row" style="flex:0 0 auto;gap:6px"><button data-ov="pfocus" data-pid="${d.id}">Focus</button><button data-ov="phide" data-pid="${d.id}">Hide</button></div></div>`,
    );
  }
  list.innerHTML = rows.length
    ? rows.join('')
    : '<p class="sub" style="margin:4px 2px">No active windows or panels.</p>';
  list.querySelectorAll('button[data-ov]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const kind = btn.getAttribute('data-ov');
      if (kind === 'focus') {
        const w = wins.find((x) => x.id === Number(btn.getAttribute('data-id')));
        if (w) {
          front(w.o);
          void animateClose(overviewEl);
        }
      } else if (kind === 'close') {
        const w = wins.find((x) => x.id === Number(btn.getAttribute('data-id')));
        if (w) closeWin(w);
      } else if (kind === 'pfocus') {
        const p = panels.get(btn.getAttribute('data-pid') as PanelId);
        if (p) {
          front(p);
          void animateClose(overviewEl);
        }
      } else if (kind === 'phide') {
        const p = panels.get(btn.getAttribute('data-pid') as PanelId);
        if (p) {
          p.element.hidden = true;
          renderOverview();
        }
      }
    });
  });
}

const menu = $('#menu');
const launcher = $('#launcher');
const overviewEl = $('#overview');
const notifSheet = $('#notifSheet');

function closeOtherSheets(keep?: HTMLElement): void {
  for (const s of [menu, launcher, overviewEl, notifSheet]) {
    if (s !== keep && !s.hidden) void animateClose(s, 140);
  }
}

function toggleMenu(v?: boolean): void {
  const show = v === undefined ? menu.hidden : v;
  if (show) {
    closeOtherSheets(menu);
    animateOpen(menu, 260);
  } else if (!menu.hidden) {
    void animateClose(menu, 160);
  }
}

function toggleLauncher(v?: boolean): void {
  const show = v === undefined ? launcher.hidden : v;
  if (show) {
    closeOtherSheets(launcher);
    animateOpen(launcher, 260);
    setTimeout(() => {
      const i = $('#openUrl') as HTMLInputElement;
      if (!launcher.hidden) i.focus();
    }, 90);
  } else if (!launcher.hidden) {
    void animateClose(launcher, 160);
  }
}

function toggleOverview(v?: boolean): void {
  const show = v === undefined ? overviewEl.hidden : v;
  if (show) {
    closeOtherSheets(overviewEl);
    renderOverview();
    animateOpen(overviewEl, 240);
  } else if (!overviewEl.hidden) {
    void animateClose(overviewEl, 160);
  }
}

function toggleNotifs(v?: boolean): void {
  const show = v === undefined ? notifSheet.hidden : v;
  if (show) {
    closeOtherSheets(notifSheet);
    for (const n of notifs) n.read = true;
    renderNotifs();
    animateOpen(notifSheet, 240);
  } else if (!notifSheet.hidden) {
    void animateClose(notifSheet, 160);
  }
}

let toastT = 0;
function toast(t: string): void {
  const el = $('#toast');
  el.textContent = t;
  el.classList.add('show');
  clearTimeout(toastT);
  toastT = window.setTimeout(() => el.classList.remove('show'), 2300);
}

// Appearance / Theme / Accent / Brightness / Volume / Reduced Motion
const THEME_KEY = 'visionxr-theme';
const ACCENT_KEY = 'visionxr-accent';
let themeMode: 'auto' | 'dark' | 'light' = 'dark';
let accentName = 'blue';
try {
  const t = localStorage.getItem(THEME_KEY);
  if (t === 'auto' || t === 'dark' || t === 'light') themeMode = t;
  const a = localStorage.getItem(ACCENT_KEY);
  if (a) accentName = a;
} catch {
  /* storage unavailable */
}

function resolveEffectiveTheme(m: 'auto' | 'dark' | 'light'): 'dark' | 'light' {
  if (m === 'dark' || m === 'light') return m;
  return matchMedia?.('(prefers-color-scheme: light)').matches ? 'light' : 'dark';
}

function applyTheme(m: 'auto' | 'dark' | 'light'): void {
  themeMode = m;
  document.documentElement.setAttribute('data-theme', resolveEffectiveTheme(m));
  try {
    localStorage.setItem(THEME_KEY, m);
  } catch {
    /* ignore */
  }
  $$('[data-act="themeSet"]').forEach((b) => b.classList.toggle('sel', b.dataset.theme === m));
  nativeBridge?.fire({ type: 'setAppearance', windowId: WEB_PANEL_WIN_ID, mode: m });
}

function applyAccent(a: string): void {
  accentName = a;
  document.documentElement.setAttribute('data-accent', a);
  try {
    localStorage.setItem(ACCENT_KEY, a);
  } catch {
    /* ignore */
  }
  $$('[data-act="accentSet"]').forEach((b) => b.classList.toggle('sel', b.dataset.accent === a));
}

applyTheme(themeMode);
applyAccent(accentName);

const brightnessRange = document.querySelector('#brightnessRange') as HTMLInputElement | null;
const brightnessVal = document.querySelector('#brightnessVal') as HTMLElement | null;
const brightnessVeil = document.querySelector('#brightnessVeil') as HTMLElement | null;
brightnessRange?.addEventListener('input', () => {
  const v = Number(brightnessRange.value);
  if (brightnessVal) brightnessVal.textContent = `${v}%`;
  if (brightnessVeil) brightnessVeil.style.opacity = String(Math.max(0, (100 - v) / 100) * 0.72);
});

const volumeRange = document.querySelector('#volumeRange') as HTMLInputElement | null;
const volumeVal = document.querySelector('#volumeVal') as HTMLElement | null;
volumeRange?.addEventListener('input', () => {
  const v = Number(volumeRange.value);
  if (volumeVal) volumeVal.textContent = `${v}%`;
  ytCmd('setVolume', [v]);
});

// Build floating Liquid Glass Dock + 13-app Launcher Grid
const dockEl = document.querySelector('#dock');
if (dockEl) {
  dockEl.innerHTML = [
    `<button class="dockBtn" data-act="openSheet" aria-label="Apps">${ICONS.grid}<span class="dockLbl">Apps</span></button>`,
    `<button class="dockBtn" data-act="webHere" aria-label="Browser">${ICONS.globe}<span class="dockLbl">Browser</span></button>`,
    `<button class="dockBtn" data-act="overview" aria-label="Window overview">${ICONS.layers}<span class="dockLbl">Windows</span></button>`,
    `<button class="dockBtn" data-act="notifs" aria-label="Notifications">${ICONS.bell}<i id="notifDot" class="dockDot" hidden></i><span class="dockLbl">Alerts</span></button>`,
    `<span class="dockDiv" aria-hidden="true"></span>`,
    `<button class="dockBtn" data-act="snap" aria-label="Snapshot">${ICONS.camera}<span class="dockLbl">Snapshot</span></button>`,
    `<button class="dockBtn" data-act="flipCam" aria-label="Switch camera">${ICONS.flip}<span class="dockLbl">Camera</span></button>`,
    `<button class="dockBtn" data-act="sound" aria-label="Sound">${ICONS.volume}<span class="dockLbl">Sound</span></button>`,
    `<button class="dockBtn" data-act="menu" aria-label="Control center">${ICONS.sliders}<span class="dockLbl">Controls</span></button>`,
  ].join('');
}

const appGridEl = document.querySelector('#appGrid');
if (appGridEl) {
  const apps: Array<{ label: string; icon: string; attrs: string }> = [
    { label: 'Browser', icon: ICONS.globe, attrs: 'data-act="nativeBrowser"' },
    { label: 'YouTube', icon: ICONS.play, attrs: 'data-act="openChip" data-mode="panel" data-p="vid"' },
    { label: 'Music', icon: ICONS.music, attrs: 'data-act="spotify"' },
    { label: 'Gallery', icon: ICONS.gallery, attrs: 'data-act="galHere"' },
    { label: 'Files', icon: ICONS.folder, attrs: 'data-act="filesHere"' },
    { label: 'Notes', icon: ICONS.note, attrs: 'data-act="notesHere"' },
    { label: 'Calculator', icon: ICONS.calc, attrs: 'data-act="calcHere"' },
    { label: 'Weather', icon: ICONS.weather, attrs: 'data-act="openChip" data-mode="panel" data-p="wx"' },
    { label: 'Maps', icon: ICONS.map, attrs: 'data-act="openChip" data-mode="win" data-u="https://maps.google.com/maps?q=Coimbatore&output=embed"' },
    { label: 'Clock', icon: ICONS.clock, attrs: 'data-act="openChip" data-mode="panel" data-p="clock"' },
    { label: '3D Viewer', icon: ICONS.cube, attrs: 'data-act="obj"' },
    { label: 'Developer', icon: ICONS.terminal, attrs: 'data-act="devHere"' },
    { label: 'Settings', icon: ICONS.settings, attrs: 'data-act="menu"' },
  ];
  appGridEl.innerHTML = apps
    .map((a) => `<button class="appTile" ${a.attrs}><span class="tileIcon">${a.icon}</span><span>${a.label}</span></button>`)
    .join('');
}

const HIST_KEY = 'visionxr-history';
let browserHistory: Array<{ name: string; url: string }> = (() => {
  try {
    return parseBookmarks(localStorage.getItem(HIST_KEY));
  } catch {
    return [];
  }
})();
function recordHistory(url: string, name: string): void {
  if (!/^https?:\/\//i.test(url)) return;
  browserHistory = [{ name: name || url, url }, ...browserHistory.filter((h) => h.url !== url)].slice(0, 120);
  try {
    localStorage.setItem(HIST_KEY, JSON.stringify(browserHistory));
  } catch {
    /* ignore */
  }
}

document.addEventListener('keydown', (ev: KeyboardEvent) => {
  if (ev.key === 'Escape') {
    if (flatO) flatOff();
    else if (mode !== 'ui') setMode('ui');
    else closeOtherSheets();
  } else if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === 'l') {
    ev.preventDefault();
    toggleLauncher(true);
  }
});

const webNav = new NavStack();
const BM_KEY = 'visionxr-bookmarks';

function loadBookmarks(): Array<{ name: string; url: string }> {
  try {
    return parseBookmarks(localStorage.getItem(BM_KEY));
  } catch {
    return [];
  }
}
/** Escape a string for safe interpolation into an HTML attribute/text. */
function escHtml(s: string): string {
  return s
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}
/** Shortcut buttons with loopback URLs retargeted at the laptop host. */
function shortcutLinksHtml(): string {
  return BROWSER_SHORTCUTS.map(
    (s) =>
      `<button data-act="wGo" data-u="${escHtml(resolveServiceUrl(s.url, laptopHost))}">${s.icon} ${s.name}</button>`,
  ).join('');
}
function saveBookmarks(list: Array<{ name: string; url: string }>): void {
  try {
    localStorage.setItem(BM_KEY, JSON.stringify(list));
  } catch {
    /* storage unavailable */
  }
}
function renderBookmarks(): void {
  const row = q(web, '.wmarks') as HTMLElement | null;
  if (!row) return;
  const list = loadBookmarks();
  row.hidden = list.length === 0;
  // Bookmarks come from localStorage (and indirectly from typed URLs), so
  // both fields are escaped: a crafted name/url must never inject markup.
  row.innerHTML = list
    .map((b) => `<button data-act="wGo" data-u="${escHtml(b.url)}">★ ${escHtml(b.name)}</button>`)
    .join('');
}
function syncStar(u: string): void {
  const b = q(web, '.wStarB') as HTMLElement | null;
  if (!b) return;
  const saved = isBookmarked(loadBookmarks(), u);
  b.classList.toggle('sel', saved);
  b.setAttribute('aria-pressed', String(saved));
}
/** Internal start page (always works, even offline / when sites block iframes). */
function showWebStart(): void {
  const s = q(web, '.wstart') as HTMLElement | null;
  const f = q(web, '.wf') as HTMLElement | null;
  const load = q(web, '.wload') as HTMLElement | null;
  if (s) s.classList.add('show');
  if (f) f.style.display = 'none';
  if (load) load.style.display = 'none';
  const addr = q(web, '.waddr') as HTMLInputElement | null;
  if (addr) addr.value = '';
}
function hideWebStart(): void {
  const s = q(web, '.wstart') as HTMLElement | null;
  const f = q(web, '.wf') as HTMLElement | null;
  if (s) s.classList.remove('show');
  if (f) f.style.display = '';
}
function setWebFrame(u: string): void {
  hideWebStart();
  const f = q(web, '.wf') as HTMLIFrameElement;
  const addr = q(web, '.waddr') as HTMLInputElement | null;
  const load = q(web, '.wload') as HTMLElement | null;
  const sug = web.element.querySelector('.wsuggest') as HTMLElement | null;
  if (sug) sug.hidden = true;
  setSecurityBadge(web.element.querySelector('.wsecBadge'), u);
  recordHistory(u, bookmarkName(u));
  if (nativeBridge) {
    webNativeActive = true;
    f.style.display = 'none';
    (q(web, '.wnative') as HTMLElement).hidden = false;
    q(web, '.wOpen').href = u;
    if (addr) addr.value = u;
    if (load) load.style.display = 'flex';
    syncStar(u);
    return;
  }
  f.src = u;
  q(web, '.wOpen').href = u;
  if (addr) addr.value = u;
  if (load) load.style.display = 'flex';
  f.onload = () => {
    if (load) load.style.display = 'none';
  };
  syncStar(u);
}
function openWeb(u: string, push = true): void {
  u = resolveBrowserInput(u, browserSettings);
  if (push) webNav.push(u);
  setWebFrame(u);
  if (nativeBridge) {
    const first = !webNativeActive;
    webNativeActive = true;
    void nativeBridge.request({ type: first ? 'open' : 'navigate', windowId: WEB_PANEL_WIN_ID, url: u });
  } else if (isLikelyIframeBlocked(u)) {
    toast(
      rustBrowserAvailable
        ? 'Site blocks iframes — click "Rust" to open in full Rust Browser'
        : 'Site blocks iframes — use external open button',
    );
  } else {
    toast('Loading page — use external open if site blocks embedding');
  }
  if (web.element.hidden) front(web);
}
renderBookmarks();
const webAddrInput = q(web, '.waddr') as HTMLInputElement | null;
const webSugBox = web.element.querySelector('.wsuggest') as HTMLElement | null;
webAddrInput?.addEventListener('keydown', (e: KeyboardEvent) => {
  if (e.key === 'Enter') acts.wAddrGo?.(e.target as HTMLElement);
});
webAddrInput?.addEventListener('input', () => {
  updateAddrSuggestions(webSugBox, webAddrInput.value, (picked) => openWeb(picked));
});

let kText = '';
const kShow = (): void => {
  q(kb, '.ktext').textContent = kText;
};

// Palm launcher ring
const ringEl = $('#ring');
ringEl.innerHTML =
  RING_APPS.map((a, i) => {
    const ang = -Math.PI / 2 + (i * Math.PI * 2) / RING_APPS.length;
    const R = 152;
    return `<button class="app" data-act="${a.action}" ${a.url ? `data-u="${a.url}"` : ''} style="left:${(Math.cos(ang) * R).toFixed(1)}px;top:${(Math.sin(ang) * R).toFixed(1)}px;background:${a.color};animation-delay:${i * 18}ms">${a.icon}<span>${a.name}</span></button>`;
  }).join('') +
  `<button class="app rclose" data-act="ringClose" style="left:0;top:0;background:rgba(0,0,0,.55)">✕<span>Close</span></button>`;
let ringOn = false;
let ringKeep = 0;
let ringX = 0;
let ringY = 0;
function showRing(x: number, y: number): void {
  ringOn = true;
  ringKeep = 3.5;
  ringEl.hidden = false;
  ringX = x;
  ringY = y;
  ringAt(x, y, 1);
  toast('Ring stays still now — move your hand, point at an icon and hold, or pinch it');
}
function hideRing(): void {
  ringOn = false;
  ringEl.hidden = true;
}
function ringAt(x: number, y: number, k = 0.35): void {
  const R = 185;
  x = Math.min(Math.max(x, R), Math.max(R, W - R));
  y = Math.min(Math.max(y, R + 40), Math.max(R + 40, H - R - 20));
  ringX += (x - ringX) * k;
  ringY += (y - ringY) * k;
  ringEl.style.transform = `translate(${ringX}px,${ringY}px)`;
}

let showSkel = true;
let swapLR = false;

/** Apply a performance profile live: DPR, sky resolution, saver class. */
function applyPerf(p: PerfProfile): void {
  perfProfile = p;
  PERF = PERF_PROFILES[p];
  DPR = effectiveDpr(devicePixelRatio || 1, PERF, PHONE_LIKE);
  gl.setPixelRatio(DPR);
  document.body.classList.toggle('perf-saver', p === 'saver');
  vrSky?.setPixelRatio(PHONE_LIKE ? PERF.skyRatioPhone : PERF.skyRatioDesktop);
  try {
    localStorage.setItem('visionxr-perf', p);
  } catch {
    /* storage unavailable */
  }
  const b = document.querySelector('#bPerf');
  if (b) b.textContent = `Performance: ${perfLabel(p)}`;
  resize();
}
applyPerf(perfProfile);
const lhInit = document.querySelector('#laptopHost') as HTMLInputElement | null;
if (lhInit) lhInit.value = laptopHost;

// ------------------------------------------------------- voice commands
// Platform Web Speech API where available; honestly reported when not.
let voiceRec: any = null;
let voiceOn = false;
function runVoiceCommand(cmd: VoiceCommand): void {
  if (cmd.type === 'action') {
    if (cmd.action === 'snap') snapshot();
    else if (cmd.action === 'menu') toggleMenu();
    return;
  }
  if (cmd.type === 'open') {
    openWeb(cmd.target);
    front(web);
    return;
  }
  if (cmd.type === 'search') {
    openWeb(cmd.query);
    front(web);
    return;
  }
  // cmd.type === 'app'
  (acts as any)[cmd.app === 'room' ? 'vrEnv' : cmd.app]?.({ dataset: { e: 'pass' } });
  const byId: Record<string, PanelObj> = { vid, clock: clockP, wx: wxP, stocks, sp, kb, notes: notesP, calc: calcP, gal: galP };
  if (cmd.app === 'web') {
    front(web);
    flatOn(web);
  } else if (byId[cmd.app]) {
    front(byId[cmd.app]);
  }
  toast(`🎤 ${cmd.app}`);
}
function toggleVoice(): void {
  const SR = (window as any).SpeechRecognition || (window as any).webkitSpeechRecognition;
  const btn = document.querySelector('#bVoice') as HTMLElement | null;
  if (!SR) {
    toast('🎤 Voice commands ei browser-e supported na (Chrome/Android-e paben)');
    return;
  }
  if (voiceOn && voiceRec) {
    try {
      voiceRec.stop();
    } catch {
      /* already stopped */
    }
    return;
  }
  voiceRec = new SR();
  voiceRec.lang = 'en-US';
  voiceRec.interimResults = false;
  voiceRec.onresult = (ev: any) => {
    const text = ev?.results?.[0]?.[0]?.transcript ?? '';
    const cmd = parseVoiceCommand(text);
    if (cmd) {
      toast(`🎤 "${text}"`);
      runVoiceCommand(cmd);
    } else {
      toast(`🎤 "${text}" — bujhte parini`);
    }
  };
  voiceRec.onend = () => {
    voiceOn = false;
    if (btn) btn.textContent = '🎤 Voice: Off';
  };
  voiceRec.onerror = () => {
    voiceOn = false;
    if (btn) btn.textContent = '🎤 Voice: Off';
  };
  try {
    voiceRec.start();
    voiceOn = true;
    if (btn) btn.textContent = '🎤 Voice: Listening…';
    toast('🎤 Listening… bolun: "open youtube", "weather", "screenshot"');
  } catch {
    toast('🎤 Voice start holo na — mic permission din');
  }
}

const acts: Record<string, (el: HTMLElement) => void> = {
  menu: () => toggleMenu(),
  overview: () => toggleOverview(),
  overviewClose: () => void animateClose(overviewEl, 150),
  notifs: () => toggleNotifs(),
  notifClose: () => void animateClose(notifSheet, 150),
  notifClear: () => {
    notifs.length = 0;
    renderNotifs();
    toast('Notifications cleared');
  },
  themeSet: (e) => {
    const m = e.dataset.theme;
    if (m === 'auto' || m === 'dark' || m === 'light') {
      applyTheme(m);
      toast(`Appearance: ${m}`);
    }
  },
  accentSet: (e) => {
    const a = e.dataset.accent;
    if (a) {
      applyAccent(a);
      toast(`Accent: ${a}`);
    }
  },
  reducedMotion: (e) => {
    const next = !isReducedMotion();
    setManualReducedMotion(next);
    e.textContent = next ? 'Motion: Reduced' : 'Motion: Full';
    toast(next ? 'Reduced motion enabled' : 'Spring animations enabled');
  },
  clearBrowserData: () => {
    browserHistory = [];
    try {
      localStorage.removeItem(HIST_KEY);
    } catch {
      /* ignore */
    }
    if (nativeBridge) {
      void nativeBridge.request({ type: 'clearData', windowId: WEB_PANEL_WIN_ID }).then((ok) => {
        toast(ok ? 'Browser data cleared' : 'Cleared local history (native clear failed)');
      });
    } else {
      toast('Local history cleared');
    }
  },
  filesHere: () => {
    if (nativeBridge) void nativeBridge.request({ type: 'listDownloads', windowId: WEB_PANEL_WIN_ID });
    renderFilesList();
    front(filesP);
    toggleLauncher(false);
  },
  filesPick: () => (q(filesP, '.filesInput') as HTMLInputElement).click(),
  filesClose: () => {
    filesP.element.hidden = true;
    renderOverview();
  },
  devHere: () => {
    renderDevStats();
    front(devP);
    toggleLauncher(false);
  },
  devClose: () => {
    devP.element.hidden = true;
    renderOverview();
  },
  perf: () => {
    applyPerf(nextPerf(perfProfile));
    toast(`⚡ Performance: ${perfLabel(perfProfile)}`);
  },
  hostSet: () => {
    const inp = document.querySelector('#laptopHost') as HTMLInputElement | null;
    const v = (inp?.value || '').trim();
    laptopHost = v || defaultHostAddr(location.hostname);
    try {
      if (v) localStorage.setItem('visionxr-host', v);
      else localStorage.removeItem('visionxr-host');
    } catch {
      /* storage unavailable */
    }
    const svc = document.querySelector('.svcLinks');
    if (svc) svc.innerHTML = shortcutLinksHtml();
    toast(laptopHost ? `💻 Laptop host: ${laptopHost}` : '💻 Laptop host: auto (ei device)');
  },
  handsToggle: (e) => {
    handsPaused = !handsPaused;
    e.textContent = handsPaused ? '🖐 Hands: Off' : '🖐 Hands: On';
    if (handsPaused) res = { landmarks: [], handednesses: [] };
    toast(
      handsPaused
        ? 'Hand tracking pause — camera cholbe, haat dhora hobe na'
        : 'Hand tracking on',
    );
  },
  camOff: () => {
    stopCamera();
    toast('📷 Camera bondho — 🏠 My room dabale abar on hobe');
  },
  close: () => toggleMenu(false),
  play: () => ytCmd(ytState === YT_PLAYING ? 'pauseVideo' : 'playVideo'),
  back: () => ytCmd('seekTo', [Math.max(0, ytTime - 10), true]),
  fwd: () => ytCmd('seekTo', [ytTime + 10, true]),
  mute: () => {
    ytCmd(muted ? 'unMute' : 'mute');
    muted = !muted;
    syncBtns();
  },
  closer: () => resizeP(vid, 0.82),
  farther: () => resizeP(vid, 1.22),
  room: () => {
    toggleMenu(false);
    setVrEnv('pass');
    if (!camLive()) void ensureCameraForView();
  },
  flipCam: () => void flipCamera(),
  torch: () => void toggleTorch(),
  space: () => {
    toggleMenu(false);
    setVrEnv('space');
  },
  vr: () => {
    toggleMenu(false);
    // Kept for old shortcuts/links: 360° is always on now.
    enterVr();
    if (vrEnv === 'pass' && !camLive()) void ensureCameraForView();
  },
  vrEnv: (e) => {
    const id = (e.dataset.e ?? 'aurora') as VrEnvId;
    setVrEnv(id);
    if (id === 'pass' && !camLive()) void ensureCameraForView();
  },
  openSheet: () => toggleLauncher(true),
  openClose: () => toggleLauncher(false),
  openGo: () => {
    const input = $('#openUrl') as HTMLInputElement;
    const v = input.value.trim();
    if (!v) return toast('URL ba search likhun');
    if (spawnWindow(v)) input.value = '';
  },
  openChip: (e) => {
    if (e.dataset.mode === 'panel') {
      const p = panels.get(e.dataset.p as PanelId);
      if (p) {
        p.element.hidden = false;
        front(p);
      }
      toggleLauncher(false);
    } else {
      spawnWindow(e.dataset.u ?? '');
    }
  },
  wGo: (e) => openWeb(e.dataset.u ?? ''),
  wOpenUrl: () => {
    const v = $<HTMLInputElement>('#wurl').value.trim();
    if (!v) return toast('Type a website or a search');
    openWeb(v);
    toggleMenu(false);
  },
  wBack: () => {
    if (webNativeActive && nativeBridge) {
      void nativeBridge.request({ type: 'goBack', windowId: WEB_PANEL_WIN_ID });
      return;
    }
    const prev = webNav.back();
    if (prev) openWeb(prev, false);
    else toast('Nothing to go back to');
  },
  wFwd: () => {
    if (webNativeActive && nativeBridge) {
      void nativeBridge.request({ type: 'goForward', windowId: WEB_PANEL_WIN_ID });
      return;
    }
    const nxt = webNav.forward();
    if (nxt) openWeb(nxt, false);
    else toast('Nothing to go forward to');
  },
  wHome: () => {
    showWebStart();
    front(web);
    toast('VisionXR Browser home — shortcut ba address bar theke khulun');
  },
  voice: () => toggleVoice(),
  rustBrowser: () => {
    const target =
      (q(web, '.waddr') as HTMLInputElement)?.value.trim() ||
      webNav.current() ||
      'https://www.google.com/';
    void openRustBrowser(target).then((ok) => {
      if (!ok) {
        const opened = window.open(target, '_blank', 'noopener');
        if (!opened) toast('Rust Browser launches from localhost on the laptop.');
      }
    });
  },
  nativeBrowser: () => {
    const raw =
      document.querySelector<HTMLInputElement>('#wurl')?.value.trim() ||
      (q(web, '.waddr') as HTMLInputElement)?.value.trim() ||
      '';
    if (nativeBridge) {
      spawnWindow(raw || DEFAULT_BROWSER_URL);
      toast('Opening native GeckoView spatial window…');
    } else if (rustBrowserAvailable) {
      void openRustBrowser(raw || 'https://www.google.com/').then((ok) => {
        if (!ok) openWeb(raw || DEFAULT_BROWSER_URL);
      });
    } else {
      toast('Opening spatial browser (iframe mode). Run visionxr-browser on laptop for full engine.');
      openWeb(raw || DEFAULT_BROWSER_URL);
    }
  },
  notesHere: () => front(notesP),
  noteClear: () => {
    const ta = q(notesP, '.noteText') as HTMLTextAreaElement;
    ta.value = '';
    ta.dispatchEvent(new Event('input'));
    toast('Notes clear hoyeche');
  },
  noteDone: () => {
    notesP.element.hidden = true;
  },
  calcHere: () => front(calcP),
  calcKey: (e) => {
    calcState = calcPress(calcState, e.dataset.k ?? '');
    renderCalc();
  },
  galHere: () => front(galP),
  galPick: () => (q(galP, '.galInput') as HTMLInputElement).click(),
  wAddrGo: () => {
    const v = (q(web, '.waddr') as HTMLInputElement).value.trim();
    if (!v) return toast('URL ba search likhun');
    openWeb(v);
  },
  wStar: () => {
    const cur = webNav.current();
    if (!cur) return toast('Age kono page khulun, tarpor ★ dabun');
    const { list, added } = toggleBookmark(loadBookmarks(), bookmarkName(cur), cur);
    saveBookmarks(list);
    renderBookmarks();
    syncStar(cur);
    toast(added ? '★ Bookmark save hoyeche' : 'Bookmark sorano hoyeche');
  },
  wReload: () => {
    if (webNativeActive && nativeBridge) {
      void nativeBridge.request({ type: 'reload', windowId: WEB_PANEL_WIN_ID });
      return;
    }
    const f = q(web, '.wf') as HTMLIFrameElement;
    if (f.src) f.src = f.src;
  },
  wClose: () => {
    flatOff();
    if (webNativeActive) nativeBridge?.fire({ type: 'minimize', windowId: WEB_PANEL_WIN_ID });
    web.element.hidden = true;
  },
  ytHere: () => front(vid),
  webHere: () => {
    if (!webNav.current()) showWebStart();
    front(web);
    flatOn(web); // full-size flat browser: readable + fully clickable
    toast('Browser full size — address bar-e likhun · ✓ Done dabun ager jaygay ferot');
  },
  spotify: () => {
    spInit();
    front(sp);
  },
  spList: (e) => {
    spStarted = true;
    q(sp, '.spf').src = `https://open.spotify.com/embed/playlist/${e.dataset.id}`;
  },
  spClose: () => (sp.element.hidden = true),
  maps: () => {
    openWeb('https://maps.google.com/maps?q=Coimbatore&output=embed');
    front(web);
  },
  kb: () => front(kb),
  wxHere: () => {
    front(wxP);
    $('#bWx').textContent = '🌦 Hide weather';
  },
  clockHere: () => front(clockP),
  worldT: () => setWorld('vr'),
  ext: (e) => {
    const w = window.open(e.dataset.u ?? '', '_blank');
    if (!w) toast('Tap that icon with your finger to open it (it leaves VisionXR)');
  },
  key: (e) => {
    kText += e.dataset.k ?? '';
    kShow();
  },
  bksp: () => {
    kText = kText.slice(0, -1);
    kShow();
  },
  kClear: () => {
    kText = '';
    kShow();
  },
  kClose: () => (kb.element.hidden = true),
  kGo: () => {
    if (!kText.trim()) return toast('Type something first');
    openWeb(kText.trim());
    front(web);
  },
  kYT: () => {
    const id = parseYouTubeId(kText);
    if (!id) return toast('Type or paste a YouTube link first');
    loadYT(id);
    front(vid);
  },
  kStock: () => {
    const t = kText.trim().toUpperCase().replace(/\s+/g, '');
    if (!t) return toast('Type a stock symbol, like AAPL or BTCUSD');
    stockChart(t, t);
    front(stocks);
  },
  ringClose: () => hideRing(),
  psHere: () => {
    front(ps);
    if (!castV.srcObject) toast('Open cast.html on your laptop, then Menu → PS5 cast');
  },
  psCode: () => {
    toggleMenu(true);
    $('#castCode').focus();
  },
  castGo: () => void castConnect($<HTMLInputElement>('#castCode').value.trim()),
  psClose: () => (ps.element.hidden = true),
  snap: () => snapshot(),
  shotClose: () => ($('#shot').hidden = true),
  sound: () => {
    ytCmd('unMute');
    ytCmd('setVolume', [100]);
    muted = false;
    syncBtns();
    flatOn(vid);
    toast('Tap the speaker / unmute icon on the video, then Done');
  },
  flat: (e) => {
    const p = panels.get(e.dataset.p as PanelId);
    if (p) flatOn(p);
  },
  flatOff: () => flatOff(),
  beep: () => {
    try {
      const a = new (window.AudioContext || (window as any).webkitAudioContext)();
      const o = a.createOscillator();
      const gn = a.createGain();
      o.frequency.value = 660;
      gn.gain.value = 0.25;
      o.connect(gn);
      gn.connect(a.destination);
      o.start();
      o.stop(a.currentTime + 0.4);
      toast('Heard a beep? Then the phone is fine.');
    } catch {
      toast('Tap Sound test with your finger');
    }
  },
  resetLayout: () => {
    try {
      localStorage.removeItem(LAYOUT_KEY);
    } catch {
      /* storage unavailable */
    }
    closeAllWins();
    if (world === 'vr') layout360();
    else layout();
    toast('Layout reset');
  },
  stHere: () => {
    if (!q(stocks, '.stf').src) stockOverview();
    front(stocks);
  },
  stSym: (e) => stockChart(e.dataset.s ?? '', e.dataset.n ?? ''),
  stOverview: () => stockOverview(),
  stClose: () => (stocks.element.hidden = true),
  swapLR: () => {
    swapLR = !swapLR;
    toast('Swapped. Your hands are now labelled the other way');
  },
  recenter: () => {
    lookYaw = 0;
    lookPitch = 0;
    mouseYaw = 0;
    mousePitch = 0;
    layout360();
    objects.forEach((o: any, i: number) =>
      o.position
        .copy(flatFwd().applyAxisAngle(UP, (i - (objects.length - 1) / 2) * 0.35))
        .multiplyScalar(900),
    );
    toast('View reset — sob panel abar charidike sajano hoyeche');
  },
  skel: (e) => {
    showSkel = !showSkel;
    e.textContent = showSkel ? '🖐 Hide hands' : '🖐 Show hands';
  },
  mirror: () => {
    mirrorCamera = !mirrorCamera;
    applyMirror();
    toast(mirrorCamera ? 'Camera mirrored (selfie view)' : 'Camera unmirrored (raw view)');
  },
  motion: (e) => {
    motionMode = motionMode === 'auto' ? 'mouse' : motionMode === 'mouse' ? 'off' : 'auto';
    e.textContent =
      motionMode === 'auto'
        ? '🧭 Motion: Auto'
        : motionMode === 'mouse'
          ? '🧭 Motion: Mouse'
          : '🧭 Motion: Off';
    toast(
      motionMode === 'off'
        ? 'Motion OFF — view fixed (drag look still kaj korbe)'
        : motionMode === 'mouse'
          ? 'Mouse motion ON — mouse nariye view ghurbe'
          : 'Motion AUTO — phone-e gyro; laptop-e view sthir (panel move hobe na)',
    );
  },
  lockPanels: () => {
    setPanelsLocked(!panelsLocked);
    toast(
      panelsLocked
        ? '🔒 Panel lock ON — camera ghoraleo panel nijer jaygay thakbe'
        : '🔓 Lock OFF — panel gulo room-e anchored (camera ghorale dekha jabe)',
    );
  },
  wx: (e) => {
    wxP.element.hidden = !wxP.element.hidden;
    e.textContent = wxP.element.hidden ? '🌦 Show weather' : '🌦 Hide weather';
  },
  load: () => {
    const id = parseYouTubeId($<HTMLInputElement>('#url').value);
    if (!id) return toast('That does not look like a YouTube link');
    loadYT(id);
    front(vid);
    toggleMenu(false);
  },
  draw: () => {
    setMode('draw');
    toast('Pinch and move to draw');
  },
  game: () => startGame(),
  obj: () => {
    addObject();
    toggleMenu(false);
  },
  clearObj: () => {
    objects.forEach((o: any) => glScene.remove(o));
    objects.length = 0;
  },
  col: (e) => {
    penColor = e.dataset.c ?? '#5ee0ff';
    $$('.sw').forEach((b) => b.classList.toggle('sel', b === e));
  },
  pBig: (e) => {
    const o = (e.closest('.panel') as any)?._obj;
    if (o) resizeP(o, 0.85);
  },
  pSmall: (e) => {
    const o = (e.closest('.panel') as any)?._obj;
    if (o) resizeP(o, 1.18);
  },
  penMode: (e) => {
    penLine = !penLine;
    e.textContent = penLine ? '／ Line draw' : '✎ Free draw';
  },
  undo: () => strokes.pop(),
  clearDraw: () => {
    strokes.length = 0;
    toast('Drawings cleared');
  },
  exitMode: () => setMode('ui'),
};

function run(b: HTMLElement): void {
  animatePulse(b);
  b.classList.add('flash');
  setTimeout(() => b.classList.remove('flash'), 160);
  const inRing = !!b.closest('#ring');
  const f = acts[b.dataset.act ?? ''];
  if (f) f(b);
  if (inRing) hideRing();
}
document.addEventListener('click', (e: MouseEvent) => {
  const b = (e.target as HTMLElement).closest('[data-act]') as HTMLElement | null;
  if (b) run(b);
});
// 360° window toolbars use data-wact (the main data-act dispatcher is for
// the fixed panels only).
document.addEventListener('click', (e: MouseEvent) => {
  const b = (e.target as HTMLElement).closest('[data-wact]') as HTMLElement | null;
  if (b) {
    e.stopPropagation();
    runWinAct(b);
  }
});

// ------------------------------------------------------------- drag / touch
function panelAt(x: number, y: number): PanelObj | null {
  let best: PanelObj | null = null;
  let bestD = Infinity;
  for (const o of panelList) {
    const el = o.element as HTMLElement;
    if (el.hidden) continue;
    const w = el.offsetWidth / 2 + 30;
    const h = el.offsetHeight / 2 + 30;
    if (!w || !h) continue;
    const qd: Array<readonly [number, number]> = (
      [
        [-w, h],
        [w, h],
        [w, -h],
        [-w, -h],
      ] as Array<[number, number]>
    ).map(([a, b2]) => {
      const s = scrOf(o.localToWorld(new THREE.Vector3(a, b2, 0)));
      return [s[0], s[1]] as const;
    });
    if (qd.some((p) => !Number.isFinite(p[0]))) continue;
    if (inQuad(x, y, qd)) {
      const c = scrOf(o.position);
      const d = Math.hypot(c[0] - x, c[1] - y);
      if (d < bestD) {
        bestD = d;
        best = o;
      }
    }
  }
  return best;
}

interface DragState {
  kind: 'panel' | 'obj';
  o: any;
  ox: number;
  oy: number;
  x0: number;
  y0: number;
  dragW: number;
  dragH: number;
  ry: number;
  rx: number;
  span0: number;
  d0: number;
}
let drag: DragState | null = null;
function startDrag(kind: 'panel' | 'obj', o: any, x: number, y: number): void {
  if (kind === 'panel') {
    const c = scrOf(o.position);
    drag = { kind, o, ox: c[0] - x, oy: c[1] - y, x0: x, y0: y, dragW: 0, dragH: 0, ry: 0, rx: 0, span0: 0, d0: 0 };
    o.element.classList.add('held');
  } else {
    drag = { kind, o, ox: 0, oy: 0, x0: x, y0: y, dragW: 0, dragH: 0, ry: o.rotation.y, rx: o.rotation.x, span0: 0, d0: 0 };
    o.userData.spin = false;
  }
}
function endDrag(): void {
  if (!drag) return;
  if (drag.kind === 'panel') drag.o.element.classList.remove('held');
  else {
    const o = drag.o;
    setTimeout(() => (o.userData.spin = true), 2500);
  }
  drag = null;
}
function dragTo(x: number, y: number): void {
  if (!drag) return;
  if (drag.kind === 'panel') {
    place(drag.o, rayDir(x + drag.ox, y + drag.oy), drag.o.userData.dist);
  } else {
    drag.o.rotation.y = drag.ry + (x - drag.x0) * 0.012;
    drag.o.rotation.x = drag.rx + (y - drag.y0) * 0.012;
  }
}
function twoHandScale(span: number): void {
  if (!drag) return;
  if (!drag.span0) {
    drag.span0 = span;
    drag.d0 = drag.kind === 'panel' ? drag.o.userData.dist : drag.o.scale.x;
  }
  if (drag.kind === 'panel') {
    drag.o.userData.dist = panelDistanceFromSpan(span, drag.span0, drag.d0);
  } else {
    drag.o.scale.setScalar(scaleFromSpan(span, drag.span0, drag.d0, 0.3, 4));
  }
}
function focusToggle(o: PanelObj): void {
  if (o.userData.prev) {
    const p = o.userData.prev;
    o.userData.dist = p.d;
    o.position.copy(p.pos);
    o.lookAt(0, 0, 0);
    o.userData.prev = null;
    toast('Sent back');
  } else {
    o.userData.prev = { pos: o.position.clone(), d: o.userData.dist };
    o.userData.dist = Math.min(o.userData.dist, 1050);
    front(o);
    toast('In front. Double-tap again to send it back');
  }
}

let touchDrag = false;
let touchTip: Pt | null = null;
document.addEventListener('dblclick', (e: MouseEvent) => {
  const t = e.target as HTMLElement;
  if (t.closest('[data-act],[data-wact],input,iframe')) return;
  const p = t.closest('.panel') as any;
  if (p?._obj) focusToggle(p._obj);
  else {
    lookYaw = 0;
    lookPitch = 0;
  }
});
document.addEventListener('pointerdown', (e: PointerEvent) => {
  if (mode === 'game') touchTip = { x: e.clientX, y: e.clientY };
  const t = e.target as HTMLElement;
  if (t.closest('[data-act],[data-wact],input,iframe,#menu,#launcher,.tbar')) return;
  const p = (t.closest('.panel') as any)?._obj as PanelObj | undefined;
  if (p) startDrag('panel', p, e.clientX, e.clientY);
  else {
    const o = objAt(e.clientX, e.clientY);
    if (o) startDrag('obj', o, e.clientX, e.clientY);
    else if (mode === 'ui') {
      // Empty background: drag to look around (restored feature).
      lookDrag = { x: e.clientX, y: e.clientY };
      return;
    } else return;
  }
  touchDrag = true;
  e.preventDefault();
});
document.addEventListener('pointermove', (e: PointerEvent) => {
  if (e.pointerType === 'mouse') {
    const a = mouseLookAngles((e.clientX / Math.max(W, 1)) * 2 - 1, (e.clientY / Math.max(H, 1)) * 2 - 1);
    mouseYaw = a.yaw;
    mousePitch = a.pitch;
    mouseMoved = true;
  }
  if (touchTip) touchTip = { x: e.clientX, y: e.clientY };
  if (lookDrag) {
    lookYaw -= (e.clientX - lookDrag.x) * 0.0045;
    lookPitch = clamp(lookPitch - (e.clientY - lookDrag.y) * 0.0045, -1.2, 1.2);
    lookDrag = { x: e.clientX, y: e.clientY };
  }
  if (drag && touchDrag) dragTo(e.clientX, e.clientY);
});
document.addEventListener('pointerup', () => {
  lookDrag = null;
  touchTip = null;
  if (touchDrag) {
    endDrag();
    touchDrag = false;
  }
});

// --------------------------------------------------------------- flat mode
let flatO: PanelObj | null = null;
let flatSaved: any = null;
function flatOn(o: PanelObj): void {
  try {
    if (flatO) flatOff();
    flatO = o;
    o.element.hidden = false;
    hideRing();
    toggleMenu(false);
    const camEl = (css.domElement as HTMLElement).firstChild as HTMLElement;
    const el = o.element as HTMLElement;
    flatSaved = { camT: camEl.style.transform, camS: camEl.style.transformStyle, elT: el.style.transform };
    camEl.style.transform = 'none';
    camEl.style.transformStyle = 'flat';
    for (const p of panelList) if (p !== o) (p.element as HTMLElement).style.visibility = 'hidden';
    ($('#gl') as HTMLElement).style.visibility = 'hidden';
    const w = el.offsetWidth;
    const h = el.offsetHeight;
    const k = Math.min((W * 0.96) / Math.max(w, 1), (H - 220) / Math.max(h, 1));
    el.style.transform = `translate(${W / 2 - w / 2}px, ${H / 2 - h / 2 + 20}px) scale(${k})`;
    $('#flatBar').hidden = false;
  } catch {
    toast('Touch mode is not available right now');
    flatO = null;
  }
}
function flatOff(): void {
  if (!flatO || !flatSaved) return;
  try {
    const camEl = (css.domElement as HTMLElement).firstChild as HTMLElement;
    const el = flatO.element as HTMLElement;
    camEl.style.transform = flatSaved.camT;
    camEl.style.transformStyle = flatSaved.camS || 'preserve-3d';
    el.style.transform = flatSaved.elT;
    for (const p of panelList) (p.element as HTMLElement).style.visibility = '';
    ($('#gl') as HTMLElement).style.visibility = '';
    flatO.position.x += 0.01;
  } catch {
    /* renderer already gone */
  }
  flatO = null;
  $('#flatBar').hidden = true;
}

// ---------------------------------------------------------------- snapshot
function snapshot(): void {
  const c = document.createElement('canvas');
  c.width = W * DPR;
  c.height = H * DPR;
  const x = c.getContext('2d') as CanvasRenderingContext2D;
  x.scale(DPR, DPR);
  if ((world === 'room' || (world === 'vr' && vrEnv === 'pass')) && cam.videoWidth) {
    const vw = cam.videoWidth;
    const vh = cam.videoHeight;
    const s = Math.max(W / vw, H / vh);
    const dw = vw * s;
    const dh = vh * s;
    const dx = (W - dw) / 2;
    const dy = (H - dh) / 2;
    if (mirrorCamera) {
      // Match the mirrored preview (drawImage ignores the CSS transform).
      x.save();
      x.translate(W, 0);
      x.scale(-1, 1);
      x.drawImage(cam, -dx - dw, dy, dw, dh);
      x.restore();
    } else {
      x.drawImage(cam, dx, dy, dw, dh);
    }
  } else if (world === 'vr' && vrEnv !== 'pass') {
    x.drawImage($('#bg3d') as HTMLCanvasElement, 0, 0, W, H);
  } else {
    x.drawImage(env, 0, 0, W, H);
  }
  const labelFor = (id: PanelId): string => {
    if (id === 'clock') return q(clockP, '.t').textContent;
    if (id === 'wx') return `${q(wxP, '.wxI').textContent} ${q(wxP, '.wxT').textContent}`;
    return (PANEL_DEFS.find((d) => d.id === id) as any)?.title ?? '';
  };
  for (const [id, o] of panels) {
    const el = o.element as HTMLElement;
    if (el.hidden) continue;
    const w = el.offsetWidth / 2;
    const h = el.offsetHeight / 2;
    const qd: Array<[number, number]> = (
      [
        [-w, h],
        [w, h],
        [w, -h],
        [-w, -h],
      ] as Array<[number, number]>
    ).map(([a, b]) => {
      const s = scrOf(o.localToWorld(new THREE.Vector3(a, b, 0)));
      return [s[0], s[1]] as [number, number];
    });
    if (qd.some((p) => !Number.isFinite(p[0]))) continue;
    x.beginPath();
    qd.forEach((p, i) => (i ? x.lineTo(p[0], p[1]) : x.moveTo(p[0], p[1])));
    x.closePath();
    x.fillStyle = 'rgba(18,20,28,.82)';
    x.fill();
    x.strokeStyle = 'rgba(255,255,255,.3)';
    x.lineWidth = 1.5;
    x.stroke();
    const cx = qd.reduce((a, p) => a + p[0], 0) / 4;
    const cy = qd.reduce((a, p) => a + p[1], 0) / 4;
    const pw = Math.hypot(qd[1][0] - qd[0][0], qd[1][1] - qd[0][1]);
    const label = labelFor(id);
    if (!label) continue;
    x.fillStyle = '#fff';
    x.font = `700 ${Math.max(12, Math.min(40, pw / 9))}px -apple-system,system-ui,sans-serif`;
    x.textAlign = 'center';
    x.textBaseline = 'middle';
    x.fillText(label, cx, cy);
  }
  gl.render(glScene, camera);
  x.drawImage($('#gl') as HTMLCanvasElement, 0, 0, W, H);
  x.drawImage(fxc, 0, 0, W, H);
  x.drawImage(hc, 0, 0, W, H);
  x.fillStyle = 'rgba(0,0,0,.45)';
  x.fillRect(W - 128, H - 40, 116, 28);
  x.fillStyle = '#5ee0ff';
  x.font = '700 15px -apple-system,system-ui,sans-serif';
  x.textAlign = 'center';
  x.fillText('VisionXR', W - 70, H - 25);
  const url = c.toDataURL('image/jpeg', 0.9);
  ($('#shotImg') as HTMLImageElement).src = url;
  $('#shot').hidden = false;
  hideRing();
  toggleMenu(false);
  $('#shareB').onclick = async () => {
    try {
      const blob = await (await fetch(url)).blob();
      const f = new File([blob], 'visionxr.jpg', { type: 'image/jpeg' });
      if (navigator.canShare?.({ files: [f] })) await navigator.share({ files: [f], title: 'VisionXR' });
      else toast('Long-press the picture to save it');
    } catch {
      /* share cancelled */
    }
  };
}

// ------------------------------------------------------------ hand tracking
const BONES: Array<[number, number]> = [
  [0, 1], [1, 2], [2, 3], [3, 4], [0, 5], [5, 6], [6, 7], [7, 8],
  [5, 9], [9, 10], [10, 11], [11, 12], [9, 13], [13, 14], [14, 15], [15, 16],
  [13, 17], [17, 18], [18, 19], [19, 20], [0, 17],
];
const PALM_IDX = [0, 1, 5, 9, 13, 17];

let hl: any = null;
let res: any = null;
let detFrames = 0;
let lastResultAt = 0;
let renderFrames = 0;
let fps = 0;
let lowFpsStreak = 0;
let netOnline = navigator.onLine;
addEventListener('online', () => {
  netOnline = true;
  toast('🌐 Network online');
});
addEventListener('offline', () => {
  netOnline = false;
  toast('🌐 Network offline');
});
let fpsT = performance.now();
let lastSent = 0;
let lastFrameTs = 0;
let sentBusy = false;
let worker: Worker | null = null;
let workerReady = false;
let workerInit: Promise<boolean> | null = null;
let handsPaused = false;
// Detection runs on a small copy of the frame: MediaPipe is far faster there
// and normalized landmarks are resolution-independent. The copy is made at
// ~15 Hz on the main thread (cheap) and the detector itself runs in a worker.
const detCanvas = document.createElement('canvas');
let detCtx: CanvasRenderingContext2D | null = null;

async function loadHands(st: (t: string) => void): Promise<void> {
  const base = 'https://cdn.jsdelivr.net/npm/@mediapipe/tasks-vision@0.10.14';
  const { FilesetResolver, HandLandmarker } = await import(/* @vite-ignore */ base + '/vision_bundle.mjs');
  const files = await FilesetResolver.forVisionTasks(base + '/wasm');
  const opts = (d: string) => ({
    baseOptions: {
      modelAssetPath:
        'https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task',
      delegate: d,
    },
    runningMode: 'VIDEO',
    numHands: 2,
    minHandDetectionConfidence: 0.4,
    minTrackingConfidence: 0.5,
  });
  try {
    hl = await HandLandmarker.createFromOptions(files, opts('GPU'));
  } catch {
    st('GPU busy, using CPU…');
    hl = await HandLandmarker.createFromOptions(files, opts('CPU'));
  }
}

/** Worker crashed/wedged: terminate it and fall back to the in-page detector. */
function dropWorker(): void {
  if (worker) {
    try {
      worker.terminate();
    } catch {
      /* already gone */
    }
    worker = null;
  }
  workerReady = false;
  workerInit = null;
  sentBusy = false;
  void loadHands(() => {}).catch(() => {});
}

/** Start the detector worker. Resolves false when it cannot initialise. */
function initWorker(st: (t: string) => void): Promise<boolean> {
  if (workerInit) return workerInit;
  workerInit = new Promise<boolean>((resolve) => {
    // createImageBitmap() is the frame transport to the worker.
    if (typeof createImageBitmap !== 'function') {
      resolve(false);
      return;
    }
    let w: Worker;
    try {
      w = new Worker(new URL('./hand-worker.js', import.meta.url));
    } catch {
      resolve(false);
      return;
    }
    worker = w;
    let settled = false;
    const finish = (ok: boolean): void => {
      if (settled) return;
      settled = true;
      if (!ok) {
        try {
          w.terminate();
        } catch {
          /* already gone */
        }
        if (worker === w) {
          worker = null;
          workerReady = false;
        }
      }
      resolve(ok);
    };
    // Slow CDN/model download must not keep the user on the start screen.
    const timer = setTimeout(() => finish(false), 30000);
    w.onmessage = (ev: MessageEvent) => {
      const m = ev.data;
      if (m?.type === 'ready') {
        workerReady = true;
        clearTimeout(timer);
        st(`Hand tracking ready (${m.delegate})`);
        finish(true);
      } else if (m?.type === 'result') {
        // Late reply for a superseded frame: ignore (busy belongs to the newer frame).
        if (typeof m.ts === 'number' && m.ts < lastFrameTs) return;
        sentBusy = false;
        // Paused while this frame was in flight: drop it, never resurrect hands.
        if (handsPaused) return;
        detFrames++;
        lastResultAt = performance.now();
        res = { landmarks: m.landmarks ?? [], handednesses: m.handednesses ?? [] };
      } else if (m?.type === 'error') {
        sentBusy = false;
        // A fatal init error falls back to the main-thread detector; a
        // transient frame error just leaves the last landmarks in place.
        if (!workerReady) finish(false);
      }
    };
    w.onerror = () => {
      if (!workerReady) {
        sentBusy = false;
        finish(false);
      } else {
        dropWorker();
      }
    };
    w.postMessage({ type: 'init' });
  });
  return workerInit;
}

let handsStarted = false;
function beginHands(st: (t: string) => void): Promise<boolean> {
  if (workerReady || hl) return Promise.resolve(true);
  if (handsStarted) return Promise.resolve(false);
  handsStarted = true;
  return initWorker(st).then(async (ok) => {
    if (ok) return true;
    // Worker unavailable (old browser, blocked CDN): use the in-page
    // detector, throttled, so the app still has hands (just fewer fps).
    try {
      await loadHands(st);
      return true;
    } catch {
      handsStarted = false;
      return false;
    }
  });
}

function track(now: number): void {
  // Watchdog BEFORE the pause gate: a worker that died while hands are
  // paused must still be dropped, or resuming wedges on sentBusy forever.
  if (sentBusy && now - lastSent > 3000) dropWorker();
  if (handsPaused) return;
  const vw = cam.videoWidth;
  const vh = cam.videoHeight;
  if (cam.readyState < 2 || !vw || !vh) return;
  if (!detCtx) detCtx = detCanvas.getContext('2d');
  if (!detCtx) return;

  if (res?.landmarks?.length && lastResultAt > 0 && now - lastResultAt > 3000) {
    res = { landmarks: [], handednesses: [] };
  }

  if (workerReady && worker) {
    // ~15 Hz: tracking stays responsive while every render frame is free.
    if (sentBusy || now - lastSent < PERF.detIntervalMs) return;
    const dw = PHONE_LIKE ? PERF.detWidthPhone : PERF.detWidthDesktop;
    const dh = Math.max(2, Math.round(((dw * vh) / vw) * 2) / 2);
    if (detCanvas.width !== dw || detCanvas.height !== dh) {
      detCanvas.width = dw;
      detCanvas.height = dh;
    }
    detCtx.drawImage(cam, 0, 0, dw, dh);
    sentBusy = true;
    lastSent = now;
    let pending: Promise<ImageBitmap>;
    try {
      pending = createImageBitmap(detCanvas);
    } catch {
      sentBusy = false;
      return;
    }
    pending
      .then((bmp) => {
        if (!worker || !workerReady) {
          sentBusy = false;
          try {
            bmp.close();
          } catch {
            /* already closed */
          }
          return;
        }
        const ts = performance.now();
        lastFrameTs = ts;
        worker.postMessage({ type: 'frame', ts, bitmap: bmp }, [bmp]);
      })
      .catch(() => {
        sentBusy = false;
      });
    return;
  }

  // Main-thread fallback: deliberately slow (7-12 Hz) so it never eats
  // the whole frame budget.
  if (!hl) return;
  if (now - lastSent < PERF.fallbackIntervalMs) return;
  lastSent = now;
  try {
    const dw = PHONE_LIKE ? PERF.detWidthPhone : PERF.detWidthDesktop;
    const dh = Math.max(2, Math.round(((dw * vh) / vw) * 2) / 2);
    if (detCanvas.width !== dw || detCanvas.height !== dh) {
      detCanvas.width = dw;
      detCanvas.height = dh;
    }
    detCtx.drawImage(cam, 0, 0, dw, dh);
    res = hl.detectForVideo(detCanvas, now);
    detFrames++;
    lastResultAt = now;
  } catch {
    /* transient detector error */
  }
}

interface ScreenHand {
  pts: Pt[];
  raw: Hand;
  side: string;
}
const smoothedBySide = new Map<string, Hand>();
const cursor = new CursorSmoother();
const pinchDet = new PinchDetector();
const gestureStab = new GestureStabilizer(3);
const dwell = new DwellClicker();
const palmHold = new PalmHoldDetector();
let hoverEl: HTMLElement | null = null;
let overCache: PanelObj | null = null;
let pickT = 0;
let pickX = -1;
let pickY = -1;
let pend: { o: PanelObj; x: number; y: number; t: number; video: boolean } | null = null;
let lastPinch = { o: null as PanelObj | null, t: 0 };
let playTimer = 0;
let fistT = 0;
let sides = '';

function drawHand(P: Pt[], size: number, side: string): void {
  hx.beginPath();
  PALM_IDX.forEach((i, k) => (k ? hx.lineTo(P[i].x, P[i].y) : hx.moveTo(P[i].x, P[i].y)));
  hx.closePath();
  hx.fillStyle = 'rgba(210,220,255,.18)';
  hx.fill();
  hx.lineCap = 'round';
  hx.lineJoin = 'round';
  hx.strokeStyle = 'rgba(210,220,255,.3)';
  hx.lineWidth = size * 0.2;
  hx.beginPath();
  for (const [a, b] of BONES) {
    hx.moveTo(P[a].x, P[a].y);
    hx.lineTo(P[b].x, P[b].y);
  }
  hx.stroke();
  hx.strokeStyle = 'rgba(255,255,255,.85)';
  hx.lineWidth = 1.6;
  hx.stroke();
  hx.fillStyle = '#fff';
  for (const p of P) {
    hx.beginPath();
    hx.arc(p.x, p.y, 2.6, 0, 7);
    hx.fill();
  }
  if (side && side !== '?') {
    const x = P[0].x;
    const y = P[0].y + 26;
    hx.fillStyle = side === 'R' ? '#5ee0ff' : '#ff4f9a';
    hx.beginPath();
    hx.arc(x, y, 14, 0, 7);
    hx.fill();
    hx.fillStyle = '#001018';
    hx.font = '700 15px -apple-system,system-ui,sans-serif';
    hx.textAlign = 'center';
    hx.textBaseline = 'middle';
    hx.fillText(side, x, y + 1);
  }
}

function pick(x: number, y: number): HTMLElement | null {
  const el = document.elementFromPoint(x, y) as HTMLElement | null;
  const b = el?.closest('[data-act]') as HTMLElement | null;
  if (b && mode !== 'ui' && !b.closest('#hud')) return null;
  return b;
}
function setHover(el: HTMLElement | null): void {
  if (el === hoverEl) return;
  hoverEl?.classList.remove('hover');
  hoverEl = el;
  el?.classList.add('hover');
}
function dwellNeedFor(el: HTMLElement | null): number {
  if (el?.classList.contains('key')) return 0.38;
  if (el?.classList.contains('app')) return 0.4;
  return 0.55;
}

function pinchStart(): void {
  const t = hoverEl ?? pick(cursor.pos.x, cursor.pos.y);
  if (t) {
    run(t);
    return;
  }
  if (mode === 'draw') {
    stroke = { color: penColor, line: penLine, pts: [{ ...cursor.pos }] };
    strokes.push(stroke);
    return;
  }
  if (mode !== 'ui') return;
  const o = objAt(cursor.pos.x, cursor.pos.y);
  if (o) {
    startDrag('obj', o, cursor.pos.x, cursor.pos.y);
    return;
  }
  const p = panelAt(cursor.pos.x, cursor.pos.y);
  const now = performance.now();
  if (p && lastPinch.o === p && now - lastPinch.t < 450) {
    clearTimeout(playTimer);
    lastPinch = { o: null, t: 0 };
    focusToggle(p);
    return;
  }
  if (p) {
    pend = { o: p, x: cursor.pos.x, y: cursor.pos.y, t: now, video: p === vid };
    lastPinch = { o: p, t: now };
  }
}
function pinchEnd(): void {
  pinchDet.reset();
  if (pend && !drag && pend.video && performance.now() - pend.t < 350) {
    playTimer = window.setTimeout(() => acts.play?.(vid.element), 380);
  }
  pend = null;
  stroke = null;
  endDrag();
}

let hxPainted = false;
function handle(dt: number): Pt[] {
  // Only clear the hand overlay when it actually has pixels from last frame.
  if (hxPainted) {
    hx.clearRect(0, 0, W, H);
    hxPainted = false;
  }
  const hd = (res?.handednesses || res?.handedness || []) as any[];
  // Paused hands must behave as no hands: the toggle clears `res` once,
  // but an in-flight reply could repopulate it — gate here as well.
  const srcHands: Hand[] = handsPaused ? [] : ((res?.landmarks || []) as Hand[]);
  const hands: ScreenHand[] = srcHands.map((lm, i) => {
    const n = hd[i]?.[0]?.categoryName as string | undefined;
    const side = n ? (n === 'Left') !== swapLR ? 'L' : 'R' : '?';
    const raw = smoothLandmarks(smoothedBySide.get(side) ?? null, lm);
    smoothedBySide.set(side, raw);
    const pts = raw.map((p) => landmarkToScreen(p, cam.videoWidth, cam.videoHeight, W, H, mirrorCamera));
    return { pts, raw, side };
  });
  hands.sort((a, b) => Number(b.side === 'R') - Number(a.side === 'R'));
  sides = hands.map((h) => h.side).sort().join('+');
  if (!hands.length) {
    if (pinchDet.isPinching) pinchEnd();
    cursor.loseHand();
  gestureStab.reset();
    smoothedBySide.clear();
    palmHold.reset();
    setHover(null);
    overCache = null;
    pickT = 0;
    sides = '';
    for (const o of panelList) o.element.classList.remove('aim');
    if (ringOn) {
      ringKeep -= dt;
      if (ringKeep <= 0) hideRing();
    }
    return [];
  }
  if (showSkel) {
    for (const sh of hands) drawHand(sh.pts, dist2d(sh.pts[0], sh.pts[9]), sh.side);
  }
  const P = hands[0];
  const size = dist2d(P.pts[0], P.pts[9]) || 1;
  const ratio = pinchRatio(P.raw);
  const pointing = isPointing(P.raw);
  const rawGesture = classifyGesture(P.raw);
  void gestureStab.update(rawGesture);

  const tx = pointing ? P.pts[8].x : (P.pts[4].x + P.pts[8].x) / 2;
  const ty = pointing ? P.pts[8].y : (P.pts[4].y + P.pts[8].y) / 2;
  const cur = cursor.point({ x: tx, y: ty }, pinchDet.isPinching);

  const ev = pinchDet.update(ratio);
  if (ev === 'start') {
    // Pinch starts on the current fingertip: rescan hit-testing first so a
    // fast-moving cursor cannot activate a button it already left.
    setHover(pick(cur.x, cur.y));
    pickT = performance.now();
    pickX = cur.x;
    pickY = cur.y;
    pinchStart();
  } else if (ev === 'end') pinchEnd();

  if (pend && !drag && (dist2d(cur, { x: pend.x, y: pend.y }) > 18 || performance.now() - pend.t > 250)) {
    startDrag('panel', pend.o, pend.x, pend.y);
  }
  if (pinchDet.isPinching && stroke) {
    if (stroke.line) {
      if (stroke.pts.length < 2) stroke.pts.push({ ...cur });
      else stroke.pts[1] = { ...cur };
    } else if (
      stroke.pts.length === 0 ||
      shouldAddStrokePoint(stroke.pts[stroke.pts.length - 1], cur)
    ) {
      stroke.pts.push({ ...cur });
    }
    void penDepth(size);
  }
  if (drag && pinchDet.isPinching) {
    const h2 = hands[1];
    if (h2 && pinchRatio(h2.raw) < 0.36) {
      const span = Math.max(
        30,
        dist2d(cur, {
          x: (h2.pts[4].x + h2.pts[8].x) / 2,
          y: (h2.pts[4].y + h2.pts[8].y) / 2,
        }),
      );
      twoHandScale(span);
    } else if (drag) {
      drag.span0 = 0;
    }
    dragTo(cur.x, cur.y);
  }
  // elementFromPoint() forces hit-testing/layout on a page full of 3D
  // transformed panels; scanning it every frame was a major phone cost.
  // 18 Hz (or after a real cursor move) is enough for hover/dwell highlights.
  const scanNow = performance.now();
  if (
    !pinchDet.isPinching &&
    (scanNow - pickT > 55 || Math.abs(cur.x - pickX) + Math.abs(cur.y - pickY) > 14)
  ) {
    pickT = scanNow;
    pickX = cur.x;
    pickY = cur.y;
    setHover(pick(cur.x, cur.y));
    overCache = mode === 'ui' && !hoverEl ? panelAt(cur.x, cur.y) : null;
  }
  const over = pinchDet.isPinching ? null : overCache;
  for (const o of panelList) o.element.classList.toggle('aim', o === over || (drag?.o === o));

  if (pointing && !pinchDet.isPinching && hoverEl) {
    const id = hoverEl.dataset.act + ':' + (hoverEl.dataset.k ?? hoverEl.textContent ?? '');
    if (dwell.update(id, dwellNeedFor(hoverEl), dt)) run(hoverEl);
  } else {
    dwell.update(null, 0, dt);
  }

  if (hands.some((h) => isFist(h.raw))) {
    fistT += dt;
    if (fistT > 0.25 && (ringOn || !menu.hidden)) {
      hideRing();
      toggleMenu(false);
      fistT = -1;
    }
  } else {
    fistT = 0;
  }

  const palmHand =
    hands.find((h) => h !== P && isOpenPalm(h.raw)) ??
    (isOpenPalm(P.raw) && !pinchDet.isPinching ? P : null);
  if (palmHand) {
    const psz = dist2d(palmHand.pts[0], palmHand.pts[9]) || 1;
    const palmPt = { x: palmHand.pts[9].x, y: palmHand.pts[9].y - psz * 0.3 };
    const { shouldOpen, heldFor } = palmHold.update(true, palmHand.pts[9], psz, dt);
    if (!ringOn && shouldOpen) showRing(palmPt.x, palmPt.y);
    if (ringOn) {
      // Ring stays FROZEN where it opened (it used to follow the palm).
      // Following made one-hand selection impossible: cursor and ring
      // moved together, so the cursor could never reach another icon.
      // Frozen ring + moving hand = point/pinch works with one hand,
      // and a second pointing hand works too.
      ringKeep = 2.5;
    }
    if (heldFor > 0.05 && !ringOn) {
      hx.beginPath();
      hx.arc(palmHand.pts[9].x, palmHand.pts[9].y, size * 0.7, -Math.PI / 2, -Math.PI / 2 + Math.PI * 2 * Math.min(1, heldFor / 0.9));
      hx.strokeStyle = '#5ee0ff';
      hx.lineWidth = 6;
      hx.stroke();
    }
  } else {
    palmHold.reset();
    if (ringOn) {
      ringKeep -= dt;
      if (ringKeep <= 0) hideRing();
    }
  }

  // Keep the frozen ring alive while the user is aiming at it: hovering
  // an icon or pointing at all refreshes the timeout, so switching the
  // same hand from open-palm to pointing does not lose the ring mid-move.
  if (ringOn && (pointing || (hoverEl && ringEl.contains(hoverEl)))) {
    ringKeep = 2.5;
  }

  const hot = !!hoverEl || pinchDet.isPinching || !!over;
  const g = hx.createLinearGradient(P.pts[0].x, P.pts[0].y, cur.x, cur.y);
  g.addColorStop(0, 'rgba(255,255,255,0)');
  g.addColorStop(1, hot ? 'rgba(94,224,255,.95)' : 'rgba(255,255,255,.8)');
  if (!pointing) {
    hx.strokeStyle = g;
    hx.lineWidth = 3;
    hx.beginPath();
    hx.moveTo(P.pts[0].x, P.pts[0].y);
    hx.lineTo(cur.x, cur.y);
    hx.stroke();
  }
  hx.beginPath();
  hx.arc(cur.x, cur.y, pinchDet.isPinching ? 9 : pointing ? 11 : 15, 0, 7);
  hx.lineWidth = 3;
  hx.strokeStyle = mode === 'draw' ? penColor : hot ? '#5ee0ff' : '#fff';
  hx.stroke();
  if (pinchDet.isPinching) {
    hx.fillStyle = mode === 'draw' ? penColor : '#5ee0ff';
    hx.fill();
  }
  if (hoverEl && dwell.progress > 0.03) {
    const need = dwellNeedFor(hoverEl);
    hx.beginPath();
    hx.arc(cur.x, cur.y, 22, -Math.PI / 2, -Math.PI / 2 + Math.PI * 2 * Math.min(1, dwell.progress / need));
    hx.strokeStyle = '#5ee0ff';
    hx.lineWidth = 5;
    hx.stroke();
  }
  void fingerExtended;
  hxPainted = true;
  return hands.map((h) => h.pts[8]);
}

// ------------------------------------------------------- layout persistence
let homeYaw = 0;
function saveLayout(): void {
  try {
    const fixed = panelList.filter((o) => !o.userData.isWindow);
    const layout = buildSavedLayout({
      world,
      ytId,
      webUrl: webNav.current(),
      homeYaw,
      panels: fixed.map((o) => ({
        id: o.panelId as PanelId,
        pos: { x: o.position.x, y: o.position.y, z: o.position.z } as Vec3,
        dist: o.userData.dist,
        hidden: !!o.element.hidden,
      })),
      objs: objects.map((o) => ({
        kind: o.userData.kind,
        pos: { x: o.position.x, y: o.position.y, z: o.position.z } as Vec3,
        scale: o.scale.x,
        rotX: o.rotation.x,
        rotY: o.rotation.y,
      })),
      wins: wins.map((w) => ({
        url: w.url,
        pos: { x: w.o.position.x, y: w.o.position.y, z: w.o.position.z } as Vec3,
        dist: w.o.userData.dist,
        title: w.title,
      })),
      vrEnv,
    });
    localStorage.setItem(LAYOUT_KEY, serializeLayout(layout));
  } catch {
    /* storage unavailable */
  }
}
function restoreLayout(): boolean {
  homeYaw = yawOf({ x: flatFwd().x, y: flatFwd().y, z: flatFwd().z });
  let saved = null;
  try {
    saved = parseLayout(localStorage.getItem(LAYOUT_KEY));
  } catch {
    saved = null;
  }
  if (!saved) {
    layout360();
    toast('360° display ready — phone ghuriye charidike dekhen');
    return false;
  }
  if (saved.world !== 'vr') {
    // Legacy save from the old room/VR toggle: rebuild the 360° ring for the
    // fixed panels, but STILL restore web/YT/3D objects/windows below — an
    // early return here used to silently drop all of them.
    layout360();
  } else {
    for (const [id, p] of Object.entries(saved.panels)) {
      const o = panels.get(id as PanelId);
      if (!o || !p) continue;
      o.userData.dist = p.d || o.userData.dist;
      const w = worldPosFromSaved(p, homeYaw);
      o.position.set(w.x, w.y, w.z);
      o.lookAt(0, 0, 0);
      o.element.hidden = !!p.h;
    }
  }
  if (saved.web) {
    webNav.push(saved.web);
    setWebFrame(saved.web);
  }
  if (saved.yt && saved.yt !== ytId) loadYT(saved.yt);
  for (const d of saved.objs) {
    const g = addObject(d.k);
    const w = worldPosFromSaved({ p: d.p, d: 0, h: false }, homeYaw);
    g.position.set(w.x, w.y, w.z);
    g.scale.setScalar(d.s || 0.7);
    g.rotation.set(d.r[0], d.r[1], 0);
  }
  if (saved.vrEnv) vrEnv = vrEnvById(saved.vrEnv).id;
  for (const sw of saved.wins ?? []) {
    const w = worldPosFromSaved({ p: sw.p, d: sw.d || 1250, h: false }, homeYaw);
    spawnWindow(sw.u, {
      pos: { x: w.x, y: w.y, z: w.z } as Vec3,
      dist: sw.d || 1250,
      silent: true,
      title: sw.t,
    });
  }
  setWorld('vr');
  setPanelsLocked(false);
  toast('Welcome back. 360° layout restored. Pinch Play, then tap 🔊 for sound');
  return true;
}

// ----------------------------------------------------------------- main loop
let prev = performance.now();
let glHadObjects = false;
function loop(now: number): void {
  const dt = Math.min(0.1, (now - prev) / 1000);
  prev = now;
  renderFrames++;
  updCam(dt);
  updateLockedPanels();
  updateCompass();
  track(now);
  const tips = handle(dt);
  if (touchTip) tips.push(touchTip);
  updGame(dt, tips);
  animObjects(dt, now / 1000);
  if (world === 'space') drawEnv();
  if (world === 'vr' && vrEnv !== 'pass' && vrSky) vrSky.render(camera);
  drawFx(dt);
  // Skip the transparent 3D overlay pass when there is nothing 3D; clear it
  // once after the last object is removed so no stale pixels stay behind.
  if (objects.length) {
    gl.render(glScene, camera);
    glHadObjects = true;
  } else if (glHadObjects) {
    gl.clear();
    glHadObjects = false;
  }
  if (!flatO) css.render(scene, camera);
  syncNativeRects(now);
  if (now - fpsT > 1000) {
    fps = renderFrames;
    renderFrames = 0;
    fpsT = now;
    $('#dot').classList.toggle('ok', tips.length > 0);
    if (
      fps < 25 &&
      perfProfile !== 'saver' &&
      document.visibilityState === 'visible'
    ) {
      // Adaptive step-down: sustained low fps drops one profile level
      // (never raises automatically). Manual choice in Menu still wins
      // afterwards; at most one drop per 6 s of low fps.
      if (++lowFpsStreak >= 6) {
        lowFpsStreak = 0;
        const from = perfLabel(perfProfile);
        applyPerf(nextPerf(perfProfile));
        toast(`⚡ FPS kom chilo — Performance: ${from} → ${perfLabel(perfProfile)} (auto)`);
      }
    } else {
      lowFpsStreak = 0;
    }
    const gyroOn = motionMode !== 'off' && !!ori;
    const mouseOn = motionMode === 'mouse' && mouseMoved;
    $('#chipT').textContent =
      new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) +
      ' · ' +
      (workerReady || hl
        ? handsPaused
          ? 'Hands paused'
          : sides
            ? `Hands: ${sides}`
            : 'No hand detected'
        : 'Hands off') +
      ` · ${fps} fps · ${perfLabel(perfProfile)}` +
      (netOnline ? ' · Online' : ' · Offline') +
      (gyroOn ? ' · Gyro' : mouseOn ? ' · Mouse look' : ' · Fixed view') +
      ` · ${camLive() ? `Cam ${mirrorCamera ? 'Mirrored' : 'Raw'}` : 'Cam off'}`;
    if (!devP.element.hidden) renderDevStats();
  }
  requestAnimationFrame(loop);
}

// --------------------------------------------------------------------- start
// +/- controls on every panel except the video panel (original behaviour)
for (const o of panelList) {
  if (o === vid) continue;
  o.element.insertAdjacentHTML(
    'beforeend',
    '<div class="pctl"><button data-act="pSmall" aria-label="Smaller">−</button><button data-act="pBig" aria-label="Bigger">+</button></div>',
  );
}

let cameraFailed = false;
$('#go').addEventListener('click', async () => {
  const stEl = $('#st');
  const st = (t: string): void => {
    stEl.textContent = t;
  };
  const goBtn = $('#go') as HTMLButtonElement;
  goBtn.disabled = true;
  // Ask for fullscreen synchronously inside the tap (browser gesture rule).
  requestImmersive();
  const askMotion = async (): Promise<void> => {
    try {
      const DOE = window.DeviceOrientationEvent as any;
      if (DOE && typeof DOE.requestPermission === 'function') {
        motionOK = (await DOE.requestPermission()) === 'granted';
      } else {
        motionOK = 'DeviceOrientationEvent' in window;
      }
    } catch {
      motionOK = false;
    }
  };
  // ?demo=1 starts without a camera. If the camera fails, the button becomes
  // "Continue without camera" so the app is never a dead end; camera can
  // still be switched on later from My room / Real room.
  const useCamera = !DEMO && !cameraFailed;
  if (useCamera) {
    await askMotion();
    try {
      st('Opening camera…');
      await openCamera();
    } catch (err) {
      cameraFailed = true;
      st(camErrText(err));
      goBtn.innerHTML = '▶&nbsp; Continue without camera';
      goBtn.disabled = false;
      return;
    }
    st('Loading hand tracking (about 8 MB)…');
    // Never hang the whole app on the MediaPipe CDN: start anyway after 15 s
    // and let the model finish loading in the background.
    const handsP = beginHands(st);
    const ok = await Promise.race([
      handsP,
      new Promise<boolean>((r) => setTimeout(() => r(false), 15000)),
    ]);
    if (!ok) {
      void handsP.then((ready) => {
        if (!ready) toast('Hand tracking load hoyni — buttons/touch still work');
      });
    }
  } else {
    await askMotion();
    cam.style.background = '#05070f';
    // No camera: still honour ?mirror=0|1.
    const mirrorParam = urlParams.get('mirror');
    if (mirrorParam === '1') mirrorCamera = true;
    else if (mirrorParam === '0') mirrorCamera = false;
    applyMirror();
  }
  $('#start').remove();
  void requestWakeLock();
  loadYT('aqz-KE-bpKQ');
  void loadWeather();
  setInterval(() => void loadWeather(), 15 * 60 * 1000);
  setWorld('vr');
  setPanelsLocked(false);
  layout360();
  fpsT = performance.now();
  renderFrames = 0;
  requestAnimationFrame(loop);
  addEventListener('pagehide', saveLayout);
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) saveLayout();
    else if (wakeLock !== null) void requestWakeLock();
  });
  setTimeout(() => {
    restoreLayout();
    // 360° is always world-anchored: never camera-lock the panels.
    setPanelsLocked(false);
    // periodic save skipped while hidden (visibilitychange saves on hide anyway)
    setInterval(() => {
      if (!document.hidden) saveLayout();
    }, 3000);
  }, 450);
  if (!motionOK) toast('Motion is off, so things will not stay put');
});
