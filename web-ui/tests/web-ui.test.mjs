// Node tests for the compiled pure modules (dist/*.js).
// Run: npm test   (tsc build happens first)
import { test } from 'node:test';
import assert from 'node:assert/strict';

import {
  classifyGesture,
  pinchRatio,
  PinchDetector,
  DwellClicker,
  PalmHoldDetector,
  CursorSmoother,
  panelDistanceFromSpan,
  landmarkToScreen,
  decideMirror,
  isPhoneLikeDevice,
} from '../dist/gestures.js';
import { inQuad, penDepth, resizePanelDistance, rotateAroundY, yawOf } from '../dist/geometry.js';
import { buildSavedLayout, parseLayout, serializeLayout, RING_APPS, RING360_LAYOUT } from '../dist/panels.js';
import { parseYouTubeId, embedUrl, ytCommand } from '../dist/youtube.js';
import { wmoInfo, forecastUrl, nextHours } from '../dist/weather.js';
import {
  shouldAddStrokePoint,
  spawnInterval,
  balloonPopped,
  stepParticles,
  bestScore,
} from '../dist/drawGame.js';
import { preferH264 } from '../dist/cast.js';
import {
  normalizeWebUrl,
  bookmarkName,
  DEFAULT_BROWSER_URL,
  isSafeWebUrl,
  defaultHostAddr,
  resolveServiceUrl,
  pickSuspendVictims,
} from '../dist/browser.js';
import {
  PERF_PROFILES,
  perfById,
  nextPerf,
  defaultPerfForDevice,
  effectiveDpr,
} from '../dist/perf.js';
import { cameraAttempts, isFatalCameraError, otherFacing, facingLabel } from '../dist/camera.js';
import { calcInitial, calcPress, parseNotes, serializeNotes, noteWordCount } from '../dist/apps.js';
import { parseVoiceCommand } from '../dist/voice.js';
import { parseNativeStateEvent, sanitizeNativeRect, detectNativeBridge, NativeBridgeClient } from '../dist/native-bridge.js';
import { perfLabel } from '../dist/perf.js';
import { smoothLandmarks, mouseLookAngles, OneEuroFilter, GestureStabilizer } from '../dist/gestures.js';
import { stepSpring, SPRING_PRESETS, isSpringSettled, sampleSpringCurve } from '../dist/animations.js';
import {
  SEARCH_ENGINES,
  engineById,
  resolveBrowserInput,
  clampMaxActiveWins,
  parseBrowserSettings,
  serializeBrowserSettings,
  NavStack,
  parseBookmarks,
  toggleBookmark,
  isBookmarked,
  suggestAddresses,
  isIframeBlockedEngine,
} from '../dist/browser-core.js';
import {
  VR_ENVS,
  compassX,
  pickWinSlot,
  relativeYaw,
  vrEnvById,
  vrEnvShader,
  wrapPi,
} from '../dist/vr.js';

const lm = (x, y) => ({ x, y, z: 0 });
function baseHand(mut) {
  const h = Array.from({ length: 21 }, () => lm(0, 0));
  h[0] = lm(0.5, 0.9);
  h[9] = lm(0.5, 0.5);
  mut(h);
  return h;
}

test('gesture classification matches C++/Rust/Kotlin thresholds', () => {
  const open = baseHand((h) => {
    h[4] = lm(0.25, 0.55);
    h[6] = lm(0.38, 0.45); h[8] = lm(0.35, 0.2);
    h[10] = lm(0.49, 0.42); h[12] = lm(0.5, 0.15);
    h[14] = lm(0.6, 0.42); h[16] = lm(0.65, 0.2);
    h[18] = lm(0.7, 0.48); h[20] = lm(0.8, 0.3);
  });
  assert.equal(classifyGesture(open), 'open_palm');

  const fist = baseHand((h) => {
    h[4] = lm(0.38, 0.6);
    h[6] = lm(0.38, 0.38); h[8] = lm(0.4, 0.45);
    h[10] = lm(0.49, 0.35); h[12] = lm(0.48, 0.42);
    h[14] = lm(0.6, 0.35); h[16] = lm(0.56, 0.42);
    h[18] = lm(0.7, 0.38); h[20] = lm(0.64, 0.45);
  });
  assert.equal(classifyGesture(fist), 'fist');

  const pinch = baseHand((h) => {
    h[4] = lm(0.36, 0.22);
    h[6] = lm(0.38, 0.45); h[8] = lm(0.35, 0.2);
    h[10] = lm(0.49, 0.42); h[12] = lm(0.5, 0.4);
    h[14] = lm(0.6, 0.42); h[16] = lm(0.65, 0.4);
    h[18] = lm(0.7, 0.48); h[20] = lm(0.72, 0.45);
  });
  assert.ok(pinchRatio(pinch) < 0.33);
  assert.equal(classifyGesture(pinch), 'pinch');

  const point = baseHand((h) => {
    h[4] = lm(0.2, 0.6);
    h[6] = lm(0.5, 0.45); h[8] = lm(0.5, 0.1);
    h[10] = lm(0.52, 0.48); h[12] = lm(0.55, 0.5);
    h[14] = lm(0.6, 0.48); h[16] = lm(0.62, 0.52);
    h[18] = lm(0.68, 0.5); h[20] = lm(0.7, 0.55);
  });
  assert.equal(classifyGesture(point), 'pointing');
});

