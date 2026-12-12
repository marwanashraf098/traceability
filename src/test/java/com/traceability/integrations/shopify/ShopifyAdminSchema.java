package com.traceability.integrations.shopify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * R4 fix 1 (2026-12-11) — a small, dependency-free GraphQL validator for the documents Traced sends to Shopify, against
 * a trimmed Admin API introspection snapshot ({@code src/test/resources/shopify/admin-<version>-schema.json.gz}, made by
 * {@code scripts/dev/trim_shopify_schema.mjs}). It checks what Shopify's validation refuses before running anything:
 * every selected field exists on its parent type (undefinedField), arguments exist / required ones are present, leaf vs
 * object selections, inline fragment type conditions, variable definitions (types exist, are input types, all used and
 * defined, compatible with the argument they feed), directives; and the VARIABLES a call sends (input object fields
 * exist, required ones present, enum values valid). Fragment spreads / named fragments aren't supported (Traced uses
 * none) — they are reported as errors, never skipped.
 */
final class ShopifyAdminSchema {

    private static final ObjectMapper M = new ObjectMapper();

    private final String queryType;
    private final String mutationType;
    private final Map<String, JsonNode> types = new HashMap<>();
    private final Map<String, JsonNode> directives = new HashMap<>();

    private ShopifyAdminSchema(JsonNode root) {
        this.queryType = root.path("queryType").asText();
        this.mutationType = root.path("mutationType").asText();
        for (JsonNode t : root.path("types")) types.put(t.path("name").asText(), t);
        for (JsonNode d : root.path("directives")) directives.put(d.path("name").asText(), d);
    }

