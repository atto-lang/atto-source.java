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

    @Test void concreteProducerReturnCannotRetagKnownChannel() {
        var source = """
            fnc create(): Channel<i8> {
                return Channel.new<i8>(1);
            }
            fnc compute(): int {
                val alias = create();
                val Channel<%s> incoming = alias;
                return 9;
            }
            """;
        pair(source.formatted("i8"), source.formatted("int"));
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

    @Test void proceduralSelectAliasRetainsWidthWithValidVoidArms() {
        String source = """
            async fnc compute(): void {
                val original = Channel.new<i8>(1);
                val first = original;
                val second = first;
                do select {
                    case writech second, %s: { return; }
                    default: { return; }
                }
                return;
            }
            """;
        pair(source.formatted("-128"), source.formatted("-129"));
        pair(source.formatted("127"), source.formatted("128"));
    }

    @Test void genericIdentityTransportCannotRetagKnownChannel() {
        var source = """
            fnc carry<T>(Channel<T> input): Channel<T> {
                return input;
            }
            fnc compute(): int {
                val Channel<i8> original = Channel.new<i8>(1);
                val Channel<%s> view = carry<i8>(original);
                return 9;
            }
            """;
        pair(source.formatted("i8"), source.formatted("int"));
    }

    @Test void explicitGenericSlotCannotRetagArgumentEvenWhenResultDiscarded() {
        var source = """
            fnc consume<T>(Channel<T> input): void { return; }
            fnc compute(): int {
                val original = Channel.new<i8>(1);
                consume<%s>(original);
                return 9;
            }
            """;
        pair(source.formatted("i8"), source.formatted("int"));
    }

    @Test void sameGenericSlotCannotMixKnownWidths() {
        var source = """
            fnc consume<T>(Channel<T> first, Channel<T> second): void { return; }
            fnc compute(): int {
                val first = Channel.new<i8>(1);
                val second = Channel.new<%s>(1);
                consume<i8>(first, second);
                return 9;
            }
            """;
        pair(source.formatted("i8"), source.formatted("int"));
    }

    @Test void enclosingGenericCannotEraseKnownConcreteInputWidth() {
        var source = """
            fnc consume<T>(Channel<T> input): void { return; }
            fnc compute<U>(U marker): int {
                val original = Channel.new<i8>(1);
                consume<%s>(original);
                return 9;
            }
            """;
        pair(source.formatted("i8"), source.formatted("int"));
    }

    @Test void implicitMethodCannotBorrowRootFunctionWidthWitness() {
        var source = """
            fnc producer(): Channel<i8> { return Channel.new<i8>(1); }
            define class Box as
              pub producer(): Channel<int> { return Channel.new<int>(1); }
              pub compute(): int {
                val Channel<int> result = %s;
                return 9;
              }
            end
            """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source.formatted("self.producer()")));
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source.formatted("producer()")));
    }

    @Test void genericIdentityTransportPreservesWriteWidth() {
        var source = """
            fnc carry<T>(Channel<T> input): Channel<T> {
                return input;
            }
            fnc compute(): int {
                val original = Channel.new<i8>(1);
                val transported = carry<i8>(original);
                writech transported, %s;
                return 9;
            }
            """;
        pair(source.formatted("127"), source.formatted("128"));
    }

    @Test void genericChannelInputsMustAgreeWithAnExplicitWidth() {
        String source = """
            fnc carry<T>(Channel<T> input): Channel<T> { return input; }
            fnc compute(): int {
                val original = Channel.new<i8>(1);
                val output = carry<%s>(original);
                return 42;
            }
            """;
        pair(source.formatted("i8"), source.formatted("int"));
    }

    @Test void genericChannelInputsMustAgreeWithinOneSlot() {
        String source = """
            fnc choose<T>(Channel<T> first, Channel<T> second, T seed): Channel<T> { return first; }
            fnc compute(): int {
                val first = Channel.new<int>(1);
                val second = Channel.new<%s>(1);
                val output = choose(first, second, 42);
                return 42;
            }
            """;
        pair(source.formatted("int"), source.formatted("i8"));
    }

    @Test void independentGenericChannelSlotsMayHaveDifferentWidths() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto("""
            fnc choose<T, U>(Channel<T> first, Channel<U> second): Channel<T> { return first; }
            fnc compute(): int {
                val first = Channel.new<i8>(1);
                val second = Channel.new<int>(1);
                val output = choose<i8, int>(first, second);
                return 42;
            }
            """));
    }
}
