package dev.oreslang.parser;

/** Header-only inspection. Does not return Program, HIR, proof or execution authority. */
public final class SchemaHeaderInspection {
    private SchemaHeaderInspection() { }

    public static SchemaHeader inspect(String source) {
        if (source == null || source.isEmpty() || source.length() > 4096
                || !source.matches("[A-Za-z0-9_, \\t\\r\\n]+"))
            throw new IllegalArgumentException("E_SCHEMA_HEADER: unsupported header source");
        return SchemaHeader.parseTokens(new Lexer(source).scan());
    }

    /** Restricted scalar metadata export; no full Program or execution authority. */
    public static String canonicalBody(String source, String objectId, String objectName,
                                       java.util.List<SchemaBody.Identity> identities) {
        if (source == null || source.isEmpty() || source.length() > 32768
                || !source.matches("[A-Za-z0-9_,; \\t\\r\\n]+"))
            throw new IllegalArgumentException("E_SCHEMA_BODY: unsupported body source");
        return SchemaBody.canonicalTokens(new Lexer(source).scan(), objectId, objectName, identities);
    }
}
