// Performance profiles: one place that decides how hard the app may push
// the CPU/GPU. Pure (no DOM) so the node tests can exercise it; main.ts
// applies the chosen profile to DPR, renderer ratios, hand-detection rate
// and CSS effects. Ids are stable for stored settings: 'high'/'balanced'/
// 'saver' keep working; 'max' is the optional High Quality tier, and
// labels follow the spatial-OS naming (Battery Saver .. High Quality).

export type PerfProfile = 'max' | 'high' | 'balanced' | 'saver';

export interface PerfSettings {
  /** DPR caps (devicePixelRatio is clamped to these). */
  dprCapPhone: number;
  dprCapDesktop: number;
  /** 360° sky render resolution relative to CSS size (soft gradients hide it). */
  skyRatioPhone: number;
  skyRatioDesktop: number;
  /** Hand-detection frame width in px (landmarks are normalized, size-free). */
  detWidthPhone: number;
  detWidthDesktop: number;
  /** Worker path: minimum ms between detection frames sent. */
  detIntervalMs: number;
  /** Main-thread fallback path: minimum ms between detections. */
  fallbackIntervalMs: number;
  /** Backdrop blur on HUD chrome (off in saver, never on live-camera panels). */
  blurEnabled: boolean;
}

export const PERF_PROFILES: Record<PerfProfile, PerfSettings> = {
  max: {
    dprCapPhone: 2,
    dprCapDesktop: 2,
    skyRatioPhone: 1,
    skyRatioDesktop: 1,
    detWidthPhone: 512,
    detWidthDesktop: 640,
    detIntervalMs: 33,
    fallbackIntervalMs: 50,
    blurEnabled: true,
  },
  high: {
    dprCapPhone: 1.5,
    dprCapDesktop: 2,
    skyRatioPhone: 1,
    skyRatioDesktop: 1,
    detWidthPhone: 432,
    detWidthDesktop: 512,
    detIntervalMs: 50,
    fallbackIntervalMs: 70,
    blurEnabled: true,
  },
  balanced: {
    dprCapPhone: 1,
    dprCapDesktop: 1.5,
    skyRatioPhone: 0.72,
    skyRatioDesktop: 0.9,
    detWidthPhone: 384,
    detWidthDesktop: 448,
    detIntervalMs: 66,
    fallbackIntervalMs: 100,
    blurEnabled: true,
  },
  saver: {
    dprCapPhone: 0.85,
    dprCapDesktop: 1,
    skyRatioPhone: 0.55,
    skyRatioDesktop: 0.7,
    detWidthPhone: 320,
    detWidthDesktop: 384,
    detIntervalMs: 110,
    fallbackIntervalMs: 160,
    blurEnabled: false,
  },
};

export const PERF_ORDER: PerfProfile[] = ['max', 'high', 'balanced', 'saver'];

export function perfById(id: unknown): PerfProfile {
  return id === 'max' || id === 'high' || id === 'balanced' || id === 'saver' ? id : 'balanced';
}

export function nextPerf(p: PerfProfile): PerfProfile {
  const i = PERF_ORDER.indexOf(p);
  return PERF_ORDER[(i + 1) % PERF_ORDER.length];
}

export function perfLabel(p: PerfProfile): string {
  return p === 'max'
    ? 'High Quality'
    : p === 'high'
      ? 'Performance'
      : p === 'saver'
        ? 'Battery Saver'
        : 'Balanced';
}

/** Sensible first-run default from device class + CPU core count. */
export function defaultPerfForDevice(phoneLike: boolean, cores: number): PerfProfile {
  if (phoneLike) return 'balanced';
  if (cores > 0 && cores <= 4) return 'saver';
  if (cores >= 8) return 'high';
  return 'balanced';
}

export function effectiveDpr(
  deviceDpr: number,
  s: PerfSettings,
  phoneLike: boolean,
): number {
  const cap = phoneLike ? s.dprCapPhone : s.dprCapDesktop;
  const d = Number.isFinite(deviceDpr) && deviceDpr > 0 ? deviceDpr : 1;
  return Math.min(d, cap);
}
