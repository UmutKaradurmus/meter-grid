// Extra checks run by scripts/test-demo.mjs: use the demo the way a visitor would.
import assert from 'node:assert/strict';

export default async ({ page, shot }) => {
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const click = async (key) => {
    await page.$eval(`[data-key="${key}"]`, (e) => e.click());
    await wait(700);
  };
  const text = (selector) => page.$eval(selector, (e) => e.textContent);
  const seek = async (index) => {
    await page.$eval('[data-key="range"]', (input, i) => {
      input.value = String(i);
      input.dispatchEvent(new Event('input', { bubbles: true }));
    }, index);
    await wait(500);
  };

  // Play moves the clock; pause holds it.
  const playing = async () => {
    const before = await text('.clock');
    await wait(900);
    return (await text('.clock')) !== before;
  };
  if (!(await playing())) await click('play');
  assert.ok(await playing(), 'the clock does not move');
  await click('play');
  assert.ok(!(await playing()), 'pause does not hold the clock');

  await seek(80);
  assert.equal(await text('.clock'), '20:15');
  await shot('evening');

  for (const story of ['theft', 'leak', 'gateway']) {
    await click(`story:${story}`);
    assert.ok((await page.$$('.panel .plot path')).length >= 1, `no chart for ${story}`);
    await shot(story);
    await click('back');
    await click('back').catch(() => {});
  }

  // A district, then a building by keyboard, then out again with Escape.
  await page.select('[data-key="district"]', '4');
  await wait(900);
  await page.focus('canvas');
  await page.keyboard.press('ArrowRight');
  await wait(600);
  assert.ok((await page.$$('.panel .plot')).length >= 1, 'no building curve');
  await shot('building');
  await page.keyboard.press('Escape');
  await page.keyboard.press('Escape');
  await wait(600);
  assert.equal(await page.$eval('[data-key="district"]', (e) => e.value), '');

  // An alarm list leads to a meter with its own readings.
  await seek(95);
  await click('group:STUCK');
  await page.$eval('details[data-type="STUCK"] .alarm', (e) => e.click());
  await wait(900);
  assert.ok((await page.$$('.panel .meter .plot')).length >= 1, 'no meter chart');
  await shot('meter');
  await click('back');
  await click('back').catch(() => {});

  for (const id of ['pipeline', 'overload', 'quality', 'books']) {
    await page.$eval(`#${id}`, (e) => e.scrollIntoView());
    await wait(300);
    await shot(id);
  }

  // The switch changes what the experiment shows: with the credit window nothing is discarded, without it something is.
  const dropped = () => page.$$eval('#overload .facts dd', (cells) => cells[4].textContent);
  assert.equal(await dropped(), '0');
  await click('credit:off');
  assert.notEqual(await dropped(), '0');

  await page.evaluate(() => scrollTo(0, 0));
};
