// The slow purple light the app shows while it compresses (WorkingField in Style.kt), for the web.
// Without WebGL the CSS gradient behind each canvas stays. Nothing else on the page needs this file.
{
  const vertex = 'attribute vec2 p; void main() { gl_Position = vec4(p, 0., 1.); }';
  const fragment = `
precision highp float;
uniform vec2 size;
uniform float time;
uniform vec3 c0, c1, c2, c3, c4;
const float seed = 17.8;

float hash(vec3 p) { p = fract(p * .3183099 + .1); p *= 17.; return fract(p.x * p.y * p.z * (p.x + p.y + p.z)); }
float noise(vec3 x) {
  vec3 i = floor(x), f = fract(x);
  f = f * f * (3. - 2. * f);
  return mix(mix(mix(hash(i), hash(i + vec3(1, 0, 0)), f.x), mix(hash(i + vec3(0, 1, 0)), hash(i + vec3(1, 1, 0)), f.x), f.y),
             mix(mix(hash(i + vec3(0, 0, 1)), hash(i + vec3(1, 0, 1)), f.x), mix(hash(i + vec3(0, 1, 1)), hash(i + vec3(1, 1, 1)), f.x), f.y), f.z);
}
float fbm(vec3 p) {
  float a = .5, s = 0.;
  for (int i = 0; i < 4; i++) { s += a * noise(p); p = p * 2.03 + vec3(1.7, 9.2, 3.1); a *= .5; }
  return s;
}
float blob(vec2 p, vec2 c, vec2 r) { vec2 d = (p - c) / r; return exp(-dot(d, d)); }

void main() {
  vec2 uv = gl_FragCoord.xy / size;
  float wide = size.x / size.y, t = time;
  vec2 p = vec2(uv.x * wide, uv.y);
  vec3 n = vec3(p * 1.35, t * .06 + seed);
  vec2 q = vec2(fbm(n), fbm(n + vec3(5.2, 1.3, 2.7)));
  vec2 r = vec2(fbm(n + vec3(q * 2.2, 0.) + vec3(1.7, 9.2, t * .03)), fbm(n + vec3(q * 2.2, 0.) + vec3(8.3, 2.8, -t * .02)));
  vec2 w = p + 1.15 * (r - .5);

  float spread = max(1., wide / 1.6);
  vec2 light = vec2(wide * .49, .75) + .1 * vec2(sin(t * .21 + seed), cos(t * .17));
  float l = 1.55 * blob(w, light, vec2(.95 * spread, .55) * 1.78);
  l += .75 * smoothstep(.45, 1.25, w.y + .08 * sin(w.x * 1.3 + t * .15));
  l += 2.5 * blob(w, vec2(-.07 + .03 * sin(t * .19), .62 + .1 * sin(t * .11)), vec2(.13, .75) * 1.78);
  l += 1.5 * blob(w, vec2(wide + .04, .46 + .12 * sin(t * .13 + 1.)), vec2(.2, .24) * 1.78);
  l *= 1. - .55 * blob(w, vec2(wide * .33 + .08 * sin(t * .09), .02), vec2(.85 * spread, .42) * 1.78);
  float v = pow(clamp(1. - exp(-l * .95), 0., 1.), 1.25) * 4.;

  vec3 col = mix(c0, c1, smoothstep(0., 1., v));
  col = mix(col, c2, smoothstep(1., 2., v));
  col = mix(col, c3, smoothstep(2., 3., v));
  col = mix(col, c4, smoothstep(3., 4., v));
  vec3 g = fract(vec3(gl_FragCoord.xyx + mod(floor(t * 27.), 512.) * 17.13) * .1031);
  g += dot(g, g.yzx + 33.33);
  col += (fract((g.x + g.y) * g.z) - .5) * .045;
  gl_FragColor = vec4(col, 1.);
}`;

  window.archivistField = fragment; // phone.js shows the same light on the 3D phone

  const still = matchMedia('(prefers-reduced-motion: reduce)');

  const start = canvas => {
    const gl = canvas.getContext('webgl', { antialias: false, alpha: true });
    if (!gl) return;
    const program = gl.createProgram();
    for (const [type, source] of [[gl.VERTEX_SHADER, vertex], [gl.FRAGMENT_SHADER, fragment]]) {
      const shader = gl.createShader(type);
      gl.shaderSource(shader, source);
      gl.compileShader(shader);
      gl.attachShader(program, shader);
    }
    gl.linkProgram(program);
    if (!gl.getProgramParameter(program, gl.LINK_STATUS)) return;
    gl.useProgram(program);
    gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 3, -1, -1, 3]), gl.STATIC_DRAW);
    gl.enableVertexAttribArray(0);
    gl.bindAttribLocation(program, 0, 'p');
    gl.vertexAttribPointer(gl.getAttribLocation(program, 'p'), 2, gl.FLOAT, false, 0, 0);
    const at = name => gl.getUniformLocation(program, name);
    canvas.dataset.colours.split(' ').forEach((hex, i) =>
      gl.uniform3fv(at('c' + i), [0, 2, 4].map(k => parseInt(hex.slice(k, k + 2), 16) / 255)));
    const size = at('size'), clock = at('time');

    let time = 0, last = 0, seen = true, frame = 0;
    const draw = () => {
      gl.viewport(0, 0, canvas.width, canvas.height);
      gl.uniform2f(size, canvas.width, canvas.height);
      gl.uniform1f(clock, time);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
    };
    const tick = now => {
      frame = 0;
      if (now - last >= 32) { time += Math.min(now - last, 100) / 1000 * 1.1; last = now; draw(); }
      run();
    };
    const run = () => { if (seen && !still.matches && !frame) frame = requestAnimationFrame(tick); };

    // Soft shapes, so half the pixels are enough and phones stay cool.
    const resize = new ResizeObserver(() => {
      const scale = Math.min(.5, 700 / canvas.clientWidth);
      canvas.width = Math.max(1, canvas.clientWidth * scale);
      canvas.height = Math.max(1, canvas.clientHeight * scale);
      draw();
    });
    resize.observe(canvas);
    const visible = new IntersectionObserver(entries => { seen = entries.at(-1).isIntersecting; run(); });
    visible.observe(canvas);
    still.addEventListener('change', run);
  };

  document.querySelectorAll('.field').forEach(start);
}