test('pinch hysteresis: starts < .33, ends > .50', () => {
  const d = new PinchDetector();
  assert.equal(d.update(0.4), null);
  assert.equal(d.update(0.32), 'start');
  assert.equal(d.update(0.4), null);
  assert.equal(d.update(0.51), 'end');
  assert.equal(d.isPinching, false);
});

test('dwell fires once per hover after the need time', () => {
  const d = new DwellClicker();
  assert.equal(d.update('play', 0.55, 0.3), false);
  assert.equal(d.update('play', 0.55, 0.3), true);
  assert.equal(d.update('play', 0.55, 0.3), false); // latched
  assert.equal(d.update(null, 0.55, 0.1), false);
  assert.equal(d.update('play', 0.55, 0.6), true); // again after losing hover
});

test('palm hold opens after 0.45s held still', () => {
  const p = new PalmHoldDetector();
  let r;
  for (let i = 0; i < 5; i++) r = p.update(true, { x: 100, y: 100 }, 100, 0.1);
  assert.equal(r.shouldOpen, false); // 0.4s accumulated (first frame sets pos)
  r = p.update(true, { x: 100, y: 100 }, 100, 0.1);
  assert.equal(r.shouldOpen, true);
});

test('cursor smoother snaps first, then lerps .55 / .40 pinching', () => {
  const c = new CursorSmoother();
  assert.deepEqual(c.point({ x: 100, y: 0 }, false), { x: 100, y: 0 });
  const p = c.point({ x: 200, y: 0 }, false);
  assert.ok(Math.abs(p.x - 155) < 1e-9);
});

test('geometry: inQuad, penDepth clamp, panel resize, yaw round-trip', () => {
  assert.equal(inQuad(5, 5, [[0, 0], [10, 0], [10, 10], [0, 10]]), true);
  assert.equal(inQuad(15, 5, [[0, 0], [10, 0], [10, 10], [0, 10]]), false);
  assert.equal(penDepth(1000), 450); // clamped low
  assert.equal(penDepth(40), 1700); // clamped high: 110000/40 > 1700
  assert.equal(resizePanelDistance(10000, 2), 3000);
  assert.equal(resizePanelDistance(100, 1), 420);
  const v = { x: 0, y: 0, z: -1000 };
  const back = rotateAroundY(v, -yawOf(v));
  assert.ok(Math.abs(back.z + 1000) < 1e-9);
});

test('two-hand span: spreading hands brings panel closer', () => {
  assert.equal(panelDistanceFromSpan(200, 100, 1000), 500);
  assert.equal(panelDistanceFromSpan(0, 0, 1000), 1000);
});

test('landmarkToScreen cover-fit centre', () => {
  const p = landmarkToScreen({ x: 0.5, y: 0.5 }, 1280, 720, 400, 800);
  assert.ok(Math.abs(p.x - 200) < 1e-9 && Math.abs(p.y - 400) < 1e-9);
});

test('landmarkToScreen mirrored flips x around the view centre', () => {
  const raw = landmarkToScreen({ x: 0.25, y: 0.5 }, 1280, 720, 400, 800);
  const mir = landmarkToScreen({ x: 0.25, y: 0.5 }, 1280, 720, 400, 800, true);
  // Mirrored point is the horizontal mirror image of the raw point.
  assert.ok(Math.abs(mir.x - (400 - raw.x)) < 1e-9, `mirrored ${mir.x} vs ${400 - raw.x}`);
  assert.equal(mir.y, raw.y);
  // Default (unmirrored) behaviour unchanged.
  const def = landmarkToScreen({ x: 0.25, y: 0.5 }, 1280, 720, 400, 800);
  assert.equal(def.x, raw.x);
});

test('decideMirror: laptop front cam mirrors, phone back cam stays raw (default)', () => {
  // Laptop (phoneLike=false): ALWAYS mirror — front webcam, whatever
  // facingMode it misreports. This is the reported bug case.
  assert.equal(decideMirror('user', false), true);
  assert.equal(decideMirror('environment', false), true); // misreported PC webcam
  assert.equal(decideMirror('back', false), true);
  assert.equal(decideMirror(undefined, false), true);
  assert.equal(decideMirror('', false), true);
  // Phone (phoneLike=true): front selfie mirrors, back/default stays raw.
  assert.equal(decideMirror('user', true), true);
  assert.equal(decideMirror('environment', true), false);
  assert.equal(decideMirror('back', true), false);
  assert.equal(decideMirror(undefined, true), false);
});

