package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Parser fixtures for the surface forms atto-spec ratified on 2026-12-31:
 * decisions/2026-12-31-grammar-corpus-gaps.md (GCG-01..13) and
 * decisions/2026-12-31-open-surface-forms.md (OSF-01..11). The accepted and
 * rejected strings are those of atto-spec tests/grammar-acceptance.test.mjs,
 * placed in a Java source context. Forms the Java backend parses but does not
 * lower are also checked to fail with E_SURFACE_NOT_LOWERED, never to pass.
 */
final class SurfaceForms20261231ParserTest {
    private static final String TAIL = " fnc probe_tail(): int { return 0; }";

    private static String expr(String e) { return "pub fnc main(): int { val probe_x = " + e + "; return 0; }"; }
    private static String stmt(String s) { return "pub fnc main(): int { " + s + " return 0; }"; }
    private static String arm(String a) {
        return "pub fnc main(): int { val probe_x = match v over { " + a + ", default -> 0 }; return 0; }";
    }
    private static String member(String m) { return "define class C as " + m + " end"; }
    private static String typed(String t) { return "fnc probe(" + t + " probe_x): int { return 0; }"; }

    private static Ast.Program parse(String source) { return Parser.parse(source); }

    private static void accepts(String... sources) {
        for (String source : sources) {
            Ast.Program program = assertDoesNotThrow(() -> parse(source), source);
            if (source.endsWith(TAIL)) assertTailIntact(program, source);
        }
    }

    /**
     * The declaration after a form is still whole: the form did not consume
     * its tokens or take it as its own body.
     */
    private static void assertTailIntact(Ast.Program program, String source) {
        List<Ast.Decl> declarations = root(program);
        var tail = assertInstanceOf(Ast.FunctionDecl.class, declarations.getLast(), source);
        assertEquals("probe_tail", tail.name(), source);
        assertEquals(List.of(new Ast.ReturnStmt(new Ast.LiteralExpr(0L))), tail.body(), source);
        assertEquals(1, declarations.stream().filter(d -> d instanceof Ast.FunctionDecl f
                && f.name().equals("probe_tail")).count(), source);
    }

    /** The statements of main in a parsed program. */
    private static List<Ast.Stmt> mainBody(Ast.Program program) {
        for (Ast.Decl decl : root(program))
            if (decl instanceof Ast.FunctionDecl fn && fn.name().equals("main")) return fn.body();
        throw new AssertionError("no main");
    }

    private static void rejects(String... sources) {
        for (String source : sources)
            assertThrows(IllegalArgumentException.class, () -> parse(source), source);
    }

    private static void rejectsWith(String code, String source) {
        var failure = assertThrows(IllegalArgumentException.class, () -> parse(source), source);
        assertTrue(failure.getMessage().contains(code), source + " -> " + failure.getMessage());
    }

