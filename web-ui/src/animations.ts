// Shared spring-physics animation engine for VisionXR.
//
// Pure spring math (stepSpring, presets, settle checks) is unit-tested in Node.
// DOM helpers use transform + opacity only, prefer spring-tuned curves, and
// respect both OS prefers-reduced-motion and the in-app Reduced Motion toggle.

export interface SpringConfig {
  stiffness: number;
  damping: number;
  mass: number;
  precision?: number;
}

export interface SpringState {
  value: number;
  velocity: number;
  target: number;
}

export const SPRING_PRESETS = {
  windowOpen: { stiffness: 310, damping: 26, mass: 0.9, precision: 0.002 },
  windowClose: { stiffness: 380, damping: 32, mass: 0.85, precision: 0.005 },
  windowFocus: { stiffness: 340, damping: 28, mass: 0.9, precision: 0.002 },
  windowSnap: { stiffness: 400, damping: 30, mass: 0.9, precision: 0.002 },
  sheet: { stiffness: 320, damping: 29, mass: 0.92, precision: 0.002 },
  dock: { stiffness: 460, damping: 24, mass: 0.75, precision: 0.002 },
  gesturePulse: { stiffness: 520, damping: 22, mass: 0.7, precision: 0.003 },
  environment: { stiffness: 180, damping: 24, mass: 1.1, precision: 0.002 },
} as const satisfies Record<string, SpringConfig>;

/**
 * Semi-implicit Euler spring step clamped to stable dt so tab-switching
 * spikes never explode spring energy.
 */
export function stepSpring(
  state: SpringState,
  config: SpringConfig,
  dtSec: number,
): SpringState {
  const dt = Math.min(0.05, Math.max(0.0005, dtSec));
  const mass = Math.max(0.1, config.mass);
  const displacement = state.value - state.target;
  const force = -config.stiffness * displacement - config.damping * state.velocity;
  const velocity = state.velocity + (force / mass) * dt;
  const value = state.value + velocity * dt;
  const precision = config.precision ?? 0.001;
  if (Math.abs(value - state.target) < precision && Math.abs(velocity) < precision) {
    return { value: state.target, velocity: 0, target: state.target };
  }
  return { value, velocity, target: state.target };
}

export function isSpringSettled(state: SpringState, precision = 0.002): boolean {
  return Math.abs(state.value - state.target) <= precision && Math.abs(state.velocity) <= precision;
}

/** Smoothly sample a spring progress curve for Web Animations / CSS fallbacks. */
export function sampleSpringCurve(config: SpringConfig, steps = 16): number[] {
  let s: SpringState = { value: 0, velocity: 0, target: 1 };
  const dt = 0.45 / steps;
  const out: number[] = [0];
  for (let i = 1; i < steps; i++) {
    s = stepSpring(s, config, dt);
    out.push(Number(s.value.toFixed(4)));
  }
  out.push(1);
  return out;
}

let manualReducedMotion = false;

export function setManualReducedMotion(enabled: boolean): void {
  manualReducedMotion = enabled;
  if (typeof document !== 'undefined') {
    document.body?.classList.toggle('reduced-motion', enabled);
  }
}

export function isReducedMotion(): boolean {
  if (manualReducedMotion) return true;
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return false;
  return window.matchMedia('(prefers-reduced-motion: reduce)').matches;
}

export function animateOpen(el: HTMLElement | null, durationMs = 280): void {
  if (!el) return;
  el.hidden = false;
  if (isReducedMotion() || typeof el.animate !== 'function') {
    el.style.opacity = '1';
    el.style.transform = '';
    return;
  }
  el.getAnimations?.().forEach((a) => a.cancel());
  el.animate(
    [
      { opacity: 0, transform: 'translate3d(0, 14px, 0) scale(0.955)' },
      { opacity: 1, transform: 'translate3d(0, -1px, 0) scale(1.008)', offset: 0.72 },
      { opacity: 1, transform: 'translate3d(0, 0, 0) scale(1)' },
    ],
    { duration: durationMs, easing: 'cubic-bezier(0.2, 0.9, 0.25, 1)', fill: 'both' },
  );
}

export function animateClose(el: HTMLElement | null, durationMs = 170): Promise<void> {
  if (!el) return Promise.resolve();
  if (el.hidden) return Promise.resolve();
  if (isReducedMotion() || typeof el.animate !== 'function') {
    el.hidden = true;
    return Promise.resolve();
  }
  el.getAnimations?.().forEach((a) => a.cancel());
  const anim = el.animate(
    [
      { opacity: 1, transform: 'translate3d(0, 0, 0) scale(1)' },
      { opacity: 0, transform: 'translate3d(0, 10px, 0) scale(0.96)' },
    ],
    { duration: durationMs, easing: 'cubic-bezier(0.4, 0, 1, 1)', fill: 'none' },
  );
  return new Promise((resolve) => {
    anim.onfinish = () => {
      el.hidden = true;
      resolve();
    };
    anim.oncancel = () => resolve();
  });
}

export function animatePulse(el: HTMLElement | null): void {
  if (!el || isReducedMotion() || typeof el.animate !== 'function') return;
  el.animate(
    [
      { transform: 'scale(1)' },
      { transform: 'scale(0.92)', offset: 0.35 },
      { transform: 'scale(1.03)', offset: 0.75 },
      { transform: 'scale(1)' },
    ],
    { duration: 220, easing: 'cubic-bezier(0.22, 1, 0.36, 1)' },
  );
}
