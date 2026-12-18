// Air-draw + pop-game logic, ported from the original stroke/game code.
// Rendering lives in main.ts; everything here is pure and unit-tested.

import type { Pt } from './gestures.js';
import { penDepth } from './geometry.js';

export { penDepth };

/** Original: only append a stroke point when the cursor moved > 3px. */
export function shouldAddStrokePoint(last: Pt, cur: Pt, minDist = 3): boolean {
  return Math.hypot(cur.x - last.x, cur.y - last.y) > minDist;
}

export interface StrokePoint3D {
  x: number;
  y: number;
  z: number;
}

/** Spawn interval shrinks as the 60s game progresses (original updGame). */
export function spawnInterval(elapsedSec: number): number {
  return Math.max(0.45, 0.95 - elapsedSec * 0.008);
}

export interface Balloon {
  /** Screen-space centre at spawn-check time. */
  x: number;
  y: number;
  /** On-screen radius in px. */
  r: number;
  hue: number;
  life: number;
}

/** True when any fingertip is inside the balloon (original hit test * 1.15). */
export function balloonPopped(b: Balloon, tips: Pt[]): boolean {
  return tips.some((p) => Math.hypot(p.x - b.x, p.y - b.y) < b.r * 1.15);
}

export interface Particle {
  x: number;
  y: number;
  vx: number;
  vy: number;
  life: number;
  maxLife: number;
  color: string;
}

/** Confetti burst step: gravity 500 px/s^2 (original drawFx). */
export function stepParticles(parts: Particle[], dt: number): Particle[] {
  const out: Particle[] = [];
  for (const p of parts) {
    p.life -= dt;
    if (p.life <= 0) continue;
    p.x += p.vx * dt;
    p.y += p.vy * dt;
    p.vy += 500 * dt;
    out.push(p);
  }
  return out;
}

export function burst(x: number, y: number, color: string, rand: () => number): Particle[] {
  const parts: Particle[] = [];
  for (let i = 0; i < 16; i++) {
    const a = rand() * Math.PI * 2;
    const s = 120 + rand() * 260;
    parts.push({
      x,
      y,
      vx: Math.cos(a) * s,
      vy: Math.sin(a) * s,
      life: 0.6,
      maxLife: 0.6,
      color,
    });
  }
  return parts;
}

/** 60-second pop-game score/best bookkeeping (original endGame). */
export function bestScore(previousBest: number, score: number): number {
  return Math.max(previousBest, score);
}
