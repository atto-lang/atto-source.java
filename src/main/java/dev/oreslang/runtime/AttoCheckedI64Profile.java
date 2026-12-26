package dev.oreslang.runtime;

import dev.oreslang.parser.Lexer;

/**
 * Checked-i64 source admission. Canonical .atto code units are checked by
 * default; historical .ores units retain wrapping arithmetic unless the exact
 * first-line directive explicitly selects the checked profile.
 * Source identity comes from the trusted compiler's code-unit path or name,
 * never from a guest-declared namespace or untrusted runtime argument.
 *
 * <p>Like the JavaScript program-v2 scanner, only actual line comments can
 * select/reject a directive. Quoted text and nested block comments never do.
 * Unknown, displaced or duplicate directives fail closed before typechecking.
 */
public final class AttoCheckedI64Profile {
    private static final String DIRECTIVE = "// oreslang:checked-i64-v1\n";
    private static final String PREFIX = "oreslang:checked-i64";

    private AttoCheckedI64Profile() { }

    public static boolean select(String source) {
        return select(source, null);
    }

    public static boolean select(String source, String codeUnitId) {
        if (source == null) throw new IllegalArgumentException("null Atto source");
        boolean enabled = source.startsWith(DIRECTIVE);
        // Avoid a second tokenization for ordinary units and a lone valid header.
        if (source.indexOf(PREFIX, enabled ? DIRECTIVE.length() : 0) >= 0) {
            Lexer.visitLineComments(source, start -> {
                if (enabled && start == 0) return;
                int marker = start + 2;
                while (marker < source.length() && " \t\u000b\f".indexOf(source.charAt(marker)) >= 0) marker++;
                if (source.startsWith(PREFIX, marker)) {
                    throw new IllegalArgumentException(
                            "checked-i64-v1: malformed, duplicated, displaced or unsupported directive");
                }
            });
        }
        // Only the complete canonical source extension enables this by default.
        // Relative or absolute code-unit names are supplied by the trusted host
        // parse boundary; source text cannot masquerade as a filename.
        return enabled || (codeUnitId != null && codeUnitId.endsWith(".atto"));
    }
}
