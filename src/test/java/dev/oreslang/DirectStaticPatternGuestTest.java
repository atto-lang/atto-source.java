package dev.oreslang;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;
final class DirectStaticPatternGuestTest {
    @Test void orderedScalarDescriptorsExecute() throws Exception {
        for (String defs : new String[]{
                "const Pattern[] ps = [on 5, on 7];",
                "const Pattern[] ps = [on 5, is int];"}) {
            String src = defs + """
                pub fnc main(): void {
                    val int result = match<int> 7 over
                        ps[1] -> 42;
                        %s
                    end;
                    stdio.println(result);
                    return;
                }
                """.formatted(defs.contains("is int") ? "" : "_ -> 0;");
            var typed=TypeChecker.check(Parser.parse(src));
            OwnershipChecker.check(typed);
            var out=new ByteArrayOutputStream();
            try (Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
                ctx.eval(Source.newBuilder(OresLanguage.ID,src,"direct-pattern.ores").mimeType(OresLanguage.MIME_TYPE).build());
            }
            assertEquals("42",out.toString(StandardCharsets.UTF_8).trim());
        }
    }
    @Test void invalidIndicesAndEscapesReject() {
        for(String arm : new String[]{"ps[-1]", "ps[2]", "ps[i]", "ps[0+0]", "ps"}) {
            String src="const Pattern[] ps = [on 5,on 7]; fnc f(): int { return match<int> 7 over "+arm+" -> 42; _ -> 0; end; }";
            assertThrows(IllegalArgumentException.class,()->Parser.parse(src),arm);
        }
        assertThrows(IllegalArgumentException.class,()->Parser.parse("const Pattern[] ps = [on 5,on 7]; fnc f(): int { return ps[0]; }"));
    }

    @Test void storedClosedOptionDescriptorsAndBareGuardedArms() throws Exception {
        String src = """
            const Pattern absent = None;
            const Pattern[] ps = [Some(on 42), Some(), None];
            fnc classify(Option<int> x): int {
                return match<int> first x over
                    ps[0] -> 42;
                    ps[1] -> 7;
                    absent -> 0;
                end;
            }
            fnc guarded(Option<int> x): int {
                match x over
                    Some(n) when n > 100 -> { return 99; }
                    Some(n) when n > 0 -> { return n; }
                    Some(_) -> { return 7; }
                    None -> { return 0; }
                end
            }
            pub fnc main(): void {
                stdio.println(classify(Some(42)));
                stdio.println(classify(Some(1)));
                stdio.println(classify(None));
                stdio.println(guarded(Some(42)));
                stdio.println(guarded(Some(-1)));
                stdio.println(guarded(None));
                return;
            }
            """;
        var typed=TypeChecker.check(Parser.parse(src));
        OwnershipChecker.check(typed);
        var out=new ByteArrayOutputStream();
        try (Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
            ctx.eval(Source.newBuilder(OresLanguage.ID,src,"stored-option-pattern.ores").mimeType(OresLanguage.MIME_TYPE).build());
        }
        assertEquals("42\n7\n0\n42\n7\n0",out.toString(StandardCharsets.UTF_8).trim().replace("\r",""));
    }
    @Test void storedOptionDescriptorsCannotBindOrEscape() {
        for (String decl : new String[]{
                "const Pattern p = Some(n);",
                "const Pattern p = Some(on n);",
                "const Pattern p = None();",
                "const Pattern[] ps = [Some(n),None];",
                "const Pattern Some = on 42;"}) {
            assertThrows(IllegalArgumentException.class,()->Parser.parse(decl+" fnc f(): int { return 42; }"),decl);
        }
        assertThrows(IllegalArgumentException.class,()->Parser.parse("const Pattern p = Some(); fnc f(): int { return p; }"));
    }

