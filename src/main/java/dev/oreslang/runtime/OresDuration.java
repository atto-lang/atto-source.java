package dev.oreslang.runtime;

/** The unsigned nanosecond representation of the core Duration scalar. */
public record OresDuration(long nanosBits) {
    public static final String TYPE_NAME = "$builtin$Duration";

    public static long nanosPerUnit(String unit) {
        return switch (unit) {
            case "ns" -> 1;
            case "us" -> 1_000;
            case "ms" -> 1_000_000;
            case "s" -> 1_000_000_000;
            case "min" -> 60_000_000_000L;
            case "h" -> 3_600_000_000_000L;
            default -> 0;
        };
    }

    public long schedulerNanos() {
        if (nanosBits < 0) {
            throw new IllegalArgumentException("E_DURATION_RANGE: duration exceeds the JVM monotonic timer range");
        }
        return nanosBits;
    }

    @Override public String toString() {
        return Long.toUnsignedString(nanosBits) + "ns";
    }
}
