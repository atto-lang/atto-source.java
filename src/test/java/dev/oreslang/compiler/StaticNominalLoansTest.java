package dev.oreslang.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code a <- b} in directly compiled programs. The programs are those of
 * {@code ArrowBorrowV1Test}, which runs them in the evaluator: both must give
 * the same result, and the compiler must build none that the evaluator refuses.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class StaticNominalLoansTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/arrow-borrow-v1");
    @TempDir Path root;

    static List<Arguments> contract() throws Exception { return programs("contract"); }
    static List<Arguments> paths() throws Exception { return programs("paths"); }

    private static List<Arguments> programs(String folder) throws Exception {
        return Files.readAllLines(PROGRAMS.resolve(folder).resolve("expect")).stream()
                .filter(line -> !line.isBlank()).map(line -> line.split(" "))
                .map(words -> Arguments.of(words[0], words[1], words.length > 2 ? words[2] : "", folder)).toList();
    }

    private Object run(String name, String source) throws Exception {
        Path entry = Files.writeString(root.resolve(name + ".atto"), source);
        Path output = root.resolve(name + "-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            return loader.loadClass(generated.binaryName()).getMethod("run").invoke(null);
        }
    }

    private void refused(String reason, String source) {
        var refusal = assertThrows(IllegalArgumentException.class, () -> run("refused", source), source);
        assertTrue(refusal.getMessage().contains(reason), refusal::toString);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("contract")
    void everyContractProgramBuildsOrIsRefused(String name, String kind, String expected, String folder) throws Exception {
        String source = Files.readString(PROGRAMS.resolve(folder).resolve(name + ".atto"));
        if (kind.equals("rejects")) refused(expected, source);
        else assertEquals(Long.valueOf(expected), run(name, source));
    }

    /** What this compiler does not build yet. A program leaves the list when it builds. */
    private static final Map<String, String> NOT_BUILT = Map.ofEntries(
            Map.entry("array-either", "ListExpr"),
            Map.entry("catch-lends-fin-writes-ok", "ATTO_STRICT_TYPED_TRAP_UNSUPPORTED"),
            Map.entry("fin-sets-on-break-ok", "try/catch shape"),
            Map.entry("fin-sets-on-continue", "try/catch shape"),
            Map.entry("forin-after", "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"),
            Map.entry("forin-other", "ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"),
            Map.entry("if-type-other", "bare imperative"),
            Map.entry("lit-match", "E_LIFETIME"),
            Map.entry("match-arms-set", "E_LIFETIME"),
            Map.entry("ret-fin-reads", "try/catch shape"),
            Map.entry("try-set-read", "ATTO_STRICT_TYPED_TRAP_UNSUPPORTED"));

    @ParameterizedTest(name = "{0}")
    @MethodSource("paths")
    void loansAcrossBranchesAndLoops(String name, String kind, String expected, String folder) throws Exception {
        // The strict build refuses an untyped throw, also in a function that nothing calls.
        String source = Files.readString(PROGRAMS.resolve(folder).resolve(name + ".atto"));
        if (source.indexOf("stop(") == source.lastIndexOf("stop(")) source = source.replaceAll("(?m)^fnc stop\\(.*\\n", "");
        if (kind.equals("rejects")) {
            String program = source;
            assertThrows(IllegalArgumentException.class, () -> run(name, program));
        } else if (NOT_BUILT.containsKey(name)) refused(NOT_BUILT.get(name), source);
        else if (kind.equals("runs")) assertEquals(Long.valueOf(expected), run(name, source));
        else StaticNominalAotCompiler.compileExecutable(
                Files.writeString(root.resolve(name + ".atto"), source), Map.of(), root.resolve("accepted"));
    }

    private static final String PARCEL = """
            define class Parcel as
              pub let int value = 42;
            end
            """;

    @Test
    void aPlainNameMovesAndAnArrowLends() throws Exception {
        assertEquals(3L, run("moves", PARCEL + """
                pub fnc main(): int { let mut a = new Parcel(); let mut b = a; set b.value <- 3; let c = take! b; return c.value; }
                """));
        assertEquals(43L, run("setmoves", PARCEL + """
                pub fnc main(): int {
                  let a = new Parcel(); let mut b = new Parcel(); b.value = 43;
                  set a = b;
                  return a.value;
                }
                """));
        assertEquals(84L, run("lends", PARCEL + """
                pub fnc main(): int { let b = new Parcel(); let a <- b; return a.value + b.value; }
                """));
    }

    @Test
    void aLocalOwnsAgainAfterALoan() throws Exception {
        assertEquals(50L, run("ownsagain", PARCEL + """
                pub fnc main(): int {
                  let mut a = new Parcel(); let mut b = new Parcel();
                  set a <- b;
                  set a <- new Parcel();
                  set a.value <- 7;
                  set b.value <- 43;
                  let c = take! a;
                  return c.value + b.value;
                }
                """));
    }

    @Test
    void whileLoopsEndAsWritten() throws Exception {
        assertEquals(10L, run("while", """
                pub fnc main(): int { let int i = 0; let int t = 0; while i < 5 do set t <- t + i; set i <- i + 1; done return t; }
                """));
        assertEquals(6L, run("breakcontinue", """
                pub fnc main(): int {
                  let int i = 0; let int t = 0;
                  while true do
                    set i <- i + 1;
                    if i eq 2 do continue; fi
                    if i eq 5 do break; fi
                    while true do break; done
                    set t <- t + 2;
                  done
                  return t;
                }
                """));
        // Nothing after an endless loop can run, so the function needs no other return.
        assertEquals(4L, run("endless", """
                fnc find(int start): int {
                  let int i = start;
                  while true do if i > 3 do return i; fi set i <- i + 1; done
                }
                pub fnc main(): int { return find(0); }
                """));
        // Java would refuse the code around these constant conditions.
        assertEquals(1L, run("constants", """
                pub fnc main(): int {
                  while false do return 9; done
                  while 1 > 2 do return 8; done
                  for (let int i = 0; false; i++) do return 7; done
                  while !false do return 1; done
                  return 6;
                }
                """));
    }

    @Test
    void fieldsMayStartWithANewObject() throws Exception {
        assertEquals(85L, run("fields", PARCEL + """
                define class Box as
                  pub let mut Parcel left = new Parcel();
                  pub let Parcel right = new Parcel();
                end
                pub fnc main(): int {
                  let first = new Box(); let mut second = new Box();
                  set second.left.value <- 1;
                  set second.right <- new Parcel();
                  return first.left.value + second.left.value + second.right.value;
                }
                """));
        assertThrows(IllegalArgumentException.class, () -> run("endlessobject", """
                define class Node as
                  pub let int value = 1;
                  pub let Node next = new Node();
                end
                pub fnc main(): int { let n = new Node(); return n.value; }
                """));
    }

    @Test
    void aConditionalValueRunsOneSide() throws Exception {
        assertEquals(42L, run("conditional", PARCEL + """
                fnc pick(bool first): int {
                  let p = new Parcel();
                  let string name = first ? "a" : "b";
                  return name eq "a" ? p.value : 9223372036854775807 + p.value;
                }
                pub fnc main(): int { return pick(true); }
                """));
    }

    @Test
    void coverageCountsTheSameProgram() throws Exception {
        Path entry = Files.writeString(root.resolve("covered.atto"), """
                pub fnc main(): int {
                  let int t = 0; let int i = 0;
                  while i < 3 do set t <- t + 14; set i <- i + 1; done
                  return t;
                }
                """);
        Path output = root.resolve("covered-classes"), map = root.resolve("map.json"), counts = root.resolve("run.json");
        var generated = StaticNominalAotCompiler.compileExecutableWithCoverage(entry, Map.of(), "u.atto", output, map);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(42, loader.loadClass(generated.binaryName()).getMethod("runCovered", String[].class)
                    .invoke(null, (Object)new String[]{map.toString(), counts.toString(), "t"}));
        }
        // main, two locals, the loop, its two statements three times each, and the return.
        assertTrue(Files.readString(counts).contains("\"hits\":[1,1,1,1,3,3,1]"), Files.readString(counts));
    }
}
