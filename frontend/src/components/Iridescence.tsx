import { Renderer, Program, Mesh, Color, Triangle } from 'ogl';
import { useEffect, useRef } from 'react';

export interface IridescenceProps {
  color?: string | [number, number, number];
  hueShift?: number;
  saturation?: number;
  brightness?: number;
  contrast?: number;
  speed?: number;
  scale?: number;
  detail?: number;
  warp?: number;
  rotation?: number;
  mouseReact?: boolean;
  amplitude?: number;
  stir?: number;
  sheen?: number;
  clickSwirl?: boolean;
  grain?: number;
  fade?: number;
  className?: string;
}

function parseColor(c: string | [number, number, number]): [number, number, number] {
  if (Array.isArray(c)) return c;
  const col = new Color(c);
  return [col.r, col.g, col.b];
}

const vertexShader = `
attribute vec2 uv;
attribute vec2 position;
varying vec2 vUv;
void main() {
  vUv = uv;
  gl_Position = vec4(position, 0, 1);
}
`;

const fragmentShader = `
precision highp float;

uniform float uTime;
uniform vec3 uColor;
uniform vec3 uResolution;
uniform vec2 uMouse;
uniform float uAmplitude;
uniform float uSpeed;
uniform float uScale;
uniform float uDetail;
uniform float uWarp;
uniform float uRotation;
uniform float uStir;
uniform float uHueShift;
uniform float uSaturation;
uniform float uBrightness;
uniform float uContrast;
uniform float uSheen;
uniform float uGrain;
uniform float uFade;
uniform float uSwirl;

varying vec2 vUv;

vec3 hueRotate(vec3 col, float angle) {
  const vec3 k = vec3(0.57735);
  float cosAngle = cos(angle);
  return col * cosAngle + cross(k, col) * sin(angle) + k * dot(k, col) * (1.0 - cosAngle);
}

void main() {
  float mr = min(uResolution.x, uResolution.y);
  vec2 uv = (vUv * uResolution.xy * 2.0 - uResolution.xy) / mr;

  float rad = radians(uRotation);
  mat2 rot = mat2(cos(rad), -sin(rad), sin(rad), cos(rad));
  uv = rot * uv;
  uv *= uScale;

  vec2 mouseOffset = (uMouse - vec2(0.5)) * uAmplitude * 2.0;
  uv += mouseOffset;

  float swirlDist = length(uv - mouseOffset);
  float swirlAngle = uSwirl * exp(-swirlDist * 2.5);
  mat2 swirlMat = mat2(cos(swirlAngle), -sin(swirlAngle), sin(swirlAngle), cos(swirlAngle));
  uv = swirlMat * uv;

  float d = -uTime * 0.5 * uSpeed;
  float a = 0.0;
  int steps = int(clamp(uDetail, 1.0, 10.0));
  for (int i = 0; i < 10; ++i) {
    if (i >= steps) break;
    float fi = float(i);
    a += cos(fi - d - a * uv.x * uStir) * uWarp;
    d += sin(uv.y * fi + a * uStir) * uWarp;
  }
  d += uTime * 0.5 * uSpeed;

  vec3 col = vec3(cos(uv * vec2(d, a)) * 0.6 + 0.4, cos(a + d) * 0.5 + 0.5);
  col = cos(col * cos(vec3(d, a, 2.5)) * 0.5 + 0.5) * uColor;

  if (uSheen > 0.0) {
    float highlight = pow(max(0.0, sin(a * 2.0 + d)), 4.0) * uSheen;
    col += vec3(highlight);
  }

  col = hueRotate(col, radians(uHueShift));
  float luma = dot(col, vec3(0.299, 0.587, 0.114));
  col = mix(vec3(luma), col, uSaturation);
  col = (col - 0.5) * uContrast + 0.5;
  col *= uBrightness;

  if (uGrain > 0.0) {
    float n = fract(sin(dot(vUv * uTime, vec2(12.9898, 78.233))) * 43758.5453);
    col += (n - 0.5) * uGrain * 0.1;
  }

  if (uFade > 0.0) {
    float edge = smoothstep(0.0, uFade, min(min(vUv.x, 1.0 - vUv.x), min(vUv.y, 1.0 - vUv.y)));
    col *= edge;
  }

  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
`;

