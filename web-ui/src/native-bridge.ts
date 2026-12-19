// Native-browser bridge contract (Android app ↔ web UI).
//
// The standalone web build has NO native browser engine: its panels are
// iframes, which many sites refuse. The Android app's GeckoView browser
// is the real engine. If a future Android shell hosts this web UI in a
// WebView, it may inject `window.VisionXRNative` (version >= 1) with the
// surface below. Everything incoming is validated here; the bridge is
// only ever called from user gestures in our own UI, never exposed to
// website JavaScript inside the GeckoView browser itself.

export interface NativeBrowserBridge {
  version: number;
  openBrowser(url: string): void;
  createTab?(url: string): void;
  navigate?(url: string): void;
  setFullscreen?(enabled: boolean): void;
}

export interface NativeBrowserState {
  url: string;
  title: string;
  loading: boolean;
  canGoBack: boolean;
  canGoForward: boolean;
}

/** Validate a state message coming from the native side. Only plain
 *  http/https/about URLs are accepted; anything else is rejected. */
export function parseNativeBrowserState(v: unknown): NativeBrowserState | null {
  if (!v || typeof v !== 'object') return null;
  const o = v as Record<string, unknown>;
  if (typeof o.url !== 'string' || !o.url) return null;
  let proto: string;
  try {
    proto = new URL(o.url).protocol;
  } catch {
    return null;
  }
  if (proto !== 'http:' && proto !== 'https:' && proto !== 'about:') return null;
  return {
    url: o.url,
    title: typeof o.title === 'string' ? o.title : '',
    loading: o.loading === true,
    canGoBack: o.canGoBack === true,
    canGoForward: o.canGoForward === true,
  };
}

/** The injected bridge, or null when this is the standalone web build. */
export function getNativeBridge(win?: { VisionXRNative?: unknown }): NativeBrowserBridge | null {
  const w: any = win ?? (typeof window !== 'undefined' ? (window as any) : undefined);
  const b = w?.VisionXRNative;
  if (!b || typeof b !== 'object') return null;
  if (typeof b.version !== 'number' || b.version < 1) return null;
  if (typeof b.openBrowser !== 'function') return null;
  return b as NativeBrowserBridge;
}

/** Ask the native browser to open [url]. False = no native engine here. */
export function openNativeBrowser(url: string, win?: { VisionXRNative?: unknown }): boolean {
  const b = getNativeBridge(win);
  if (!b) return false;
  b.openBrowser(url);
  return true;
}
