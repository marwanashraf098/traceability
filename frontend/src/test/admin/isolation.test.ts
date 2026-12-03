import { describe, expect, test } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

// Super admin A1b — the admin panel is its own bundle. Nothing outside src/admin may import from it (so the merchant
// app never ships admin code), and src/admin imports nothing from the merchant app (so admin code never pulls in the
// merchant auth, api client or shell). Revert check: an `import '../admin/api'` added to src/App.tsx → m1 red.
const SRC = path.resolve(__dirname, '../..')
const ADMIN = path.join(SRC, 'admin')
const IMPORT = /(?:import|export)\s[^'"]*?from\s*['"]([^'"]+)['"]|import\s*\(\s*['"]([^'"]+)['"]\s*\)|import\s+['"]([^'"]+)['"]/g

function files(dir: string): string[] {
  return fs.readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
    const p = path.join(dir, e.name)
    if (e.isDirectory()) return e.name === 'node_modules' ? [] : files(p)
    return /\.(ts|tsx|js|jsx|css)$/.test(e.name) ? [p] : []
  })
}

function imports(file: string): string[] {
  const text = fs.readFileSync(file, 'utf8')
  const out: string[] = []
  for (const m of text.matchAll(IMPORT)) out.push(m[1] ?? m[2] ?? m[3])
  return out
}

function resolves(file: string, spec: string): string | null {
  if (!spec.startsWith('.')) return null
  return path.resolve(path.dirname(file), spec)
}

const inside = (p: string) => p === ADMIN || p.startsWith(ADMIN + path.sep)
// The admin tests themselves live in src/test/admin and import the code under test.
const ADMIN_TESTS = path.join(SRC, 'test', 'admin')

describe('admin bundle isolation', () => {
  test('m1 nothing outside src/admin imports from it', () => {
    const offenders: string[] = []
    for (const f of files(SRC)) {
      if (inside(f) || f.startsWith(ADMIN_TESTS + path.sep)) continue
      for (const spec of imports(f)) {
        const target = resolves(f, spec)
        if ((target && inside(target)) || /(^|\/)admin\/(api|auth|shell|webauthn|AdminApp|main)/.test(spec)) {
          offenders.push(`${path.relative(SRC, f)} → ${spec}`)
        }
      }
    }
    expect(offenders).toEqual([])
  })

  test('m2 src/admin imports only itself, react and react-dom', () => {
    const offenders: string[] = []
    for (const f of files(ADMIN)) {
      for (const spec of imports(f)) {
        const target = resolves(f, spec)
        if (target ? !inside(target) : !/^react(-dom)?(\/|$)/.test(spec)) {
          offenders.push(`${path.relative(SRC, f)} → ${spec}`)
        }
      }
    }
    expect(offenders).toEqual([])
  })

  test('m3 the merchant build never takes admin.html; the admin build only takes it', () => {
    const merchant = fs.readFileSync(path.join(SRC, '..', 'vite.config.ts'), 'utf8')
    const admin = fs.readFileSync(path.join(SRC, '..', 'vite.admin.config.ts'), 'utf8')
    expect(merchant).not.toContain('admin.html')
    expect(admin).toContain("input: { admin: resolve(__dirname, 'admin.html') }")
    expect(admin).toContain("outDir: '../src/main/resources/admin-static'")
    expect(admin).not.toContain("resources/static'")
  })
})
