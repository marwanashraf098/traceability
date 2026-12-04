import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { resolve } from 'path'

// Super admin A1b — the admin panel's OWN build. Entry admin.html → src/admin/** only (nothing outside src/admin may
// import from it — src/test/admin/isolation.test.ts). Output goes to src/main/resources/admin-static/, NOT static/:
// Spring's default resource handler never serves it; AdminAssetController serves /admin.html and /admin-assets/* only
// on ADMIN_HOST (admin.tracedtech.com).
export default defineConfig({
  plugins: [react()],
  base: '/',
  build: {
    outDir: '../src/main/resources/admin-static',
    emptyOutDir: true,
    // Flat: every bundle is /admin-assets/<name>-<hash>.<ext> (AdminAssetController serves one level only).
    assetsDir: 'admin-assets',
    // Strict CSP on the admin host (script-src / style-src 'self'): no inlined data: scripts.
    assetsInlineLimit: 0,
    rollupOptions: {
      input: { admin: resolve(__dirname, 'admin.html') },
    },
  },
  server: {
    port: 5174,
    proxy: { '/admin-api': 'http://localhost:8080' },
  },
})
