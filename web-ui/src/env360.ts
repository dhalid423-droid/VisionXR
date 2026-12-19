// 360° procedural sky for the VR display (Three.js / WebGL).
// Rendered onto #bg3d, below the CSS3D panel layer, with the same camera
// orientation as the main scene: turning the phone reveals the full
// 360° environment. Low-cost: a single inside-out sphere at 1x pixel ratio.

// @ts-ignore - three is loaded through the import map in index.html
import * as THREE from 'three';
import { vrEnvShader, type VrEnvId } from './vr.js';

const VERT = `
varying vec3 vDir;
void main() {
  vDir = normalize(position);
  gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0);
}
`;

const FRAG = `
varying vec3 vDir;
uniform float uTime;
uniform float uEnv;

float hash(vec3 p) {
  p = fract(p * 0.3183099 + 0.1);
  p *= 17.0;
  return fract(p.x * p.y * p.z * (p.x + p.y + p.z));
}

float noise(vec3 x) {
  vec3 i = floor(x);
  vec3 f = fract(x);
  f = f * f * (3.0 - 2.0 * f);
  return mix(
    mix(mix(hash(i), hash(i + vec3(1.0, 0.0, 0.0)), f.x),
        mix(hash(i + vec3(0.0, 1.0, 0.0)), hash(i + vec3(1.0, 1.0, 0.0)), f.x), f.y),
    mix(mix(hash(i + vec3(0.0, 0.0, 1.0)), hash(i + vec3(1.0, 0.0, 1.0)), f.x),
        mix(hash(i + vec3(0.0, 1.0, 1.0)), hash(i + vec3(1.0, 1.0, 1.0)), f.x), f.y),
    f.z);
}

float starLayer(vec3 d, float scale) {
  vec3 p = floor(d * scale);
  return smoothstep(0.9968, 0.9995, hash(p));
}

void main() {
  vec3 d = normalize(vDir);
  float y = d.y;
  vec3 col = vec3(0.008, 0.012, 0.024);

  if (uEnv < 1.5) {
    // Aurora: dark polar sky, green/violet curtains, sparse stars.
    col = mix(vec3(0.014, 0.024, 0.06), vec3(0.003, 0.005, 0.016), smoothstep(-0.1, 0.7, y));
    float band = sin(d.x * 3.1 + d.z * 2.3 + uTime * 0.12)
               + sin(d.z * 5.2 - d.x * 1.7 - uTime * 0.09);
    float curtain = smoothstep(-0.02, 0.35, y) * (1.0 - smoothstep(0.45, 0.92, y));
    float b = smoothstep(0.35, 1.45, band);
    col += vec3(0.05, 0.9, 0.55) * b * curtain * 0.55;
    col += vec3(0.42, 0.16, 0.92) * curtain * 0.18
         * (0.5 + 0.5 * sin(d.x * 4.0 - uTime * 0.18));
    col += vec3(0.02, 0.09, 0.17) * (1.0 - smoothstep(0.0, 0.2, abs(y)));
    if (y > 0.01) col += vec3(0.85, 0.92, 1.0) * starLayer(d, 150.0) * 0.8;
    if (y < -0.02) col = mix(col, vec3(0.004, 0.008, 0.02), smoothstep(0.0, -0.22, y));
  } else if (uEnv < 2.5) {
    // Sunset: warm horizon, sun disc, haze clouds, dark ground.
    vec3 sunDir = normalize(vec3(0.55, 0.06, -0.83));
    float sd = max(dot(d, sunDir), 0.0);
    col = mix(vec3(0.99, 0.55, 0.26), vec3(0.18, 0.16, 0.42), smoothstep(-0.02, 0.4, y));
    col = mix(col, vec3(0.03, 0.05, 0.18), smoothstep(0.3, 0.9, y));
    col += vec3(1.0, 0.45, 0.15) * pow(sd, 18.0) * 0.9;
    col += vec3(1.0, 0.9, 0.7) * smoothstep(0.9992, 0.9997, sd) * 2.0;
    float cloud = noise(vec3(d.x * 3.0, y * 7.0, d.z * 3.0));
    col += vec3(1.0, 0.45, 0.3) * smoothstep(0.55, 0.9, cloud)
         * smoothstep(0.0, 0.35, y) * 0.35;
    if (y < 0.0) col = mix(col, vec3(0.03, 0.025, 0.05), smoothstep(0.0, -0.12, y));
  } else if (uEnv < 3.5) {
    // Deep space: nebula clouds and two star layers.
    col = vec3(0.003, 0.004, 0.012);
    float n = noise(d * 2.4 + vec3(uTime * 0.004, 0.0, 0.0));
    float n2 = noise(d * 5.0 + 11.0);
    col += vec3(0.15, 0.06, 0.32) * smoothstep(0.55, 0.95, n) * 0.8;
    col += vec3(0.03, 0.16, 0.3) * smoothstep(0.6, 0.95, n2) * 0.6;
    col += vec3(1.0) * (starLayer(d, 120.0) + starLayer(d, 260.0) * 0.7);
  } else if (uEnv < 4.5) {
    // Studio: soft cool gradient with a perspective floor grid.
    col = mix(vec3(0.12, 0.14, 0.2), vec3(0.035, 0.045, 0.075), smoothstep(-0.05, 0.8, y));
    col += vec3(0.18, 0.22, 0.32) * pow(max(1.0 - abs(y) * 1.4, 0.0), 5.0) * 0.55;
    if (y < 0.0) {
      vec2 g = d.xz / max(-y, 0.03);
      vec2 grid = abs(fract(g * 0.9) - 0.5);
      float line = smoothstep(0.47, 0.5, min(grid.x, grid.y));
      vec3 floorCol = vec3(0.025, 0.032, 0.055)
                    + vec3(0.12, 0.2, 0.3) * line * (1.0 - smoothstep(0.0, 0.5, -y));
      col = mix(col, floorCol, smoothstep(0.0, -0.05, y));
    }
  } else {
    // Nature: clear-sky gradient, soft sun, layered green hills below.
    col = mix(vec3(0.36, 0.62, 0.92), vec3(0.62, 0.82, 0.98), smoothstep(-0.05, 0.55, y));
    vec3 sunDirN = normalize(vec3(-0.5, 0.45, -0.7));
    float sdN = max(dot(d, sunDirN), 0.0);
    col += vec3(1.0, 0.95, 0.8) * pow(sdN, 90.0) * 0.7;
    col += vec3(1.0, 0.95, 0.85) * smoothstep(0.9993, 0.9998, sdN) * 1.6;
    float hills = noise(vec3(d.x * 2.2, 0.0, d.z * 2.2));
    float horizon = -0.06 - hills * 0.16;
    if (y < horizon) {
      float shade = 0.55 + noise(d * 6.0) * 0.45;
      vec3 ground = mix(vec3(0.10, 0.28, 0.12), vec3(0.22, 0.45, 0.18), shade);
      ground += vec3(0.05, 0.08, 0.02) * noise(d * 14.0);
      col = mix(col, ground, smoothstep(0.0, -0.06, y - horizon));
    }
  }

  gl_FragColor = vec4(col, 1.0);
}
`;

