// PS5 / screen cast: desktop capture page <-> phone panel, signalled
// through the Rust host (POST/GET /api/cast/signal) instead of the PeerJS
// cloud used by the original. Media stays peer-to-peer WebRTC on the LAN.
//
// Protocol (single active cast session per host — same usage as the
// original, one Mac + one phone):
//   cast page  POST {code,type:"offer",sdp}        then polls for answer
//   phone      GET  offer -> POST {code,type:"answer",sdp}
//   both       POST/GET {code,type:"ice",candidate} trickle (best-effort:
//              the relay stores the latest blob, so late candidates can be
//              missed on lossy polls — STUN on the same LAN usually makes
//              this unnecessary, and known-host candidates arrive first)

export interface CastSignal {
  code?: string;
  type?: string;
  sdp?: string;
  candidate?: unknown;
  [k: string]: unknown;
}

/** Prefer H.264 payloads in an SDP offer (original preferH264). */
export function preferH264(sdp: string): string {
  const lines = sdp.split('\r\n');
  const mi = lines.findIndex((l) => l.startsWith('m=video'));
  if (mi < 0) return sdp;
  const h264 = lines
    .filter((l) => /^a=rtpmap:\d+ H264\//.test(l))
    .map((l) => (l.match(/^a=rtpmap:(\d+)/) as RegExpMatchArray)[1]);
  if (!h264.length) return sdp;
  const parts = lines[mi].split(' ');
  const head = parts.slice(0, 3);
  const pts = parts.slice(3);
  lines[mi] = [
    ...head,
    ...h264.filter((p) => pts.includes(p)),
    ...pts.filter((p) => !h264.includes(p)),
  ].join(' ');
  return lines.join('\r\n');
}

/** Pairing token for the host's cast endpoints, when the host runs with
 *  --token / VISIONXR_TOKEN. From ?castToken=… (persisted) or localStorage. */
function castTokenFromPage(): string {
  try {
    const p = new URLSearchParams(location.search).get('castToken');
    if (p) {
      localStorage.setItem('visionxr-cast-token', p);
      return p;
    }
    return localStorage.getItem('visionxr-cast-token') || '';
  } catch {
    return '';
  }
}

export class RustSignaling {
  private readonly token: string;
  constructor(
    private base = '',
    token?: string,
  ) {
    this.token = token ?? castTokenFromPage();
  }

  private headers(): Record<string, string> {
    return this.token ? { 'x-visionxr-token': this.token } : {};
  }

  async postSignal(signal: CastSignal): Promise<void> {
    await fetch(`${this.base}/api/cast/signal`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', ...this.headers() },
      body: JSON.stringify(signal),
    });
  }

  async pollSignal(): Promise<CastSignal | null> {
    try {
      const r = await fetch(`${this.base}/api/cast/signal`, {
        cache: 'no-store',
        headers: this.headers(),
      });
      if (!r.ok) return null;
      const v = (await r.json()) as CastSignal & { signal?: unknown };
      if (v && typeof v === 'object' && 'signal' in v && v.signal === null) return null;
      return v;
    } catch {
      return null;
    }
  }
}

function sleep(ms: number): Promise<void> {
  return new Promise((res) => setTimeout(res, ms));
}

/**
 * Phone side: connect to the cast page showing `code`, painting the
 * incoming stream into `video`. Returns a status callback.
 */
