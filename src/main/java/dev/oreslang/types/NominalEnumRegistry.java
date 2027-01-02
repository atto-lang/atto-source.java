package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Minimal compiler-owned nominal enum registry.
 *
 * This deliberately excludes actor wire codecs and named match-pattern domains.
 * It exists only to provide closed local nominal identity, construction and
 * exhaustive matching for the ML TrainingError integration slice.
 */
public final class NominalEnumRegistry {
    private NominalEnumRegistry() { }

    public record Case(String owner, String name, Ast.TypeRef payload, int tag) {
        public String qualifiedName() {
            return owner + "." + name;
        }
    }

    /**
     * @param parameters the type parameters, in the order of the declaration
     * @param origin     where an imported enum is declared, or null for one of this file
     */
    public record EnumType(String name, List<Ast.EnumParameter> parameters, List<Case> cases, Ast.EnumOrigin origin) {
        public EnumType {
            parameters = List.copyOf(parameters);
            cases = List.copyOf(cases);
        }

        /** The name in the file that declares it: {@code Poll} for {@code lib.Poll}. */
        public String declaredName() {
            return origin == null ? name : origin.name();
        }

        public List<String> parameterNames() {
            return parameters.stream().map(Ast.EnumParameter::name).toList();
        }

        /**
         * What a case carries in the enum {@code of}, such as {@code Poll<int>},
         * or null for a case without fields. A missing argument is inferred.
         */
        public Ast.TypeRef payload(Case of, List<Ast.TypeRef> arguments) {
            if (of.payload() == null || parameters.isEmpty()) return of.payload();
            List<Ast.TypeRef> ordered = ordered(arguments);
            Map<String, Ast.TypeRef> bound = new LinkedHashMap<>();
            for (int i = 0; i < parameters.size(); i++) bound.put(parameters.get(i).name(), ordered.get(i));
            return substitute(of.payload(), bound);
        }

        /** One argument per parameter: {@code <R=int>} goes to its name, and a missing one is inferred. */
        public List<Ast.TypeRef> ordered(List<Ast.TypeRef> arguments) {
            List<Ast.TypeRef> ordered = new ArrayList<>();
            for (int i = 0; i < parameters.size(); i++) {
                String name = parameters.get(i).name();
                Ast.TypeRef positional = i < arguments.size() && !arguments.get(i).isNamedParameter()
                        ? arguments.get(i) : Ast.TypeRef.inferred();
                ordered.add(arguments.stream()
                        .filter(each -> each.isNamedParameter() && each.namedParameterName().equals(name))
                        .map(Ast.TypeRef::namedParameterValue).findFirst().orElse(positional));
            }
            return ordered;
        }
    }

    /** @param recursive the enums that contain themselves, directly or through another type */
    public record Registry(Map<String, EnumType> enums, Set<String> recursive) {
        public Registry {
            enums = Map.copyOf(enums);
            recursive = Set.copyOf(recursive);
        }

        public EnumType requireEnum(String name) {
            EnumType enumeration = enums.get(name);
            if (enumeration == null) {
                throw new IllegalArgumentException("unknown nominal enum " + name);
            }
            return enumeration;
        }

        /** A variant written {@code Poll.Ready}, or {@code lib.Poll.Ready} for an enum of another file. */
        public Case caseOrNull(String qualified) {
            int dot = qualified.lastIndexOf('.');
            if (dot <= 0 || dot == qualified.length() - 1) return null;
            EnumType owner = enums.get(qualified.substring(0, dot));
            if (owner == null) return null;
            String caseName = qualified.substring(dot + 1);
            for (Case candidate : owner.cases()) {
                if (candidate.name().equals(caseName)) return candidate;
            }
            return null;
        }

        /** The variant that an expression names, such as {@code Poll.Ready}; null if it is anything else. */
        public Case caseOrNull(Ast.Expr expression) {
            return expression instanceof Ast.MemberExpr member
                    ? caseOrNull(ownerName(member.receiver()) + "." + member.member()) : null;
        }

