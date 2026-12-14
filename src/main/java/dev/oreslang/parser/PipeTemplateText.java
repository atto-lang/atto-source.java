package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.List;

/** Shared pipe template text scanner. Source admission and locations belong to Lexer. */
final class PipeTemplateText {
    static final int MAX_TAG_BYTES = 64;
    record Span(String value, int end) { }
    // Dynamic values carry a canonical backtick payload for the existing AST
    // lowering path; static values carry decoded text. Never feed the former
    // into the restricted checked SQL static suffix parser.
    record TemplateSpan(String value, int end, boolean dynamic) { }

    record Hole(int begin, int end) { }
    record Parts(List<String> text, List<Hole> holes, int end) {
        Parts { text = List.copyOf(text); holes = List.copyOf(holes); }
    }
    private static final class Collector {
        final List<String> text = new ArrayList<>();
        final List<Hole> holes = new ArrayList<>();
    }

    private PipeTemplateText() { }

    static Parts scanParts(String source, int start) {
        var parts = new Collector();
        var span = scanInternal(source, start, 0, new TemplateBoundaries.Budget(), parts);
        return new Parts(parts.text, parts.holes, span.end());
    }

    /** Recognize explicit introducers, even malformed custom tags. */
    static boolean hasOpener(String source, int start) {
        return start >= 0 && (source.startsWith("@|", start) || source.startsWith("@@", start));
    }

    static Span scan(String source, int start) {
        var span = scanInternal(source, start, 0, null, null);
        return new Span(span.value(), span.end());
    }

    static TemplateSpan scanTemplate(String source, int start, int nesting, TemplateBoundaries.Budget budget) {
        if (budget == null) throw new IllegalArgumentException("missing template budget");
        return scanInternal(source, start, nesting, budget, null);
    }

    private static TemplateSpan scanInternal(String source, int start, int nesting, TemplateBoundaries.Budget budget, Collector parts) {
        TemplateBoundaries.requireDepth(nesting);
        if (!hasOpener(source, start)) throw new IllegalArgumentException("E_PIPE_TEMPLATE_OPENER");
        String tag = "";
        int at = start + 2;
        if (source.charAt(start + 1) == '@') {
            int from = at;
            while (at < source.length() && source.charAt(at) != '|') {
                char ch = source.charAt(at);
                if (ch < 0x21 || ch > 0x7e || ch == '\\')
                    throw new IllegalArgumentException("E_PIPE_TEMPLATE_TAG_CHAR");
                if (at - from == MAX_TAG_BYTES)
                    throw new IllegalArgumentException("E_PIPE_TEMPLATE_FENCE_LIMIT");
                at++;
            }
            if (at == source.length()) throw new IllegalArgumentException("E_PIPE_TEMPLATE_OPENER");
            if (at == from) throw new IllegalArgumentException("E_PIPE_TEMPLATE_EMPTY_TAG");
            tag = source.substring(from, at++);
        }
        String close = tag + "|";
        String escapedClose = tag + "\\|";
        StringBuilder value = new StringBuilder();
        StringBuilder raw = null;
        while (at < source.length()) {
            if (source.startsWith(close, at)) {
                if (parts != null) {
                    parts.text.add(value.toString());
                    return new TemplateSpan("", at + close.length(), !parts.holes.isEmpty());
                }
                if (raw == null) return new TemplateSpan(value.toString(), at + close.length(), false);
                appendBacktickText(raw, value);
                return new TemplateSpan(raw.toString(), at + close.length(), true);
            }
            if (!tag.isEmpty() && source.startsWith(escapedClose, at)) {
                value.append(close);
                at += escapedClose.length();
                continue;
            }
            char ch = source.charAt(at);
            if (ch == '\\' && at + 1 < source.length()) {
                char next = source.charAt(at + 1);
                if (next == '\\' || next == '|' || next == '$') {
                    value.append(next);
                    at += 2;
                    continue;
                }
            }
            if (source.startsWith("${", at)) {
                // The static checked-provider entry point must never stringify holes.
                if (budget == null) throw new IllegalArgumentException("E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED");
                budget.hole();
                int end = TemplateBoundaries.holeEnd(source, at + 2, nesting + 1, budget, true);
                if (source.substring(at + 2, end).isBlank())
                    throw new IllegalArgumentException("empty template interpolation");
                if (parts != null) {
                    parts.text.add(value.toString());
                    parts.holes.add(new Hole(at + 2, end));
                    value.setLength(0);
                    at = end + 1;
                    continue;
                }
                if (raw == null) raw = new StringBuilder();
                appendBacktickText(raw, value);
                value.setLength(0);
                raw.append(source, at, end + 1);
                at = end + 1;
                continue;
            }
            value.append(ch);
            at++;
        }
        throw new IllegalArgumentException("E_PIPE_TEMPLATE_UNTERMINATED");
    }

    private static void appendBacktickText(StringBuilder out, CharSequence text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\\' || ch == '$' || ch == 0x60) out.append('\\');
            out.append(ch);
        }
    }
}
