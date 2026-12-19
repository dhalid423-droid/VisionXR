// Native spatial-browser bridge (TS ⇄ Android GeckoView host), v2.
//
// The Android app embeds this TS UI in a trusted WebView and injects
// `window.VisionXRNative` = { version: 2, postMessage(json) } backed by
// Kotlin's SpatialBrowserBridge. Messages are JSON envelopes:
//   TS -> native: { v:2, id?, type, windowId, url?, rect?, enabled? }
//   native -> TS: window.__visionxrNativeEvent(json) with
//                 {type:'result', id, ok, error?} |
//                 {type:'state', windowId, url, title, loading,
//                  progress, canGoBack, canGoForward, error?} |
//                 {type:'popup', windowId, url} |
//                 {type:'download', name, ok}
// Window ids are TS WinRec ids; 0 is reserved for the main web panel.
// This bridge exists ONLY in the trusted app WebView — GeckoView
// website content never receives it. Standalone web builds simply have
// no bridge (connectNativeBridge returns null) and keep honest iframe
// fallback behaviour labelled as such.

export interface NativeRect {
  left: number;
  top: number;
  width: number;
  height: number;
  visible: boolean;
}

export interface NativeStateEvent {
  type: 'state' | 'result' | 'popup' | 'download';
  windowId?: number;
  id?: number;
  ok?: boolean;
  error?: string;
  url?: string;
  title?: string;
  loading?: boolean;
  progress?: number;
  canGoBack?: boolean;
  canGoForward?: boolean;
  name?: string;
}

const MAX_RECT = 10000;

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
  if (type !== 'state' && type !== 'result' && type !== 'popup' && type !== 'download') return null;
  const e: NativeStateEvent = { type };
  if (typeof o.windowId === 'number' && Number.isFinite(o.windowId)) e.windowId = Math.trunc(o.windowId);
  if (typeof o.id === 'number' && Number.isFinite(o.id)) e.id = Math.trunc(o.id);
  if (typeof o.ok === 'boolean') e.ok = o.ok;
  if (typeof o.error === 'string' && o.error) e.error = o.error.slice(0, 200);
  if (typeof o.name === 'string' && o.name) e.name = o.name.slice(0, 200);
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
  return e;
}

interface RawNativeBridge {
  version: number;
  postMessage(json: string): void;
}

export function detectNativeBridge(win?: any): RawNativeBridge | null {
  const w: any = win ?? (typeof window !== 'undefined' ? (window as any) : undefined);
  const b = w?.VisionXRNative;
  if (!b || typeof b !== 'object') return null;
  if (typeof b.version !== 'number' || b.version < 2) return null;
  if (typeof b.postMessage !== 'function') return null;
  return b as RawNativeBridge;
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
      if (e.type === 'result' && e.id != null) {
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
  fire(msg: { type: string; windowId: number; url?: string; rect?: NativeRect; enabled?: boolean }): void {
    try {
      this.raw.postMessage(JSON.stringify({ v: 2, ...msg }));
    } catch {
      /* bridge gone — web fallback takes over visually */
    }
  }

  /** Request/response message with correlated result (5 s timeout). */
  request(msg: { type: string; windowId: number; url?: string; enabled?: boolean }): Promise<boolean> {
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
