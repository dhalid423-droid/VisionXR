// Gesture maths — TypeScript port of the original app's handle()
// (original single-file app, lines 837-904). Thresholds are identical to the
// C++ (native/cv-cpp), Rust (services/host-rust) and Kotlin (GestureMath)
// implementations so every layer classifies the same hand the same way.

export interface Landmark {
  x: number;
  y: number;
  z: number;
}

export interface Pt {
  x: number;
  y: number;
}

export type Hand = Landmark[];
export type GestureName = 'none' | 'pinch' | 'pointing' | 'open_palm' | 'fist';

export const PINCH_START = 0.33;
export const PINCH_END = 0.5;
export const TWO_HAND_PINCH = 0.36;
export const EXTEND_FACTOR = 1.12;

export function dist2d(a: { x: number; y: number }, b: { x: number; y: number }): number {
  return Math.hypot(a.x - b.x, a.y - b.y);
}

/** dist(thumb tip, index tip) / dist(wrist, middle-finger MCP). */
export function pinchRatio(hand: Hand): number {
  const size = dist2d(hand[0], hand[9]);
  return size <= 1e-9 ? 0 : dist2d(hand[4], hand[8]) / size;
}

export function fingerExtended(hand: Hand, tip: number, pip: number): boolean {
  return dist2d(hand[0], hand[tip]) > dist2d(hand[0], hand[pip]) * EXTEND_FACTOR;
}

const FINGERS: ReadonlyArray<readonly [number, number]> = [
  [8, 6],
  [12, 10],
  [16, 14],
  [20, 18],
];

export function isFist(hand: Hand): boolean {
  return FINGERS.every(([tip, pip]) => dist2d(hand[0], hand[tip]) < dist2d(hand[0], hand[pip]));
}

export function isOpenPalm(hand: Hand): boolean {
  return (
    pinchRatio(hand) > 0.6 &&
    FINGERS.every(([tip, pip]) => fingerExtended(hand, tip, pip))
  );
}

export function isPointing(hand: Hand): boolean {
  return (
    fingerExtended(hand, 8, 6) &&
    !fingerExtended(hand, 12, 10) &&
    !fingerExtended(hand, 16, 14) &&
    pinchRatio(hand) > 0.42
  );
}

/** Single-label classification. Precedence: fist > open_palm > pointing > pinch. */
export function classifyGesture(hand: Hand): GestureName {
  if (isFist(hand)) return 'fist';
  if (isOpenPalm(hand)) return 'open_palm';
  if (isPointing(hand)) return 'pointing';
  if (pinchRatio(hand) < PINCH_START) return 'pinch';
  return 'none';
}

/** Pinch with hysteresis, exactly as the original: start < .33, end > .50. */
export class PinchDetector {
  private pinching = false;
  get isPinching(): boolean {
    return this.pinching;
  }
  /** Returns 'start', 'end', or null for this frame's ratio. */
  update(ratio: number): 'start' | 'end' | null {
    if (!this.pinching && ratio < PINCH_START) {
      this.pinching = true;
      return 'start';
    }
    if (this.pinching && ratio > PINCH_END) {
      this.pinching = false;
      return 'end';
    }
    return null;
  }
  reset(): void {
    this.pinching = false;
  }
}

/**
 * Point-and-hold (dwell) clicking. `needFor` lets callers use the original
 * per-target times: keyboard keys .38s, app-ring icons .40s, buttons .55s.
 * Fires once per continuous hover, then stays latched until hover changes.
 */
export class DwellClicker {
  private hoverId: string | null = null;
  private dwellT = 0;
  private firedFor: string | null = null;

  update(id: string | null, needSeconds: number, dt: number): boolean {
    if (id === null) {
      this.dwellT = 0;
      this.firedFor = null;
      this.hoverId = null;
      return false;
    }
    if (id !== this.hoverId) {
      this.hoverId = id;
      this.dwellT = 0;
    }
    if (this.firedFor === id) return false;
    this.dwellT += dt;
    if (this.dwellT > needSeconds) {
      this.firedFor = id;
      this.dwellT = 0;
      return true;
    }
    return false;
  }
  get progress(): number {
    return this.dwellT;
  }
}