    static ShopifyAdminSchema load(String version) {
        String path = "/shopify/admin-" + version + "-schema.json.gz";
        try (InputStream in = ShopifyAdminSchema.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("missing schema fixture " + path);
            return new ShopifyAdminSchema(M.readTree(new GZIPInputStream(in)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    JsonNode type(String name) { return types.get(name); }

    // ── documents ───────────────────────────────────────────────────────────────────────────────

    /** Every problem in {@code document} (empty = valid). {@code variables} may be null (only the document is checked). */
    List<String> validate(String document, JsonNode variables) {
        List<String> errors = new ArrayList<>();
        Op op;
        try {
            op = new Parser(document).operation();
        } catch (RuntimeException e) {
            errors.add("parse: " + e.getMessage());
            return errors;
        }
        String root = "mutation".equals(op.kind) ? mutationType : queryType;
        Set<String> used = new HashSet<>();
        selections(root, op.selections, op.vars, used, root, errors);
        for (Directive d : op.directives) directive(d, op.vars, used, "operation", errors);
        for (Map.Entry<String, TypeRef> v : op.vars.entrySet()) {
            String base = v.getValue().base();
            JsonNode t = types.get(base);
            if (t == null) errors.add("variable $" + v.getKey() + ": undefinedType " + base);
            else if (!List.of("INPUT_OBJECT", "SCALAR", "ENUM").contains(t.path("kind").asText())) {
                errors.add("variable $" + v.getKey() + ": " + base + " is not an input type");
            }
            if (!used.contains(v.getKey())) errors.add("variableNotUsed $" + v.getKey());
        }
        for (String u : used) if (!op.vars.containsKey(u)) errors.add("variableNotDefined $" + u);
        if (variables != null) {
            for (Map.Entry<String, TypeRef> v : op.vars.entrySet()) {
                JsonNode value = variables.get(v.getKey());
                inputValue("$" + v.getKey(), v.getValue(), value, errors);
            }
            variables.fieldNames().forEachRemaining(n -> {
                if (!op.vars.containsKey(n)) errors.add("variables: $" + n + " is not declared by the document");
            });
        }
        return errors;
    }

    private void selections(String parent, List<Selection> sels, Map<String, TypeRef> vars, Set<String> used,
                            String at, List<String> errors) {
        JsonNode pt = types.get(parent);
        for (Selection s : sels) {
            if (s.fragmentOn != null) {
                JsonNode ft = types.get(s.fragmentOn);
                if (ft == null) { errors.add(at + ": undefinedType " + s.fragmentOn); continue; }
                if (!fragmentPossible(parent, s.fragmentOn)) {
                    errors.add(at + ": fragment on " + s.fragmentOn + " can never apply to " + parent);
                }
                for (Directive d : s.directives) directive(d, vars, used, "INLINE_FRAGMENT", errors);
                selections(s.fragmentOn, s.children, vars, used, at + "..." + s.fragmentOn, errors);
                continue;
            }
            String path = at + "." + s.name;
            if ("__typename".equals(s.name)) continue;
            JsonNode field = field(pt, s.name);
            if (field == null) {
                errors.add(path + ": undefinedField " + s.name + " on " + parent);
                continue;
            }
            Map<String, JsonNode> argDefs = new LinkedHashMap<>();
            for (JsonNode a : field.path("args")) argDefs.put(a.path("name").asText(), a);
            for (Map.Entry<String, Value> a : s.args.entrySet()) {
                JsonNode def = argDefs.get(a.getKey());
                if (def == null) { errors.add(path + ": argumentNotAccepted " + a.getKey()); continue; }
                argument(path + "(" + a.getKey() + ")", TypeRef.of(def.path("type")), a.getValue(), vars, used, errors);
            }
            for (JsonNode def : argDefs.values()) {
                TypeRef t = TypeRef.of(def.path("type"));
                if (t.nonNull && def.path("defaultValue").isNull() && !s.args.containsKey(def.path("name").asText())) {
                    errors.add(path + ": missingRequiredArguments " + def.path("name").asText());
                }
            }
            for (Directive d : s.directives) directive(d, vars, used, "FIELD", errors);
            TypeRef ft = TypeRef.of(field.path("type"));
            JsonNode target = types.get(ft.base());
            String kind = target == null ? "" : target.path("kind").asText();
            boolean composite = List.of("OBJECT", "INTERFACE", "UNION").contains(kind);
            if (composite && s.children.isEmpty()) errors.add(path + ": selectionMismatch — " + ft.base() + " needs a selection");
            if (!composite && !s.children.isEmpty()) errors.add(path + ": selectionMismatch — " + ft.base() + " is a leaf");
            if (composite) selections(ft.base(), s.children, vars, used, path, errors);
        }
    }

    private JsonNode field(JsonNode type, String name) {
        if (type == null) return null;
        for (JsonNode f : type.path("fields")) if (name.equals(f.path("name").asText())) return f;
        return null;
    }

    private boolean fragmentPossible(String parent, String cond) {
        if (parent.equals(cond)) return true;
        Set<String> a = concrete(parent);
        Set<String> b = concrete(cond);
        for (String x : a) if (b.contains(x)) return true;
        return false;
    }

    private Set<String> concrete(String name) {
        JsonNode t = types.get(name);
        Set<String> out = new HashSet<>();
        if (t == null) return out;
        if (t.path("possibleTypes").isArray() && !t.path("possibleTypes").isEmpty()) {
            for (JsonNode p : t.path("possibleTypes")) out.add(p.asText());
        } else {
            out.add(name);
        }
        return out;
    }

    private void directive(Directive d, Map<String, TypeRef> vars, Set<String> used, String location, List<String> errors) {
        JsonNode def = directives.get(d.name);
        if (def == null) { errors.add("undefinedDirective @" + d.name); return; }
        Map<String, JsonNode> argDefs = new HashMap<>();
        for (JsonNode a : def.path("args")) argDefs.put(a.path("name").asText(), a);
        for (Map.Entry<String, Value> a : d.args.entrySet()) {
            JsonNode ad = argDefs.get(a.getKey());
            if (ad == null) { errors.add("@" + d.name + ": argumentNotAccepted " + a.getKey()); continue; }
            argument("@" + d.name + "(" + a.getKey() + ")", TypeRef.of(ad.path("type")), a.getValue(), vars, used, errors);
        }
    }

    private void argument(String at, TypeRef expected, Value v, Map<String, TypeRef> vars, Set<String> used,
                          List<String> errors) {
        if (v.variable != null) {
            used.add(v.variable);
            TypeRef declared = vars.get(v.variable);
            if (declared != null && !declared.compatibleWith(expected)) {
                errors.add(at + ": variableMismatch $" + v.variable + " is " + declared + ", expected " + expected);
            }
            return;
        }
        if (v.list != null) {
            TypeRef item = expected.list ? expected.ofType : expected;
            for (Value x : v.list) argument(at + "[]", item, x, vars, used, errors);
            return;
        }
        if (v.object != null) {
            JsonNode t = types.get(expected.base());
            if (t == null || !"INPUT_OBJECT".equals(t.path("kind").asText())) {
                errors.add(at + ": an object given for " + expected);
                return;
            }
            Map<String, JsonNode> fields = new HashMap<>();
            for (JsonNode f : t.path("inputFields")) fields.put(f.path("name").asText(), f);
            for (Map.Entry<String, Value> e : v.object.entrySet()) {
                JsonNode f = fields.get(e.getKey());
                if (f == null) { errors.add(at + ": " + expected.base() + " has no field " + e.getKey()); continue; }
                argument(at + "." + e.getKey(), TypeRef.of(f.path("type")), e.getValue(), vars, used, errors);
            }
            return;
        }
        if (v.enumValue != null) {
            JsonNode t = types.get(expected.base());
            if (t == null || !"ENUM".equals(t.path("kind").asText())) {
                errors.add(at + ": an enum value given for " + expected);
            } else if (!enumValues(t).contains(v.enumValue)) {
                errors.add(at + ": " + v.enumValue + " is not a " + expected.base() + " value");
            }
        }
    }

    // ── variables (the JSON a call sends) ───────────────────────────────────────────────────────

    private void inputValue(String at, TypeRef t, JsonNode value, List<String> errors) {
        if (value == null || value.isNull()) {
            if (t.nonNull) errors.add(at + ": required (" + t + ") but not sent");
            return;
        }
        if (t.list) {
            if (!value.isArray()) { inputValue(at, t.ofType, value, errors); return; }   // GraphQL list coercion
            int i = 0;
            for (JsonNode x : value) inputValue(at + "[" + i++ + "]", t.ofType, x, errors);
            return;
        }
        JsonNode type = types.get(t.base());
        if (type == null) { errors.add(at + ": undefinedType " + t.base()); return; }
        switch (type.path("kind").asText()) {
            case "INPUT_OBJECT" -> {
                if (!value.isObject()) { errors.add(at + ": " + t.base() + " needs an object"); return; }
                Map<String, JsonNode> fields = new LinkedHashMap<>();
                for (JsonNode f : type.path("inputFields")) fields.put(f.path("name").asText(), f);
                value.fieldNames().forEachRemaining(n -> {
                    if (!fields.containsKey(n)) errors.add(at + ": " + t.base() + " has no field " + n);
                });
                for (JsonNode f : fields.values()) {
                    String n = f.path("name").asText();
                    TypeRef ft = TypeRef.of(f.path("type"));
                    if (value.has(n)) inputValue(at + "." + n, ft, value.get(n), errors);
                    else if (ft.nonNull && f.path("defaultValue").isNull()) errors.add(at + ": " + t.base() + "." + n + " is required");
                }
            }
            case "ENUM" -> {
                if (!value.isTextual() || !enumValues(type).contains(value.asText())) {
                    errors.add(at + ": " + value + " is not a " + t.base() + " value");
                }
            }
            case "SCALAR" -> {
                if (value.isObject() || value.isArray()) {
                    // JSON-typed scalars accept anything; every other scalar needs a plain value
                    if (!List.of("JSON").contains(t.base())) errors.add(at + ": " + t.base() + " needs a plain value");
                } else if ("Boolean".equals(t.base()) && !value.isBoolean()) {
                    errors.add(at + ": Boolean needs true / false");
                } else if ("Int".equals(t.base()) && !value.isIntegralNumber()) {
                    errors.add(at + ": Int needs a whole number");
                }
            }
            default -> errors.add(at + ": " + t.base() + " is not an input type");
        }
    }

    private static Set<String> enumValues(JsonNode t) {
        Set<String> out = new HashSet<>();
        for (JsonNode e : t.path("enumValues")) out.add(e.asText());
        return out;
    }

    // ── type references ─────────────────────────────────────────────────────────────────────────

    static final class TypeRef {
        final boolean nonNull;
        final boolean list;
        final String name;      // set for a named type
        final TypeRef ofType;   // set for a list

        TypeRef(boolean nonNull, boolean list, String name, TypeRef ofType) {
            this.nonNull = nonNull; this.list = list; this.name = name; this.ofType = ofType;
        }

        static TypeRef of(JsonNode t) {
            if ("NON_NULL".equals(t.path("kind").asText())) {
                TypeRef inner = of(t.path("ofType"));
                return new TypeRef(true, inner.list, inner.name, inner.ofType);
            }
            if ("LIST".equals(t.path("kind").asText())) return new TypeRef(false, true, null, of(t.path("ofType")));
            return new TypeRef(false, false, t.path("name").asText(), null);
        }

        String base() { return list ? ofType.base() : name; }

        /** A variable of this type may feed a position of {@code expected}: same shape, non-null may feed nullable. */
        boolean compatibleWith(TypeRef expected) {
            if (expected.nonNull && !nonNull) return false;
            if (list != expected.list) return false;
            return list ? ofType.compatibleWith(expected.ofType) : name.equals(expected.name);
        }

        @Override public String toString() {
            return (list ? "[" + ofType + "]" : name) + (nonNull ? "!" : "");
        }
    }

    // ── a minimal parser (one operation, fields, inline fragments, arguments, directives) ───────

    record Op(String kind, Map<String, TypeRef> vars, List<Directive> directives, List<Selection> selections) {}

    record Directive(String name, Map<String, Value> args) {}

    static final class Selection {
        String name;
        String fragmentOn;
        Map<String, Value> args = new LinkedHashMap<>();
        List<Directive> directives = new ArrayList<>();
        List<Selection> children = new ArrayList<>();
    }

    static final class Value {
        String variable;
        String enumValue;
        List<Value> list;
        Map<String, Value> object;
    }

    private static final class Parser {
        private final List<String> tokens = new ArrayList<>();
        private int pos;

        Parser(String src) {
            int i = 0;
            while (i < src.length()) {
                char c = src.charAt(i);
                if (Character.isWhitespace(c) || c == ',') { i++; continue; }
                if (c == '#') { while (i < src.length() && src.charAt(i) != '\n') i++; continue; }
                if (src.startsWith("...", i)) { tokens.add("..."); i += 3; continue; }
                if ("!$():=@[]{}|".indexOf(c) >= 0) { tokens.add(String.valueOf(c)); i++; continue; }
                if (c == '"') {
                    int j = i + 1;
                    while (j < src.length() && src.charAt(j) != '"') j += src.charAt(j) == '\\' ? 2 : 1;
                    tokens.add("\"" + src.substring(i + 1, Math.min(j, src.length())));
                    i = j + 1;
                    continue;
                }
                if (Character.isLetterOrDigit(c) || c == '_' || c == '-') {
                    int j = i;
                    while (j < src.length() && (Character.isLetterOrDigit(src.charAt(j)) || "_.-+".indexOf(src.charAt(j)) >= 0)) j++;
                    tokens.add(src.substring(i, j));
                    i = j;
                    continue;
                }
                throw new IllegalArgumentException("unexpected character '" + c + "'");
            }
        }

        private String peek() { return pos < tokens.size() ? tokens.get(pos) : null; }

        private String next() {
            if (pos >= tokens.size()) throw new IllegalArgumentException("unexpected end of document");
            return tokens.get(pos++);
        }

        private void expect(String t) {
            String n = next();
            if (!t.equals(n)) throw new IllegalArgumentException("expected '" + t + "' but found '" + n + "'");
        }

        Op operation() {
            String kind = "query";
            Map<String, TypeRef> vars = new LinkedHashMap<>();
            List<Directive> directives = new ArrayList<>();
            if (!"{".equals(peek())) {
                kind = next();
                if (!kind.equals("query") && !kind.equals("mutation")) throw new IllegalArgumentException("unsupported operation " + kind);
                if (peek() != null && !"(".equals(peek()) && !"{".equals(peek()) && !"@".equals(peek())) next();   // name
                if ("(".equals(peek())) {
                    next();
                    while (!")".equals(peek())) {
                        expect("$");
                        String name = next();
                        expect(":");
                        vars.put(name, type());
                        if ("=".equals(peek())) { next(); value(); }
                    }
                    next();
                }
                directives = directives();
            }
            List<Selection> sels = selectionSet();
            if (peek() != null) throw new IllegalArgumentException("only one operation per document (found '" + peek() + "')");
            return new Op(kind, vars, directives, sels);
        }

        private TypeRef type() {
            TypeRef t;
            if ("[".equals(peek())) {
                next();
                TypeRef inner = type();
                expect("]");
                t = new TypeRef(false, true, null, inner);
            } else {
                t = new TypeRef(false, false, next(), null);
            }
            if ("!".equals(peek())) { next(); t = new TypeRef(true, t.list, t.name, t.ofType); }
            return t;
        }

        private List<Selection> selectionSet() {
            expect("{");
            List<Selection> out = new ArrayList<>();
            while (!"}".equals(peek())) out.add(selection());
            next();
            return out;
        }

        private Selection selection() {
            Selection s = new Selection();
            if ("...".equals(peek())) {
                next();
                if (!"on".equals(peek())) throw new IllegalArgumentException("fragment spreads aren't supported");
                next();
                s.fragmentOn = next();
                s.directives = directives();
                s.children = selectionSet();
                return s;
            }
            String first = next();
            if (":".equals(peek())) { next(); s.name = next(); } else s.name = first;
            if ("(".equals(peek())) s.args = arguments();
            s.directives = directives();
            if ("{".equals(peek())) s.children = selectionSet();
            return s;
        }

        private Map<String, Value> arguments() {
            expect("(");
            Map<String, Value> out = new LinkedHashMap<>();
            while (!")".equals(peek())) {
                String name = next();
                expect(":");
                out.put(name, value());
            }
            next();
            return out;
        }

        private List<Directive> directives() {
            List<Directive> out = new ArrayList<>();
            while ("@".equals(peek())) {
                next();
                String name = next();
                out.add(new Directive(name, "(".equals(peek()) ? arguments() : Map.of()));
            }
            return out;
        }

        private Value value() {
            Value v = new Value();
            String t = next();
            switch (t) {
                case "$" -> v.variable = next();
                case "[" -> {
                    v.list = new ArrayList<>();
                    while (!"]".equals(peek())) v.list.add(value());
                    next();
                }
                case "{" -> {
                    v.object = new LinkedHashMap<>();
                    while (!"}".equals(peek())) {
                        String k = next();
                        expect(":");
                        v.object.put(k, value());
                    }
                    next();
                }
                default -> {
                    boolean literal = t.startsWith("\"") || t.equals("true") || t.equals("false") || t.equals("null")
                        || Character.isDigit(t.charAt(0)) || t.charAt(0) == '-';
                    if (!literal) v.enumValue = t;
                }
            }
            return v;
        }
    }
}
