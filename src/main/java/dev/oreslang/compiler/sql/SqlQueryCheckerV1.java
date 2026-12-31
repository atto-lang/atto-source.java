package dev.oreslang.compiler.sql;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Compile-time checker for embedded SQL queries (v1).
 *
 * <p>AttoLang source writes {@code sql"select id, name from users where age > :min"}.
 * The compiler checks the query against a declared schema <em>before</em>
 * code generation and produces a {@link CheckedQuery}: normalized SQL with
 * positional {@code ?} placeholders, typed parameters and typed result
 * columns. The generated call binds parameters by type; there is no string
 * interpolation path in this checker. Execution/binding and dialect compatibility
 * must be qualified separately.
 *
 * <p>Supported subset: SELECT (columns or *, bounded chained equality joins,
 * WHERE, ORDER BY, LIMIT), INSERT ... VALUES, UPDATE ... SET ... WHERE and
 * DELETE ... WHERE. WHERE supports AND/OR/NOT, comparisons, IS [NOT] NULL,
 * LIKE (text only), IN (...) and parentheses. Anything else fails closed
 * with {@code E_SQL_SYNTAX} rather than being passed through unchecked.
 */
public final class SqlQueryCheckerV1 {
    public enum SqlType { INT, TEXT, BOOL, FLOAT }

    public record Column(String name, SqlType type, boolean nullable, boolean hasDefault) {
        public Column { requireIdentifier(name); Objects.requireNonNull(type); }
    }

    public record Table(String name, List<Column> columns) {
        public Table {
            requireIdentifier(name);
            columns = List.copyOf(columns);
            java.util.HashSet<String> names = new java.util.HashSet<>();
            for (Column c : columns) if (!names.add(c.name())) throw new IllegalArgumentException("duplicate schema column " + c.name());
        }
        Column column(String n) {
            for (Column c : columns) if (c.name().equals(n)) return c;
            return null;
        }
    }

    public record Param(String name, SqlType type, boolean nullable) { }

    public record ResultColumn(String name, SqlType type, boolean nullable) { }

    public record CheckedQuery(String sql, List<Param> params, List<ResultColumn> columns, boolean mutates) { }

