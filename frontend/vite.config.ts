import { defineConfig } from 'vitest/config'
import react from '@vitejs/plugin-react'
import { resolve } from 'path'

// Tests run in Cairo time whatever the machine's zone: several snapshots (pickPlaces, putAwayLists) render
// times through the local zone. Set here, before Vitest forks its workers, so every worker inherits it. The
// browser suite (vitest.browser.config.ts) runs in a real browser and isn't affected.
if (process.env.VITEST) process.env.TZ = 'Africa/Cairo'

export default defineConfig({
  plugins: [react()],
  build: {
    // Maven frontend-maven-plugin runs `npm run build` from the frontend/
    // directory; output lands directly in Spring's static resource path.
    outDir: '../src/main/resources/static',
    emptyOutDir: true,
    rollupOptions: {
      // Three separate entry points: standalone SPA (index.html), the
      // embedded Shopify App Bridge shell (embedded.html), and the public
      // customer returns portal (portal.html, served on returns.tracedtech.com).
      // App Bridge + Polaris are only in the embedded bundle — NOT in the
      // standalone bundle. The portal imports only src/portal/** plus fonts and
      // libraries — never the app's api client, i18n.ts, shell or router.
      // Vite tree-shakes and code-splits automatically.
      input: {
        main:     resolve(__dirname, 'index.html'),
        embedded: resolve(__dirname, 'embedded.html'),
        portal:   resolve(__dirname, 'portal.html'),
      },
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/api': 'http://localhost:8080',
    },
    fs: {
      allow: ['..'],
    },
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.ts'],
    // Explicit vitest imports in each test file — no globals:true needed.
    include: ['src/test/**/*.test.{ts,tsx}'],
  },
})
