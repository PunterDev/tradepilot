import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { rewrites } from "./vercel.json";

// Mirror the host's exact prerender rewrites before Vite's SPA fallback.
const pages = new Map(rewrites.filter(rule => rule.destination.endsWith("/index.html"))
  .map(rule => [rule.source, rule.destination]));

export default defineConfig({
  plugins: [react(), tailwindcss(), {
    name: "preview-public-pages",
    configurePreviewServer(server) {
      server.middlewares.use((request, _response, next) => {
        const url = request.url ?? "/";
        const path = url.split("?")[0];
        const destination = pages.get(path);
        if (destination) request.url = destination + url.slice(path.length);
        next();
      });
    },
  }],
  // A Playwright server must serve one revision. Filesystem notifications (including
  // metadata-only sync events) must not hot-reload an in-progress browser journey.
  server: process.env.E2E_FRONTEND_PORT ? { watch: null, hmr: false } : undefined,
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
    include: ["src/**/*.test.{ts,tsx}"],
    css: true,
  },
});
