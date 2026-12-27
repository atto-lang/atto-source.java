package dev.oreslang.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Strict (or, with {@code recover}, single-trailing-comma) decoder
 * for typed AI payloads, mirroring Forge's
 * {@code include/atto/ai/typed_decode_v1.hpp} {@code decode}:
 * closed schema (unknown, duplicate and missing fields rejected),
 * i64 bounds, strict string escapes and surrogate pairs, and a
 * 16 KiB input / 1 KiB string budget. Decoding stages into a local
 * record and only returns on full success, so a failed decode never
 * yields a partial value.
 */
public final class SchemaIrDecoder {

    public static final int MAX_INPUT = 16384;
    public static final int MAX_STRING = 1024;

    private SchemaIrDecoder() {
    }

    public static SchemaIrRecord decode(String input, SchemaIrPlan plan, boolean recover) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(plan, "plan");
        if (input.length() > MAX_INPUT) {
            throw new SchemaIrDecodeException(SchemaIrDecodeException.Status.BUDGET,
                    "input exceeds " + MAX_INPUT + " bytes");
        }
        if (plan.count() == 0) {
            throw new SchemaIrDecodeException(SchemaIrDecodeException.Status.SCHEMA,
                    "plan has no fields");
        }
        Parser parser = new Parser(input);
        List<SchemaIrRecord.Value> staged = new ArrayList<>(plan.count());
        for (int i = 0; i < plan.count(); i++) {
            staged.add(null);
        }
        boolean[] seen = new boolean[plan.count()];
        if (!parser.take('{')) {
            throw syntax("expected '{'");
        }
        boolean repaired = false;
        while (true) {
            String key = parser.key();
            int index = -1;
            for (int i = 0; i < plan.count(); i++) {
                if (plan.name(i).equals(key)) {
                    index = i;
                    break;
                }
            }
            if (index < 0) {
                throw field("unknown field: " + key);
            }
            if (seen[index]) {
                throw field("duplicate field: " + key);
            }
            seen[index] = true;
            if (!parser.take(':')) {
                throw syntax("expected ':'");
            }
            staged.set(index, parser.value(plan.kind(index)));
            if (parser.take('}')) {
                break;
            }
            if (!parser.take(',')) {
                throw syntax("expected ',' or '}'");
            }
            if (recover && parser.take('}')) {
                repaired = true;
                break;
            }
        }
        parser.ws();
        if (parser.pos != input.length()) {
            throw syntax("trailing data after record");
        }
        for (int i = 0; i < plan.count(); i++) {
            if (!seen[i]) {
                throw field("missing field: " + plan.name(i));
            }
        }
        return new SchemaIrRecord(staged, repaired);
    }

    private static SchemaIrDecodeException syntax(String message) {
        return new SchemaIrDecodeException(SchemaIrDecodeException.Status.SYNTAX, message);
    }

    private static SchemaIrDecodeException field(String message) {
        return new SchemaIrDecodeException(SchemaIrDecodeException.Status.FIELD, message);
    }

    private static final class Parser {
        private final String input;
        private int pos;

        Parser(String input) {
            this.input = input;
        }

        char peek() {
            return pos < input.length() ? input.charAt(pos) : '\0';
        }

        void ws() {
            while (pos < input.length()
                    && (peek() == ' ' || peek() == '\t' || peek() == '\r' || peek() == '\n')) {
                pos++;
            }
        }

        boolean take(char c) {
            ws();
            if (peek() != c) {
                return false;
            }
            pos++;
            return true;
        }

        /** Object key: a missing quote here is a syntax error, not a type error. */
        String key() {
            if (!take('"')) {
                throw syntax("expected field name");
            }
            StringBuilder out = new StringBuilder();
            while (pos < input.length() && peek() != '"') {
                char c = input.charAt(pos++);
                if (c < 0x20 || c == '\\') {
                    throw syntax("control character or escape in field name");
                }
                out.append(c);
            }
            if (!take('"')) {
                throw syntax("unterminated field name");
            }
            return out.toString();
        }

        SchemaIrRecord.Value value(SchemaIrDescriptor.Kind kind) {
            switch (kind) {
                case INTEGER:
                    return SchemaIrRecord.Value.integer(integer());
                case BOOLEAN:
                    return SchemaIrRecord.Value.bool(bool());
                case STRING:
                    return SchemaIrRecord.Value.string(string());
            }
            throw new AssertionError("unreachable kind: " + kind);
        }

        long integer() {
            ws();
            boolean neg = peek() == '-';
            if (neg) {
                pos++;
            }
            if (!isDigit(peek())) {
                throw type("expected integer");
            }
            int begin = pos;
            // Magnitude limit as an unsigned bit pattern: 2^63 for
            // negatives (so Long.MIN_VALUE is representable), 2^63-1
            // otherwise. Mirrors Forge's bound check.
            long limit = neg ? Long.MIN_VALUE : Long.MAX_VALUE;
            long n = 0;
            while (isDigit(peek())) {
                int d = peek() - '0';
                if (Long.compareUnsigned(n, Long.divideUnsigned(limit - d, 10)) > 0) {
                    throw range("integer out of i64 range");
                }
                n = n * 10 + d;
                pos++;
            }
            if (pos - begin > 1 && input.charAt(begin) == '0') {
                throw syntax("leading zero in integer");
            }
            return neg ? (n == limit ? Long.MIN_VALUE : -n) : n;
        }

        boolean bool() {
            ws();
            if (input.regionMatches(pos, "true", 0, 4)) {
                pos += 4;
                return true;
            }
            if (input.regionMatches(pos, "false", 0, 5)) {
                pos += 5;
                return false;
            }
            throw type("expected boolean literal");
        }

        String string() {
            if (!take('"')) {
                throw type("expected string");
            }
            StringBuilder out = new StringBuilder();
            int utf8Bytes = 0;
            while (pos < input.length() && peek() != '"') {
                char c = input.charAt(pos++);
                if (c < 0x20) {
                    throw syntax("control character in string");
                }
                int cp;
                if (c == '\\') {
                    if (pos >= input.length()) {
                        throw syntax("unterminated escape");
                    }
                    switch (input.charAt(pos++)) {
                        case '"': cp = '"'; break;
                        case '\\': cp = '\\'; break;
                        case '/': cp = '/'; break;
                        case 'b': cp = 8; break;
                        case 'f': cp = 12; break;
                        case 'n': cp = 10; break;
                        case 'r': cp = 13; break;
                        case 't': cp = 9; break;
                        case 'u': {
                            int first = hex4();
                            if (first >= 0xd800 && first <= 0xdbff) {
                                if (pos + 1 >= input.length()
                                        || input.charAt(pos) != '\\' || input.charAt(pos + 1) != 'u') {
                                    throw unicode("unpaired high surrogate");
                                }
                                pos += 2;
                                int second = hex4();
                                if (second < 0xdc00 || second > 0xdfff) {
                                    throw unicode("expected low surrogate");
                                }
                                cp = 0x10000 + ((first - 0xd800) << 10) + (second - 0xdc00);
                            } else {
                                cp = first;
                            }
                            break;
                        }
                        default:
                            throw syntax("unknown escape");
                    }
                } else if (Character.isHighSurrogate(c)) {
                    if (pos >= input.length() || !Character.isLowSurrogate(input.charAt(pos))) {
                        throw unicode("unpaired high surrogate");
                    }
                    cp = Character.toCodePoint(c, input.charAt(pos++));
                } else if (Character.isLowSurrogate(c)) {
                    throw unicode("unpaired low surrogate");
                } else {
                    cp = c;
                }
                if (cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff)) {
                    throw unicode("invalid code point");
                }
                utf8Bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
                if (utf8Bytes > MAX_STRING) {
                    throw budget("string exceeds " + MAX_STRING + " bytes");
                }
                out.appendCodePoint(cp);
            }
            if (!take('"')) {
                throw syntax("unterminated string");
            }
            return out.toString();
        }

        int hex4() {
            int value = 0;
            for (int i = 0; i < 4; i++) {
                if (pos >= input.length()) {
                    throw syntax("truncated \\u escape");
                }
                char c = input.charAt(pos++);
                int digit;
                if (c >= '0' && c <= '9') {
                    digit = c - '0';
                } else if (c >= 'a' && c <= 'f') {
                    digit = c - 'a' + 10;
                } else if (c >= 'A' && c <= 'F') {
                    digit = c - 'A' + 10;
                } else {
                    throw syntax("bad hex digit");
                }
                value = (value << 4) | digit;
            }
            return value;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private static SchemaIrDecodeException type(String message) {
            return new SchemaIrDecodeException(SchemaIrDecodeException.Status.TYPE, message);
        }

        private static SchemaIrDecodeException range(String message) {
            return new SchemaIrDecodeException(SchemaIrDecodeException.Status.RANGE, message);
        }

        private static SchemaIrDecodeException unicode(String message) {
            return new SchemaIrDecodeException(SchemaIrDecodeException.Status.UNICODE, message);
        }

        private static SchemaIrDecodeException budget(String message) {
            return new SchemaIrDecodeException(SchemaIrDecodeException.Status.BUDGET, message);
        }
    }
}
