// The 3D phone. Sizes are in hundredths of the app screen's pixels, so the screen is 3.3 wide.
import * as THREE from './three.min.js';
import { MOST, SPHERE } from './flow.js';

const W = 3.3, H = 7.26, BEZEL = .1, DEPTH = .4, EDGE = .07;
const CARD = { x: 17, y: 103.6, w: 296, h: 100, r: 11 }; // where the moving light sits on screen 1, from render.js

const rounded = (w, h, r, bottom = r) => {
  const s = new THREE.Shape(), x = w / 2, y = h / 2;
  s.moveTo(-x + bottom, -y);
  s.lineTo(x - bottom, -y);
  if (bottom) s.absarc(x - bottom, -y + bottom, bottom, -Math.PI / 2, 0);
  s.lineTo(x, y - r);
  s.absarc(x - r, y - r, r, 0, Math.PI / 2);
  s.lineTo(-x + r, y);
  s.absarc(-x + r, y - r, r, Math.PI / 2, Math.PI);
  s.lineTo(-x, -y + bottom);
  if (bottom) s.absarc(-x + bottom, -y + bottom, bottom, Math.PI, Math.PI * 1.5);
  return s;
};

// A flat rounded panel whose picture coordinates run from 0 to 1.
const panel = (w, h, r, bottom) => {
  const g = new THREE.ShapeGeometry(rounded(w, h, r, bottom), 24), p = g.attributes.position, uv = g.attributes.uv;
  for (let i = 0; i < p.count; i++) uv.setXY(i, p.getX(i) / w + .5, p.getY(i) / h + .5);
  return g;
};

// A dark room with a few soft lamps, only seen as reflections on the metal and glass.
const room = renderer => {
  const scene = new THREE.Scene();
  const lamp = (colour, power, size, at) => {
    const m = new THREE.Mesh(new THREE.BoxGeometry(...size), new THREE.MeshBasicMaterial({ color: new THREE.Color(colour).multiplyScalar(power) }));
    m.position.set(...at);
    m.lookAt(0, 0, 0);
    scene.add(m);
  };
  scene.background = new THREE.Color('#0a0618');
  lamp('#ffffff', 9, [3, 12, .1], [-11, 3, 3]);
  lamp('#8a55ff', 14, [5, 12, .1], [11, 1, -5]);
  lamp('#b99bff', 7, [12, 3, .1], [0, 12, 1]);
  lamp('#6a2be0', 6, [12, 4, .1], [-3, -11, 3]);
  const maker = new THREE.PMREMGenerator(renderer);
  const texture = maker.fromScene(scene, .02).texture;
  maker.dispose();
  return texture;
};