export default function Iridescence({
  color = '#8099cc',
  hueShift = 98,
  saturation = 0.45,
  brightness = 0.95,
  contrast = 1.95,
  speed = 0.3,
  scale = 0.65,
  detail = 6,
  warp = 0.3,
  rotation = -19,
  mouseReact = true,
  amplitude = 0.41,
  stir = 1.65,
  sheen = 0,
  clickSwirl = true,
  grain = 0,
  fade = 0,
  className = '',
}: IridescenceProps) {
  const ctnDom = useRef<HTMLDivElement>(null);
  const mousePos = useRef({ x: 0.5, y: 0.5 });
  const swirlRef = useRef(0);

  useEffect(() => {
    if (!ctnDom.current) return;
    const ctn = ctnDom.current;
    const renderer = new Renderer({ alpha: false, dpr: Math.min(window.devicePixelRatio || 1, 2) });
    const gl = renderer.gl;
    gl.clearColor(0.02, 0.03, 0.05, 1);

    const geometry = new Triangle(gl);
    const rgb = parseColor(color);
    const program = new Program(gl, {
      vertex: vertexShader,
      fragment: fragmentShader,
      uniforms: {
        uTime: { value: 0 },
        uColor: { value: new Color(rgb[0], rgb[1], rgb[2]) },
        uResolution: { value: new Color(gl.canvas.width, gl.canvas.height, gl.canvas.width / Math.max(1, gl.canvas.height)) },
        uMouse: { value: new Float32Array([mousePos.current.x, mousePos.current.y]) },
        uAmplitude: { value: amplitude },
        uSpeed: { value: speed },
        uScale: { value: scale },
        uDetail: { value: detail },
        uWarp: { value: warp },
        uRotation: { value: rotation },
        uStir: { value: stir },
        uHueShift: { value: hueShift },
        uSaturation: { value: saturation },
        uBrightness: { value: brightness },
        uContrast: { value: contrast },
        uSheen: { value: sheen },
        uGrain: { value: grain },
        uFade: { value: fade },
        uSwirl: { value: 0 },
      },
    });

    const mesh = new Mesh(gl, { geometry, program });

    function resize() {
      const w = ctn.offsetWidth || window.innerWidth;
      const h = ctn.offsetHeight || window.innerHeight;
      renderer.setSize(w, h);
      program.uniforms.uResolution.value = new Color(
        gl.canvas.width,
        gl.canvas.height,
        gl.canvas.width / Math.max(1, gl.canvas.height)
      );
    }

    window.addEventListener('resize', resize, false);
    resize();

    let animateId: number;
    function update(t: number) {
      animateId = requestAnimationFrame(update);
      program.uniforms.uTime.value = t * 0.001;
      swirlRef.current *= 0.94;
      program.uniforms.uSwirl.value = swirlRef.current;
      renderer.render({ scene: mesh });
    }
    animateId = requestAnimationFrame(update);

    gl.canvas.style.width = '100%';
    gl.canvas.style.height = '100%';
    gl.canvas.style.display = 'block';
    ctn.appendChild(gl.canvas);

    function handleMouseMove(e: MouseEvent) {
      if (!mouseReact) return;
      const rect = ctn.getBoundingClientRect();
      const x = (e.clientX - rect.left) / Math.max(1, rect.width);
      const y = 1.0 - (e.clientY - rect.top) / Math.max(1, rect.height);
      mousePos.current = { x, y };
      program.uniforms.uMouse.value[0] = x;
      program.uniforms.uMouse.value[1] = y;
    }

    function handleClick() {
      if (clickSwirl) {
        swirlRef.current = 3.2;
      }
    }

    window.addEventListener('mousemove', handleMouseMove, { passive: true });
    window.addEventListener('mousedown', handleClick, { passive: true });

    return () => {
      cancelAnimationFrame(animateId);
      window.removeEventListener('resize', resize);
      window.removeEventListener('mousemove', handleMouseMove);
      window.removeEventListener('mousedown', handleClick);
      if (gl.canvas.parentNode === ctn) {
        ctn.removeChild(gl.canvas);
      }
      gl.getExtension('WEBGL_lose_context')?.loseContext();
    };
  }, [
    color,
    hueShift,
    saturation,
    brightness,
    contrast,
    speed,
    scale,
    detail,
    warp,
    rotation,
    mouseReact,
    amplitude,
    stir,
    sheen,
    clickSwirl,
    grain,
    fade,
  ]);

  return <div ref={ctnDom} className={`w-full h-full ${className}`} />;
}
