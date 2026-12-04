package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.RefinementRules;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Parse and normalization gates; does NOT assert executable refinement semantics.
 */
final class RefinementSyntaxGateTest {
    private static Ast.TypeAliasDecl alias(String source) {
        Ast.Program program = Parser.parse(source);
        return assertInstanceOf(Ast.TypeAliasDecl.class,
                program.modules().getFirst().declarations().getFirst());
    }


    @Test void inclusiveLengthRangeIsCheckedAtAllAvailableBoundaries() {
        // Parser-time contradiction detection is mandatory even while source
        // refinement construction remains deliberately fail-closed.
        Ast.TypeAliasDecl bounded = alias(
                "type X = string with length gte 4 and length lte 7;");
        RefinementRules.Interval interval = RefinementRules.normalize(
                bounded.target(), bounded.refinement().bounds());
        assertEquals(4L, interval.min());
        assertEquals(7L, interval.max());

        var descriptor = RefinementRules.descriptor(
                null, bounded.target(), bounded.refinement());
        for (String accepted : new String[] {"abcd", "abcdefg", "😀abc", "😀abcdef"}) {
            assertTrue(RefinementRules.accepts(bounded.target(), bounded.refinement(), accepted));
            assertTrue(descriptor.accepts(accepted));
            assertTrue(RefinementRules.tryFrom(
                    bounded.name(), bounded.target(), bounded.refinement(), accepted).ok());
        }
        for (String rejected : new String[] {"abc", "abcdefgh", "😀ab", "😀abcdefg"}) {
            assertFalse(RefinementRules.accepts(bounded.target(), bounded.refinement(), rejected));
            assertFalse(descriptor.accepts(rejected));
            assertFalse(RefinementRules.tryFrom(
                    bounded.name(), bounded.target(), bounded.refinement(), rejected).ok());
        }

        for (String impossible : new String[] {
                "type X = string with length gte 4 and length lte 3;",
                "type X = string with length >= 4 and length <= 3;",
                "type X = string with length lte 3 and length gte 4;",
                "@MinLength(4) @MaxLength(3) type X = string;"
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse(impossible), impossible);
        }
        assertThrows(IllegalArgumentException.class,
                () -> RefinementRules.normalize(bounded.target(), List.of(
                        new Ast.RefinementBound("length", "gte", 4),
                        new Ast.RefinementBound("length", "lte", 3))));
        IllegalArgumentException notExecutable = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(
                        "type X = string with length gte 4 and length lte 7;"));
        assertTrue(notExecutable.getMessage().contains("not yet executable"),
                notExecutable::getMessage);
    }

    @Test void annotationsAndWithNormalizeToSameBounds() {
        Ast.TypeAliasDecl annotation = alias("@Length(eq=10) type Foo = string;");
        Ast.TypeAliasDecl keyword = alias("type Foo = string with length eq 10;");
        Ast.TypeAliasDecl symbolic = alias("type Foo = string with length == 10;");
        assertEquals(annotation.refinement().bounds(), keyword.refinement().bounds());
        assertEquals(keyword.refinement().bounds(), symbolic.refinement().bounds());
        assertEquals(List.of(new Ast.RefinementBound("length", "eq", 10)),
                annotation.refinement().bounds());
    }

    @Test void sizeRangeAndNotEmptyArePreserved() {
        Ast.TypeAliasDecl named = alias("@Size(min=1,max=32) type Username = string;");
        assertEquals(List.of(new Ast.RefinementBound("length", "gte", 1),
                             new Ast.RefinementBound("length", "lte", 32)),
                named.refinement().bounds());
        Ast.TypeAliasDecl nonEmpty = alias("@NotEmpty type NonEmpty = string;");
        Ast.TypeAliasDecl nonEmptySymbolic =
                alias("type NonEmpty = string with length > 0;");
        assertEquals(List.of(new Ast.RefinementBound("length", "gt", 0)),
                nonEmpty.refinement().bounds());
        assertEquals(nonEmpty.refinement().bounds(), nonEmptySymbolic.refinement().bounds());
    }

    @Test void scalarAnnotationsShareCanonicalRefinementRules() {
        Ast.TypeAliasDecl lengthAnnotations =
                alias("@MinLength(3) @MaxLength(32) type Username = string;");
        Ast.TypeAliasDecl lengthWith =
                alias("type Username = string with length gte 3 and length lte 32;");
        Ast.TypeAliasDecl lengthSymbols =
                alias("type Username = string with length >= 3 and length <= 32;");
        assertEquals(lengthWith.refinement().bounds(), lengthAnnotations.refinement().bounds());
        assertEquals(lengthSymbols.refinement().bounds(), lengthAnnotations.refinement().bounds());

        Ast.TypeAliasDecl numericAnnotations =
                alias("@Min(1) @Max(65535) type Port = int;");
        Ast.TypeAliasDecl numericRange =
                alias("@Range(min=1,max=65535) type Port = int;");
        Ast.TypeAliasDecl numericWith =
                alias("type Port = int with value gte 1 and value lte 65535;");
        assertEquals(numericWith.refinement().bounds(), numericAnnotations.refinement().bounds());
        assertEquals(numericRange.refinement().bounds(), numericAnnotations.refinement().bounds());

        Ast.TypeAliasDecl pct = alias("@Range(min=0,max=100) type Percentage = int;");
        assertEquals(List.of(new Ast.RefinementBound("value", "gte", 0),
                             new Ast.RefinementBound("value", "lte", 100)),
                pct.refinement().bounds());
        assertTrue(alias("@MinLength(1) define newtype Username(string);").refinement().nominal());
    }

    @Test void invalidScalarAnnotationsRejectInsteadOfWeakening() {
        String[] invalid = {
                "@MinLength(1) type Bad = int;",
                "@MaxLength(2) type Bad = int;",
                "@Min(1) type Bad = string;",
                "@Max(2) type Bad = string;",
                "@Range(min=1,max=4) type Bad = string;",
                "@MinLength() type Bad = string;",
                "@MaxLength(1, 2) type Bad = string;",
                "@Min(foo) type Bad = int;",
                "@Range(min=1,min=2) type Bad = int;",
                "@Range(foo=1) type Bad = int;",
                "@Range() type Bad = int;",
                "@Min(5) @Max(4) type Bad = int;",
                "@MinLength(10) @MaxLength(5) type Bad = string;"
        };
        for (String source : invalid) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), source);
        }
    }

    @Test void rangeKeywordAndSymbolSpellingsNormalizeIdentically() {
        Ast.TypeAliasDecl keywords = alias(
                "type Port = int with value gte 1 and value lte 65535;");
        Ast.TypeAliasDecl symbols = alias(
                "type Port = int with value >= 1 and value <= 65535;");
        assertEquals(keywords.refinement().bounds(), symbols.refinement().bounds());
        assertEquals(List.of(new Ast.RefinementBound("value", "gte", 1),
                             new Ast.RefinementBound("value", "lte", 65535)), keywords.refinement().bounds());

        Ast.TypeAliasDecl pctKeywords = alias(
                "type Percentage = int with value gte 0 and value lte 100;");
        Ast.TypeAliasDecl pctSymbols = alias(
                "type Percentage = int with value >= 0 and value <= 100;");
        assertEquals(pctKeywords.refinement().bounds(), pctSymbols.refinement().bounds());
        assertEquals(List.of(new Ast.RefinementBound("value", "gte", 0),
                             new Ast.RefinementBound("value", "lte", 100)), pctKeywords.refinement().bounds());
    }

    @Test void newtypeRetainsNominalMarker() {
        Ast.TypeAliasDecl nominal = alias(
                "define newtype Username(string) with length gte 1 and length lte 32;");
        assertTrue(nominal.refinement().nominal());
        assertEquals(2, nominal.refinement().bounds().size());
        assertEquals("string", nominal.target().name());
        assertTrue(alias("@NotEmpty define newtype N(string);").refinement().nominal());
        assertTrue(alias("newtype N(string);").refinement().nominal());
    }

    @Test void whereIsRetainedButNotAdmitted() {
        Ast.TypeAliasDecl predicate = alias(
                "type NonBlank = string where it.trim().length > 0;");
        assertNotNull(predicate.refinement().whereExpression());
        assertTrue(predicate.refinement().whereExpression().contains("trim"));
    }

    @Test void rejectBadComparisonAndContradictions() {
        String[] invalid = {
                "type A = int with value ge 1;",
                "type A = int with value le 10;",
                "type A = int with value neq 10;",
                "type A = string with length gt 10 and length lt 5;",
                "type A = string with length eq -1;",
                "type A = int with length gt 0;",
                "type A = string with length gt foo();",
                "type A = string with length gt 0 or length eq 5;",
                "@Size(min=8,max=4) type A = string;",
                "@Unknown type A = string;"
        };
        for (String source : invalid) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), source);
        }
    }

    @Test void compilerFailsClosedOnEveryParsedRefinement() {
        String[] source = {
                "@Size(min=1,max=32) type A = string;",
                "type B = string with length gt 0;",
                "define newtype C(string) with length gte 1;",
                "type D = string where it.length > 0;",
                "type Port = int with value gte 1 and value lte 65535;",
                "type Port = int with value >= 1 and value <= 65535;",
                "type Percentage = int with value gte 0 and value lte 100;",
                "type Percentage = int with value >= 0 and value <= 100;"
        };
        for (String s : source) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(s), s);
            assertTrue(ex.getMessage().contains("not yet executable"), ex::getMessage);
        }
    }


    @Test void unenforcedConstraintAnnotationsFailClosed() {
        String[][] invalid = {
                {"@NotEmpty pub fnc main(): void { return; }", "not yet executable"},
                {"@MinLength(1) pub fnc main(): void { return; }", "not yet executable"},
                {"@Max(10) pub fnc main(): void { return; }", "not yet executable"},
                {"define class Person as @NotEmpty name: string; end", "not yet executable"},
                {"pub fnc main(): void { @NotEmpty val string value = \"x\"; return; }",
                        "unsupported local annotation @NotEmpty"}
        };
        for (String[] testCase : invalid) {
            String source = testCase[0];
            String expected = testCase[1];
            IllegalArgumentException error = assertThrows(
                    IllegalArgumentException.class, () -> Parser.parse(source), source);
            assertTrue(error.getMessage().contains(expected),
                    () -> "constraint annotation silently ignored or failed for wrong reason: " + error.getMessage());
        }
        assertNotNull(alias("@NotEmpty type N = string;").refinement());
        assertNotNull(alias("@Size(min=1) define newtype N(string);").refinement());
    }

    @Test void existingAliasesRemainUnchanged() {
        Ast.TypeAliasDecl ordinary = alias("type Normal = string;");
        assertNull(ordinary.refinement());
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                "type Normal = string; pub fnc main(): void { return; }"));
    }

    @Test void stringPolicyProjectionPreservesMetadataAndDeniesLegacyDescriptor() {
        var name = alias("type ASCIIName = string with min_length 2 and max_length 20 and chars ascii_letters;");
        assertTrue(name.refinement().bounds().contains(new Ast.RefinementBound("chars", "eq", 1)));
        var p = dev.oreslang.types.ZordeStringProjection.from(name.target(), name.refinement());
        assertEquals(2L, p.minimum());
        assertEquals(20L, p.maximum());
        assertEquals(1, p.policy());
        for (String s : List.of("Az", "A".repeat(20))) assertTrue(p.accepts(s), s);
        for (String s : List.of("", "A", "A".repeat(21), "A1", "A_", "Aé", "Ａb", "é😀",
                String.valueOf((char)0xd800), String.valueOf((char)0xdc00)))
            assertFalse(p.accepts(s), s);
        assertFalse(p.accepts(42L));
        assertThrows(IllegalArgumentException.class, () ->
                RefinementRules.descriptor(null, name.target(), name.refinement()));
        assertThrows(IllegalArgumentException.class, () ->
                dev.oreslang.types.StaticZordeSchema.fromRefinement(name.target(), name.refinement()));
        assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheck("type ASCIIName = string with chars ascii_letters;"));
    }

    @Test void stringProjectionReusesExistingBoundsAndConservativeEntailment() {
        var z = alias("type Z = string with length < 4 and length > 1;");
        var p = dev.oreslang.types.ZordeStringProjection.from(z.target(), z.refinement());
        assertEquals(2L, p.minimum());
        assertEquals(3L, p.maximum());
        assertTrue(p.accepts("é😀"));
        assertTrue(p.accepts("e\u0301"));
        assertTrue(p.accepts("🇵🇪"));
        assertFalse(p.accepts("😀"));
        assertFalse(p.accepts("four"));
        var u = alias("type Username = string with min_length 3 and max_length 32;");
        assertEquals(new dev.oreslang.types.ZordeStringProjection(3, 32, 0),
                dev.oreslang.types.ZordeStringProjection.from(u.target(), u.refinement()));
        var upper = new dev.oreslang.types.ZordeStringProjection(3, 10, 2);
        var letters = new dev.oreslang.types.ZordeStringProjection(2, 20, 1);
        var any = new dev.oreslang.types.ZordeStringProjection(0, 32, 0);
        assertTrue(upper.entails(letters));
        assertTrue(letters.entails(any));
        assertFalse(letters.entails(upper));
        assertFalse(any.entails(letters));
    }

    @Test void stringProjectionRejectsUnsupportedOrLossyPredicates() {
        for (String s : List.of(
                "type X = string with chars han;",
                "type X = string with chars uppercase;",
                "type X = string with chars ascii_letters and chars ascii_letters;",
                "type X = int with chars ascii_letters;",
                "type X = int with min_length 2;",
                "type X = string with min_length -1;",
                "type X = string with max_length -1;",
                "type X = string with min_length 4 and max_length 3;",
                "type X = string with chars ascii_letters and length ne 2;",
                "type X = string with chars ascii_letters and length > 9223372036854775807;",
                "define newtype X(string) with chars ascii_letters;"))
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(s), s);
        var hole = alias("type X = string with length ne 2;");
        assertThrows(IllegalArgumentException.class, () ->
                dev.oreslang.types.ZordeStringProjection.from(hole.target(), hole.refinement()));
        assertThrows(IllegalArgumentException.class, () ->
                new dev.oreslang.types.ZordeStringProjection(0, 4, 6));
    }

}
