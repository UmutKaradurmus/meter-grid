// Dev helper: node scripts/shot.mjs <outDir> <url> [WxH[@dpr][t]] [scriptFile]
// Opens the page in the installed Chrome, runs an optional async script body with `page`, and saves screenshots.
import { mkdirSync, readFileSync } from 'node:fs';
import { launch } from './browser.mjs';

const [, , out, url, size = '1280x800', script] = process.argv;
const m = size.match(/^(\d+)x(\d+)(?:@([\d.]+))?(t)?$/);
mkdirSync(out, { recursive: true });
const browser = await launch();
try {
  const page = await browser.newPage();
  page.on('console', (e) => console.log(`[${e.type()}]`, e.text()));
  page.on('pageerror', (e) => console.log('[pageerror]', e.message));
  await page.setViewport({ width: +m[1], height: +m[2], deviceScaleFactor: +(m[3] ?? 1), hasTouch: !!m[4], isMobile: !!m[4] });
  await page.goto(url, { waitUntil: 'load' });
  const shot = (name) => page.screenshot({ path: `${out}/${name}.png` });
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  if (script) await new (Object.getPrototypeOf(async () => {}).constructor)('page', 'shot', 'wait', readFileSync(script, 'utf8'))(page, shot, wait);
  else { await wait(1500); await shot('page'); }
} finally { await browser.close(); }
