package dev.oreslang.parser;

import dev.oreslang.compiler.sql.SqlBindingPlanV1;
import dev.oreslang.compiler.sql.SqlQueryCheckerV1;
import dev.oreslang.compiler.sql.SqlSchemaIdentityV1;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.parser.Token.Type.*;

/** Explicit, non-executable inspection unit using the production lexer and checked SQL parser. */
public final class SqlSourceInspectionV1 {
    public record Inspection(String schemaIdentity, SqlQueryCheckerV1.CheckedQuery query) { }
    private final List<Token> tokens;
    private int cursor;
    private SqlSourceInspectionV1(List<Token> tokens) { this.tokens = tokens; }

    public static Inspection inspect(String source) {
        if (source == null || source.length() > 65536)
            throw new IllegalArgumentException("E_SQL_SOURCE_PROFILE: source budget");
        var prefix = new Lexer(source).scanSqlInspectionPrefix();
        int offset = prefix.suffixStart();
        if (offset < source.length() && source.charAt(offset) == '<') {
            // Preserve the legacy schema-prefix restrictions. The configured
            // literal itself is source-admitted, then parsed without decoding.
            requireLegacyCharacters(source.substring(0, offset));
            return new SqlSourceInspectionV1(prefix.tokens()).unit(source, offset);
        }
        requireLegacyCharacters(source);
        return new SqlSourceInspectionV1(new Lexer(source).scan()).unit(null, 0);
    }

    private static void requireLegacyCharacters(String source) {
        if (source.indexOf('\\') >= 0 || source.indexOf('#') >= 0 || source.indexOf('`') >= 0)
            throw new IllegalArgumentException("E_SQL_SOURCE_PROFILE: unsupported literal");
    }

    private Token peek() { return tokens.get(cursor); }
    private boolean at(Token.Type type) { return peek().type() == type; }
    private boolean takeIf(Token.Type type) { if (!at(type)) return false; cursor++; return true; }
    private IllegalArgumentException error(String detail) {
        return new IllegalArgumentException("E_SQL_SOURCE_PROFILE at " + peek().line() + ":" + peek().column() + ": " + detail);
    }
    private Token take(Token.Type type) {
        if (!at(type)) throw error("expected " + type);
        return tokens.get(cursor++);
    }
    private Token word(String name) {
        if (!at(IDENT) || !peek().lexeme().equals(name)) throw error("expected " + name);
        return take(IDENT);
    }

    private Inspection unit(String configuredSource, int suffixStart) {
        var tables = new ArrayList<SqlQueryCheckerV1.Table>();
        var logical = new ArrayList<SqlSchemaIdentityV1.Table>();
        while (at(DEFINE)) {
            if (tables.size() == 128) throw error("table budget");
            take(DEFINE); word("table"); String name = take(IDENT).lexeme(); take(AS);
            var columns = new ArrayList<SqlQueryCheckerV1.Column>();
            var identities = new ArrayList<SqlSchemaIdentityV1.Column>();
            while (!at(END)) {
                if (columns.size() == 256) throw error("column budget");
                take(PUB); take(VAL);
                var kind = switch (take(IDENT).lexeme()) {
                    case "int" -> SqlQueryCheckerV1.SqlType.INT;
                    case "String" -> SqlQueryCheckerV1.SqlType.TEXT;
                    case "bool" -> SqlQueryCheckerV1.SqlType.BOOL;
                    case "float" -> SqlQueryCheckerV1.SqlType.FLOAT;
                    default -> throw error("unsupported column type");
                };
                boolean nullable = takeIf(QUESTION);
                String column = take(IDENT).lexeme(); take(SEMICOLON);
                columns.add(new SqlQueryCheckerV1.Column(column,kind,nullable,false));
                identities.add(new SqlSchemaIdentityV1.Column(column,SqlBindingPlanV1.Kind.valueOf(kind.name()),nullable,false));
            }
            take(END);
            tables.add(new SqlQueryCheckerV1.Table(name,columns));
            logical.add(new SqlSchemaIdentityV1.Table(name,identities));
        }
        String identity = SqlSchemaIdentityV1.fingerprint(logical);
        Token prefix = word("sql");
        if (configuredSource != null) {
            if (!at(EOF)) throw error("exactly one checked SQL literal");
            var configured = ConfiguredSqlLiteralV1.parse(configuredSource, suffixStart);
            int at = skipSpace(configuredSource, configured.next());
            if (at < configuredSource.length() && configuredSource.charAt(at) == ';')
                at = skipSpace(configuredSource, at + 1);
            if (at != configuredSource.length()) throw error("exactly one checked SQL literal");
            // The same checked SQL subset and bind plan serve both spellings.
            // Postgres is a candidate dialect spelling, not full dialect support.
            return new Inspection(identity,new SqlQueryCheckerV1(tables).check(configured.payload()));
        }
        Token literal = take(STRING);
        if (literal.stringQuote() != '"' || literal.line() != prefix.line()
                || literal.column() != prefix.column() + 3 || literal.lexeme().indexOf('\n') >= 0
                || literal.lexeme().indexOf('\r') >= 0)
            throw error("adjacent double-quoted single-line SQL required");
        takeIf(SEMICOLON);
        if (!at(EOF)) throw error("exactly one checked SQL literal");
        return new Inspection(identity,new SqlQueryCheckerV1(tables).check(literal.lexeme()));
    }

    private static int skipSpace(String source, int at) {
        while (at < source.length()) {
            char c = source.charAt(at);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') break;
            at++;
        }
        return at;
    }
}