export const createPhone = async canvas => {
  const renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true });
  renderer.toneMapping = THREE.NoToneMapping;
  const loader = new THREE.TextureLoader();
  const [home, review] = await Promise.all(['screen-1.webp', 'screen-2.webp'].map(name => loader.loadAsync(new URL(name, import.meta.url).href)));
  for (const t of [home, review]) {
    t.colorSpace = THREE.SRGBColorSpace;
    t.anisotropy = Math.min(8, renderer.capabilities.getMaxAnisotropy());
  }

  const scene = new THREE.Scene();
  scene.environment = room(renderer);
  const camera = new THREE.PerspectiveCamera(22, 5 / 6, 1, 60);
  camera.position.z = 22.6;

  const phone = new THREE.Group();
  scene.add(phone);
  const add = (geometry, material, x = 0, y = 0, z = 0) => {
    const m = new THREE.Mesh(geometry, material);
    m.position.set(x, y, z);
    phone.add(m);
    return m;
  };

  // Body
  const w = W + BEZEL * 2, h = H + BEZEL * 2, r = .54;
  let shell = new THREE.ExtrudeGeometry(rounded(w - EDGE * 2 + .06, h - EDGE * 2 + .06, r - EDGE), {
    depth: DEPTH - EDGE * 2, bevelSize: EDGE, bevelThickness: EDGE, bevelSegments: 6, curveSegments: 32,
  });
  shell.deleteAttribute('normal');
  shell.deleteAttribute('uv');
  shell = THREE.mergeVertices(shell, 1e-4);
  shell.computeVertexNormals();
  const metal = new THREE.MeshStandardMaterial({ color: '#8d84a3', metalness: 1, roughness: .24 });
  add(shell, metal, 0, 0, -DEPTH + EDGE);
  for (const [y, length] of [[1.55, .62], [.35, 1.25]]) add(new THREE.BoxGeometry(.05, length, .13), metal, w / 2 + .04, y, -DEPTH / 2);

  // Glass front, the two screens, and a reflection over them
  add(panel(w - .05, h - .05, r - .03), new THREE.MeshBasicMaterial({ color: '#050309' }), 0, 0, .003);
  const screen = panel(W, H, .43);
  add(screen, new THREE.MeshBasicMaterial({ map: home }), 0, 0, .008);
  const glow = new THREE.ShaderMaterial({
    transparent: true,
    uniforms: {
      size: { value: { x: CARD.w, y: CARD.h, isVector2: true } }, time: { value: 0 }, show: { value: 1 },
      ...Object.fromEntries(['F7F5FC', 'EDE7FB', 'D2C1F7', 'A582F0', '6A2BE0'].map((c, i) =>
        ['c' + i, { value: [0, 2, 4].map(k => parseInt(c.slice(k, k + 2), 16) / 255) }])),
    },
    vertexShader: 'varying vec2 at; void main() { at = uv; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.); }',
    fragmentShader: 'varying vec2 at; uniform float show;' + window.archivistField
      .replace('gl_FragCoord.xy / size', 'at').replace('vec4(col, 1.)', 'vec4(col, show)'),
  });
  add(panel(CARD.w / 100, CARD.h / 100, CARD.r / 100, 0), glow, (CARD.x + CARD.w / 2) / 100 - W / 2, H / 2 - (CARD.y + CARD.h / 2) / 100, .012);
  const second = new THREE.MeshBasicMaterial({ map: review, transparent: true, opacity: 0 });
  add(screen, second, 0, 0, .016).renderOrder = 1;
  const shine = add(panel(w - .05, h - .05, r - .03), new THREE.MeshPhysicalMaterial({
    color: '#000', metalness: 0, roughness: .08, transparent: true, blending: THREE.AdditiveBlending, depthWrite: false, envMapIntensity: .8,
  }), 0, 0, .02);
  shine.renderOrder = 2;

  // The balls from flow.js, once more in depth, so they pass in front of the phone and behind it
  const disc = panel(2, 2, .99);
  const balls = Array.from({ length: MOST }, () => {
    const m = new THREE.Mesh(disc, new THREE.ShaderMaterial({
      transparent: true, depthWrite: false, uniforms: { px: { value: .1 } },
      vertexShader: 'varying vec2 at; varying vec2 on; void main() { at = (uv - .5) * 8.; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.); on = gl_Position.xy / gl_Position.w; }',
      // The glow ends before the picture does, where flow.js carries on alone.
      fragmentShader: `varying vec2 at; varying vec2 on; uniform float px; ${SPHERE}
        void main() {
          float d = length(at), ball = clamp((1. - d) / px + .5, 0., 1.);
          vec2 edge = smoothstep(1., .8, abs(on));
          float glow = .45 * exp(-d * d * .35) * smoothstep(4., 2.5, d) * edge.x * edge.y;
          gl_FragColor = vec4(mix(vec3(.36, .13, .85), sphere(at), ball), max(ball, glow));
        }`,
    }));
    m.renderOrder = 3;
    m.visible = false;
    scene.add(m);
    return m;
  });
  let tall = 900;

  return {
    resize(width, height) {
      renderer.setPixelRatio(Math.min(devicePixelRatio, 2));
      renderer.setSize(width, height, false);
      tall = height * renderer.getPixelRatio();
    },
    // At time 0 with nothing moved it matches the still picture, phone.webp.
    draw(time, { x, y, scroll }, around = []) {
      phone.rotation.set(-.1 + y * .07 + Math.sin(time * .5) * .02 - scroll * .12, -.5 + x * .16 + Math.sin(time * .37) * .06 + scroll * .5, -.09 + Math.sin(time * .43) * .012, 'YXZ');
      phone.position.y = Math.sin(time * .7) * .07;
      glow.uniforms.time.value = time;
      // Home for 7 seconds, then Review for 7, with a slow fade between them.
      const part = time % 14, fade = t => { t = Math.min(1, Math.max(0, t)); return t * t * (3 - 2 * t); };
      second.opacity = fade(part - 6) * (1 - fade(part - 13));
      balls.forEach((m, i) => {
        const b = around[i];
        m.visible = !!b;
        if (!b) return;
        m.position.set(b.x, b.y, b.z);
        m.scale.setScalar(b.size * 4);
        m.material.uniforms.px.value = (camera.position.z - b.z) * .3888 / (tall * b.size); // one pixel, counted in radii
      });
      renderer.render(scene, camera);
    },
  };
};