test('isPhoneLikeDevice: touchscreen laptop is NOT a phone', () => {
  const winUA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36';
  const iphoneUA = 'Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148';
  const androidUA = 'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36';
  assert.equal(isPhoneLikeDevice(winUA, false, false), false); // laptop, fine pointer
  assert.equal(isPhoneLikeDevice(winUA, true, false), false); // touchscreen laptop, big screen
  assert.equal(isPhoneLikeDevice(iphoneUA, true, true), true);
  assert.equal(isPhoneLikeDevice(androidUA, true, true), true);
});

test('youtube parsing + embed + command', () => {
  assert.equal(parseYouTubeId('https://www.youtube.com/watch?v=aqz-KE-bpKQ'), 'aqz-KE-bpKQ');
  assert.equal(parseYouTubeId('https://youtu.be/aqz-KE-bpKQ?t=9'), 'aqz-KE-bpKQ');
  assert.equal(parseYouTubeId('aqz-KE-bpKQ'), 'aqz-KE-bpKQ');
  assert.equal(parseYouTubeId('not a link'), null);
  assert.ok(embedUrl('aqz-KE-bpKQ', 'http://localhost:18765').includes('origin=http%3A%2F%2Flocalhost%3A18765'));
  assert.equal(ytCommand('playVideo'), '{"event":"command","func":"playVideo","args":[]}');
});

test('weather WMO bands + next hours', () => {
  assert.equal(wmoInfo(0).label, 'Clear');
  assert.equal(wmoInfo(3).label, 'Cloudy');
  assert.equal(wmoInfo(61).label, 'Rain');
  assert.equal(wmoInfo(95).label, 'Thunderstorm');
  assert.ok(forecastUrl(11, 77).includes('api.open-meteo.com'));
  const times = ['2026-12-15T10:00', '2026-12-15T11:00', '2026-12-15T12:00', '2026-12-15T13:00'];
  const hrs = nextHours(times, [0, 1, 2, 3], [20, 21, 22, 23], times[1], 2);
  assert.equal(hrs.length, 2);
  assert.equal(hrs[0].hour, '12h');
  assert.equal(hrs[0].tempC, 22);
});

test('draw/game helpers', () => {
  assert.equal(shouldAddStrokePoint({ x: 0, y: 0 }, { x: 2, y: 0 }), false);
  assert.equal(shouldAddStrokePoint({ x: 0, y: 0 }, { x: 4, y: 0 }), true);
  assert.ok(Math.abs(spawnInterval(0) - 0.95) < 1e-9);
  assert.equal(spawnInterval(1000), 0.45);
  assert.equal(balloonPopped({ x: 10, y: 10, r: 20 }, [{ x: 12, y: 10 }]), true);
  assert.equal(balloonPopped({ x: 10, y: 10, r: 20 }, [{ x: 100, y: 10 }]), false);
  let parts = [{ x: 0, y: 0, vx: 0, vy: 0, life: 0.5, maxLife: 0.6, color: '#fff' }];
  parts = stepParticles(parts, 0.1);
  assert.equal(parts.length, 1);
  assert.ok(parts[0].vy > 0); // gravity pulls down (+y)
  assert.equal(bestScore(3, 7), 7);
  assert.equal(bestScore(9, 7), 9);
});

test('layout serialize/parse round-trip + garbage tolerance', () => {
  const saved = buildSavedLayout({
    world: 'space',
    ytId: 'aqz-KE-bpKQ',
    webUrl: 'https://example.com',
    homeYaw: 0.5,
    panels: [{ id: 'vid', pos: { x: 0, y: 0, z: -1950 }, dist: 1950, hidden: false }],
    objs: [],
  });
  const parsed = parseLayout(serializeLayout(saved));
  assert.equal(parsed.world, 'space');
  assert.equal(parsed.yt, 'aqz-KE-bpKQ');
  assert.equal(parsed.panels.vid.d, 1950);
  assert.equal(parseLayout('not json'), null);
  assert.equal(parseLayout(null), null);
});

test('round menu = Weather + Time + Browser (same menu as the clock)', () => {
  assert.deepEqual(RING_APPS.map((a) => a.name), ['Weather', 'Time', 'Browser']);
  assert.deepEqual(RING_APPS.map((a) => a.action), ['wxHere', 'clockHere', 'webHere']);
});

test('360° ring: all fixed panels placed once around the user', () => {
  const ids = RING360_LAYOUT.map((s) => s.id);
  assert.equal(new Set(ids).size, ids.length);
  for (const id of ['vid', 'info', 'web', 'clock', 'wx', 'stocks', 'sp', 'ps']) {
    assert.ok(ids.includes(id), `${id} is on the 360 ring`);
  }
  const yaws = RING360_LAYOUT.map((s) => wrapPi(s.yaw));
  assert.ok(yaws.some((y) => y > 2.5), 'something sits behind the user');
  assert.ok(yaws.some((y) => y < -2.5), 'something sits on the far right');
});

