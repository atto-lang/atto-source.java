package dev.oreslang.parser;

public final class ConfiguredSqlLiteralWitness {
    private static int cases;
    private static void yes(String source, String payload, boolean trim, String suffix) {
        var parsed = ConfiguredSqlLiteralV1.parse(source, 3);
        if (!parsed.payload().equals(payload) || parsed.trim() != trim || !source.substring(parsed.next()).equals(suffix))
            throw new AssertionError(source);
        cases++;
    }
    private static void no(String source) {
        try { ConfiguredSqlLiteralV1.parse(source, 3); }
        catch (IllegalArgumentException expected) { cases++; return; }
        throw new AssertionError("accepted " + source);
    }
    public static void main(String[] args) {
        for (String options : new String[]{"", "Postgres", "trim=false", "Postgres, trim=false", " Postgres , trim = false "}) {
            for (char q : new char[]{'\'', '"'}) {
                yes("sql<" + options + ">" + q + " a " + q + ";", " a ", false, ";");
            }
            for (char q : new char[]{'\'', '"', '`'}) for (int n=1; n<=32; n++) {
                String p="|".repeat(n), body=" \r\n'\"`\\${x}é😀 ";
                yes("sql<" + options + ">" + p + q + body + q + p + ";", body, false, ";");
            }
        }
        for (String options : new String[]{"trim=true", "Postgres, trim=true"}) {
            yes("sql<" + options + ">|' \r\n\ta \t\r\n'|", "a", true, "");
            yes("sql<" + options + ">|' \t\r\n'|", "", true, "");
            yes("sql<" + options + ">|'\u00a0a\u00a0'|", "\u00a0a\u00a0", true, "");
        }
        for (String bad : new String[]{"sql<PostgreSQL>\"a\"", "sql<trim=x>\"a\"", "sql<trim=true,trim=false>\"a\"", "sql<trim=true,Postgres>\"a\"", "sql<Postgres,>\"a\"", "sql<interpolate=true>\"a\"", "sql<PostgresX>\"a\"", "sql<trim=trueX>\"a\"", "sql<> \"a\"", "sql<>`a`", "sql<>\"a\\n\"", "sql<>||'a'|", "sql<>|'a'||", "sql<>\"", "sql<", "sql<>" + "|".repeat(33)+"'a'", "sql<>|x", "sql<>|'a"}) no(bad);
        System.out.println("CONFIGURED_SQL_LITERAL_PASS cases="+cases);
    }
}
