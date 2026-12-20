// Spatial-window definitions + layout persistence shape.
// Ported from the original: makePanel() calls, layout() yaw offsets and
// the localStorage layout save/restore (visionxr-layout-v1 -> v2 here).

import { fromSavedPos, toSavedPos, type Vec3 } from './geometry.js';

export type PanelId =
  | 'vid'
  | 'info'
  | 'clock'
  | 'wx'
  | 'web'
  | 'kb'
  | 'stocks'
  | 'sp'
  | 'ps'
  | 'notes'
  | 'calc'
  | 'gal'
  | 'files'
  | 'dev';

export interface PanelDef {
  id: PanelId;
  title: string;
  width: number;
  /** Default distance from the camera, in original world units. */
  dist: number;
  /** Yaw offset from straight ahead, in radians (original layout()). */
  yaw: number;
}

export const PANEL_DEFS: PanelDef[] = [
  { id: 'vid', title: '▶ YouTube', width: 760, dist: 1950, yaw: 0 },
  { id: 'info', title: 'Hand controls', width: 400, dist: 1600, yaw: -1.3 },
  { id: 'web', title: '🌐 Browser', width: 720, dist: 1300, yaw: -0.7 },
  { id: 'clock', title: '', width: 330, dist: 1600, yaw: 0.6 },
  { id: 'wx', title: '', width: 380, dist: 1600, yaw: 0.6 },
  { id: 'kb', title: '⌨ Keyboard', width: 760, dist: 1350, yaw: -0.4 },
  { id: 'stocks', title: '📈 Stocks', width: 760, dist: 1300, yaw: 0.4 },
  { id: 'sp', title: '♫ Spotify', width: 720, dist: 1300, yaw: -0.5 },
  { id: 'ps', title: '🎮 PS5', width: 960, dist: 1950, yaw: 0 },
  // App-ecosystem panels: hidden until opened (not on the 360 ring).
  { id: 'notes', title: 'Notes', width: 460, dist: 1400, yaw: 0.9 },
  { id: 'calc', title: 'Calculator', width: 360, dist: 1400, yaw: -0.9 },
  { id: 'gal', title: 'Gallery', width: 640, dist: 1450, yaw: 1.6 },
  { id: 'files', title: 'Files & Downloads', width: 520, dist: 1400, yaw: 0.45 },
  { id: 'dev', title: 'Developer Workspace', width: 600, dist: 1420, yaw: -0.45 },
];

export function panelDef(id: PanelId): PanelDef {
  return PANEL_DEFS.find((d) => d.id === id) as PanelDef;
}

export interface SavedPanel {
  p: [number, number, number];
  d: number;
  h: boolean;
}

export interface SavedObject {
  k: number;
  p: [number, number, number];
  s: number;
  r: [number, number];
}

/** A dynamic "open anything" spatial window (URL + world position). */
export interface SavedWin {
  u: string;
  p: [number, number, number];
  d: number;
  t?: string;
}

export interface SavedLayout {
  version: 2;
  world: 'room' | 'space' | 'vr';
  yt: string;
  web: string;
  panels: Partial<Record<PanelId, SavedPanel>>;
  objs: SavedObject[];
  /** Floating browser/app windows spawned from the Open-anything launcher. */
  wins?: SavedWin[];
  /** 360° environment preset (pass/aurora/sunset/space/studio). */
  vrEnv?: string;
}

export const LAYOUT_KEY = 'visionxr-layout-v2';

/**
 * 360° VR display: panels anchored around the whole user, not on a screen.
 * +yaw = left, -yaw = right (THREE applyAxisAngle(UP, a) convention);
 * `y` is an optional eye-height offset used to stack the small panels.
 */
export const RING360_LAYOUT: Array<{ id: PanelId; yaw: number; y?: number }> = [
  { id: 'web', yaw: 0 },
  { id: 'vid', yaw: -0.95 },
  { id: 'stocks', yaw: -1.9 },
  { id: 'sp', yaw: -2.85 },
  { id: 'ps', yaw: 2.55 },
  { id: 'info', yaw: Math.PI },
  { id: 'clock', yaw: 1.05, y: 0.2 },
  { id: 'wx', yaw: 1.05, y: -0.18 },
];

