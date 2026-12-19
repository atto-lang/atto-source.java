package dev.oreslang.tool;

import dev.oreslang.ast.Ast;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic v1 descriptor derivation from a typed Atto AST.
 *
 * <p>This is a closed, post-type-check export helper. It is not a parser,
 * permission grant, runtime listener, provider adapter, or proof of transitive
 * effects. Only explicitly annotated public top-level synchronous functions
 * with by-value scalar parameters/results are admitted. Unsupported signatures
 * are rejected rather than approximated.</p>
 */
public final class ToolManifestV1 {
    public static final String ANNOTATION = "tool";
    public static final String SCHEMA = "atto.tool-manifest.v1";
    public static final int MAX_TOOLS = 256;
    public static final int MAX_PARAMETERS = 32;
    public static final int MAX_DESCRIPTION = 512;

    public record Parameter(String name, String jsonType) {
        public Parameter {
            Objects.requireNonNull(name, "parameter name");
            Objects.requireNonNull(jsonType, "JSON type");
        }
    }

    public record Export(
            String name,
            String description,
            String qualifiedName,
            List<Parameter> parameters,
            String resultType) {
        public Export {
            Objects.requireNonNull(name, "tool name");
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(qualifiedName, "qualified callable name");
            parameters = List.copyOf(parameters);
            Objects.requireNonNull(resultType, "result type");
        }
    }

    private ToolManifestV1() { }

