package dev.oreslang.parser;

import java.util.*;
import static dev.oreslang.parser.Token.Type.*;

/** Proposed private scalar-record metadata profile; not executable admission. */
public final class SchemaBody {
    private SchemaBody() { }
    public record Identity(String id, String name) { }
    private record Field(String id, String name, String type, boolean required, boolean nullable) { }
    private static final Set<String> RESERVED = Set.of("define", "pub", "schema", "as", "end", "extends", "implements", "conforms", "contract", "class", "struct", "actor", "interface", "trait", "optional", "nullable", "i64", "bool", "string", "bytes");
    private static IllegalArgumentException fail(String message) { return new IllegalArgumentException("E_SCHEMA_BODY: " + message); }
    private static String id(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9_]{0,63}")) throw fail("invalid identifier");
        return value;
    }
    private static String name(String value) {
        if (RESERVED.contains(id(value)) || dev.oreslang.types.PrimitiveSpelling.isTypeName(value)) throw fail("reserved name");
        return value;
    }
    public static String canonicalTokens(List<Token> input, String objectId, String objectName, List<Identity> identities) {
        if (input == null || input.size() < 6 || input.size() > 2048 || identities == null || identities.size() > 256) throw fail("budget");
        var tokens = List.copyOf(input);
        int stop = 0;
        while (stop < tokens.size() && tokens.get(stop).type() != AS) stop++;
        if (stop == tokens.size()) throw fail("missing as");
        var headerTokens = new ArrayList<>(tokens.subList(0, stop + 1));
        headerTokens.add(new Token(EOF, "", 1, 1));
        var header = SchemaHeader.parseTokens(headerTokens);
        if (header.exported() || header.base() != null || !header.interfaces().isEmpty() || !header.contracts().isEmpty()) throw fail("unsupported obligations or visibility");
        id(objectId);
        if (!name(header.name()).equals(objectName)) throw fail("identity map mismatch");
        var mapping = new HashMap<String, String>();
        var used = new HashSet<String>();
        for (var entry : identities) {
            if (entry == null || mapping.putIfAbsent(name(entry.name()), id(entry.id())) != null || !used.add(entry.id())) throw fail("duplicate identity");
        }
        var fields = new TreeMap<String, Field>();
        int i = stop + 1;
        while (i < tokens.size() && tokens.get(i).type() != END) {
            if (fields.size() >= 256) throw fail("field budget");
            boolean optional = word(tokens, i, "optional"); if (optional) i++;
            boolean nullable = word(tokens, i, "nullable"); if (nullable) i++;
            // The lexer resolves i64 and int64 to int; schema IR names the width.
            String type = ident(tokens, i++);
            if (type.equals("int")) type = "i64";
            if (!Set.of("bool", "i64", "string", "bytes").contains(type)) throw fail("unsupported type");
            String field = name(ident(tokens, i++));
            if (i >= tokens.size() || tokens.get(i++).type() != SEMICOLON) throw fail("expected semicolon");
            String fieldId = mapping.remove(field);
            if (fieldId == null) throw fail("duplicate field or missing identity");
            fields.put(fieldId, new Field(fieldId, field, type, !optional, nullable));
        }
        if (i + 2 != tokens.size() || tokens.get(i).type() != END || tokens.get(i+1).type() != EOF || !mapping.isEmpty()) throw fail("incomplete body or identity map");
        var join = new StringJoiner(",");
        for (var f : fields.values()) join.add("{\"id\":\"" + f.id() + "\",\"name\":\"" + f.name() + "\",\"nullable\":" + f.nullable() + ",\"required\":" + f.required() + ",\"type\":\"" + f.type() + "\"}");
        // All strings above are bounded lowercase ASCII identifiers, not arbitrary JSON strings.
        return "{\"objects\":[{\"fields\":[" + join + "],\"id\":\"" + objectId + "\",\"kind\":\"record\",\"name\":\"" + objectName + "\"}],\"profile\":\"data\",\"schema\":\"atto.schema-ir.scalar.v1\"}";
    }
    private static boolean word(List<Token> t, int i, String value) { return i < t.size() && t.get(i).type() == IDENT && value.equals(t.get(i).lexeme()); }
    private static String ident(List<Token> t, int i) {
        if (i >= t.size() || t.get(i).type() != IDENT) throw fail("expected identifier");
        return t.get(i).lexeme();
    }
}