/** Build the serialisable layout from live world positions. */
export function buildSavedLayout(args: {
  world: 'room' | 'space' | 'vr';
  ytId: string;
  webUrl: string;
  homeYaw: number;
  panels: Array<{ id: PanelId; pos: Vec3; dist: number; hidden: boolean }>;
  objs: Array<{ kind: number; pos: Vec3; scale: number; rotX: number; rotY: number }>;
  wins?: Array<{ url: string; pos: Vec3; dist: number; title?: string }>;
  vrEnv?: string;
}): SavedLayout {
  const panels: Partial<Record<PanelId, SavedPanel>> = {};
  for (const p of args.panels) {
    panels[p.id] = {
      p: toSavedPos(p.pos, args.homeYaw),
      d: Math.round(p.dist),
      h: p.hidden,
    };
  }
  return {
    version: 2,
    world: args.world,
    yt: args.ytId,
    web: args.webUrl,
    panels,
    objs: args.objs.map((o) => ({
      k: o.kind,
      p: toSavedPos(o.pos, args.homeYaw),
      s: Number(o.scale.toFixed(2)),
      r: [Number(o.rotX.toFixed(2)), Number(o.rotY.toFixed(2))],
    })),
    wins: (args.wins ?? []).map((w) => ({
      u: w.url,
      p: toSavedPos(w.pos, args.homeYaw),
      d: Math.round(w.dist),
      ...(w.title ? { t: w.title } : {}),
    })),
    vrEnv: args.vrEnv,
  };
}

export function worldPosFromSaved(p: SavedPanel, homeYaw: number): Vec3 {
  return fromSavedPos(p.p, homeYaw);
}

export function serializeLayout(layout: SavedLayout): string {
  return JSON.stringify(layout);
}

/** Parse + validate a stored layout; returns null for anything unusable. */
export function parseLayout(json: string | null): SavedLayout | null {
  if (!json) return null;
  try {
    const v = JSON.parse(json) as Partial<SavedLayout>;
    if (typeof v !== 'object' || v === null) return null;
    // Every consumed field is validated: a corrupted / hand-edited
    // localStorage entry must degrade to defaults, never throw during
    // restore (a throw there silently killed auto-save for the session).
    const isNum = (n: unknown): n is number => typeof n === 'number' && Number.isFinite(n);
    const isVec3 = (a: unknown): a is [number, number, number] =>
      Array.isArray(a) && a.length === 3 && a.every(isNum);
    const panels: Partial<Record<PanelId, SavedPanel>> = {};
    if (v.panels && typeof v.panels === 'object') {
      for (const [id, p] of Object.entries(v.panels as Record<string, unknown>)) {
        const sp = p as Partial<SavedPanel> | null;
        if (sp && typeof sp === 'object' && isVec3(sp.p) && isNum(sp.d)) {
          panels[id as PanelId] = { p: sp.p, d: sp.d, h: !!sp.h };
        }
      }
    }
    const objs = Array.isArray(v.objs)
      ? v.objs.filter(
          (o): o is SavedObject =>
            !!o &&
            typeof o === 'object' &&
            Number.isInteger((o as SavedObject).k) &&
            isVec3((o as SavedObject).p) &&
            isNum((o as SavedObject).s) &&
            Array.isArray((o as SavedObject).r) &&
            (o as SavedObject).r.length === 2 &&
            (o as SavedObject).r.every(isNum),
        )
      : [];
    const wins = Array.isArray(v.wins)
      ? v.wins.filter(
          (w): w is SavedWin =>
            !!w &&
            typeof w === 'object' &&
            typeof (w as SavedWin).u === 'string' &&
            isVec3((w as SavedWin).p),
        )
      : [];
    return {
      version: 2,
      world: v.world === 'space' ? 'space' : v.world === 'vr' ? 'vr' : 'room',
      yt: typeof v.yt === 'string' ? v.yt : '',
      web: typeof v.web === 'string' ? v.web : '',
      panels,
      objs,
      wins,
      vrEnv: typeof v.vrEnv === 'string' ? v.vrEnv : undefined,
    };
  } catch {
    return null;
  }
}

/** Palm-launcher ring apps (original APPS list). */
export interface RingApp {
  name: string;
  icon: string;
  color: string;
  action: string;
  url?: string;
}

// Round menu: Weather + Time + Browser (user request — browser lives
// in the same round menu as the clock).
export const RING_APPS: RingApp[] = [
  { name: 'Weather', icon: '☀', color: '#f5a623', action: 'wxHere' },
  { name: 'Time', icon: '🕐', color: '#5ee0ff', action: 'clockHere' },
  { name: 'Browser', icon: '🌐', color: '#3d7cff', action: 'webHere' },
];
