package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class ActorCapabilityIsolationTest {

    @Test
    void processExitAuthorityIsDeniedForEveryActorKindEvenWhenParentIsPrivileged() {
        for (String declaration : new String[] {
                "define actor Worker as",
                "define isoactor Worker as",
                "define untrusted actor Worker as"
        }) {
            Ast.Program program = Parser.parse(declaration + """
                      receive(ActorMail<String> mail): void {
                        std.process.exit(0);
                        self.end();
                        return;
                      }
                    end
                    """);
            SecurityException denied = assertThrows(SecurityException.class,
                    () -> CapabilityChecker.check(program, IsolatePolicy.developer()),
                    declaration + " must never inherit root process-exit authority");
            assertTrue(denied.getMessage().contains("PROCESS_EXIT"), denied.getMessage());
        }
    }

    @Test
    void sharedActorCannotLaunderProcessExitThroughAnOrdinaryHelper() {
        Ast.Program program = Parser.parse("""
                fnc attempt_exit(): void {
                    std.process.exit(0);
                    return;
                }
                define actor Worker as
                    receive(ActorMail<String> mail): void {
                        attempt_exit();
                        self.end();
                        return;
                    }
                end
                """);
        SecurityException denied = assertThrows(SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));
        assertTrue(denied.getMessage().contains("PROCESS_EXIT"), denied.getMessage());
    }

    @Test
    void namedCallOperandsRetainCapabilityChecks() {
        Ast.Program allowed = Parser.parse("""
                fnc identity(int n): int { return n; }
                pub fnc main(): int { return identity(n: 42); }
                """);
        assertDoesNotThrow(() -> CapabilityChecker.check(allowed, IsolatePolicy.developer()));
        Ast.Program denied = Parser.parse("""
                fnc sink(int n): void { return; }
                define actor Worker as
                  receive(ActorMail<String> mail): void {
                    sink(n: std.process.exit(0));
                    return;
                  }
                end
                """);
        SecurityException failure = assertThrows(SecurityException.class,
                () -> CapabilityChecker.check(denied, IsolatePolicy.developer()));
        assertTrue(failure.getMessage().contains("PROCESS_EXIT"), failure.getMessage());
    }

    @Test
    void trapChecksOperandUnderUnchangedCapabilityPolicy() {
        for (String spelling : new String[] {"trap", "trap!"}) {
            Ast.Program permitted = Parser.parse("""
                    fnc identity(int n): int { return n; }
                    pub fnc main(): int {
                        val result = %s identity(42);
                        return 42;
                    }
                    """.formatted(spelling));
            assertDoesNotThrow(() -> CapabilityChecker.check(permitted, IsolatePolicy.developer()));
            Ast.Program denied = Parser.parse("""
                    define actor Worker as
                      receive(ActorMail<String> mail): void {
                        val result = %s std.process.exit(0);
                        return;
                      }
                    end
                    """.formatted(spelling));
            SecurityException error = assertThrows(SecurityException.class,
                    () -> CapabilityChecker.check(denied, IsolatePolicy.developer()));
            assertTrue(error.getMessage().contains("PROCESS_EXIT"), error.getMessage());
        }
    }

    @Test
    void typeTestChecksValueAndTargetUnderUnchangedPolicy() {
        Ast.Program permitted = Parser.parse("""
                pub fnc main(): int {
                    if 42 is type int then return 42; fi
                    return 0;
                }
                """);
        assertDoesNotThrow(() -> CapabilityChecker.check(permitted, IsolatePolicy.developer()));
        Ast.Program denied = Parser.parse("""
                isoactor PrivateWorker {
                    pub fnc run(int value): void {
                        if value is type SharedMutex<int> then return; fi
                        return;
                    }
                }
                """);
        SecurityException error = assertThrows(SecurityException.class,
                () -> CapabilityChecker.check(denied, IsolatePolicy.developer()));
        assertTrue(error.getMessage().contains("SHARED_MEMORY"), error.getMessage());
    }

    @Test
    void standaloneRootRetainsExplicitProcessExitCapability() {
        Ast.Program program = Parser.parse("""
                pub routine main(): void {
                    std.process.exit(7);
                }
                """);
        assertDoesNotThrow(() -> CapabilityChecker.check(program, IsolatePolicy.developer()));
    }

    @Test
    void privateActorStaticallyDeniesReadonlySharingEvenUnderDeveloperPolicy() {
        Ast.Program program = Parser.parse("""
                isoactor PrivateWorker {
                  pub fnc attempt_share(): void {
                    val shared = process.share_readonly(arr[1, 2, 3]);
                    stdio.println(shared);
                    return;
                  }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("ACTOR_SHARE_READONLY"));
    }

    @Test
    void privateActorCannotHideSharedMutexBehindTypeAlias() {
        Ast.Program program = Parser.parse("""
                type SharedInt = SharedMutex<int>;

                isoactor PrivateWorker {
                  state { let SharedInt hidden; }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("SHARED_MEMORY"));
    }

    @Test
    void privateActorCannotHideSharedMutexInsideOrdinaryStoredClass() {
        Ast.Program program = Parser.parse("""
                define class SharedBox as
                  let SharedMutex<int> value;
                end

                isoactor PrivateWorker {
                  state { let SharedBox hidden; }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("SHARED_MEMORY"));
    }

    @Test
    void privateActorCannotHideSharedMutexInTheSealedStateOfASerialActor() {
        String types = """
                type SharedInt = SharedMutex<int>;
                define class SharedBox as
                  let SharedMutex<int> value;
                end
                define class Plain as
                  let int value;
                end
                """;
        for (String field : new String[] {"SharedInt hidden", "SharedBox hidden", "Option<SharedBox> hidden = None",
                "Plain open; let SharedBox hidden"}) {
            for (String actor : new String[] {"define serial isoactor", "define isoactor", "define isolated actor"}) {
                Ast.Program program = Parser.parse(types + actor + " Worker as state { let " + field
                        + "; } receive(ActorMail<int> mail): void { return; } end");
                SecurityException error = assertThrows(SecurityException.class,
                        () -> CapabilityChecker.check(program, IsolatePolicy.developer()), actor + " " + field);
                assertTrue(error.getMessage().contains("SHARED_MEMORY"), error.getMessage());
            }
        }
        assertDoesNotThrow(() -> CapabilityChecker.check(
                Parser.parse(types + "define serial isoactor Worker as state { let Plain open; } end"), IsolatePolicy.developer()));
    }

    @Test
    void privateActorCannotLaunderSharedMemoryThroughOrdinaryHelperFunction() {
        Ast.Program program = Parser.parse("""

                fnc build_shared(): void {
                  val shared = SharedMutex.new(1);
                  stdio.println(shared);
                  return;
                }

                isoactor PrivateWorker {
                  pub fnc run(): void {
                    build_shared();
                    return;
                  }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("SHARED_MEMORY"));
    }

    @Test
    void privateActorCannotLaunderSharedMemoryThroughStaticClassHelper() {
        Ast.Program program = Parser.parse("""

                define class Helpers as
                  pub static fnc build_shared(): void {
                    val shared = SharedMutex.new(1);
                    stdio.println(shared);
                    return;
                  }
                end

                isoactor PrivateWorker {
                  pub fnc run(): void {
                    Helpers.build_shared();
                    return;
                  }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("SHARED_MEMORY"));
    }

    @Test
    void privateActorCannotCarryObjectWhoseInstanceMethodUsesSharedAuthority() {
        Ast.Program program = Parser.parse("""
                define class Helper as
                  pub use_shared(): void {
                    val shared = process.share_readonly(arr[1, 2, 3]);
                    stdio.println(shared);
                    return;
                  }
                end

                isoactor PrivateWorker {
                  state { let Helper helper; }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("ACTOR_SHARE_READONLY"));
    }

    @Test
    void sharedActorMayUseTransitiveSharedStateWhenParentPolicyAllowsIt() {
        Ast.Program program = Parser.parse("""
                type SharedInt = SharedMutex<int>;

                define class SharedBox as
                  let SharedInt value;
                end

                shared actor SharedWorker {
                  state { let SharedBox state; }
                }
                """);

        assertDoesNotThrow(() ->
                CapabilityChecker.check(program, IsolatePolicy.developer()));
    }

    @Test
    void transitiveCapabilityScanHandlesSelfReferentialStoredTypes() {
        Ast.Program program = Parser.parse("""
                define class Node as
                  let Node next;

                  pub identity(Node other): Node {
                    return other;
                  }
                end

                isoactor PrivateWorker {
                  state { let Node root; }
                }
                """);

        assertDoesNotThrow(() ->
                CapabilityChecker.check(program, IsolatePolicy.developer()));
    }

    @Test
    void actorLocalRuntimePolicyCannotBeBypassedByParentContextCapability() throws Exception {
        IsolatePolicy developer = IsolatePolicy.developer();

        try (ActorRuntime runtime = new ActorRuntime(developer)) {
            var privateSharedMemory = runtime.<String>spawnPrivate(
                    factoryContext -> (message, context) ->
                            OresContext.requireEffectiveCapability(
                                    IsolatePolicy.developer(),
                                    IsolatePolicy.Capability.SHARED_MEMORY,
                                    "indirect-helper-shared-memory"));

            var privateReadonlyShare = runtime.<String>spawnPrivate(
                    factoryContext -> (message, context) ->
                            OresContext.requireEffectiveCapability(
                                    IsolatePolicy.developer(),
                                    IsolatePolicy.Capability.ACTOR_SHARE_READONLY,
                                    "indirect-helper-readonly-share"));

            var shared = runtime.<String>spawnShared(factoryContext -> (message, context) -> {
                OresContext.requireEffectiveCapability(
                        IsolatePolicy.developer(),
                        IsolatePolicy.Capability.SHARED_MEMORY,
                        "shared-actor-shared-memory");
                OresContext.requireEffectiveCapability(
                        IsolatePolicy.developer(),
                        IsolatePolicy.Capability.ACTOR_SHARE_READONLY,
                        "shared-actor-readonly-share");
                context.self().stop();
            });

            privateSharedMemory.send("check");
            privateReadonlyShare.send("check");
            shared.send("check");

            assertTrue(privateSharedMemory.awaitTermination(2, TimeUnit.SECONDS));
            assertTrue(privateReadonlyShare.awaitTermination(2, TimeUnit.SECONDS));
            assertTrue(shared.awaitTermination(2, TimeUnit.SECONDS));

            assertInstanceOf(SecurityException.class, privateSharedMemory.failure().orElseThrow());
            assertInstanceOf(SecurityException.class, privateReadonlyShare.failure().orElseThrow());
            assertTrue(shared.failure().isEmpty());
        }
    }
    @Test
    void privateActorCannotLaunderSharedMemoryThroughFunctionValue() {
        Ast.Program program = Parser.parse("""

                fnc build_shared(): void {
                  val shared = SharedMutex.new(1);
                  stdio.println(shared);
                  return;
                }

                isoactor PrivateWorker {
                  pub fnc run(): void {
                    val callback = build_shared;
                    callback();
                    return;
                  }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("SHARED_MEMORY"));
    }

    @Test
    void privateActorCannotLaunderReadonlyShareThroughQualifiedFunctionValue() {
        Ast.Program program = Parser.parse("""

                define module helpers
                  pub fnc expose(): void {
                    val shared = process.share_readonly(arr[1, 2, 3]);
                    stdio.println(shared);
                    return;
                  }
                end

                isoactor PrivateWorker {
                  pub fnc run(): void {
                    val callback = helpers.expose;
                    callback();
                    return;
                  }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("ACTOR_SHARE_READONLY"));
    }


    @Test
    void privateActorCannotLaunderSharedMemoryThroughStaticMethodValue() {
        Ast.Program program = Parser.parse("""

                define class Helpers as
                  pub static fnc build_shared(): void {
                    val shared = SharedMutex.new(1);
                    stdio.println(shared);
                    return;
                  }
                end

                isoactor PrivateWorker {
                  pub fnc run(): void {
                    val callback = Helpers.build_shared;
                    callback();
                    return;
                  }
                }
                """);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(error.getMessage().contains("SHARED_MEMORY"));
    }


    @Test
    void invalidOreslangPrivateActorSharingFixtureIsRejected() throws Exception {
        String source = Files.readString(Path.of("examples/private-actor-sharing-invalid.ores"));
        Ast.Program program = Parser.parse(source);

        SecurityException error = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.developer()));

        assertTrue(
                error.getMessage().contains("SHARED_MEMORY")
                        || error.getMessage().contains("ACTOR_SHARE_READONLY"));
    }


}
