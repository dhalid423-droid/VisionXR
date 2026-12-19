// Voice-command parser (pure). The speech recognition itself is the
// platform Web Speech API where available (main.ts feature-detects it);
// this module only turns a transcript into an intent main.ts can run.
// Anything unrecognised returns null — main.ts says so honestly instead
// of guessing.

export type VoiceCommand =
  | { type: 'app'; app: string }
  | { type: 'open'; target: string }
  | { type: 'search'; query: string }
  | { type: 'action'; action: string };

const APP_KEYWORDS: Array<[RegExp, string]> = [
  [/\byoutube\b|\bvideo\b/, 'vid'],
  [/\bcamera\b|\bmy room\b/, 'room'],
  [/\bbrowser\b|\bweb\b/, 'web'],
  [/\bcalculator\b|\bcalc\b/, 'calc'],
  [/\bnotes?\b/, 'notes'],
  [/\bgallery\b|\bphotos?\b|\bpictures?\b/, 'gal'],
  [/\bclock\b|\btime\b/, 'clock'],
  [/\bweather\b/, 'wx'],
  [/\bstocks?\b/, 'stocks'],
  [/\bspotify\b|\bmusic\b/, 'sp'],
  [/\bkeyboard\b/, 'kb'],
];

export function parseVoiceCommand(raw: string): VoiceCommand | null {
  const t = (raw || '').toLowerCase().trim().replace(/[.!?]+$/, '');
  if (!t) return null;
  if (/\b(screenshot|snapshot)\b/.test(t)) return { type: 'action', action: 'snap' };
  if (/\bmenu\b/.test(t)) return { type: 'action', action: 'menu' };

  const open = t.match(/^(?:open|load|visit)\s+(.+)$/);
  if (open) return { type: 'open', target: open[1].trim() };
  const search = t.match(/^(?:search(?: for)?|google)\s+(.+)$/);
  if (search) return { type: 'search', query: search[1].trim() };

  for (const [re, app] of APP_KEYWORDS) {
    if (re.test(t)) return { type: 'app', app };
  }
  return null;
}
