package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.TreeShaker;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.AutomaticPrelude;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Production checked AST / closed-world tree shaker; not native guest execution.
 * Frozen 40-case manifest blob 9a782b73e47f918e41ad54ec73e821b3d818ff9a. */
final class LeadingLambdaV2CheckedTreeShakerTest {
    record Fixture(String id, String source, boolean admit) {}
    private static final Fixture[] CASES = {
        new Fixture("repeat-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x*2;\n  return f(10)+f(11);\n}\n", true),
        new Fixture("repeat-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x*2;\n  return f(10)+f(11);\n}\n", true),
        new Fixture("argument-order-angle", "pub fnc main(): int {\n  const f = <int> |int x,int y| -> x-y;\n  return f(3*7,1+3);\n}\n", true),
        new Fixture("argument-order-bullet", "pub fnc main(): int {\n  const f = int • |int x,int y| -> x-y;\n  return f(3*7,1+3);\n}\n", true),
        new Fixture("precedence-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x;\n  return f(3)+f(2)*f(13);\n}\n", true),
        new Fixture("precedence-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x;\n  return f(3)+f(2)*f(13);\n}\n", true),
        new Fixture("grouped-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x;\n  return f(100)-(f(70)-f(1));\n}\n", true),
        new Fixture("grouped-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x;\n  return f(100)-(f(70)-f(1));\n}\n", true),
        new Fixture("min-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x;\n  return f(-9223372036854775808);\n}\n", true),
        new Fixture("min-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x;\n  return f(-9223372036854775808);\n}\n", true),
        new Fixture("max-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x+1;\n  return f(9223372036854775806);\n}\n", true),
        new Fixture("max-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x+1;\n  return f(9223372036854775806);\n}\n", true),
        new Fixture("overflow-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x+1;\n  return f(9223372036854775807);\n}\n", true),
        new Fixture("overflow-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x+1;\n  return f(9223372036854775807);\n}\n", true),
        new Fixture("intermediate-overflow-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x;\n  return f(9223372036854775807)+f(1)-f(1);\n}\n", true),
        new Fixture("intermediate-overflow-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x;\n  return f(9223372036854775807)+f(1)-f(1);\n}\n", true),
        new Fixture("unused-argument-overflow-angle", "pub fnc main(): int {\n  const f = <int> |int x,int y| -> x;\n  return f(42,9223372036854775807+1);\n}\n", true),
        new Fixture("unused-argument-overflow-bullet", "pub fnc main(): int {\n  const f = int • |int x,int y| -> x;\n  return f(42,9223372036854775807+1);\n}\n", true),
        new Fixture("wrong-arity-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x;\n  return f();\n}\n", false),
        new Fixture("wrong-arity-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x;\n  return f();\n}\n", false),
        new Fixture("wrong-type-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x;\n  return f(true);\n}\n", false),
        new Fixture("wrong-type-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x;\n  return f(true);\n}\n", false),
        new Fixture("duplicate-parameter-angle", "pub fnc main(): int {\n  const f = <int> |int x,int x| -> x;\n  return f(1,2);\n}\n", false),
        new Fixture("duplicate-parameter-bullet", "pub fnc main(): int {\n  const f = int • |int x,int x| -> x;\n  return f(1,2);\n}\n", false),
        new Fixture("signed-multiply-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x * -3;\n  return f(13);\n}\n", true),
        new Fixture("signed-multiply-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x * -3;\n  return f(13);\n}\n", true),
        new Fixture("signed-multiply-negative-arg-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x * -3;\n  return f(-13);\n}\n", true),
        new Fixture("signed-multiply-negative-arg-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x * -3;\n  return f(-13);\n}\n", true),
        new Fixture("signed-add-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x + -3;\n  return f(13);\n}\n", true),
        new Fixture("signed-add-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x + -3;\n  return f(13);\n}\n", true),
        new Fixture("signed-subtract-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x - -3;\n  return f(13);\n}\n", true),
        new Fixture("signed-subtract-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x - -3;\n  return f(13);\n}\n", true),
        new Fixture("signed-product-min-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x * -9223372036854775808;\n  return f(1);\n}\n", true),
        new Fixture("signed-product-min-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x * -9223372036854775808;\n  return f(1);\n}\n", true),
        new Fixture("signed-product-overflow-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x * -1;\n  return f(-9223372036854775808);\n}\n", true),
        new Fixture("signed-product-overflow-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x * -1;\n  return f(-9223372036854775808);\n}\n", true),
        new Fixture("negative-intermediate-overflow-angle", "pub fnc main(): int {\n  const f = <int> |int x| -> x;\n  return f(-9223372036854775808)-f(1)+f(1);\n}\n", true),
        new Fixture("negative-intermediate-overflow-bullet", "pub fnc main(): int {\n  const f = int • |int x| -> x;\n  return f(-9223372036854775808)-f(1)+f(1);\n}\n", true),
        new Fixture("capture-shadow-angle", "pub fnc main(): int {\n  const x = 99;\n  const f = <int> |int x| -> x + 2;\n  return f(40);\n}\n", true),
        new Fixture("capture-shadow-bullet", "pub fnc main(): int {\n  const x = 99;\n  const f = int • |int x| -> x + 2;\n  return f(40);\n}\n", true)
    };
    private static String grouped(String source) {
        String result = source.replaceFirst("(?:<int>|int •)\\s*(\\|[^|]*\\|)\\s*->", "$1 (: int) ->");
        assertNotEquals(source, result);
        return result;
    }
    private static final String DEAD = "fnc dead(): int { return 99; }\n";
    @Test void checkedAndTreeShakenFormsMatchGroupedOracle() {
        int admitted=0, denied=0;
        for (var f : CASES) {
            String source = DEAD + f.source();
            String oracle = DEAD + grouped(f.source());
            if (!f.admit()) {
                assertThrows(IllegalArgumentException.class,
                        () -> OresCompiler.parseAndTypeCheckNumericProfile(source, true), f.id());
                assertThrows(IllegalArgumentException.class,
                        () -> OresCompiler.parseAndTypeCheckNumericProfile(oracle, true), f.id());
                denied++;
                continue;
            }
            Ast.Program checked = OresCompiler.parseAndTypeCheckNumericProfile(source, true);
            Ast.Program baseline = OresCompiler.parseAndTypeCheckNumericProfile(oracle, true);
            assertEquals(baseline, checked, f.id());
            var opt=TreeShaker.shake(checked, BuildOptions.executable());
            var expected=TreeShaker.shake(baseline, BuildOptions.executable());
            assertTrue(opt.removed(Parser.ROOT_MODULE+".dead"), f.id());
            assertEquals(expected.program(), opt.program(), f.id());
            assertEquals(expected.retainedSymbols(), opt.retainedSymbols(), f.id());
            assertEquals(expected.removedSymbols(), opt.removedSymbols(), f.id());
            var readmitted=TypeChecker.checkTypesWithDiagnostics(opt.program(), false,
                    AutomaticPrelude.Profile.HOSTED, true);
            OwnershipChecker.check(readmitted.program(), readmitted.shortInferredAliases());
            admitted++;
        }
        assertEquals(34,admitted);
        assertEquals(6,denied);
        System.out.println("JAVA_V2_CHECKED_TREE_SHAKER_PASS admitted="+admitted+" denied="+denied);
    }

    @Test void deadInvalidCallableCannotBypassCheckedAdmission() {
        int checked=0;
        for(var f : CASES) {
            if(f.admit())continue;
            String dead=f.source().replace("pub fnc main()", "fnc dead()");
            for(String body:new String[]{dead,grouped(dead)}) {
                String source="// oreslang:checked-i64-v1\n"+body+"\npub fnc main(): int { return 42; }";
                assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.compileForBuild(source,BuildOptions.executable()), f.id());
                checked++;
            }
        }
        assertEquals(12,checked);
        System.out.println("JAVA_V2_DEAD_ADMISSION_PASS checked="+checked);
    }
}
