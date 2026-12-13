package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

/**
 * Pending inferred callable exclusion obligations for generics that flow into
 * ordinary Channel<T> payloads. The current compiler permits local Future/Rc
 * payloads; cross-domain transport is governed separately. These are target
 * regression cases, not a claim that inference is implemented.
 */
final class ChannelGenericDataConstraintTest {
    private static IllegalArgumentException rejected(String source) {
        return assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
    }

    private static void assertCallableRejected(String source) {
        IllegalArgumentException error = rejected(source);
        assertTrue(
                error.getMessage().contains("cannot transport functions"),
                () -> "expected callable channel diagnostic, got: " + error.getMessage());
    }

    @Test
    void genericFunctionInternalChannelRejectsCallableSubstitution() {
        assertCallableRejected("""
                fnc channel_user<T>(T value): void {
                  val Channel<T> values = Channel.new<T>(1);
                  return;
                }

                fnc bad(Fnc<int, int> pending): void {
                  channel_user(pending);
                  return;
                }
                """);
    }

    @Test
    void transitiveGenericWrapperInheritsLaterDeclaredChannelObligation() {
        assertCallableRejected("""
                fnc wrapper<T>(T value): void {
                  channel_user(value);
                  return;
                }

                fnc channel_user<T>(T value): void {
                  val Channel<T> values = Channel.new<T>(1);
                  return;
                }

                fnc bad(Fnc<int, int> pending): void {
                  wrapper(pending);
                  return;
                }
                """);
    }

    @Test
    void genericReturnChannelRejectsUnsafeBindingEvenWhenResultIsDiscarded() {
        assertCallableRejected("""
                fnc make_channel<T>(T value): Channel<T> {
                  return Channel.new<T>(1);
                }

                fnc bad(Fnc<int, int> pending): void {
                  make_channel(pending);
                  return;
                }
                """);
    }

    @Test
    void classChannelFieldConstrainsConcreteNominalInstantiation() {
        assertCallableRejected("""
                define class Box<T> as
                  val Channel<T> values;
                end

                fnc bad(): void {
                  new Box<Fnc<int, int>>();
                  return;
                }
                """);
    }

    @Test
    void nestedNominalWrapperPropagatesClassChannelRequirement() {
        assertCallableRejected("""
                define class Box<T> as
                  val Channel<T> values;
                end

                define class Envelope<T> as
                  val Box<T> box;
                end

                fnc bad(Envelope<Fnc<int, int>> value): void {
                  return;
                }
                """);
    }

    @Test
    void nestedCallableSubstitutionsStayRejected() {
        assertCallableRejected("""
                fnc channel_user<T>(T value): void {
                  val Channel<T> values = Channel.new<T>(1);
                  return;
                }

                fnc bad(Option<Fnc<int, int>> pending): void {
                  channel_user(pending);
                  return;
                }
                """);
    }

    @Test
    void instanceMethodInternalChannelConstrainsClassGenericAtCall() {
        assertCallableRejected("""
                define class Worker<T> as
                  use(T value): void {
                    val Channel<T> values = Channel.new<T>(1);
                    return;
                  }
                end

                fnc bad(Worker<Fnc<int, int>> worker, Fnc<int, int> pending): void {
                  worker.use(pending);
                  return;
                }
                """);
    }

    @Test
    void inferredConstructorBindingHonorsConstructorChannelObligation() {
        assertCallableRejected("""
                define class Maker<T> as
                  constructor(T seed) {
                    val Channel<T> values = Channel.new<T>(1);
                    return;
                  }
                end

                fnc bad(Fnc<int, int> pending): void {
                  new Maker<>(pending);
                  return;
                }
                """);
    }

    @Test
    void scalarAndNestedDataSubstitutionsRemainLegal() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                fnc channel_user<T>(T value): void {
                  val Channel<T> values = Channel.new<T>(1);
                  return;
                }

                fnc ok(): void {
                  channel_user(7);
                  val Option<int> maybe = Some(9);
                  channel_user(maybe);
                  val Result<int, string> result = Ok(11);
                  channel_user(result);
                  return;
                }
                """)));
    }

    @Test
    void safeOverloadDoesNotInheritDifferentArityConstraint() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                fnc route<T>(T value): void {
                  val Channel<T> values = Channel.new<T>(1);
                  return;
                }

                fnc route<T>(T left, T right): void {
                  return;
                }

                fnc ok(Fnc<int, int> pending): void {
                  route(pending, pending);
                  return;
                }
                """)));
    }

    @Test
    void genericClassWithDataBindingRemainsUsableAsAType() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Box<T> as
                  val Channel<T> values;
                end

                fnc consume(Box<int> box): void {
                  return;
                }
                """)));
    }

    @Test
    void localCapabilitySubstitutionsRemainLegal() {
        for (String type : new String[] {"Future<int>", "Rc<int>"}) {
            assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                    fnc channel_user<T>(T value): void {
                      val Channel<T> values = Channel.new<T>(1);
                      return;
                    }

                    fnc ok(%s pending): void {
                      channel_user(pending);
                      return;
                    }
                    """.formatted(type))), "local channel may carry " + type);
        }
    }
}