export async function connectCast(
  code: string,
  video: HTMLVideoElement,
  onStatus: (t: string) => void,
  signaling: RustSignaling = new RustSignaling(),
): Promise<RTCPeerConnection> {
  const pc = new RTCPeerConnection({
    iceServers: [{ urls: 'stun:stun.l.google.com:19302' }],
  });
  pc.ontrack = (e) => {
    video.srcObject = e.streams[0];
    void video.play().catch(() => undefined);
    onStatus('Live 🎮');
  };
  pc.onicecandidate = (e) => {
    if (e.candidate) {
      void signaling.postSignal({ code, type: 'ice', candidate: e.candidate.toJSON() });
    }
  };

  onStatus('Waiting for the cast page…');
  let offer: CastSignal | null = null;
  for (let i = 0; i < 120 && !offer; i++) {
    const s = await signaling.pollSignal();
    if (s && s.type === 'offer' && s.code === code && s.sdp) offer = s;
    else await sleep(500);
  }
  if (!offer) {
    onStatus('No cast page with that code. Is it open and casting?');
    return pc;
  }
  await pc.setRemoteDescription({ type: 'offer', sdp: offer.sdp });
  const answer = await pc.createAnswer();
  await pc.setLocalDescription(answer);
  await signaling.postSignal({ code, type: 'answer', sdp: answer.sdp ?? '' });
  onStatus('Connected. Waiting for video…');
  return pc;
}

// ---- cast.html page (desktop capture side) ---------------------------------
async function initCastPage(): Promise<void> {
  const $ = (s: string) => document.querySelector(s) as HTMLElement | null;
  const codeEl = $('#code');
  const stEl = $('#st');
  const goBtn = $('#go') as HTMLButtonElement | null;
  const stopBtn = $('#stop') as HTMLButtonElement | null;
  const video = $('#pv') as HTMLVideoElement | null;
  if (!codeEl || !stEl || !goBtn || !video) return;

  const code = String(Math.floor(1000 + Math.random() * 9000));
  codeEl.textContent = code;
  stEl.textContent = 'Ready. Click Start casting';
  const signaling = new RustSignaling();
  let pc: RTCPeerConnection | null = null;
  let stream: MediaStream | null = null;
  let polling = false;

  async function pollForAnswer(conn: RTCPeerConnection): Promise<void> {
    polling = true;
    while (polling) {
      const s = await signaling.pollSignal();
      if (s && s.code === code && s.type === 'answer' && s.sdp && conn.remoteDescription === null) {
        await conn.setRemoteDescription({ type: 'answer', sdp: s.sdp });
        (stEl as HTMLElement).textContent = 'Casting to your phone 🎮';
      } else if (s && s.code === code && s.type === 'ice' && s.candidate) {
        try {
          await conn.addIceCandidate(s.candidate as RTCIceCandidateInit);
        } catch {
          /* best-effort trickle */
        }
      }
      await sleep(400);
    }
  }

  goBtn.onclick = async () => {
    try {
      stream = await navigator.mediaDevices.getDisplayMedia({
        video: { frameRate: { ideal: 60, max: 60 }, width: { ideal: 1280 }, height: { ideal: 720 } },
        audio: true,
      });
    } catch {
      stEl.textContent = 'Screen sharing was cancelled or blocked';
      return;
    }
    video.srcObject = stream;
    pc = new RTCPeerConnection({ iceServers: [{ urls: 'stun:stun.l.google.com:19302' }] });
    for (const track of stream.getTracks()) pc.addTrack(track, stream);
    pc.onicecandidate = (e) => {
      if (e.candidate) void signaling.postSignal({ code, type: 'ice', candidate: e.candidate.toJSON() });
    };
    const offer = await pc.createOffer();
    await pc.setLocalDescription({ ...offer, sdp: offer.sdp ? preferH264(offer.sdp) : offer.sdp });
    await signaling.postSignal({ code, type: 'offer', sdp: pc.localDescription?.sdp ?? '' });
    goBtn.hidden = true;
    if (stopBtn) stopBtn.hidden = false;
    stEl.textContent = 'Offer sent. Waiting for phone…';
    void pollForAnswer(pc);
  };

  if (stopBtn) {
    stopBtn.onclick = () => {
      polling = false;
      pc?.close();
      stream?.getTracks().forEach((t) => t.stop());
      stream = null;
      video.srcObject = null;
      goBtn.hidden = false;
      stopBtn.hidden = true;
      stEl.textContent = 'Stopped. Click Start casting to go again';
    };
  }
}

if (typeof document !== 'undefined') {
  void initCastPage();
}
