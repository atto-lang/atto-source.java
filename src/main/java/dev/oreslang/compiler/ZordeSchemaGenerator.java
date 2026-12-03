package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.RefinementRules;
import dev.oreslang.types.StaticZordeSchema;
import dev.oreslang.types.ZordeStringProjection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Experimental compile-time Zorde descriptor planner. It consumes only the
 * compiler AST and emits deterministic, reflection-free scalar schemas.
 *
 * Important: this API does NOT admit refinements into executable Oreslang.
 * Guest zorde.schema<T>(), T.try_from(), mutable ownership and trust-boundary
 * enforcement still require dedicated compiler/runtime lowering.
 */
public final class ZordeSchemaGenerator {
    private ZordeSchemaGenerator() { }

    /**
     * Immutable compile-time descriptor registry. The constructor is private:
     * callers cannot inject their own descriptors into a trusted plan.
     */
    public static final class Plan {
        private final Map<String, RefinementRules.Descriptor> schemas;
        private final Map<String, InferredScalarType> inferredTypes;
        private final Map<String, ZordeStringProjection> stringPolicies;

        private Plan(Map<String, RefinementRules.Descriptor> schemas,
                     Map<String, InferredScalarType> inferredTypes) {
            this(schemas, inferredTypes, Map.of());
        }

        private Plan(Map<String, RefinementRules.Descriptor> schemas,
                     Map<String, InferredScalarType> inferredTypes,
                     Map<String, ZordeStringProjection> stringPolicies) {
            this.stringPolicies = Collections.unmodifiableMap(new LinkedHashMap<>(stringPolicies));
            this.schemas = Collections.unmodifiableMap(new LinkedHashMap<>(schemas));
            this.inferredTypes = Collections.unmodifiableMap(new LinkedHashMap<>(inferredTypes));
        }

        private void requireLegacyOnly() {
            if (!stringPolicies.isEmpty())
                throw new IllegalStateException("legacy aggregate cannot represent string policies");
        }
        public Map<String, RefinementRules.Descriptor> schemas() { requireLegacyOnly(); return schemas; }
        public Map<String, InferredScalarType> inferredTypes() { requireLegacyOnly(); return inferredTypes; }

        /** Host analysis metadata, never a checked value or executable ABI. */
        public Map<String, ZordeStringProjection> stringPolicies() { return stringPolicies; }

        public ZordeStringProjection stringPolicy(String qualifiedName) {
            var projection = stringPolicies.get(qualifiedName);
            if (projection == null) throw new IllegalArgumentException("no string policy projection");
            return projection;
        }

        /** Analysis only: does not manufacture a checked scalar. */
        public boolean acceptsStringPolicyLiteral(String qualifiedName, Object raw) {
            return stringPolicy(qualifiedName).accepts(raw);
        }

        /**
         * Explicit host reference for checked construction of a structural
         * string. No guest authority, ABI, or allocation-free claim.
         * The exact immutable String tested is the one retained.
         */
        public StringConversion tryFromStringPolicy(String qualifiedName, Object raw) {
            var projection = stringPolicy(qualifiedName);
            if (!(raw instanceof String text) || !projection.accepts(text))
                return new StringConversion(null, new ConstraintError(
                        "constraint_violation", qualifiedName, projection.candidateFingerprint()));
            return new StringConversion(new CheckedString(this, qualifiedName, text), null);
        }

        /**
         * Reference for proof-based widening without rescanning. Evidence
         * belongs to this exact plan, not merely an equal schema digest.
         * Incomparable predicates must use fresh checked construction.
         */
        public CheckedString widenStringPolicy(CheckedString value, String targetName) {
            Objects.requireNonNull(value);
            var target = stringPolicy(targetName);
            if (value.owner != this || !stringPolicy(value.qualifiedName).entails(target))
                throw new IllegalArgumentException("no same-plan structural entailment");
            return new CheckedString(this, targetName, value.text);
        }

