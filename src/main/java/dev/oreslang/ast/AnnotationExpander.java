package dev.oreslang.ast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compile-time expansion for language-defined annotations/attributes.
 *
 * The source parser preserves annotations in the AST. This pass turns
 * annotations with code-generation semantics into ordinary AST nodes before
 * type/ownership checking and execution, keeping the runtime reflection-free.
 */
public final class AnnotationExpander {
    public static final String FROM_JSON = "FromJson";

    /** Internal-only markers. '$' cannot be written as an Oreslang identifier. */
    public static final String GENERATED_FROM_JSON_GETTER = "$generated.fromJson.getter";
    public static final String GENERATED_FROM_JSON_SETTER = "$generated.fromJson.setter";

    public record FromJsonBinding(
            String jsonKey,
            String fieldName,
            String getterName,
            String setterName,
            Ast.TypeRef type) { }

    private AnnotationExpander() { }

    public static Ast.Program expand(Ast.Program program) {
        List<Ast.ModuleDecl> modules = new ArrayList<>(program.modules().size());
        for (Ast.ModuleDecl module : program.modules()) modules.add(expandModule(module));
        // Preserve the file export ledger across all annotation rewrites.
        // Dropping it would silently alter cross-unit visibility and ABI.
        return new Ast.Program(program.namespace(), program.imports(), modules, program.exports());
    }

    public static boolean isGeneratedFromJsonSetter(Ast.MethodDecl method) {
        return hasAnnotation(method.annotations(), GENERATED_FROM_JSON_SETTER);
    }

    public static boolean isGeneratedFromJsonGetter(Ast.MethodDecl method) {
        return hasAnnotation(method.annotations(), GENERATED_FROM_JSON_GETTER);
    }

    /**
     * Stable metadata consumed by JSON codecs. The codec can look up an
     * incoming JSON key, then invoke the named generated setter. This keeps
     * deserialization dispatch explicit and reflection-free.
     */
    public static List<FromJsonBinding> fromJsonBindings(Ast.ClassDecl klass) {
        List<FromJsonBinding> result = new ArrayList<>();
        Map<String, String> keys = new LinkedHashMap<>();
        for (Ast.FieldDecl field : klass.fields()) {
            String jsonKey = fromJsonKey(field);
            if (jsonKey == null) continue;
            String previous = keys.putIfAbsent(jsonKey, field.name());
            if (previous != null && !previous.equals(field.name())) {
                throw new IllegalArgumentException("duplicate @FromJson key '" + jsonKey + "' on fields '"
                        + previous + "' and '" + field.name() + "' in class " + klass.name());
            }
            String suffix = accessorSuffix(field.name());
            result.add(new FromJsonBinding(
                    jsonKey,
                    field.name(),
                    "get" + suffix,
                    "set" + suffix,
                    field.type()));
        }
        return List.copyOf(result);
    }

    /**
     * Returns the JSON key for a field or null when the field is not annotated.
     * Annotation shape is validated here so every compiler consumer sees one
     * canonical interpretation.
     */
    public static String fromJsonKey(Ast.FieldDecl field) {
        Ast.Annotation found = null;
        for (Ast.Annotation annotation : field.annotations()) {
            if (!annotation.name().equals(FROM_JSON)) continue;
            if (found != null) {
                throw new IllegalArgumentException("field '" + field.name() + "' has duplicate @FromJson annotations");
            }
            found = annotation;
        }
        if (found == null) return null;
        if (found.arguments().size() != 1 || !found.arguments().getFirst().isStringLiteral()) {
            throw new IllegalArgumentException("@FromJson on field '" + field.name() + "' requires exactly one string key");
        }
        String key = found.arguments().getFirst().stringLiteralValue();
        if (key.isBlank()) throw new IllegalArgumentException("@FromJson key for field '" + field.name() + "' cannot be blank");
        return key;
    }

    private static boolean hasCopyPolicy(List<Ast.Annotation> annotations) {
        for (Ast.Annotation annotation : annotations) {
            if (annotation.name().equals("NoCopy") || annotation.name().equals("WarnOnCopy")
                    || annotation.name().equals("Copyable")) return true;
        }
        return false;
    }

