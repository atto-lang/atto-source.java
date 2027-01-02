package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.TypeChecker;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** imports::name selects only an explicitly imported fnc in this code unit. */
final class ImportsQualifiedCallTest {
    @TempDir Path temp;

    @Test
    void classLocalFileRootAndImportedCallablesCanShareOneName() throws Exception {
        Files.writeString(temp.resolve("lib.ores"), """
                pub fnc roodles(): int { return 23; }
                """);
        Path entry = temp.resolve("main.ores");
        Files.writeString(entry, """
                import fnc roodles from "./lib.ores";

                fnc roodles(): int { return 99; }

                define class Foo as
                  pub roodles(): int { return 7; }
                  pub park_it(): void {
                    stdio.stdout.write(roodles());
                    stdio.stdout.write("|");
                    stdio.stdout.write(self.roodles());
                    stdio.stdout.write("|");
                    stdio.stdout.write(pkg::roodles());
                    stdio.stdout.write("|");
                  }
                end

                pub routine main(): void {
                  val foo = new Foo();
                  foo.park_it();
                  stdio.stdout.write(imports::roodles());
                }
                """);
        assertEquals("7|7|99|23", run(entry));
    }

    @Test
    void importThatMayWaitCannotRunAcrossSelfLoan() throws Exception {
        Path lib = temp.resolve("lib.ores");
        Files.writeString(lib, "pub fnc roodles(): int { return 23; }");
        Path entry = temp.resolve("caller.ores");
        Files.writeString(entry, """
                import fnc roodles from "./lib.ores";
                define class Foo as
                  pub park_it(): int { return imports::roodles(); }
                end
                pub routine main(): void { val foo = new Foo(); stdio.stdout.write(foo.park_it()); }
                """);
        assertEquals("23", run(entry));
        Files.writeString(lib, "pub fnc roodles(): int { val Channel<int> ch = Channel.new<int>(1); return readch ch; }");
        var failure = assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry));
        assertTrue(failure.getMessage().contains("E_LOAN_SUSPEND"), failure::getMessage);
    }

    @Test
    void linkedDirectImportUsesConcreteSignatureWithoutCallableEscape() throws Exception {
        Files.writeString(temp.resolve("math.atto"), "pub fnc answer(): int { return 42; }");
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, """
                import fnc answer from "./math";
                pub fnc main(): void { stdio.stdout.write(answer()); return; }
                """);
        assertEquals("42", run(entry));
        Files.writeString(entry, """
                import fnc answer from "./math";
                pub fnc main(): void { answer(1); return; }
                """);
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry));
        Files.writeString(entry, """
                import fnc answer from "./math";
                pub fnc main(): void { val callback = answer; return; }
                """);
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry));
        Files.writeString(entry, """
                import fnc answer from "./math";
                pub fnc main(): void {
                  let int value = 1;
                  val borrowed = rt borrow value;
                  answer();
                  return;
                }
                """);
        LinkedProgramRunner.validate(entry);
        Files.writeString(temp.resolve("math.atto"),
                "pub fnc answer(): int { val Channel<int> ch = Channel.new<int>(1); return readch ch; }");
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry));
    }

    @Test
    void linkedDirectImportHonoursDeclaredLoansAndMoves() throws Exception {
        Files.writeString(temp.resolve("lib.atto"), """
                pub fnc total(borrow Array<int> values): int { return values.get(0) + values.get(1); }
                pub fnc consume(Array<int> values): int { val kept = take! values; return kept.get(0); }
                """);
        Path entry = temp.resolve("main.atto");
        String program = """
                import fnc total, consume from "./lib";
                pub fnc main(): void {
                  let mut Array<int> items = new Array<int>();
                  items.add(20);
                  items.add(22);
                  %s
                  return;
                }
                """;
        Files.writeString(entry, program.formatted("stdio.stdout.write(total(borrow! items) + items.size);"));
        assertEquals("44", run(entry));
        for (String unsafe : List.of(
                "consume(take! items); items.add(1);",
                "consume(borrow! items);",
                "val view = borrow! items; consume(take! items); view.get(0);")) {
            Files.writeString(entry, program.formatted(unsafe));
            assertThrows(IllegalArgumentException.class,
                    () -> LinkedProgramRunner.validate(entry), unsafe);
        }
    }

    /** An actor calls an import by its name, as all other code does, also in a task and under an alias. */
    @ParameterizedTest @ValueSource(strings = {"", "serial ", "isolated "})
    void actorsCallImportsByTheirBareName(String kind) throws Exception {
        Files.writeString(temp.resolve("lib.atto"), """
                pub fnc twice(int n): int { return n * 2; }
                pub susp fnc later(int n): int { await process.sleep_async(1); return n + 1; }
                """);
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, """
                import fnc twice from "./lib.atto";
                import fnc later as soon from "./lib.atto";
                define %sactor Worker as
                  susp receive(ActorMail<int> mail): void {
                    val int got = mail.value;
                    stdio.println(to_string(twice(got)));
                    val a = task<int> { return await soon(twice(got)); };
                    val n = await a;
                    stdio.println(to_string(n + imports::twice(got)));
                  }
                end
                pub susp fnc main(): void {
                  val w = await spawn Worker();
                  w.send(4);
                  stop! w;
                  await w.get_done();
                }
                """.formatted(kind));
        assertEquals("8\n17\n", run(entry));
    }

    @Test
    void aMethodOfTheActorHidesAnImportOfTheSameName() throws Exception {
        Files.writeString(temp.resolve("lib.atto"), "pub fnc twice(int n): int { return n * 2; }\n");
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, """
                import fnc twice from "./lib.atto";
                define actor Worker as
                  twice(int n): int { return n * 3; }
                  receive(ActorMail<int> mail): void {
                    stdio.println(to_string(twice(mail.value)));
                    stdio.println(to_string(imports::twice(mail.value)));
                  }
                end
                pub susp fnc main(): void {
                  val w = await spawn Worker();
                  w.send(10);
                  stop! w;
                  await w.get_done();
                }
                """);
        assertEquals("30\n20\n", run(entry));
    }

    @Test
    void anActorCallOfAnImportIsCheckedLikeAnyOther() throws Exception {
        Files.writeString(temp.resolve("lib.atto"), """
                pub fnc twice(int n): int { return n * 2; }
                pub susp fnc later(int n): int { await process.sleep_async(1); return n + 1; }
                """);
        Path entry = temp.resolve("main.atto");
        for (String[] each : new String[][] {
                {"val int n = twice(1, 2);", "no matching arity"},
                {"val int n = twice(\"a\");", "argument 1"},
                {"val string s = twice(1);", "expected STRING"},
                {"val int n = later(1);", "later"},
                {"val int n = thrice(1);", "unknown name 'thrice'"}}) {
            Files.writeString(entry, """
                    import fnc twice, later from "./lib.atto";
                    define actor Worker as
                      receive(ActorMail<int> mail): void { %s }
                    end
                    pub fnc main(): void { return; }
                    """.formatted(each[0]));
            var failure = assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry), each[0]);
            assertTrue(failure.getMessage().contains(each[1]), failure::getMessage);
        }
    }

    @Test
    void importAliasesAreTheOnlyExposedImportNames() throws Exception {
        Files.writeString(temp.resolve("lib.ores"), """
                pub fnc roodles(): int { return 23; }
                """);
        Path entry = temp.resolve("alias.ores");
        Files.writeString(entry, """
                import fnc roodles as remote_roodles from "./lib.ores";
                pub routine main(): void {
                  stdio.stdout.write(imports::remote_roodles());
                }
                """);
        assertEquals("23", run(entry));

        IllegalArgumentException missingSourceName = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import fnc roodles as remote_roodles from "./lib.ores";
                        pub fnc test(): void { imports::roodles(); }
                        """)));
        assertTrue(missingSourceName.getMessage().contains("imports::roodles"),
                missingSourceName.getMessage());
    }

    @Test
    void opaqueImportedFunctionCannotEscapeAsAnUntypedCallableValue() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import fnc roodles from "./lib.ores";
                        pub routine main(): void {
                          val r = imports::roodles;
                          r(41);
                        }
                        """)));
        assertTrue(failure.getMessage().contains("imports::roodles is direct-call-only"), failure.getMessage());
    }

    @Test
    void qualifiedImportedFunctionCannotEscapeEvenAsAnUnusedValue() {
        // The rejection must happen when the member is evaluated, not only
        // when an indirect call later attempts to use the extracted value.
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import fnc roodles from "./lib.ores";
                        pub routine main(): void {
                          val unused = imports::roodles;
                          return;
                        }
                        """)));
        assertTrue(failure.getMessage().contains("imports::roodles"),
                failure::getMessage);
    }

    @Test
    void importQualifierDoesNotFlattenWildcardOrInventExports() {
        IllegalArgumentException noImport = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        fnc roodles(): int { return 99; }
                        pub fnc test(): int { return imports::roodles(); }
                        """)));
        assertTrue(noImport.getMessage().contains("imports::roodles"), noImport.getMessage());

        IllegalArgumentException wildcard = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import * as lib from "./lib.ores";
                        pub fnc test(): void { imports::roodles(); }
                        """)));
        assertTrue(wildcard.getMessage().contains("imports::roodles"), wildcard.getMessage());
    }

    @Test
    void importedOverloadCannotSilentlyWinAfterWrongLocalArity() throws Exception {
        Files.writeString(temp.resolve("lib.ores"), """
                pub fnc roodles(int value): int { return value + 30; }
                """);
        Path entry = temp.resolve("exact-arity.ores");
        Files.writeString(entry, """
                import fnc roodles from "./lib.ores";
                fnc roodles(): int { return 99; }
                pub routine main(): void {
                  stdio.stdout.write(imports::roodles(12));
                }
                """);
        assertEquals("42", run(entry));

        IllegalArgumentException wrongLocalArity = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import fnc roodles from "./lib.ores";
                        fnc roodles(): int { return 99; }
                        pub fnc test(): void { roodles(12); }
                        """)));
        assertTrue(wrongLocalArity.getMessage().contains("imports::roodles"),
                wrongLocalArity.getMessage());
    }

    @Test
    void importQualifierRejectsNonFunctionKinds() {
        IllegalArgumentException nonFnc = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import class Widget from "./lib.ores";
                        pub fnc test(): void { imports::Widget(); }
                        """)));
        assertTrue(nonFnc.getMessage().contains("imports::Widget"), nonFnc.getMessage());
    }

    @Test
    void importedBindingRemainsExplicitWhenLocalValueShadowsQualifierSpelling() throws Exception {
        Files.writeString(temp.resolve("lib.ores"), """
                pub fnc roodles(): int { return 23; }
                """);
        Path entry = temp.resolve("shadowed-imports.ores");
        Files.writeString(entry, """
                import fnc roodles from "./lib.ores";
                pub routine main(): void {
                  val imports = infer struct{roodles: 91};
                  stdio.stdout.write(imports.roodles);
                  stdio.stdout.write("|");
                  stdio.stdout.write(imports::roodles());
                }
                """);
        assertEquals("91|23", run(entry));
    }

    @Test
    void actorMustUseExplicitImportRatherThanPkgImplicitDependency() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                import fnc externally_defined from "./lib.ores";
                define actor Worker as
                  pub work(): void {
                    imports::externally_defined();
                    return;
                  }
                end
                """)));

        IllegalArgumentException bypass = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import fnc externally_defined from "./lib.ores";
                        fnc same_file(): void { return; }
                        define actor Worker as
                          pub work(): void { pkg::same_file(); return; }
                        end
                        """)));
        assertTrue(bypass.getMessage().contains("actor")
                && bypass.getMessage().contains("module"), bypass.getMessage());
    }

    @Test
    void explicitImportNamedHandleStateDoesNotImpersonateActorStateIntrinsic() {
        // Only the unqualified/current-actor intrinsic name is reserved.
        // An authorized imported fnc with the same spelling is a distinct
        // static target and may never gain the sealed actor's state loan.
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                import fnc handle_state from "./lib.ores";
                define actor Worker as
                  pub ping(): void {
                    imports::handle_state();
                    return;
                  }
                end
                """)));

        // An unqualified actor call cannot borrow the intrinsic's reserved
        // spelling to invoke a cross-file fnc. Only the explicit import scope
        // is a normal callable; actual critical state lowering is still gated.
        IllegalArgumentException bare = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        import fnc handle_state from "./lib.ores";
                        define actor Worker as
                          pub ping(): void {
                            handle_state();
                            return;
                          }
                        end
                        """)));
        assertTrue(bare.getMessage().contains("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED"),
                bare::getMessage);
    }

    @Test
    void importedPrivateFunctionCannotBypassExportValidation() throws Exception {
        Files.writeString(temp.resolve("lib.ores"), """
                fnc roodles(): int { return 123; }
                """);
        Path entry = temp.resolve("private.ores");
        Files.writeString(entry, """
                import fnc roodles from "./lib.ores";
                pub routine main(): void {
                  stdio.stdout.write(imports::roodles());
                }
                """);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(entry));
        assertTrue(failure.getMessage().contains("export")
                || failure.getMessage().contains("public"), failure.getMessage());
    }

    @Test
    void opaqueImportedFncsCannotConsumeBorrowedArguments() {
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> {
                    var program = Parser.parse("""
                            import fnc consume from "./lib.ores";
                            pub fnc test(): void {
                              let int value = 1;
                              imports::consume(rt borrow value);
                              return;
                            }
                            """);
                    TypeChecker.check(program);
                });
        assertTrue(rejected.getMessage().contains("borrow")
                || rejected.getMessage().contains("signature"), rejected.getMessage());
    }

    @Test
    void opaqueImportedCallsRejectUnrelatedLiveLexicalBorrows() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import fnc consume from "./lib.ores";
                        pub fnc test(): void {
                          let int value = 1;
                          val borrowed = rt borrow value;
                          imports::consume(123);
                          return;
                        }
                        """)));
        assertTrue(failure.getMessage().contains("ordinary borrow is live")
                && failure.getMessage().contains("imports::consume"), failure.getMessage());
    }

    @Test
    void importedFunctionCannotReuseRootFunctionNameThatAlsoNamesAClass() {
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        import fnc Widget from "./lib.ores";
                        fnc Widget(): void { return; }
                        define class Widget as
                        end
                        pub routine main(): void { return; }
                        """)));
        assertTrue(rejected.getMessage().contains("conflicts"), rejected.getMessage());
    }

    @Test
    void importingSuspendingFncsCannotEraseTheirRemoteEffects() throws Exception {
        Files.writeString(temp.resolve("lib.ores"), """
                pub suspends fnc roodles(): int { return 123; }
                """);
        Path entry = temp.resolve("suspending.ores");
        Files.writeString(entry, """
                import fnc roodles from "./lib.ores";
                pub routine main(): void {
                  stdio.stdout.write(imports::roodles());
                }
                """);
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(entry));
        assertTrue(failure.getMessage().contains("does not match an exported declaration")
                || failure.getMessage().contains("suspends"), failure.getMessage());
    }

    @Test
    void qualifiedDotAccessDoesNotBecomeSpecialImportLookup() {
        AstVerifier.verifyDotIsOrdinary();
    }

    private static String run(Path entry) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(
                entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }

    private static final class AstVerifier {
        static void verifyDotIsOrdinary() {
            var program = Parser.parse("""
                    pub fnc main(): void {
                      val imports = infer struct{roodles: 17};
                      val v = imports.roodles;
                    }
                    """);
            assertNotNull(program);
            // Syntax distinction: only :: is a compile-time import qualifier.
            assertDoesNotThrow(() -> TypeChecker.check(program));
        }
    }
}
