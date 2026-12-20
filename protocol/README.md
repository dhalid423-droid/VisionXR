# VisionXR V2 — shared protocol

All layers speak small JSON over the LAN. No binary protocol, no auth
(LAN/trusted network assumption, same as V1).

## Hand landmarks

MediaPipe HandLandmarker order, 21 points:
`0 wrist, 1-4 thumb, 5-8 index, 9-12 middle, 13-16 ring, 17-20 pinky`,
each point `[x, y, z]` in normalised image coordinates.

## Rust host HTTP API (services/host-rust)

| Method | Path | Body / Response |
|---|---|---|
| GET | `/healthz` | `{"ok":true,"service":"visionxr-host","version":"2.0.0"}` |
| GET | `/api/status` | `{"ok":true,"version":"2.0.0","uptime_s":N,"cast_signal_present":bool}` |
| POST | `/api/hand` | `{"landmarks":[[x,y,z] x21]}` (one hand) or `{"hands":[[...],[...]]}` (two) → `{"gesture":"pinch","pinch_ratio":0.1234,"hands":1}` |
| POST | `/api/cast/signal` | Store latest cast signalling blob (valid JSON object required) |
| DELETE | `/api/cast/signal` | Clear stored cast signalling blob |
| GET | `/api/cast/signal` | Latest blob verbatim, or `{"signal":null}` |
| GET | `/api/browser/status` | `{"ok":true,"available":bool,"loopback":bool,"engines":[...]}` |
| POST | `/api/browser/open` | **Loopback-only** (`403` from LAN/tunnel): `{"url":"https://...","engine":"wry"\|"servo"}` spawns local `visionxr-browser` or `servo` |
| GET | `/*` | Static files from the web root (`web-ui/dist`). `..`, `\`, `:`, null bytes → 404 |

Gesture strings (identical in C++, Rust, Kotlin, TypeScript):
`none | pinch | pointing | open_palm | fist`
Pinch ratio = `dist(thumb_tip, index_tip) / dist(wrist, middle_mcp)`.
Pinch starts `< 0.33`, ends `> 0.50` (hysteresis, all layers).

Errors: malformed `/api/hand` (empty, or not a whole number of 21-landmark hands) →
`400 {"error":"need 63 numbers per hand (21 landmarks x y z), got N"}`.

## Cast signalling (PS5 cast)

Single active cast session per host (one laptop + one phone, same as V1):

```json
// laptop cast page -> host            phone panel -> host
{"code":"1234","type":"offer","sdp":"..."}        {"code":"1234","type":"answer","sdp":"..."}
{"code":"1234","type":"ice","candidate":{...}}    {"code":"1234","type":"ice","candidate":{...}}
```

The 4-digit `code` ties offer/answer together. The relay stores only the
latest blob, so ICE trickle is best-effort; same-LAN host candidates
usually make late candidates unnecessary. Media itself is direct
WebRTC (H.264 preferred) laptop → phone.

## JNI (Kotlin → C++)

`com.visionxr.cv.CvNative` (`native/cv-cpp/src/jni_bridge.cpp`):

| Function | Signature |
|---|---|
| `nativePinchRatio` | `FloatArray(63) -> Float` |
| `nativeClassify` | `FloatArray(63) -> Int` (0 none, 1 pinch, 2 pointing, 3 open_palm, 4 fist) |
| `nativeGrayscale` | `(ByteArray RGB, width, height) -> ByteArray gray` |

Landmarks cross as a flat `FloatArray` of 63 values (21 × x,y,z).
If the native library is missing, `CvNative` falls back to pure-Kotlin
`GestureMath` with identical thresholds.
