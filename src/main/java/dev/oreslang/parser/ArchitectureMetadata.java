package dev.oreslang.parser;

import java.util.*;
import static dev.oreslang.parser.Token.Type.*;

/** Restricted metadata-only declaration parser; never returns complete extraction. */
public final class ArchitectureMetadata {
    // Conservative metadata-only name profile shared with JavaScript and Rust.
    private static final Set<String> RESERVED_PREVIEW_NAMES = Set.of("abstract","actor","arr","as","async","await","block","break","catch","cb","class","conforms","const","continue","contract","cpu","def","default","defer","define","do","done","elif","else","elseif","end","eq","export","extends","false","fi","finally","fnc","for","from","generator","gpu","guard","if","ifnot","impl","implements","import","interface","is","isoactor","let","loop","match","matches","module","mut","namespace","nb","neq","new","nlex","null","obj","of","over","panic","private","pub","quantum","raise","readch","recover","return","routine","rt","select","self","shared","spawn","static","stop","struct","super","susp","suspends","switch","then","throw","trait","trap","true","try","type","typeof","types","unless","unsafe","untrusted","val","void","while","writech","yield");
    private ArchitectureMetadata() {}
    public static String canonicalTokens(List<Token> tokens) {
        if (tokens == null || tokens.size() < 2 || tokens.size() > 8192 ||
                tokens.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("E_ARCH_METADATA: token budget");
        return new Cursor(List.copyOf(tokens)).parse();
    }
    private static String q(String s) { return "\"" + s + "\""; }
    private static String array(Collection<String> xs) { return "[" + String.join(",", xs) + "]"; }
    private record Edge(String from, String to, String kind) {
        String json() { return "{\"from\":" + q(from) + ",\"to\":" + q(to) + ",\"kind\":" + q(kind) + "}"; }
    }
    private record Claim(String kind, String from, String to, String via) {
        String json() { return "{\"kind\":" + q(kind) + ",\"from\":" + q(from) + ",\"to\":" + q(to) +
                (via == null ? "" : ",\"via\":" + q(via)) + "}"; }
    }
    private static final class Cursor {
        final List<Token> tokens;
        int i;
        Cursor(List<Token> tokens) { this.tokens = tokens; }
        IllegalArgumentException fail(String message) { return new IllegalArgumentException("E_ARCH_METADATA: " + message); }
        boolean at(Token.Type type) { return i < tokens.size() && tokens.get(i).type() == type; }
        boolean word(String w) { return at(IDENT) && w.equals(tokens.get(i).lexeme()); }
        void eat(Token.Type type) { if (!at(type)) throw fail("expected " + type); i++; }
        void eatWord(String w) { if (!word(w)) throw fail("expected " + w); i++; }
        String name() {
            if (!at(IDENT)) throw fail("expected simple name");
            String n = tokens.get(i++).lexeme();
            if (n == null || !n.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") ||
                    RESERVED_PREVIEW_NAMES.contains(n)) throw fail("invalid simple name");
            return n;
        }
        String architectureBody() {
            var components = new TreeMap<String,String>();
            var edges = new ArrayList<Edge>();
            var unique = new HashSet<Edge>();
            var claims = new ArrayList<Claim>();
            while (!at(END)) {
                if (components.size() + edges.size() + claims.size() >= 1024) throw fail("item budget");
                if (word("component")) {
                    eatWord("component"); String n = name(); eat(COLON); String type = name(); eat(SEMICOLON);
                    if (components.putIfAbsent(n, type) != null) throw fail("duplicate component");
                } else if (word("dependency")) {
                    eatWord("dependency"); String from = name(); eat(ARROW); String to = name();
                    eat(COLON); String kind = name(); eat(SEMICOLON);
                    if (!Set.of("build","communication","startup").contains(kind)) throw fail("unsupported edge");
                    Edge e = new Edge(from,to,kind);
                    if (!unique.add(e)) throw fail("duplicate dependency");
                    edges.add(e);
                } else if (word("require") || word("forbid")) {
                    boolean required = word("require"); i++;
                    String from = name(); eatWord("reaches"); String to = name();
                    String via = null;
                    if (word("only_through")) {
                        if (!required) throw fail("unsupported claim");
                        eatWord("only_through"); via = name();
                    }
                    eat(SEMICOLON);
                    claims.add(new Claim(via != null ? "only_through" : required ? "require_path" : "forbid_path",from,to,via));
                } else throw fail("unsupported architecture item");
            }
            for (Edge e : edges) if (!components.containsKey(e.from) || !components.containsKey(e.to))
                throw fail("unresolved dependency endpoint");
            for (Claim c : claims) if (!components.containsKey(c.from) || !components.containsKey(c.to) ||
                    c.from.equals(c.to) || (c.via != null && (!components.containsKey(c.via) ||
                    c.via.equals(c.from) || c.via.equals(c.to)))) throw fail("invalid claim endpoints");
            edges.sort(Comparator.comparing(Edge::from).thenComparing(Edge::to).thenComparing(Edge::kind));
            var cs = components.entrySet().stream().map(e -> "{\"name\":" + q(e.getKey()) + ",\"type\":" + q(e.getValue()) + "}").toList();
            var es = edges.stream().map(Edge::json).toList();
            var ps = claims.stream().map(Claim::json).sorted().toList();
            return ",\"components\":" + array(cs) + ",\"edges\":" + array(es) + ",\"claims\":" + array(ps);
        }
        String parse() {
            var declarations = new TreeMap<String,String>();
            var kinds = new HashMap<String,String>();
            var references = new ArrayList<String>();
            while (!at(EOF)) {
                if (declarations.size() >= 128) throw fail("declaration budget");
                eat(DEFINE); boolean exported = at(PUB); if (exported) eat(PUB);
                String kind = name(); if (kind.equals("arch")) kind = "architecture";
                if (!Set.of("architecture","topic","deployment").contains(kind)) throw fail("unsupported declaration");
                String n = name(); if (kinds.putIfAbsent(n,kind) != null) throw fail("duplicate declaration");
                eat(AS);
                String body;
                if (kind.equals("topic")) { eatWord("payload"); eat(COLON); body = ",\"payload\":" + q(name()); eat(SEMICOLON); }
                else if (kind.equals("deployment")) {
                    eatWord("architecture"); eat(COLON); String target = name(); references.add(target);
                    body = ",\"architecture\":" + q(target); eat(SEMICOLON);
                } else body = architectureBody();
                eat(END);
                declarations.put(n,"{\"kind\":" + q(kind) + ",\"name\":" + q(n) + ",\"pub\":" + exported + body + "}");
            }
            eat(EOF);
            if (i != tokens.size() || declarations.isEmpty()) throw fail("trailing or missing declaration");
            for (String r : references) if (!"architecture".equals(kinds.get(r))) throw fail("unresolved architecture");
            return "{\"version\":1,\"complete\":false,\"declarations\":" + array(declarations.values()) + "}";
        }
    }
}