    private static Ast.ModuleDecl expandModule(Ast.ModuleDecl module) {
        ScalarJsonDeriver.rejectOutsideField(module.annotations());
        List<Ast.Decl> declarations = new ArrayList<>(module.declarations().size());
        if (hasCopyPolicy(module.annotations())) {
            throw new IllegalArgumentException("E_COPY_ANNOTATION: copy policy is not valid on module " + module.name());
        }
        for (Ast.Decl declaration : module.declarations()) {
            if (declaration instanceof Ast.ClassDecl klass) {
                declarations.add(expandClass(klass));
            } else {
                if (declaration instanceof Ast.FieldDecl field)
                    ScalarJsonDeriver.rejectOutsideField(field.annotations());
                if (declaration instanceof Ast.FunctionDecl function)
                    ScalarJsonDeriver.rejectOutsideField(function.annotations());
                if (declaration instanceof Ast.FieldDecl field && hasCopyPolicy(field.annotations())) {
                    throw new IllegalArgumentException("E_COPY_ANNOTATION: copy policy is not valid on module binding " + field.name());
                }
                if (declaration instanceof Ast.FunctionDecl function && hasCopyPolicy(function.annotations())) {
                    throw new IllegalArgumentException("E_COPY_ANNOTATION: copy policy is not valid on callable " + function.name());
                }
                if (declaration instanceof Ast.FieldDecl field && fromJsonKey(field) != null) {
                    throw new IllegalArgumentException("@FromJson is only valid on class fields, not module binding '" + field.name() + "'");
                }
                if (declaration instanceof Ast.FunctionDecl function && hasAnnotation(function.annotations(), FROM_JSON)) {
                    throw new IllegalArgumentException("@FromJson is only valid on class fields, not callable '" + function.name() + "'");
                }
                declarations.add(declaration);
            }
        }
        return new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(), declarations, module.visibility());
    }

    private static Ast.ClassDecl expandClass(Ast.ClassDecl klass) {
        ScalarJsonDeriver.rejectOutsideField(klass.annotations());
        if (klass.constructor() != null)
            ScalarJsonDeriver.rejectOutsideField(klass.constructor().annotations());
        if (klass.constructor() != null && hasCopyPolicy(klass.constructor().annotations())) {
            throw new IllegalArgumentException("E_COPY_ANNOTATION: copy policy is not valid on constructor " + klass.name());
        }
        List<Ast.MethodDecl> methods = new ArrayList<>(klass.methods());
        Map<String, Ast.MethodDecl> signatures = new HashMap<>();
        // Instance and static slots are separate namespaces, as in TypeChecker.
        Set<Ast.MethodArity> instanceSlots = new HashSet<>();
        Set<Ast.MethodArity> staticSlots = new HashSet<>();
        for (Ast.MethodDecl method : methods) {
            ScalarJsonDeriver.rejectOutsideField(method.annotations());
            if (hasCopyPolicy(method.annotations())) {
                throw new IllegalArgumentException("E_COPY_ANNOTATION: copy policy is not valid on method '" + klass.name() + "." + method.name() + "'");
            }
            if (hasAnnotation(method.annotations(), FROM_JSON)) {
                throw new IllegalArgumentException("@FromJson is only valid on class fields, not method '" + klass.name() + "." + method.name() + "'");
            }
            // Synthesized accessors must avoid every written method, static or not.
            signatures.putIfAbsent(signature(method.name(), method.arity()), method);
            if (!(method.isStatic() ? staticSlots : instanceSlots).add(method.overloadIdentity())) {
                // This index is built for every class, even when no JSON
                // accessor is requested. Preserve the general method-slot
                // diagnostic and fail closed before synthesizing accessors.
                throw new IllegalArgumentException("method '" + klass.name() + "." + method.name()
                        + "' already has arity " + method.arity()
                        + "; overload identity is name + arity only; "
                        + "parameter types and return types do not participate");
            }
        }

        Map<String, String> jsonKeys = new LinkedHashMap<>();
        for (Ast.FieldDecl field : klass.fields()) {
            String jsonKey = fromJsonKey(field);
            if (jsonKey == null) continue;
            if (klass.actorKind() != Ast.ActorKind.NONE) {
                throw new IllegalArgumentException("@FromJson is not valid on actor state field '"
                        + klass.name() + "." + field.name() + "'");
            }
            if (field.type() == null) {
                throw new IllegalArgumentException("@FromJson field '" + klass.name() + "." + field.name()
                        + "' requires an explicit field type");
            }

            String previous = jsonKeys.putIfAbsent(jsonKey, field.name());
            if (previous != null && !previous.equals(field.name())) {
                throw new IllegalArgumentException("duplicate @FromJson key '" + jsonKey + "' on fields '"
                        + previous + "' and '" + field.name() + "' in class " + klass.name());
            }
            if (field.bindingKind() != Ast.BindingKind.LET) {
                throw new IllegalArgumentException("@FromJson field '" + klass.name() + "." + field.name()
                        + "' must be mutable; use 'let " + field.type().name() + " " + field.name()
                        + "' or the shorthand '" + field.name() + ": " + field.type().name() + "'");
            }

            String suffix = accessorSuffix(field.name());
            addGeneratedAccessor(klass, methods, signatures, getter(field, jsonKey, "get" + suffix));
            addGeneratedAccessor(klass, methods, signatures, setter(field, jsonKey, "set" + suffix));
        }

        Ast.MethodDecl serializer = ScalarJsonDeriver.derive(klass);
        if (serializer != null) {
            Ast.MethodDecl existing = signatures.get(signature(serializer.name(), serializer.arity()));
            if (existing == null) methods.add(serializer);
            else if (!existing.equals(serializer))
                throw new IllegalArgumentException("E_TO_JSON: generated to_json/0 collides with existing method");
        }

        return new Ast.ClassDecl(
                klass.name(),
                klass.visibility(),
                klass.isAbstract(),
                klass.actorKind(),
                klass.genericParameters(),
                klass.parents(),
                klass.interfaces(),
                klass.fields(),
                klass.constructor(),
                methods,
                klass.actorConcurrency(),
                klass.sealedStateFields(),
                klass.annotations(),
                klass.actorMessageContract());
    }

    private static void addGeneratedAccessor(
            Ast.ClassDecl klass,
            List<Ast.MethodDecl> methods,
            Map<String, Ast.MethodDecl> signatures,
            Ast.MethodDecl generated) {
        String key = signature(generated.name(), generated.arity());
        Ast.MethodDecl existing = signatures.get(key);
        if (existing != null) {
            // A marker alone is not proof of the accessor's target field, JSON
            // key, type or body. In particular, foo_bar and fooBar can map to
            // the same accessor signature. Idempotence requires the exact AST.
            if (existing.equals(generated)) return;
            throw new IllegalArgumentException("@FromJson generated accessor '" + klass.name() + "."
                    + generated.name() + "' collides with an existing method of arity " + generated.arity());
        }
        methods.add(generated);
        signatures.put(key, generated);
    }

    private static Ast.MethodDecl getter(Ast.FieldDecl field, String jsonKey, String name) {
        Ast.Annotation marker = new Ast.Annotation(
                GENERATED_FROM_JSON_GETTER,
                List.of(Ast.TypeRef.stringLiteral(jsonKey)));
        Ast.Expr result = new Ast.MemberExpr(new Ast.NameExpr("self"), field.name());
        if ("String".equals(field.type().name()) || "string".equals(field.type().name())) {
            result = new Ast.RuntimeCallExpr("copy", List.of(result));
        }
        return new Ast.MethodDecl(
                name,
                Ast.Visibility.PUBLIC,
                false,
                false,
                false,
                null,
                List.of(),
                List.of(),
                field.type(),
                List.of(marker),
                List.of(new Ast.ReturnStmt(result)));
    }

    private static Ast.MethodDecl setter(Ast.FieldDecl field, String jsonKey, String name) {
        Ast.Annotation marker = new Ast.Annotation(
                GENERATED_FROM_JSON_SETTER,
                List.of(Ast.TypeRef.stringLiteral(jsonKey)));
        return new Ast.MethodDecl(
                name,
                Ast.Visibility.PUBLIC,
                false,
                false,
                false,
                null,
                List.of(),
                List.of(new Ast.Param(field.type(), "value")),
                Ast.TypeRef.simple("void"),
                List.of(marker),
                List.of(
                        new Ast.ExprStmt(new Ast.AssignExpr(
                                new Ast.MemberExpr(new Ast.NameExpr("self"), field.name()),
                                new Ast.NameExpr("value"))),
                        new Ast.ReturnStmt(null)));
    }

    private static String accessorSuffix(String fieldName) {
        StringBuilder result = new StringBuilder(fieldName.length());
        boolean uppercase = true;
        for (int i = 0; i < fieldName.length(); i++) {
            char c = fieldName.charAt(i);
            if (c == '_') {
                uppercase = true;
                continue;
            }
            result.append(uppercase ? Character.toUpperCase(c) : c);
            uppercase = false;
        }
        if (result.isEmpty()) throw new IllegalArgumentException("cannot generate accessor for empty field name");
        return result.toString();
    }

    private static String signature(String name, int arity) {
        return name + "/" + arity;
    }

    private static boolean hasAnnotation(List<Ast.Annotation> annotations, String name) {
        for (Ast.Annotation annotation : annotations) if (annotation.name().equals(name)) return true;
        return false;
    }
}
