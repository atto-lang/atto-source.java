package dev.oreslang.types;

/**
 * Import-free primitive type names (atto-spec automatic-prelude-v1). The lexer
 * resolves an alias once, so every later check and lowering sees one spelling.
 * An alias never changes the width.
 */
public final class PrimitiveSpelling {
    private PrimitiveSpelling() { }

    /** The one spelling this compiler uses; any other word is returned unchanged. */
    public static String canonical(String word) {
        return switch (word) {
            case "i64", "int64" -> "int";
            case "int8" -> "i8";
            case "int16" -> "i16";
            case "int32" -> "i32";
            case "uint8" -> "u8";
            case "uint16" -> "u16";
            case "uint32" -> "u32";
            case "uint", "uint64" -> "u64";
            case "boolean" -> "bool";
            default -> word;
        };
    }

    /** Whether a word, in either spelling, names a primitive integer or Boolean type. */
    public static boolean isTypeName(String word) {
        return switch (canonical(word)) {
            case "int", "i8", "i16", "i32", "u8", "u16", "u32", "u64", "bool" -> true;
            default -> false;
        };
    }
}
