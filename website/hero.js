// Swaps the still phone for the 3D one. Skipped with reduced motion or data saver, and without WebGL the picture simply stays.
const stage = document.querySelector('.stage');
const still = matchMedia('(prefers-reduced-motion: reduce)');

const start = async () => {
  const { createPhone } = await import('./phone.js');
  const canvas = document.createElement('canvas');
  canvas.setAttribute('aria-hidden', 'true');
  const phone = await createPhone(canvas);
  stage.append(canvas);

  const aim = { x: 0, y: 0 }, now = { x: 0, y: 0, scroll: 0 };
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
    phone.draw(time, now);
    run();
  };
  const run = () => { if (seen && !still.matches && !frame) frame = requestAnimationFrame(tick); };

  if (matchMedia('(hover: hover)').matches) addEventListener('pointermove', e => {
    aim.x = e.clientX / innerWidth * 2 - 1;
    aim.y = e.clientY / innerHeight * 2 - 1;
  }, { passive: true });
  new ResizeObserver(() => { phone.resize(stage.clientWidth, stage.clientHeight); phone.draw(time, now); }).observe(stage);
  new IntersectionObserver(entries => { seen = entries.at(-1).isIntersecting; run(); }).observe(stage);
  still.addEventListener('change', run);
  canvas.addEventListener('webglcontextlost', () => { seen = false; stage.classList.remove('on'); });

  phone.resize(stage.clientWidth, stage.clientHeight);
  phone.draw(0, now);
  requestAnimationFrame(() => stage.classList.add('on'));
};

if (!still.matches && !navigator.connection?.saveData) start().catch(() => {});