/** Open-palm-held-still detection that opens the palm app ring. */
export class PalmHoldDetector {
  private palmT = 0;
  private palmPos: Pt | null = null;
  private opened = false;

  /**
   * Feed each frame. `shouldOpen` is true once the palm has been held
   * (within 0.35 * handSize of the first position) for > 0.45s.
   */
  update(open: boolean, palm: Pt, handSize: number, dt: number): { shouldOpen: boolean; heldFor: number } {
    if (!open) {
      this.palmT = 0;
      this.palmPos = null;
      this.opened = false;
      return { shouldOpen: false, heldFor: 0 };
    }
    if (this.palmPos && dist2d(this.palmPos, palm) < handSize * 0.35) {
      this.palmT += dt;
    } else {
      this.palmT = 0;
      this.palmPos = { ...palm };
    }
    const shouldOpen = this.palmT > 0.45;
    if (shouldOpen) this.opened = true;
    return { shouldOpen, heldFor: this.palmT };
  }
  get isOpened(): boolean {
    return this.opened;
  }
  reset(): void {
    this.palmT = 0;
    this.palmPos = null;
    this.opened = false;
  }
}

/** Cursor smoothing from the original: k=0.55 resting, 0.40 while pinching. */
export class CursorSmoother {
  pos: Pt = { x: 0, y: 0 };
  on = false;
  point(target: Pt, pinching: boolean): Pt {
    if (!this.on) {
      this.pos = { ...target };
      this.on = true;
      return this.pos;
    }
    const k = pinching ? 0.4 : 0.55;
    this.pos.x += (target.x - this.pos.x) * k;
    this.pos.y += (target.y - this.pos.y) * k;
    return this.pos;
  }
  loseHand(): void {
    this.on = false;
  }
}

/** Two-hand pinch-to-resize factor (original twoHandScale). */
export function scaleFromSpan(span: number, span0: number, initial: number, min: number, max: number): number {
  if (span0 <= 0) return initial;
  const k = span / span0;
  return Math.min(max, Math.max(min, initial * k));
}

/** Panel distance variant: spreading hands apart brings the panel closer. */
export function panelDistanceFromSpan(span: number, span0: number, initialDist: number): number {
  if (span0 <= 0) return initialDist;
  const k = span / span0;
  return Math.min(3000, Math.max(420, initialDist / k));
}

/**
 * Exponential smoothing of normalized landmarks between frames.
 * Raw MediaPipe points jitter, which makes pinch ratios flicker near
 * thresholds and the skeleton/cursor shake. alpha ~0.55 keeps tracking
 * responsive while removing most jitter. Pure — unit-tested.
 */
export function smoothLandmarks(prev: Hand | null, next: Hand, alpha = 0.55): Hand {
  if (!prev || prev.length !== next.length) return next.map((p) => ({ ...p }));
  return next.map((p, i) => {
    const q = prev[i];
    return {
      x: q.x + (p.x - q.x) * alpha,
      y: q.y + (p.y - q.y) * alpha,
      z: q.z + (p.z - q.z) * alpha,
    };
  });
}

/**
 * Mouse-motion look angles from normalized cursor position (-1..1).
 * Mouse right -> look right (negative Y yaw), mouse up -> look up.
 * Used on laptop/desktop where no gyro exists, so "Motion on" works
 * with the mouse when deviceorientation never fires.
 */
export function mouseLookAngles(nx: number, ny: number): { yaw: number; pitch: number } {
  const cx = Math.min(1, Math.max(-1, nx));
  const cy = Math.min(1, Math.max(-1, ny));
  return { yaw: -cx * 0.55 + 0, pitch: -cy * 0.32 + 0 }; // +0 normalizes -0
}

/**
 * Landmark -> screen mapping for a cover-fit camera (original toScr).
 * `mirrored` flips x (1 - x): front/selfie cameras are displayed mirrored
 * (CSS scaleX(-1) on the <video>) so a hand moving to the user's right
 * also moves right on screen — landmarks must flip with the picture or
 * the skeleton/cursor detach from the video hand.
 */
