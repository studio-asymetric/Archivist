// Makes the phone's pictures for the website: run "python3 -m http.server 8123" in the repository's root, then "node website-source/render.js".
// screen-1.webp and screen-2.webp come from screens.html, phone.webp is the 3D phone standing still, share.jpg and share-sk.jpg come from share.html.
const { chromium } = require('playwright');
const fs = require('fs'), path = require('path');
const out = path.join(__dirname, '../website');

(async () => {
  const browser = await chromium.launch({ args: ['--use-gl=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const save = async (page, name, url) => {
    const data = await page.evaluate(async url => {
      const image = new Image();
      image.src = url;
      await image.decode();
      const c = document.createElement('canvas');
      c.width = image.width;
      c.height = image.height;
      c.getContext('2d').drawImage(image, 0, 0);
      return c.toDataURL('image/webp', .9);
    }, url);
    fs.writeFileSync(path.join(out, name), Buffer.from(data.split(',')[1], 'base64'));
  };
  const page = await browser.newPage({ viewport: { width: 800, height: 800 }, deviceScaleFactor: 3, reducedMotion: 'reduce' });
  await page.goto('http://localhost:8123/website-source/screens.html');
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(1000);
  const screens = await page.$$('.screen');
  console.log('CARD in phone.js should be', await page.evaluate(() => {
    const s = document.querySelector('.screen').getBoundingClientRect(), c = document.querySelector('.working .field').getBoundingClientRect();
    return { x: c.x - s.x, y: c.y - s.y, w: c.width, h: c.height };
  }));
  for (const [i, s] of screens.entries()) await save(page, `screen-${i + 1}.webp`, 'data:image/png;base64,' + (await s.screenshot()).toString('base64'));
  const still = await page.evaluate(async () => {
    const { createPhone } = await import('/website/phone.js');
    const canvas = document.createElement('canvas'), phone = await createPhone(canvas);
    phone.resize(750, 900);
    phone.draw(0, { x: 0, y: 0, scroll: 0 });
    return canvas.toDataURL();
  });
  await save(page, 'phone.webp', still);
  const share = await browser.newPage({ viewport: { width: 1200, height: 630 }, deviceScaleFactor: 2, reducedMotion: 'reduce' });
  await share.goto('http://localhost:8123/website-source/share.html');
  await share.evaluate(() => document.fonts.ready);
  await share.waitForTimeout(1000);
  await share.screenshot({ path: path.join(out, 'share.jpg'), quality: 86 });
  await share.evaluate(() => { document.querySelector('h1').innerHTML = 'Videá<br>sa zmenšia,<br>kým spíš'; });
  await share.screenshot({ path: path.join(out, 'share-sk.jpg'), quality: 86 });
  await browser.close();
})();
