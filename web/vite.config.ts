import { defineConfig } from 'vitest/config';

/** `npm run build` → served by Spring Boot; `npm run build:demo` → a static page that plays recordings, no backend. */
export default defineConfig(({ mode }) => ({
  base: './',
  define: { __DEMO__: JSON.stringify(mode === 'demo') },
  build: { target: 'es2022', outDir: mode === 'demo' ? 'dist-demo' : 'dist', modulePreload: { polyfill: false }, chunkSizeWarningLimit: 1500 },
  server: { proxy: { '/api': `http://localhost:${process.env.API_PORT ?? 8405}` } },
  test: { include: ['test/**/*.test.ts'], environment: 'node', passWithNoTests: true },
}));