    @Test void nestedClosedOptionPreservesInnerAndOuterIdentity() throws Exception {
        String src = """
            const Pattern[] ps = [Some(Some(on 42)), Some(None), Some(Some(_)), None];
            fnc classify(Option<Option<int>> x): int {
                return match<int> first x over
                    ps[0] -> 42;
                    ps[1] -> 7;
                    ps[2] -> 3;
                    ps[3] -> 0;
                end;
            }
            pub fnc main(): void {
                stdio.println(classify(Some(Some(42))));
                stdio.println(classify(Some(None)));
                stdio.println(classify(Some(Some(9))));
                stdio.println(classify(None));
                return;
            }
            """;
        var typed=TypeChecker.check(Parser.parse(src));
        OwnershipChecker.check(typed);
        var out=new ByteArrayOutputStream();
        try (Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
            ctx.eval(Source.newBuilder(OresLanguage.ID,src,"nested-closed-pattern.ores").mimeType(OresLanguage.MIME_TYPE).build());
        }
        assertEquals("42\n7\n3\n0",out.toString(StandardCharsets.UTF_8).trim().replace("\r",""));
    }
    @Test void nestedStoredDescriptorRejectsBinderAndDepthOverflow() {
        assertThrows(IllegalArgumentException.class,()->Parser.parse("const Pattern p = Some(Some(n)); fnc f(): int { return 42; }"));
        String deeplyNested="Some(".repeat(17)+"_"+")".repeat(17);
        assertThrows(IllegalArgumentException.class,()->Parser.parse("const Pattern p = "+deeplyNested+"; fnc f(): int { return 42; }"));
    }
    @Test void indexedDescriptorsPreserveFullWidthAndSemanticCoverage() throws Exception {
        for (String src : new String[]{"const Pattern[] ps = [on 1,on 4294967297]; fnc classify(int x): int { return match<int> x over ps[0] -> 0; ps[1] -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(4294967297)); return; }",
                "const Pattern[] ps = [on 1,on 4294967297]; fnc classify(int x): int { return match<int> x over ps[0] -> 42; ps[1] -> 0; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(1)); return; }"}) {
            var typed=TypeChecker.check(Parser.parse(src));
            OwnershipChecker.check(typed);
            var out=new ByteArrayOutputStream();
            try (Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
                ctx.eval(Source.newBuilder(OresLanguage.ID,src,"wide-pattern.ores").mimeType(OresLanguage.MIME_TYPE).build());
            }
            assertEquals("42",out.toString(StandardCharsets.UTF_8).trim());
        }
        for (String src : new String[]{"const Pattern[] ps = [on 5,on 5]; fnc classify(int x): int { return match<int> x over ps[0] -> 42; ps[1] -> 0; _ -> 0; end; } pub fnc main(): int { return classify(5); }",
                "const Pattern[] ps = [on 5,on 7]; fnc classify(int x): int { return match<int> x over ps[0] -> 42; ps[1] -> 0; end; } pub fnc main(): int { return classify(5); }"}) {
            assertThrows(RuntimeException.class, () -> TypeChecker.check(Parser.parse(src)),src);
        }
    }
    @Test void namedEqualityEnumsExecute() throws Exception {
        for (String src : new String[]{"define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Five -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Alias -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Exactly(-7) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(-7)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Exactly(1) -> 0; P.Exactly(4294967297) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(4294967297)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Exactly(-9223372036854775808) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(-9223372036854775808)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Exactly(9223372036854775807) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(9223372036854775807)); return; }"}) {
            var typed=TypeChecker.check(Parser.parse(src));
            OwnershipChecker.check(typed);
            var out=new ByteArrayOutputStream();
            try (Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
                ctx.eval(Source.newBuilder(OresLanguage.ID,src,"named-pattern.ores").mimeType(OresLanguage.MIME_TYPE).build());
            }
            assertEquals("42",out.toString(StandardCharsets.UTF_8).trim(),src);
        }
    }
    @Test void namedEqualityEnumsRejectInvalidPatterns() {
        for (String src : new String[]{"define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Five -> 42; P.Alias -> 0; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Five -> 42; P.Exactly(5) -> 0; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Five -> 42; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Exactly(true) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Exactly(x) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Missing -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as A -> P.B B -> P.A end fnc f(): int { return 42; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Five when false -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(bool x): int { return match<int> x over P.Five -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(true)); return; }",
                "define enum P as Five -> on 5 Alias -> P.Five Exactly(int x) -> on x end fnc classify(int x): int { return match<int> x over P.Five -> 42; _ -> false; end; } pub fnc main(): void { stdio.println(classify(5)); return; }"}) {
            assertThrows(RuntimeException.class, () -> TypeChecker.check(Parser.parse(src)),src);
        }
    }
    @Test void namedRangeEnumsExecute() throws Exception {
        for(String src:new String[]{"define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative -> 42; Sign.Zero -> 0; Sign.Positive -> 1; end; } pub fnc main(): void { stdio.println(classify(-9223372036854775808)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative -> 42; Sign.Zero -> 0; Sign.Positive -> 1; end; } pub fnc main(): void { stdio.println(classify(-1)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative -> 0; Sign.Zero -> 42; Sign.Positive -> 1; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative -> 0; Sign.Zero -> 1; Sign.Positive -> 42; end; } pub fnc main(): void { stdio.println(classify(1)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative -> 0; Sign.Zero -> 1; Sign.Positive -> 42; end; } pub fnc main(): void { stdio.println(classify(9223372036854775807)); return; }",
                "define enum P as A -> on 1..10 B -> P.A end fnc classify(int x): int { return match<int> x over P.B -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(10)); return; }",
                "define enum P as A -> on -9223372036854775808..9223372036854775807 end fnc classify(int x): int { return match<int> x over P.A -> 42; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Positive -> 42; Sign.Negative -> 0; Sign.Zero -> 1; end; } pub fnc main(): void { stdio.println(classify(1)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc poison(): int { stdio.println(99); return 0; } fnc classify(int x): int { return match<int> x over Sign.Negative -> poison(); Sign.Zero -> 42; Sign.Positive -> poison(); end; } pub fnc main(): void { stdio.println(classify(0)); return; }"}) {
            var typed=TypeChecker.check(Parser.parse(src));
            OwnershipChecker.check(typed);
            var out=new ByteArrayOutputStream();
            try(Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
                ctx.eval(Source.newBuilder(OresLanguage.ID,src,"named-range.ores").mimeType(OresLanguage.MIME_TYPE).build());
            }
            assertEquals("42",out.toString(StandardCharsets.UTF_8).trim(),src);
        }
    }
    @Test void namedRangeEnumsReject() {
        for(String src:new String[]{"define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative -> 42; Sign.Positive -> 0; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative -> 42; Sign.Zero -> 0; Sign.Positive -> 1; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum P as A -> on <= 0 B -> on >= 0 end fnc classify(int x): int { return match<int> x over P.A -> 42; P.B -> 0; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum P as A -> on 10..1 end fnc classify(int x): int { return match<int> x over P.A -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum P as A -> on > 9223372036854775807 end fnc classify(int x): int { return match<int> x over P.A -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative when false -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(int x): int { return match<int> x over Sign.Negative -> 42; _ -> false; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum Sign as Negative -> on < 0 Zero -> on 0 Positive -> on > 0 end fnc classify(bool x): int { return match<int> x over Sign.Negative -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(true)); return; }"}) {
            assertThrows(RuntimeException.class,()->TypeChecker.check(Parser.parse(src)),src);
        }
    }
    @Test void parameterRangeEnumsExecute() throws Exception {
        for(String src:new String[]{"define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(1,10) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(10)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(1,10) -> 0; _ -> 42; end; } pub fnc main(): void { stdio.println(classify(11)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Below(0) -> 42; P.Exactly(0) -> 0; P.Above(0) -> 1; end; } pub fnc main(): void { stdio.println(classify(-9223372036854775808)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Below(0) -> 0; P.Exactly(0) -> 42; P.Above(0) -> 1; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Below(0) -> 0; P.Exactly(0) -> 1; P.Above(0) -> 42; end; } pub fnc main(): void { stdio.println(classify(9223372036854775807)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.AtMost(4294967296) -> 0; P.AtLeast(4294967297) -> 42; end; } pub fnc main(): void { stdio.println(classify(4294967297)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(-9223372036854775808,9223372036854775807) -> 42; end; } pub fnc main(): void { stdio.println(classify(0)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(5,5) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }"}) {
            var typed=TypeChecker.check(Parser.parse(src));
            OwnershipChecker.check(typed);
            var out=new ByteArrayOutputStream();
            try(Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
                ctx.eval(Source.newBuilder(OresLanguage.ID,src,"parameter-range.ores").mimeType(OresLanguage.MIME_TYPE).build());
            }
            assertEquals("42",out.toString(StandardCharsets.UTF_8).trim(),src);
        }
    }
    @Test void parameterRangeEnumsReject() {
        for(String src:new String[]{"define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(10,1) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Below(-9223372036854775808) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Above(9223372036854775807) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.AtMost(0) -> 42; P.AtLeast(0) -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Below(0) -> 42; P.Above(0) -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(-9223372036854775808,9223372036854775807) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(1) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(1,2,3) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(x,5) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(true,5) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as Exactly(int x) -> on x Between(int lo, int hi) -> on lo..hi Below(int limit) -> on < limit Above(int limit) -> on > limit AtMost(int limit) -> on <= limit AtLeast(int limit) -> on >= limit end fnc classify(int x): int { return match<int> x over P.Between(1,9223372036854775808) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as A(int x,int x) -> on x..x end fnc classify(int x): int { return match<int> x over P.A(5,7) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as A(int x,int y) -> on y..x end fnc classify(int x): int { return match<int> x over P.A(5,7) -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }",
                "define enum P as A(int x) -> on x B -> P.A end fnc classify(int x): int { return match<int> x over P.A -> 42; _ -> 0; end; } pub fnc main(): void { stdio.println(classify(5)); return; }"}) {
            assertThrows(RuntimeException.class,()->TypeChecker.check(Parser.parse(src)),src);
        }
    }
}