test('360° environment catalog: default Aurora, real room = camera pass', () => {
  assert.equal(VR_ENVS.length, 6);
  assert.ok(VR_ENVS.some((e) => e.id === 'nature'));
  assert.equal(vrEnvById(null).id, 'aurora');
  assert.equal(vrEnvById('nope').id, 'aurora');
  assert.equal(vrEnvById('pass').id, 'pass');
  assert.equal(vrEnvShader('pass'), 0);
  assert.notEqual(vrEnvShader('space'), 0);
});

test('compass maths: left is left, right is right, behind wraps', () => {
  assert.ok(Math.abs(relativeYaw(0, -1, -1, 0) - Math.PI / 2) < 1e-9); // target left
  assert.ok(Math.abs(relativeYaw(0, -1, 1, 0) + Math.PI / 2) < 1e-9); // target right
  assert.ok(Math.abs(compassX(Math.PI / 2) - 0.25) < 1e-9);
  assert.ok(Math.abs(compassX(-Math.PI / 2) - 0.75) < 1e-9);
  assert.equal(compassX(0), 0.5);
  assert.ok(Math.abs(wrapPi(Math.PI * 3) + Math.PI) < 1e-9);
});

test('open-anything windows: next free 360° slot, never on top', () => {
  assert.equal(pickWinSlot([]), 0);
  assert.ok(Math.abs(pickWinSlot([0]) - 0.62) < 1e-9);
  const many = [0, 0.62, -0.62, 1.24, -1.24];
  const slot = pickWinSlot(many);
  for (const e of many) assert.ok(Math.abs(wrapPi(slot - e)) >= 0.48);
});

test('saved 360° windows + environment survive a layout round-trip', () => {
  const saved = buildSavedLayout({
    world: 'vr',
    ytId: '',
    webUrl: '',
    homeYaw: 0,
    panels: [],
    objs: [],
    wins: [{ url: 'https://example.com', pos: { x: 0, y: 0, z: -1200 }, dist: 1200, title: 'Example' }],
    vrEnv: 'sunset',
  });
  const parsed = parseLayout(serializeLayout(saved));
  assert.equal(parsed.world, 'vr');
  assert.equal(parsed.vrEnv, 'sunset');
  assert.equal(parsed.wins.length, 1);
  assert.equal(parsed.wins[0].u, 'https://example.com');
  assert.equal(parsed.wins[0].d, 1200);
  assert.equal(parsed.wins[0].t, 'Example');
  const bad = parseLayout(JSON.stringify({ version: 2, wins: [{ u: 3 }, { u: 'ok', p: [0, 0, -1] }] }));
  assert.equal(bad.wins.length, 1);
  assert.equal(bad.wins[0].u, 'ok');
});

test('browser URL normalization: sites, localhost apps, search', () => {
  assert.equal(normalizeWebUrl('example.com'), 'https://example.com');
  assert.equal(normalizeWebUrl('https://x.com/a'), 'https://x.com/a');
  assert.equal(normalizeWebUrl('http://127.0.0.1:5678/'), 'http://127.0.0.1:5678/');
  assert.equal(normalizeWebUrl('127.0.0.1:5678'), 'http://127.0.0.1:5678');
  assert.equal(normalizeWebUrl('localhost:3000/app'), 'http://localhost:3000/app');
  assert.equal(normalizeWebUrl(''), DEFAULT_BROWSER_URL);
  assert.equal(normalizeWebUrl('/browser-app/index.html'), 'browser-app/index.html');
  assert.equal(normalizeWebUrl('browser-app/index.html?url=x'), 'browser-app/index.html?url=x');
  assert.ok(normalizeWebUrl('hello world').includes('wikipedia.org/w/index.php?search=hello%20world'));
  assert.equal(bookmarkName('https://www.youtube.com/watch?v=x'), 'www.youtube.com/watch');
});

test('smoothLandmarks damps jitter but follows steady motion', () => {
  const a = [{ x: 0.5, y: 0.5, z: 0 }];
  const b = [{ x: 0.6, y: 0.5, z: 0 }];
  const s = smoothLandmarks(a, b, 0.55);
  assert.ok(Math.abs(s[0].x - 0.555) < 1e-9);
  assert.deepEqual(smoothLandmarks(null, b), b);
  assert.deepEqual(smoothLandmarks(a, b, 1), b);
});

test('mouseLookAngles: right looks right, up looks up, clamped', () => {
  assert.deepEqual(mouseLookAngles(0, 0), { yaw: 0, pitch: 0 });
  const right = mouseLookAngles(1, 0);
  assert.ok(right.yaw < 0); // negative Y yaw turns heading right
  const up = mouseLookAngles(0, -1);
  assert.ok(up.pitch > 0);
  assert.equal(mouseLookAngles(5, 5).yaw, -0.55);
  assert.equal(mouseLookAngles(5, 5).pitch, -0.32);
});

