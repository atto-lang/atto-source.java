package dev.oreslang.config;

import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;
import org.tomlj.TomlTable;

/**
 * The {@code [toolchain]} table of a manifest (atto-spec toolchain-requirements-v1).
 * Only its form is checked. The versions are not compared: {@code attoc} names
 * another compiler than this one.
 */
final class ToolchainTable {
    private static final List<String> SIGNS = List.of(">=", "<=", ">", "<", "=", "~", "^");

    private ToolchainTable() { }

    /** What is wrong with the value of {@code toolchain}, or null. An absent table is fine. */
    static String problem(Object value) {
        if (value == null) return null;
        if (!(value instanceof TomlTable table)) return "[toolchain] must be a table";
        for (String key : table.keySet()) {
            if (!key.equals("attoc") && !key.equals("atto")) {
                return "unknown [toolchain] key '" + key + "'; only attoc and atto are allowed";
            }
            if (!(table.get(List.of(key)) instanceof String wanted) || !requirement(wanted)) {
                return "[toolchain]." + key + " needs a version requirement, such as \"^0.2\", \">=0.2, <0.4\", "
                        + "\"1.26\" or \"0.2.5\"";
            }
        }
        return null;
    }

    static boolean requirement(String text) {
        text = text.strip();
        if (wildcard(text) || text.equals("latest")) return true;
        String[] parts = text.split(",", -1);
        return parts.length <= 32 && Arrays.stream(parts).allMatch(part -> {
            String rest = withoutSpaces(part);
            String sign = SIGNS.stream().filter(rest::startsWith).findFirst().orElse("");
            return version(withoutSpaces(rest.substring(sign.length())));
        });
    }

    private static String withoutSpaces(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == ' ') start++;
        while (start < end && text.charAt(end - 1) == ' ') end--;
        return text.substring(start, end);
    }

    /**
     * One to three numbers, of which the last ones may be {@code *}. Only three numbers can
     * have a prerelease and build metadata.
     */
    private static boolean version(String text) {
        String[] built = text.split("\\+", 2);
        String[] released = built[0].split("-", 2);
        String[] parts = released[0].split("\\.", -1);
        int count = 0;
        while (count < parts.length && number(parts[count])) count++;
        return count > 0 && parts.length <= 3
                && Arrays.stream(parts, count, parts.length).allMatch(ToolchainTable::wildcard)
                && (count == 3 || built.length + released.length == 2)
                && (released.length == 1 || words(released[1], part -> !extraZero(part)))
                && (built.length == 1 || words(built[1], part -> true));
    }

    private static boolean words(String text, Predicate<String> allowed) {
        return Arrays.stream(text.split("\\.", -1)).allMatch(part -> !part.isEmpty() && allowed.test(part)
                && part.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '-'));
    }

    private static boolean wildcard(String text) {
        return text.equals("*") || text.equals("x") || text.equals("X");
    }

    private static boolean digits(String text) {
        return !text.isEmpty() && text.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private static boolean extraZero(String text) {
        return text.length() > 1 && text.startsWith("0") && digits(text);
    }

    private static boolean number(String text) {
        if (!digits(text) || extraZero(text)) return false;
        try {
            Long.parseUnsignedLong(text);
            return true;
        } catch (NumberFormatException tooLarge) {
            return false;
        }
    }
}
