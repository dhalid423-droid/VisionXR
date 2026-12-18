// MediaPipe HandLandmarker running in a Web Worker.
//
// The detector used to run synchronously inside the rAF loop: each
// detectForVideo() call blocked the main thread for 50-120 ms on a phone,
// which capped the whole app at ~9 fps. Here the frames arrive as small
// ImageBitmaps (~15 Hz) and the render loop keeps running at 60 fps with
// the latest landmarks.
//
// It must be a CLASSIC worker, not a module worker: MediaPipe's wasm loader
// uses importScripts(), which module workers forbid. The bundle itself is
// loaded with dynamic import() from inside the worker.
//
// Protocol:
//   main -> worker: { type: 'init' }
//                   { type: 'frame', ts, bitmap }   (bitmap transferred)
//   worker -> main: { type: 'ready', delegate }
//                   { type: 'result', ts, landmarks, handednesses }
//                   { type: 'error', message }      (fatal, worker unusable)

const ctx: any = self as any;

let landmarker: any = null;
let busy = false;

async function init(): Promise<void> {
  const base = 'https://cdn.jsdelivr.net/npm/@mediapipe/tasks-vision@0.10.14';
  const mod: any = await import(/* @vite-ignore */ `${base}/vision_bundle.mjs`);
  const files = await mod.FilesetResolver.forVisionTasks(`${base}/wasm`);
  const opts = (delegate: string) => ({
    baseOptions: {
      modelAssetPath:
        'https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task',
      delegate,
    },
    runningMode: 'VIDEO',
    numHands: 2,
    minHandDetectionConfidence: 0.4,
    minTrackingConfidence: 0.5,
  });
  let delegate = 'GPU';
  try {
    landmarker = await mod.HandLandmarker.createFromOptions(files, opts('GPU'));
  } catch {
    delegate = 'CPU';
    landmarker = await mod.HandLandmarker.createFromOptions(files, opts('CPU'));
  }
  ctx.postMessage({ type: 'ready', delegate });
}

ctx.onmessage = (ev: MessageEvent): void => {
  const m = ev.data;
  if (m?.type === 'init') {
    init().catch((err) =>
      ctx.postMessage({ type: 'error', message: String(err?.message ?? err) }),
    );
    return;
  }
  if (m?.type !== 'frame') return;
  const bmp: ImageBitmap | null = m.bitmap ?? null;
  if (!landmarker || busy || !bmp) {
    try {
      bmp?.close();
    } catch {
      /* already closed */
    }
    return;
  }
  busy = true;
  try {
    const r = landmarker.detectForVideo(bmp, m.ts);
    ctx.postMessage({
      type: 'result',
      ts: m.ts,
      landmarks: r?.landmarks ?? [],
      handednesses: r?.handednesses ?? [],
    });
  } catch (err: any) {
    ctx.postMessage({ type: 'error', message: String(err?.message ?? err) });
  } finally {
    try {
      bmp.close();
    } catch {
      /* already closed */
    }
    busy = false;
  }
};
