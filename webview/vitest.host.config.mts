import { fileURLToPath } from 'node:url';
import solid from '@solidjs/vite-plugin';
import { defineConfig } from 'vitest/config';

export default defineConfig({
  resolve: {
    conditions: ['browser'],
    // Node otherwise selects Solid's inert server entry for external packages.
    // Host contracts also exercise the browser's reactive stores without a DOM.
    alias: [{
      find: /^solid-js$/,
      replacement: fileURLToPath(new URL('./node_modules/solid-js/dist/solid.dev.js', import.meta.url)),
    }],
  },
  test: {
    projects: [
      { extends: true, test: { name: 'host', include: ['src/*.test.ts'], environment: 'node' } },
      { extends: true, plugins: [solid()], test: { name: 'ui', include: ['src/*.test.tsx'], environment: 'jsdom' } },
    ],
  },
});