    private static void notLowered(String form, String source) {
        assertDoesNotThrow(() -> parse(source), source);
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source), source);
        assertTrue(failure.getMessage().contains("E_SURFACE_NOT_LOWERED") && failure.getMessage().contains(form),
                source + " -> " + failure.getMessage());
    }

    private static List<Ast.Decl> root(Ast.Program program) {
        List<Ast.Decl> all = new ArrayList<>();
        for (Ast.ModuleDecl module : program.modules()) all.addAll(module.declarations());
        return all;
    }

    /** A file constant: main's parser keeps `define const` in Program.constants. */
    private static Ast.ConstDecl rootConst(Ast.Program program, String name) {
        for (Ast.ConstDecl constant : program.constants())
            if (constant.module() == null && constant.name().equals(name)) return constant;
        throw new AssertionError("no file constant " + name);
    }

    /** The initializer of `val probe_x = ...` in main. */
    private static Ast.Expr probe(String expression) {
        for (Ast.Decl decl : root(parse(expr(expression))))
            if (decl instanceof Ast.FunctionDecl fn && fn.name().equals("main")
                    && fn.body().getFirst() instanceof Ast.BindingStmt binding)
                return binding.initializer();
        throw new AssertionError("no probe binding");
    }

    @Test void gcg01DefineConstEndsWithSemicolonAndTakesABareExplicitCall() {
        accepts("define pub const MAX: int = 1000;", "define const C = add::curry $, $;",
                "define pub const C: Fnc<int, int> = f::compose g;", "define const R = f::ref;",
                "define const F = |int x| -> 1;", "define const int TYPED = 3;");
        rejectsWith("expected ';' after the constant", "define const MAX: int = 1000");
        rejectsWith("expected name", "define const = 1;");
        rejects("define const C = ;");

        Ast.ConstDecl max = rootConst(parse("define pub const MAX: int = 1000;"), "MAX");
        assertEquals(Ast.Visibility.PUBLIC, max.visibility());
        assertEquals("int", max.type().name());
        assertEquals(new Ast.LiteralExpr(1000L), max.value());

        Ast.ConstDecl curried = rootConst(parse("define const C = add::curry $, $;"), "C");
        var call = assertInstanceOf(Ast.CallExpr.class, curried.value());
        assertEquals(new Ast.MemberExpr(new Ast.NameExpr("add"), "curry"), call.callee());
        assertEquals(List.of(new Ast.NameExpr(Parser.EXPLICIT_PLACEHOLDER), new Ast.NameExpr(Parser.EXPLICIT_PLACEHOLDER)),
                call.arguments());
        // The bare call is the same call as its parenthesized spelling.
        assertEquals(rootConst(parse("define const C = add::curry($, $);"), "C").value(), curried.value());
        rejectsWith("E_PLACEHOLDER_POSITION", "define const D = $;");

        // A root const is an ordinary compile-time binding on this backend.
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                "define pub const MAX: int = 1000; pub fnc main(): int { return MAX; }"));
    }

    @Test void gcg02DirectArmNamesNoBindingKindButOnArmDoes() {
        accepts(arm("is Route as route -> 1"), arm("on is Route as val route -> 1"), arm("is Stop -> 2"),
                arm("is Route as route when route.ok -> 1"));
        rejects(arm("is Route as -> 1"), arm("is Route as route route -> 1"));
        rejectsWith("E_PATTERN_BINDING_KIND", arm("on is Route as route -> 1"));
    }

    @Test void gcg03ProjectPathSegmentsMayBeReservedWordsAndResolveFromTheRoot() {
        Ast.Program program = parse("import ids from +src/durable/ids;" + TAIL);
        assertEquals("+src/durable/ids", program.imports().getFirst().path());
        accepts("import a from +src/actor/state;" + TAIL, "import fnc {answer} from +src/durable/ids;" + TAIL);
        rejects("import ids from +src//ids;" + TAIL, "import ids from +/ids;" + TAIL);
        rejectsWith("E_PROJECT_PATH", "import ids from + src/ids;" + TAIL);

        String ids = "pub fnc answer(): bool { return true; }";
        String client = "import fnc {answer} from +src/durable/ids; pub fnc client(): bool { return answer(); }";
        assertDoesNotThrow(() -> new IncrementalCompiler().compileStrictAtto(
                Map.of("src/durable/ids.atto", ids, "src/b.atto", client)));
        var missing = assertThrows(RuntimeException.class,
                () -> new IncrementalCompiler().compileStrictAtto(Map.of("src/b.atto", client)));
        assertTrue(missing.getMessage().contains("project import '+src/durable/ids'"), missing.getMessage());
    }

    @Test void gcg04InnerAttributeArgumentMayBeAReservedWord() {
        Ast.Program program = parse("#![deny(unsafe)] pub fnc main(): int { return 0; }");
        Ast.Annotation deny = program.modules().getFirst().annotations().getFirst();
        assertEquals(Parser.INNER_ATTRIBUTE_PREFIX + "deny", deny.name());
        assertEquals(List.of(Ast.TypeRef.simple("unsafe")), deny.arguments());
        accepts("#![permissions(net.listen(\"127.0.0.1:1\"))]" + TAIL);
        rejects("#![deny(unsafe]" + TAIL, "#![]" + TAIL);
        // `unsafe` is still no source word outside an attribute.
        rejects("pub fnc main(): int { unsafe { } return 0; }");
        // deny/forbid(unsafe) hold on a backend that rejects all unsafe code.
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck("#![deny(unsafe)] pub fnc main(): int { return 0; }"));
        notLowered("inner attribute", "#![permissions(net.listen(\"127.0.0.1:1\"))] pub fnc main(): int { return 0; }");
    }

    @Test void gcg05PatternValuesAreExpressions() {
        accepts("const Pattern p = regex! digits;" + TAIL, expr("regex! digits"),
                expr("[on 5, is int, regex! digits]"), expr("[on \"foo\", is Int, implements Foo]"));
        rejectsWith("E_REGEX_OPERAND", expr("regex!"));
        rejectsWith("E_REGEX_OPERAND", expr("[regex!]"));
        var list = assertInstanceOf(Ast.ListExpr.class, probe("[on 5, is int, regex! digits]"));
        assertEquals(3, list.elements().size());
        for (Ast.Expr element : list.elements()) assertInstanceOf(Ast.PatternValueExpr.class, element);
        notLowered("Pattern value", "pub fnc main(): int { val p = regex! digits; return 0; }");
    }

    @Test void gcg06WrittenReceiversNamedSelfOrThis() {
        accepts(member("name_of_mtd(int foo) -> void { }"), member("name_of_mtd(mut self)(int foo) -> void { }"),
                member("name_of_mtd(mut this)(int foo) -> void { }"), member("name_of_mtd(mut self, int foo) -> void { }"));
        rejects(member("name_of_mtd(mut self)(mut self)(int foo) -> void { }"),
                member("name_of_mtd(mut)(int foo) -> void { }"));
    }

    @Test void gcg07BorrowBangIsOneCallSiteWord() {
        accepts(expr("consume(borrow! value)"), expr("consume(borrow! mut value)"), expr("f(take! a, borrow! b)"));
        // `borrow!` in a parameter is refused on main since #4216 (E_SIGNATURE).
        rejectsWith("E_SIGNATURE", "fnc consume(borrow! int x): int { return x; }");
        rejectsWith("E_SIGNATURE", "fnc consume(borrow! mut int x): int { return x; }");
        rejectsWith("E_SIGNATURE", "fnc consume(x: borrow! int): int { return x; }");
    }

    @Test void gcg08DropBangEndsWithItsSemicolon() {
        accepts(stmt("drop! ticket;"));
        rejects(stmt("drop! ticket"));
        rejectsWith("E_DROP_OPERAND", stmt("drop! ;"));
        notLowered("drop!", "pub fnc main(): int { val x = 1; drop! x; return 0; }");
    }

    @Test void gcg09StringEscapes() {
        accepts(expr("\"a \\\"b\\\" c\""), expr("\"tab\\tend\""), expr("'it\\'s'"), expr("\"\\\\\""));
        assertEquals(new Ast.LiteralExpr("a \"b\" c"), probe("\"a \\\"b\\\" c\""));
        assertEquals(new Ast.LiteralExpr("it's"), probe("'it\\'s'"));
        assertEquals(new Ast.LiteralExpr("\\"), probe("\"\\\\\""));
        rejectsWith("unterminated string", expr("\"open \\\""));
    }

    @Test void gcg10AssertTrueAndFalseAreMembers() {
        accepts(stmt("assert.true(1 eq 1);"), stmt("assert.false(1 eq 2);"));
        rejects(stmt("val true = 1;"), stmt("val false = 0;"));
    }

    @Test void gcg11ParametricBundlesAndInferenceBinders() {
        accepts("type T = <type=int, size=5>;" + TAIL, "type X = T with {size=6};" + TAIL,
                "type Fixed<E, const N> = <type=E, size=N>;" + TAIL, "type Base = <type=Particle, size=5, layout=soa>;" + TAIL);
        accepts(typed("Array<infer X from T>"), typed("Tuple<infer T>"),
                typed("Array<type=infer E, size=infer N>"), typed("Array<type=int, size=5>"));
        rejectsWith("E_INFER_EXTENDS", typed("Array<infer X extends T>"));
        rejects(typed("Array<infer X from>"));
        rejectsWith("at least one formal", "type T = <>;" + TAIL);
        rejectsWith("E_BUNDLE_FORMAL", "type T = <type int>;" + TAIL);
        rejectsWith("E_CONST_FORMAL", "type Fixed<const N> = int;" + TAIL);

        var alias = (Ast.TypeAliasDecl) root(parse("type T = <type=int, size=5>;" + TAIL)).getFirst();
        assertEquals(Ast.TypeRef.bundle(List.of(Ast.TypeRef.namedParameter("type", Ast.TypeRef.simple("int")),
                Ast.TypeRef.namedParameter("size", Ast.TypeRef.intLiteral("5")))), alias.target());
        notLowered("parametric bundle", "type T = <type=int, size=5>; pub fnc main(): int { return 0; }");
        notLowered("bundle", "fnc probe(Array<infer X from T> x): int { return 0; } pub fnc main(): int { return 0; }");
    }

    @Test void gcg12LiteralsSpecializedByABundle() {
        accepts(expr("[1, 2, 3] with {type=int, size=3}"), expr("[1, 2, 3] with T"), expr("[1, 2, 3] as T"),
                expr("[1, 2, 3] as <type=int, size=3>"), expr("T[1, 2, 3]"), expr("Array<T>[1, 2, 3]"),
                expr("[1, 2, 3] with {size=infer}"), expr("state with {phase: Phase.Done}"));
        rejects(expr("[1, 2, 3] with {type=int size=3}"), expr("[1, 2, 3] with {type=}"));
        assertEquals(Ast.BundleClause.WITH,
                assertInstanceOf(Ast.BundleLiteralExpr.class, probe("[1, 2, 3] with {size=infer}")).clause());
        assertEquals(Ast.BundleClause.AS,
                assertInstanceOf(Ast.BundleLiteralExpr.class, probe("[1, 2, 3] as <type=int, size=3>")).clause());
        assertEquals(Ast.BundleClause.PREFIX, assertInstanceOf(Ast.BundleLiteralExpr.class, probe("T[1, 2, 3]")).clause());
        // Runtime copy-update stays WithExpr, in both spellings.
        var update = assertInstanceOf(Ast.WithExpr.class, probe("state with {phase: Phase.Done}"));
        assertEquals(update, probe("state with {phase => Phase.Done}"));
        // Indexing is unchanged.
        assertInstanceOf(Ast.IndexExpr.class, probe("items[1]"));
    }

    @Test void gcg13ContextualNominalConstruction() {
        accepts(expr("make {x: 10, y: 20}"), expr("new {name: \"a\"}"), expr("make Particle {x: 1}"),
                expr("new Widget {name: \"a\"}"), expr("X.type"), expr("X.size"), expr("new Pair<int>(1, 2)"));
        rejectsWith("E_CONSTRUCT_FIELD", expr("make {x = 10}"));
        rejects(expr("make Particle (x: 1)"));
        var made = assertInstanceOf(Ast.ContextualConstructExpr.class, probe("make Particle {x: 1}"));
        assertFalse(made.reference());
        assertEquals(Ast.TypeRef.simple("Particle"), made.owner());
        assertTrue(assertInstanceOf(Ast.ContextualConstructExpr.class, probe("new {name: \"a\"}")).reference());
        notLowered("contextual construction", "pub fnc main(): int { val p = make {x: 1}; return 0; }");
    }

    @Test void osf01LiteralTupleElementSelection() {
        accepts(expr("pair.0"), expr("t.0.1"), expr("r.unwrap().0"), expr("result.0.current_term"),
                expr("1.5"), expr("x + 0.25"));
        rejects(expr("pair."), expr("pair.-1"));
        assertEquals(new Ast.TupleSelectExpr(new Ast.TupleSelectExpr(new Ast.NameExpr("t"), 0), 1), probe("t.0.1"));
        assertEquals(new Ast.LiteralExpr(1.5), probe("1.5"));
        var range = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "pub fnc main(): int { val t = (1, 2); return t.2; }"));
        assertTrue(range.getMessage().contains("E_TUPLE_INDEX_RANGE"), range.getMessage());
        notLowered("tuple element selection", "pub fnc main(): int { val t = (1, 2); return t.0; }");
    }

    @Test void osf02DottedBuiltinModulePaths() {
        Ast.ImportDecl sqlite = parse("import sqlite from std.db.sqlite;" + TAIL).imports().getFirst();
        assertEquals("atto.std/db/sqlite", sqlite.path());
        assertEquals(List.of("sqlite"), sqlite.names());
        accepts("import signals from std.process.signals;" + TAIL, "import x from std.a.b.c.d.e.x;" + TAIL);
        assertEquals("atto.core/num", parse("import core.num;" + TAIL).imports().getFirst().path());
        rejects("import sqlite from std.db.;" + TAIL, "import x from std;" + TAIL);
        rejectsWith("E_MODULE_PATH_DEPTH", "import h from std.a.b.c.d.e.f.g.h;" + TAIL);
    }

    @Test void osf03CapabilityArgument() {
        var call = assertInstanceOf(Ast.CallExpr.class, probe("id_from_name(using authority, ns, name)"));
        assertEquals(new Ast.CapabilityArgExpr(new Ast.NameExpr("authority")), call.arguments().getFirst());
        accepts(expr("q.assign_lock(using authority)"));
        rejectsWith("E_USING_ARGUMENT", expr("f(using)"));
        rejectsWith("E_USING_ARGUMENT", expr("f(using using a)"));
        notLowered("using capability argument",
                "fnc f(int a): int { return a; } pub fnc main(): int { val au = 1; return f(using au); }");
    }

    @Test void osf04OneStateBlockInAStateContainer() {
        var container = (Ast.StateContainerDecl) root(parse(
                "define state container Q as pub val int cap = 1; state { let int n: 0; } end" + TAIL)).getFirst();
        assertEquals(List.of("n"), container.stateFields().stream().map(Ast.ProtectedStateField::name).toList());
        assertEquals(List.of("cap"), container.identityFields().stream().map(Ast.ProtectedStateField::name).toList());
        accepts("define state container Q as let int n = 0; end" + TAIL);
        rejectsWith("E_STATE_BLOCK_DUPLICATE", "define state container Q as state { } state { } end" + TAIL);
        notLowered("state container identity fields",
                "define state container Q as pub val int cap = 1; state { let int n: 0; } end pub fnc main(): int { return 0; }");
    }

    @Test void osf05ReservedWordsInACapabilityResourcePath() {
        var capability = (Ast.CapabilityDecl) root(parse(
                "define pub capability T for durable.tenant.authenticate as revocable true end" + TAIL)).getFirst();
        assertEquals(List.of("durable", "tenant", "authenticate"), capability.resourcePath());
        assertEquals("revocable", capability.properties().getFirst().name());
        rejects("define pub capability T for durable. as end" + TAIL);
        notLowered("capability T",
                "define pub capability T for durable.tenant.authenticate as revocable true end pub fnc main(): int { return 0; }");
    }

    @Test void osf06DefaultStaysReservedAsALabel() {
        accepts(expr("args.get_string(\"db\", fallback = \"./data\")"));
        rejects(expr("args.get_string(\"db\", default = \"./data\")"));
    }

    @Test void osf07SpawnOptionsOnTheSupervisorsOwnCall() {
        var spawn = assertInstanceOf(Ast.SupervisorSpawnExpr.class, probe(
                "self.spawn_actor(L(), restart: #permanent) with { init { a = 1; } resources { mailbox_capacity = 2; } }"));
        assertEquals(List.of("init", "resources"), spawn.sections().stream().map(Ast.SpawnOptionSection::name).toList());
        assertEquals("mailbox_capacity", spawn.sections().get(1).entries().getFirst().name());
        rejectsWith("E_SPAWN_OPTION_SECTION", expr("self.spawn_actor(L()) with { lifecycle { a = 1; } }"));
        rejectsWith("E_SPAWN_SUPERVISOR", expr("other.spawn_actor(L()) with { init { a = 1; } }"));
    }

    @Test void osf08ComposeAndAndThenParseAsExplicitCalls() {
        var compose = assertInstanceOf(Ast.CallExpr.class, rootConst(parse(
                "define pub const PULL_SIZE: Fnc<int, int> = clamp_pull::compose round_to_kib;"), "PULL_SIZE").value());
        // main (99fb648b00) lowers `f::compose g` to compose(f, g) of the shared alloc/callable.
        assertEquals(new Ast.MemberExpr(new Ast.NameExpr("$callable"), "compose"), compose.callee());
        assertEquals(List.of(new Ast.NameExpr("clamp_pull"), new Ast.NameExpr("round_to_kib")), compose.arguments());
        var andThen = assertInstanceOf(Ast.CallExpr.class, rootConst(parse(
                "define pub const PULL_SIZE_SAME: Fnc<int, int> = round_to_kib::and_then clamp_pull;"), "PULL_SIZE_SAME").value());
        assertEquals(new Ast.MemberExpr(new Ast.NameExpr("$callable"), "and_then"), andThen.callee());
        assertEquals(List.of(new Ast.NameExpr("round_to_kib"), new Ast.NameExpr("clamp_pull")), andThen.arguments());
    }

    @Test void osf09UnaryActorModifier() {
        String unary = "define unary actor AddService receives AddRequest as\n"
                + "  receive(ActorMail<AddRequest> mail) -> void { mail.respond_with(1).or_throw(); }\nend";
        var actor = (Ast.ClassDecl) root(parse(unary)).getFirst();
        assertTrue(actor.annotations().contains(new Ast.Annotation(Parser.UNARY_ACTOR_MARKER, List.of())));
        assertFalse(actor.actorConcurrency().unaryHttp());
        rejects("define unary class A as end", "define unary struct A as end");
        notLowered("unary actor AddService", unary + " pub fnc main(): int { return 0; }");
        var returns = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "define unary actor AddService receives AddRequest as\n"
                        + "  receive(ActorMail<AddRequest> mail) -> int { return 1; }\nend pub fnc main(): int { return 0; }"));
        assertTrue(returns.getMessage().contains("E_UNARY_RECEIVE_RETURNS"), returns.getMessage());
    }

    @Test void osf10HistoricalFormsStayRejected() {
        rejectsWith("E_HISTORICAL_FORM", "external mtd (Grain g) init(): void { return; }");
        rejectsWith("E_HISTORICAL_FORM", "define external mtd (Grain g) receive(ActorMail<int> mail): void { return; }");
        rejects("critical mtd (Grain g) visit(int count): int { return count; }",
                stmt("using state.write(critical |state| -> { 1; });"));
        accepts("use namespace network.http;" + TAIL);
        // `nb select { case ... }` is still a live Java form (NOT_EXECUTED here).
    }

    /** Forms with bodies, one after another: each keeps exactly its own tokens. */
    @Test void nestedFormsKeepTheirOwnBodies() {
        Ast.Program program = parse("#![deny(unsafe)]\n"
                + "define pub capability T for durable.tenant.authenticate as revocable true scope \"a\" end\n"
                + "define state container Q as pub val int cap = 1; state { let int n: 0; let int m: 1; } end\n"
                + "define const C = add::curry $, $;" + TAIL);
        assertEquals(List.of(Parser.INNER_ATTRIBUTE_PREFIX + "deny"),
                program.modules().getFirst().annotations().stream().map(Ast.Annotation::name).toList());
        List<Ast.Decl> declarations = root(program);
        assertEquals(3, declarations.size());
        var capability = assertInstanceOf(Ast.CapabilityDecl.class, declarations.get(0));
        assertEquals("T", capability.name());
        assertEquals(List.of("revocable", "scope"), capability.properties().stream().map(Ast.CapabilityProperty::name).toList());
        assertEquals(new Ast.LiteralExpr("a"), capability.properties().get(1).value());
        var container = assertInstanceOf(Ast.StateContainerDecl.class, declarations.get(1));
        assertEquals("Q", container.name());
        assertEquals(List.of("cap"), container.identityFields().stream().map(Ast.ProtectedStateField::name).toList());
        assertEquals(List.of("n", "m"), container.stateFields().stream().map(Ast.ProtectedStateField::name).toList());
        assertInstanceOf(Ast.CallExpr.class, rootConst(program, "C").value());
        assertTailIntact(program, "nested forms");
    }

    /** Expression forms nested in each other, followed by a statement that must survive. */
    @Test void nestedExpressionFormsKeepTheirFields() {
        Ast.Program program = parse("pub fnc main(): int { "
                + "val probe_x = make Particle {at: make {x: 1, y: 2}, tag: regex! digits, pair: t.0.1}; "
                + "val after = self.spawn_actor(L()) with { init { a = make {b: 1}; } }; return 0; }");
        List<Ast.Stmt> body = mainBody(program);
        assertEquals(3, body.size());
        var outer = assertInstanceOf(Ast.ContextualConstructExpr.class,
                assertInstanceOf(Ast.BindingStmt.class, body.get(0)).initializer());
        assertEquals(List.of("at", "tag", "pair"), outer.fields().stream().map(Ast.ObjectField::name).toList());
        var inner = assertInstanceOf(Ast.ContextualConstructExpr.class, outer.fields().get(0).value());
        assertNull(inner.owner());
        assertEquals(List.of("x", "y"), inner.fields().stream().map(Ast.ObjectField::name).toList());
        assertInstanceOf(Ast.PatternValueExpr.class, outer.fields().get(1).value());
        var pair = assertInstanceOf(Ast.TupleSelectExpr.class, outer.fields().get(2).value());
        assertEquals(1, pair.index());
        assertEquals(0, assertInstanceOf(Ast.TupleSelectExpr.class, pair.tuple()).index());
        var spawn = assertInstanceOf(Ast.SupervisorSpawnExpr.class,
                assertInstanceOf(Ast.BindingStmt.class, body.get(1)).initializer());
        assertEquals(List.of("init"), spawn.sections().stream().map(Ast.SpawnOptionSection::name).toList());
        assertInstanceOf(Ast.ContextualConstructExpr.class, spawn.sections().getFirst().entries().getFirst().value());
        assertEquals(new Ast.ReturnStmt(new Ast.LiteralExpr(0L)), body.get(2));
    }
}
