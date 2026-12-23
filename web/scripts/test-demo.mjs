// Opens dist-demo/ under the same rules as the portfolio page (no network, strict CSP) in three sizes and both languages.
// A demo sets document.documentElement.dataset.ready = "true" once it has drawn. test/demo.mjs may export extra steps: async ({ page, name }) => {}.
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { extname, join, normalize } from 'node:path';
import { launch } from './browser.mjs';

const root = 'dist-demo';
const types = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.jpg': 'image/jpeg', '.png': 'image/png', '.json': 'application/json', '.woff2': 'font/woff2' };
const csp = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'self'";
const server = createServer((req, res) => {
  const file = normalize(join(root, new URL(req.url, 'http://x').pathname.replace(/\/$/, '/index.html')));
  if (!file.startsWith(root) || !existsSync(file)) { res.writeHead(404).end(); return; }
  res.writeHead(200, { 'Content-Type': types[extname(file)] ?? 'application/octet-stream', 'Content-Security-Policy': csp }).end(readFileSync(file));
}).listen(0, '127.0.0.1');
await new Promise((r) => server.once('listening', r));
const extra = existsSync('test/demo.mjs') ? (await import('../test/demo.mjs')).default : async () => {};
mkdirSync('test-artifacts', { recursive: true });
const browser = await launch();
let failed = 0;
for (const [name, lang, viewport] of [
  ['desktop', 'en', { width: 1280, height: 800 }],
  ['laptop', 'tr', { width: 1080, height: 640 }],
  ['phone', 'tr', { width: 390, height: 780, deviceScaleFactor: 2, isMobile: true, hasTouch: true }],
]) {
  const page = await browser.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error') errors.push(m.text()); });
  page.on('response', (r) => { if (r.status() >= 400 && !r.url().endsWith('/favicon.ico')) errors.push(`${r.status()} ${r.url()}`); });
  try {
    await page.setViewport(viewport);
    await page.goto(`http://127.0.0.1:${server.address().port}/?lang=${lang}`, { waitUntil: 'load' });
    await page.waitForFunction(() => document.documentElement.dataset.ready === 'true', { timeout: 10_000 });
    assert.equal(await page.$eval('html', (h) => h.lang), lang);
    await new Promise((r) => setTimeout(r, 800));
    await page.screenshot({ path: `test-artifacts/${name}.png` });
    await extra({ page, name, shot: (s) => page.screenshot({ path: `test-artifacts/${name}-${s}.png` }) });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'wider than the screen');
    const small = await page.evaluate(() => [...document.querySelectorAll('button,a,[role=button]')].filter((b) => b.offsetParent && matchMedia('(pointer: coarse)').matches)
      .map((b) => [b.textContent.trim().slice(0, 30), b.getBoundingClientRect()]).filter(([, r]) => r.height < 40).map(([t, r]) => `${t} ${Math.round(r.height)}px`));
    assert.deepEqual(small, [], 'touch targets too small');
    assert.deepEqual(errors, []);
    console.log(`PASS ${name}`);
  } catch (error) { failed++; console.error(`FAIL ${name}: ${error.message}\n${errors.join('\n')}`); }
  await page.close();
}
await browser.close();
server.close();
process.exitCode = failed ? 1 : 0;
