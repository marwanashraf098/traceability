// Trims a Shopify Admin GraphQL introspection result to what ShopifyR4GraphQLSchemaTest needs (type kinds, fields +
// args + types, input fields, enum values, possible types / interfaces, directives) and writes it gzipped.
// Source used for 2026-04 (2026-12-11): the Shopify AI Toolkit's bundled assets/admin_2026-04.json.br.
//   node scripts/dev/trim_shopify_schema.mjs <introspection.json | .json.br> src/test/resources/shopify/admin-2026-04-schema.json.gz
import fs from 'node:fs';
import zlib from 'node:zlib';
const [, , src, dst] = process.argv;
let raw = fs.readFileSync(src);
if (src.endsWith('.br')) raw = zlib.brotliDecompressSync(raw);
const s = JSON.parse(raw).data.__schema;
const ref = (t) => t && ({ kind: t.kind, name: t.name ?? null, ofType: ref(t.ofType) ?? null });
const arg = (a) => ({ name: a.name, type: ref(a.type), defaultValue: a.defaultValue ?? null });
const out = {
  queryType: s.queryType?.name ?? null,
  mutationType: s.mutationType?.name ?? null,
  types: s.types.map((t) => ({
    kind: t.kind, name: t.name,
    fields: t.fields ? t.fields.map((f) => ({ name: f.name, args: (f.args ?? []).map(arg), type: ref(f.type) })) : null,
    inputFields: t.inputFields ? t.inputFields.map(arg) : null,
    enumValues: t.enumValues ? t.enumValues.map((e) => e.name) : null,
    possibleTypes: t.possibleTypes ? t.possibleTypes.map((p) => p.name) : null,
    interfaces: t.interfaces ? t.interfaces.map((p) => p.name) : null,
  })),
  directives: (s.directives ?? []).map((d) => ({ name: d.name, locations: d.locations, args: (d.args ?? []).map(arg) })),
};
fs.writeFileSync(dst, zlib.gzipSync(Buffer.from(JSON.stringify(out)), { level: 9 }));
console.log(`types=${out.types.length} directives=${out.directives.length} bytes=${fs.statSync(dst).size}`);
