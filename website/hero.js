// Swaps the still phone for the 3D one. Skipped with reduced motion or data saver, and without WebGL the picture simply stays.
const stage = document.querySelector('.stage');
const still = matchMedia('(prefers-reduced-motion: reduce)');

const start = async () => {
  const [{ createPhone }, { createFlow, ballsAt }] = await Promise.all([import('./phone.js?v=2'), import('./flow.js')]);
  const canvas = document.createElement('canvas');
  canvas.setAttribute('aria-hidden', 'true');
  const phone = await createPhone(canvas);
  stage.append(canvas);
  const hero = stage.closest('.hero'), back = document.createElement('canvas');
  back.className = 'flow';
  back.setAttribute('aria-hidden', 'true');
  const flow = createFlow(back);
  if (flow) hero.append(back);
  const count = () => !flow ? 0 : innerWidth > 820 ? 4 : 3;

  const aim = { x: 0, y: 0 }, now = { x: 0, y: 0, scroll: 0 };
  const draw = () => {
    phone.draw(time, now, ballsAt(time, count()));
    flow?.draw(time, count());
  };
  const resize = () => {
    phone.resize(stage.clientWidth, stage.clientHeight);
    flow?.resize(hero.getBoundingClientRect(), stage.getBoundingClientRect());
    draw();
  };
  let time = 0, last = 0, seen = true, frame = 0;

  const tick = stamp => {
    frame = 0;
    const step = Math.min(stamp - last, 60) / 1000;
    last = stamp;
    time += step;
    const ease = 1 - Math.exp(-step * 3.5);
    now.x += (aim.x - now.x) * ease;
    now.y += (aim.y - now.y) * ease;
    now.scroll += (Math.min(1, scrollY / innerHeight) - now.scroll) * ease;
    draw();
    run();
  };
  const run = () => { if (seen && !still.matches && !frame) frame = requestAnimationFrame(tick); };

  if (matchMedia('(hover: hover)').matches) addEventListener('pointermove', e => {
    aim.x = e.clientX / innerWidth * 2 - 1;
    aim.y = e.clientY / innerHeight * 2 - 1;
  }, { passive: true });
  const sizes = new ResizeObserver(resize);
  sizes.observe(stage);
  sizes.observe(hero);
  new IntersectionObserver(entries => { seen = entries.at(-1).isIntersecting; run(); }).observe(stage);
  still.addEventListener('change', run);
  canvas.addEventListener('webglcontextlost', () => { seen = false; stage.classList.remove('on'); hero.classList.remove('moving'); });

  resize();
  requestAnimationFrame(() => { stage.classList.add('on'); hero.classList.add('moving'); });
};

if (!still.matches && !navigator.connection?.saveData) start().catch(() => {});