        /**
         * Analysis-only lowering candidate for an already resolved type receiver.
         * The caller must resolve scope/shadowing first; this method does NOT
         * resolve a name or confer executable type authority.
         * This first slice accepts only an unqualified syntactic receiver.
         */
        public StringConstructionPlan planResolvedStringPolicyCall(String qualifiedName, Ast.CallExpr call) {
            var projection = stringPolicy(qualifiedName);
            Objects.requireNonNull(call);
            String localName = qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1);
            if (call.typeArgumentsPresent() || call.arguments().size() != 1
                    || !(call.callee() instanceof Ast.MemberExpr member)
                    || !member.member().equals("try_from")
                    || !(member.receiver() instanceof Ast.NameExpr receiver)
                    || !receiver.name().equals(localName))
                throw new IllegalArgumentException("unsupported checked string call shape");
            var argument = call.arguments().getFirst();
            StringConstructionDecision decision = StringConstructionDecision.REQUIRES_TYPECHECK_AND_VALIDATION;
            if (argument instanceof Ast.LiteralExpr literal) {
                decision = !(literal.value() instanceof String text)
                        ? StringConstructionDecision.WRONG_LITERAL_TYPE
                        : projection.accepts(text) ? StringConstructionDecision.LITERAL_OK
                                                   : StringConstructionDecision.LITERAL_ERR;
            }
            return new StringConstructionPlan(qualifiedName, projection, argument, decision);
        }

        /** This type projection must eventually be installed into TypeChecker. */
        public InferredScalarType inferType(String qualifiedName) {
            InferredScalarType result = inferredTypes.get(qualifiedName);
            if (result == null)
                throw new IllegalArgumentException("no inferred Zorde type for " + qualifiedName);
            return result;
        }

        /** Schema lookup requires a fully qualified compilation-unit identity. */
        public RefinementRules.Descriptor schema(String qualifiedTypeName) {
            RefinementRules.Descriptor found = schemas.get(qualifiedTypeName);
            if (found == null) {
                throw new IllegalArgumentException(
                        "no generated Zorde scalar schema for " + qualifiedTypeName);
            }
            return found;
        }

