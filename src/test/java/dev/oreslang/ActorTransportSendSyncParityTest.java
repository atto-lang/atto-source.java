package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Actor mailbox capability transport is distinct from Send/Sync and from
 * the frozen-data completion path of actor callables.
 */
final class ActorTransportSendSyncParityTest {
    @Test
    void concreteActorRefsRemainLegalAsMailboxRoutingCapabilities() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define actor Endpoint as
                  receive(ActorMail<String> mail): void { return; }
                end

                define actor Router as
                  receive(ActorMail<ActorRef<Router>> mail): void { return; }
                end

                actor fnc forward(ActorRef<Router> target): void { return; }
                """)));
    }

    @Test
    void untrustedMailboxesRejectActorRefsIncludingNestedReferences() {
        for (String payload : new String[] {
                "ActorRef<Worker>",
                "Option<ActorRef<Worker>>",
                "List<ActorRef<Worker>>",
                "Result<int, ActorRef<Worker>>"
        }) {
            String source = """
                    define actor Endpoint as
                      receive(ActorMail<String> mail): void { return; }
                    end

                    define untrusted actor Worker as
                      receive(ActorMail<%s> mail): void { return; }
                    end
                    """.formatted(payload);
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> TypeChecker.check(Parser.parse(source)), payload);
            assertTrue(error.getMessage().contains("cannot transport ActorRef to an untrusted actor"),
                    error.getMessage());
        }
    }

    @Test
    void trustedActorMailboxesRetainExplicitActorRefRouting() {
        for (String actorKeyword : new String[] { "actor", "isoactor" }) {
            String source = """
                    define actor Endpoint as
                      receive(ActorMail<String> mail): void { return; }
                    end

                    define %s Router as
                      receive(ActorMail<ActorRef<Router>> mail): void { return; }
                    end
                    """.formatted(actorKeyword);
            assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(source)), actorKeyword);
        }
    }

    @Test
    void unknownActorRefTargetCannotForgeRoutingCapability() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define actor Router as
                          receive(ActorMail<ActorRef<MissingActor>> mail): void { return; }
                        end
                        """)));
        assertTrue(error.getMessage().contains("not a known actor class"),
                error.getMessage());
    }

    @Test
    void nestedUnknownActorRefTargetCannotForgeRoutingCapability() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define actor Router as
                          receive(ActorMail<Option<ActorRef<MissingActor>>> mail): void {
                            return;
                          }
                        end
                        """)));
        assertTrue(error.getMessage().contains("not a known actor class"),
                error.getMessage());
    }

    @Test
    void liveActorRefsCannotLeakThroughFrozenCallableCompletions() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define actor Endpoint as
                          receive(ActorMail<String> mail): void { return; }
                        end

                        actor fnc leak(ActorRef<Endpoint> ref): ActorRef<Endpoint> {
                          return ref;
                        }
                        """)));
        assertTrue(error.getMessage().contains("cannot return live ActorRef"),
                error.getMessage());
    }

    @Test
    void nestedLiveCapabilitiesCannotLeakThroughFrozenCallableCompletions() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define actor Endpoint as
                          receive(ActorMail<String> mail): void { return; }
                        end

                        actor fnc leak(): Option<List<ActorRef<Endpoint>>> {
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("cannot return live ActorRef"),
                error.getMessage());
    }

    @Test
    void sourceLevelActorMailNeverBecomesOrdinaryWireData() {
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                actor fnc invalid(ActorMail<int> envelope): void { return; }
                """)));
    }

    @Test
    void taskMayCopyAnActorReferenceButAnActorMayNotReceiveAChannel() throws Exception {
        var constructor = TypeChecker.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        var checker = constructor.newInstance();
        var validate = TypeChecker.class.getDeclaredMethod("validateAsyncBoundaryType",
                dev.oreslang.types.Types.Type.class, boolean.class, String.class);
        validate.setAccessible(true);
        var channel = new dev.oreslang.types.Types.Named("Channel",
                java.util.List.of(dev.oreslang.types.Types.Primitive.INT));
        assertDoesNotThrow(() -> validate.invoke(checker, channel, false, "task"));
        var ref = new dev.oreslang.types.Types.Named("ActorRef",
                java.util.List.of(new dev.oreslang.types.Types.Named("Endpoint", java.util.List.of())));
        // TypeAutoTraits lets a task copy an ActorRef, so a channel of them is task-safe too.
        for (var allowed : java.util.List.of(ref,
                new dev.oreslang.types.Types.Named("Channel", java.util.List.of(ref)))) {
            assertDoesNotThrow(() -> validate.invoke(checker, allowed, false, "task"));
        }
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                actor fnc bad(Channel<int> handle): void { return; }
                """)));
    }
}
