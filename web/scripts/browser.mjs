// Finds an installed Chrome/Chromium and launches it headless with WebGL enabled.
import { existsSync } from 'node:fs';
import puppeteer from 'puppeteer-core';

const candidates = [
  process.env.CHROME_PATH,
  'C:/Program Files/Google/Chrome/Application/chrome.exe',
  'C:/Program Files (x86)/Google/Chrome/Application/chrome.exe',
  '/usr/bin/google-chrome',
  '/usr/bin/chromium',
  '/usr/bin/chromium-browser',
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
];

export function launch() {
  const executablePath = candidates.find((p) => p && existsSync(p));
  if (!executablePath) throw new Error('Chrome not found. Set CHROME_PATH.');
  const args = ['--mute-audio', '--autoplay-policy=document-user-activation-required', '--ignore-gpu-blocklist', '--enable-unsafe-swiftshader'];
  if (process.env.CI) args.push('--no-sandbox', '--use-angle=swiftshader');
  return puppeteer.launch({ executablePath, headless: true, args });
}