    /** Derive deterministic exports from a checked program AST. */
    public static List<Export> exports(Ast.Program program) {
        Objects.requireNonNull(program, "program");
        List<Export> result = new ArrayList<>();
        Set<String> names = new HashSet<>();

        for (Ast.ModuleDecl module : program.modules()) {
            if (!toolAnnotations(module.annotations()).isEmpty()) {
                throw invalid(module.name(), "@tool is valid only on a top-level function");
            }
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.ClassDecl klass) {
                    if (!toolAnnotations(klass.annotations()).isEmpty()) {
                        throw invalid(klass.name(), "@tool is valid only on a top-level function");
                    }
                    continue;
                }
                if (declaration instanceof Ast.FieldDecl field) {
                    if (!toolAnnotations(field.annotations()).isEmpty()) {
                        throw invalid(field.name(), "@tool is valid only on a top-level function");
                    }
                    continue;
                }
                if (!(declaration instanceof Ast.FunctionDecl function)) {
                    continue;
                }
                List<Ast.Annotation> annotations = toolAnnotations(function.annotations());
                if (annotations.isEmpty()) {
                    continue;
                }
                if (annotations.size() != 1) {
                    throw invalid(function.name(), "duplicate @tool annotation");
                }
                Export export = derive(program.namespace(), module, function, annotations.getFirst());
                if (!names.add(export.name())) {
                    throw invalid(function.name(), "duplicate exported tool name '" + export.name() + "'");
                }
                if (result.size() == MAX_TOOLS) {
                    throw invalid(function.name(), "tool manifest exceeds " + MAX_TOOLS + " entries");
                }
                result.add(export);
            }
        }
        result.sort(Comparator.comparing(Export::name));
        return List.copyOf(result);
    }

    /** Canonical JSON with stable tool ordering and declaration parameter order. */
    public static String canonicalJson(Ast.Program program) {
        List<Export> exports = exports(program);
        StringBuilder out = new StringBuilder(256);
        out.append("{\"schema\":");
        quote(out, SCHEMA);
        out.append(",\"tools\":[");
        for (int i = 0; i < exports.size(); i++) {
            if (i != 0) out.append(',');
            Export tool = exports.get(i);
            out.append("{\"name\":");
            quote(out, tool.name());
            out.append(",\"description\":");
            quote(out, tool.description());
            out.append(",\"callable\":");
            quote(out, tool.qualifiedName());
            out.append(",\"inputSchema\":{\"type\":\"object\",\"properties\":{");
            for (int j = 0; j < tool.parameters().size(); j++) {
                if (j != 0) out.append(',');
                Parameter parameter = tool.parameters().get(j);
                quote(out, parameter.name());
                out.append(":{\"type\":");
                quote(out, parameter.jsonType());
                out.append('}');
            }
            out.append("},\"required\":[");
            for (int j = 0; j < tool.parameters().size(); j++) {
                if (j != 0) out.append(',');
                quote(out, tool.parameters().get(j).name());
            }
            out.append("],\"additionalProperties\":false},\"outputSchema\":{\"type\":");
            quote(out, tool.resultType());
            out.append("}}");
        }
        return out.append("]}").toString();
    }

    private static Export derive(String namespace, Ast.ModuleDecl module,
                                 Ast.FunctionDecl function, Ast.Annotation annotation) {
        if (module.visibility() != Ast.Visibility.PUBLIC
                || function.visibility() != Ast.Visibility.PUBLIC) {
            throw invalid(function.name(), "@tool requires a public module and public function");
        }
        if (function.kind() != Ast.CallableKind.FNC
                || function.actorKind() != Ast.ActorKind.NONE
                || function.async() || function.suspends() || function.generator()
                || function.structural() || function.nonLexical() || function.trapped()) {
            throw invalid(function.name(), "@tool v1 supports only ordinary synchronous top-level fnc");
        }
        if (!function.genericParameters().isEmpty()) {
            throw invalid(function.name(), "@tool v1 does not export generic functions");
        }
        if (annotation.arguments().size() != 2
                || !annotation.arguments().get(0).isStringLiteral()
                || !annotation.arguments().get(1).isStringLiteral()) {
            throw invalid(function.name(), "@tool requires exactly two string literals: name and description");
        }

        String name = annotation.arguments().get(0).stringLiteralValue();
        String description = annotation.arguments().get(1).stringLiteralValue();
        validateName(function.name(), name);
        validateDescription(function.name(), description);

        if (function.parameters().size() > MAX_PARAMETERS) {
            throw invalid(function.name(), "too many tool parameters");
        }
        List<Parameter> parameters = new ArrayList<>();
        Set<String> parameterNames = new HashSet<>();
        for (Ast.Param parameter : function.parameters()) {
            validateParameterName(function.name(), parameter.name());
            if (!parameterNames.add(parameter.name())) {
                throw invalid(function.name(), "duplicate parameter '" + parameter.name() + "'");
            }
            if (parameter.mutable() || parameter.consuming() || parameter.structural()) {
                throw invalid(function.name(), "v1 tool parameters must be immutable by-value scalars");
            }
            parameters.add(new Parameter(parameter.name(), jsonType(function.name(), parameter.type())));
        }

        String resultType = jsonType(function.name(), function.returnType());
        String qualified = qualify(namespace, module.name(), function.name());
        return new Export(name, description, qualified, parameters, resultType);
    }

    private static List<Ast.Annotation> toolAnnotations(List<Ast.Annotation> annotations) {
        List<Ast.Annotation> result = new ArrayList<>();
        for (Ast.Annotation annotation : annotations) {
            if (ANNOTATION.equals(annotation.name())) result.add(annotation);
        }
        return result;
    }

    private static String jsonType(String function, Ast.TypeRef type) {
        if (type == null || !type.arguments().isEmpty() || type.inferArguments()) {
            throw invalid(function, "v1 tool signatures require concrete scalar types");
        }
        return switch (type.name()) {
            case "int" -> "integer";
            case "bool" -> "boolean";
            case "string" -> "string";
            default -> throw invalid(function, "unsupported tool boundary type '" + type.name() + "'");
        };
    }

    private static String qualify(String namespace, String module, String function) {
        StringBuilder out = new StringBuilder();
        if (namespace != null && !namespace.isBlank()) out.append(namespace).append('.');
        if (module != null && !module.isBlank()) out.append(module).append('.');
        return out.append(function).toString();
    }

    private static void validateName(String function, String name) {
        if (name == null || name.length() > 64 || name.isEmpty()
                || name.charAt(0) < 'a' || name.charAt(0) > 'z') {
            throw invalid(function, "tool name must match [a-z][a-z0-9_]{0,63}");
        }
        for (int i = 1; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
                throw invalid(function, "tool name must match [a-z][a-z0-9_]{0,63}");
            }
        }
    }

    private static void validateParameterName(String function, String name) {
        if (name == null || name.isEmpty() || name.length() > 128
                || name.equals("self") || name.equals("this")) {
            throw invalid(function, "tool parameter name is invalid or reserved");
        }
        char first = name.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z') || first == '_')) {
            throw invalid(function, "tool parameter name must be an identifier");
        }
        for (int i = 1; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '_')) {
                throw invalid(function, "tool parameter name must be an identifier");
            }
        }
    }

    private static void validateDescription(String function, String description) {
        if (description == null || description.isBlank() || description.length() > MAX_DESCRIPTION) {
            throw invalid(function, "tool description must contain 1.." + MAX_DESCRIPTION + " characters");
        }
        for (int i = 0; i < description.length(); i++) {
            char ch = description.charAt(i);
            if (Character.isISOControl(ch)) {
                throw invalid(function, "tool description cannot contain control characters");
            }
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= description.length() || !Character.isLowSurrogate(description.charAt(i + 1))) {
                    throw invalid(function, "tool description contains malformed Unicode");
                }
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                throw invalid(function, "tool description contains malformed Unicode");
            }
        }
    }

    private static IllegalArgumentException invalid(String function, String reason) {
        return new IllegalArgumentException("E_TOOL_EXPORT: " + reason + " (function '" + function + "')");
    }

    private static void quote(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
