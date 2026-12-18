// YouTube embed helpers, ported from the original loadYT()/ytCmd()/parseId().

const ID_RE = /(?:v=|youtu\.be\/|shorts\/|embed\/|live\/)([\w-]{11})/;
const BARE_RE = /^[\w-]{11}$/;

/** Extract an 11-char video id from any common YouTube URL, or null. */
export function parseYouTubeId(s: string): string | null {
  const t = (s || '').trim();
  const m = t.match(ID_RE);
  if (m) return m[1];
  return BARE_RE.test(t) ? t : null;
}

export function embedUrl(id: string, origin: string): string {
  const o =
    origin && origin !== 'null' ? `&origin=${encodeURIComponent(origin)}` : '';
  return `https://www.youtube.com/embed/${id}?enablejsapi=1&playsinline=1&rel=0&mute=1${o}`;
}

/** postMessage payload for the YouTube IFrame API (original ytCmd). */
export function ytCommand(func: string, args: unknown[] = []): string {
  return JSON.stringify({ event: 'command', func, args });
}

export function isYouTubeOrigin(origin: string): boolean {
  return /youtube/.test(origin);
}

/** Player states from the IFrame API info feed (original ytState values). */
export const YT_PLAYING = 1;
export const YT_PAUSED = 2;
