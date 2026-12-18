// Camera acquisition planning: ordered getUserMedia attempts and error
// classification. Pure (no DOM), so the node test suite can exercise it.

export type CameraFacing = 'environment' | 'user';

/**
 * Ordered getUserMedia video constraint sets: the preferred facing first,
 * then the other one, then a bare request (a laptop with one webcam, or a
 * phone where facingMode is unsupported). `ideal` rather than `exact` keeps
 * Android Chrome from throwing OverconstrainedError on single-camera
 * devices, while still steering multi-camera phones to the requested lens.
 */
export function cameraAttempts(preferred: CameraFacing): MediaTrackConstraints[] {
  const other: CameraFacing = preferred === 'environment' ? 'user' : 'environment';
  return [
    { facingMode: { ideal: preferred }, width: { ideal: 1280 }, height: { ideal: 720 } },
    { facingMode: { ideal: other }, width: { ideal: 1280 }, height: { ideal: 720 } },
    { width: { ideal: 1280 }, height: { ideal: 720 } },
  ];
}

/**
 * Errors where retrying with another constraint set cannot help: the user
 * said no (or the context is insecure), so every attempt will fail the same
 * way. Everything else (NotFound, Overconstrained, NotReadable, Abort) is
 * worth the next rung of the ladder.
 */
export function isFatalCameraError(name: string | undefined): boolean {
  return name === 'NotAllowedError' || name === 'SecurityError';
}

/** The other lens, for the flip button. */
export function otherFacing(f: CameraFacing): CameraFacing {
  return f === 'environment' ? 'user' : 'environment';
}

/** Short label for the active lens. */
export function facingLabel(f: CameraFacing): string {
  return f === 'environment' ? 'back' : 'front';
}