        /**
         * Reference checked conversion for immutable scalar values only.
         * Guest T.try_from() remains unavailable until codegen/ownership
         * enforcement creates a true guest-language nominal value.
         */
        public Conversion tryFrom(String qualifiedTypeName, Object raw) {
            RefinementRules.Descriptor contract = schema(qualifiedTypeName);
            if (!contract.accepts(raw)) {
                return new Conversion(null, new ConstraintError(
                        "constraint_violation", qualifiedTypeName, contract.fingerprint()));
            }
            return new Conversion(
                    new CheckedScalar(qualifiedTypeName, contract.fingerprint(), raw), null);
        }
    }

    /**
     * Derived Oreslang type from a statically known schema. Input is the
     * untrusted primitive; output is a possibly refined or nominal alias.
     * Not a callable guest type constructor or an implicit cast.
     */
    public record InferredScalarType(String qualifiedName, Ast.TypeRef inputBase,
                                     Ast.RefinementSpec outputRefinement,
                                     String nominalIdentity, String schemaFingerprint) {
        public InferredScalarType {
            Objects.requireNonNull(qualifiedName);
            Objects.requireNonNull(inputBase);
            Objects.requireNonNull(nominalIdentity);
            Objects.requireNonNull(schemaFingerprint);
        }
    }

    private static void insertSchema(
            Map<String, RefinementRules.Descriptor> schemas,
            Map<String, InferredScalarType> inferred,
            String qualifiedName, StaticZordeSchema schema, boolean nominal) {
        String identity = nominal ? qualifiedName : "";
        RefinementRules.Descriptor descriptor =
                schema.descriptor(nominal ? qualifiedName : null, nominal);
        if (schemas.putIfAbsent(qualifiedName, descriptor) != null)
            throw new IllegalArgumentException("duplicate generated Zorde schema " + qualifiedName);
        inferred.put(qualifiedName, new InferredScalarType(
                qualifiedName, schema.baseType(), descriptor.inferredRefinement(),
                identity, descriptor.fingerprint()));
    }

    /**
     * Schema-first compile-time substrate: the same descriptor and refined
     * type projection as annotation/with declarations. Builders MUST be
     * compile-time known, immutable and from the approved scalar vocabulary.
     * No arbitrary callback, transform, coercion or runtime-created schema
     * can statically infer a refined type.
     */
    public static Plan planStaticSchemas(
            String namespace, Map<String, StaticZordeSchema> declarations,
            Set<String> nominalNames) {
        if (namespace == null || !namespace.matches("[A-Za-z_][A-Za-z_0-9]*"))
            throw new IllegalArgumentException("schema-first types require source namespace");
        Objects.requireNonNull(declarations);
        Objects.requireNonNull(nominalNames);
        if (!declarations.keySet().containsAll(nominalNames))
            throw new IllegalArgumentException("nominal schema has no declared type");
        Map<String, RefinementRules.Descriptor> descriptors = new TreeMap<>();
        Map<String, InferredScalarType> inferred = new TreeMap<>();
        for (Map.Entry<String, StaticZordeSchema> entry : declarations.entrySet()) {
            String name = entry.getKey();
            if (name == null || !name.matches("[A-Za-z_][A-Za-z_0-9]*"))
                throw new IllegalArgumentException("invalid static schema declaration name");
            insertSchema(descriptors, inferred, namespace + "." + name,
                    Objects.requireNonNull(entry.getValue()), nominalNames.contains(name));
        }
        return new Plan(descriptors, inferred);
    }

    /** Error data, not an exception that exposes raw untrusted content. */
    public record ConstraintError(String code, String qualifiedTypeName,
                                  String schemaFingerprint) { }

    /**
     * A checked host-side scalar payload. Constructors are inaccessible to
     * consumers, values are Java String/Long (both immutable), and arbitrary
     * objects or mutable containers cannot be wrapped by this API.
     */
    public static final class CheckedScalar {
        private final String qualifiedTypeName;
        private final String schemaFingerprint;
        private final Object underlying;

        private CheckedScalar(String qualifiedTypeName, String schemaFingerprint,
                              Object underlying) {
            this.qualifiedTypeName = qualifiedTypeName;
            this.schemaFingerprint = schemaFingerprint;
            this.underlying = underlying;
        }

        public String qualifiedTypeName() { return qualifiedTypeName; }
        public String schemaFingerprint() { return schemaFingerprint; }
        public Object intoInner() { return underlying; }
    }

    public enum StringConstructionDecision {
        LITERAL_OK, LITERAL_ERR, WRONG_LITERAL_TYPE, REQUIRES_TYPECHECK_AND_VALIDATION
    }

    /**
     * Compiler analysis data only. Does not create a value, lower an expression,
     * authenticate the caller's resolution, or permit executable admission.
     * Dynamic arguments retain their original AST for future single evaluation.
     */
    public static final class StringConstructionPlan {
        private final String qualifiedTypeName;
        private final ZordeStringProjection projection;
        private final Ast.Expr argument;
        private final StringConstructionDecision decision;

        private StringConstructionPlan(String qualifiedTypeName, ZordeStringProjection projection,
                                       Ast.Expr argument, StringConstructionDecision decision) {
            this.qualifiedTypeName = qualifiedTypeName;
            this.projection = projection;
            this.argument = argument;
            this.decision = decision;
        }

        public String qualifiedTypeName() { return qualifiedTypeName; }
        public ZordeStringProjection projection() { return projection; }
        public Ast.Expr argument() { return argument; }
        public StringConstructionDecision decision() { return decision; }
    }

    /** Immutable host-only checked String. Never a guest type or wire token. */
    public static final class CheckedString {
        private final Plan owner;
        private final String qualifiedName;
        private final String text;

        private CheckedString(Plan owner, String qualifiedName, String text) {
            this.owner = owner;
            this.qualifiedName = qualifiedName;
            this.text = text;
        }

        public String qualifiedTypeName() { return qualifiedName; }
        public String candidateFingerprint() {
            return owner.stringPolicy(qualifiedName).candidateFingerprint();
        }
        public String intoInner() { return text; }
    }

    /** Success and refusal are disjoint; neither can be constructed by clients. */
    public static final class StringConversion {
        private final CheckedString value;
        private final ConstraintError error;

        private StringConversion(CheckedString value, ConstraintError error) {
            this.value = value;
            this.error = error;
        }

        public boolean ok() { return value != null; }
        public CheckedString value() {
            if (value == null) throw new IllegalStateException("checked string conversion failed");
            return value;
        }
        public ConstraintError error() {
            if (error == null) throw new IllegalStateException("checked string conversion succeeded");
            return error;
        }
    }

    /** Result<T,E> substrate for the compiler, not the guest Oreslang API. */
    public static final class Conversion {
        private final CheckedScalar value;
        private final ConstraintError error;

        private Conversion(CheckedScalar value, ConstraintError error) {
            this.value = value;
            this.error = error;
        }

        public boolean ok() { return value != null; }
        public CheckedScalar value() {
            if (value == null) throw new IllegalStateException("checked conversion failed");
            return value;
        }
        public ConstraintError error() {
            if (error == null) throw new IllegalStateException("checked conversion succeeded");
            return error;
        }
    }

    /**
     * Experimental schema-first elaborator for parsed Oreslang source:
     *
     *   const PortSchema = Zorde.int().min(1).max(65535);
     *   type Port = Zorde.infer<PortSchema>;
     *
     * The schema expression MUST be a compile-time-constant chain of approved
     * core Zorde scalar builder calls. Absolutely no user callbacks,
     * variables, arbitrary function calls, reflection or runtime evaluation.
     * This is analysis-only; the ordinary TypeChecker still fails closed.
     */
    private static StaticZordeSchema evaluateStaticExpression(Ast.Expr expr, int depth) {
        if (depth >= 256)
            throw new IllegalArgumentException("static schema builder depth limit");
        if (!(expr instanceof Ast.CallExpr call)
                || call.typeArgumentsPresent()
                || !(call.callee() instanceof Ast.MemberExpr member)) {
            throw new IllegalArgumentException(
                    "Zorde schema inference requires a static approved builder call");
        }
        if (member.receiver() instanceof Ast.NameExpr name
                && name.name().equals("Zorde")) {
            if (!call.arguments().isEmpty())
                throw new IllegalArgumentException("Zorde primitive schema takes no arguments");
            return switch (member.member()) {
                case "int" -> StaticZordeSchema.int64();
                case "string" -> StaticZordeSchema.string();
                default -> throw new IllegalArgumentException(
                        "unsupported Zorde schema constructor " + member.member());
            };
        }
        if (Set.of("asciiLetters", "asciiUppercase", "asciiLowercase", "anyCharacters").contains(member.member())) {
            if (!call.arguments().isEmpty())
                throw new IllegalArgumentException("character-policy builder takes no arguments");
            var base = evaluateStaticExpression(member.receiver(), depth + 1);
            return switch (member.member()) {
                case "asciiLetters" -> base.asciiLetters();
                case "asciiUppercase" -> base.asciiUppercase();
                case "asciiLowercase" -> base.asciiLowercase();
                case "anyCharacters" -> base.anyCharacters();
                default -> throw new IllegalArgumentException("unsupported character policy");
            };
        }
        if (call.arguments().size() != 1)
            throw new IllegalArgumentException(
                    "Zorde scalar refinement builder requires one constant integer");
        Ast.Expr argument = call.arguments().getFirst();
        long number;
        if (argument instanceof Ast.LiteralExpr literal && literal.value() instanceof Long value) {
            number = value;
        } else if (argument instanceof Ast.UnaryExpr unary
                && unary.operator().equals("-")
                && unary.operand() instanceof Ast.LiteralExpr literal
                && literal.value() instanceof Long value) {
            number = Math.negateExact(value);
        } else {
            throw new IllegalArgumentException(
                    "Zorde inferred bounds must be compile-time signed int64 literals");
        }
        StaticZordeSchema base = evaluateStaticExpression(member.receiver(), depth + 1);
        return switch (member.member()) {
            case "min" -> base.min(number);
            case "max" -> base.max(number);
            case "gt" -> base.greaterThan(number);
            case "lt" -> base.lessThan(number);
            case "exact" -> base.exact(number);
            case "exclude" -> base.excluding(number);
            case "minLength" -> base.minLength(number);
            case "maxLength" -> base.maxLength(number);
            case "exactLength" -> base.exactLength(number);
            case "excludeLength" -> base.excludingLength(number);
            default -> throw new IllegalArgumentException(
                    "unsupported compile-time Zorde scalar operation " + member.member());
        };
    }

    private static boolean isInferredSchemaAlias(Ast.TypeAliasDecl alias) {
        return alias.refinement() == null
                && alias.target().name().equals("Zorde.infer");
    }

    private static StaticZordeSchema schemaOfSourceAlias(
            Ast.TypeAliasDecl alias, Map<String, Ast.FieldDecl> bindings) {
        Ast.TypeRef ref = alias.target();
        if (ref.arguments().size() != 1 || ref.inferArguments()
                || !ref.arguments().getFirst().arguments().isEmpty()
                || ref.arguments().getFirst().inferArguments()) {
            throw new IllegalArgumentException(
                    "Zorde.infer expects exactly one statically bound schema name");
        }
        String bindingName = ref.arguments().getFirst().name();
        Ast.FieldDecl field = bindings.get(bindingName);
        if (field == null) {
            throw new IllegalArgumentException(
                    "unknown compile-time Zorde schema " + bindingName);
        }
        if (field.bindingKind() != Ast.BindingKind.CONST || field.mutableReferent()
                || field.type() != null || field.initializer() == null) {
            throw new IllegalArgumentException(
                    "Zorde.infer only accepts immutable const schema definitions");
        }
        return evaluateStaticExpression(field.initializer(), 0);
    }

    /**
     * Parse source into a schema plan without enabling guest execution.
     * This is deliberately separate from OresCompiler.parseAndTypeCheck,
     * which must continue to reject unimplemented refined declarations.
     */
    public static Plan planSource(String source) {
        return plan(Parser.parse(source));
    }

    public static Plan plan(Ast.Program program) {
        return plan(program, false);
    }

    /** Explicit opt-in analysis only; legacy planSource continues to refuse chars. */
    public static Plan planSourceWithStringPolicies(String source) {
        return plan(Parser.parse(source), true);
    }

    private static Plan plan(Ast.Program program, boolean allowStringPolicies) {
        Objects.requireNonNull(program, "program");
        // Import resolution and external schema fingerprints are not yet
        // integrated. Reject rather than issue potentially ambiguous schemas.
        if (!program.imports().isEmpty()) {
            throw new IllegalArgumentException(
                    "Zorde schema planning requires resolved imports");
        }
        String namespace = program.namespace();
        if (namespace != null && !namespace.matches("[A-Za-z_][A-Za-z_0-9]*")) {
            throw new IllegalArgumentException("invalid schema namespace");
        }

        Map<String, RefinementRules.Descriptor> collected = new TreeMap<>();
        Map<String, InferredScalarType> inferred = new TreeMap<>();
        Map<String, ZordeStringProjection> stringPolicies = new TreeMap<>();
        Set<String> declaredTypes = new java.util.HashSet<>();
        for (Ast.ModuleDecl module : program.modules()) {
            String moduleName = module.name();
            if (!moduleName.matches("[A-Za-z_][A-Za-z_0-9]*")) {
                throw new IllegalArgumentException("invalid schema module name " + moduleName);
            }
            String prefix = (namespace == null ? "" : namespace + ".")
                    + (moduleName.equals(Parser.ROOT_MODULE) ? "" : moduleName + ".");
            Map<String, Ast.FieldDecl> schemaBindings = new LinkedHashMap<>();
            boolean shadowsZorde = false;
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FieldDecl field) {
                    if (field.name().equals("Zorde")) shadowsZorde = true;
                    // Every same-named binding participates in resolution.
                    // A later mutable/blank declaration must not be ignored
                    // while the planner trusts an earlier const schema.
                    if (schemaBindings.putIfAbsent(field.name(), field) != null)
                        throw new IllegalArgumentException("duplicate Zorde source binding " + field.name());
                } else if (declaration instanceof Ast.TypeAliasDecl alias
                        && alias.name().equals("Zorde")) {
                    shadowsZorde = true;
                } else if (declaration instanceof Ast.FunctionDecl function
                        && function.name().equals("Zorde")) {
                    shadowsZorde = true;
                }
            }
            if (shadowsZorde && module.declarations().stream()
                    .anyMatch(d -> d instanceof Ast.TypeAliasDecl alias && isInferredSchemaAlias(alias))) {
                throw new IllegalArgumentException(
                        "core Zorde schema intrinsic cannot be shadowed by a source declaration");
            }
            for (Ast.Decl declaration : module.declarations()) {
                if (!(declaration instanceof Ast.TypeAliasDecl alias)) continue;
                if (!declaredTypes.add(prefix + alias.name()))
                    throw new IllegalArgumentException("duplicate type declaration in schema plan");
                if (alias.refinement() == null && !isInferredSchemaAlias(alias)) continue;
                if (!alias.name().matches("[A-Za-z_][A-Za-z_0-9]*")) {
                    throw new IllegalArgumentException("invalid refined type name");
                }
                if (!alias.genericParameters().isEmpty()
                        || (!isInferredSchemaAlias(alias)
                            && (!alias.target().arguments().isEmpty()
                                || alias.target().inferArguments()))) {
                    throw new IllegalArgumentException(
                            "generic/parameterized refined schemas need instantiated lowering: "
                                    + alias.name());
                }
                String qualifiedName = prefix + alias.name();
                boolean inferredFromSource = isInferredSchemaAlias(alias);
                boolean nominal = !inferredFromSource && alias.refinement().nominal();
                if (nominal && namespace == null) {
                    throw new IllegalArgumentException(
                            "nominal Zorde schema requires a namespace: " + alias.name());
                }
                if (!inferredFromSource && alias.refinement().bounds().stream()
                        .anyMatch(b -> b.property().equals("chars"))) {
                    if (!allowStringPolicies)
                        throw new IllegalArgumentException("character policy requires explicit projection plan");
                    stringPolicies.put(qualifiedName,
                            ZordeStringProjection.from(alias.target(), alias.refinement()));
                    continue;
                }
                // Annotation-first and schema-first MUST lower through the
                // same pure schema builder, descriptor and acceptance kernel.
                StaticZordeSchema staticSchema = inferredFromSource
                        ? schemaOfSourceAlias(alias, schemaBindings)
                        : StaticZordeSchema.fromRefinement(alias.target(), alias.refinement());
                if (staticSchema.hasCharacterPolicy()) {
                    if (!allowStringPolicies || nominal)
                        throw new IllegalArgumentException("character policy requires explicit structural projection plan");
                    stringPolicies.put(qualifiedName, staticSchema.stringProjection());
                    continue;
                }
                insertSchema(collected, inferred, qualifiedName, staticSchema, nominal);
            }
        }
        return new Plan(collected, inferred, stringPolicies);
    }
}
