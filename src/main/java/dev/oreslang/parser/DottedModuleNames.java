package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.oreslang.parser.Token.Type.*;

/**
 * Dotted module names such as {@code define module foo.bar.baz as ... end}.
 *
 * <p>atto-spec import-selectors-v1 sections 2 and 4: the name is one flat
 * logical name. {@code foo.bar.baz} is not nested in {@code foo.bar}, and no
 * prefix has to exist. Each declared or imported dotted path therefore becomes
 * one IDENT token, both in its header and where it qualifies a member. A file
 * without a dotted module keeps its exact token list.
 */
final class DottedModuleNames {
    /** Same limit as other qualified names in the Atto compilers. */
    static final int MAX_COMPONENTS = 8;

    private DottedModuleNames() { }

    /** The joined tokens, and the dotted paths that qualify a member in this file. */
    record Joined(List<Token> tokens, Set<String> paths) { }

    static Joined join(List<Token> tokens) {
        Set<String> dotted = new HashSet<>();
        Set<String> single = new HashSet<>();
        // Index of a header path's first token -> its component count.
        java.util.Map<Integer, Integer> heads = new java.util.HashMap<>();
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).type() != MODULE) continue;
            boolean imported = i > 0 && tokens.get(i - 1).type() == IMPORT;
            if (!imported && !declares(tokens, i)) continue;
            int at = i + 1;
            boolean group = imported && (type(tokens, at) == LBRACE || type(tokens, at) == LPAREN);
            if (group) at++;
            do {
                int count = components(tokens, at);
                if (count == 0) break;
                String path = path(tokens, at, count);
                int end = at + 2 * count - 1;
                if (count > 1) heads.put(at, count);
                // `import module a.b as x` binds only x.
                if (!(imported && type(tokens, end) == AS)) (count > 1 ? dotted : single).add(path);
                at = end + 1;
            } while (imported && type(tokens, at - 1) == COMMA);
        }
        if (heads.isEmpty()) return new Joined(tokens, Set.of());

        List<Token> joined = new ArrayList<>(tokens.size());
        Scopes scopes = new Scopes();
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            scopes.enter(tokens, i);
            if (token.type() == TEMPLATE_LITERAL) names(token.lexeme(), dotted, single, scopes);
            Integer head = heads.get(i);
            int count = head != null ? head : 0;
            boolean component = token.type() == IDENT && (i == 0 || tokens.get(i - 1).type() != DOT);
            if (count == 0 && component) {
                count = usedPath(tokens, i, dotted);
                if (count > 0) scopes.uses.add(token);
                else if (isName(tokens, i, single)) scopes.name(token.lexeme());
            }
            if (count > 0) {
                joined.add(new Token(IDENT, path(tokens, i, count), token.line(), token.column()));
                i += 2 * count - 2;
            } else {
                joined.add(token);
            }
        }
        scopes.finishClass();
        return new Joined(joined, Set.copyOf(dotted));
    }

    /**
     * Joins the tokens of one template interpolation. It has no module headers
     * of its own, so the enclosing file supplies the paths. {@link #join} has
     * already checked its names.
     */
    static List<Token> joinInterpolation(List<Token> tokens, Set<String> dotted) {
        if (dotted.isEmpty()) return tokens;
        List<Token> joined = new ArrayList<>(tokens.size());
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            int count = i > 0 && tokens.get(i - 1).type() == DOT ? 0 : usedPath(tokens, i, dotted);
            if (count == 0) {
                joined.add(token);
            } else {
                joined.add(new Token(IDENT, path(tokens, i, count), token.line(), token.column()));
                i += 2 * count - 2;
            }
        }
        return joined;
    }

    /** Collects the names inside a template's interpolations, which share the enclosing scope. */
    private static void names(String template, Set<String> dotted, Set<String> single,
                              Scopes scopes) {
        TemplateLiterals.lower(template, source -> {
            List<Token> tokens = new Lexer(source).scan();
            for (int i = 0; i < tokens.size(); i++) {
                Token token = tokens.get(i);
                if (token.type() == TEMPLATE_LITERAL) names(token.lexeme(), dotted, single, scopes);
                if (token.type() != IDENT || i > 0 && tokens.get(i - 1).type() == DOT) continue;
                if (usedPath(tokens, i, dotted) > 0) scopes.uses.add(token);
                else if (isName(tokens, i, single)) scopes.names.add(token.lexeme());
            }
            return new dev.oreslang.ast.Ast.LiteralExpr("");
        });
    }

    /** False for a call and for a one-component module qualifier, which declare no name. */
    private static boolean isName(List<Token> tokens, int at, Set<String> single) {
        Token.Type next = type(tokens, at + 1);
        return next != LPAREN && !(next == DOT && single.contains(tokens.get(at).lexeme()));
    }

    /** {@code define module}, with visibility on either side of {@code define}. */
    private static boolean declares(List<Token> tokens, int module) {
        int at = module - 1;
        while (at >= 0 && (tokens.get(at).type() == PUB || tokens.get(at).type() == PRIVATE)) at--;
        return at >= 0 && tokens.get(at).type() == DEFINE;
    }

    /** The longest known path at {@code at} that is followed by a member. */
    private static int usedPath(List<Token> tokens, int at, Set<String> dotted) {
        int limit = Math.min(MAX_COMPONENTS, components(tokens, at));
        for (int count = limit; count > 1; count--) {
            if (type(tokens, at + 2 * count - 1) == DOT && dotted.contains(path(tokens, at, count))) return count;
        }
        return 0;
    }

    /**
     * A local, parameter or field named like the first component could also
     * own the path. Neither reading wins silently.
     */
    private static void rejectAmbiguous(List<Token> uses, Set<String> bare) {
        for (Token use : uses) {
            if (bare.contains(use.lexeme())) {
                throw new IllegalArgumentException("E_MODULE_PATH_AMBIGUOUS at " + use.line() + ":" + use.column()
                        + ": '" + use.lexeme() + "' starts a dotted module name and is also a name in this scope;"
                        + " rename it or import the module with 'as'");
            }
        }
    }

    /**
     * The names that could also own a dotted path: the parameters and locals
     * of one callable, and the fields of the class around it. Methods need no
     * keyword, so inside a class a callable also ends where its body closes.
     */
    private static final class Scopes {
        final List<Token> uses = new ArrayList<>();
        final Set<String> names = new HashSet<>();
        private int depth;
        private int parens;
        private boolean classHeader;
        /** Brace depth of the open class's members, or -1 outside a class. */
        private int members = -1;
        private final List<Token> classUses = new ArrayList<>();
        private final Set<String> fields = new HashSet<>();

        void enter(List<Token> tokens, int at) {
            Token token = tokens.get(at);
            boolean named = DottedModuleNames.type(tokens, at + 1) == IDENT;
            switch (token.type()) {
                case DEFINE -> finishClass();
                case CLASS, ACTOR, STRUCT -> {
                    if (!named) return;
                    finishClass();
                    classHeader = true;
                }
                case AS -> { if (classHeader) openClass(); }
                case FNC, ROUTINE -> { if (named) finish(); }
                case IDENT -> { if (named && token.lexeme().equals("mtd")) finish(); }
                case PUB, PRIVATE -> { if (members >= 0) finish(); }
                case END -> { if (memberLevel()) finishClass(); }
                case LPAREN, LBRACKET -> parens++;
                case RPAREN, RBRACKET -> parens = Math.max(0, parens - 1);
                case LBRACE -> {
                    depth++;
                    if (classHeader) openClass();
                }
                case RBRACE -> {
                    depth = Math.max(0, depth - 1);
                    if (depth < members) finishClass();
                    else if (memberLevel()) finish();
                }
                default -> { }
            }
        }

        void name(String name) {
            (memberLevel() ? fields : names).add(name);
        }

        private void openClass() {
            classHeader = false;
            members = depth;
        }

        private boolean memberLevel() {
            return parens == 0 && depth == members;
        }

        /** Ends one callable. Its paths still count against the class's fields. */
        private void finish() {
            rejectAmbiguous(uses, names);
            if (members >= 0) classUses.addAll(uses);
            uses.clear();
            names.clear();
        }

        void finishClass() {
            finish();
            rejectAmbiguous(classUses, fields);
            classUses.clear();
            fields.clear();
            classHeader = false;
            members = -1;
        }
    }

    private static int components(List<Token> tokens, int at) {
        if (type(tokens, at) != IDENT) return 0;
        int count = 1;
        while (type(tokens, at + 2 * count - 1) == DOT && type(tokens, at + 2 * count) == IDENT) count++;
        return count;
    }

    private static String path(List<Token> tokens, int at, int count) {
        StringBuilder path = new StringBuilder(tokens.get(at).lexeme());
        for (int i = 1; i < count; i++) path.append('.').append(tokens.get(at + 2 * i).lexeme());
        return path.toString();
    }

    private static Token.Type type(List<Token> tokens, int at) {
        return at < tokens.size() ? tokens.get(at).type() : EOF;
    }
}