test('preferH264 moves H264 payload types first in m=video', () => {
  const sdp = [
    'v=0',
    'm=video 9 UDP/TLS/RTP/SAVPF 96 97 98',
    'a=rtpmap:96 VP8/90000',
    'a=rtpmap:97 H264/90000',
    'a=rtpmap:98 rtx/90000',
  ].join('\r\n');
  const out = preferH264(sdp);
  assert.ok(out.includes('m=video 9 UDP/TLS/RTP/SAVPF 97 96 98'));
  assert.equal(preferH264('v=0\r\nm=audio 9 x\r\n'), 'v=0\r\nm=audio 9 x\r\n');
});

test('cameraAttempts: preferred lens first, other lens second, bare request last', () => {
  const back = cameraAttempts('environment');
  assert.equal(back.length, 3);
  assert.deepEqual(back[0].facingMode, { ideal: 'environment' });
  assert.deepEqual(back[1].facingMode, { ideal: 'user' });
  assert.equal(back[2].facingMode, undefined);
  // A single-lens device must still be able to fall back to the bare request.
  assert.ok(back.every((c) => !c.width?.exact && !c.height?.exact));
  const front = cameraAttempts('user');
  assert.deepEqual(front[0].facingMode, { ideal: 'user' });
});

test('isFatalCameraError: permission errors are fatal, the rest are retryable', () => {
  assert.equal(isFatalCameraError('NotAllowedError'), true);
  assert.equal(isFatalCameraError('SecurityError'), true);
  assert.equal(isFatalCameraError('NotFoundError'), false);
  assert.equal(isFatalCameraError('OverconstrainedError'), false);
  assert.equal(isFatalCameraError('NotReadableError'), false);
  assert.equal(isFatalCameraError('AbortError'), false);
  assert.equal(isFatalCameraError(undefined), false);
});

test('otherFacing / facingLabel: both lenses round-trip', () => {
  assert.equal(otherFacing('environment'), 'user');
  assert.equal(otherFacing('user'), 'environment');
  assert.equal(facingLabel('environment'), 'back');
  assert.equal(facingLabel('user'), 'front');
});

test('unsafe URL schemes are rejected to the default page', () => {
  assert.equal(isSafeWebUrl('javascript:alert(1)'), false);
  assert.equal(isSafeWebUrl('DATA:text/html,x'), false);
  assert.equal(isSafeWebUrl('java\tscript:alert(1)'), false);
  assert.equal(isSafeWebUrl('https://example.com'), true);
  assert.equal(isSafeWebUrl('example.com'), true);
  assert.equal(normalizeWebUrl('javascript:alert(1)'), DEFAULT_BROWSER_URL);
  assert.equal(normalizeWebUrl('data:text/html,hi'), DEFAULT_BROWSER_URL);
  assert.equal(normalizeWebUrl('vbscript:msgbox'), DEFAULT_BROWSER_URL);
});

test('laptop host resolution: shortcuts follow the configured host', () => {
  assert.equal(defaultHostAddr('localhost'), '127.0.0.1');
  assert.equal(defaultHostAddr('127.0.0.1'), '127.0.0.1');
  assert.equal(defaultHostAddr('192.168.31.60'), '192.168.31.60');
  assert.equal(defaultHostAddr('famous-cougars-nail.loca.lt'), '');
  assert.equal(defaultHostAddr(''), '');
  // Shortcut keeps its own port; configured host replaces only the hostname.
  assert.equal(
    resolveServiceUrl('http://127.0.0.1:5678/', '192.168.31.60'),
    'http://192.168.31.60:5678/',
  );
  assert.equal(
    resolveServiceUrl('http://localhost:4096/', 'http://192.168.31.60/'),
    'http://192.168.31.60:4096/',
  );
  // Configured port wins when present; no host configured = untouched.
  assert.equal(
    resolveServiceUrl('http://127.0.0.1:5678/', '192.168.31.60:3000'),
    'http://192.168.31.60:3000/',
  );
  assert.equal(resolveServiceUrl('http://127.0.0.1:5678/', ''), 'http://127.0.0.1:5678/');
  // Non-local URLs and relative app paths are never rewritten.
  assert.equal(
    resolveServiceUrl('https://example.com/', '192.168.31.60'),
    'https://example.com/',
  );
  assert.equal(
    resolveServiceUrl('browser-app/index.html', '192.168.31.60'),
    'browser-app/index.html',
  );
});

