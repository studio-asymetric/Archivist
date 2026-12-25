// The balls that circle the phone, and the motion lines they leave on the background: the app's compressing picture (WorkingDots in Style.kt), for the web.
// The balls are drawn here behind everything, and once more by phone.js, which knows whether the phone hides them.
const TRAIL = 10, STEP = .2, CELL = 13; // points in a trail, seconds between them, and pixels between two lines
export const MOST = 4;

// A small sphere lit from the top left. p is counted in radii from its middle.
export const SPHERE = `
vec3 sphere(vec2 p) {
  vec3 n = vec3(p, sqrt(max(0., 1. - dot(p, p))));
  float light = dot(n, normalize(vec3(-.5, .65, .6)));
  vec3 col = mix(vec3(.22, .05, .62), vec3(.55, .33, 1.), smoothstep(-.7, .45, light));
  col = mix(col, vec3(.93, .88, 1.), smoothstep(.45, 1., light));
  return col + vec3(.25, .3, .35) * pow(1. - n.z, 3.) * smoothstep(.2, -.8, light);
}`;

// Every visit gets its own paths. Sizes are the phone's: its screen is 3.3 wide, and nothing closer than 2.6 to its middle can touch it.
const random = (from, to) => from + Math.random() * (to - from);
const balls = [.25, .17, .13, .1].map((size, i) => ({
  size, way: i % 2 ? -1 : 1, pace: random(.42, .62) + i * .05, start: i * 1.7 + random(0, 1.2), a: random(0, 6.3), b: random(0, 6.3), c: random(0, 6.3), d: random(0, 6.3),
}));
const place = (ball, t) => {
  const turn = ball.start + ball.way * (ball.pace * t + .7 * Math.sin(t * .31 + ball.a) + .4 * Math.sin(t * .57 + ball.b));
  const far = 3.15 + .4 * Math.sin(t * .23 + ball.c) + .15 * Math.sin(t * .71 + ball.a);
  return { x: Math.cos(turn) * far, y: 2.3 * Math.sin(t * .33 + ball.d) + 1.3 * Math.sin(t * .61 + ball.b), z: Math.sin(turn) * far, size: ball.size };
};
export const ballsAt = (t, count) => balls.slice(0, count).map(b => place(b, t));

const vertex = 'attribute vec2 p; void main() { gl_Position = vec4(p, 0., 1.); }';

// First, one pixel for each line: how strongly it shows, and which way the nearest ball went.
const cells = `
precision highp float;
uniform vec2 path[${MOST * TRAIL}];
uniform float radius[${MOST}];
void main() {
  float lit = 0.;
  vec2 way = vec2(0., .001);
  for (int j = 0; j < ${MOST}; j++) {
    if (radius[j] <= 0.) continue;
    for (int i = 0; i < ${TRAIL - 1}; i++) {
      vec2 a = path[j * ${TRAIL} + i], b = path[j * ${TRAIL} + i + 1] - a, q = gl_FragCoord.xy - a;
      float h = clamp(dot(q, b) / max(dot(b, b), .0001), 0., 1.), old = (float(i) + h) / ${TRAIL - 1}.;
      float l = (1. - smoothstep(0., radius[j] * (1. - .5 * old), length(q - b * h))) * (1. - old);
      way -= b / max(length(b), .001) * l;
      lit = max(lit, l);
    }
  }
  gl_FragColor = vec4(normalize(way) * .5 + .5, lit, 1.);
}`;

// Then the lines themselves, and the balls with their glow.
const picture = `
precision highp float;
uniform sampler2D cells;
uniform vec2 grid;
uniform float cell, ratio;
uniform vec3 ball[${MOST}];
${SPHERE}
float line(vec2 p, vec2 a, vec2 b) { vec2 q = p - a, d = b - a; return length(q - d * clamp(dot(q, d) / max(dot(d, d), .0001), 0., 1.)); }
void main() {
  vec2 at = gl_FragCoord.xy / ratio, p = at / cell, f = fract(p);
  vec3 c = texture2D(cells, (floor(p) + .5) / grid).xyz;
  vec2 way = (c.xy * 2. - 1.) * .42 * c.z;
  float px = 1. / (cell * ratio), seen = smoothstep(0., .5, c.z);
  float a = clamp((.03 + px - line(f, .5 - way, .5 + way)) / (2. * px), 0., 1.) * seen * .8;
  a = max(a, clamp((.075 + px - length(f - .5 + way)) / (2. * px), 0., 1.) * seen * .55);
  vec4 col = vec4(mix(vec3(.55, .36, 1.), vec3(.95, .91, 1.), c.z) * a, a);
  for (int i = 0; i < ${MOST}; i++) {
    float r = ball[i].z;
    if (r <= 0.) continue;
    vec2 q = (at - ball[i].xy) / r;
    float d = length(q), glow = .5 * exp(-d * d * .16), disc = clamp((1. - d) * r * ratio + .5, 0., 1.);
    col = vec4(vec3(.48, .25, 1.) * glow, glow * .6) + col * (1. - glow * .6);
    col = mix(col, vec4(sphere(q), 1.), disc);
  }
  gl_FragColor = col;
}`;

