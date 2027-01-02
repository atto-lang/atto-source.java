package dev.oreslang.types;

/**
 * The value range of each integer type. {@code int}, {@code i64} and {@code bigint} use the whole carrier.
 * A {@code u64} above the largest {@code int} has no carrier here, so producing one is an overflow.
 */
public final class IntegerWidths {
    /** Marks an arithmetic result that must fit a sized type: {@code $sized_result:i32}. */
    private static final String RESULT = "$sized_result:";

    private IntegerWidths() { }

    public static boolean isInteger(String type) {
        return switch (type) {
            case "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "int", "uint", "bigint" -> true;
            default -> false;
        };
    }

    public static boolean fits(String type, long value) {
        return switch (type) {
            case "i8" -> value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE;
            case "i16" -> value >= Short.MIN_VALUE && value <= Short.MAX_VALUE;
            case "i32" -> value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE;
            case "u8" -> value >= 0 && value <= 0xffL;
            case "u16" -> value >= 0 && value <= 0xffffL;
            case "u32" -> value >= 0 && value <= 0xffffffffL;
            case "u64", "uint" -> value >= 0;
            default -> true;
        };
    }

    public static String resultOperator(String type) {
        return RESULT + type;
    }

    /** The sized type that the operator checks for, or null for any other operator. */
    public static String resultType(String operator) {
        return operator.startsWith(RESULT) ? operator.substring(RESULT.length()) : null;
    }
}