test('window suspension budget: oldest non-active unload first', () => {
  assert.deepEqual(pickSuspendVictims([1, 2], 2, 2), []);
  assert.deepEqual(pickSuspendVictims([1, 2, 3], 3, 2), [1]);
  assert.deepEqual(pickSuspendVictims([1, 2, 3, 4], 4, 2), [1, 2]);
  // Active window is never a victim, even when it is the oldest.
  assert.deepEqual(pickSuspendVictims([1, 2, 3], 1, 2), [2]);
  assert.deepEqual(pickSuspendVictims([1, 2, 3], 1, 1), [2, 3]);
  assert.deepEqual(pickSuspendVictims([], null, 2), []);
});

test('perf profiles: ids, cycling, defaults, DPRclamp', () => {
  assert.equal(perfById('high'), 'high');
  assert.equal(perfById('saver'), 'saver');
  assert.equal(perfById('junk'), 'balanced');
  assert.equal(perfById(null), 'balanced');
  assert.equal(perfById(undefined), 'balanced');
  assert.equal(perfById('max'), 'max');
  assert.equal(nextPerf('max'), 'high');
  assert.equal(nextPerf('high'), 'balanced');
  assert.equal(nextPerf('balanced'), 'saver');
  assert.equal(nextPerf('saver'), 'max');
  assert.equal(defaultPerfForDevice(true, 8), 'balanced');
  assert.equal(defaultPerfForDevice(false, 16), 'high');
  assert.equal(defaultPerfForDevice(false, 2), 'saver');
  assert.equal(defaultPerfForDevice(false, 6), 'balanced');
  assert.equal(defaultPerfForDevice(false, 0), 'balanced');
  assert.equal(effectiveDpr(3, PERF_PROFILES.balanced, true), 1);
  assert.equal(effectiveDpr(3, PERF_PROFILES.high, true), 1.5);
  assert.equal(effectiveDpr(3, PERF_PROFILES.high, false), 2);
  assert.equal(effectiveDpr(1.25, PERF_PROFILES.saver, false), 1);
  assert.equal(effectiveDpr(0, PERF_PROFILES.balanced, true), 1);
  assert.ok(PERF_PROFILES.saver.detWidthPhone < PERF_PROFILES.balanced.detWidthPhone);
  assert.ok(PERF_PROFILES.saver.detIntervalMs > PERF_PROFILES.high.detIntervalMs);
  assert.equal(PERF_PROFILES.saver.blurEnabled, false);
  assert.equal(perfLabel('max'), 'High Quality');
  assert.equal(perfLabel('saver'), 'Battery Saver');
  assert.ok(PERF_PROFILES.max.detWidthPhone > PERF_PROFILES.high.detWidthPhone);
  assert.ok(PERF_PROFILES.max.detIntervalMs < PERF_PROFILES.high.detIntervalMs);
});

test('calculator: immediate execution, chaining, error lockout', () => {
  const seq = (keys) => keys.reduce((s, k) => calcPress(s, k), calcInitial());
  assert.equal(seq(['2', '+', '3', '=']).display, '5');
  assert.equal(seq(['2', '+', '3', '+', '4', '=']).display, '9');
  assert.equal(seq(['1', '0', '/', '4', '=']).display, '2.5');
  assert.equal(seq(['5', '+', '-', '3', '=']).display, '2'); // operator replaced
  assert.equal(seq(['1', '/', '0', '=']).display, 'Error');
  assert.equal(seq(['1', '/', '0', '=', '5']).display, 'Error'); // locked until C
  assert.equal(seq(['1', '/', '0', '=', 'C', '7']).display, '7');
  assert.equal(seq(['1', '.', '5', '+', '2', '.', '2', '5', '=']).display, '3.75');
  assert.equal(seq(['1', '2', 'back']).display, '1');
  assert.equal(seq(['0', '0', '7']).display, '7');
  assert.equal(seq(['.']).display, '0.');
  assert.equal(seq(['1', '.', '.', '5']).display, '1.5'); // second dot ignored
});

test('notes: parse/serialize round-trip, caps, word count', () => {
  assert.equal(parseNotes(serializeNotes('hello spatial world')), 'hello spatial world');
  assert.equal(parseNotes('garbage'), '');
  assert.equal(parseNotes(null), '');
  assert.equal(parseNotes(JSON.stringify({ text: 5 })), '');
  assert.equal(noteWordCount(''), 0);
  assert.equal(noteWordCount('  one  two three '), 3);
  assert.equal(serializeNotes('x'.repeat(200_000)).length <= 100_100, true);
});

test('voice parser: apps, open/search prefixes, actions, unknown', () => {
  assert.deepEqual(parseVoiceCommand('open youtube'), { type: 'open', target: 'youtube' });
  assert.deepEqual(parseVoiceCommand('search vision pro price'), { type: 'search', query: 'vision pro price' });
  assert.deepEqual(parseVoiceCommand('show me the weather'), { type: 'app', app: 'wx' });
  assert.deepEqual(parseVoiceCommand('calculator please'), { type: 'app', app: 'calc' });
  assert.deepEqual(parseVoiceCommand('take a screenshot'), { type: 'action', action: 'snap' });
  assert.deepEqual(parseVoiceCommand('open the menu'), { type: 'action', action: 'menu' });
  assert.equal(parseVoiceCommand(''), null);
  assert.equal(parseVoiceCommand('blargh unknown words'), null);
});

