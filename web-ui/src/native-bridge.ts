// Native spatial-browser bridge (TS ⇄ Android GeckoView host), v2.
//
// The Android app embeds this TS UI in a trusted WebView and injects
// `window.VisionXRNative` backed by Kotlin's SpatialBrowserBridge.
// IMPORTANT: Android's @JavascriptInterface exposes methods (getVersion()),
// NOT numeric properties — detectNativeBridge checks both `version` (mocks /
// web hosts) and `getVersion()` (real Android bridge).
//
// Messages are JSON envelopes:
//   TS -> native: { v:2, id?, type, windowId, url?, rect?, enabled?, query?, forward?, mode? }
//   native -> TS: window.__visionxrNativeEvent(json) with
//                 result | state | popup | closed | find | download | downloads

export interface NativeRect {
  left: number;
  top: number;
  width: number;
  height: number;
  visible: boolean;
}

export interface NativeDownloadItem {
  id?: string;
  name: string;
  url?: string;
  mimeType?: string;
  sizeBytes?: number;
  status?: string;
  timestampMs?: number;
}

export interface NativeStateEvent {
  type: 'state' | 'result' | 'popup' | 'closed' | 'find' | 'download' | 'downloads';
  windowId?: number;
  id?: number | string;
  ok?: boolean;
  error?: string;
  url?: string;
  title?: string;
  loading?: boolean;
  progress?: number;
  canGoBack?: boolean;
  canGoForward?: boolean;
  isSecure?: boolean;
  desktopMode?: boolean;
  name?: string;
  mimeType?: string;
  sizeBytes?: number;
  bytesRead?: number;
  totalBytes?: number;
  status?: string;
  current?: number;
  total?: number;
  found?: boolean;
  items?: NativeDownloadItem[];
}

const MAX_RECT = 10000;
const ALLOWED_TYPES = new Set([
  'state',
  'result',
  'popup',
  'closed',
  'find',
  'download',
  'downloads',
]);

function clampRectNum(v: unknown, fallback = 0): number {
  const n = typeof v === 'number' ? v : NaN;
  if (!Number.isFinite(n)) return fallback;
  return Math.max(-MAX_RECT, Math.min(MAX_RECT, Math.round(n)));
}

/** Validate/clamp a rect coming from either side before use. */
export function sanitizeNativeRect(v: unknown): NativeRect | null {
  if (!v || typeof v !== 'object') return null;
  const o = v as Record<string, unknown>;
  const width = Math.max(0, clampRectNum(o.width));
  const height = Math.max(0, clampRectNum(o.height));
  return {
    left: clampRectNum(o.left),
    top: clampRectNum(o.top),
    width,
    height,
    visible: o.visible !== false,
  };
}

/** Validate an event pushed from the native host. URLs are scheme-checked. */
export function parseNativeStateEvent(v: unknown): NativeStateEvent | null {
  if (!v || typeof v !== 'object') return null;
  const o = v as Record<string, unknown>;
  const type = o.type;
  if (typeof type !== 'string' || !ALLOWED_TYPES.has(type)) return null;
  const e: NativeStateEvent = { type: type as NativeStateEvent['type'] };
  if (typeof o.windowId === 'number' && Number.isFinite(o.windowId)) e.windowId = Math.trunc(o.windowId);
  if (typeof o.id === 'number' && Number.isFinite(o.id)) e.id = Math.trunc(o.id);
  else if (typeof o.id === 'string' && o.id) e.id = o.id.slice(0, 80);
  if (typeof o.ok === 'boolean') e.ok = o.ok;
  if (typeof o.error === 'string' && o.error) e.error = o.error.slice(0, 240);
  if (typeof o.name === 'string' && o.name) e.name = o.name.slice(0, 200);
  if (typeof o.mimeType === 'string' && o.mimeType) e.mimeType = o.mimeType.slice(0, 100);
  if (typeof o.status === 'string' && o.status) e.status = o.status.slice(0, 40);
  if (typeof o.sizeBytes === 'number' && Number.isFinite(o.sizeBytes)) e.sizeBytes = Math.trunc(o.sizeBytes);
  if (typeof o.bytesRead === 'number' && Number.isFinite(o.bytesRead)) e.bytesRead = Math.trunc(o.bytesRead);
  if (typeof o.totalBytes === 'number' && Number.isFinite(o.totalBytes)) e.totalBytes = Math.trunc(o.totalBytes);
  if (typeof o.url === 'string' && o.url) {
    try {
      const p = new URL(o.url).protocol;
      if (p === 'http:' || p === 'https:' || p === 'about:') e.url = o.url;
    } catch {
      /* drop invalid URL */
    }
  }
  if (typeof o.title === 'string') e.title = o.title.slice(0, 300);
  if (typeof o.loading === 'boolean') e.loading = o.loading;
  if (typeof o.progress === 'number' && Number.isFinite(o.progress)) {
    e.progress = Math.max(0, Math.min(100, Math.trunc(o.progress)));
  }
  if (typeof o.canGoBack === 'boolean') e.canGoBack = o.canGoBack;
  if (typeof o.canGoForward === 'boolean') e.canGoForward = o.canGoForward;
  if (typeof o.isSecure === 'boolean') e.isSecure = o.isSecure;
  if (typeof o.desktopMode === 'boolean') e.desktopMode = o.desktopMode;
  if (typeof o.current === 'number' && Number.isFinite(o.current)) e.current = Math.trunc(o.current);
  if (typeof o.total === 'number' && Number.isFinite(o.total)) e.total = Math.trunc(o.total);
  if (typeof o.found === 'boolean') e.found = o.found;
  if (Array.isArray(o.items)) {
    e.items = o.items
      .filter((it): it is Record<string, unknown> => !!it && typeof it === 'object' && typeof (it as any).name === 'string')
      .slice(0, 100)
      .map((it) => ({
        id: typeof it.id === 'string' ? it.id.slice(0, 80) : undefined,
        name: String(it.name).slice(0, 200),
        url: typeof it.url === 'string' ? it.url.slice(0, 1000) : undefined,
        mimeType: typeof it.mimeType === 'string' ? it.mimeType.slice(0, 100) : undefined,
        sizeBytes: typeof it.sizeBytes === 'number' && Number.isFinite(it.sizeBytes) ? Math.trunc(it.sizeBytes) : undefined,
        status: typeof it.status === 'string' ? it.status.slice(0, 40) : undefined,
        timestampMs: typeof it.timestampMs === 'number' && Number.isFinite(it.timestampMs) ? Math.trunc(it.timestampMs) : undefined,
      }));
  }
  return e;
}

