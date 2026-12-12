package dev.oreslang.tool;

import dev.oreslang.ast.Ast;

import java.util.List;

public final class ToolManifestV1Smoke {
    private static Ast.Annotation tool(String name, String description) {
        return new Ast.Annotation("tool", List.of(
                Ast.TypeRef.stringLiteral(name), Ast.TypeRef.stringLiteral(description)));
    }

    private static Ast.FunctionDecl function(String functionName, String toolName,
                                             List<Ast.Param> parameters, String resultType) {
        return new Ast.FunctionDecl(functionName, Ast.CallableKind.FNC, Ast.Visibility.PUBLIC,
                false, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of(), parameters, Ast.TypeRef.simple(resultType),
                List.of(tool(toolName, "smoke")), List.of(), List.of(), Ast.EffectSpec.none());
    }

    private static Ast.Program program(Ast.FunctionDecl... functions) {
        return new Ast.Program("demo", List.of(), List.of(new Ast.ModuleDecl(
                "math", List.of(), List.of(), List.of(functions), Ast.Visibility.PUBLIC)), List.of());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void rejects(Runnable work, String message) {
        try { work.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError(message);
    }

    public static void main(String[] args) {
        Ast.FunctionDecl add = function("addImpl", "add",
                List.of(new Ast.Param(Ast.TypeRef.simple("int"), "left"),
                        new Ast.Param(Ast.TypeRef.simple("int"), "right")), "int");
        String manifest = ToolManifestV1.canonicalJson(program(add));
        require(manifest.equals("{\"schema\":\"atto.tool-manifest.v1\",\"tools\":["
                + "{\"name\":\"add\",\"description\":\"smoke\","
                + "\"callable\":\"demo.math.addImpl\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{"
                + "\"left\":{\"type\":\"integer\"},\"right\":{\"type\":\"integer\"}},"
                + "\"required\":[\"left\",\"right\"],\"additionalProperties\":false},"
                + "\"outputSchema\":{\"type\":\"integer\"}}]}"), "canonical JSON mismatch");

        rejects(() -> ToolManifestV1.canonicalJson(program(
                function("one", "same", List.of(), "int"),
                function("two", "same", List.of(), "int"))), "duplicate tool names accepted");

        Ast.FunctionDecl unsupported = function("bad", "bad",
                List.of(new Ast.Param(Ast.TypeRef.simple("List"), "items")), "int");
        rejects(() -> ToolManifestV1.canonicalJson(program(unsupported)), "unsupported type accepted");

        Ast.ModuleDecl annotatedModule = new Ast.ModuleDecl("math",
                List.of(tool("not_callable", "wrong target")), List.of(), List.of(add), Ast.Visibility.PUBLIC);
        Ast.Program wrongTarget = new Ast.Program("demo", List.of(), List.of(annotatedModule), List.of());
        rejects(() -> ToolManifestV1.canonicalJson(wrongTarget), "module @tool was ignored");

        Ast.FunctionDecl invalidParameter = function("badParam", "bad_param",
                List.of(new Ast.Param(Ast.TypeRef.simple("int"), "bad-name")), "int");
        rejects(() -> ToolManifestV1.canonicalJson(program(invalidParameter)),
                "invalid parameter name was accepted");

        Ast.FunctionDecl badDescription = new Ast.FunctionDecl(
                "badDescription", Ast.CallableKind.FNC, Ast.Visibility.PUBLIC,
                false, false, false, false, false, false, Ast.ActorKind.NONE,
                List.of(), List.of(), Ast.TypeRef.simple("int"),
                List.of(tool("bad_description", "bad" + (char) 0xD800 + "description")),
                List.of(), List.of(), Ast.EffectSpec.none());
        rejects(() -> ToolManifestV1.canonicalJson(program(badDescription)),
                "unpaired Unicode surrogate was accepted");

        Ast.FieldDecl annotatedField = new Ast.FieldDecl(
                "field", Ast.Visibility.PUBLIC, Ast.BindingKind.VAL,
                Ast.TypeRef.simple("int"), List.of(tool("not_callable", "Field")),
                null, false);
        Ast.ModuleDecl fieldModule = new Ast.ModuleDecl("math",
                List.of(), List.of(), List.of(annotatedField), Ast.Visibility.PUBLIC);
        Ast.Program wrongFieldTarget = new Ast.Program("demo", List.of(), List.of(fieldModule), List.of());
        rejects(() -> ToolManifestV1.canonicalJson(wrongFieldTarget),
                "field @tool was ignored");

        System.out.println("TOOL_MANIFEST_V1_SMOKE_PASS");
    }
}
