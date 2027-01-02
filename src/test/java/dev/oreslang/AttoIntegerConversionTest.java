package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integer conversions are written, and sized integers keep their range, in an .atto source
 * (atto-spec decisions/2027-01-01-integer-conversions.md, obligations LIT-16 to LIT-18).
 */
final class AttoIntegerConversionTest {
    private static final BigInteger INT_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger INT_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private static long run(String program) throws Exception {
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder("ores", program, "integers.atto").build()).asLong();
        }
    }

    private static String refusal(String program) {
        return assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckNumericProfile(program, true, "integers.atto"), program).getMessage();
    }

    private static DynamicTest refuses(String name, String code, String program) {
        return DynamicTest.dynamicTest(name, () -> {
            String message = refusal(program);
            assertTrue(message.contains(code), message);
        });
    }

    private static DynamicTest accepts(String name, String program) {
        return DynamicTest.dynamicTest(name, () -> assertDoesNotThrow(
                () -> OresCompiler.parseAndTypeCheckNumericProfile(program, true, "integers.atto"), program));
    }

    private static DynamicTest gives(String name, long expected, String program) {
        return DynamicTest.dynamicTest(name, () -> assertEquals(expected, run(program), program));
    }

    /** Runs {@code body} and gives 73 when it ends with an ArithmeticOverflowError. */
    private static String caught(String declarations, String body) {
        return declarations + "\npub fnc main(): int { try { " + body + " } catch (e) { "
                + "if e is type ArithmeticOverflowError { return 73; } else { throw e; } } finally { } }\n";
    }

    private static String main(String body) { return "pub fnc main(): int { " + body + " }\n"; }

    @TestFactory
    Stream<DynamicTest> everyPlaceNeedsAWrittenConversion() {
        String start = "val int count = 9; val i32 small = 7; ";
        return Stream.of(
                refuses("binding to i32", "write 'as i32'", main(start + "val i32 a = count; ^ 0;")),
                refuses("binding to int", "write 'as int'", main(start + "val int a = small; ^ 0;")),
                refuses("between sized types", "write 'as i16'", main(start + "val i16 a = small; ^ 0;")),
                refuses("i64 is int", "write 'as i32'", main("val i64 wide = 9; val i32 a = wide; ^ 0;")),
                refuses("assignment", "write 'as i32'", main(start + "let mut i32 m = 1; set m <- count; ^ 0;")),
                refuses("argument", "write 'as i32'", "fnc f(i32 v): int { ^ 1; }\n" + main(start + "^ f(count);")),
                refuses("argument to int", "write 'as int'", "fnc f(int v): int { ^ 1; }\n" + main(start + "^ f(small);")),
                refuses("return", "write 'as i32'", "fnc f(int v): i32 { ^ v; }\n" + main("^ 0;")),
                refuses("field", "write 'as i32'", """
                        define class Box as
                          pub let mut i32 small;
                          init(i32 small) { self.small = small; }
                        end
                        """ + main(start + "let mut Box b = new Box(small); set b.small <- count; ^ 0;")),
                refuses("constructor argument", "write 'as i32'", """
                        define class Box as
                          let mut i32 small;
                          init(i32 small) { self.small = small; }
                        end
                        """ + main(start + "val Box b = new Box(count); ^ 0;")),
                refuses("local constant", "write 'as i32'", main("const int LIMIT = 10; val i32 a = LIMIT; ^ 0;")),
                refuses("file constant", "write 'as i32'",
                        "define const int LIMIT = 10;\n" + main("val i32 a = LIMIT; ^ 0;")),
                refuses("negated file constant", "write 'as i32'",
                        "define const int LIMIT = 10;\n" + main("val i32 a = -LIMIT; ^ 0;")),
                refuses("file constant as operand", "E_INTEGER_CONVERSION",
                        "define const int LIMIT = 10;\n" + main(start + "^ small < LIMIT ? 1 : 0;")),
                refuses("conditional branch", "write 'as i32'", main(start + "val i32 a = true ? 1 : count; ^ 0;")),
                refuses("sum", "E_INTEGER_CONVERSION", main(start + "val int a = small + count; ^ 0;")),
                refuses("comparison", "E_INTEGER_CONVERSION", main(start + "^ small < count ? 1 : 0;")),
                refuses("equality", "E_INTEGER_CONVERSION", main(start + "^ small == count ? 1 : 0;")),
                refuses("whole division", "E_INTEGER_CONVERSION", main(start + "val a = Integer.div_trunc(small, count); ^ 0;")),
                refuses("fraction", "E_INTEGER_CONVERSION", main(start + "val double a = small / count; ^ 0;")),
                refuses("bits", "E_INTEGER_BITWISE", main(start + "val a = small & small; ^ 0;")),
                refuses("text", "impossible cast", main("val String t = \"x\"; val i32 a = t as i32; ^ 0;")),
                refuses("type test", "E_INTEGER_TYPE_TEST", main(start + "^ (count is type i32) ? 1 : 0;")));
    }

    @TestFactory
    Stream<DynamicTest> literalsTakeTheTypeTheyAreGiven() {
        List<DynamicTest> cases = new ArrayList<>(List.of(
                gives("branches", 3, main("val bool b = false; val i32 a = b ? 1 : 3; ^ a as int;")),
                gives("operand", 8, main("val i32 a = 7; val i32 b = a + 1; ^ b as int;")),
                gives("left operand", 3, main("val i32 a = 7; val i32 b = 10 - a; ^ b as int;")),
                gives("argument", 5, "fnc f(i32 v): int { ^ v as int; }\n" + main("^ f(5);")),
                gives("return", 6, "fnc f(): i32 { ^ 6; }\n" + main("^ f() as int;")),
                gives("option", 4, main("val Option<i32> a = Some(4); ^ match a over on Some(x) -> x as int, on None -> 0 end;")),
                gives("match arm", 2, main("val int k = 1; val i32 a = match k over on 1 -> 2, on _ -> 3 end; ^ a as int;")),
                gives("pattern", 1, main("val i32 a = 7; ^ match a over on 7 -> 1, on _ -> 0 end;")),
                refuses("operand out of range", "E_INTEGER_LITERAL_RANGE", main("val i8 a = 7; ^ a < 128 ? 1 : 0;")),
                refuses("pattern out of range", "E_INTEGER_LITERAL_RANGE",
                        main("val i8 a = 7; ^ match a over on 300 -> 1, on _ -> 0 end;"))));
        LIMITS.forEach((type, range) -> {
            cases.add(gives(type + " smallest", range[0].longValue(),
                    main("val " + type + " a = " + range[0] + "; ^ a as int;")));
            cases.add(gives(type + " largest", range[1].longValue(),
                    main("val " + type + " a = " + range[1] + "; ^ a as int;")));
            cases.add(refuses(type + " below", "E_INTEGER_LITERAL_RANGE",
                    main("val " + type + " a = " + range[0].subtract(BigInteger.ONE) + "; ^ 0;")));
            if (!type.equals("u64")) cases.add(refuses(type + " above", "E_INTEGER_LITERAL_RANGE",
                    main("val " + type + " a = " + range[1].add(BigInteger.ONE) + "; ^ 0;")));
        });
        return cases.stream();
    }

    /** The values this compiler holds: a u64 above the largest int has no representation in it. */
    private static final Map<String, BigInteger[]> LIMITS = limits();

    private static Map<String, BigInteger[]> limits() {
        Map<String, BigInteger[]> limits = new java.util.LinkedHashMap<>();
        for (int bits : new int[] {8, 16, 32}) {
            BigInteger half = BigInteger.ONE.shiftLeft(bits - 1);
            limits.put("i" + bits, new BigInteger[] {half.negate(), half.subtract(BigInteger.ONE)});
            limits.put("u" + bits, new BigInteger[] {BigInteger.ZERO, half.shiftLeft(1).subtract(BigInteger.ONE)});
        }
        limits.put("u64", new BigInteger[] {BigInteger.ZERO, INT_MAX});
        return limits;
    }

    /** Every operator at the limits of every type, against exact arithmetic. */
    @TestFactory
    Stream<DynamicTest> sizedArithmeticKeepsItsRange() {
        List<DynamicTest> cases = new ArrayList<>();
        LIMITS.forEach((type, range) -> {
            String declarations = "fnc add(T a, T b): T { ^ a + b; }\nfnc sub(T a, T b): T { ^ a - b; }\n"
                    .concat("fnc mul(T a, T b): T { ^ a * b; }\nfnc neg(T a): T { ^ -a; }\n")
                    .concat("fnc div(T a, T b): T { ^ Integer.div_trunc(a, b); }").replace("T", type);
            for (BigInteger a : range) for (BigInteger b : List.of(BigInteger.ONE, BigInteger.TWO, range[0], range[1])) {
                check(cases, declarations, type, range, "add", a, b, a.add(b));
                check(cases, declarations, type, range, "sub", a, b, a.subtract(b));
                check(cases, declarations, type, range, "mul", a, b, a.multiply(b));
                if (b.signum() != 0) check(cases, declarations, type, range, "div", a, b, a.divide(b));
            }
            if (range[0].signum() < 0)
                check(cases, declarations, type, range, "div", range[0], BigInteger.ONE.negate(), range[0].negate());
            for (BigInteger a : range) check(cases, declarations, type, range, "neg", a, null, a.negate());
        });
        return cases.stream();
    }

    private static void check(List<DynamicTest> cases, String declarations, String type, BigInteger[] range,
                              String operation, BigInteger a, BigInteger b, BigInteger exact) {
        boolean fits = exact.compareTo(range[0]) >= 0 && exact.compareTo(range[1]) <= 0;
        String call = operation + "(" + a + (b == null ? "" : ", " + b) + ")";
        cases.add(gives(type + " " + call, fits ? exact.longValue() : 73,
                fits ? declarations + "\n" + main("^ " + call + " as int;")
                        : caught(declarations, "val " + type + " r = " + call + "; return 1;")));
    }

    @TestFactory
    Stream<DynamicTest> writtenConversionsKeepTheValueOrThrow() {
        List<DynamicTest> cases = new ArrayList<>();
        LIMITS.forEach((type, range) -> {
            for (BigInteger value : List.of(range[0], range[1], range[0].subtract(BigInteger.ONE), range[1].add(BigInteger.ONE))) {
                if (value.compareTo(INT_MIN) < 0 || value.compareTo(INT_MAX) > 0) continue;
                boolean fits = value.compareTo(range[0]) >= 0 && value.compareTo(range[1]) <= 0;
                String wide = "fnc wide(): int { ^ " + value + "; }";
                cases.add(gives(type + " as " + value, fits ? value.longValue() : 73, caught(wide,
                        "val " + type + " a = wide() as " + type + "; return a as int;")));
                cases.add(gives(type + " as? " + value, fits ? 1 : 0, wide + "\n" + main(
                        "val maybe = wide() as? " + type + "; ^ match maybe over on Some(x) -> 1, on None -> 0 end;")));
            }
        });
        cases.add(gives("sized to sized", 73, caught("fnc wide(): i32 { ^ 300; }",
                "val u8 a = wide() as u8; return 1;")));
        cases.add(gives("alias", 73, caught("define type Small = i8;\nfnc wide(): int { ^ 300; }",
                "val Small a = wide() as Small; return 1;")));
        cases.add(gives("file constant", 10, "define const int LIMIT = 10;\n" + main("val i32 a = LIMIT as i32; ^ a as int;")));
        cases.add(gives("literal", 10, main("val a = 10 as i32; val i32 b = a; ^ b as int;")));
        return cases.stream();
    }

    @TestFactory
    Stream<DynamicTest> sizedValuesFlowThroughOtherForms() {
        return Stream.of(
                gives("lambda", 5, main("val f = fnc(i32 a): i32 -> a + 1; ^ f(4) as int;")),
                gives("lambda overflow", 73, caught("", "val f = fnc(i8 a): i8 -> a + 1; val i8 r = f(127); return 1;")),
                gives("nested sum", 73, caught("fnc f(i8 a): i8 { ^ a + 100 - 100; }", "val i8 r = f(100); return 1;")),
                gives("nested in a call", 6, "fnc f(i32 a): i32 { ^ a + 1; }\n" + main("^ f(f(4)) as int;")),
                // Only a literal takes another type; a sum of two literals is an int.
                refuses("sum of literals", "write 'as i32'", "fnc f(i32 a): i32 { ^ a; }\n" + main("^ f(2 + 2) as int;")),
                gives("loop", 10, main("let mut i32 sum = 0; let mut i32 i = 0; "
                        + "while (i < 5) { set sum <- sum + i; set i <- i + 1; } ^ sum as int;")),
                gives("generic", 8, "fnc same<T>(T a): T { ^ a; }\n" + main("val i32 a = 7; val i32 b = same(a) + 1; ^ b as int;")),
                gives("array", 7, main("let mut Array<i32> xs = new Array<i32>(); xs.push(3); xs.push(4); "
                        + "val i32 sum = xs[0] + xs[1]; ^ sum as int;")),
                refuses("array element", "write 'as i32'",
                        main("let mut Array<i32> xs = new Array<i32>(); val int wide = 5; xs.push(wide); ^ 0;")),
                gives("list", 5, main("val List<i32> xs = [2, 3]; val i32 sum = xs[0] + xs[1]; ^ sum as int;")),
                refuses("list of another type", "expected",
                        main("val List<int> wide = [2, 3]; val List<i32> xs = wide; ^ 0;")),
                gives("for loop", 10, main("let mut i32 sum = 0; for (let mut i32 i = 0; i < 5; i++) { sum += i; } ^ sum as int;")),
                gives("compound overflow", 73, caught("", "let mut u8 a = 250; a += 5; a += 1; return 1;")),
                refuses("index", "write 'as int'", main("val xs = [1, 2]; val i32 i = 1; ^ xs[i];")),
                gives("text", 1, main("val i32 a = 41; ^ (a + 1).to_string() == \"42\" ? 1 : 0;")),
                gives("absolute value", 73, caught("", "val i8 a = -128; val i8 b = Math.abs(a); return 1;")),
                refuses("one type parameter", "conflicting inference",
                        "fnc f<T>(T a, T b): T { ^ a; }\n" + main("val i32 a = 7; val int b = 8; val x = f(a, b); ^ 0;")),
                refuses("union", "E_UNSUPPORTED", "fnc f(i32 | int a): int { ^ 1; }\n" + main("^ 0;")),
                gives("literal beside a sized value", 7, "fnc pick<T>(T a, T b): T { ^ a; }\n" + main(
                        "val i32 a = 3; val xs = [1, a]; val b = true ? a : 4; val i32 c = pick(4, a) - xs[0]; ^ (b + c + xs[0]) as int;")),
                gives("literal arm", 6, "fnc f(Option<i32> m): i32 { val x = match m over on None -> 0, on Some(v) -> v end; ^ x; }\n"
                        + main("^ f(Some(6)) as int;")),
                refuses("branches of two types", "write 'as i32'",
                        main("val i32 a = 3; val int wide = 4; val b = true ? a : wide; ^ 0;")),
                gives("enum payload", 5, "define enum Shape as Circle { r: i32 }, Dot end\n" + main(
                        "val Shape s = Shape.Circle { r: 5 }; ^ match s over on Circle { r } -> r as int, on Dot -> 0 end;")),
                gives("collection callbacks", 10, main("val List<i32> xs = [1, 2, 3]; val ys = xs.filter(|x| -> x > 1); "
                        + "val zs = xs.map(|x| -> x * 2); val i32 sum = xs.reduce(0 as i32, |a, x| -> a + x); "
                        + "val i32 all = ys[0] + zs[0] + sum; ^ all as int;")),
                gives("next to a double", 1, main("val i32 a = 3; ^ a * 0.5 == 1.5 ? 1 : 0;")),
                gives("fraction", 1, main("val i32 a = 3; val i32 b = 2; ^ a / b == 1.5 ? 1 : 0;")));
    }

    private static String actor(String receives, String body, String start) {
        return "define actor K receives " + receives + " as\n"
                + "  state { let int n = 0; }\n  receive(ActorMail<" + receives + "> mail): void { " + body + " }\nend\n"
                + "pub susp fnc main(): int { " + start + " return 42; }\n";
    }

    @TestFactory
    Stream<DynamicTest> messagesAndOtherValuesFollowTheSameRule() {
        String start = "val k = await spawn K(); ";
        String wide = "val int wide = 5; ";
        return Stream.of(
                accepts("send a literal", actor("i32", "val i32 v = mail.value;", start + "k.send(5);")),
                refuses("send an int", "write 'as i32'", actor("i32", "val int n = 1;", start + wide + "k.send(wide);")),
                refuses("send a large literal", "E_INTEGER_LITERAL_RANGE",
                        actor("i8", "val int n = 1;", start + "k.send(300);")),
                gives("default argument", 5, "fnc f(i32 a, i32 b? = 2): int { ^ (a + b) as int; }\n" + main("^ f(3);")),
                refuses("large default argument", "E_INTEGER_LITERAL_RANGE",
                        "fnc f(i32 a, i8 b? = 300): int { ^ 1; }\n" + main("^ f(3);")),
                gives("fallback value", 7, main("val Option<i32> none = None; val i32 a = none.unwrap_or(3); "
                        + "val i32 b = none.unwrap_or_else(|| -> 4); ^ (a + b) as int;")),
                refuses("fallback of another type", "write 'as i32'", main(wide
                        + "val Option<i32> none = None; val i32 a = none.unwrap_or(wide); ^ 0;")),
                accepts("map value", main("let mut Map<String, i32> m = new Map<String, i32>(); m.put(\"a\", 3); ^ 3;")));
    }
    @Test
    void historicalSourcesKeepOneIntegerType() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckNumericProfile(
                "fnc f(int v): i32 { return v; }\npub fnc main(): int { return f(3); }", false, "old.ores"));
    }
}