test('native bridge v2: state validation, rect sanitize, request correlation', async () => {
  assert.deepEqual(
    parseNativeStateEvent({ type: 'state', windowId: 3, url: 'https://example.com/', title: 'Ex', loading: true, progress: 42, canGoBack: true }),
    { type: 'state', windowId: 3, url: 'https://example.com/', title: 'Ex', loading: true, progress: 42, canGoBack: true },
  );
  assert.equal(parseNativeStateEvent({ type: 'state', url: 'javascript:alert(1)' }).url, undefined);
  assert.equal(parseNativeStateEvent({ type: 'state', url: 'file:///etc/passwd' }).url, undefined);
  assert.equal(parseNativeStateEvent({ type: 'nope' }), null);
  assert.equal(parseNativeStateEvent(null), null);
  assert.deepEqual(
    sanitizeNativeRect({ left: 10.6, top: -5, width: 99999, height: 100, visible: true }),
    { left: 11, top: -5, width: 10000, height: 100, visible: true },
  );
  assert.equal(sanitizeNativeRect('junk'), null);
  assert.equal(detectNativeBridge({}), null);
  assert.equal(detectNativeBridge({ VisionXRNative: { version: 1, postMessage: () => {} } }), null);

  const sent = [];
  const events = [];
  const win = {
    VisionXRNative: { version: 2, postMessage: (s) => sent.push(JSON.parse(s)) },
  };
  const client = NativeBridgeClient.connect((e) => events.push(e), win);
  assert.ok(client);
  const p = client.request({ type: 'open', windowId: 7, url: 'https://example.com/' });
  assert.equal(sent.length, 1);
  assert.equal(sent[0].v, 2);
  assert.equal(sent[0].type, 'open');
  assert.equal(sent[0].windowId, 7);
  win.__visionxrNativeEvent(JSON.stringify({ type: 'result', id: sent[0].id, ok: true }));
  assert.equal(await p, true);
  win.__visionxrNativeEvent(JSON.stringify({ type: 'state', windowId: 7, url: 'https://example.com/a', loading: false }));
  assert.equal(events.length, 1);
  assert.equal(events[0].url, 'https://example.com/a');
  client.fire({ type: 'rect', windowId: 7, rect: { left: 0, top: 0, width: 100, height: 50, visible: true } });
  assert.equal(sent[1].type, 'rect');
  assert.equal(sent[1].rect.width, 100);
});

test('browser-core: search engines + settings clamps and round-trip', () => {
  assert.equal(engineById('google').template.includes('google.com/search'), true);
  assert.equal(engineById('junk').id, 'wikipedia'); // iframe-safe default
  assert.equal(engineById(null).id, 'wikipedia');
  assert.equal(isIframeBlockedEngine('google'), true);
  assert.equal(isIframeBlockedEngine('duckduckgo'), true);
  assert.equal(isIframeBlockedEngine('wikipedia'), false);
  assert.equal(isIframeBlockedEngine('bing'), false);
  assert.ok(SEARCH_ENGINES.some((e) => e.id === 'duckduckgo'));
  // Address-bar input uses chosen engine only for plain searches.
  const ddg = parseBrowserSettings(JSON.stringify({ engineId: 'duckduckgo', maxActiveWins: 3 }));
  assert.equal(resolveBrowserInput('visionxr spatial ui', ddg), 'https://duckduckgo.com/?q=visionxr%20spatial%20ui');
  assert.equal(resolveBrowserInput('example.com/x', ddg), 'https://example.com/x');
  assert.equal(resolveBrowserInput('127.0.0.1:5678', ddg), 'http://127.0.0.1:5678');
  // Limits clamp to 1..3, garbage falls back to defaults.
  assert.equal(clampMaxActiveWins(0), 1);
  assert.equal(clampMaxActiveWins(99), 3);
  assert.equal(clampMaxActiveWins(2.6), 3);
  assert.equal(clampMaxActiveWins('x'), 2);
  const dflt = parseBrowserSettings(null);
  assert.equal(dflt.engineId, 'wikipedia');
  assert.equal(dflt.maxActiveWins, 2);
  assert.equal(parseBrowserSettings('not json').maxActiveWins, 2);
  const rt = parseBrowserSettings(serializeBrowserSettings({ engineId: 'bing', maxActiveWins: 1 }));
  assert.equal(rt.engineId, 'bing');
  assert.equal(rt.maxActiveWins, 1);
});

