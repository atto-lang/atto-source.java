package dev.oreslang.nodes;

import java.util.List;
import java.util.function.Function;

/** Bounded record construction for the synchronous console compatibility path. */
final class StaticStdioDisplay {
    static final int MAX_ARGUMENTS = 32;
    static final int MAX_UTF8_BYTES = 65536;

    private StaticStdioDisplay() {}

    static String format(List<?> args, boolean newline, boolean spaced,
                         Function<Object, String> display) {
        if (args.size() > MAX_ARGUMENTS) {
            throw new IllegalArgumentException("stdio display requires 0 to 32 values");
        }
        int remaining = MAX_UTF8_BYTES - (newline ? 1 : 0);
        StringBuilder record = new StringBuilder();
        for (int i = 0; i < args.size(); i++) {
            if (spaced && i != 0) {
                if (remaining == 0) throw overflow();
                remaining--;
                record.append(' ');
            }
            Object value = args.get(i);
            String rendered = value instanceof String s ? s : display.apply(value);
            remaining = charge(rendered, remaining);
            record.append(rendered);
        }
        if (newline) record.append('\n');
        return record.toString();
    }

    private static int charge(String text, int remaining) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int bytes;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    throw new IllegalArgumentException("malformed UTF-16 display text");
                }
                i++;
                bytes = 4;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("malformed UTF-16 display text");
            } else {
                bytes = c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
            }
            if (bytes > remaining) throw overflow();
            remaining -= bytes;
        }
        return remaining;
    }

    private static IllegalArgumentException overflow() {
        return new IllegalArgumentException("stdio display exceeds 65536 UTF-8 bytes");
    }
}
