package dev.oreslang.parser;

import java.util.regex.Pattern;

/** Independent ordered regex oracle for raw static text, including malformed source. */
public final class PipeTemplateRawRefinementWitness {
    private enum Status { CLOSE, HOLE, EOF }
    private record Expected(Status status, String value, int end) { }
    private static int checked, closes, holes, eofs;
    private static Expected oracle(String raw, Pattern rule, String tag) {
        var matcher = rule.matcher(raw);
        var value = new StringBuilder();
        int at = 0;
        while (at < raw.length()) {
            matcher.region(at, raw.length());
            if (!matcher.lookingAt() || matcher.end() <= at) throw new AssertionError("oracle progress");
            at = matcher.end();
            if (matcher.group(1) != null) return new Expected(Status.CLOSE, value.toString(), at);
            if (matcher.group(2) != null) value.append(tag).append('|');
            else if (matcher.group(3) != null) value.append(matcher.group(3).charAt(1));
            else if (matcher.group(4) != null) return new Expected(Status.HOLE, "", 0);
            else value.append(matcher.group(5));
        }
        return new Expected(Status.EOF, "", 0);
    }
    private static void require(boolean ok, String source) {
        if (!ok) throw new AssertionError("case " + checked + ": " + source);
    }
    private static void compare(String raw, String tag, Pattern rule) {
        var expected = oracle(raw, rule, tag);
        String prefix = tag.isEmpty() ? "@|" : "@@" + tag + "|";
        String source = prefix + raw;
        checked++;
        switch (expected.status()) {
            case CLOSE -> closes++;
            case HOLE -> holes++;
            case EOF -> eofs++;
        }
        try {
            var actual = PipeTemplateText.scan(source, 0);
            require(expected.status() == Status.CLOSE && actual.value().equals(expected.value())
                    && actual.end() == prefix.length() + expected.end(), source);
        } catch (IllegalArgumentException e) {
            require((expected.status() == Status.HOLE && e.getMessage().equals("E_PIPE_TEMPLATE_INTERPOLATION_UNSUPPORTED"))
                    || (expected.status() == Status.EOF && e.getMessage().equals("E_PIPE_TEMPLATE_UNTERMINATED")), source);
        }
        if (expected.status() == Status.HOLE) return;
        try {
            var dynamic = PipeTemplateText.scanTemplate(source, 0, 0, new TemplateBoundaries.Budget());
            require(expected.status() == Status.CLOSE && !dynamic.dynamic()
                    && dynamic.value().equals(expected.value()) && dynamic.end() == prefix.length() + expected.end(), source);
        } catch (IllegalArgumentException e) {
            require(expected.status() == Status.EOF && e.getMessage().equals("E_PIPE_TEMPLATE_UNTERMINATED"), source);
        }
    }
    private static void enumerate(String raw, int depth, String tag, Pattern rule) {
        compare(raw, tag, rule);
        compare(raw + tag + "|;tail", tag, rule);
        if (depth > 0) for (char c : "ab|\\${".toCharArray()) enumerate(raw + c, depth - 1, tag, rule);
    }
    public static void main(String[] args) {
        for (String tag : new String[]{"", "a", "aa", "ab", "ba", "333", "<<EOF", "###", "${", "{", "$", "a$a"}) {
            String close = Pattern.quote(tag + "|");
            String escaped = tag.isEmpty() ? "(?!)" : Pattern.quote(tag + "\\|");
            Pattern rule = Pattern.compile("(" + close + ")|(" + escaped + ")|(\\\\[\\\\|$])|(\\$\\{)|([\\s\\S])");
            enumerate("", 5, tag, rule);
        }
        require(checked == 223944 && closes == 105702 && holes == 21053 && eofs == 97189, "aggregate");
        System.out.printf("PASS %d raw cases: close=%d hole=%d eof=%d%n", checked, closes, holes, eofs);
    }
}
