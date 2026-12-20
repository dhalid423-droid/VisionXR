// Browser core state: navigation stacks, bookmarks, search engines and
// persisted browser settings. Pure logic (no DOM/localStorage) so the
// node tests exercise exactly what main.ts wires up. This is the
// tab/history abstraction behind both the Browser panel and the
// open-anything windows: each surface owns a NavStack, bookmarks are a
// plain list with toggle semantics, and settings decide the search
// fallback + how many embedded views may stay loaded.

import { normalizeWebUrl } from './browser.js';

// ---------------------------------------------------------------- engines
export interface SearchEngine {
  id: string;
  name: string;
  /** URL template with a `{q}` placeholder for the encoded query. */
  template: string;
}

export const SEARCH_ENGINES: SearchEngine[] = [
  { id: 'wikipedia', name: 'Wikipedia', template: 'https://en.m.wikipedia.org/w/index.php?search={q}' },
  { id: 'bing', name: 'Bing', template: 'https://www.bing.com/search?q={q}' },
  { id: 'google', name: 'Google', template: 'https://www.google.com/search?q={q}' },
  { id: 'duckduckgo', name: 'DuckDuckGo', template: 'https://duckduckgo.com/?q={q}' },
];

/** Search engines that send X-Frame-Options / frame-ancestors blocking iframes. */
export function isIframeBlockedEngine(id: string): boolean {
  return id === 'google' || id === 'duckduckgo';
}

export function engineById(id: unknown): SearchEngine {
  const found = SEARCH_ENGINES.find((e) => e.id === id);
  return found ?? SEARCH_ENGINES[0];
}

/** Address-bar input -> loadable URL using the chosen search engine. */
export function resolveBrowserInput(input: string, s: BrowserSettings): string {
  return normalizeWebUrl(input, engineById(s.engineId).template);
}

// --------------------------------------------------------------- settings
export interface BrowserSettings {
  engineId: string;
  /** Embedded windows allowed to stay loaded (rest suspend, URL kept). */
  maxActiveWins: number;
}

/** Default to Wikipedia for standalone web iframes (Google/DDG block framing).
 *  Native Android GeckoView and Rust visionxr-browser default to Google. */
export const DEFAULT_BROWSER_SETTINGS: BrowserSettings = {
  engineId: 'wikipedia',
  maxActiveWins: 2,
};

export function clampMaxActiveWins(v: unknown): number {
  const n = typeof v === 'number' ? Math.round(v) : NaN;
  if (!Number.isFinite(n)) return DEFAULT_BROWSER_SETTINGS.maxActiveWins;
  return Math.min(3, Math.max(1, n));
}

export function parseBrowserSettings(json: string | null | undefined): BrowserSettings {
  try {
    const v = JSON.parse(json || '{}') as Partial<BrowserSettings>;
    return {
      engineId: engineById(v.engineId).id,
      maxActiveWins: clampMaxActiveWins(v.maxActiveWins),
    };
  } catch {
    return { ...DEFAULT_BROWSER_SETTINGS };
  }
}

export function serializeBrowserSettings(s: BrowserSettings): string {
  return JSON.stringify({
    engineId: engineById(s.engineId).id,
    maxActiveWins: clampMaxActiveWins(s.maxActiveWins),
  });
}

// ------------------------------------------------------------- navigation
/** Back/forward stack for one browser surface (panel or window tab). */
export class NavStack {
  hist: string[] = [];
  fwd: string[] = [];

  constructor(private readonly cap = 50) {}

  current(): string {
    return this.hist[this.hist.length - 1] ?? '';
  }

  get canBack(): boolean {
    return this.hist.length > 1;
  }

  get canFwd(): boolean {
    return this.fwd.length > 0;
  }

  /** Record a fresh navigation (consecutive duplicates ignored). */
  push(url: string): void {
    if (!url || this.current() === url) return;
    this.hist.push(url);
    if (this.hist.length > this.cap) this.hist.splice(0, this.hist.length - this.cap);
    this.fwd.length = 0;
  }

  back(): string | null {
    if (this.hist.length <= 1) return null;
    const cur = this.hist.pop() as string;
    this.fwd.push(cur);
    return this.current();
  }

  forward(): string | null {
    const nxt = this.fwd.pop();
    if (!nxt) return null;
    this.hist.push(nxt);
    return nxt;
  }
}

// -------------------------------------------------------------- bookmarks
export interface Bookmark {
  name: string;
  url: string;
}

/** Parse stored bookmarks JSON; invalid entries dropped, dup URLs merged. */
export function parseBookmarks(json: string | null | undefined): Bookmark[] {
  try {
    const v = JSON.parse(json || '[]');
    if (!Array.isArray(v)) return [];
    const out: Bookmark[] = [];
    const seen = new Set<string>();
    for (const b of v) {
      if (!b || typeof b.url !== 'string' || !b.url.trim()) continue;
      const url = b.url;
      if (seen.has(url)) continue;
      seen.add(url);
      out.push({ name: typeof b.name === 'string' && b.name.trim() ? b.name : url, url });
      if (out.length >= 100) break;
    }
    return out;
  } catch {
    return [];
  }
}

/** Add-or-remove a bookmark. Returns a NEW list; input is untouched. */
export function toggleBookmark(
  list: Bookmark[],
  name: string,
  url: string,
): { list: Bookmark[]; added: boolean } {
  if (list.some((b) => b.url === url)) {
    return { list: list.filter((b) => b.url !== url), added: false };
  }
  return { list: [...list, { name: name || url, url }], added: true };
}

export function isBookmarked(list: Bookmark[], url: string): boolean {
  return list.some((b) => b.url === url);
}

/** Autocomplete suggestions from bookmarks + history (deduped by URL). */
export function suggestAddresses(
  query: string,
  bookmarks: Bookmark[],
  history: Bookmark[],
  limit = 6,
): Bookmark[] {
  const q = (query || '').trim().toLowerCase();
  if (q.length < 2) return [];
  const seen = new Set<string>();
  const out: Bookmark[] = [];
  for (const item of [...bookmarks, ...history]) {
    if (!item.url || seen.has(item.url)) continue;
    if (item.url.toLowerCase().includes(q) || item.name.toLowerCase().includes(q)) {
      seen.add(item.url);
      out.push(item);
      if (out.length >= limit) break;
    }
  }
  return out;
}
