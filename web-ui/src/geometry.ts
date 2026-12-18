// Small vector/geometry helpers ported from the original inline maths
// (panel placement, layout save/restore, pen depth, projection helpers).

export interface Vec3 {
  x: number;
  y: number;
  z: number;
}

export const UP: Vec3 = { x: 0, y: 1, z: 0 };

export function clamp(v: number, lo: number, hi: number): number {
  return Math.min(hi, Math.max(lo, v));
}

export function vec(x: number, y: number, z: number): Vec3 {
  return { x, y, z };
}

export function add(a: Vec3, b: Vec3): Vec3 {
  return { x: a.x + b.x, y: a.y + b.y, z: a.z + b.z };
}

export function scale(a: Vec3, s: number): Vec3 {
  return { x: a.x * s, y: a.y * s, z: a.z * s };
}

export function length(a: Vec3): number {
  return Math.hypot(a.x, a.y, a.z);
}

export function normalize(a: Vec3): Vec3 {
  const l = length(a) || 1;
  return scale(a, 1 / l);
}

/** Rotate around the Y axis (same convention as THREE.Vector3.applyAxisAngle). */
export function rotateAroundY(v: Vec3, angleRad: number): Vec3 {
  const c = Math.cos(angleRad);
  const s = Math.sin(angleRad);
  return {
    x: v.x * c + v.z * s,
    y: v.y,
    z: -v.x * s + v.z * c,
  };
}

/** Original: const yawOf = v => Math.atan2(-v.x, -v.z) */
export function yawOf(v: Vec3): number {
  return Math.atan2(-v.x, -v.z);
}

/** Point-in-quadrilateral test (original inQuad), winding-agnostic. */
export function inQuad(x: number, y: number, qd: ReadonlyArray<readonly [number, number]>): boolean {
  let s = 0;
  for (let i = 0; i < 4; i++) {
    const a = qd[i];
    const b = qd[(i + 1) % 4];
    const c = (b[0] - a[0]) * (y - a[1]) - (b[1] - a[1]) * (x - a[0]);
    if (c) {
      if (!s) s = Math.sign(c);
      else if (Math.sign(c) !== s) return false;
    }
  }
  return true;
}

/** Screen focal length in px for a vertical FOV (original focal()). */
export function focalFromFov(heightPx: number, fovDeg: number): number {
  return heightPx / 2 / Math.tan(((fovDeg * Math.PI) / 180) / 2);
}

/** Air-draw depth from apparent hand size (original penPoint). */
export function penDepth(handSizePx: number): number {
  return clamp(110000 / Math.max(handSizePx, 40), 450, 1700);
}

/** Balloon on-screen radius (original updGame: r = 70 * focal / depth). */
export function balloonRadiusPx(depth: number, focalPx: number): number {
  return (70 * focalPx) / Math.max(depth, 1);
}

/** Panel distance limits from the original resizeP(). */
export const PANEL_MIN_DIST = 420;
export const PANEL_MAX_DIST = 3000;
export function clampPanelDistance(d: number): number {
  return clamp(d, PANEL_MIN_DIST, PANEL_MAX_DIST);
}
export function resizePanelDistance(dist: number, k: number): number {
  return clampPanelDistance(dist * k);
}

/** Home-relative <-> world transforms used by layout save/restore. */
export function toSavedPos(pos: Vec3, homeYaw: number): [number, number, number] {
  const r = rotateAroundY(pos, -homeYaw);
  return [Math.round(r.x), Math.round(r.y), Math.round(r.z)];
}
export function fromSavedPos(a: readonly [number, number, number], homeYaw: number): Vec3 {
  return rotateAroundY(vec(a[0], a[1], a[2]), homeYaw);
}
