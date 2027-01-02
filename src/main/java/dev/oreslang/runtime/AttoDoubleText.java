package dev.oreslang.runtime;

/**
 * The text of a double: the shortest digits that read back as the same number,
 * always with a decimal point. atto-spec decisions/2026-12-31-double-text-and-mixing.md.
 */
public final class AttoDoubleText {
    private AttoDoubleText() {}

    public static String of(double value) {
        if (Double.isNaN(value)) return "NaN";
        if (Double.isInfinite(value)) return value > 0 ? "Infinity" : "-Infinity";
        String sign = Double.doubleToRawLongBits(value) < 0 ? "-" : "";
        double size = Math.abs(value);
        if (size == 0) return sign + "0.0";

        // Double.toString has the right digits, except that it never looks for a single one.
        String java = Double.toString(size);
        int mark = java.indexOf('E');
        String plain = mark < 0 ? java : java.substring(0, mark);
        int point = plain.indexOf('.');
        String digits = plain.substring(0, point) + plain.substring(point + 1);
        // The value is 0.DIGITS times ten to the power of `power`.
        int power = point + (mark < 0 ? 0 : Integer.parseInt(java.substring(mark + 1)));
        int start = 0;
        while (digits.charAt(start) == '0') start++;
        int end = digits.length();
        while (digits.charAt(end - 1) == '0') end--;
        digits = digits.substring(start, end);
        power -= start;
        if (digits.length() == 2) {
            int down = digits.charAt(0) - '0';
            boolean upFirst = digits.charAt(1) >= '5';
            for (int digit : upFirst ? new int[] {down + 1, down} : new int[] {down, down + 1}) {
                if (Double.parseDouble(digit + "e" + (power - 1)) == size) {
                    digits = digit == 10 ? "1" : Integer.toString(digit);
                    if (digit == 10) power++;
                    break;
                }
            }
        }

        if (size >= 1.0e16 || size < 1.0e-4) {
            String rest = digits.length() == 1 ? "0" : digits.substring(1);
            return sign + digits.charAt(0) + "." + rest + "e" + (power - 1);
        }
        if (power <= 0) return sign + "0." + "0".repeat(-power) + digits;
        if (digits.length() <= power) return sign + digits + "0".repeat(power - digits.length()) + ".0";
        return sign + digits.substring(0, power) + "." + digits.substring(power);
    }
}
