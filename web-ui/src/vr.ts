// 360° VR display helpers: environment catalog, compass maths and
// spatial-window slot picking. Pure module (no three.js import) so the
// node test suite can exercise it.

export type VrEnvId = 'pass' | 'aurora' | 'sunset' | 'space' | 'studio' | 'nature';

export interface VrEnv {
  id: VrEnvId;
  name: string;
  icon: string;
  /** Shader uniform index (0 = real camera passthrough, no sky rendered). */
  shader: number;
}

/** Environments offered by the 360° display (Apple-Vision-style presets). */
export const VR_ENVS: VrEnv[] = [
  { id: 'pass', name: 'Real room', icon: '📷', shader: 0 },
  { id: 'aurora', name: 'Aurora', icon: '🌌', shader: 1 },
  { id: 'sunset', name: 'Sunset', icon: '🌅', shader: 2 },
  { id: 'space', name: 'Deep space', icon: '🚀', shader: 3 },
  { id: 'studio', name: 'Studio', icon: '🏛', shader: 4 },
  { id: 'nature', name: 'Nature', icon: '🌿', shader: 5 },
];

/** Resolve a stored/unknown id. Default: Aurora (immersive 360°). */
export function vrEnvById(id: string | null | undefined): VrEnv {
  return VR_ENVS.find((e) => e.id === id) ?? VR_ENVS[1];
}

export function vrEnvShader(id: string | null | undefined): number {
  return vrEnvById(id).shader;
}

/** Wrap radians to [-PI, PI). */
export function wrapPi(a: number): number {
  return ((((a + Math.PI) % (Math.PI * 2)) + Math.PI * 2) % (Math.PI * 2)) - Math.PI;
}

/**
 * Compass angle of a target direction relative to forward.
 * 0 = dead ahead, negative = to the right, positive = to the left
 * (same sign convention as THREE applyAxisAngle(UP, +a) turning left).
 * Inputs are flattened XZ vectors.
 */
export function relativeYaw(fx: number, fz: number, dx: number, dz: number): number {
  const fl = Math.hypot(fx, fz) || 1;
  const dl = Math.hypot(dx, dz) || 1;
  const x = fx / fl;
  const z = fz / fl;
  const u = dx / dl;
  const v = dz / dl;
  const dot = x * u + z * v;
  const crossY = z * u - x * v;
  return Math.atan2(crossY, dot);
}

/** Map a relative yaw to 0..1 across the compass bar (>0.5 = right side). */
export function compassX(rel: number): number {
  return Math.min(1, Math.max(0, 0.5 - wrapPi(rel) / (Math.PI * 2)));
}

/**
 * Pick the next free direction (relative yaw) for a new 360° window.
 * Tries straight ahead first, then alternating left/right slots, then
 * behind; prefers the first slot at least `minGap` radians from every
 * existing panel, otherwise the roomiest one.
 */
export function pickWinSlot(existing: number[], step = 0.62, minGap = 0.48): number {
  const candidates: number[] = [0];
  for (let i = 1; i <= 5; i++) {
    candidates.push(i * step, -i * step);
  }
  candidates.push(Math.PI);
  let best = 0;
  let bestGap = -1;
  for (const c of candidates) {
    let gap = Math.PI;
    for (const e of existing) gap = Math.min(gap, Math.abs(wrapPi(c - e)));
    if (gap > bestGap) {
      bestGap = gap;
      best = c;
    }
    if (gap >= minGap) return c;
  }
  return best;
}