/**
 * Phone-like device? Pure UA/pointer heuristic (the caller ORs in
 * navigator.userAgentData.mobile). Deliberately NOT maxTouchPoints:
 * touchscreen laptops report touch too, and treating them as phones
 * was the "still opposite" bug on laptop front cameras.
 */
export function isPhoneLikeDevice(ua: string, coarsePointer: boolean, smallScreen: boolean): boolean {
  if (/Android|iPhone|iPod|Mobile/i.test(ua)) return true;
  return coarsePointer && smallScreen;
}

/**
 * Decide preview mirroring. Rules (user-requested):
 *  - Front/user camera        -> mirror ON (every device)
 *  - Phone (back cam default) -> mirror OFF, as in the original app:
 *    the rear camera faces outward and the screen faces the user, so a
 *    raw image already tracks the user's hand direction.
 *  - Laptop/desktop (any cam) -> mirror ON: front webcams are used
 *    selfie-style, and many misreport facingMode "environment", which
 *    must never disable mirroring there.
 * Override anytime: Menu -> Mirror toggle, or ?mirror=0 / ?mirror=1.
 */
export function decideMirror(facingMode: string | undefined, phoneLike: boolean): boolean {
  if (facingMode === 'user') return true;
  if (phoneLike) return false;
  return true;
}

export function landmarkToScreen(
  p: { x: number; y: number },
  videoW: number,
  videoH: number,
  viewW: number,
  viewH: number,
  mirrored = false,
): Pt {
  const s = Math.max(viewW / videoW, viewH / videoH);
  const mx = mirrored ? 1 - p.x : p.x;
  return {
    x: mx * videoW * s + (viewW - videoW * s) / 2,
    y: p.y * videoH * s + (viewH - videoH * s) / 2,
  };
}

/**
 * One-Euro filter (matches C++ native/cv-cpp/src/visionxr_cv.cpp):
 * low lag during fast motion, rock-steady when hovering still.
 */
export class OneEuroFilter {
  private prevX = 0;
  private prevDx = 0;
  private initialized = false;

  constructor(
    private readonly minCutoff = 1.2,
    private readonly beta = 0.008,
    private readonly dCutoff = 1.0,
  ) {}

  private alpha(cutoff: number, dt: number): number {
    const tau = 1 / (2 * Math.PI * cutoff);
    return 1 / (1 + tau / Math.max(dt, 1e-6));
  }

  filter(x: number, dtSec: number): number {
    if (!Number.isFinite(x)) return this.initialized ? this.prevX : 0;
    const dt = Number.isFinite(dtSec) && dtSec > 1e-6 ? dtSec : 1e-6;
    if (!this.initialized) {
      this.prevX = x;
      this.prevDx = 0;
      this.initialized = true;
      return x;
    }
    const dx = (x - this.prevX) / dt;
    const aD = this.alpha(this.dCutoff, dt);
    const dxHat = aD * dx + (1 - aD) * this.prevDx;
    const cutoff = this.minCutoff + this.beta * Math.abs(dxHat);
    const a = this.alpha(cutoff, dt);
    const xHat = a * x + (1 - a) * this.prevX;
    this.prevX = xHat;
    this.prevDx = dxHat;
    return xHat;
  }

  reset(): void {
    this.initialized = false;
  }
}

/**
 * Gesture confidence / debounce stabilizer: requires `confirmFrames`
 * consecutive identical classifications before switching state, reducing
 * false-positive flickers near threshold boundaries.
 */
export class GestureStabilizer {
  private stable: GestureName = 'none';
  private candidate: GestureName = 'none';
  private count = 0;

  constructor(private readonly confirmFrames = 3) {}

  update(raw: GestureName): GestureName {
    if (raw === this.stable) {
      this.candidate = raw;
      this.count = 0;
      return this.stable;
    }
    if (raw === this.candidate) {
      this.count++;
    } else {
      this.candidate = raw;
      this.count = 1;
    }
    if (this.count >= this.confirmFrames) {
      this.stable = raw;
      this.count = 0;
    }
    return this.stable;
  }

  get current(): GestureName {
    return this.stable;
  }

  reset(): void {
    this.stable = 'none';
    this.candidate = 'none';
    this.count = 0;
  }
}
