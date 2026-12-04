package dev.oreslang.compiler;

import java.util.Arrays;

/** Immutable compiler-host coordinate index; offsets refer to this exact snapshot. */
final class SourceIdentityCoordinateIndex {
    // Implementation budget, not part of the UUID encoding profile.
    static final int MAX_SOURCE_UNITS = 1 << 22;
    private final String source;
    private final int[] lines, supplementary;

    SourceIdentityCoordinateIndex(String source) {
        if (source == null || source.length() > MAX_SOURCE_UNITS) throw invalid();
        this.source = source;
        int lineCount = 1, supplementaryCount = 0;
        for (int i = 0; i < source.length();) {
            char c = source.charAt(i++);
            if (c == '\r') {
                if (i == source.length() || source.charAt(i++) != '\n') throw invalid();
                lineCount++;
            } else if (c == '\n') lineCount++;
            else if (Character.isHighSurrogate(c)) {
                if (i == source.length() || !Character.isLowSurrogate(source.charAt(i++))) throw invalid();
                supplementaryCount++;
            } else if (Character.isLowSurrogate(c)) throw invalid();
        }
        lines = new int[lineCount];
        supplementary = new int[supplementaryCount];
        int l = 1, s = 0;
        for (int i = 0; i < source.length();) {
            char c = source.charAt(i++);
            if (c == '\r') { i++; lines[l++] = i; }
            else if (c == '\n') lines[l++] = i;
            else if (Character.isHighSurrogate(c)) { supplementary[s++] = i - 1; i++; }
        }
    }

    SourceIdentityCoordinates.Position at(int offset) {
        if (offset < 0 || offset > source.length()) throw invalid();
        if (offset < source.length() && (Character.isLowSurrogate(source.charAt(offset))
                || (offset > 0 && source.charAt(offset) == '\n' && source.charAt(offset - 1) == '\r'))) throw invalid();
        int line = Arrays.binarySearch(lines, offset);
        if (line < 0) line = -line - 2;
        int start = lines[line];
        int extra = lowerBound(supplementary, offset) - lowerBound(supplementary, start);
        return new SourceIdentityCoordinates.Position(line + 1L, offset - start - extra + 1L);
    }

    private static int lowerBound(int[] a, int value) {
        int low = 0, high = a.length;
        while (low < high) {
            int mid = low + (high - low) / 2;
            if (a[mid] < value) low = mid + 1; else high = mid;
        }
        return low;
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid source coordinate index snapshot or offset");
    }
}
