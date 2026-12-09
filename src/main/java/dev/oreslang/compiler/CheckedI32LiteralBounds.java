package dev.oreslang.compiler;

/** Pure admission of a unary-minus literal as a signed i32 bound. */
final class CheckedI32LiteralBounds {
    private CheckedI32LiteralBounds() {}

    static Long negatedMagnitude(Object value) {
        if (!(value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long)) return null;
        long magnitude = ((Number) value).longValue();
        // Match the checked expression special case for the signed minimum.
        if (magnitude == 2147483648L && value instanceof Long) return (long) Integer.MIN_VALUE;
        if (magnitude < 0 || magnitude > Integer.MAX_VALUE) return null;
        return -magnitude;
    }
}
