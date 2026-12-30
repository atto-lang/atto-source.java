package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.List;

/**
 * Backtick strings are scanned as one token so braces, quotation marks and
 * comments inside interpolation do not escape into the surrounding program.
 * Lowering uses ordinary checked string concatenation: embedded expressions
 * must have string type, and are evaluated once from left to right.
 */
final class TemplateLiterals {
    private static final int MAX_INTERPOLATIONS = 1024;

    private TemplateLiterals() { }

    static int closingBacktick(String source, int from) {
        return TemplateBoundaries.backtickEnd(source, from, 0, new TemplateBoundaries.Budget(), false);
    }

    private static int interpolationEnd(String source, int from, int nesting) {
        return TemplateBoundaries.holeEnd(source, from, nesting, new TemplateBoundaries.Budget(), false);
    }

    static Ast.Expr lower(String raw) {
        return lower(raw, Parser::parseInterpolatedExpression);
    }

    static Ast.Expr lowerStaticKey(String raw) {
        if (raw.length() > 4096) throw syntax("static template key length limit");
        return lower(raw, source -> {
            List<Token> tokens = new Lexer(source).scan();
            if (tokens.size() != 2 || tokens.getFirst().type() != Token.Type.STRING)
                throw syntax("static template key requires a single string literal interpolation");
            return new Ast.LiteralExpr(tokens.getFirst().lexeme());
        });
    }

    private static Ast.Expr lower(String raw, java.util.function.Function<String, Ast.Expr> interpolation) {
        List<Ast.Expr> pieces = new ArrayList<>();
        StringBuilder literal = new StringBuilder();
        int interpolations = 0;
        int at = 0;
        while (at < raw.length()) {
            char c = raw.charAt(at++);
            if (c == '\\') {
                if (at == raw.length()) throw syntax("unterminated template escape");
                char escaped = raw.charAt(at++);
                switch (escaped) {
                    case 'n' -> literal.append('\n');
                    case 'r' -> literal.append('\r');
                    case 't' -> literal.append('\t');
                    case '\\' -> literal.append('\\');
                    case '"' -> literal.append('"');
                    case '\'' -> literal.append('\'');
                    case '$' -> literal.append('$');
                    case 0x60 -> literal.append((char) 0x60);
                    case 'u' -> {
                        if (at + 4 > raw.length()) throw syntax("incomplete template Unicode escape");
                        int value = 0;
                        for (int j = 0; j < 4; j++) {
                            char hex = raw.charAt(at++);
                            int digit = hex >= '0' && hex <= '9' ? hex - '0'
                                    : hex >= 'a' && hex <= 'f' ? hex - 'a' + 10
                                    : hex >= 'A' && hex <= 'F' ? hex - 'A' + 10 : -1;
                            if (digit < 0) throw syntax("invalid template Unicode escape");
                            value = (value << 4) | digit;
                        }
                        literal.append((char) value);
                    }
                    default -> throw syntax("invalid template escape");
                }
                continue;
            }
            if (c == '$' && at < raw.length() && raw.charAt(at) == '{') {
                if (++interpolations > MAX_INTERPOLATIONS)
                    throw syntax("template interpolation count limit exceeded");
                validateDecodedUnicode(literal);
                pieces.add(new Ast.LiteralExpr(literal.toString()));
                literal.setLength(0);
                int close = interpolationEnd(raw, at + 1, 0);
                String source = raw.substring(at + 1, close);
                if (source.isBlank()) throw syntax("empty template interpolation");
                pieces.add(interpolation.apply(source));
                at = close + 1;
                continue;
            }
            literal.append(c);
        }
        validateDecodedUnicode(literal);
        pieces.add(new Ast.LiteralExpr(literal.toString()));
        Ast.Expr result = pieces.getFirst();
        for (int i = 1; i < pieces.size(); i++)
            result = new Ast.BinaryExpr("+", result, pieces.get(i));
        return result;
    }

    private static void validateDecodedUnicode(CharSequence value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw syntax("template contains unpaired Unicode surrogate");
                }
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                throw syntax("template contains unpaired Unicode surrogate");
            }
        }
    }

    private static IllegalArgumentException syntax(String detail) {
        return new IllegalArgumentException("Oreslang template error: " + detail);
    }
}
