package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.ZordeSchemaGenerator;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.RefinementRules;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class ZordeSchemaGeneratorTest {
    @Test void zodLikeSchemaFirstSourceDerivesSameTypeAsAnnotations() {
        String schemaFirst = "namespace app; "
                + "const PortSchema = Zorde.int().min(1).max(65535); "
                + "type Port = Zorde.infer<PortSchema>;";
        var derived = ZordeSchemaGenerator.planSource(schemaFirst);
        var annotated = ZordeSchemaGenerator.planSource(
                "namespace app; @Min(1) @Max(65535) type Port = int;");
        var with = ZordeSchemaGenerator.planSource(
                "namespace app; type Port = int with value gte 1 and value lte 65535;");
        assertEquals(annotated.schema("app.Port"), derived.schema("app.Port"));
        assertEquals(with.schema("app.Port"), derived.schema("app.Port"));
        assertEquals(annotated.inferType("app.Port").schemaFingerprint(),
                derived.inferType("app.Port").schemaFingerprint());
        assertEquals(annotated.inferType("app.Port").outputRefinement().bounds().size(),
                derived.inferType("app.Port").outputRefinement().bounds().size());
        assertTrue(derived.tryFrom("app.Port", 443L).ok());
        assertFalse(derived.tryFrom("app.Port", 65536L).ok());
        assertFalse(derived.tryFrom("app.Port", 443.0).ok());
        // Compilation still fails closed until the actual typed intrinsic
        // and checked guest constructors have trusted runtime lowering.
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(schemaFirst));
    }

    @Test void compileTimeSchemaFirstStringAndRejectedDynamicInference() {
        var stringSchema = ZordeSchemaGenerator.planSource(
                "namespace app; "
                + "const NameSchema = Zorde.string().minLength(1).maxLength(32); "
                + "type Name = Zorde.infer<NameSchema>;");
        var annotated = ZordeSchemaGenerator.planSource(
                "namespace app; @MinLength(1) @MaxLength(32) type Name = string;");
        assertEquals(annotated.schema("app.Name"), stringSchema.schema("app.Name"));
        assertTrue(stringSchema.tryFrom("app.Name", "😀").ok());
        assertFalse(stringSchema.tryFrom("app.Name", "").ok());
        assertFalse(stringSchema.tryFrom("app.Name", String.valueOf((char)0xD800)).ok());
        assertFalse(stringSchema.inferType("app.Name").outputRefinement().nominal());
        for (String invalid : new String[] {
                "const S = Zorde.int().min(x);",
                "const S = Zorde.int().min(1.0);",
                "const S = Zorde.string().min(1);",
                "const S = Zorde.int().max(0).min(1);",
                "const S = MyValidator();",
                "const S = Zorde.int().min(1).max(3).exclude(1).exclude(2).exclude(3);",
                "let S = Zorde.int().min(1);",
                "const S = Zorde.int().min(1); let S = Zorde.int();",
                "const S = Zorde.int().min(1); val S;",
                "const S = Zorde.int().min(1); const Zorde = 123;"
        }) {
            String source = "namespace app; " + invalid
                    + " type FromSchema = Zorde.infer<S>;";
            assertThrows(IllegalArgumentException.class,
                    () -> ZordeSchemaGenerator.planSource(source), source);
        }
        assertThrows(IllegalArgumentException.class,
                () -> ZordeSchemaGenerator.planSource(
                        "namespace app; type Undefined = Zorde.infer<Missing>;"));
        assertThrows(IllegalArgumentException.class,
                () -> ZordeSchemaGenerator.planSource(
                        "namespace app; const S = Zorde.int(); "
                        + "type Bad = Zorde.infer<S, S>;"));
    }

    @Test void annotationsKeywordAndSymbolsEmitIdenticalSchema() {
        var ann = ZordeSchemaGenerator.planSource(
                "namespace app; @Min(1) @Max(65535) type Port = int;");
        var named = ZordeSchemaGenerator.planSource(
                "namespace app; @Range(min=1,max=65535) type Port = int;");
        var word = ZordeSchemaGenerator.planSource(
                "namespace app; type Port = int with value gte 1 and value lte 65535;");
        var symbol = ZordeSchemaGenerator.planSource(
                "namespace app; type Port = int with value >= 1 and value <= 65535;");
        var expected = ann.schema("app.Port");
        assertEquals(expected, named.schema("app.Port"));
        assertEquals(expected, word.schema("app.Port"));
        assertEquals(expected, symbol.schema("app.Port"));
        assertEquals(64, expected.fingerprint().length());
        assertTrue(expected.accepts(1L));
        assertTrue(expected.accepts(65535L));
        assertFalse(expected.accepts(0L));
        assertFalse(expected.accepts(65536L));
        assertFalse(expected.accepts(1.0));
        assertThrows(IllegalArgumentException.class, () -> ann.schema("other.Port"));
    }

    @Test void privateCheckedConstructionRejectsInvalidOrMutableValues() {
        var plan = ZordeSchemaGenerator.planSource(
                "namespace app; @Range(min=1,max=65535) type Port = int;");
        var valid = plan.tryFrom("app.Port", 443L);
        assertTrue(valid.ok());
        assertEquals(443L, valid.value().intoInner());
        assertEquals("app.Port", valid.value().qualifiedTypeName());
        assertEquals(plan.schema("app.Port").fingerprint(),
                valid.value().schemaFingerprint());
        assertThrows(IllegalStateException.class, valid::error);

        var invalid = plan.tryFrom("app.Port", 65536L);
        assertFalse(invalid.ok());
        assertEquals("constraint_violation", invalid.error().code());
        assertThrows(IllegalStateException.class, invalid::value);
        assertFalse(plan.tryFrom("app.Port", 443).ok());
        assertFalse(plan.tryFrom("app.Port", 443.0).ok());
        assertFalse(plan.tryFrom("app.Port", new StringBuilder("443")).ok());
        assertFalse(plan.tryFrom("app.Port", null).ok());
        assertThrows(IllegalArgumentException.class,
                () -> plan.tryFrom("app.NotFound", 443L));

        var user = ZordeSchemaGenerator.planSource(
                "namespace app; @MinLength(1) define newtype Username(string);");
        assertTrue(user.tryFrom("app.Username", "a").ok());
        assertFalse(user.tryFrom("app.Username", "").ok());
        assertFalse(user.tryFrom("app.Username", String.valueOf((char)0xD800)).ok());
        assertTrue(java.util.Arrays.stream(ZordeSchemaGenerator.Plan.class.getDeclaredConstructors())
                .allMatch(ctor -> java.lang.reflect.Modifier.isPrivate(ctor.getModifiers())));
        assertTrue(java.util.Arrays.stream(ZordeSchemaGenerator.CheckedScalar.class.getDeclaredConstructors())
                .allMatch(ctor -> java.lang.reflect.Modifier.isPrivate(ctor.getModifiers())));
    }

    @Test void unicodeLengthAnnotationParityAndStrictHostValues() {
        var ann = ZordeSchemaGenerator.planSource(
                "namespace app; @MinLength(1) @MaxLength(2) type Name = string;");
        var expression = ZordeSchemaGenerator.planSource(
                "namespace app; type Name = string with length >= 1 and length <= 2;");
        assertEquals(ann.schema("app.Name"), expression.schema("app.Name"));
        var schema = ann.schema("app.Name");
        assertTrue(schema.accepts("😀"));
        assertTrue(schema.accepts("e\u0301"));
        assertFalse(schema.accepts(""));
        assertFalse(schema.accepts("abc"));
        assertFalse(schema.accepts(String.valueOf((char) 0xD800)));
    }

    @Test void qualifiedNominalNamesAvoidCollisions() {
        var a = ZordeSchemaGenerator.planSource(
                "namespace app; @MinLength(1) define newtype Username(string);");
        var b = ZordeSchemaGenerator.planSource(
                "namespace other; @MinLength(1) define newtype Username(string);");
        var one = a.schema("app.Username");
        var two = b.schema("other.Username");
        assertNotEquals(one.fingerprint(), two.fingerprint());
        assertEquals("app.Username", one.nominalIdentity());
        assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planSource(
                "@MinLength(1) define newtype Username(string);"));
    }

    @Test void nominalWithoutBoundsRetainsTypeAndFullDomain() {
        var string = ZordeSchemaGenerator.planSource(
                "namespace app; define newtype Bare(string);");
        var integer = ZordeSchemaGenerator.planSource(
                "namespace app; define newtype Bare(int);");
        var name = string.schema("app.Bare");
        var number = integer.schema("app.Bare");
        assertEquals(0L, name.min());
        assertEquals(Long.MIN_VALUE, number.min());
        assertNotEquals(name.fingerprint(), number.fingerprint());
        assertTrue(string.tryFrom("app.Bare", "").ok());
        assertFalse(string.tryFrom("app.Bare", String.valueOf((char)0xDC00)).ok());
        assertTrue(integer.tryFrom("app.Bare", Long.MIN_VALUE).ok());
        assertFalse(integer.tryFrom("app.Bare", java.math.BigInteger.TEN).ok());
    }

    @Test void planIsImmutableDeterministicallyOrderedAndModuleQualified() {
        var plan = ZordeSchemaGenerator.planSource(
                "namespace app; type Z = int with value gte 0; "
                + "type A = int with value lte 10;");
        assertEquals(List.of("app.A", "app.Z"), List.copyOf(plan.schemas().keySet()));
        assertThrows(UnsupportedOperationException.class,
                () -> plan.schemas().clear());
    }

    @Test void unsupportedSemanticsFailClosed() {
        assertThrows(UnsupportedOperationException.class, () -> ZordeSchemaGenerator.planSource(
                "namespace app; type NonBlank = string where it.trim().length > 0;"));
        assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planSource(
                "namespace app; type Dup = int with value gte 1; "
                        + "type Dup = int with value lte 2;"));
        assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planSource(
                "namespace app; type Missing = int with value gt 9223372036854775807;"));
        assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planSource(
                "namespace app; @Range(min=6,max=5) type Invalid = int;"));

        var imported = new Ast.Program("app",
                List.of(new Ast.ImportDecl(Ast.ImportKind.TYPE,
                        List.of("Remote"), false, null, "external")),
                List.of(new Ast.ModuleDecl("module", List.of())));
        assertThrows(IllegalArgumentException.class,
                () -> ZordeSchemaGenerator.plan(imported));
    }

    @Test void schemaPlanningCannotMakeRefinementsExecutable() {
        String source = "namespace app; @Range(min=1,max=65535) type Port = int;";
        assertNotNull(ZordeSchemaGenerator.planSource(source).schema("app.Port"));
        var err = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(err.getMessage().contains("not yet executable"), err::getMessage);
    }

    @Test void explicitPolicyPlanCannotBecomeLegacyOrCheckedConstruction() {
        String source = "namespace app; type Name = string with min_length 2 and max_length 20 and chars ascii_letters;";
        assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planSource(source));
        var plan = ZordeSchemaGenerator.planSourceWithStringPolicies(source);
        var p = plan.stringPolicy("app.Name");
        assertEquals(2L, p.minimum());
        assertEquals(20L, p.maximum());
        assertEquals(1, p.policy());
        assertTrue(p.accepts("Az"));
        assertFalse(p.accepts("A1"));
        assertFalse(p.accepts("é😀"));
        assertThrows(UnsupportedOperationException.class, () -> plan.stringPolicies().clear());
        assertThrows(IllegalStateException.class, plan::schemas);
        assertThrows(IllegalStateException.class, plan::inferredTypes);
        assertThrows(IllegalArgumentException.class, () -> plan.schema("app.Name"));
        assertThrows(IllegalArgumentException.class, () -> plan.inferType("app.Name"));
        assertThrows(IllegalArgumentException.class, () -> plan.tryFrom("app.Name", "Az"));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
    }

    @Test void candidateFingerprintIncludesPolicyAndCanonicalBounds() {
        var a = ZordeSchemaGenerator.planSourceWithStringPolicies(
                "namespace app; type A = string with min_length 2 and max_length 20 and chars ascii_letters;")
                .stringPolicy("app.A");
        var b = ZordeSchemaGenerator.planSourceWithStringPolicies(
                "namespace app; type B = string with chars ascii_letters and length > 1 and length < 21;")
                .stringPolicy("app.B");
        assertEquals(a, b);
        assertEquals(a.candidateFingerprint(), b.candidateFingerprint());
        assertEquals(64, a.candidateFingerprint().length());
        for(int policy : new int[]{0,2,3})
            assertNotEquals(a.candidateFingerprint(),
                    new dev.oreslang.types.ZordeStringProjection(2,20,policy).candidateFingerprint());
        assertNotEquals(a.candidateFingerprint(),
                new dev.oreslang.types.ZordeStringProjection(2,21,1).candidateFingerprint());
        var legacy = ZordeSchemaGenerator.planSource(
                "namespace app; type A = string with min_length 2 and max_length 20;").schema("app.A");
        assertNotEquals(legacy.fingerprint(), a.candidateFingerprint());
    }

    @Test void mixedPlansDoNotSilentlyDropPoliciesOrDuplicateAliases() {
        var mixed = ZordeSchemaGenerator.planSourceWithStringPolicies(
                "namespace app; type Port = int with value >= 1; type Name = string with chars ascii_letters;");
        assertTrue(mixed.schema("app.Port").accepts(443L));
        assertTrue(mixed.stringPolicy("app.Name").accepts("Ab"));
        assertThrows(IllegalStateException.class, mixed::schemas);
        assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planSourceWithStringPolicies(
                "namespace app; type A = string with chars ascii_letters; type A = int with value >= 1;"));
        assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planSourceWithStringPolicies(
                "namespace app; type A = string; type A = string with chars ascii_letters;"));
    }


    @Test void schemaFirstCharacterPoliciesMatchTypeFirstProjection() {
        for (String[] policy : new String[][] {
                {"asciiLetters", "ascii_letters"}, {"asciiUppercase", "ascii_uppercase"},
                {"asciiLowercase", "ascii_lowercase"}, {"anyCharacters", "any"}}) {
            String schemaFirst = "namespace app; const S = Zorde.string().minLength(2)."
                    + policy[0] + "().maxLength(20); type Name = Zorde.infer<S>;";
            String typeFirst = "namespace app; type Name = string with min_length 2 and max_length 20 and chars "
                    + policy[1] + ";";
            var schema = ZordeSchemaGenerator.planSourceWithStringPolicies(schemaFirst);
            var typed = ZordeSchemaGenerator.planSourceWithStringPolicies(typeFirst);
            assertEquals(typed.stringPolicy("app.Name"), schema.stringPolicy("app.Name"));
            assertEquals(typed.stringPolicy("app.Name").candidateFingerprint(),
                    schema.stringPolicy("app.Name").candidateFingerprint());
            for (String literal : List.of("", "a", "Ab", "AB", "ab", "A1", "é😀", "A".repeat(21)))
                assertEquals(typed.acceptsStringPolicyLiteral("app.Name", literal),
                        schema.acceptsStringPolicyLiteral("app.Name", literal));
            assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planSource(schemaFirst));
            assertThrows(IllegalArgumentException.class, () -> schema.tryFrom("app.Name", "AB"));
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(schemaFirst));
        }
    }

    @Test void staticBuilderRejectsWrongBaseDuplicatePolicyAndExclusions() {
        var plain = dev.oreslang.types.StaticZordeSchema.string().minLength(2);
        var letters = plain.asciiLetters().maxLength(20);
        assertFalse(plain.hasCharacterPolicy());
        assertTrue(letters.acceptsLiteral("Az"));
        assertFalse(letters.acceptsLiteral("A1"));
        assertFalse(letters.acceptsLiteral(42L));
        assertThrows(IllegalArgumentException.class, () -> letters.descriptor(null, false));
        assertThrows(IllegalArgumentException.class, () -> letters.asciiLetters());
        assertThrows(IllegalArgumentException.class, () -> letters.excludingLength(3));
        assertThrows(IllegalArgumentException.class, () -> plain.excludingLength(3).asciiLetters());
        assertThrows(IllegalArgumentException.class, () ->
                dev.oreslang.types.StaticZordeSchema.int64().asciiLetters());
        assertThrows(IllegalArgumentException.class, () -> ZordeSchemaGenerator.planStaticSchemas(
                "app", java.util.Map.of("Name", letters), java.util.Set.of()));
        for (String chain : List.of("Zorde.string().asciiLetters(1)",
                "Zorde.int().asciiLetters()", "Zorde.string().asciiLetters().asciiLowercase()",
                "Zorde.string().excludeLength(2).asciiLetters()",
                "Zorde.string().asciiLetters().excludeLength(2)",
                "Zorde.string().asciiLetters().minLength(3).maxLength(2)",
                "Zorde.string().chars(x)", "Zorde.string().minLength(1)".concat(".minLength(1)".repeat(256)))) {
            String source = "namespace app; const S = " + chain + "; type Name = Zorde.infer<S>;";
            assertThrows(IllegalArgumentException.class,
                    () -> ZordeSchemaGenerator.planSourceWithStringPolicies(source), chain);
        }
    }


    @Test void hostCheckedStringRetainsOnlyTheValidatedImmutablePayload() {
        var plan = ZordeSchemaGenerator.planSourceWithStringPolicies(
                "namespace app; type Name = string with min_length 2 and max_length 20 and chars ascii_letters;");
        String raw = new String("Az");
        var success = plan.tryFromStringPolicy("app.Name", raw);
        assertTrue(success.ok());
        assertSame(raw, success.value().intoInner());
        assertEquals("app.Name", success.value().qualifiedTypeName());
        assertEquals(plan.stringPolicy("app.Name").candidateFingerprint(), success.value().candidateFingerprint());
        assertThrows(IllegalStateException.class, success::error);
        for (Object invalid : new Object[]{null, 42L, new StringBuilder("Az"), "", "A1", "é😀",
                String.valueOf((char)0xd800), String.valueOf((char)0xdc00), "A".repeat(21)}) {
            var failure = plan.tryFromStringPolicy("app.Name", invalid);
            assertFalse(failure.ok());
            assertEquals("constraint_violation", failure.error().code());
            assertEquals(success.value().candidateFingerprint(), failure.error().schemaFingerprint());
            assertThrows(IllegalStateException.class, failure::value);
        }
        assertThrows(IllegalArgumentException.class, () -> plan.tryFromStringPolicy("other.Name", raw));
        assertThrows(IllegalArgumentException.class, () -> plan.tryFrom("app.Name", raw));
        assertTrue(java.util.Arrays.stream(ZordeSchemaGenerator.CheckedString.class.getDeclaredConstructors())
                .allMatch(c -> java.lang.reflect.Modifier.isPrivate(c.getModifiers())));
    }

    @Test void hostWideningRequiresSamePlanAndStructuralEntailment() {
        String source = "namespace app; "
                + "type Upper = string with min_length 3 and max_length 10 and chars ascii_uppercase; "
                + "type Name = string with min_length 2 and max_length 20 and chars ascii_letters; "
                + "type Lower = string with min_length 2 and max_length 20 and chars ascii_lowercase; "
                + "type Any = string with chars any; "
                + "type Legacy = string with length >= 1;";
        var plan = ZordeSchemaGenerator.planSourceWithStringPolicies(source);
        var raw = new String("ABC");
        var upper = plan.tryFromStringPolicy("app.Upper", raw).value();
        var name = plan.widenStringPolicy(upper, "app.Name");
        var any = plan.widenStringPolicy(name, "app.Any");
        assertSame(raw, name.intoInner());
        assertSame(raw, any.intoInner());
        assertEquals("app.Any", any.qualifiedTypeName());
        assertNotEquals(upper.candidateFingerprint(), name.candidateFingerprint());
        assertThrows(IllegalArgumentException.class, () -> plan.widenStringPolicy(name, "app.Upper"));
        assertThrows(IllegalArgumentException.class, () -> plan.widenStringPolicy(upper, "app.Lower"));
        assertThrows(IllegalArgumentException.class, () -> plan.widenStringPolicy(upper, "app.Legacy"));
        assertThrows(IllegalArgumentException.class, () -> plan.widenStringPolicy(upper, "other.Name"));
        var other = ZordeSchemaGenerator.planSourceWithStringPolicies(source);
        assertEquals(plan.stringPolicy("app.Upper").candidateFingerprint(),
                other.stringPolicy("app.Upper").candidateFingerprint());
        assertThrows(IllegalArgumentException.class, () -> other.widenStringPolicy(upper, "app.Name"));
        assertTrue(other.tryFromStringPolicy("app.Name", raw).ok());
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
    }


    private static Ast.CallExpr checkedCall(String expression) {
        var program = Parser.parse("fnc probe() -> int { return " + expression + "; }");
        var function = assertInstanceOf(Ast.FunctionDecl.class,
                program.modules().getFirst().declarations().getFirst());
        var ret = assertInstanceOf(Ast.ReturnStmt.class, function.body().getFirst());
        return assertInstanceOf(Ast.CallExpr.class, ret.value());
    }

    @Test void resolvedStringCallSeparatesLiteralSuccessFailureAndDynamicWork() {
        var plan = ZordeSchemaGenerator.planSourceWithStringPolicies(
                "namespace app; type Name = string with min_length 2 and max_length 20 and chars ascii_letters;");
        for (String s : List.of("Name.try_from(\"Az\")", "Name.try_from(\"AB\")")) {
            var call = checkedCall(s);
            var lowering = plan.planResolvedStringPolicyCall("app.Name", call);
            assertEquals(ZordeSchemaGenerator.StringConstructionDecision.LITERAL_OK, lowering.decision());
            assertEquals("app.Name", lowering.qualifiedTypeName());
            assertSame(plan.stringPolicy("app.Name"), lowering.projection());
            assertSame(call.arguments().getFirst(), lowering.argument());
        }
        for (String s : List.of("Name.try_from(\"A\")", "Name.try_from(\"A1\")", "Name.try_from(\"é😀\")"))
            assertEquals(ZordeSchemaGenerator.StringConstructionDecision.LITERAL_ERR,
                    plan.planResolvedStringPolicyCall("app.Name", checkedCall(s)).decision());
        assertEquals(ZordeSchemaGenerator.StringConstructionDecision.WRONG_LITERAL_TYPE,
                plan.planResolvedStringPolicyCall("app.Name", checkedCall("Name.try_from(42)")).decision());
        var dynamic = checkedCall("Name.try_from(load())");
        var lowering = plan.planResolvedStringPolicyCall("app.Name", dynamic);
        assertEquals(ZordeSchemaGenerator.StringConstructionDecision.REQUIRES_TYPECHECK_AND_VALIDATION,
                lowering.decision());
        assertSame(dynamic.arguments().getFirst(), lowering.argument());
        assertInstanceOf(Ast.CallExpr.class, lowering.argument());
    }

    @Test void checkedCallAnalysisRejectsUnsupportedShapesAndCannotEnableGuestAdmission() {
        String source = "namespace app; type Name = string with chars ascii_letters;";
        var plan = ZordeSchemaGenerator.planSourceWithStringPolicies(source);
        for (String s : List.of("Other.try_from(\"Az\")", "Name.from(\"Az\")",
                "Name.try_from()", "Name.try_from(\"Az\", \"Bz\")", "try_from(\"Az\")",
                "getName().try_from(\"Az\")"))
            assertThrows(IllegalArgumentException.class,
                    () -> plan.planResolvedStringPolicyCall("app.Name", checkedCall(s)), s);
        var explicitGeneric = new Ast.CallExpr(new Ast.MemberExpr(new Ast.NameExpr("Name"), "try_from"),
                List.of(Ast.TypeRef.simple("string")), List.of(new Ast.LiteralExpr("Az")));
        assertThrows(IllegalArgumentException.class,
                () -> plan.planResolvedStringPolicyCall("app.Name", explicitGeneric));
        assertThrows(IllegalArgumentException.class,
                () -> plan.planResolvedStringPolicyCall("other.Name", checkedCall("Name.try_from(\"Az\")")));
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source + " fnc probe() -> int { return Name.try_from(\"Az\"); }"));
    }

}
