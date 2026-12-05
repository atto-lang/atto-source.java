package dev.oreslang.tool;

import dev.oreslang.ast.Ast;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class ToolManifestV1Test {
    private static Ast.Annotation tool(String name, String description) {
        return new Ast.Annotation("tool", List.of(
                Ast.TypeRef.stringLiteral(name),
                Ast.TypeRef.stringLiteral(description)));
    }

    private static Ast.FunctionDecl function(String functionName, String toolName,
                                             String description, List<Ast.Param> parameters,
                                             String resultType) {
        return new Ast.FunctionDecl(
                functionName, Ast.CallableKind.FNC, Ast.Visibility.PUBLIC,
                false, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of(), parameters, Ast.TypeRef.simple(resultType),
                List.of(tool(toolName, description)), List.of(), List.of(), Ast.EffectSpec.none());
    }

    private static Ast.Program program(Ast.FunctionDecl... functions) {
        return new Ast.Program("demo", List.of(), List.of(new Ast.ModuleDecl(
                "math", List.of(), List.of(), List.of(functions), Ast.Visibility.PUBLIC)), List.of());
    }

    @Test
    void emitsCanonicalManifestAndSortsNames() {
        Ast.FunctionDecl zeta = function("zetaImpl", "zeta", "Zeta \"tool\"",
                List.of(new Ast.Param(Ast.TypeRef.simple("string"), "value")),
                "string");
        Ast.FunctionDecl alpha = function("alphaImpl", "alpha", "Add two values",
                List.of(new Ast.Param(Ast.TypeRef.simple("int"), "left"),
                        new Ast.Param(Ast.TypeRef.simple("int"), "right")),
                "int");

        String json = ToolManifestV1.canonicalJson(program(zeta, alpha));
        assertEquals("{\"schema\":\"atto.tool-manifest.v1\",\"tools\":["
                + "{\"name\":\"alpha\",\"description\":\"Add two values\","
                + "\"callable\":\"demo.math.alphaImpl\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
                + "\"left\":{\"type\":\"integer\"},\"right\":{\"type\":\"integer\"}},"
                + "\"required\":[\"left\",\"right\"],\"additionalProperties\":false},"
                + "\"outputSchema\":{\"type\":\"integer\"}},"
                + "{\"name\":\"zeta\",\"description\":\"Zeta \\\"tool\\\"\","
                + "\"callable\":\"demo.math.zetaImpl\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
                + "\"value\":{\"type\":\"string\"}},\"required\":[\"value\"],"
                + "\"additionalProperties\":false},\"outputSchema\":{\"type\":\"string\"}}]}",
                json);
    }

    @Test
    void rejectsPrivateAndUnsupportedCallableShapes() {
        Ast.FunctionDecl privateFunction = new Ast.FunctionDecl(
                "hidden", Ast.CallableKind.FNC, Ast.Visibility.PRIVATE,
                false, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of(), List.of(), Ast.TypeRef.simple("int"),
                List.of(tool("hidden", "private")), List.of(), List.of(), Ast.EffectSpec.none());
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(privateFunction)));

        Ast.FunctionDecl asyncFunction = new Ast.FunctionDecl(
                "asyncWork", Ast.CallableKind.FNC, Ast.Visibility.PUBLIC,
                true, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of(), List.of(), Ast.TypeRef.simple("int"),
                List.of(tool("async_work", "async")), List.of(), List.of(), Ast.EffectSpec.none());
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(asyncFunction)));

        Ast.FunctionDecl generic = new Ast.FunctionDecl(
                "generic", Ast.CallableKind.FNC, Ast.Visibility.PUBLIC,
                false, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of("T"), List.of(), Ast.TypeRef.simple("int"),
                List.of(tool("generic", "generic")), List.of(),
                List.of(new Ast.GenericParameter("T", null)), Ast.EffectSpec.none());
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(generic)));
    }

    @Test
    void rejectsUnsupportedTypesMutableParametersAndDuplicateNames() {
        Ast.FunctionDecl unsupported = function("badType", "bad_type", "bad",
                List.of(new Ast.Param(Ast.TypeRef.simple("List"), "items")), "int");
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(unsupported)));

        Ast.FunctionDecl mutable = function("mutable", "mutable", "bad",
                List.of(new Ast.Param(Ast.TypeRef.simple("int"), "x", false, true, false)), "int");
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(mutable)));

        Ast.FunctionDecl first = function("one", "same", "first", List.of(), "int");
        Ast.FunctionDecl second = function("two", "same", "second", List.of(), "int");
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(first, second)));
    }

    @Test
    void rejectsMalformedAnnotationAndInvalidExternalNames() {
        Ast.FunctionDecl malformed = new Ast.FunctionDecl(
                "bad", Ast.CallableKind.FNC, Ast.Visibility.PUBLIC,
                false, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of(), List.of(), Ast.TypeRef.simple("int"),
                List.of(new Ast.Annotation("tool", List.of(Ast.TypeRef.stringLiteral("only_name")))),
                List.of(), List.of(), Ast.EffectSpec.none());
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(malformed)));

        Ast.FunctionDecl invalidName = function("badName", "UpperCase", "bad",
                List.of(), "int");
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(invalidName)));
    }

    @Test
    void rejectsMalformedUnicodeAndInvalidParameterIdentifiers() {
        Ast.FunctionDecl malformed = function("badUnicode", "bad_unicode",
                List.of(), "int");
        Ast.FunctionDecl withBadDescription = new Ast.FunctionDecl(
                "badUnicode", Ast.CallableKind.FNC, Ast.Visibility.PUBLIC,
                false, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of(), List.of(), Ast.TypeRef.simple("int"),
                List.of(tool("bad_unicode", "bad" + (char) 0xD800 + "description")),
                List.of(), List.of(), Ast.EffectSpec.none());
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(withBadDescription)));

        Ast.FunctionDecl badParameter = function("badParameter", "bad_parameter",
                List.of(new Ast.Param(Ast.TypeRef.simple("int"), "bad-name")), "int");
        assertThrows(IllegalArgumentException.class,
                () -> ToolManifestV1.canonicalJson(program(badParameter)));
    }

    @Test
    void ignoresUnannotatedFunctionsAndProducesAnEmptyManifest() {
        Ast.FunctionDecl ordinary = new Ast.FunctionDecl(
                "ordinary", Ast.CallableKind.FNC, Ast.Visibility.PUBLIC,
                false, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of(), List.of(), Ast.TypeRef.simple("int"),
                List.of(), List.of(), List.of(), Ast.EffectSpec.none());
        assertEquals("{\"schema\":\"atto.tool-manifest.v1\",\"tools\":[]}",
                ToolManifestV1.canonicalJson(program(ordinary)));
    }
}
