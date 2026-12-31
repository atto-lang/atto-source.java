package dev.oreslang.parser;

/** Standalone suffix-parser checks; does not execute SQL or resolve schemas. */
public final class ConfiguredPipeSqlWitness {
    private static int count;
    private static void check(String input, String expected, String remaining, boolean trim) {
        var literal = ConfiguredSqlLiteralV1.parse(input, 0);
        if (!literal.payload().equals(expected) || !input.substring(literal.next()).equals(remaining)
                || literal.trim() != trim) throw new AssertionError(input);
        count++;
    }
    private static void reject(String input) {
        try { ConfiguredSqlLiteralV1.parse(input, 0); }
        catch (IllegalArgumentException expected) { count++; return; }
        throw new AssertionError("accepted " + input);
    }
    public static void main(String[] args) {
        check("<>@|SELECT 1|;", "SELECT 1", ";", false);
        check("<Postgres>@@<<EOF|SELECT a || b FROM t<<EOF|;", "SELECT a || b FROM t", ";", false);
        check("<trim=true>@@SQL|\r\n SELECT 1 \nSQL|", "SELECT 1", "", true);
        check("<>@@333| SELECT 1 333|", " SELECT 1 ", "", false);
        check("<>\"SELECT 1\"", "SELECT 1", "", false);
        check("<>|\"SELECT 1\"|", "SELECT 1", "", false);
        check("<Postgres,trim=false>@@SQL| SELECT 1 SQL|", " SELECT 1 ", "", false);
        check("<>@@SQL|SELECT 'SQL\\|'SQL|;", "SELECT 'SQL|'", ";", false);
        reject("<>@@|x|");
        reject("<>@@SQL|x");
        reject("<>@@SQL|SELECT ${x}SQL|");
        reject("<schema=Foo>@@SQL|SELECT 1SQL|");
        reject("<> @@SQL|SELECT 1SQL|");
        System.out.println("checked " + count + " SQL suffix cases");
    }
}