interface RawNativeBridge {
  version?: number;
  getVersion?: () => number;
  postMessage(json: string): void;
}

export function detectNativeBridge(win?: any): RawNativeBridge | null {
  const w: any = win ?? (typeof window !== 'undefined' ? (window as any) : undefined);
  const b = w?.VisionXRNative;
  if (!b || typeof b !== 'object') return null;
  if (typeof b.postMessage !== 'function') return null;
  let ver = NaN;
  if (typeof b.version === 'number') {
    ver = b.version;
  } else if (typeof b.getVersion === 'function') {
    try {
      ver = Number(b.getVersion());
    } catch {
      return null;
    }
  }
  if (!Number.isFinite(ver) || ver < 2) return null;
  return b as RawNativeBridge;
}

export interface NativeOutgoingMsg {
  type: string;
  windowId: number;
  url?: string;
  rect?: NativeRect;
  enabled?: boolean;
  privateMode?: boolean;
  query?: string;
  forward?: boolean;
  mode?: string;
}

export class NativeBridgeClient {
  private seq = 0;
  private pending = new Map<number, (ok: boolean) => void>();

  private constructor(
    private readonly raw: RawNativeBridge,
    private readonly onEvent: (e: NativeStateEvent) => void,
  ) {}

  static connect(onEvent: (e: NativeStateEvent) => void, win?: any): NativeBridgeClient | null {
    const raw = detectNativeBridge(win);
    if (!raw) return null;
    const client = new NativeBridgeClient(raw, onEvent);
    const w: any = win ?? (window as any);
    w.__visionxrNativeEvent = (json: string) => {
      let parsed: unknown;
      try {
        parsed = JSON.parse(json);
      } catch {
        return;
      }
      const e = parseNativeStateEvent(parsed);
      if (!e) return;
      if (e.type === 'result' && typeof e.id === 'number') {
        const resolve = client.pending.get(e.id);
        if (resolve) {
          client.pending.delete(e.id);
          resolve(e.ok === true);
          return;
        }
      }
      onEvent(e);
    };
    return client;
  }

  /** Fire-and-forget message (rect updates, close, minimize). */
  fire(msg: NativeOutgoingMsg): void {
    try {
      this.raw.postMessage(JSON.stringify({ v: 2, ...msg }));
    } catch {
      /* bridge unavailable */
    }
  }

  /** Request/response message with correlated result (5 s timeout). */
  request(msg: NativeOutgoingMsg): Promise<boolean> {
    const id = ++this.seq;
    return new Promise<boolean>((resolve) => {
      this.pending.set(id, resolve);
      try {
        this.raw.postMessage(JSON.stringify({ v: 2, id, ...msg }));
      } catch {
        this.pending.delete(id);
        resolve(false);
        return;
      }
      setTimeout(() => {
        if (this.pending.delete(id)) resolve(false);
      }, 5000);
    });
  }
}