    public static final class SqlCheckException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String code;
        SqlCheckException(String code, String message) {
            super(code + ": " + message);
            this.code = code;
        }
        public String code() { return code; }
    }

    private final Map<String, Table> tables = new LinkedHashMap<>();

    private static void requireIdentifier(String name) {
        if (name == null || !name.matches("[a-z_][a-z0-9_]{0,127}") || KEYWORDS.contains(name.toUpperCase(Locale.ROOT)))
            throw new IllegalArgumentException("invalid canonical schema identifier");
    }

    public SqlQueryCheckerV1(List<Table> schema) {
        for (Table t : schema) {
            if (tables.put(t.name(), t) != null) throw new IllegalArgumentException("duplicate table " + t.name());
        }
    }

    public CheckedQuery check(String source) {
        if (source == null || source.isEmpty() || source.indexOf('\0') >= 0 || source.length() > 16 * 1024) throw err("E_SQL_SYNTAX", "query must be 1..16384 chars");
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i == source.length() || !Character.isLowSurrogate(source.charAt(i)))
                    throw err("E_SQL_SYNTAX", "invalid UTF-16");
            } else if (Character.isLowSurrogate(c)) throw err("E_SQL_SYNTAX", "invalid UTF-16");
        }
        return new Checker(tokenize(source)).statement();
    }

    /** Check compiler-supplied decoded fragments; dynamic expressions never enter SQL text.
     * Every generated marker must be a parameter token at its exact origin, and
     * the checked parameter positions must retain lexical order. Explicit named
     * parameters mixed into this restricted interpolation profile fail closed.
     */
    public CheckedQuery checkPipeParts(List<String> text) {
        var plan = SqlPipeParameterPlanV1.build(text);
        var checked = check(plan.sql());
        var origins = tokenize(plan.sql()).stream().filter(t -> t.type() == T.PARAM)
                .map(t -> new SqlPipeParameterPlanV1.Marker(t.text(), t.pos())).toList();
        plan.verifyTokens(origins);
        plan.verifyBindingOrder(checked.params().stream().map(Param::name).toList());
        return checked;
    }

    private static SqlCheckException err(String code, String message) {
        return new SqlCheckException(code, message);
    }

    // ---------------- tokenizer ----------------
    private enum T { IDENT, KEYWORD, INT, FLOAT, STRING, PARAM, SYMBOL, EOF }

    private record Tok(T type, String text, int pos) { }

    private static final List<String> KEYWORDS = List.of(
            "SELECT", "FROM", "WHERE", "AND", "OR", "NOT", "IS", "NULL", "LIKE", "IN", "ORDER", "BY", "ASC",
            "DESC", "LIMIT", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "JOIN", "INNER", "ON", "AS",
            "TRUE", "FALSE", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "NATURAL", "USING");

    private static boolean letter(char c) { return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'; }
    private static boolean digit(char c) { return c >= '0' && c <= '9'; }
    private static boolean part(char c) { return letter(c) || digit(c) || c == '_'; }

    private static List<Tok> tokenize(String s) {
        List<Tok> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '-' && i + 1 < s.length() && s.charAt(i + 1) == '-') throw err("E_SQL_SYNTAX", "comments are not allowed in embedded SQL");
            if (c == ';') throw err("E_SQL_SYNTAX", "exactly one statement; ';' is not allowed");
            int start = i;
            if (letter(c) || c == '_') {
                while (i < s.length() && part(s.charAt(i))) i++;
                String w = s.substring(start, i);
                String up = w.toUpperCase(Locale.ROOT);
                out.add(KEYWORDS.contains(up) ? new Tok(T.KEYWORD, up, start) : new Tok(T.IDENT, w.toLowerCase(Locale.ROOT), start));
            } else if (digit(c)) {
                while (i < s.length() && digit(s.charAt(i))) i++;
                boolean isFloat = false;
                if (i < s.length() && s.charAt(i) == '.') {
                    isFloat = true;
                    i++;
                    while (i < s.length() && digit(s.charAt(i))) i++;
                }
                String number = s.substring(start, i);
                try {
                    if (isFloat) {
                        if (!Double.isFinite(Double.parseDouble(number))) throw new NumberFormatException();
                    } else Long.parseLong(number);
                } catch (NumberFormatException e) {
                    throw err("E_SQL_TYPE", "numeric literal outside portable range at " + start);
                }
                out.add(new Tok(isFloat ? T.FLOAT : T.INT, number, start));
            } else if (c == '\'') {
                StringBuilder b = new StringBuilder();
                i++;
                while (true) {
                    if (i >= s.length()) throw err("E_SQL_SYNTAX", "unterminated string literal");
                    char d = s.charAt(i++);
                    if (d == '\'') {
                        if (i < s.length() && s.charAt(i) == '\'') { b.append('\''); i++; continue; }
                        break;
                    }
                    if (d == '\\') throw err("E_SQL_SYNTAX", "dialect-dependent string escapes are not supported");
                    b.append(d);
                }
                out.add(new Tok(T.STRING, b.toString(), start));
            } else if (c == ':') {
                i++;
                int ns = i;
                while (i < s.length() && part(s.charAt(i))) i++;
                if (ns == i || !letter(s.charAt(ns))) throw err("E_SQL_SYNTAX", "invalid named parameter at " + start);
                out.add(new Tok(T.PARAM, s.substring(ns, i), start));
            } else {
                String two = i + 1 < s.length() ? s.substring(i, i + 2) : "";
                if (two.equals("<=") || two.equals(">=") || two.equals("<>") || two.equals("!=")) {
                    out.add(new Tok(T.SYMBOL, two.equals("!=") ? "<>" : two, start));
                    i += 2;
                } else if ("=<>(),.*".indexOf(c) >= 0) {
                    out.add(new Tok(T.SYMBOL, String.valueOf(c), start));
                    i++;
                } else {
                    throw err("E_SQL_SYNTAX", "unexpected character '" + c + "' at " + i);
                }
            }
        }
        out.add(new Tok(T.EOF, "", s.length()));
        return out;
    }

    // ---------------- checker ----------------
    private final class Checker {
        private final List<Tok> toks;
        private int p;
        private int predicateDepth;
        private final StringBuilder sql = new StringBuilder();
        private final List<Param> params = new ArrayList<>();
        private final Map<String, Param> named = new LinkedHashMap<>();
        private final Map<String, Table> scope = new LinkedHashMap<>(); // alias -> table

        Checker(List<Tok> toks) { this.toks = toks; }

        private Tok peek() { return toks.get(p); }
        private boolean isKw(String k) { return peek().type() == T.KEYWORD && peek().text().equals(k); }
        private boolean isSym(String s) { return peek().type() == T.SYMBOL && peek().text().equals(s); }
        private Tok next() { return toks.get(p++); }
        private void kw(String k) {
            if (!isKw(k)) throw err("E_SQL_SYNTAX", "expected " + k + " at " + peek().pos());
            p++;
            emit(k);
        }
        private void sym(String s) {
            if (!isSym(s)) throw err("E_SQL_SYNTAX", "expected '" + s + "' at " + peek().pos());
            p++;
            emit(s);
        }
        private String ident() {
            if (peek().type() != T.IDENT) throw err("E_SQL_SYNTAX", "expected identifier at " + peek().pos());
            return next().text();
        }
        private void emit(String s) {
            if (!sql.isEmpty() && !s.equals(",") && !s.equals(")") && !s.equals(".")
                    && sql.charAt(sql.length() - 1) != '(' && sql.charAt(sql.length() - 1) != '.') sql.append(' ');
            sql.append(s);
        }

        private Table table(String name) {
            Table t = tables.get(name);
            if (t == null) throw err("E_SQL_UNKNOWN_TABLE", "unknown table '" + name + "'");
            return t;
        }

        private void bindTable() { bindTable(false); }

        private void bindTable(boolean mutation) {
            String name = ident();
            Table t = table(name);
            emit(name);
            String alias = name;
            if (isKw("AS")) { kw("AS"); alias = ident(); emit(alias); }
            else if (peek().type() == T.IDENT) { alias = ident(); if (mutation) emit("AS"); emit(alias); }
            if (scope.put(alias, t) != null) throw err("E_SQL_SYNTAX", "duplicate table alias '" + alias + "'");
        }

        /** Resolve col or alias.col; returns the column and emits the reference. */
        private Column columnRef() {
            String first = ident();
            if (isSym("(")) {
                throw err("E_SQL_SYNTAX", "function call '" + first + "(...)' is not supported in embedded SQL v1");
            }
            if (isSym(".")) {
                p++;
                String col = ident();
                Table t = scope.get(first);
                if (t == null) throw err("E_SQL_UNKNOWN_TABLE", "unknown table alias '" + first + "'");
                Column c = t.column(col);
                if (c == null) throw err("E_SQL_UNKNOWN_COLUMN", "unknown column '" + first + "." + col + "'");
                emit(first + "." + col);
                return c;
            }
            Column found = null;
            for (Table t : scope.values()) {
                Column c = t.column(first);
                if (c != null) {
                    if (found != null) throw err("E_SQL_AMBIGUOUS_COLUMN", "column '" + first + "' is ambiguous; qualify it");
                    found = c;
                }
            }
            if (found == null) throw err("E_SQL_UNKNOWN_COLUMN", "unknown column '" + first + "'");
            emit(first);
            return found;
        }

        private void param(String name, SqlType type, boolean nullable) {
            Param prior = named.get(name);
            if (prior != null && prior.type() != type) {
                throw err("E_SQL_PARAM_CONFLICT", "parameter :" + name + " used as both " + prior.type() + " and " + type);
            }
            Param param = new Param(name, type, nullable && (prior == null || prior.nullable()));
            named.put(name, param);
            params.add(param);
            emit("?");
        }

        /** A value compared against {@code expected}: parameter or literal. */
        private void value(SqlType expected, boolean nullable, String context) {
            Tok t = next();
            switch (t.type()) {
                case PARAM -> param(t.text(), expected, nullable);
                case INT -> { requireType(expected, SqlType.INT, context); emit(t.text()); }
                case FLOAT -> { requireType(expected, SqlType.FLOAT, context); emit(t.text()); }
                case STRING -> { requireType(expected, SqlType.TEXT, context); emit("'" + t.text().replace("'", "''") + "'"); }
                case KEYWORD -> {
                    if (t.text().equals("TRUE") || t.text().equals("FALSE")) { requireType(expected, SqlType.BOOL, context); emit(t.text()); }
                    else if (t.text().equals("NULL")) {
                        if (!nullable) throw err("E_SQL_TYPE", context + " is NOT NULL");
                        emit("NULL");
                    } else throw err("E_SQL_SYNTAX", "expected a value at " + t.pos());
                }
                default -> throw err("E_SQL_SYNTAX", "expected a value at " + t.pos());
            }
        }

        private void requireType(SqlType expected, SqlType actual, String context) {
            boolean numeric = (expected == SqlType.FLOAT && actual == SqlType.INT);
            if (expected != actual && !numeric) throw err("E_SQL_TYPE", context + " expects " + expected + ", got " + actual);
        }

        // condition := disjunct (OR disjunct)*
        private void condition() {
            conjunct();
            while (isKw("OR")) { kw("OR"); conjunct(); }
        }
        private void conjunct() {
            predicate();
            while (isKw("AND")) { kw("AND"); predicate(); }
        }
        private void predicate() {
            if (++predicateDepth > 128) throw err("E_SQL_SYNTAX", "predicate nesting exceeds 128");
            try { predicateBody(); } finally { predicateDepth--; }
        }

        private void predicateBody() {
            if (isKw("NOT")) { kw("NOT"); predicate(); return; }
            if (isSym("(")) { sym("("); condition(); sym(")"); return; }
            Column c = columnRef();
            String ctx = "column " + c.name();
            if (isKw("IS")) {
                kw("IS");
                if (isKw("NOT")) kw("NOT");
                if (!isKw("NULL")) throw err("E_SQL_SYNTAX", "expected NULL after IS");
                kw("NULL");
                return;
            }
            if (isKw("LIKE")) {
                if (c.type() != SqlType.TEXT) throw err("E_SQL_TYPE", "LIKE requires a TEXT column, " + ctx + " is " + c.type());
                kw("LIKE");
                value(SqlType.TEXT, false, ctx);
                return;
            }
            if (isKw("IN")) {
                kw("IN");
                sym("(");
                value(c.type(), false, ctx);
                while (isSym(",")) { sym(","); value(c.type(), false, ctx); }
                sym(")");
                return;
            }
            Tok op = next();
            if (op.type() != T.SYMBOL || !List.of("=", "<>", "<", "<=", ">", ">=").contains(op.text())) {
                throw err("E_SQL_SYNTAX", "expected comparison at " + op.pos());
            }
            if (List.of("<", "<=", ">", ">=").contains(op.text()) && c.type() == SqlType.BOOL) {
                throw err("E_SQL_TYPE", "ordering comparison on BOOL " + ctx);
            }
            emit(op.text());
            if (isKw("NULL")) throw err("E_SQL_NULL_COMPARE", "'" + op.text() + " NULL' is never true; use IS [NOT] NULL");
            if (peek().type() == T.IDENT) {
                Column other = columnRef();
                requireComparable(c, other);
            } else {
                value(c.type(), false, ctx);
            }
        }

        private void requireComparable(Column a, Column b) {
            boolean numeric = (a.type() == SqlType.INT || a.type() == SqlType.FLOAT)
                    && (b.type() == SqlType.INT || b.type() == SqlType.FLOAT);
            if (a.type() != b.type() && !numeric) {
                throw err("E_SQL_TYPE", "cannot compare " + a.name() + " (" + a.type() + ") with " + b.name() + " (" + b.type() + ")");
            }
        }

        CheckedQuery statement() {
            CheckedQuery q;
            if (isKw("SELECT")) q = select();
            else if (isKw("INSERT")) q = insert();
            else if (isKw("UPDATE")) q = update();
            else if (isKw("DELETE")) q = delete();
            else throw err("E_SQL_SYNTAX", "expected SELECT, INSERT, UPDATE or DELETE");
            if (peek().type() != T.EOF) throw err("E_SQL_SYNTAX", "unexpected '" + peek().text() + "' at " + peek().pos());
            // Every placeholder for one named argument must use its strongest constraint.
            List<Param> canonical = q.params().stream().map(param -> named.get(param.name())).toList();
            java.util.HashSet<String> labels = new java.util.HashSet<>();
            for (ResultColumn column : q.columns()) {
                if (!labels.add(column.name()))
                    throw err("E_SQL_AMBIGUOUS_COLUMN", "duplicate result label; use distinct aliases");
            }
            return new CheckedQuery(q.sql(), canonical, q.columns(), q.mutates());
        }

        // Scope holds per-alias copies, never modify the declared schema or other aliases.
        private Table nullExtend(Table table) {
            return new Table(table.name(), table.columns().stream()
                    .map(c -> new Column(c.name(), c.type(), true, c.hasDefault())).toList());
        }

        private boolean startsJoin() {
            return isKw("JOIN") || isKw("INNER") || isKw("LEFT") || isKw("RIGHT")
                    || isKw("FULL") || isKw("CROSS");
        }

        private CheckedQuery select() {
            kw("SELECT");
            int listStart = p;
            // Skip the select list; resolve it after FROM/JOIN establish scope.
            int depth = 0;
            while (!(depth == 0 && isKw("FROM"))) {
                if (peek().type() == T.EOF) throw err("E_SQL_SYNTAX", "expected FROM");
                if (isSym("(")) depth++;
                if (isSym(")")) depth--;
                p++;
            }
            int listEnd = p;
            StringBuilder head = new StringBuilder(sql);
            sql.setLength(0);
            kw("FROM");
            bindTable();
            int joins = 0;
            while (startsJoin()) {
                if (++joins > 32) throw err("E_SQL_SYNTAX", "join count exceeds 32");
                boolean extendLeft = isKw("RIGHT") || isKw("FULL");
                boolean extendRight = isKw("LEFT") || isKw("FULL");
                boolean cross = isKw("CROSS");
                if (!isKw("JOIN")) {
                    kw(peek().text());
                    if ((extendLeft || extendRight) && isKw("OUTER")) kw("OUTER");
                }
                kw("JOIN");
                // Snapshot the entire left input; inherited nullability survives.
                List<String> leftAliases = List.copyOf(scope.keySet());
                bindTable();
                String rightAlias = null;
                for (String alias : scope.keySet()) rightAlias = alias;
                if (!cross) {
                    kw("ON");
                    Column a = columnRef();
                    sym("=");
                    Column b = columnRef();
                    requireComparable(a, b);
                }
                if (extendLeft) for (String alias : leftAliases)
                    scope.put(alias, nullExtend(scope.get(alias)));
                if (extendRight) scope.put(rightAlias, nullExtend(scope.get(rightAlias)));
            }
            String fromPart = sql.toString();
            sql.setLength(0);
            // Resolve the select list now.
            int save = p;
            p = listStart;
            List<ResultColumn> cols = new ArrayList<>();
            if (isSym("*")) {
                p++;
                emit("*");
                for (Table t : scope.values()) for (Column c : t.columns()) cols.add(new ResultColumn(c.name(), c.type(), c.nullable()));
            } else {
                while (true) {
                    Column c = columnRef();
                    String label = c.name();
                    if (isKw("AS")) { kw("AS"); label = ident(); emit(label); }
                    cols.add(new ResultColumn(label, c.type(), c.nullable()));
                    if (!isSym(",")) break;
                    sym(",");
                }
            }
            if (p != listEnd) throw err("E_SQL_SYNTAX", "unsupported select-list expression at " + peek().pos());
            String listPart = sql.toString();
            List<Param> listParams = List.copyOf(params);
            sql.setLength(0);
            p = save;
            if (isKw("WHERE")) { kw("WHERE"); condition(); }
            if (isKw("ORDER")) {
                kw("ORDER"); kw("BY");
                while (true) {
                    columnRef();
                    if (isKw("ASC")) kw("ASC"); else if (isKw("DESC")) kw("DESC");
                    if (!isSym(",")) break;
                    sym(",");
                }
            }
            if (isKw("LIMIT")) {
                kw("LIMIT");
                Tok t = next();
                if (t.type() == T.INT) emit(t.text());
                else if (t.type() == T.PARAM) param(t.text(), SqlType.INT, false);
                else throw err("E_SQL_SYNTAX", "LIMIT expects an integer or parameter");
            }
            String tail = sql.toString();
            String full = (head + " " + listPart + " " + fromPart + (tail.isEmpty() ? "" : " " + tail)).trim();
            List<Param> all = new ArrayList<>(listParams);
            all.addAll(params.subList(listParams.size(), params.size()));
            return new CheckedQuery(full, List.copyOf(all), List.copyOf(cols), false);
        }

        private CheckedQuery insert() {
            kw("INSERT"); kw("INTO");
            String name = ident();
            Table t = table(name);
            emit(name);
            scope.put(name, t);
            sym("(");
            List<Column> cols = new ArrayList<>();
            while (true) {
                String n = ident();
                Column c = t.column(n);
                if (c == null) throw err("E_SQL_UNKNOWN_COLUMN", "unknown column '" + n + "'");
                if (cols.contains(c)) throw err("E_SQL_SYNTAX", "column '" + n + "' listed twice");
                cols.add(c);
                emit(n);
                if (!isSym(",")) break;
                sym(",");
            }
            sym(")");
            for (Column c : t.columns()) {
                if (!cols.contains(c) && !c.nullable() && !c.hasDefault()) {
                    throw err("E_SQL_MISSING_COLUMN", "NOT NULL column '" + c.name() + "' has no default and is not inserted");
                }
            }
            kw("VALUES");
            sym("(");
            for (int i = 0; i < cols.size(); i++) {
                if (i > 0) sym(",");
                value(cols.get(i).type(), cols.get(i).nullable(), "column " + cols.get(i).name());
            }
            sym(")");
            return new CheckedQuery(sql.toString(), List.copyOf(params), List.of(), true);
        }

        private CheckedQuery update() {
            kw("UPDATE");
            bindTable(true);
            kw("SET");
            java.util.HashSet<String> assigned = new java.util.HashSet<>();
            while (true) {
                // SQL UPDATE targets are unqualified column names in both
                // SQLite and PostgreSQL, even when a table alias is present.
                String target = ident();
                Column c = scope.values().iterator().next().column(target);
                if (c == null) throw err("E_SQL_UNKNOWN_COLUMN", "unknown update target '" + target + "'");
                emit(target);
                if (!assigned.add(c.name())) throw err("E_SQL_SYNTAX", "column assigned twice");
                sym("=");
                value(c.type(), c.nullable(), "column " + c.name());
                if (!isSym(",")) break;
                sym(",");
            }
            requireWhere("UPDATE");
            return new CheckedQuery(sql.toString(), List.copyOf(params), List.of(), true);
        }

        private CheckedQuery delete() {
            kw("DELETE"); kw("FROM");
            bindTable(true);
            requireWhere("DELETE");
            return new CheckedQuery(sql.toString(), List.copyOf(params), List.of(), true);
        }

        private void requireWhere(String verb) {
            if (!isKw("WHERE")) {
                throw err("E_SQL_UNBOUNDED_WRITE", verb + " without WHERE would affect every row; add a WHERE clause");
            }
            kw("WHERE");
            condition();
        }
    }

    /** Convenience for tests and tools. */
    public static Table table(String name, Column... columns) {
        return new Table(Objects.requireNonNull(name), List.of(columns));
    }

    public static Column col(String name, SqlType type) { return new Column(name, type, false, false); }
    public static Column nullable(String name, SqlType type) { return new Column(name, type, true, false); }
    public static Column defaulted(String name, SqlType type) { return new Column(name, type, false, true); }

    static List<String> keywords() { return Collections.unmodifiableList(KEYWORDS); }
}
