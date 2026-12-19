package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import static dev.oreslang.parser.Token.Type.*;

/** Restricted metadata-only schema header parser; no executable admission. */
public record SchemaHeader(String name, boolean exported, String base,
                           List<String> interfaces, List<String> contracts) {
    public SchemaHeader {
        interfaces = List.copyOf(interfaces);
        contracts = List.copyOf(contracts);
    }

    public static SchemaHeader parseTokens(List<Token> tokens) {
        if (tokens == null || tokens.isEmpty() || tokens.size() > 257)
            throw new IllegalArgumentException("E_SCHEMA_HEADER: token budget");
        return new Cursor(List.copyOf(tokens)).parse();
    }

    public String format() {
        return "define " + (exported ? "pub " : "") + "schema " + name
                + (base == null ? "" : " extends " + base)
                + (interfaces.isEmpty() ? "" : " implements " + String.join(", ", interfaces))
                + (contracts.isEmpty() ? "" : " conforms " + String.join(", ", contracts)) + " as";
    }

    private static final class Cursor {
        private final List<Token> tokens;
        private int i;
        Cursor(List<Token> tokens) { this.tokens = tokens; }
        Token token() { return tokens.get(Math.min(i, tokens.size() - 1)); }
        boolean at(Token.Type type) { return i < tokens.size() && token().type() == type; }
        IllegalArgumentException error(String reason) {
            return new IllegalArgumentException("E_SCHEMA_HEADER at " + token().line() + ":" + token().column() + ": " + reason);
        }
        void eat(Token.Type type) {
            if (!at(type)) throw error("expected " + type);
            i++;
        }
        String name() {
            String value = token().lexeme();
            if (!at(IDENT) || value == null || !value.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || value.equals("schema"))
                throw error("expected simple name");
            i++;
            return value;
        }
        List<String> names() {
            var values = new ArrayList<String>();
            var seen = new HashSet<String>();
            do {
                String value = name();
                if (!seen.add(value)) throw error("duplicate name");
                values.add(value);
                if (!at(COMMA)) break;
                eat(COMMA);
            } while (true);
            return values;
        }
        SchemaHeader parse() {
            eat(DEFINE);
            boolean pub = at(PUB);
            if (pub) eat(PUB);
            if (!at(IDENT) || !"schema".equals(token().lexeme())) throw error("expected schema");
            eat(IDENT);
            String schema = name();
            String base = null;
            List<String> interfaces = List.of(), contracts = List.of();
            Set<Token.Type> seen = new HashSet<>();
            while (!at(AS)) {
                if (!at(EXTENDS) && !at(IMPLEMENTS) && !at(CONFORMS)) throw error("expected clause or as");
                Token.Type clause = token().type();
                if (!seen.add(clause)) throw error("duplicate clause");
                eat(clause);
                switch (clause) {
                    case EXTENDS -> base = name();
                    case IMPLEMENTS -> interfaces = names();
                    case CONFORMS -> contracts = names();
                    default -> throw error("unsupported clause");
                }
            }
            eat(AS);
            eat(EOF);
            if (i != tokens.size()) throw error("trailing tokens");
            return new SchemaHeader(schema, pub, base, interfaces, contracts);
        }
    }
}