export interface VrSky {
  canvas: HTMLCanvasElement;
  setEnv(id: VrEnvId): void;
  render(camera: any): void;
  setSize(width: number, height: number): void;
  setPixelRatio(ratio: number): void;
  dispose(): void;
}

/** Create the sky renderer on an existing canvas. Returns null if WebGL fails. */
export function createVrSky(canvas: HTMLCanvasElement, pixelRatio = 1): VrSky | null {
  try {
    const renderer = new THREE.WebGLRenderer({
      canvas,
      antialias: false,
      alpha: false,
      powerPreference: 'low-power',
    });
    // The sky is soft gradients and slow clouds: rendering it at a fraction
    // of the CSS resolution is invisible but saves a lot of phone fill-rate.
    let lastW = 1;
    let lastH = 1;
    renderer.setPixelRatio(Math.min(1, Math.max(0.5, pixelRatio)));
    const scene = new THREE.Scene();
    const cam = new THREE.PerspectiveCamera(66, 1, 1, 20000);
    const uniforms = { uTime: { value: 0 }, uEnv: { value: 1 } };
    const material = new THREE.ShaderMaterial({
      uniforms,
      vertexShader: VERT,
      fragmentShader: FRAG,
      side: THREE.BackSide,
      depthWrite: false,
      depthTest: false,
    });
    const mesh = new THREE.Mesh(new THREE.SphereGeometry(5000, 48, 32), material);
    scene.add(mesh);

    return {
      canvas,
      setEnv(id: VrEnvId): void {
        uniforms.uEnv.value = vrEnvShader(id);
      },
      render(camera: any): void {
        uniforms.uTime.value = performance.now() / 1000;
        cam.quaternion.copy(camera.quaternion);
        if (cam.fov !== camera.fov || cam.aspect !== camera.aspect) {
          cam.fov = camera.fov;
          cam.aspect = camera.aspect;
          cam.updateProjectionMatrix();
        }
        renderer.render(scene, cam);
      },
      setSize(width: number, height: number): void {
        lastW = width;
        lastH = height;
        renderer.setSize(width, height, false);
        cam.aspect = width / Math.max(height, 1);
        cam.updateProjectionMatrix();
      },
      setPixelRatio(ratio: number): void {
        renderer.setPixelRatio(Math.min(1, Math.max(0.5, ratio)));
        renderer.setSize(lastW, lastH, false);
      },
      dispose(): void {
        mesh.geometry.dispose();
        material.dispose();
        renderer.dispose();
      },
    };
  } catch {
    return null;
  }
}
