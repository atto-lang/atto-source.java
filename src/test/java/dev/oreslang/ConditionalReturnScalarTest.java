package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ConditionalReturnScalarTest {
    private static long run(String source) {
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            return context.eval("ores", source).asLong();
        }
    }

    @Test void implicitIntegerAliases() {
        for (String marker : new String[]{"^?", "return?"}) {
            assertEquals(-42, run("pub fnc main(): int { "+marker+" 0; "+marker+" -42; return 1; }"));
        }
    }

    @Test void implicitBooleanAliases() {
        for (String marker : new String[]{"^?", "return?"}) {
            assertEquals(42, run("fnc choose(): bool { "+marker+" false; "+marker+" true; return false; } "
                    +"pub fnc main(): int { if choose() then return 42; fi return 1; }"));
        }
    }

    @Test void explicitSelectorsAndFallthrough() {
        for (String marker : new String[]{"^?=", "return?="}) {
            assertEquals(0, run("pub fnc main(): int { "+marker+"0 42; "+marker+"0 0; return 1; }"));
            assertEquals(42, run("fnc candidate(): int { return 42; } pub fnc main(): int { "
                    +marker+"[1,42] 7; "+marker+"[1,42] candidate(); return 1; }"));
            assertEquals(42, run("fnc choose(): bool { "+marker+"false false; return true; } "
                    +"pub fnc main(): int { if choose() then return 1; fi return 42; }"));
        }
    }

    @Test void malformedAndUnsupportedMarkers() {
        for (String statement : new String[]{
                "^ ? 42;", "return ? 42;", "^? = 42 42;", "return? = 42 42;",
                "^?=[] 42;", "return?=[42,42] 42;", "^?=[1,true] 42;",
                "^?=[1,] 42;", "^?;", "^? \"yes\";", "^? candidate();",
                "val x = ^? 42;"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse("pub fnc main(): int { "+statement+" return 1; }"), statement);
        }
    }

    @Test void checkedTypeAndReturnBoundaries() {
        for (String statement : new String[]{"^? true;", "^?=[true] 42;", "return?=42 false;"}) {
            assertThrows(RuntimeException.class,
                    () -> run("pub fnc main(): int { "+statement+" return 1; }"), statement);
        }
    }
}
