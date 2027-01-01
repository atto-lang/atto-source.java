package dev.oreslang.config;

import java.util.Arrays;

/**
 * A range that an app may write in [dependencies]: {@code ^1.4.2}, {@code ~1.4.2} or
 * {@code >=1.4.2 <3.0.0}. It holds from the first version up to, not including, the second.
 */
record VersionRange(int[] from, int[] to) {
    /** Null when the text is not a range, which includes one that accepts nothing. */
    static VersionRange parse(String text) {
        int space = text.indexOf(' ');
        if (space >= 0) {
            if (!text.startsWith(">=") || !text.startsWith("<", space + 1)) return null;
            return of(numbers(text.substring(2, space)), numbers(text.substring(space + 2)));
        }
        if (!text.startsWith("^") && !text.startsWith("~")) return null;
        int[] from = numbers(text.substring(1));
        if (from == null) return null;
        // "^" keeps the first number that is not zero, and "~" keeps major and minor.
        int kept = text.startsWith("~") || (from[0] == 0 && from[1] != 0) ? 1 : from[0] != 0 ? 0 : 2;
        int[] to = new int[3];
        System.arraycopy(from, 0, to, 0, kept);
        to[kept] = from[kept] + 1;
        return of(from, to);
    }

    boolean contains(String version) {
        int[] numbers = numbers(version);
        return numbers != null && Arrays.compare(from, numbers) <= 0 && Arrays.compare(numbers, to) < 0;
    }

    private static VersionRange of(int[] from, int[] to) {
        return from == null || to == null || Arrays.compare(from, to) >= 0 ? null : new VersionRange(from, to);
    }

    private static int[] numbers(String version) {
        if (!PackageGraph.validVersion(version)) return null;
        return Arrays.stream(version.split("\\.")).mapToInt(Integer::parseInt).toArray();
    }
}
