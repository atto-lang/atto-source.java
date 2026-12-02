package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Regression for the executed #2280 external channel-width audit. */
final class InferredChannelWidthTest {
    private static void pair(String good, String bad) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(good),
                "same-shape positive control must compile");
        var e = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(bad),
                "width-changing negative unexpectedly admitted");
        assertTrue(e.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES")
                || e.getMessage().contains("ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE")
                || e.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"),
                "unrelated rejection: " + e.getMessage());
    }

    @Test void inferredAliasWrite() {
        var source = """
            fnc compute(): int {
                val Channel<i8> incoming = Channel.new<i8>(1);
                val alias = incoming;
                writech alias, %s;
                return 9;
            }
            """;
        pair(source.formatted("127"), source.formatted("128"));
    }

    @Test void inferredFactoryWrite() {
        var source = """
            fnc compute(): int {
                val incoming = Channel.new<i8>(1);
                writech incoming, %s;
                return 9;
            }
            """;
        pair(source.formatted("127"), source.formatted("128"));
    }

    @Test void inferredAliasRetag() {
        var source = """
            fnc compute(): int {
                val Channel<i8> incoming = Channel.new<i8>(1);
                val alias = incoming;
                val Channel<%s> view = alias;
                return 9;
            }
            """;
        pair(source.formatted("i8"), source.formatted("int"));
    }

    @Test void parameterBoundary() {
        var source = """
            fnc consume(Channel<i8> incoming): int {
                return 9;
            }
            fnc compute(): int {
                val Channel<%s> incoming = Channel.new<%s>(1);
                return consume(incoming);
            }
            """;
        pair(source.formatted("i8", "i8"), source.formatted("int", "int"));
    }

    @Test void returnBoundary() {
        var source = """
            fnc create(): Channel<i8> {
                val Channel<%s> incoming = Channel.new<%s>(1);
                return incoming;
            }
            """;
        pair(source.formatted("i8", "i8"), source.formatted("int", "int"));
    }

    @Test void concreteMethodBoundaryThroughInferredAlias() {
        var source = """
            define class Gateway as
                pub static fnc accept(Channel<int> target): void { return; }
                pub send(Channel<int> target): void { return; }
            end
            fnc compute(): void {
                val original = Channel.new<%1$s>(1);
                val alias = original;
                %2$s;
            }
            """;
        for (String call : new String[] {"Gateway.accept(alias)", "new Gateway().send(alias)"}) {
            pair(source.formatted("int", call), source.formatted("i8", call));
        }
    }

    @Test void twoHopAliasSelectWrite() {
        var source = """
            fnc compute(): int {
                val original = Channel.new<i8>(1);
                val first = original;
                val second = first;
                do select {
                    case writech second, %s: { return 7; }
                    default: { return 9; }
                }
                return 9;
            }
            """;
        pair(source.formatted("-128"), source.formatted("-129"));
    }
}