test('browser-core: NavStack back/forward, dedupe, cap, forward cleared on push', () => {
  const n = new NavStack(3);
  assert.equal(n.current(), '');
  assert.equal(n.back(), null);
  assert.equal(n.forward(), null);
  n.push('https://a.com');
  n.push('https://a.com'); // consecutive duplicate ignored
  n.push('https://b.com');
  n.push('https://c.com');
  n.push('https://d.com'); // cap 3 drops a.com
  assert.equal(n.current(), 'https://d.com');
  assert.equal(n.canBack, true);
  assert.equal(n.back(), 'https://c.com');
  assert.equal(n.back(), 'https://b.com');
  assert.equal(n.back(), null); // a.com was dropped by the cap
  assert.equal(n.forward(), 'https://c.com');
  assert.equal(n.canFwd, true);
  n.push('https://z.com'); // fresh navigation clears forward stack
  assert.equal(n.canFwd, false);
  assert.equal(n.current(), 'https://z.com');
  assert.equal(n.forward(), null);
});

test('browser-core: bookmarks parse/toggle/dedupe', () => {
  const list = parseBookmarks(JSON.stringify([
    { name: 'A', url: 'https://a.com' },
    { url: 'https://b.com' },
    { name: 'A dup', url: 'https://a.com' },
    { name: 3, url: 4 },
    null,
    { name: '', url: 'https://c.com' },
  ]));
  assert.equal(list.length, 3);
  assert.equal(list[1].name, 'https://b.com'); // missing name -> url
  assert.equal(isBookmarked(list, 'https://a.com'), true);
  const added = toggleBookmark(list, 'D', 'https://d.com');
  assert.equal(added.added, true);
  assert.equal(added.list.length, 4);
  assert.equal(list.length, 3); // input untouched
  const removed = toggleBookmark(added.list, 'D', 'https://d.com');
  assert.equal(removed.added, false);
  assert.equal(isBookmarked(removed.list, 'https://d.com'), false);
  assert.deepEqual(parseBookmarks('garbage'), []);
  assert.deepEqual(parseBookmarks(null), []);
});

test('browser-core: suggestAddresses dedupes bookmarks and history', () => {
  const bms = [{ name: 'GitHub', url: 'https://github.com' }];
  const hist = [
    { name: 'GitHub', url: 'https://github.com' },
    { name: 'Google Docs', url: 'https://docs.google.com' },
  ];
  assert.equal(suggestAddresses('g', bms, hist).length, 0);
  const hits = suggestAddresses('git', bms, hist);
  assert.equal(hits.length, 1);
  assert.equal(hits[0].url, 'https://github.com');
  assert.equal(suggestAddresses('go', bms, hist).length, 1);
});

test('animations: spring settles cleanly and guards large dt', () => {
  let s = { value: 0, velocity: 0, target: 1 };
  for (let i = 0; i < 120; i++) s = stepSpring(s, SPRING_PRESETS.windowOpen, 1 / 60);
  assert.equal(isSpringSettled(s), true);
  assert.equal(s.value, 1);
  const spiked = stepSpring({ value: 0, velocity: 0, target: 1 }, SPRING_PRESETS.windowOpen, 10);
  assert.ok(Number.isFinite(spiked.value));
  const curve = sampleSpringCurve(SPRING_PRESETS.sheet, 12);
  assert.equal(curve[0], 0);
  assert.equal(curve[curve.length - 1], 1);
});

test('gestures: OneEuroFilter and GestureStabilizer', () => {
  const f = new OneEuroFilter();
  let v = 0;
  for (let i = 0; i < 150; i++) v = f.filter(0.6, 1 / 60);
  assert.ok(Math.abs(v - 0.6) < 1e-3);
  assert.ok(Number.isFinite(f.filter(NaN, 1 / 60)));

  const stab = new GestureStabilizer(3);
  assert.equal(stab.update('pinch'), 'none');
  assert.equal(stab.update('pinch'), 'none');
  assert.equal(stab.update('pinch'), 'pinch');
  assert.equal(stab.update('fist'), 'pinch'); // single jitter frame ignored
  assert.equal(stab.update('none'), 'pinch');
});

test('native bridge v2: detects Android getVersion() and parses new events', () => {
  const mock = { VisionXRNative: { getVersion: () => 2, postMessage: () => {} } };
  assert.ok(detectNativeBridge(mock));
  assert.equal(parseNativeStateEvent({ type: 'closed', windowId: 5 }).windowId, 5);
  assert.deepEqual(
    parseNativeStateEvent({ type: 'find', windowId: 1, current: 2, total: 9, found: true }),
    { type: 'find', windowId: 1, current: 2, total: 9, found: true },
  );
  const dls = parseNativeStateEvent({ type: 'downloads', items: [{ name: 'a.pdf', sizeBytes: 1024, status: 'completed' }] });
  assert.equal(dls.items.length, 1);
  assert.equal(dls.items[0].name, 'a.pdf');
});
