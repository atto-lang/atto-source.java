package dev.oreslang.parser;

/** Bounded source preview using the real compiler lexer, not ordinary guest parsing. */
public final class ArchitectureMetadataInspection {
    private ArchitectureMetadataInspection() {}
    public static String inspect(String source) {
        if (source == null || source.isEmpty() || source.length() > 32768 || source.replace("\r\n", "").contains("\r") ||
                source.chars().anyMatch(c -> !(c == 9 || c == 10 || c == 13 || (c >= 32 && c <= 126))))
            throw new IllegalArgumentException("E_ARCH_METADATA: unsupported source");
        return ArchitectureMetadata.canonicalTokens(new Lexer(source).scan());
    }
}
