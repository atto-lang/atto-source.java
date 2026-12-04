package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.compiler.IncrementalCompiler;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

final class ActorContractKindTest {
    private static final String CONTRACT = "define pub contract WorkerApi for actor as mtd ping(int x): int; end";
    private static Ast.InterfaceDecl parse(String source) {
        return (Ast.InterfaceDecl) Parser.parse(source).modules().getFirst().declarations().getFirst();
    }
    @Test void actorContractIsNeitherOrdinaryInterfaceNorModuleContract() {
        var contract = parse(CONTRACT);
        assertEquals(Ast.InterfaceKind.ACTOR_CONTRACT, contract.declarationKind());
        assertFalse(contract.moduleContract());
        var method = (Ast.InterfaceFunctionDecl) contract.members().getFirst();
        assertEquals("ping", method.name());
        assertEquals("int", method.parameters().getFirst().type().name());
        assertEquals("int", method.returnType().name());
        assertEquals(Ast.InterfaceKind.CONTRACT, parse("define pub contract ModuleApi as actor Worker; end").declarationKind());
        assertEquals(Ast.InterfaceKind.INTERFACE, parse("define pub interface Ordinary as fnc ping(int x): int; end").declarationKind());
    }
    @Test void actorContractDoesNotEnterOrdinaryTypeChecking() {
        var error = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(CONTRACT)));
        assertTrue(error.getMessage().contains("ACTOR_CONTRACT_WITNESS_UNSUPPORTED"), error.getMessage());
    }
    @Test void actorContractCannotBeSatisfiedByOrdinaryClass() {
        var error = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(CONTRACT
                + " define class Worker implements WorkerApi as ping(int x): int { return x; } end")));
        assertTrue(error.getMessage().contains("ACTOR_CONTRACT_WITNESS_UNSUPPORTED"), error.getMessage());
    }
    @Test void actorContractClaimStillRequiresCheckedWitness() {
        var error = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(CONTRACT
                + " declare pub actor Worker implements WorkerApi;")));
        assertTrue(error.getMessage().contains("ACTOR_CONTRACT_WITNESS_UNSUPPORTED"), error.getMessage());
    }
    @Test void actorContractRejectsDuplicateSelectors() {
        var error = assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                "define pub contract WorkerApi for actor as mtd ping(int x): int; mtd ping(bool x): bool; end"));
        assertTrue(error.getMessage().contains("duplicate actor contract method slot"), error.getMessage());
    }
    @Test void actorContractRejectsFieldsBodiesAndLifecycleHooks() {
        for (String signature : java.util.List.of("int x;", "mtd ping(): int { return 1; }",
                "mtd receive(int x): void;", "mtd init(): void;", "mtd ping();")) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                    "define pub contract WorkerApi for actor as " + signature + " end"), signature);
        }
    }
    @Test void actorContractCannotForgeCompilerOwnedProtocol() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                "define pub contract Sendable for actor as mtd ping(): int; end"));
    }
    @Test void rejectedActorContractDoesNotPublishIncrementalCache() {
        var compiler = new IncrementalCompiler();
        var sources = Map.of("main.atto","pub fnc answer(): int { return 42; }");
        var before = compiler.compile(sources);
        var error = assertThrows(IllegalArgumentException.class, () -> compiler.compile(
                Map.of("main.atto","pub fnc answer(): int { return 99; }","contract.atto",CONTRACT)));
        assertTrue(error.getMessage().contains("ACTOR_CONTRACT_WITNESS_UNSUPPORTED"), error.getMessage());
        var after = compiler.compile(sources);
        assertSame(before.units().get("main.atto"),after.units().get("main.atto"));
        assertTrue(after.rebuiltUnits().isEmpty());
    }

    @Test void canonicalDeclaredActorRetainsContractIdentityWithoutRuntimeDefinition() {
        var program = Parser.parse("declare pub actor Worker implements WorkerApi;");
        var actor = assertInstanceOf(Ast.StandaloneActorDecl.class,
                program.modules().getFirst().declarations().getFirst());
        assertEquals("Worker", actor.name());
        assertEquals(Ast.Visibility.PUBLIC, actor.visibility());
        assertEquals("WorkerApi", actor.implementedContracts().getFirst().name());
        var legacy = assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                "pub define actor Worker implements WorkerApi;"));
        assertTrue(legacy.getMessage().contains("ACTOR_BODY_FREE_USE_DECLARE"),legacy.getMessage());
        assertInstanceOf(Ast.StandaloneActorDecl.class, Parser.parse(
                "declare actor Worker;").modules().getFirst().declarations().getFirst());
    }

    @Test void canonicalDeclaredActorRejectsBodiesInheritanceAndWidenedVisibility() {
        for (String source : java.util.List.of(
                "declare actor Worker as end", "declare actor Worker extends Parent;",
                "declare actor Worker<T>;", "pub declare actor Worker;",
                "declare pub[pkg] actor Worker;")) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), source);
        }
    }

    @Test void actorContractCannotCompleteOrdinaryForwardDeclaration() {
        var error = assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("declare pub interface WorkerApi; " + CONTRACT));
        assertTrue(error.getMessage().contains("actor-only contracts"), error.getMessage());
    }

    @Test void structuralProjectionRejectsActorOnlyContractEvenWithoutOrdinaryAdmission() throws Exception {
        // Exercise the projection boundary directly, before any ordinary checker
        // admission. Include a forged field obligation which parser v1 denies.
        var shape = TypeChecker.class.getDeclaredMethod("interfaceShape",
                Ast.InterfaceDecl.class, java.util.Set.class, java.util.Set.class);
        shape.setAccessible(true);
        var forged = new Ast.InterfaceDecl("WorkerState", Ast.Visibility.PUBLIC,
                java.util.List.of(), java.util.List.of(),
                java.util.List.of(new Ast.InterfaceFieldDecl("counter", Ast.TypeRef.simple("int"),
                        Ast.BindingKind.LET, false)), false, Ast.InterfaceKind.ACTOR_CONTRACT);
        for (var contract : java.util.List.of(parse(CONTRACT), forged)) {
            var visiting = new java.util.LinkedHashSet<Ast.InterfaceDecl>();
            var error = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> shape.invoke(new TypeChecker(), contract, java.util.Set.of(), visiting));
            var cause = assertInstanceOf(IllegalArgumentException.class, error.getCause());
            assertTrue(cause.getMessage().contains("actor-only contract cannot project a structural shape"),
                    cause.getMessage());
            assertTrue(visiting.isEmpty(), "denied projection must not mutate traversal state");
        }
    }
}
