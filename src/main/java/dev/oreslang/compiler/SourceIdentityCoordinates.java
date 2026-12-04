package dev.oreslang.compiler;

/** Maps an immutable logical source snapshot's UTF-16 offsets to 1-based scalar coordinates.
 *  Compiler-host helper; callers must supply offsets from the same parsed snapshot.
 */
final class SourceIdentityCoordinates {
    private SourceIdentityCoordinates() {}
    record Position(long line, long column) {}

    static Position at(String source, int offset) {
        if (source == null || offset < 0 || offset > source.length()) throw invalid();
        long line = 1, column = 1;
        Position result = null;
        for (int i = 0; i <= source.length();) {
            if (i == offset) result = new Position(line, column);
            if (i == source.length()) break;
            char c = source.charAt(i++);
            if (c == '\r') {
                // A CRLF is one logical newline, not two source positions.
                if (i == source.length() || source.charAt(i) != '\n') throw invalid();
                i++;
                line++; column = 1;
            } else if (c == '\n') {
                line++; column = 1;
            } else if (Character.isHighSurrogate(c)) {
                if (i == source.length() || !Character.isLowSurrogate(source.charAt(i))) throw invalid();
                i++; column++;
            } else if (Character.isLowSurrogate(c)) {
                throw invalid();
            } else {
                column++;
            }
            if (line > 0xffffffffL || column > 0xffffffffL) throw invalid();
        }
        // Reject offsets inside surrogate pairs and CRLF, and invalid scalars anywhere.
        if (result == null) throw invalid();
        return result;
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid logical source snapshot or coordinate offset");
    }
}