export const createFlow = canvas => {
  const gl = canvas.getContext('webgl', { antialias: false, alpha: true });
  if (!gl) return null;
  const build = fragment => {
    const program = gl.createProgram();
    for (const [type, source] of [[gl.VERTEX_SHADER, vertex], [gl.FRAGMENT_SHADER, fragment]]) {
      const shader = gl.createShader(type);
      gl.shaderSource(shader, source);
      gl.compileShader(shader);
      gl.attachShader(program, shader);
    }
    gl.bindAttribLocation(program, 0, 'p');
    gl.linkProgram(program);
    return gl.getProgramParameter(program, gl.LINK_STATUS) ? program : null;
  };
  const first = build(cells), second = build(picture);
  if (!first || !second) return null;
  gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW);
  gl.enableVertexAttribArray(0);
  gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0);
  const texture = gl.createTexture(), buffer = gl.createFramebuffer();
  gl.bindTexture(gl.TEXTURE_2D, texture);
  for (const [name, value] of [['MIN_FILTER', 'NEAREST'], ['MAG_FILTER', 'NEAREST'], ['WRAP_S', 'CLAMP_TO_EDGE'], ['WRAP_T', 'CLAMP_TO_EDGE']]) gl.texParameteri(gl.TEXTURE_2D, gl['TEXTURE_' + name], gl[value]);
  const at = (program, name) => gl.getUniformLocation(program, name);
  const where = { path: at(first, 'path'), radius: at(first, 'radius'), grid: at(second, 'grid'), cell: at(second, 'cell'), ratio: at(second, 'ratio'), ball: at(second, 'ball') };

  const path = new Float32Array(MOST * TRAIL * 2), radius = new Float32Array(MOST), shown = new Float32Array(MOST * 3);
  let wide = 1, high = 1, ratio = 1, middle = { x: 0, y: 0 }, unit = 1;

  return {
    // The phone's stage inside the top part of the page, so both pictures put a ball in the same spot.
    resize(hero, stage) {
      ratio = Math.min(devicePixelRatio, 2);
      canvas.width = Math.max(1, Math.round(hero.width * ratio));
      canvas.height = Math.max(1, Math.round(hero.height * ratio));
      wide = Math.ceil(hero.width / CELL);
      high = Math.ceil(hero.height / CELL);
      middle = { x: stage.left - hero.left + stage.width / 2, y: hero.bottom - stage.top - stage.height / 2 };
      unit = stage.height / 2 / Math.tan(11 * Math.PI / 180); // the camera in phone.js: 22 degrees, 22.6 away
      gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, wide, high, 0, gl.RGBA, gl.UNSIGNED_BYTE, null);
      gl.bindFramebuffer(gl.FRAMEBUFFER, buffer);
      gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, texture, 0);
    },
    draw(time, count) {
      const spot = b => ({ x: middle.x + b.x * unit / (22.6 - b.z), y: middle.y + b.y * unit / (22.6 - b.z), r: b.size * unit / (22.6 - b.z) });
      radius.fill(0);
      shown.fill(0);
      balls.slice(0, count).forEach((b, j) => {
        for (let i = 0; i < TRAIL; i++) {
          const s = spot(place(b, time - i * STEP));
          path.set([s.x / CELL, s.y / CELL], (j * TRAIL + i) * 2);
          if (!i) {
            shown.set([s.x, s.y, s.r], j * 3);
            radius[j] = (30 + s.r * 2.4) / CELL;
          }
        }
      });
      gl.bindFramebuffer(gl.FRAMEBUFFER, buffer);
      gl.viewport(0, 0, wide, high);
      gl.useProgram(first);
      gl.uniform2fv(where.path, path);
      gl.uniform1fv(where.radius, radius);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
      gl.bindFramebuffer(gl.FRAMEBUFFER, null);
      gl.viewport(0, 0, canvas.width, canvas.height);
      gl.useProgram(second);
      gl.uniform2f(where.grid, wide, high);
      gl.uniform1f(where.cell, CELL);
      gl.uniform1f(where.ratio, ratio);
      gl.uniform3fv(where.ball, shown);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
    },
  };
};