        /** The variant that a pattern names. A bare name is one of the matched enum, if that is an enum. */
        public Case patternCase(String constructor, String subject) {
            if (subject == null || !enums.containsKey(subject)) return caseOrNull(constructor);
            if (constructor.indexOf('.') < 0) return caseOrNull(subject + "." + constructor);
            Case named = caseOrNull(constructor);
            // In a module, a variant spelled like one of its enums has the full name of that enum.
            return named != null || !enums.containsKey(constructor) ? named
                    : caseOrNull(subject + constructor.substring(constructor.lastIndexOf('.')));
        }

        public Case requireCase(String qualified) {
            Case candidate = caseOrNull(qualified);
            if (candidate == null) {
                throw new IllegalArgumentException("unknown nominal enum case " + qualified);
            }
            return candidate;
        }
    }

    public static Registry forProgram(Ast.Program program) {
        Objects.requireNonNull(program, "program");

        Map<String, Ast.EnumDecl> declarations = new LinkedHashMap<>();
        Set<String> ordinaryNames = new HashSet<>();
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.EnumDecl enumeration) {
                    Ast.EnumDecl prior = declarations.putIfAbsent(
                            enumeration.name(), enumeration);
                    if (prior != null) {
                        throw new IllegalArgumentException(
                                "duplicate nominal enum " + enumeration.name());
                    }
                    continue;
                }
                String ordinary = declarationName(declaration);
                if (ordinary != null) ordinaryNames.add(ordinary);
            }
        }

        Set<String> reserved = Set.of(
                "bool", "Bool", "int", "uint", "bigint",
                "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64",
                "float", "f32", "f64", "decimal", "complex",
                "string", "String", "void", "Option", "Result",
                "Tuple", "FixedArray", "FixedList", "Array", "List",
                "ActorMail", "ActorRef", "Channel", "Future",
                "Mutex", "SharedMutex", "MutexGuard");

        Map<String, EnumType> enums = new LinkedHashMap<>();
        for (Ast.EnumDecl enumeration : declarations.values()) {
            String name = enumeration.name();
            if (name == null || name.isBlank()
                    || reserved.contains(name)
                    || ordinaryNames.contains(name)) {
                throw new IllegalArgumentException(
                        "ambiguous or reserved nominal enum name " + name);
            }
            if (enumeration.cases().isEmpty()
                    || enumeration.cases().size() > 4096) {
                throw new IllegalArgumentException(
                        "nominal enum must declare 1..4096 cases");
            }

            Set<String> parameters = new HashSet<>();
            for (Ast.EnumParameter parameter : enumeration.genericParameters()) {
                if (!parameters.add(parameter.name()) || reserved.contains(parameter.name())) {
                    throw new IllegalArgumentException("duplicate or reserved type parameter "
                            + parameter.name() + " of enum " + name);
                }
            }
            List<Case> cases = new ArrayList<>(enumeration.cases().size());
            Set<String> names = new HashSet<>();
            Set<Integer> tags = new HashSet<>();
            int previousTag = 0;
            for (Ast.EnumCase source : enumeration.cases()) {
                if (source.name() == null || source.name().isBlank()
                        || !names.add(source.name())) {
                    throw new IllegalArgumentException(
                            "duplicate or invalid enum case " + source.name());
                }
                if (source.tag() < 1
                        || source.tag() <= previousTag
                        || !tags.add(source.tag())) {
                    throw new IllegalArgumentException(
                            "enum tags must be positive and strictly increasing");
                }
                previousTag = source.tag();
                cases.add(new Case(
                        name,
                        source.name(),
                        source.payload(),
                        source.tag()));
            }
            enums.put(name, new EnumType(name, enumeration.genericParameters(), cases, enumeration.origin()));
        }
        requirePossibleValues(enums);
        return new Registry(enums, recursive(enums));
    }

    /** The first name of a dotted path, or null for an expression that is not one. */
    public static String rootName(Ast.Expr expression) {
        return expression instanceof Ast.NameExpr name ? name.name()
                : expression instanceof Ast.MemberExpr member ? rootName(member.receiver()) : null;
    }

    private static String ownerName(Ast.Expr expression) {
        return expression instanceof Ast.NameExpr name ? name.name()
                : expression instanceof Ast.MemberExpr member
                        ? ownerName(member.receiver()) + "." + member.member() : "";
    }

    public static Ast.TypeRef substitute(Ast.TypeRef type, Map<String, Ast.TypeRef> bound) {
        Ast.TypeRef replacement = type.arguments().isEmpty() ? bound.get(type.name()) : null;
        if (replacement != null) return replacement;
        if (type.arguments().isEmpty()) return type;
        return new Ast.TypeRef(type.name(),
                type.arguments().stream().map(argument -> substitute(argument, bound)).toList(),
                type.inferArguments());
    }

    /** An enum may contain itself, but then some variant has to end: otherwise no value can be made. */
    private static void requirePossibleValues(Map<String, EnumType> enums) {
        Set<String> possible = new HashSet<>();
        boolean found = true;
        while (found) {
            found = false;
            for (EnumType enumeration : enums.values()) {
                if (!possible.contains(enumeration.name()) && enumeration.cases().stream().anyMatch(
                        variant -> fields(variant.payload()).stream().allMatch(
                                field -> !enums.containsKey(field.name()) || possible.contains(field.name())))) {
                    found = possible.add(enumeration.name());
                }
            }
        }
        for (String name : enums.keySet()) {
            if (!possible.contains(name)) {
                throw new IllegalArgumentException("every variant of " + name
                        + " contains another " + name + ", so no value of it can be made");
            }
        }
    }

    /** The types that a case holds directly. An Option, an Array or an object can be empty or made first. */
    private static List<Ast.TypeRef> fields(Ast.TypeRef payload) {
        return payload == null ? List.of()
                : payload.isRecordType() ? List.copyOf(payload.recordMembers().values()) : List.of(payload);
    }

    /** Follows each enum with its type arguments, so that one that contains a larger copy of itself is found. */
    private static Set<String> recursive(Map<String, EnumType> enums) {
        Set<String> recursive = new HashSet<>();
        for (EnumType start : enums.values()) {
            Ast.TypeRef first = new Ast.TypeRef(start.name(),
                    start.parameterNames().stream().map(Ast.TypeRef::simple).toList(), false);
            Set<Ast.TypeRef> seen = new HashSet<>();
            List<Ast.TypeRef> open = new ArrayList<>(List.of(first));
            while (!open.isEmpty()) {
                Ast.TypeRef next = open.removeLast();
                for (Ast.TypeRef argument : next.arguments()) open.add(argument);
                EnumType enumeration = enums.get(next.name());
                if (enumeration == null || !seen.add(next)) continue;
                if (seen.size() > MAX_COPIES || depth(next) > MAX_DEPTH) {
                    throw new IllegalArgumentException("E_GENERIC_LIMIT: the type arguments of " + start.name()
                            + " are nested too deeply; does it contain a larger copy of itself?");
                }
                for (Case variant : enumeration.cases()) {
                    for (Ast.TypeRef field : fields(enumeration.payload(variant, next.arguments()))) {
                        open.add(field);
                        if (mentions(field, start.name())) recursive.add(start.name());
                    }
                }
            }
        }
        return recursive;
    }

    private static final int MAX_COPIES = 4096;
    private static final int MAX_DEPTH = 32;

    private static int depth(Ast.TypeRef type) {
        return 1 + type.arguments().stream().mapToInt(NominalEnumRegistry::depth).max().orElse(0);
    }

    private static boolean mentions(Ast.TypeRef type, String name) {
        return type.name().equals(name)
                || type.arguments().stream().anyMatch(argument -> mentions(argument, name));
    }

    private static String declarationName(Ast.Decl declaration) {
        if (declaration instanceof Ast.FunctionDecl function) return function.name();
        if (declaration instanceof Ast.ClassDecl klass) return klass.name();
        if (declaration instanceof Ast.InterfaceDecl iface) return iface.name();
        if (declaration instanceof Ast.TypeAliasDecl alias) return alias.name();
        if (declaration instanceof Ast.FieldDecl field) return field.name();
        return null;
    }
}
