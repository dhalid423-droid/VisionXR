// Pure logic for the Notes and Calculator spatial apps. No DOM, no
// eval(): the calculator is an immediate-execution state machine and
// notes are a capped plain-string store. main.ts renders these panels
// and persists notes; the node tests pin the behaviour.

export const NOTE_MAX_CHARS = 100_000;

export function parseNotes(json: string | null | undefined): string {
  try {
    const v = JSON.parse(json || '{}') as { text?: unknown };
    return typeof v.text === 'string' ? v.text.slice(0, NOTE_MAX_CHARS) : '';
  } catch {
    return '';
  }
}

export function serializeNotes(text: string): string {
  return JSON.stringify({ text: (text || '').slice(0, NOTE_MAX_CHARS) });
}

export function noteWordCount(text: string): number {
  const t = (text || '').trim();
  return t ? t.split(/\s+/).length : 0;
}

// ------------------------------------------------------------- calculator
export interface CalcState {
  display: string;
  acc: number | null;
  op: string | null;
  /** Next digit starts a fresh entry (after operator or =). */
  fresh: boolean;
  error: boolean;
}

export function calcInitial(): CalcState {
  return { display: '0', acc: null, op: null, fresh: true, error: false };
}

function applyOp(acc: number, op: string, v: number): number {
  switch (op) {
    case '+':
      return acc + v;
    case '-':
      return acc - v;
    case '*':
      return acc * v;
    case '/':
      return acc / v;
    default:
      return v;
  }
}

function fmt(n: number): string {
  if (!Number.isFinite(n)) return 'Error';
  // 12 significant digits hides float noise (0.1 + 0.2) without eval.
  return String(parseFloat(n.toPrecision(12)));
}

export function calcPress(s: CalcState, key: string): CalcState {
  if (key === 'C') return calcInitial();
  if (s.error) return s;
  const cur = parseFloat(s.display);

  if (/^[0-9]$/.test(key)) {
    const display = s.fresh || s.display === '0' ? key : s.display + key;
    return { ...s, display: display.slice(0, 16), fresh: false };
  }
  if (key === '.') {
    if (s.fresh) return { ...s, display: '0.', fresh: false };
    if (s.display.includes('.')) return s;
    return { ...s, display: s.display + '.' };
  }
  if (key === 'back') {
    if (s.fresh) return s;
    const next = s.display.slice(0, -1);
    return { ...s, display: next === '' || next === '-' ? '0' : next };
  }
  if (key === '=') {
    if (s.op === null || s.acc === null) return s;
    const r = applyOp(s.acc, s.op, cur);
    if (!Number.isFinite(r)) return { ...calcInitial(), display: 'Error', error: true };
    return { display: fmt(r), acc: null, op: null, fresh: true, error: false };
  }
  if (['+', '-', '*', '/'].includes(key)) {
    let acc = s.acc;
    let val = cur;
    if (s.op !== null && acc !== null && !s.fresh) {
      val = applyOp(acc, s.op, cur);
      if (!Number.isFinite(val)) return { ...calcInitial(), display: 'Error', error: true };
    } else if (acc === null) {
      acc = cur;
    }
    // Pressing a second operator in a row just replaces the pending one.
    return { display: fmt(val), acc: s.op !== null && s.acc !== null && !s.fresh ? val : (acc ?? cur), op: key, fresh: true, error: false };
  }
  return s;
}
