package dev.oreslang.ast;

import java.util.List;
import java.util.Map;
import java.util.HashSet;

public final class Ast {
    private Ast() { }

    /** Shared guest AST admission rule for closed structural field keys. */
    private static String requireStaticFieldName(String name) {
        if (name == null || name.length() > 1024) {
            throw new IllegalArgumentException("static field name is null or too long");
        }
        for (int i = 0; i < name.length(); i++) {
            char code = name.charAt(i);
            if (code == 0 || Character.isLowSurrogate(code)) {
                throw new IllegalArgumentException("static field name contains invalid Unicode");
            }
            if (Character.isHighSurrogate(code)) {
                if (++i >= name.length() || !Character.isLowSurrogate(name.charAt(i))) {
                    throw new IllegalArgumentException("static field name contains invalid Unicode");
                }
            }
        }
        return name;
    }

    public enum ExportScope { PUBLIC, PACKAGE }
    public enum ExportKind { CLASS, FNC, ROUTINE, ACTOR, INTERFACE, TRAIT, TYPE, CONST }
    /** Compile-time export authority, resolved after collecting every file-root declaration. */
    public record ExportDecl(String name, ExportScope scope, ExportKind kind) {
        public ExportDecl {
            java.util.Objects.requireNonNull(name);
            java.util.Objects.requireNonNull(scope);
        }
    }

    /**
     * {@code define const int limit = 5;} in a file or, if {@code module} is not null, in that module.
     * FileConstants puts the value in place of every use before any check.
     */
    public record ConstDecl(String module, String name, TypeRef type, Expr value, Visibility visibility,
                            boolean fileOnly) { }

    public record Program(String namespace, List<ImportDecl> imports, List<ModuleDecl> modules,
                          List<ExportDecl> exports, List<ConstDecl> constants) {
        public Program {
            constants = List.copyOf(constants);
            imports = List.copyOf(imports);
            modules = List.copyOf(modules);
            exports = List.copyOf(exports);
        }
        public Program(String namespace, List<ImportDecl> imports, List<ModuleDecl> modules,
                       List<ExportDecl> exports) {
            this(namespace, imports, modules, exports, List.of());
        }
        public Program(String namespace, List<ImportDecl> imports, List<ModuleDecl> modules) {
            this(namespace, imports, modules, List.of());
        }
        public Program(List<ImportDecl> imports, List<ModuleDecl> modules) { this(null, imports, modules); }
        public Program(List<ModuleDecl> modules) { this(null, List.of(), modules); }
    }

    public enum ImportKind {
        MODULE, ACTOR, CLASS, FUNCTION, INTERFACE, CONTRACT, TRAIT, STRUCT, ENUM, TYPE, TYPES, ALL,
        /** FileConstants resolves these imports and removes them. */
        CONST;

        /** Whether the imported name is a class, or a struct, which is checked and run as one. */
        public boolean isClass() { return this == CLASS || this == STRUCT; }
    }

    public record ImportDecl(
            ImportKind kind,
            List<String> names,
            boolean wildcard,
            String namespace,
            String path) {
        public ImportDecl { names = List.copyOf(names); }
    }

    public record ModuleDecl(String name, List<Annotation> annotations, List<TypeRef> contracts,
                             List<Decl> declarations, Visibility visibility) {
        public ModuleDecl {
            java.util.Objects.requireNonNull(name, "module name");
            java.util.Objects.requireNonNull(visibility, "module visibility");
            annotations = List.copyOf(annotations);
            contracts = List.copyOf(contracts);
            declarations = List.copyOf(declarations);
        }
        // An unmarked module is public (the v1 library form), matching the
        // parser; `define private module` is the explicit opt-out.
        public ModuleDecl(String name, List<Annotation> annotations, List<TypeRef> contracts,
                          List<Decl> declarations) {
            this(name, annotations, contracts, declarations, Visibility.PUBLIC);
        }
        public ModuleDecl(String name, List<Decl> declarations) {
            this(name, List.of(), List.of(), declarations, Visibility.PUBLIC);
        }
        public ModuleDecl(String name, List<Annotation> annotations, List<Decl> declarations) {
            this(name, annotations, List.of(), declarations, Visibility.PUBLIC);
        }
    }

    /**
     * Protected declarations deliberately are NOT ordinary class/actor nodes.
     * A separate typed lowering gate must prove state ownership, guarded
     * effects, and for virtual actors logical-identity incarnation fencing.
     */
    public sealed interface Decl permits FunctionDecl, ClassDecl, InterfaceDecl, FieldDecl,
            TypeAliasDecl, StateContainerDecl, VirtualActorDecl, GpuActorDecl, StandaloneActorDecl,
            ExternalActorMethodDecl, EnumDecl, SingletonDecl, AttachedActorStateDecl, CapabilityDecl { }

    /** One {@code name expression} line of a capability declaration. */
    public record CapabilityProperty(String name, Expr value) {
        public CapabilityProperty {
            java.util.Objects.requireNonNull(name, "capability property");
            java.util.Objects.requireNonNull(value, "capability property value");
        }
    }

    /**
     * OSF-05: {@code define [pub] capability Name for a.b.c as ... end}. The
     * resource path names host resource kinds, so a segment may be a
     * reserved word. Parsed only: TypeChecker rejects it with
     * E_SURFACE_NOT_LOWERED until capability checking exists here.
     */
    public record CapabilityDecl(String name, Visibility visibility, List<String> resourcePath,
                                 List<CapabilityProperty> properties) implements Decl {
        public CapabilityDecl {
            java.util.Objects.requireNonNull(name, "capability name");
            java.util.Objects.requireNonNull(visibility, "capability visibility");
            resourcePath = List.copyOf(resourcePath);
            properties = List.copyOf(properties);
            if (resourcePath.isEmpty()) throw new IllegalArgumentException("capability resource path");
        }
    }

    /**
     * Parsed singleton for the opt-in semantic check-only path. No runtime or
     * backend may lower it until separate identity/publication proof exists.
     * Field positions are retained for stable safety diagnostics.
     */
    public record SingletonField(FieldDecl declaration, int line, int column) {
        public SingletonField {
            java.util.Objects.requireNonNull(declaration, "singleton field");
            if (line < 1 || column < 1) throw new IllegalArgumentException("invalid singleton field source location");
        }
    }

    public record SingletonDecl(String name, Visibility visibility,
                                List<SingletonField> fields, int line, int column)
            implements Decl {
        public SingletonDecl {
            java.util.Objects.requireNonNull(name, "singleton name");
            java.util.Objects.requireNonNull(visibility, "singleton visibility");
            fields = List.copyOf(fields);
            if (name.isBlank() || line < 1 || column < 1) {
                throw new IllegalArgumentException("invalid singleton declaration");
            }
        }
    }

    /** Check-only file-root attachment, never an ordinary field or actor declaration. */
    public record AttachedActorStateDecl(String actorName, List<ProtectedStateField> fields) implements Decl {
        public AttachedActorStateDecl {
            if (actorName == null || actorName.isBlank()) throw new IllegalArgumentException("attached state actor name");
            fields = List.copyOf(fields);
            if (fields.isEmpty() || fields.size() > 64) throw new IllegalArgumentException("attached state field bound");
        }
    }

    public record ProtectedStateField(String name, TypeRef type, Expr initializer,
                                      BindingKind bindingKind) {
        /** Existing protected containers retain their original mutable scalar slots. */
        public ProtectedStateField(String name, TypeRef type, Expr initializer) {
            this(name, type, initializer, BindingKind.LET);
        }
        public ProtectedStateField {
            java.util.Objects.requireNonNull(name, "state field name");
            java.util.Objects.requireNonNull(type, "state field type");
            java.util.Objects.requireNonNull(initializer, "state field initializer");
            if (bindingKind != BindingKind.LET && bindingKind != BindingKind.VAL) {
                throw new IllegalArgumentException("protected state requires let or val binding");
            }
        }
        /** Scalar val has no mutable referent and cannot be rebound. */
        public boolean rebindable() { return bindingKind == BindingKind.LET; }
    }

    /**
     * Lexically captured method bodies are intentionally opaque to the normal
     * expression binder until protected-state MIR is implemented. No tokens
     * may be discarded, lowered as an ordinary class, or executed from here.
     */
    public record ProtectedMethod(String name, List<Param> parameters,
                                  TypeRef returnType, List<String> bodyTokens,
                                  List<String> bodyTokenKinds) {
        public ProtectedMethod {
            java.util.Objects.requireNonNull(name, "method name");
            java.util.Objects.requireNonNull(returnType, "return type");
            parameters = List.copyOf(parameters);
            bodyTokens = List.copyOf(bodyTokens);
            bodyTokenKinds = List.copyOf(bodyTokenKinds);
            if (bodyTokens.size() != bodyTokenKinds.size())
                throw new IllegalArgumentException("protected method token provenance mismatch");
        }

        /**
         * Compatibility for hand-authored ASTs. Untyped token lists are never
         * valid evidence for executable protected-state MIR admission.
         */
        public ProtectedMethod(String name, List<Param> parameters,
                               TypeRef returnType, List<String> bodyTokens) {
            this(name, parameters, returnType, bodyTokens,
                    java.util.Collections.nCopies(bodyTokens.size(), "UNVERIFIED"));
        }
    }

    /**
     * {@code identityFields} are the plain members outside the one
     * {@code state { }} block (atto-spec open-surface-forms Q4, OSF-04). They
     * are parsed only: SurfaceFormsGate rejects a container that has any.
     */
    public record StateContainerDecl(String name, Visibility visibility,
                                     List<ProtectedStateField> stateFields,
                                     List<ProtectedMethod> methods,
                                     List<ProtectedStateField> identityFields) implements Decl {
        public StateContainerDecl {
            java.util.Objects.requireNonNull(name, "container name");
            java.util.Objects.requireNonNull(visibility, "visibility");
            stateFields = List.copyOf(stateFields);
            methods = List.copyOf(methods);
            identityFields = List.copyOf(identityFields);
        }
        public StateContainerDecl(String name, Visibility visibility,
                                  List<ProtectedStateField> stateFields, List<ProtectedMethod> methods) {
            this(name, visibility, stateFields, methods, List.of());
        }
    }

    public record VirtualActorDecl(String name, Visibility visibility,
                                   List<ProtectedStateField> stateFields,
                                   List<ProtectedMethod> methods) implements Decl {
        public VirtualActorDecl {
            java.util.Objects.requireNonNull(name, "virtual actor name");
            java.util.Objects.requireNonNull(visibility, "visibility");
            stateFields = List.copyOf(stateFields);
            methods = List.copyOf(methods);
        }
    }

    /**
     * Parsed source-level actor identity plus its local receiver-binding name.
     * Deliberately distinct from an executable ClassDecl: until the actor
     * dispatcher, state-loan and activation-generation checks understand this
     * declaration, it must not be turned into an empty actor class.
     */
    public record StandaloneActorDecl(
            String name, String receiverName, Visibility visibility, ActorKind actorKind,
            List<TypeRef> implementedContracts) implements Decl {
        public StandaloneActorDecl {
            // A semicolon-only declaration has no source-level receiver alias.
            // Receiver authority is never created by an absent alias.
            if (name == null || name.isBlank()
                    || (receiverName != null
                        && (receiverName.isBlank() || name.equals(receiverName)))) {
                throw new IllegalArgumentException(
                        "standalone actor requires a nominal type and an optional distinct receiver name");
            }
            java.util.Objects.requireNonNull(visibility, "standalone actor visibility");
            if (actorKind != ActorKind.SHARED) {
                throw new IllegalArgumentException(
                        "standalone actor AST currently supports only generic shared actors");
            }
            implementedContracts = List.copyOf(implementedContracts);
            java.util.Set<String> names = new java.util.HashSet<>();
            for (TypeRef contract : implementedContracts) {
                if (contract == null || contract.name() == null || contract.name().isBlank()
                        || contract.isBorrow() || contract.inferArguments()
                        || !contract.arguments().isEmpty()
                        || !names.add(contract.name())) {
                    throw new IllegalArgumentException(
                            "standalone actor requires distinct nominal non-generic contract references");
                }
            }
        }
        /** Compatibility for the earlier 'as receiver;' declaration form. */
        public StandaloneActorDecl(
                String name, String receiverName, Visibility visibility, ActorKind actorKind) {
            this(name, receiverName, visibility, actorKind, List.of());
        }
    }

    /**
     * Parsed external actor receiver method. The receiver is a nominal
     * actor name, NOT a normal value parameter. Until compiler-controlled
     * dispatch and execution permits exist, type checking must reject this
     * node instead of lowering it as a free FunctionDecl.
     */
    public record ExternalActorMethodDecl(
            String actorName, String receiverName, String name,
            Visibility visibility, List<Param> parameters,
            TypeRef returnType, List<Stmt> body,
            boolean runtimeExternal) implements Decl {
        // Compatibility constructor: unmarked methods are NOT runtime ingress.
        public ExternalActorMethodDecl(
                String actorName, String receiverName, String name,
                Visibility visibility, List<Param> parameters,
                TypeRef returnType, List<Stmt> body) {
            this(actorName, receiverName, name, visibility, parameters, returnType, body, false);
        }
        public ExternalActorMethodDecl {
            if (actorName == null || actorName.isBlank()
                    || receiverName == null || receiverName.isBlank()
                    || name == null || name.isBlank()) {
                throw new IllegalArgumentException(
                        "external actor method requires nominal actor, receiver and method names");
            }
            java.util.Objects.requireNonNull(visibility, "external method visibility");
            java.util.Objects.requireNonNull(returnType, "external method return type");
            parameters = List.copyOf(parameters);
            body = List.copyOf(body);
        }
    }


    /**
     * A GPU actor is NOT a ClassDecl or a CPU ActorKind: GPU state and
     * actor-mailbox effects require a separate typed MIR and physical device
     * admission. Bodies remain source-token-provenance-bearing until checked
     * lowering is implemented. Parsing does not authorize execution.
     */
    public record GpuActorDecl(String name, Visibility visibility,
                               List<ProtectedStateField> stateFields,
                               List<ProtectedMethod> methods) implements Decl {
        public GpuActorDecl {
            java.util.Objects.requireNonNull(name, "GPU actor name");
            java.util.Objects.requireNonNull(visibility, "visibility");
            stateFields = List.copyOf(stateFields);
            methods = List.copyOf(methods);
        }
    }

    /**
     * Compiler-only accelerator declarations. These are deliberately NOT Decl
     * nodes in an executable Program: all existing guest evaluation, imports
     * and generic type checking continue to reject GPU/QPU declarations
     * until a device-aware effect checker and ownership lowering are wired.
     */
    public sealed interface AcceleratorDecl permits GpuF32Decl, QuantumCircuitDecl {
        String name();
    }
    public enum GpuF32Op { SCALE, BIAS, SCALE_BIAS }
    public record GpuF32Decl(
            String name, String scalarParameter, GpuF32Op operation,
            float scale, float bias) implements AcceleratorDecl {
        public GpuF32Decl {
            if (name == null || name.isBlank() || scalarParameter == null || scalarParameter.isBlank())
                throw new IllegalArgumentException("accelerator function and parameter names required");
            java.util.Objects.requireNonNull(operation);
            if (!Float.isFinite(scale) || !Float.isFinite(bias))
                throw new IllegalArgumentException("nonfinite accelerator scalar coefficient");
        }
    }
    public enum QuantumGateKind { X, H, CX, MEASURE }
    public record QuantumGate(QuantumGateKind operation, int target, int control, int classicalBit) {
        public QuantumGate { java.util.Objects.requireNonNull(operation); }
    }
    public record QuantumCircuitDecl(
            String name, int qubits, int classicalBits,
            List<QuantumGate> gates) implements AcceleratorDecl {
        public QuantumCircuitDecl {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("circuit name required");
            gates = List.copyOf(gates);
        }
    }


    public enum Visibility { PRIVATE, PUBLIC }
    public enum CallableKind { FNC, ROUTINE }
    public enum ActorKind { NONE, PRIVATE, SHARED, UNTRUSTED }

    public record Annotation(String name, List<TypeRef> arguments) {
        public Annotation { arguments = List.copyOf(arguments); }
    }

    public record TypeRef(String name, List<TypeRef> arguments, boolean inferArguments) {
        public TypeRef {
            // Both source spellings denote one primitive throughout every compiler pass.
            if (name.equals("boolean")) name = "bool";
            arguments = List.copyOf(arguments);
        }
        public static TypeRef simple(String name) { return new TypeRef(name, List.of(), false); }
        /**
         * GCG-11 parametric bundles (atto-spec language/parametric-bundles-inference-v1.md).
         * {@code <type=int, size=5>} is BUNDLE over named parameters;
         * {@code T with {size=6}} is BUNDLE_WITH over T and named parameters;
         * {@code infer X} / {@code infer X from T} is INFER_BINDER over X and T.
         * Parsed only: SurfaceFormsGate rejects them until bundles are checked.
         */
        public static final String BUNDLE = "$bundle$";
        public static final String BUNDLE_WITH = "$bundle_with$";
        public static final String INFER_BINDER = "$infer_binder$";
        /** {@code size=infer}: a seeded formal the literal's shape decides. */
        public static final String SEEDED_INFER = "$seeded_infer$";
        public static TypeRef bundle(List<TypeRef> namedParameters) {
            return new TypeRef(BUNDLE, namedParameters, false);
        }
        public static TypeRef bundleWith(TypeRef base, List<TypeRef> namedParameters) {
            List<TypeRef> arguments = new java.util.ArrayList<>();
            arguments.add(base);
            arguments.addAll(namedParameters);
            return new TypeRef(BUNDLE_WITH, arguments, false);
        }
        public static TypeRef inferBinder(String binder, TypeRef source) {
            return new TypeRef(INFER_BINDER, source == null ? List.of(simple(binder)) : List.of(simple(binder), source), false);
        }
        /** The result {@code : this}: the method gives back the object it was called on. */
        public static TypeRef receiver() { return simple("$this"); }
        public boolean isReceiver() { return name.equals("$this"); }
        /** A compile-time, binding-derived type; never a runtime typeof call. */
        public static TypeRef typeQuery(String binding) {
            if (binding == null || binding.isBlank()) {
                throw new IllegalArgumentException("typeof requires a binding name");
            }
            return new TypeRef("$typeof$", List.of(simple(binding)), false);
        }
        public boolean isTypeQuery() { return name.equals("$typeof$"); }
        public String queriedBinding() {
            if (!isTypeQuery() || arguments.size() != 1 || !arguments.getFirst().arguments().isEmpty()) {
                throw new IllegalStateException("malformed typeof binding query");
            }
            return arguments.getFirst().name();
        }
        /** A complement in type position. The token '!' is not a value operator here. */
        public static TypeRef complement(TypeRef excluded) {
            return excluded.isComplement()
                    ? excluded.arguments().getFirst()
                    : new TypeRef("$not$", List.of(excluded), false);
        }
        public boolean isComplement() { return name.equals("$not$"); }
        public TypeRef complementedType() {
            if (!isComplement() || arguments.size() != 1) {
                throw new IllegalStateException("malformed complement type");
            }
            return arguments.getFirst();
        }
        public static TypeRef inferred() { return new TypeRef("$infer$", List.of(), false); }
        public static TypeRef borrowed(TypeRef target, boolean mutable) {
            return new TypeRef(mutable ? "$borrow_mut$" : "$borrow$", List.of(target), false);
        }
        public boolean isBorrow() { return name.equals("$borrow$") || name.equals("$borrow_mut$"); }
        public boolean mutableBorrow() { return name.equals("$borrow_mut$"); }
        public TypeRef borrowedTarget() {
            if (!isBorrow() || arguments.size() != 1) throw new IllegalStateException("not a borrow type");
            return arguments.getFirst();
        }
        public static TypeRef functionType(List<TypeRef> parameters, TypeRef result) {
            java.util.ArrayList<TypeRef> all = new java.util.ArrayList<>(parameters);
            all.add(result);
            return new TypeRef("Fnc", all, false);
        }
        /** `susp fnc(A) => R`: a function whose call may wait. */
        public static TypeRef suspending(TypeRef function) { return new TypeRef("susp", List.of(function), false); }
        /** The function type inside `susp fnc(A) => R`, or null for any other type. */
        public TypeRef suspendingShape() {
            return name.equals("susp") && arguments.size() == 1 ? arguments.getFirst() : null;
        }
        public static TypeRef stringLiteral(String value) { return new TypeRef("$string$" + value, List.of(), false); }
        public boolean isStringLiteral() { return name.startsWith("$string$"); }
        public String stringLiteralValue() { return name.substring("$string$".length()); }

        // Compiler-only TypeRef forms for named metadata and sequence shapes.
        // These synthetic names cannot collide with source identifiers.
        public static TypeRef intLiteral(String value) {
            return new TypeRef("$int$" + value.replace("_", ""), List.of(), false);
        }
        public boolean isIntLiteral() { return name.startsWith("$int$"); }
        public long intLiteralValue() {
            if (!isIntLiteral()) throw new IllegalStateException("not an integer meta literal");
            return Long.parseLong(name.substring("$int$".length()));
        }

        public static TypeRef boolLiteral(boolean value) {
            return new TypeRef(value ? "$bool$true" : "$bool$false", List.of(), false);
        }
        public boolean isBoolLiteral() { return name.equals("$bool$true") || name.equals("$bool$false"); }
        public boolean boolLiteralValue() {
            if (!isBoolLiteral()) throw new IllegalStateException("not a boolean meta literal");
            return name.equals("$bool$true");
        }

        public static TypeRef namedParameter(String parameterName, TypeRef value) {
            if (parameterName == null || parameterName.isBlank()) {
                throw new IllegalArgumentException("named parameter name cannot be blank");
            }
            return new TypeRef("$named$" + parameterName, List.of(value), false);
        }
        public boolean isNamedParameter() { return name.startsWith("$named$"); }
        public String namedParameterName() {
            if (!isNamedParameter()) throw new IllegalStateException("not a named parameter");
            return name.substring("$named$".length());
        }
        public TypeRef namedParameterValue() {
            if (!isNamedParameter() || arguments.size() != 1) {
                throw new IllegalStateException("malformed named parameter");
            }
            return arguments.getFirst();
        }

        public static TypeRef sequenceShape(List<TypeRef> patterns) {
            if (patterns.isEmpty()) throw new IllegalArgumentException("sequence shape cannot be empty");
            return new TypeRef("$shape$", List.copyOf(patterns), false);
        }
        public boolean isSequenceShape() { return name.equals("$shape$"); }

        public static TypeRef repeatExact(String count, TypeRef pattern) {
            long parsed = Long.parseLong(count.replace("_", ""));
            if (parsed < 0) throw new IllegalArgumentException("sequence repeat count cannot be negative");
            return new TypeRef("$repeat_exact$" + parsed, List.of(pattern), false);
        }
        public boolean isRepeatExact() { return name.startsWith("$repeat_exact$"); }
        public long repeatExactCount() {
            if (!isRepeatExact()) throw new IllegalStateException("not an exact sequence repeat");
            return Long.parseLong(name.substring("$repeat_exact$".length()));
        }

        public static TypeRef repeatMany(List<TypeRef> group) {
            if (group.isEmpty()) throw new IllegalArgumentException("repeating sequence group cannot be empty");
            return new TypeRef("$repeat_many$", List.copyOf(group), false);
        }
        public boolean isRepeatMany() { return name.equals("$repeat_many$"); }


        public static TypeRef union(List<TypeRef> options) {
            java.util.ArrayList<TypeRef> flattened = new java.util.ArrayList<>();
            for (TypeRef option : options) {
                if (option.isUnion()) {
                    for (TypeRef nested : option.arguments()) if (!flattened.contains(nested)) flattened.add(nested);
                } else if (!flattened.contains(option)) flattened.add(option);
            }
            if (flattened.isEmpty()) throw new IllegalArgumentException("union type requires at least one member");
            if (flattened.size() == 1) return flattened.getFirst();
            flattened.sort(java.util.Comparator.comparing(TypeRef::toString));
            return new TypeRef("$union$", List.copyOf(flattened), false);
        }
        public boolean isUnion() { return name.equals("$union$"); }

        public static TypeRef tupleType(List<TypeRef> elements) {
            return new TypeRef("$tuple$", List.copyOf(elements), false);
        }
        public boolean isTupleType() { return name.equals("$tuple$"); }

        private static TypeRef aggregateType(
                java.util.Map<String, TypeRef> members,
                String typeTag,
                String diagnosticName) {
            java.util.ArrayList<TypeRef> fields = new java.util.ArrayList<>(members.size());
            java.util.ArrayList<java.util.Map.Entry<String, TypeRef>> entries = new java.util.ArrayList<>(members.entrySet());
            // Reject invalid keys before sorting; even a malicious null key
            // must not trigger an uncontrolled comparison or enter a type ID.
            for (java.util.Map.Entry<String, TypeRef> entry : entries) {
                requireStaticFieldName(entry.getKey());
                java.util.Objects.requireNonNull(entry.getValue(), diagnosticName + " type field");
            }
            entries.sort(java.util.Map.Entry.comparingByKey());
            for (java.util.Map.Entry<String, TypeRef> entry : entries) {
                fields.add(new TypeRef("$field$" + entry.getKey(), List.of(entry.getValue()), false));
            }
            return new TypeRef(typeTag, List.copyOf(fields), false);
        }
        private static TypeRef recordType(java.util.Map<String, TypeRef> members, boolean readOnly) {
            return aggregateType(members, readOnly ? "$readonly_record$" : "$record$", "record");
        }
        public static TypeRef recordType(java.util.Map<String, TypeRef> members) {
            // Record values are structurally readonly; mutable fixed products
            // are represented by structType, never by a writable record shape.
            return recordType(members, true);
        }
        public static TypeRef readonlyRecordType(java.util.Map<String, TypeRef> members) {
            return recordType(members, true);
        }
        public static TypeRef structType(java.util.Map<String, TypeRef> members) {
            return aggregateType(members, "$struct$", "struct");
        }
        public boolean isRecordType() { return name.equals("$record$") || name.equals("$readonly_record$"); }
        public boolean isReadonlyRecordType() { return name.equals("$readonly_record$"); }
        public boolean isStructType() { return name.equals("$struct$"); }
        public boolean isClosedAggregateType() { return isRecordType() || isStructType(); }
        public java.util.Map<String, TypeRef> aggregateMembers() {
            if (!isClosedAggregateType()) throw new IllegalStateException("not a closed aggregate type");
            java.util.LinkedHashMap<String, TypeRef> members = new java.util.LinkedHashMap<>();
            for (TypeRef field : arguments) {
                if (!field.name().startsWith("$field$") || field.arguments().size() != 1 || field.inferArguments()) {
                    throw new IllegalStateException("malformed closed aggregate type field");
                }
                String fieldName = field.name().substring("$field$".length());
                if (members.putIfAbsent(fieldName, field.arguments().getFirst()) != null) {
                    throw new IllegalStateException("duplicate closed aggregate type field " + fieldName);
                }
            }
            return java.util.Collections.unmodifiableMap(members);
        }
        public java.util.Map<String, TypeRef> recordMembers() {
            if (!isRecordType()) throw new IllegalStateException("not a record type");
            return aggregateMembers();
        }
        public java.util.Map<String, TypeRef> structMembers() {
            if (!isStructType()) throw new IllegalStateException("not a struct type");
            return aggregateMembers();
        }
    }

    /**
     * {@code consuming} marks an explicit owned formal (`take! Foo f` /
     * `f: take! Foo`). Without it, an ordinary non-Copy class formal is an
     * implicit borrow (atto-spec implicit-argument-borrow-v1).
     *
     * <p>{@code receives} is the modifier of a parameter that a caller may give a
     * value with {@code take!}, or null. It does not make the parameter an owner.
     */
    /** @param defaultValue the constant a call may leave out, or null when the argument is required */
    public record Param(TypeRef type, String name, boolean structural, boolean mutable, boolean consuming,
                        Receives receives, Expr defaultValue) {
        public enum Receives {
            REBIND, MUT, REBIND_MUT;
            public boolean writes() { return this != REBIND; }
            public boolean rebinds() { return this != MUT; }
        }
        public Param(TypeRef type, String name, boolean structural, boolean mutable, boolean consuming,
                     Receives receives) {
            this(type, name, structural, mutable, consuming, receives, null);
        }
        public Param(TypeRef type, String name, boolean structural, boolean mutable, boolean consuming) {
            this(type, name, structural, mutable, consuming, null);
        }
        public Param(TypeRef type, String name) { this(type, name, false, false, false); }
        public Param(TypeRef type, String name, boolean structural) { this(type, name, structural, false, false); }
        public Param(TypeRef type, String name, boolean structural, boolean mutable) {
            this(type, name, structural, mutable, false);
        }
        /** The same parameter with another type. */
        public Param withType(TypeRef other) {
            return new Param(other, name, structural, mutable, consuming, receives, defaultValue);
        }
        public Param withReceives(Receives marker) {
            return new Param(type, name, structural, mutable, consuming, marker, defaultValue);
        }
        public Param withDefault(Expr value) {
            return new Param(type, name, structural, mutable, consuming, receives, value);
        }
    }

    /**
     * A source generic name, its optional compile-time default type and its
     * optional bound. {@code Sendable} and {@code Eq} are the only bounds: compiler
     * witnesses checked at every call, never guest interfaces.
     */
    public record GenericParameter(String name, TypeRef defaultType, String bound) {
        public static final String SENDABLE = "Sendable";
        public static final String EQ = "Eq";

        public GenericParameter(String name, TypeRef defaultType) { this(name, defaultType, null); }

        public boolean sendable() { return SENDABLE.equals(bound); }

        /** A call gives this parameter a type whose values {@code eq} can compare. */
        public boolean equatable() { return EQ.equals(bound); }

        /** The names a body may treat as task-safe. */
        public static java.util.Set<String> sendableNames(List<GenericParameter> specs) {
            return specs.stream().filter(GenericParameter::sendable).map(GenericParameter::name)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }

        public GenericParameter {
            if (bound != null && !bound.equals(SENDABLE) && !bound.equals(EQ)) {
                throw new IllegalArgumentException("E_GENERIC_BOUND: generic bound '" + bound
                        + "' on '" + name + "' is not supported; the bounds are Sendable and Eq");
            }
            if (name == null || name.isBlank() || name.equals("_") || name.startsWith("$")) {
                throw new IllegalArgumentException("invalid generic parameter name");
            }
        }
    }

    /** Immutable, category-distinct declarations; effects are may-sets, not handlers. */
    public record EffectSpec(List<TypeRef> throwsTypes, List<TypeRef> raisesTypes,
                             List<TypeRef> panicsTypes) {
        public EffectSpec {
            throwsTypes = List.copyOf(throwsTypes);
            raisesTypes = List.copyOf(raisesTypes);
            panicsTypes = List.copyOf(panicsTypes);
            if (new HashSet<>(throwsTypes).size() != throwsTypes.size()
                    || new HashSet<>(raisesTypes).size() != raisesTypes.size()
                    || new HashSet<>(panicsTypes).size() != panicsTypes.size()) {
                throw new IllegalArgumentException("duplicate declared checked effect type");
            }
        }

        public static EffectSpec none() {
            return new EffectSpec(List.of(), List.of(), List.of());
        }

        public boolean isEmpty() {
            return throwsTypes.isEmpty() && raisesTypes.isEmpty() && panicsTypes.isEmpty();
        }
    }

    /** Compile-time region constraints of a named-lifetime callable. */
    public record NamedLifetimeContract(List<String> binders, Map<String, String> parameterLifetimes,
                                        String resultLifetime) {
        public NamedLifetimeContract {
            binders = List.copyOf(binders);
            parameterLifetimes = Map.copyOf(parameterLifetimes);
            java.util.Objects.requireNonNull(resultLifetime, "result lifetime");
            if (binders.isEmpty() || new HashSet<>(binders).size() != binders.size()
                    || binders.stream().anyMatch(name -> !name.matches("[A-Za-z_][A-Za-z0-9_]*")
                            || name.equals("_") || name.equals("static"))
                    || !binders.contains(resultLifetime)
                    || !binders.containsAll(parameterLifetimes.values())) {
                throw new IllegalArgumentException("E_LIFETIME: invalid or unbound lifetime contract");
            }
        }
    }

    public record FunctionDecl(
            String name,
            CallableKind kind,
            Visibility visibility,
            boolean async,
            boolean suspends,
            boolean generator,
            boolean structural,
            boolean nonLexical,
            boolean trapped,
            ActorKind actorKind,
            List<String> genericParameters,
            List<Param> parameters,
            TypeRef returnType,
            List<Annotation> annotations,
            List<Stmt> body,
            List<GenericParameter> genericSpecs,
            EffectSpec effects,
            NamedLifetimeContract namedLifetimes) implements Decl {
        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            boolean suspends, boolean generator, boolean structural,
                            boolean nonLexical, boolean trapped, ActorKind actorKind,
                            List<String> genericParameters, List<Param> parameters,
                            TypeRef returnType, List<Annotation> annotations,
                            List<Stmt> body, List<GenericParameter> genericSpecs, EffectSpec effects) {
            this(name, kind, visibility, async, suspends, generator, structural, nonLexical,
                    trapped, actorKind, genericParameters, parameters, returnType, annotations,
                    body, genericSpecs, effects, null);
        }

        /** Keep the existing generic-default-aware AST constructor ABI. */
        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            boolean suspends, boolean generator, boolean structural,
                            boolean nonLexical, boolean trapped, ActorKind actorKind,
                            List<String> genericParameters, List<Param> parameters,
                            TypeRef returnType, List<Annotation> annotations,
                            List<Stmt> body, List<GenericParameter> genericSpecs) {
            this(name, kind, visibility, async, suspends, generator, structural,
                    nonLexical, trapped, actorKind, genericParameters, parameters,
                    returnType, annotations, body, genericSpecs, EffectSpec.none());
        }

        /** Preserve the pre-default FunctionDecl constructor ABI. */
        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            boolean suspends, boolean generator, boolean structural,
                            boolean nonLexical, boolean trapped, ActorKind actorKind,
                            List<String> genericParameters, List<Param> parameters,
                            TypeRef returnType, List<Annotation> annotations,
                            List<Stmt> body) {
            this(name, kind, visibility, async, suspends, generator, structural,
                    nonLexical, trapped, actorKind, genericParameters, parameters,
                    returnType, annotations, body,
                    genericParameters.stream().map(n -> new GenericParameter(n, null)).toList());
        }

        /** Preserve all existing AST construction sites without an explicit effect. */
        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            boolean generator, boolean structural, boolean nonLexical, boolean trapped,
                            ActorKind actorKind, List<String> genericParameters,
                            List<Param> parameters, TypeRef returnType,
                            List<Annotation> annotations, List<Stmt> body) {
            this(name, kind, visibility, async, false, generator, structural, nonLexical,
                    trapped, actorKind, genericParameters, parameters, returnType, annotations, body);
        }

        public FunctionDecl {
            genericParameters = List.copyOf(genericParameters);
            genericSpecs = List.copyOf(genericSpecs);
            if (!genericSpecs.stream().map(GenericParameter::name).toList().equals(genericParameters)) {
                throw new IllegalArgumentException("generic parameter specifications must match their declared slots");
            }
            if (new HashSet<>(genericParameters).size() != genericParameters.size()) {
                throw new IllegalArgumentException("duplicate generic parameter names");
            }
            parameters = List.copyOf(parameters);
            annotations = List.copyOf(annotations);
            body = List.copyOf(body);
            java.util.Objects.requireNonNull(effects, "function checked effects");
        }

        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            boolean generator, boolean nonLexical, ActorKind actorKind,
                            List<String> genericParameters, List<Param> parameters,
                            TypeRef returnType, List<Annotation> annotations, List<Stmt> body) {
            this(name, kind, visibility, async, generator, false, nonLexical, false, actorKind,
                    genericParameters, parameters, returnType, annotations, body);
        }

        /** Compatibility constructor for callers that already carry structural metadata. */
        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            boolean generator, boolean structural, boolean nonLexical,
                            ActorKind actorKind, List<String> genericParameters,
                            List<Param> parameters, TypeRef returnType,
                            List<Annotation> annotations, List<Stmt> body) {
            this(name, kind, visibility, async, generator, structural, nonLexical, false, actorKind,
                    genericParameters, parameters, returnType, annotations, body);
        }

        /** Compatibility constructor for non-generator callables. */
        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            boolean nonLexical, ActorKind actorKind, List<String> genericParameters,
                            List<Param> parameters, TypeRef returnType, List<Annotation> annotations,
                            List<Stmt> body) {
            this(name, kind, visibility, async, false, false, nonLexical, false, actorKind,
                    genericParameters, parameters, returnType, annotations, body);
        }

        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            ActorKind actorKind, List<String> genericParameters, List<Param> parameters,
                            TypeRef returnType, List<Annotation> annotations, List<Stmt> body) {
            this(name, kind, visibility, async, false, false, false, false, actorKind,
                    genericParameters, parameters, returnType, annotations, body);
        }

        public FunctionDecl(String name, CallableKind kind, Visibility visibility, boolean async,
                            List<String> genericParameters, List<Param> parameters, TypeRef returnType,
                            List<Annotation> annotations, List<Stmt> body) {
            this(name, kind, visibility, async, false, false, false, false, ActorKind.NONE,
                    genericParameters, parameters, returnType, annotations, body);
        }

        public FunctionDecl(String name, Visibility visibility, boolean async, List<String> genericParameters,
                            List<Param> parameters, TypeRef returnType, List<Annotation> annotations, List<Stmt> body) {
            this(name, CallableKind.FNC, visibility, async, false, false, false, false, ActorKind.NONE,
                    genericParameters, parameters, returnType, annotations, body);
        }
    }

    /** Connection-oriented actors have two distinct admission dimensions. */
    public enum ActorTransport { GENERIC, HTTP, TCP, WEBSOCKET }

    /**
     * Declarative admission limits are VM policy, NOT mutable actor fields.
     * The legacy actor scheduler currently implements precisely (1,1).
     */
    public record ActorConcurrency(
            ActorTransport transport, int requestConcurrency, int messageConcurrency,
            boolean serialReceive, boolean unaryHttp) {
        public ActorConcurrency {
            java.util.Objects.requireNonNull(transport, "actor transport");
            if (requestConcurrency < 1 || messageConcurrency < 1) {
                throw new IllegalArgumentException(
                        "actor concurrency limits must be positive");
            }
            if (unaryHttp && transport != ActorTransport.HTTP)
                throw new IllegalArgumentException("unary HTTP mode requires HTTP transport");
            if (serialReceive && (requestConcurrency != 1 || messageConcurrency != 1)) {
                throw new IllegalArgumentException(
                        "serial receive requires one request and message lane");
            }
        }

        public ActorConcurrency(ActorTransport transport, int requestConcurrency,
                                int messageConcurrency, boolean serialReceive) {
            this(transport, requestConcurrency, messageConcurrency, serialReceive, false);
        }

        /** Three-argument legacy callers now mean concurrent-by-default. */
        public ActorConcurrency(ActorTransport transport, int requestConcurrency,
                                int messageConcurrency) {
            this(transport, requestConcurrency, messageConcurrency, false);
        }

        public static ActorConcurrency serial(ActorTransport transport) {
            return new ActorConcurrency(transport, 1, 1, true);
        }
    }

    /**
     * Explicit actor application-message contracts. Null means the clause was
     * omitted, NOT that it permits arbitrary messages. Pipeline output events
     * are distinct from ordinary sends. Supervisor CONTROL messages are outside
     * all three contracts.
     */
    public record ActorMessageContract(TypeRef receives, TypeRef emits, TypeRef sends, List<String> initInts) {
        public ActorMessageContract {
            initInts = List.copyOf(initInts);
        }
        public ActorMessageContract(TypeRef receives, TypeRef sends) {
            this(receives, null, sends);
        }
        public ActorMessageContract(TypeRef receives, TypeRef emits, TypeRef sends) {
            this(receives, emits, sends, List.of());
        }
        /** First slice admits a single unconditional immutable take at startup entry. */
        public static BindingStmt startupBinding(MethodDecl method) {
            if (!method.name().equals("on_start") || method.body().isEmpty()
                    || !(method.body().getFirst() instanceof BindingStmt binding)
                    || binding.kind() == BindingKind.LET || binding.declaredType() != null
                    || !(binding.initializer() instanceof CallExpr call)
                    || call.typeArgumentsPresent() || !call.arguments().isEmpty()
                    || !(call.callee() instanceof MemberExpr member)
                    || !member.member().equals("take_init")
                    || !member.receiver().equals(new NameExpr("self"))) {
                throw new IllegalArgumentException(
                        "E_INIT_TAKE: on_start must begin with const data = self.take_init()");
            }
            return binding;
        }
        public static ActorMessageContract unspecified() {
            return new ActorMessageContract(null, null, null);
        }
        public boolean declared() { return receives != null || emits != null || sends != null; }
    }

    public record ClassDecl(
            String name,
            Visibility visibility,
            boolean isAbstract,
            ActorKind actorKind,
            List<String> genericParameters,
            List<TypeRef> parents,
            List<TypeRef> interfaces,
            List<FieldDecl> fields,
            ConstructorDecl constructor,
            List<MethodDecl> methods,
            ActorConcurrency actorConcurrency,
            List<ProtectedStateField> sealedStateFields,
            List<Annotation> annotations,
            ActorMessageContract actorMessageContract,
            List<ActorMigration> migrations) implements Decl {
        public ClassDecl {
            migrations = List.copyOf(migrations);
            if (actorKind == ActorKind.NONE && !migrations.isEmpty())
                throw new IllegalArgumentException("ordinary classes cannot declare state migrations");
            actorConcurrency = java.util.Objects.requireNonNull(actorConcurrency);
            annotations = List.copyOf(annotations);
            actorMessageContract = java.util.Objects.requireNonNull(actorMessageContract);
            if (actorKind == ActorKind.NONE && actorMessageContract.declared())
                throw new IllegalArgumentException("ordinary classes cannot declare receives/emits/sends");
            if (actorKind == ActorKind.NONE && actorConcurrency.transport() != ActorTransport.GENERIC)
                throw new IllegalArgumentException("ordinary classes cannot carry actor transport policy");
            genericParameters = List.copyOf(genericParameters);
            parents = List.copyOf(parents);
            interfaces = List.copyOf(interfaces);
            fields = List.copyOf(fields);
            methods = List.copyOf(methods);
            sealedStateFields = List.copyOf(sealedStateFields);
            if (!sealedStateFields.isEmpty()) {
                if (actorKind == ActorKind.NONE)
                    throw new IllegalArgumentException("sealed state requires an actor");
                if (!fields.isEmpty())
                    throw new IllegalArgumentException("sealed actor state cannot mix ordinary actor fields");
            }
        }

        /** Declarations without {@code upgrade from} or {@code downgrade to} blocks. */
        public ClassDecl(String name, Visibility visibility, boolean isAbstract,
                         ActorKind actorKind, List<String> genericParameters,
                         List<TypeRef> parents, List<TypeRef> interfaces,
                         List<FieldDecl> fields, ConstructorDecl constructor,
                         List<MethodDecl> methods, ActorConcurrency actorConcurrency,
                         List<ProtectedStateField> sealedStateFields,
                         List<Annotation> annotations, ActorMessageContract actorMessageContract) {
            this(name, visibility, isAbstract, actorKind, genericParameters,
                    parents, interfaces, fields, constructor, methods, actorConcurrency,
                    sealedStateFields, annotations, actorMessageContract, List.of());
        }

        /** Annotated call sites (main) default to no receives/sends contract. */
        public ClassDecl(String name, Visibility visibility, boolean isAbstract,
                         ActorKind actorKind, List<String> genericParameters,
                         List<TypeRef> parents, List<TypeRef> interfaces,
                         List<FieldDecl> fields, ConstructorDecl constructor,
                         List<MethodDecl> methods, ActorConcurrency actorConcurrency,
                         List<ProtectedStateField> sealedStateFields,
                         List<Annotation> annotations) {
            this(name, visibility, isAbstract, actorKind, genericParameters,
                    parents, interfaces, fields, constructor, methods,
                    actorConcurrency, sealedStateFields, annotations, ActorMessageContract.unspecified());
        }

        /** Actor headers with receives/sends but no class annotations. */
        public ClassDecl(String name, Visibility visibility, boolean isAbstract,
                         ActorKind actorKind, List<String> genericParameters,
                         List<TypeRef> parents, List<TypeRef> interfaces,
                         List<FieldDecl> fields, ConstructorDecl constructor,
                         List<MethodDecl> methods, ActorConcurrency actorConcurrency,
                         List<ProtectedStateField> sealedStateFields,
                         ActorMessageContract actorMessageContract) {
            this(name, visibility, isAbstract, actorKind, genericParameters,
                    parents, interfaces, fields, constructor, methods,
                    actorConcurrency, sealedStateFields, List.of(), actorMessageContract);
        }

        /** Existing actor concurrency call sites default to no sealed state or annotations. */
        public ClassDecl(String name, Visibility visibility, boolean isAbstract,
                         ActorKind actorKind, List<String> genericParameters,
                         List<TypeRef> parents, List<TypeRef> interfaces,
                         List<FieldDecl> fields, ConstructorDecl constructor,
                         List<MethodDecl> methods, ActorConcurrency actorConcurrency) {
            this(name, visibility, isAbstract, actorKind, genericParameters,
                    parents, interfaces, fields, constructor, methods,
                    actorConcurrency, List.of(), List.of());
        }

        /** Sealed-state call sites (main) default to no class annotations. */
        public ClassDecl(String name, Visibility visibility, boolean isAbstract,
                         ActorKind actorKind, List<String> genericParameters,
                         List<TypeRef> parents, List<TypeRef> interfaces,
                         List<FieldDecl> fields, ConstructorDecl constructor,
                         List<MethodDecl> methods, ActorConcurrency actorConcurrency,
                         List<ProtectedStateField> sealedStateFields) {
            this(name, visibility, isAbstract, actorKind, genericParameters,
                    parents, interfaces, fields, constructor, methods,
                    actorConcurrency, sealedStateFields, List.of());
        }

        /** Compatibility constructor for all existing AST/JIT compiler clients. */
        public ClassDecl(String name, Visibility visibility, boolean isAbstract,
                         ActorKind actorKind, List<String> genericParameters,
                         List<TypeRef> parents, List<TypeRef> interfaces,
                         List<FieldDecl> fields, ConstructorDecl constructor,
                         List<MethodDecl> methods) {
            this(name, visibility, isAbstract, actorKind, genericParameters,
                    parents, interfaces, fields, constructor, methods,
                    new ActorConcurrency(ActorTransport.GENERIC, 1, 1));
        }

        /** Compatibility constructor for pre-constructor AST producers. */
        public ClassDecl(String name, boolean isAbstract, ActorKind actorKind,
                         List<String> genericParameters, List<TypeRef> parents,
                         List<TypeRef> interfaces, List<FieldDecl> fields,
                         List<MethodDecl> methods) {
            this(name, Visibility.PRIVATE, isAbstract, actorKind, genericParameters,
                    parents, interfaces, fields, null, methods);
        }

        public ClassDecl(String name, boolean isAbstract, List<String> genericParameters,
                         List<TypeRef> parents, List<TypeRef> interfaces,
                         List<FieldDecl> fields, List<MethodDecl> methods) {
            this(name, Visibility.PRIVATE, isAbstract, ActorKind.NONE, genericParameters,
                    parents, interfaces, fields, null, methods);
        }

        public ClassDecl(String name, boolean isAbstract, List<String> genericParameters,
                         List<FieldDecl> fields, List<MethodDecl> methods) {
            this(name, Visibility.PRIVATE, isAbstract, ActorKind.NONE, genericParameters,
                    List.of(), List.of(), fields, null, methods);
        }
    }

    public record ConstructorDecl(
            Visibility visibility,
            List<Param> parameters,
            List<Annotation> annotations,
            List<Stmt> body) {
        public ConstructorDecl {
            parameters = List.copyOf(parameters);
            annotations = List.copyOf(annotations);
            body = List.copyOf(body);
        }

        public int arity() { return parameters.size(); }
    }

    public sealed interface InterfaceMember permits InterfaceFunctionDecl, InterfaceFieldDecl,
            InterfaceActorDecl, InterfaceActorMethodDecl { }

    /**
     * A required mailbox-dispatched receiver method on a nominal actor.
     * This is compile-time metadata only. It is NOT an executable extension
     * method or a source of ActorContext/state-loan capabilities.
     */
    public record InterfaceActorMethodDecl(
            String actorName,
            String name,
            Visibility visibility,
            List<Param> parameters,
            TypeRef returnType) implements InterfaceMember {
        public InterfaceActorMethodDecl {
            if (actorName == null || actorName.isBlank()
                    || name == null || name.isBlank()) {
                throw new IllegalArgumentException("contract receiver method requires actor and method names");
            }
            java.util.Objects.requireNonNull(visibility, "required receiver visibility");
            java.util.Objects.requireNonNull(returnType, "required receiver return type");
            parameters = List.copyOf(parameters);
        }
    }

    /** A nominal actor type that a conforming module must publicly declare. */
    public record InterfaceActorDecl(String name) implements InterfaceMember {
        public InterfaceActorDecl {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("contract actor requirement needs a name");
            }
        }
    }

    public record InterfaceFunctionDecl(
            String name,
            boolean structural,
            List<String> genericParameters,
            List<Param> parameters,
            TypeRef returnType,
            EffectSpec effects,
            boolean mutableReceiver,
            boolean suspends) implements InterfaceMember {
        public InterfaceFunctionDecl {
            genericParameters = List.copyOf(genericParameters);
            parameters = List.copyOf(parameters);
            java.util.Objects.requireNonNull(effects, "interface checked effects");
        }

        /** A signature whose method never waits. */
        public InterfaceFunctionDecl(String name, boolean structural,
                                     List<String> genericParameters,
                                     List<Param> parameters, TypeRef returnType, EffectSpec effects,
                                     boolean mutableReceiver) {
            this(name, structural, genericParameters, parameters, returnType, effects, mutableReceiver, false);
        }

        /** A signature whose method only reads its object. */
        public InterfaceFunctionDecl(String name, boolean structural,
                                     List<String> genericParameters,
                                     List<Param> parameters, TypeRef returnType, EffectSpec effects) {
            this(name, structural, genericParameters, parameters, returnType, effects, false);
        }

        public InterfaceFunctionDecl(String name, boolean structural,
                                     List<String> genericParameters,
                                     List<Param> parameters, TypeRef returnType) {
            this(name, structural, genericParameters, parameters, returnType, EffectSpec.none());
        }

        /** Compatibility constructor for nominal interface callable contracts. */
        public InterfaceFunctionDecl(
                String name,
                List<String> genericParameters,
                List<Param> parameters,
                TypeRef returnType) {
            this(name, false, genericParameters, parameters, returnType);
        }
    }

    public record InterfaceFieldDecl(
            String name,
            TypeRef type,
            BindingKind bindingKind,
            boolean mutableReferent) implements InterfaceMember {
        public InterfaceFieldDecl(String name, TypeRef type, BindingKind bindingKind) {
            this(name, type, bindingKind, bindingKind == BindingKind.VAL);
        }
        public InterfaceFieldDecl(String name, TypeRef type) {
            this(name, type, BindingKind.VAL, true);
        }
    }

    /** Lexical protocol identity survives parsing, linking and ABI hashing. */
    public enum InterfaceKind { INTERFACE, TRAIT, CONTRACT, ACTOR_CONTRACT }

    public record InterfaceDecl(
            String name,
            Visibility visibility,
            List<String> genericParameters,
            List<TypeRef> parents,
            List<InterfaceMember> members,
            boolean moduleContract,
            InterfaceKind declarationKind) implements Decl {
        public InterfaceDecl {
            java.util.Objects.requireNonNull(declarationKind, "protocol declaration kind");
            if (moduleContract != (declarationKind == InterfaceKind.CONTRACT)) {
                throw new IllegalArgumentException(
                        "protocol declaration kind and module-contract authority mismatch");
            }
            genericParameters = List.copyOf(genericParameters);
            parents = List.copyOf(parents);
            members = List.copyOf(members);
        }
        /** Compatibility for older source/interface clients; parser sets TRAIT explicitly. */
        public InterfaceDecl(String name, Visibility visibility,
                List<String> genericParameters, List<TypeRef> parents,
                List<InterfaceMember> members, boolean moduleContract) {
            this(name, visibility, genericParameters, parents, members,
                    moduleContract, moduleContract ? InterfaceKind.CONTRACT : InterfaceKind.INTERFACE);
        }
        public InterfaceDecl(String name, List<String> genericParameters, List<InterfaceMember> members) {
            this(name, Visibility.PRIVATE, genericParameters, List.of(), members, false);
        }
        public InterfaceDecl(String name, Visibility visibility, List<String> genericParameters, List<TypeRef> parents, List<InterfaceMember> members) {
            this(name, visibility, genericParameters, parents, members, false);
        }
    }

    public record FieldDecl(
            String name,
            Visibility visibility,
            BindingKind bindingKind,
            TypeRef type,
            List<Annotation> annotations,
            Expr initializer,
            boolean mutableReferent,
            boolean finalDeclaration,
            boolean compileTimeRequired) implements Decl {
        public FieldDecl { annotations = List.copyOf(annotations); }
        /** Keep explicit-final metadata separate from legacy val bindings. */
        public FieldDecl(String name, Visibility visibility, BindingKind bindingKind, TypeRef type,
                         List<Annotation> annotations, Expr initializer,
                         boolean mutableReferent, boolean finalDeclaration) {
            this(name, visibility, bindingKind, type, annotations, initializer,
                    mutableReferent, finalDeclaration, false);
        }
        /** Legacy val is fixed, but only the explicit final spelling seals inheritance. */
        public FieldDecl(String name, Visibility visibility, BindingKind bindingKind, TypeRef type,
                         List<Annotation> annotations, Expr initializer, boolean mutableReferent) {
            this(name, visibility, bindingKind, type, annotations, initializer, mutableReferent, false, false);
        }
        public FieldDecl(String name, Visibility visibility, BindingKind bindingKind, TypeRef type,
                         List<Annotation> annotations, Expr initializer) {
            this(name, visibility, bindingKind, type, annotations, initializer,
                    bindingKind == BindingKind.VAL, false, false);
        }
        public FieldDecl(String name, Visibility visibility, BindingKind bindingKind, TypeRef type, Expr initializer) {
            this(name, visibility, bindingKind, type, List.of(), initializer);
        }
    }

    public record MethodDecl(
            String name,
            Visibility visibility,
            boolean isStatic,
            boolean isAbstract,
            boolean async,
            boolean suspends,
            boolean structural,
            TypeRef explicitReceiverType,
            List<String> genericParameters,
            List<Param> parameters,
            TypeRef returnType,
            List<Annotation> annotations,
            List<Stmt> body,
            EffectSpec effects,
            boolean critical) {
        /** Legacy AST call sites cannot accidentally invent a critical method. */
        public MethodDecl(String name, Visibility visibility, boolean isStatic,
                          boolean isAbstract, boolean async, boolean suspends,
                          boolean structural, TypeRef explicitReceiverType,
                          List<String> genericParameters, List<Param> parameters,
                          TypeRef returnType, List<Annotation> annotations,
                          List<Stmt> body, EffectSpec effects) {
            this(name, visibility, isStatic, isAbstract, async, suspends, structural,
                    explicitReceiverType, genericParameters, parameters,
                    returnType, annotations, body, effects, false);
        }

        /** Existing methods retain empty effects until declared by source. */
        public MethodDecl(String name, Visibility visibility, boolean isStatic,
                          boolean isAbstract, boolean async, boolean suspends,
                          boolean structural, TypeRef explicitReceiverType,
                          List<String> genericParameters, List<Param> parameters,
                          TypeRef returnType, List<Annotation> annotations,
                          List<Stmt> body) {
            this(name, visibility, isStatic, isAbstract, async, suspends, structural,
                    explicitReceiverType, genericParameters, parameters,
                    returnType, annotations, body, EffectSpec.none());
        }

        /** Preserve all existing AST construction sites without an explicit effect. */
        public MethodDecl(String name, Visibility visibility, boolean isStatic,
                          boolean isAbstract, boolean async, boolean structural,
                          TypeRef explicitReceiverType, List<String> genericParameters,
                          List<Param> parameters, TypeRef returnType,
                          List<Annotation> annotations, List<Stmt> body) {
            this(name, visibility, isStatic, isAbstract, async, false, structural,
                    explicitReceiverType, genericParameters, parameters, returnType, annotations, body);
        }

        public MethodDecl {
            genericParameters = List.copyOf(genericParameters);
            parameters = List.copyOf(parameters);
            annotations = List.copyOf(annotations);
            body = List.copyOf(body);
            java.util.Objects.requireNonNull(effects, "method checked effects");
            if (critical && (isStatic || isAbstract || async || suspends || structural
                    || explicitReceiverType != null || !genericParameters.isEmpty()
                    || !annotations.isEmpty() || !effects.equals(EffectSpec.none()))) {
                throw new IllegalArgumentException(
                        "critical actor method cannot carry unresolved modifiers or effects");
            }
        }

        /** Compatibility constructor for methods that do not use declaration-level structural matching. */
        public MethodDecl(
                String name,
                Visibility visibility,
                boolean isStatic,
                boolean isAbstract,
                boolean async,
                TypeRef explicitReceiverType,
                List<String> genericParameters,
                List<Param> parameters,
                TypeRef returnType,
                List<Annotation> annotations,
                List<Stmt> body) {
            this(name, visibility, isStatic, isAbstract, async, false, explicitReceiverType,
                    genericParameters, parameters, returnType, annotations, body);
        }

        public int arity() { return parameters.size(); }

        /**
         * Overload identity for class callables is deliberately only name + arity.
         * Parameter types, parameter names, generic parameters, return types,
         * and the implicit/explicit self receiver never participate in overload selection.
         */
        public MethodArity overloadIdentity() { return new MethodArity(name, arity()); }

        public boolean matchesArity(String candidateName, int candidateArity) {
            return name.equals(candidateName) && arity() == candidateArity;
        }
    }

    public record MethodArity(String name, int arity) {
        public MethodArity {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("method name cannot be blank");
            if (arity < 0) throw new IllegalArgumentException("method arity cannot be negative");
        }
    }

    /** Closed nominal enum case. The positive tag is declaration identity metadata. */
    public record EnumCase(String name, TypeRef payload, int tag) { }

    /**
     * Closed nominal enum declaration used by compiler-owned exhaustive matching.
     *
     * @param origin where it is declared, or null for an enum of this file. An
     *               imported one has the name that this file uses, such as {@code lib.Poll}.
     */
    public record EnumDecl(String name, Visibility visibility, List<EnumParameter> genericParameters,
                           List<EnumCase> cases, EnumOrigin origin) implements Decl {
        public EnumDecl {
            genericParameters = List.copyOf(genericParameters);
            cases = List.copyOf(cases);
        }
        public EnumDecl(String name, List<EnumCase> cases) { this(name, List.of(), cases); }
        public EnumDecl(String name, List<EnumParameter> genericParameters, List<EnumCase> cases) {
            this(name, Visibility.PRIVATE, genericParameters, cases, null);
        }
        public EnumDecl withVisibility(Visibility visibility) {
            return new EnumDecl(name, visibility, genericParameters, cases, origin);
        }
        public EnumDecl importedAs(String local, EnumOrigin origin) {
            return new EnumDecl(local, visibility, genericParameters, cases, origin);
        }
    }

    /** The unit that declares an enum, and its name there, such as {@code paint.Color}. */
    public record EnumOrigin(String unit, String name) { }

    /** A type parameter of an enum. {@code equatable} is the bound {@code Eq}. */
    public record EnumParameter(String name, boolean equatable) { }

    public record TypeAliasDecl(
            String name, Visibility visibility, List<String> genericParameters, TypeRef target) implements Decl {
        public TypeAliasDecl { genericParameters = List.copyOf(genericParameters); }

        /** Existing AST producers without an explicit visibility are private by default. */
        public TypeAliasDecl(String name, List<String> genericParameters, TypeRef target) {
            this(name, Visibility.PRIVATE, genericParameters, target);
        }
    }

    public enum BindingKind { CONST, VAL, LET }

    public sealed interface Stmt permits BindingStmt, DestructureStmt, ReturnStmt, YieldStmt, ExprStmt, DeferStmt,
            BlockStmt, TaskScopeStmt, UsingBorrowStmt, UsingTelemetrySpanStmt, BreakStmt, ContinueStmt, IfStmt, MatchStmt, SwitchStmt, TryStmt,
            ForOfStmt, ForOfDestructureStmt, ForStmt, DoWhileStmt, LoopStmt, SelectStmt, LocalTypeDeclStmt { }

    /** Compile-time declaration within a lexical callable/block scope.
     *  Nominal named structs are not admitted by runtime lowering yet.
     */
    public record LocalTypeDeclStmt(String name, TypeRef target, boolean nominal) implements Stmt {
        public LocalTypeDeclStmt {
            if (name == null || name.isBlank() || target == null) {
                throw new IllegalArgumentException("local type declaration needs a name and target");
            }
            if (nominal && !target.isStructType()) {
                throw new IllegalArgumentException("named local struct requires a struct shape");
            }
        }
    }

    /**
     * Binding rebinding and mutable access to the referent are independent capabilities.
     * inferredTypeName is compiler-only metadata for the local type alias introduced
     * by `const T value = infer<T> struct {...}`, inferred records, or tuples.
     */
    public record BindingStmt(BindingKind kind, TypeRef declaredType, String name, Expr initializer,
                              boolean mutableReferent, String inferredTypeName) implements Stmt {
        public BindingStmt(BindingKind kind, TypeRef declaredType, String name, Expr initializer) {
            this(kind, declaredType, name, initializer, kind == BindingKind.VAL, null);
        }
        public BindingStmt(BindingKind kind, TypeRef declaredType, String name, Expr initializer,
                           boolean mutableReferent) {
            this(kind, declaredType, name, initializer, mutableReferent, null);
        }
        public BindingStmt {
            if (inferredTypeName != null) {
                if (kind != BindingKind.CONST || mutableReferent) {
                    throw new IllegalArgumentException("named inferred types require an immutable const binding");
                }
                if (declaredType == null || !declaredType.name().equals(inferredTypeName)
                        || !declaredType.arguments().isEmpty() || declaredType.inferArguments()) {
                    throw new IllegalArgumentException("named inferred type must match the declared binding type");
                }
                if (!(initializer instanceof ObjectExpr object && object.inferredAggregate())
                        && !(initializer instanceof TupleExpr)) {
                    throw new IllegalArgumentException("named inferred type requires infer struct, record or tuple literal");
                }
            }
        }
    }
    public record DestructureBinding(
            BindingKind kind,
            String name,
            boolean rest,
            boolean mutableReferent) {
        public DestructureBinding(BindingKind kind, String name, boolean rest) {
            this(kind, name, rest, kind == BindingKind.VAL);
        }
        public DestructureBinding(BindingKind kind, String name) {
            this(kind, name, false, kind == BindingKind.VAL);
        }

        public DestructureBinding {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("destructure binding name cannot be blank");
            }
            if (rest && "_".equals(name)) {
                throw new IllegalArgumentException("rest destructure binding cannot be a discard");
            }
        }

        public static DestructureBinding discard() {
            return new DestructureBinding(BindingKind.CONST, "_", false, false);
        }

        public boolean isDiscard() {
            return "_".equals(name);
        }
    }

    // Syntax-only tree for the recursive capture profile. Not an executable
    // Stmt: checked path plans must exist before this can be lowered.
    public enum LocalPatternKind { TUPLE, RECORD, ARRAY }
    public record LocalBindingPolicy(BindingKind kind, boolean mutableReferent) {
        public LocalBindingPolicy {
            java.util.Objects.requireNonNull(kind);
            if (kind == BindingKind.VAL && !mutableReferent)
                throw new IllegalArgumentException("val requires mutable referent");
        }
    }
    public sealed interface LocalPattern permits LocalPatternLeaf, LocalPatternGroup {}
    public record LocalPatternLeaf(String name, LocalBindingPolicy policy, boolean discard)
            implements LocalPattern {}
    public record LocalPatternCapture(String name, LocalPatternKind target,
                                      LocalBindingPolicy policy) {}
    public record LocalPatternGroup(LocalPatternKind kind, List<LocalPattern> items,
                                    LocalPatternCapture capture) implements LocalPattern {
        public LocalPatternGroup { items = List.copyOf(items); }
    }

    public enum DestructureKind { SEQUENCE, OBJECT }

    public record DestructureStmt(DestructureKind kind, List<DestructureBinding> bindings, Expr initializer) implements Stmt {
        public DestructureStmt {
            bindings = List.copyOf(bindings);
            validateRestBinding(bindings, "destructure");
        }
        public DestructureStmt(List<DestructureBinding> bindings, Expr initializer) {
            this(DestructureKind.SEQUENCE, bindings, initializer);
        }
    }

    public record ReturnStmt(Expr value) implements Stmt { }
    public record YieldStmt(Expr value, boolean delegated) implements Stmt {
        public YieldStmt(Expr value) {
            this(value, false);
        }

        public YieldStmt {
            if (value == null) throw new IllegalArgumentException("yield requires a value");
        }
    }
    public record ExprStmt(Expr expression) implements Stmt { }
    public record DeferStmt(Expr expression) implements Stmt {
        /** {@code susp defer { … }}: the block may wait. */
        public boolean waits() { return expression instanceof LambdaExpr cleanup && cleanup.suspends(); }

        /**
         * Bounded explicit registration factory: (|T x| -> || -> {...})(v).
         * This is a source shape, not an authorization: the type and ownership
         * passes must validate it before either execution path admits it.
         */
        public CallExpr boundFactory() {
            if (expression instanceof CallExpr call
                    && call.origin() == CallOrigin.DIRECT
                    && call.callee() instanceof LambdaExpr outer
                    && outer.expressionBody() instanceof LambdaExpr
                    && !call.typeArgumentsPresent()) {
                return call;
            }
            return null;
        }
    }

    /** {@code stateGuard}: part of a {@code handle_state} body or the steps of one sort, where nothing else can run. */
    public record BlockStmt(List<Stmt> body, boolean localStreamTerminal, boolean stateGuard) implements Stmt {
        public BlockStmt(List<Stmt> body) { this(body, false); }
        public BlockStmt(List<Stmt> body, boolean localStreamTerminal) { this(body, localStreamTerminal, false); }
        public BlockStmt { body = List.copyOf(body); }
    }

    /**
     * Lexical structured Task scope. Scope exit is an asynchronous
     * physical-quiescence barrier; children may not outlive this statement.
     * Borrowed captures remain separately gated by compiler-issued scoped
     * READ authority.
     */
    /**
     * {@code task scope [deadline(ms)] [supervise] { ... }}. A deadline cancels
     * the scope's child tasks when it expires (the scope body itself keeps
     * running to its exit, then joins). {@code supervise}: a failed child does
     * not fail the scope; inspect it through its task handle's get_done().
     */
    public record TaskScopeStmt(List<Stmt> body, Expr deadlineMillis, boolean supervise)
            implements Stmt {
        public TaskScopeStmt { body = List.copyOf(body); }
        public TaskScopeStmt(List<Stmt> body) { this(body, null, false); }
    }
    /**
     * Scoped transport/resource loan syntax. Keeping it as a distinct AST node
     * prevents a generic call/block rewrite from accidentally extending a
     * borrow lifetime across returns, exceptions or suspension.
     *
     * The execution and ownership admission gates remain CLOSED until
     * authenticated transport handles, loan fencing, and unwind cleanup are
     * implemented across all applicable backends.
     */
    public record UsingBorrowStmt(Expr resource, String binding, List<Stmt> body) implements Stmt {
        public UsingBorrowStmt {
            if (resource == null || binding == null || binding.isBlank() || body == null) {
                throw new IllegalArgumentException("using borrowed scope needs resource, alias and body");
            }
            body = List.copyOf(body);
        }
    }
    /**
     * Compiler-recognized, suspends-safe tracing scope.
     * This is deliberately distinct from UsingBorrowStmt: a span context is
     * immutable continuation metadata, NOT a live transport memory loan.
     * Only compiler-lowered entry/exit may create or end the scope.
     */
    public record UsingTelemetrySpanStmt(Expr name, String binding, List<Stmt> body)
            implements Stmt {
        public UsingTelemetrySpanStmt {
            if (name == null || binding == null || binding.isBlank() || body == null) {
                throw new IllegalArgumentException(
                        "using telemetry.span requires name, alias and body");
            }
            body = List.copyOf(body);
        }
    }
    public record BreakStmt() implements Stmt { }
    public record ContinueStmt() implements Stmt { }

    public record IfBranch(Expr condition, List<Stmt> body) {
        public IfBranch { body = List.copyOf(body); }
    }

    public record IfStmt(List<IfBranch> branches, List<Stmt> elseBody) implements Stmt {
        public IfStmt {
            branches = List.copyOf(branches);
            elseBody = List.copyOf(elseBody);
        }
    }

    /**
     * Oreslang patterns are language-level values for static analysis and native lowering.
     * They deliberately do not encode JVM Class/instanceof semantics.
     */
    public sealed interface Pattern permits WildcardPattern, LiteralPattern, BindingPattern,
            TypePattern, StructuralPattern, RecordPattern, TuplePattern, ConstructorPattern, SequencePattern { }

    public record WildcardPattern() implements Pattern { }
    public record LiteralPattern(Object value) implements Pattern { }
    public record BindingPattern(String name) implements Pattern { }

    /** Nominal/runtime type pattern such as `Dog dog` or legacy `is Dog dog`. */
    public record TypePattern(TypeRef type, String binding) implements Pattern { }

    /**
     * Structural type pattern. The target is either an inline record shape
     * (`structural { name: String } value`) or a named interface/contract
     * whose public shape is matched without requiring nominal implementation.
     */
    public record StructuralPattern(TypeRef target, String binding) implements Pattern { }

    /** A readonly named-field pattern on an already checked record/struct value. */
    public record RecordFieldPattern(String name, Pattern value) {
        public RecordFieldPattern {
            java.util.Objects.requireNonNull(name, "record pattern field name");
            java.util.Objects.requireNonNull(value, "record pattern field pattern");
            if (name.isBlank()) throw new IllegalArgumentException("empty record pattern field");
        }
    }

    /**
     * Literal-shaped matching, not dynamic reflection. Only statically known
     * record/struct scalar fields are admitted in v1. 'structural' is required
     * for a concrete struct shape and never opens actor or private class state.
     */
    public record RecordPattern(boolean structural, List<RecordFieldPattern> fields)
            implements Pattern {
        public RecordPattern {
            fields = List.copyOf(fields);
            if (fields.isEmpty() || fields.size() > 64) {
                throw new IllegalArgumentException("record patterns require 1..64 fields");
            }
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (RecordFieldPattern field : fields) {
                if (!seen.add(field.name())) {
                    throw new IllegalArgumentException(
                            "duplicate statically named record pattern field " + field.name());
                }
            }
        }
    }

    /** Fixed-arity recursive tuple pattern. Lists deliberately do not participate. */
    public record TuplePattern(List<Pattern> elements) implements Pattern {
        public TuplePattern {
            elements = List.copyOf(elements);
            if (elements.size() < 2) {
                throw new IllegalArgumentException("tuple patterns require at least two elements");
            }
        }
    }

    /**
     * A statically checked positional Bytes pattern, not an array/index
     * expression and not the typed-width segment in binary { payload: bytes[n] }.
     * The bounded AST is suitable for a fixed-size AOT comparison plan.
     */
    public enum SequenceUnit { BYTE, BIT }

    public record SequenceElement(Integer literal, String binding) {
        public SequenceElement {
            if ((literal == null) == (binding == null)) {
                throw new IllegalArgumentException("sequence element needs one literal or binding");
            }
            if (binding != null && (binding.isBlank() || !binding.matches("[A-Za-z_][A-Za-z0-9_]*"))) {
                throw new IllegalArgumentException("invalid sequence binding");
            }
        }
    }

    public record SequencePattern(
            SequenceUnit unit, List<SequenceElement> elements, String tail) implements Pattern {
        public SequencePattern {
            java.util.Objects.requireNonNull(unit, "sequence unit");
            elements = List.copyOf(elements);
            if (elements.size() > 256) {
                throw new IllegalArgumentException("sequence pattern exceeds 256 elements");
            }
            if (tail != null && (elements.isEmpty() || !tail.matches("[A-Za-z_][A-Za-z0-9_]*"))) {
                throw new IllegalArgumentException("sequence pattern needs a nonempty prefix and final tail");
            }
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (SequenceElement element : elements) {
                if (element.literal() != null &&
                        (element.literal() < 0 || element.literal() > (unit == SequenceUnit.BYTE ? 255 : 1))) {
                    throw new IllegalArgumentException("sequence pattern literal outside byte/bit range");
                }
                if (element.binding() != null && !element.binding().equals("_")
                        && !seen.add(element.binding())) {
                    throw new IllegalArgumentException("duplicate sequence pattern binding");
                }
            }
            if (tail != null && !tail.equals("_") && !seen.add(tail)) {
                throw new IllegalArgumentException("duplicate sequence pattern tail binding");
            }
        }
    }

    public record ConstructorPattern(String constructor, List<Pattern> arguments) implements Pattern {
        public ConstructorPattern { arguments = List.copyOf(arguments); }
    }

    public record MatchArm(Pattern pattern, Expr guard, List<Stmt> body) {
        public MatchArm { body = List.copyOf(body); }
    }

    /**
     * Match arms use source order: the first matching arm wins. The ordered
     * flag is retained for AST compatibility; canonical source syntax is
     * always ordered and the parser emits true.
     */
    public record MatchStmt(
            Expr subject, boolean ordered, List<MatchArm> arms, boolean procedural) implements Stmt {
        public MatchStmt { arms = List.copyOf(arms); }
        // All pre-existing statement-oriented match constructors retain their
        // source spelling, AST meaning, and runtime evaluation during migration.
        public MatchStmt(Expr subject, boolean ordered, List<MatchArm> arms) {
            this(subject, ordered, arms, false);
        }
    }

    public record SwitchCase(List<Expr> constants, List<Stmt> body,
                             ScalarSwitchMask.Plan scalarMask) {
        public SwitchCase(List<Expr> constants, List<Stmt> body) {
            this(constants, body, null);
        }

        public SwitchCase {
            constants = List.copyOf(constants);
            body = List.copyOf(body);
            // Derived metadata is never caller authority. Rebuild even if
            // an AST constructor caller supplied a different mask.
            scalarMask = literalMask(constants);
        }

        private static ScalarSwitchMask.Plan literalMask(List<Expr> constants) {
            int size = constants.size();
            if (size < 8 || size > 64) return null;
            long[] labels = new long[size];
            for (int i = 0; i < size; i++) {
                if (!(constants.get(i) instanceof LiteralExpr literal)
                        || !(literal.value() instanceof Long value)) return null;
                labels[i] = value.longValue();
            }
            return ScalarSwitchMask.compile(labels);
        }
    }

    public record SwitchStmt(Expr subject, List<SwitchCase> cases, List<Stmt> defaultBody) implements Stmt {
        public SwitchStmt {
            cases = List.copyOf(cases);
            defaultBody = List.copyOf(defaultBody);
        }
    }

    /** errorName == null means {@code try { } finally { }} with no catch. */
    public record TryStmt(List<Stmt> body, String errorName, List<Stmt> catchBody, List<Stmt> finallyBody) implements Stmt {
        public boolean hasCatch() { return errorName != null; }
        public TryStmt {
            body = List.copyOf(body);
            catchBody = List.copyOf(catchBody);
            finallyBody = List.copyOf(finallyBody);
        }
    }

    /**
     * `try … end` where a value is expected (atto-spec try-value-form-v1). The value is the
     * last expression of the body, or of the catch body when an error was caught. A body
     * that ends in `throw`, `raise` or `panic` has no value.
     *
     * <p>Code that only walks over a program can treat this as its {@link #attempt}.
     */
    public record TryExpr(TryStmt attempt) implements Expr {
        public TryExpr {
            requireValue(attempt.body());
            if (attempt.hasCatch()) requireValue(attempt.catchBody());
            if (valueArmPrefixContainsReturn(attempt)) {
                throw new IllegalArgumentException("E_TRY_VALUE: 'return' may only stand at the end of a try value");
            }
        }
        private static void requireValue(List<Stmt> body) {
            if (!body.isEmpty() && body.getLast() instanceof IfStmt choice) {
                choice.branches().forEach(branch -> requireValue(branch.body()));
                requireValue(choice.elseBody());
            } else if (body.isEmpty() || !(body.getLast() instanceof ExprStmt)) {
                throw new IllegalArgumentException("E_TRY_VALUE: each body of a try value ends in an expression");
            }
        }
        /** The last statements that give the value: one for the body and one for each catch. */
        public List<ExprStmt> results() {
            List<ExprStmt> found = new java.util.ArrayList<>();
            results(attempt.body(), found);
            if (attempt.hasCatch()) results(attempt.catchBody(), found);
            return found;
        }
        /** Several catches with a type are an 'if' over the error, with a body in each branch. */
        private static void results(List<Stmt> body, List<ExprStmt> found) {
            if (body.getLast() instanceof IfStmt choice) {
                choice.branches().forEach(branch -> results(branch.body(), found));
                results(choice.elseBody(), found);
            } else if (!fails(body)) found.add((ExprStmt) body.getLast());
        }
        private static boolean fails(List<Stmt> body) {
            return body.getLast() instanceof ExprStmt last && last.expression() instanceof RuntimeCallExpr call
                    && java.util.Set.of("throw", "$caught_rethrow", "raise", "panic").contains(call.operation());
        }
        /** To run it: every result is a return that the caller takes as the value. */
        public TryStmt returning() {
            return new TryStmt(returning(attempt.body()), attempt.errorName(),
                    attempt.hasCatch() ? returning(attempt.catchBody()) : List.of(), attempt.finallyBody());
        }
        private static List<Stmt> returning(List<Stmt> body) {
            if (fails(body)) return body;
            List<Stmt> lowered = new java.util.ArrayList<>(body);
            lowered.set(lowered.size() - 1, body.getLast() instanceof IfStmt choice
                    ? new IfStmt(choice.branches().stream()
                            .map(branch -> new IfBranch(branch.condition(), returning(branch.body()))).toList(),
                            returning(choice.elseBody()))
                    : new ReturnStmt(((ExprStmt) body.getLast()).expression()));
            return lowered;
        }
    }

    public record ForOfStmt(
            BindingKind bindingKind,
            String bindingName,
            Expr iterable,
            boolean asyncIteration,
            List<Stmt> body,
            boolean mutableReferent) implements Stmt {
        public ForOfStmt {
            body = List.copyOf(body);
            requireForOfBindingKind(bindingKind);
        }
        public ForOfStmt(BindingKind bindingKind, String bindingName, Expr iterable,
                         boolean asyncIteration, List<Stmt> body) {
            this(bindingKind, bindingName, iterable, asyncIteration, body,
                    bindingKind == BindingKind.VAL);
        }
        public ForOfStmt(BindingKind bindingKind, String bindingName, Expr iterable, List<Stmt> body) {
            this(bindingKind, bindingName, iterable, false, body,
                    bindingKind == BindingKind.VAL);
        }
    }

    public record ForOfDestructureStmt(
            List<DestructureBinding> bindings,
            Expr iterable,
            boolean asyncIteration,
            List<Stmt> body) implements Stmt {
        public ForOfDestructureStmt {
            bindings = List.copyOf(bindings);
            body = List.copyOf(body);
            if (bindings.isEmpty()) throw new IllegalArgumentException("for-of destructure pattern cannot be empty");
            java.util.Set<String> names = new java.util.HashSet<>();
            for (DestructureBinding binding : bindings) {
                if (binding.isDiscard()) continue;
                requireForOfBindingKind(binding.kind());
                if (!names.add(binding.name())) throw new IllegalArgumentException(
                        "duplicate binding '" + binding.name() + "' in for-of destructure pattern");
            }
            validateRestBinding(bindings, "for-of destructure");
        }
        public ForOfDestructureStmt(List<DestructureBinding> bindings, Expr iterable, List<Stmt> body) {
            this(bindings, iterable, false, body);
        }

    }

    private static void validateRestBinding(List<DestructureBinding> bindings, String context) {
        int restIndex = -1;
        for (int i = 0; i < bindings.size(); i++) {
            if (!bindings.get(i).rest()) continue;
            if (restIndex >= 0) throw new IllegalArgumentException(context + " may contain at most one rest binding");
            restIndex = i;
        }
        if (restIndex >= 0 && restIndex != bindings.size() - 1) {
            throw new IllegalArgumentException(context + " rest binding must be last");
        }
    }

    private static void requireForOfBindingKind(BindingKind kind) {
        if (kind == null) throw new IllegalArgumentException("for-of binding kind is required");
    }

    public record ForStmt(Stmt initializer, Expr condition, Expr update, List<Stmt> body) implements Stmt {
        public ForStmt { body = List.copyOf(body); }
    }

    public record DoWhileStmt(List<Stmt> body, Expr condition) implements Stmt {
        public DoWhileStmt {
            body = List.copyOf(body);
            if (condition == null) throw new IllegalArgumentException("do-while condition cannot be null");
        }
    }

    public record LoopStmt(List<Stmt> body) implements Stmt {
        public LoopStmt { body = List.copyOf(body); }
    }

    public enum ChannelOperation { READ, WRITE, AWAIT, DEFAULT }
    public enum WaitMode { BLOCKING, NONBLOCKING, IMMEDIATE }
    public enum SelectPolicy { FAIR, PRIORITY, RANDOM }

    public record SelectArm(
            ChannelOperation operation,
            Expr channel,
            Expr value,
            BindingKind bindingKind,
            String bindingName,
            List<Stmt> body,
            boolean mutableReferent,
            TypeRef bindingType) {
        public SelectArm {
            if (operation == ChannelOperation.DEFAULT && mutableReferent) {
                throw new IllegalArgumentException("default select arm cannot carry mutable binding");
            }
            if (bindingType != null && (bindingName == null || operation == ChannelOperation.DEFAULT || operation == ChannelOperation.WRITE)) {
                throw new IllegalArgumentException("typed select binding requires a readable arm and a name");
            }
            body = List.copyOf(body);
            if (operation == ChannelOperation.DEFAULT) {
                if (channel != null || value != null || bindingKind != null || bindingName != null) {
                    throw new IllegalArgumentException("default select arm cannot carry channel/value/binding metadata");
                }
            } else {
                if (channel == null) throw new IllegalArgumentException("channel select arm requires a channel");
                if ((operation == ChannelOperation.READ || operation == ChannelOperation.AWAIT) && value != null) {
                    throw new IllegalArgumentException("read/await select arm cannot carry a write value");
                }
                if (operation == ChannelOperation.WRITE && value == null) {
                    throw new IllegalArgumentException("write select arm requires a value");
                }
                if ((bindingKind == null) != (bindingName == null)) {
                    throw new IllegalArgumentException("select binding kind/name must appear together");
                }
                if (operation == ChannelOperation.WRITE && bindingName != null) {
                    throw new IllegalArgumentException("write select arm cannot bind a read value");
                }
            }
        }
        public SelectArm(ChannelOperation operation, Expr channel, Expr value,
                         BindingKind bindingKind, String bindingName, List<Stmt> body,
                         boolean mutableReferent) {
            this(operation, channel, value, bindingKind, bindingName, body, mutableReferent, null);
        }
        public SelectArm(ChannelOperation operation, Expr channel, Expr value,
                         BindingKind bindingKind, String bindingName, List<Stmt> body) {
            this(operation, channel, value, bindingKind, bindingName, body,
                    bindingKind == BindingKind.VAL, null);
        }
    }

    /**
     * Static select carries an explicitDo marker for procedural dispatch.
     * In blocking do-select, return/break/continue belong to the enclosing
     * callable/loop, just as in do-match/do-switch. Detached nb-select arms
     * retain their separate compatibility-only continuation control scope.
     */
    public record SelectStmt(
            WaitMode mode,
            SelectPolicy policy,
            List<SelectArm> arms,
            boolean explicitDo) implements Stmt {
        public SelectStmt(WaitMode mode, SelectPolicy policy, List<SelectArm> arms) {
            this(mode, policy, arms, false);
        }

        public SelectStmt {
            if (mode == null || policy == null) {
                throw new IllegalArgumentException("select mode and policy are required");
            }
            if (explicitDo && mode == WaitMode.IMMEDIATE) {
                throw new IllegalArgumentException(
                        "'do try select' is not supported; use 'try select' for an immediate probe");
            }
            arms = List.copyOf(arms);
            if (arms.isEmpty()) throw new IllegalArgumentException("select requires at least one arm");
            long defaults = arms.stream().filter(arm -> arm.operation() == ChannelOperation.DEFAULT).count();
            if (defaults > 1) throw new IllegalArgumentException("select permits at most one default arm");
        }
    }


    /**
     * A bare static select registers eagerly and yields a Future. A directly
     * awaited select evaluates the winning arm in place. A try select probes once.
     * The optional resultType is the payload T in select&lt;T&gt;, independent
     * of event bindings, arm annotations and the mode's outer carrier.
     */
    public record SelectExpr(SelectStmt select, List<Expr> armValues,
            List<java.util.Optional<TypeRef>> armResultTypes, TypeRef resultType) implements Expr {
        public SelectExpr(SelectStmt select, List<Expr> armValues,
                List<java.util.Optional<TypeRef>> armResultTypes) {
            this(select, armValues, armResultTypes, null);
        }

        public SelectExpr {
            java.util.Objects.requireNonNull(select, "select");
            armValues = List.copyOf(armValues);
            armResultTypes = List.copyOf(armResultTypes);
            if (armValues.size() != select.arms().size()
                    || armResultTypes.size() != armValues.size()) {
                throw new IllegalArgumentException("select expression requires one value and result-type slot per arm");
            }
            if (select.explicitDo()) {
                throw new IllegalArgumentException("'do select' is a statement and produces no value");
            }
        }

        /** Compatibility constructor for inferred result types. */
        public SelectExpr(SelectStmt select, List<Expr> armValues) {
            this(select, armValues, java.util.Collections.nCopies(
                    armValues.size(), java.util.Optional.empty()));
        }

        /**
         * The same select with each arm body {@code [value;]}: the procedural
         * shape that ownership and capture analyses already understand.
         */
        public SelectStmt asStatement() {
            List<SelectArm> arms = new java.util.ArrayList<>(select.arms().size());
            for (int i = 0; i < select.arms().size(); i++) {
                SelectArm arm = select.arms().get(i);
                arms.add(new SelectArm(arm.operation(), arm.channel(), arm.value(),
                        arm.bindingKind(), arm.bindingName(),
                        List.of(new ExprStmt(armValues.get(i))),
                        arm.mutableReferent(), arm.bindingType()));
            }
            return new SelectStmt(select.mode(), select.policy(), arms, false);
        }
    }

    public sealed interface Expr permits LiteralExpr, NameExpr, BinaryExpr, UnaryExpr, AssignExpr, ConditionalExpr, WithExpr, ClosedRecurExpr,
            MatchExpr, TryExpr, TypeTestExpr, PatternTestExpr, CastExpr, CaptureExpr, SpreadExpr, NamedArgExpr,
            CallExpr, RuntimeCallExpr, MemberExpr, IndexExpr, NewExpr, AwaitExpr, TaskExpr, TrapExpr, ChannelOpExpr, DynamicSelectExpr, SelectExpr,
            ListExpr, ComprehensionExpr, TupleExpr, ObjectExpr, LambdaExpr, LocalAggregateConstructExpr,
            TypedEmptyAggregateExpr, ContextualEmptyMapExpr, MapLiteralExpr, UnloweredSurfaceExpr { }

    /**
     * Surface forms atto-spec ratified on 2026-12-31 that this backend parses
     * but does not yet check or lower. The parser builds them so that syntax
     * is decided here; TypeChecker rejects each with E_SURFACE_NOT_LOWERED
     * and names the form, so none of them is silently accepted.
     */
    public sealed interface UnloweredSurfaceExpr extends Expr
            permits PatternValueExpr, ContextualConstructExpr, BundleLiteralExpr,
                    CapabilityArgExpr, TupleSelectExpr, SupervisorSpawnExpr {
        /** The source form, for diagnostics. */
        String form();
    }

    /**
     * GCG-05: a first-class Pattern value: {@code on 5}, {@code is int},
     * {@code implements Foo} (as {@code pattern}), or {@code regex! digits}
     * (as {@code regex}, with a null pattern).
     */
    public record PatternValueExpr(Pattern pattern, Expr regex) implements UnloweredSurfaceExpr {
        public PatternValueExpr {
            if ((pattern == null) == (regex == null))
                throw new IllegalArgumentException("a Pattern value is either a pattern or a regex! operand");
        }
        public String form() { return regex != null ? "regex! Pattern value" : "Pattern value"; }
    }

    /**
     * GCG-13: contextual nominal construction. {@code make {x: 10}} builds a
     * value and {@code new {x: 10}} a reference of the unique expected
     * nominal owner; {@code make Particle {...}} names it ({@code owner}).
     */
    public record ContextualConstructExpr(boolean reference, TypeRef owner, List<ObjectField> fields)
            implements UnloweredSurfaceExpr {
        public ContextualConstructExpr { fields = List.copyOf(fields); }
        public String form() { return (reference ? "new" : "make") + " {...} contextual construction"; }
    }

    /** How a GCG-12 literal names its bundle. */
    public enum BundleClause { WITH, AS, PREFIX }

    /**
     * GCG-12: a collection literal specialized by a compile-time bundle:
     * {@code [1, 2] with {type=int, size=2}}, {@code [..] with T},
     * {@code [..] as <type=int, size=2>}, {@code T[1, 2]} and
     * {@code Array<T>[1, 2]}. Runtime copy-update stays {@link WithExpr}.
     */
    public record BundleLiteralExpr(Expr literal, BundleClause clause, TypeRef bundle)
            implements UnloweredSurfaceExpr {
        public BundleLiteralExpr {
            java.util.Objects.requireNonNull(literal, "bundle literal");
            java.util.Objects.requireNonNull(clause, "bundle clause");
            java.util.Objects.requireNonNull(bundle, "bundle");
        }
        public String form() { return "bundle-specialized literal"; }
    }

    /** OSF-03: {@code f(using authority)} passes a capability to a {@code using} formal. */
    public record CapabilityArgExpr(Expr capability) implements UnloweredSurfaceExpr {
        public CapabilityArgExpr { java.util.Objects.requireNonNull(capability, "capability argument"); }
        public String form() { return "using capability argument"; }
    }

    /** OSF-01: {@code t.0}, a literal tuple element selection counted from 0. */
    public record TupleSelectExpr(Expr tuple, int index) implements UnloweredSurfaceExpr {
        public TupleSelectExpr {
            java.util.Objects.requireNonNull(tuple, "tuple");
            if (index < 0) throw new IllegalArgumentException("tuple index");
        }
        public String form() { return "tuple element selection t.N"; }
    }

    /** One section of spawn options, {@code init { a = 1; }}: its keys and values in order. */
    public record SpawnOptionSection(String name, List<ObjectField> entries) {
        public SpawnOptionSection {
            if (!java.util.Set.of("schedule", "resources", "init").contains(name))
                throw new IllegalArgumentException("unknown spawn option section " + name);
            entries = List.copyOf(entries);
        }
    }

    /** OSF-07: {@code self.spawn_actor(child, ...) with { init {...} resources {...} }}. */
    public record SupervisorSpawnExpr(CallExpr call, List<SpawnOptionSection> sections)
            implements UnloweredSurfaceExpr {
        public SupervisorSpawnExpr {
            java.util.Objects.requireNonNull(call, "spawn_actor call");
            sections = List.copyOf(sections);
        }
        public String form() { return "self.spawn_actor(...) with { ... } spawn options"; }
    }

    /** Statically named local aggregate constructor; not a dynamic object allocation.
     *  Deliberately retained until checked identity/layout and backend lowering exist.
     */
    public record LocalAggregateConstructExpr(
            String typeName, List<Expr> positionalArguments,
            List<ObjectField> namedArguments) implements Expr {
        public LocalAggregateConstructExpr {
            if (typeName == null || typeName.isBlank()) {
                throw new IllegalArgumentException("aggregate constructor needs a named type");
            }
            positionalArguments = List.copyOf(positionalArguments);
            namedArguments = List.copyOf(namedArguments);
            if (!positionalArguments.isEmpty() && !namedArguments.isEmpty()) {
                throw new IllegalArgumentException("cannot mix positional and named aggregate fields");
            }
            java.util.Set<String> names = new HashSet<>();
            for (ObjectField field : namedArguments) {
                if (!names.add(field.name())) {
                    throw new IllegalArgumentException("duplicate aggregate constructor field '" + field.name() + "'");
                }
            }
        }
    }

    /**
     * Parsed immutable field-update expression. Admission of nominal/record
     * reconstruction remains blocked until type, ownership and backend
     * lowering are all checked; preserving it as a distinct node prevents
     * callers from treating it as an unchecked mutable field assignment.
     */
    public record WithExpr(Expr source, List<WithField> changes) implements Expr {
        public WithExpr {
            java.util.Objects.requireNonNull(source, "with source");
            changes = List.copyOf(java.util.Objects.requireNonNull(changes, "with changes"));
            if (changes.isEmpty()) throw new IllegalArgumentException("with update requires at least one field");
            java.util.Set<String> names = new java.util.HashSet<>();
            for (WithField change : changes) {
                if (!names.add(change.name())) {
                    throw new IllegalArgumentException("duplicate with field '" + change.name() + "'");
                }
            }
        }
    }

    /** RHSs are expressions, not implicit function returns or setter calls. */
    public record WithField(String name, Expr value) {
        public WithField {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("with field name required");
            java.util.Objects.requireNonNull(value, "with field expression");
        }
    }

    /**
     * Explicit type-directed empty tilde constructor, e.g. ~<T>().
     * Keep the type witness until the typechecker proves unique aggregate
     * kind and zero-initializability. It is never a runtime dynamic factory.
     * This AST form is conservatively rejected before lowering until
     * per-kind guest constructor implementation is available.
     */
    /** Parser-only placeholder for ~map() awaiting a directly declared Map<K,V>
     *  witness. Never typecheck or execute this node as a dynamic map.
     */
    public record ContextualEmptyMapExpr() implements Expr { }

    /**
     * Nonempty typed Map<K,V> literal. The type witness may be null only
     * until a directly declared Map<K,V> binder supplies a static descriptor.
     * No implicit Any/Any typing and no host Map lowering are permitted.
     */
    public record MapLiteralEntry(Expr key, Expr value) {
        public MapLiteralEntry {
            java.util.Objects.requireNonNull(key, "map entry key");
            java.util.Objects.requireNonNull(value, "map entry value");
        }
    }

    public record MapLiteralExpr(TypeRef mapType, List<MapLiteralEntry> entries)
            implements Expr {
        public MapLiteralExpr {
            entries = List.copyOf(entries);
            if (entries.isEmpty()) {
                throw new IllegalArgumentException(
                        "empty Map must use ~map(), ~map<K,V>(), or ~<Map<K,V>>()");
            }
            if (entries.size() > 4096) {
                throw new IllegalArgumentException("map literal exceeds 4096 entries");
            }
            if (mapType != null && (!mapType.name().equals("Map")
                    || mapType.inferArguments() || mapType.arguments().size() != 2)) {
                throw new IllegalArgumentException(
                        "nonempty Map literal must carry a complete Map<K,V> witness");
            }
        }
    }

    public record TypedEmptyAggregateExpr(TypeRef aggregateType) implements Expr {
        public TypedEmptyAggregateExpr {
            java.util.Objects.requireNonNull(aggregateType, "typed empty aggregate type");
            if (aggregateType.inferArguments()) {
                throw new IllegalArgumentException("typed empty aggregate needs an explicit type");
            }
        }
    }

    public record LiteralExpr(Object value) implements Expr { }
    public record Imaginary(double coefficient) { }
    public record NameExpr(String name) implements Expr { }
    public record BinaryExpr(String operator, Expr left, Expr right) implements Expr {
        /**
         * The operator with {@code ==} and {@code !=} read as {@code eq} and {@code neq}.
         * Only correct where both operands are proven scalars or strings: on class
         * instances and arrays {@code ==} compares identity and {@code eq} values.
         */
        public String valueOperator() {
            return switch (operator) {
                case "==" -> "eq";
                case "!=" -> "neq";
                default -> operator;
            };
        }
    }

    /** Internal scalar operations produced after quantity checking and unit erasure. */
    public static final class VerifiedI64 {
        public static final String ADD = "$verified_i64_add";
        public static final String SUBTRACT = "$verified_i64_subtract";
        public static final String MULTIPLY = "$verified_i64_multiply";
        public static final String DIVIDE = "$verified_i64_divide";
        public static final String CHECK_I32 = "$verified_check_i32";
        public static final String CHECK_REFINEMENT = "$verified_check_refinement";

        private VerifiedI64() { }
    }
    public record UnaryExpr(String operator, Expr operand) implements Expr { }
    public record AssignExpr(Expr target, Expr value) implements Expr { }
    public record ConditionalExpr(Expr condition, Expr whenTrue, Expr whenFalse) implements Expr { }
    public record ClosedRecurExpr(ClosedRecurPlan plan) implements Expr {
        public ClosedRecurExpr { java.util.Objects.requireNonNull(plan); }
    }

    /**
     * Expression-form match arm. Source block arms spell their result as
     * `return value;`, but parsing normalizes that token sequence into this
     * dedicated value field. Ordinary ReturnStmt is therefore always
     * FUNCTION_RETURN; MatchValueArm.value is always ARM_RESULT.
     *
     * V1 permits lexical prefix statements followed by exactly one terminal
     * top-level ARM_RESULT. Prefix control flow may not contain ReturnStmt.
     */
    public record MatchValueArm(
            Pattern pattern,
            Expr guard,
            List<Stmt> prefixStatements,
            Expr value,
            TypeRef resultType) {
        public MatchValueArm {
            java.util.Objects.requireNonNull(pattern, "value match pattern");
            prefixStatements = List.copyOf(java.util.Objects.requireNonNull(
                    prefixStatements, "value match prefix"));
            java.util.Objects.requireNonNull(value, "value match ARM_RESULT");
            for (Stmt statement : prefixStatements) {
                if (valueArmPrefixContainsReturn(statement)) {
                    throw new IllegalArgumentException(
                            "value match arm v1 permits only its dedicated terminal ARM_RESULT");
                }
            }
        }

        /** Compatibility constructors for inferred result arms. */
        public MatchValueArm(Pattern pattern, Expr guard, List<Stmt> prefixStatements, Expr value) {
            this(pattern, guard, prefixStatements, value, null);
        }
        public MatchValueArm(Pattern pattern, Expr guard, Expr value) {
            this(pattern, guard, List.of(), value, null);
        }
        public MatchValueArm withResultType(TypeRef declared) {
            return new MatchValueArm(pattern, guard, prefixStatements, value, declared);
        }

        /**
         * Runtime/checker lowering helper. The synthetic ReturnStmt is created
         * only after the AST has already typed the destination as ARM_RESULT.
         * Consumers must catch it at the value-arm boundary.
         */
        public List<Stmt> loweringBody() {
            java.util.ArrayList<Stmt> lowered = new java.util.ArrayList<>(prefixStatements);
            lowered.add(new ReturnStmt(value));
            return List.copyOf(lowered);
        }
    }

    /**
     * ARM_RESULT prefix scanning deliberately walks statement control flow but
     * not expressions. Returns inside nested lambdas/tasks/value-dispatch
     * expressions belong to their own control-flow domain.
     */
    private static boolean valueArmPrefixContainsReturn(Stmt statement) {
        if (statement instanceof ReturnStmt) return true;
        if (statement instanceof BlockStmt block) {
            return block.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof TaskScopeStmt scope) {
            return scope.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof UsingBorrowStmt loan) {
            return loan.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof UsingTelemetrySpanStmt scope) {
            return scope.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof IfStmt conditional) {
            return conditional.branches().stream()
                            .anyMatch(branch -> branch.body().stream()
                                    .anyMatch(Ast::valueArmPrefixContainsReturn))
                    || conditional.elseBody().stream()
                            .anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof MatchStmt matched) {
            return matched.arms().stream()
                    .anyMatch(arm -> arm.body().stream()
                            .anyMatch(Ast::valueArmPrefixContainsReturn));
        }
        if (statement instanceof SwitchStmt switched) {
            return switched.cases().stream()
                            .anyMatch(arm -> arm.body().stream()
                                    .anyMatch(Ast::valueArmPrefixContainsReturn))
                    || switched.defaultBody().stream()
                            .anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof TryStmt attempted) {
            return attempted.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn)
                    || attempted.catchBody().stream().anyMatch(Ast::valueArmPrefixContainsReturn)
                    || attempted.finallyBody().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof ForOfStmt loop) {
            return loop.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof ForOfDestructureStmt loop) {
            return loop.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof ForStmt loop) {
            return (loop.initializer() != null
                            && valueArmPrefixContainsReturn(loop.initializer()))
                    || loop.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof DoWhileStmt loop) {
            return loop.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof LoopStmt loop) {
            return loop.body().stream().anyMatch(Ast::valueArmPrefixContainsReturn);
        }
        if (statement instanceof SelectStmt selected) {
            return selected.arms().stream()
                    .anyMatch(arm -> arm.body().stream()
                            .anyMatch(Ast::valueArmPrefixContainsReturn));
        }
        return false;
    }

    public record MatchExpr(
            Expr subject, List<MatchValueArm> arms, TypeRef resultType, boolean first) implements Expr {
        public MatchExpr {
            java.util.Objects.requireNonNull(subject, "value match subject");
            arms = List.copyOf(arms);
            if (arms.isEmpty()) throw new IllegalArgumentException("value match requires arms");
        }
        /** Existing value forms default to proof-checked, disjoint matching. */
        public MatchExpr(Expr subject, List<MatchValueArm> arms, TypeRef resultType) {
            this(subject, arms, resultType, false);
        }
        /** Backwards-compatible inferred-result expression. */
        public MatchExpr(Expr subject, List<MatchValueArm> arms) {
            this(subject, arms, null, false);
        }
    }

    /** "value is Type [binding]" -- a nominal/refinement test, not general pattern matching. */
    public record TypeTestExpr(Expr value, TypeRef targetType, String binding) implements Expr { }

    /** "value matches Pattern" -- full pattern predicate, with bindings scoped by the enclosing condition. */
    public record PatternTestExpr(Expr value, Pattern pattern) implements Expr { }

    /** Condition-local capture: bind the value once and yield that same value. */
    public record CaptureExpr(Expr value, String name) implements Expr { }

    public enum CastMode { CHECKED, OPTIONAL, STATIC_CALLABLE }

    /** "value as Type" or "value as? Type". */
    public record CastExpr(Expr value, TypeRef targetType, CastMode mode) implements Expr { }

    /** Argument-list spread. The parser only constructs this inside call argument lists. */
    public record SpreadExpr(Expr expression) implements Expr { }

    /**
     * Named call argument. The AST preserves the source label and expression
     * at the original lexical position; only a checked call plan may map it
     * to a formal ABI slot. It is not independently executable.
     */
    public record NamedArgExpr(String name, Expr value, boolean pun) implements Expr {
        public NamedArgExpr(String name, Expr value) {
            this(name, value, false);
        }
        public NamedArgExpr {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("named argument name cannot be blank");
            }
            java.util.Objects.requireNonNull(value, "named argument value");
            if (pun && (!(value instanceof NameExpr lexical) || !name.equals(lexical.name()))) {
                throw new IllegalArgumentException("named argument pun requires its unresolved lexical name");
            }
        }
    }

    /** Syntax provenance, not proof that asynchronous pipeline lowering exists. */
    public enum CallOrigin {
        DIRECT,
        /** The upstream value occupies argument zero: value |> stage(args). */
        VALUE_PIPE_ARGUMENT,
        /** Option/Result namespace combinators use the upstream as receiver. */
        VALUE_PIPE_RECEIVER,
        /** Compiler-fused stream stages retain their typed synchronous callback boundary. */
        STREAM_FILTER_CALLBACK,
        STREAM_COPY_MAP_CALLBACK,
        STREAM_MOVE_MAP_CALLBACK
    }

    public record CallExpr(
            Expr callee,
            List<TypeRef> typeArguments,
            boolean typeArgumentsPresent,
            List<Expr> arguments,
            CallOrigin origin) implements Expr {
        public CallExpr {
            java.util.Objects.requireNonNull(callee, "call callee");
            typeArguments = List.copyOf(typeArguments);
            arguments = List.copyOf(arguments);
            java.util.Objects.requireNonNull(origin, "call origin");
            if (origin == CallOrigin.VALUE_PIPE_ARGUMENT && arguments.isEmpty()) {
                throw new IllegalArgumentException("value pipeline requires an upstream argument");
            }
            if (origin == CallOrigin.VALUE_PIPE_RECEIVER && !(callee instanceof MemberExpr)) {
                throw new IllegalArgumentException("receiver pipeline requires a member callee");
            }
            if (!typeArgumentsPresent && !typeArguments.isEmpty()) {
                throw new IllegalArgumentException("call type arguments require an explicit <...> marker");
            }
        }
        public CallExpr(Expr callee, List<TypeRef> typeArguments,
                        boolean typeArgumentsPresent, List<Expr> arguments) {
            this(callee, typeArguments, typeArgumentsPresent, arguments, CallOrigin.DIRECT);
        }
        public CallExpr(Expr callee, List<Expr> arguments) {
            this(callee, List.of(), false, arguments);
        }
        public CallExpr(Expr callee, List<TypeRef> typeArguments, List<Expr> arguments) {
            this(callee, typeArguments, true, arguments);
        }

        /**
         * Rebuild a call without erasing syntax origin. The replacement must
         * be checked again: identity-bound type/ownership proofs do not follow
         * arbitrary changes to its callee or arguments.
         */
        public CallExpr rewrite(Expr newCallee, List<TypeRef> newTypeArguments,
                                boolean newTypeArgumentsPresent, List<Expr> newArguments) {
            return new CallExpr(newCallee, newTypeArguments,
                    newTypeArgumentsPresent, newArguments, origin);
        }
    }

    /** Compiler-owned runtime namespace operation. The rt prefix cannot be rebound or shadowed. */
    public record RuntimeCallExpr(String operation, List<Expr> arguments) implements Expr {
        public RuntimeCallExpr {
            if (operation == null || operation.isBlank()) {
                throw new IllegalArgumentException("runtime operation cannot be blank");
            }
            arguments = List.copyOf(arguments);
        }
    }

    /**
     * Compiler-verified static Option depth attached to an AST call by
     * identity, never by structurally-equal source text. Weak keys prevent
     * cached type metadata from retaining abandoned compilation units.
     * Runtime reads fail closed for ASTs that never passed type checking.
     */
    /**
     * Channel I/O direction shorthand (atto-spec io-direction-shorthand-v1).
     * The parser desugars {@code sink << value;} to {@code writech sink, value}
     * and {@code source >> val name;} / {@code val name << source;} to a binding
     * initialized by {@code readch source}, so the shorthand has exactly the
     * suspension, backpressure, cancellation and ownership rules of the explicit
     * spelling. A read always declares a fresh {@code val}/{@code let} binding.
     * This side table only remembers which writes were spelled {@code <<}, so a
     * non-channel sink gets a diagnostic that points at the bit-shift spelling.
     * {@code <<} and {@code >>} are never integer shifts: those are
     * {@code <<<}, {@code >>>} and {@code ashr}.
     */
    public static final class IoShorthand {
        private IoShorthand() { }

        private static final java.lang.ref.ReferenceQueue<ChannelOpExpr> CLEARED =
                new java.lang.ref.ReferenceQueue<>();
        private static final java.util.Set<Key> WRITES = new java.util.HashSet<>();

        private static final class Key extends java.lang.ref.WeakReference<ChannelOpExpr> {
            private final int hash;
            private Key(ChannelOpExpr write, java.lang.ref.ReferenceQueue<ChannelOpExpr> queue) {
                super(write, queue);
                hash = System.identityHashCode(write);
            }
            @Override public int hashCode() { return hash; }
            @Override public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof Key key)) return false;
                ChannelOpExpr value = get();
                return value != null && value == key.get();
            }
        }

        /** {@code sink << value;} as the blocking writech it means. */
        public static synchronized ChannelOpExpr write(Expr sink, Expr value) {
            expunge();
            ChannelOpExpr write = new ChannelOpExpr(ChannelOperation.WRITE, WaitMode.BLOCKING, sink, value);
            WRITES.add(new Key(write, CLEARED));
            return write;
        }

        /** {@code source >> val name;} and {@code val name << source;} read with readch. */
        public static ChannelOpExpr read(Expr source) {
            return new ChannelOpExpr(ChannelOperation.READ, WaitMode.BLOCKING, source, null);
        }

        public static synchronized boolean isShorthandWrite(ChannelOpExpr write) {
            expunge();
            return WRITES.contains(new Key(write, null));
        }

        public static boolean isDirectionOperator(String operator) {
            return "<<".equals(operator) || ">>".equals(operator);
        }

        private static void expunge() {
            for (java.lang.ref.Reference<? extends ChannelOpExpr> cleared; (cleared = CLEARED.poll()) != null; ) {
                WRITES.remove(cleared);
            }
        }
    }

    public static final class CheckedOptionDepth {
        private CheckedOptionDepth() { }

        private static final java.lang.ref.ReferenceQueue<CallExpr> CLEARED =
                new java.lang.ref.ReferenceQueue<>();
        private static final java.util.Map<IdentityKey, Integer> DEPTHS =
                new java.util.HashMap<>();

        private static final class IdentityKey extends java.lang.ref.WeakReference<CallExpr> {
            private final int hash;
            private IdentityKey(
                    CallExpr call, java.lang.ref.ReferenceQueue<CallExpr> queue) {
                super(call, queue);
                hash = System.identityHashCode(call);
            }
            @Override public int hashCode() { return hash; }
            @Override public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof IdentityKey key)) return false;
                CallExpr value = get();
                return value != null && value == key.get();
            }
        }

        private static void expunge() {
            java.lang.ref.Reference<? extends CallExpr> collected;
            while ((collected = CLEARED.poll()) != null) {
                DEPTHS.remove(collected);
            }
        }

        public static synchronized void record(CallExpr call, int depth) {
            java.util.Objects.requireNonNull(call, "call");
            if (depth < 1) throw new IllegalArgumentException("Option depth must be positive");
            expunge();
            IdentityKey key = new IdentityKey(call, CLEARED);
            Integer old = DEPTHS.putIfAbsent(key, depth);
            if (old != null && old != depth) {
                throw new IllegalStateException(
                        "same Option call site received inconsistent checked depths");
            }
        }

        public static synchronized int require(CallExpr call) {
            java.util.Objects.requireNonNull(call, "call");
            expunge();
            Integer depth = DEPTHS.get(new IdentityKey(call, null));
            if (depth == null) {
                throw new IllegalStateException(
                        "Option.unwrap_all requires a statically checked call site");
            }
            return depth;
        }

        public static synchronized void copy(CallExpr source, CallExpr target) {
            java.util.Objects.requireNonNull(source, "source checked Option call");
            java.util.Objects.requireNonNull(target, "target checked Option call");
            expunge();
            Integer depth = DEPTHS.get(new IdentityKey(source, null));
            if (depth != null) record(target, depth);
        }
    }

    /** The value after {@code <-} where only its value matters; any other expression is returned as it is. */
    public static Expr arrowSource(Expr value) {
        return value instanceof RuntimeCallExpr arrow && arrow.operation().equals("$binding_transfer")
                && arrow.arguments().size() == 1 ? arrow.arguments().getFirst() : value;
    }

    /**
     * What the type checker proved about the right side of {@code set a <- b}: it is a plain value
     * (number, bool, string), which the arrow reads and never lends or moves. The ownership checker sees
     * syntax only, so it cannot tell this for a caught error's message or a conditional with a call in it.
     * Keyed by the exact node, like {@link CheckedClassView}.
     */
    public static final class CheckedArrowValue {
        private CheckedArrowValue() { }

        private static final java.lang.ref.ReferenceQueue<Expr> CLEARED = new java.lang.ref.ReferenceQueue<>();
        private static final java.util.Map<Key, Boolean> VALUES = new java.util.HashMap<>();

        private static final class Key extends java.lang.ref.WeakReference<Expr> {
            private final int hash;
            private Key(Expr source, java.lang.ref.ReferenceQueue<Expr> queue) {
                super(source, queue);
                hash = System.identityHashCode(source);
            }
            @Override public int hashCode() { return hash; }
            @Override public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof Key key)) return false;
                Expr value = get();
                return value != null && value == key.get();
            }
        }

        /** A node that is checked more than once is a value only if every check says so. */
        public static synchronized void record(Expr source, boolean value) {
            expunge();
            VALUES.merge(new Key(source, CLEARED), value, Boolean::logicalAnd);
        }

        public static synchronized boolean isValue(Expr source) {
            expunge();
            return VALUES.getOrDefault(new Key(source, null), false);
        }

        private static void expunge() {
            for (java.lang.ref.Reference<? extends Expr> cleared; (cleared = CLEARED.poll()) != null; ) {
                VALUES.remove(cleared);
            }
        }
    }

    /**
     * Compiler-verified static ordinary-class domain for a computed-index
     * receiver. The key is the exact receiver AST node admitted by the type
     * checker, so runtime never has to rediscover a class view from syntax or
     * from the more-derived runtime object.
     *
     * Weak identity keys avoid retaining abandoned compilation units. A
     * structurally equal expression from another parse is intentionally not a
     * match.
     */
    public static final class CheckedClassView {
        private CheckedClassView() { }

        private static final java.lang.ref.ReferenceQueue<Expr> CLEARED =
                new java.lang.ref.ReferenceQueue<>();
        private static final java.util.Map<IdentityKey, String> VIEWS =
                new java.util.HashMap<>();

        private static final class IdentityKey extends java.lang.ref.WeakReference<Expr> {
            private final int hash;
            private IdentityKey(
                    Expr expression, java.lang.ref.ReferenceQueue<Expr> queue) {
                super(expression, queue);
                hash = System.identityHashCode(expression);
            }
            @Override public int hashCode() { return hash; }
            @Override public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof IdentityKey key)) return false;
                Expr value = get();
                return value != null && value == key.get();
            }
        }

        private static void expunge() {
            java.lang.ref.Reference<? extends Expr> collected;
            while ((collected = CLEARED.poll()) != null) {
                VIEWS.remove(collected);
            }
        }

        public static synchronized void record(Expr receiver, String className) {
            java.util.Objects.requireNonNull(receiver, "computed-index receiver");
            java.util.Objects.requireNonNull(className, "checked class name");
            if (className.isBlank()) {
                throw new IllegalArgumentException("checked class name cannot be blank");
            }
            expunge();
            IdentityKey key = new IdentityKey(receiver, CLEARED);
            String old = VIEWS.putIfAbsent(key, className);
            if (old != null && !old.equals(className)) {
                throw new IllegalStateException(
                        "same computed-index receiver received inconsistent static class views");
            }
        }

        public static synchronized String lookup(Expr receiver) {
            java.util.Objects.requireNonNull(receiver, "computed-index receiver");
            expunge();
            return VIEWS.get(new IdentityKey(receiver, null));
        }

        public static void copy(Expr source, Expr target) {
            java.util.Objects.requireNonNull(source, "source computed-index receiver");
            java.util.Objects.requireNonNull(target, "target computed-index receiver");
            String className = lookup(source);
            if (className != null) record(target, className);
        }
    }

    /**
     * Compiler-verified field-name domain for a structural contract receiver.
     * Runtime values satisfying a structural view may contain additional
     * fields; computed access must remain bounded to the statically visible
     * contract instead of exposing those extra fields.
     */
    public static final class CheckedStructuralFieldDomain {
        private CheckedStructuralFieldDomain() { }

        private static final java.lang.ref.ReferenceQueue<Expr> CLEARED =
                new java.lang.ref.ReferenceQueue<>();
        private static final java.util.Map<IdentityKey, java.util.Set<String>> DOMAINS =
                new java.util.HashMap<>();

        private static final class IdentityKey extends java.lang.ref.WeakReference<Expr> {
            private final int hash;
            private IdentityKey(
                    Expr expression, java.lang.ref.ReferenceQueue<Expr> queue) {
                super(expression, queue);
                hash = System.identityHashCode(expression);
            }
            @Override public int hashCode() { return hash; }
            @Override public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof IdentityKey key)) return false;
                Expr value = get();
                return value != null && value == key.get();
            }
        }

        private static void expunge() {
            java.lang.ref.Reference<? extends Expr> collected;
            while ((collected = CLEARED.poll()) != null) {
                DOMAINS.remove(collected);
            }
        }

        public static synchronized void record(
                Expr receiver, java.util.Collection<String> fieldNames) {
            java.util.Objects.requireNonNull(receiver, "structural computed-index receiver");
            java.util.Objects.requireNonNull(fieldNames, "checked structural field domain");
            java.util.LinkedHashSet<String> checked = new java.util.LinkedHashSet<>();
            for (String fieldName : fieldNames) {
                if (fieldName == null || fieldName.isBlank()) {
                    throw new IllegalArgumentException(
                            "checked structural field names must be non-blank");
                }
                if (!checked.add(fieldName)) {
                    throw new IllegalArgumentException(
                            "checked structural field domain contains duplicate '" + fieldName + "'");
                }
            }
            java.util.Set<String> domain = java.util.Set.copyOf(checked);
            expunge();
            IdentityKey key = new IdentityKey(receiver, CLEARED);
            java.util.Set<String> old = DOMAINS.putIfAbsent(key, domain);
            if (old != null && !old.equals(domain)) {
                throw new IllegalStateException(
                        "same computed-index receiver received inconsistent structural field domains");
            }
        }

        public static synchronized java.util.Set<String> lookup(Expr receiver) {
            java.util.Objects.requireNonNull(receiver, "structural computed-index receiver");
            expunge();
            return DOMAINS.get(new IdentityKey(receiver, null));
        }

        public static void copy(Expr source, Expr target) {
            java.util.Objects.requireNonNull(source, "source structural computed-index receiver");
            java.util.Objects.requireNonNull(target, "target structural computed-index receiver");
            java.util.Set<String> domain = lookup(source);
            if (domain != null) record(target, domain);
        }
    }

    /**
     * An `await` whose operand the type checker proved to be an ordinary value
     * (atto-spec language/ready-or-future-v1). The evaluator returns that value
     * as it is, even when its run-time class could be projected to a Future.
     */
    public static final class CheckedReadyAwait {
        private CheckedReadyAwait() { }

        private static final java.lang.ref.ReferenceQueue<Expr> CLEARED =
                new java.lang.ref.ReferenceQueue<>();
        private static final java.util.Set<IdentityKey> READY = new java.util.HashSet<>();

        private static final class IdentityKey extends java.lang.ref.WeakReference<Expr> {
            private final int hash;
            private IdentityKey(
                    Expr expression, java.lang.ref.ReferenceQueue<Expr> queue) {
                super(expression, queue);
                hash = System.identityHashCode(expression);
            }
            @Override public int hashCode() { return hash; }
            @Override public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof IdentityKey key)) return false;
                Expr value = get();
                return value != null && value == key.get();
            }
        }

        private static void expunge() {
            java.lang.ref.Reference<? extends Expr> collected;
            while ((collected = CLEARED.poll()) != null) READY.remove(collected);
        }

        public static synchronized void record(AwaitExpr awaited) {
            java.util.Objects.requireNonNull(awaited, "ready await");
            expunge();
            READY.add(new IdentityKey(awaited, CLEARED));
        }

        public static synchronized boolean contains(AwaitExpr awaited) {
            java.util.Objects.requireNonNull(awaited, "ready await");
            expunge();
            return READY.contains(new IdentityKey(awaited, null));
        }

        public static void copy(AwaitExpr source, AwaitExpr target) {
            if (contains(source)) record(target);
        }
    }

    /**
     * Central preservation policy for checker-owned, identity-bound AST metadata.
     *
     * <p>Optimizers that replace an expression must use this method instead of
     * copying individual side tables. Metadata whose node shape is incompatible
     * with the replacement is deliberately not transferred, so authorization
     * fails closed rather than being projected onto an unrelated AST kind.
     */
    private enum CheckedMetadataTransfer {
        OPTION_DEPTH("CheckedOptionDepth") {
            @Override void copy(Expr source, Expr target) {
                if (source instanceof CallExpr sourceCall
                        && target instanceof CallExpr targetCall) {
                    CheckedOptionDepth.copy(sourceCall, targetCall);
                }
            }
        },
        CLASS_VIEW("CheckedClassView") {
            @Override void copy(Expr source, Expr target) {
                CheckedClassView.copy(source, target);
            }
        },
        STRUCTURAL_FIELD_DOMAIN("CheckedStructuralFieldDomain") {
            @Override void copy(Expr source, Expr target) {
                CheckedStructuralFieldDomain.copy(source, target);
            }
        },
        READY_AWAIT("CheckedReadyAwait") {
            @Override void copy(Expr source, Expr target) {
                if (source instanceof AwaitExpr from && target instanceof AwaitExpr to) {
                    CheckedReadyAwait.copy(from, to);
                }
            }
        };

        private final String tableName;

        CheckedMetadataTransfer(String tableName) {
            this.tableName = tableName;
        }

        abstract void copy(Expr source, Expr target);
    }

    public static void copyCheckedMetadata(Expr source, Expr target) {
        java.util.Objects.requireNonNull(source, "source expression");
        java.util.Objects.requireNonNull(target, "target expression");
        if (source instanceof CallExpr sourceCall && target instanceof CallExpr targetCall
                && sourceCall.origin() != targetCall.origin()) {
            throw new IllegalArgumentException(
                    "call rewrites must preserve syntax origin; use CallExpr.rewrite");
        }
        for (CheckedMetadataTransfer transfer : CheckedMetadataTransfer.values()) {
            transfer.copy(source, target);
        }
        // The call-plan side table lives in the types package rather than
        // inside Ast, so it has an explicit transfer hook outside the enum
        // that enumerates only Ast-owned side tables.
        dev.oreslang.types.CheckedCallPlan.copyCheckedMetadata(source, target);
    }

    static java.util.Set<String> checkedMetadataTransferPolicy() {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (CheckedMetadataTransfer transfer : CheckedMetadataTransfer.values()) {
            if (!names.add(transfer.tableName)) {
                throw new IllegalStateException(
                        "duplicate checked metadata transfer table: " + transfer.tableName);
            }
        }
        return java.util.Set.copyOf(names);
    }

    public record MemberExpr(Expr receiver, String member) implements Expr { }
    public record IndexExpr(Expr receiver, Expr index) implements Expr { }

    /** {@code struct} marks the literal {@code P{x: 1}}, which is the only way to build a struct. */
    public record NewExpr(TypeRef type, List<Expr> arguments, boolean struct) implements Expr {
        public NewExpr { arguments = List.copyOf(arguments); }
        public NewExpr(TypeRef type, List<Expr> arguments) { this(type, arguments, false); }
        /** The same expression with other arguments. */
        public NewExpr with(List<Expr> replaced) { return new NewExpr(type, replaced, struct); }
    }

    /**
     * The std.await value-pipeline stage reuses ordinary await semantics.
     * Preserve the compiler-owned spelling for lexical namespace validation.
     */
    /**
     * What `for await (x of source)` asks an object without `[Symbol.asyncIterator]()` for
     * before each round. The loop ends when the step has no item.
     */
    public static final class ForAwaitPull {
        /** Names the source, and then the step; no program can spell it. */
        public static final String SOURCE = "for await source";
        public static final Expr STEP = new AwaitExpr(new CallExpr(
                new MemberExpr(new NameExpr(SOURCE), "next"), List.of(), false, List.of(), CallOrigin.DIRECT));
        public static final Expr ITEM = new MemberExpr(new NameExpr(SOURCE), "item");
        private ForAwaitPull() { }
    }

    public record AwaitExpr(Expr expression, boolean coreAdapter) implements Expr {
        public AwaitExpr {
            java.util.Objects.requireNonNull(expression, "await expression");
        }
        public AwaitExpr(Expr expression) { this(expression, false); }
    }

    /** CPU/GPU task expression. Legacy nb spelling is normalized here for diagnostics/formatting only. */
    public enum ExecutionDomain { CPU, GPU }
    public enum TaskCaptureTransfer { COPY, MOVE }
    // Static type witnesses are deliberately not executable AST children.
    public record CountedZeroWitness(String name, ChannelOperation operation) {
        public CountedZeroWitness {
            if (name == null || name.isBlank() || name.startsWith("$")
                    || (operation != ChannelOperation.READ && operation != ChannelOperation.AWAIT))
                throw new IllegalArgumentException("invalid counted zero source witness");
        }
    }
    public record TaskExpr(ExecutionDomain domain, List<Stmt> body, boolean legacyNb,
                           boolean typedDefaultSelectI64, boolean typedCountedSelectI64,
                           String zeroCountSourceName, String dynamicCountName,
                           List<CountedZeroWitness> zeroCountWitnesses, TypeRef payloadType) implements Expr {
        public TaskExpr {
            java.util.Objects.requireNonNull(domain, "task execution domain");
            body = List.copyOf(body);
            if (payloadType != null && (typedDefaultSelectI64 || typedCountedSelectI64 || legacyNb || domain != ExecutionDomain.CPU))
                throw new IllegalArgumentException("explicit task payload cannot be combined with synthetic select or legacy task");
            if ((typedDefaultSelectI64 || typedCountedSelectI64) && domain != ExecutionDomain.CPU)
                throw new IllegalArgumentException("typed select requires CPU task authority");
            if (typedDefaultSelectI64 && typedCountedSelectI64)
                throw new IllegalArgumentException("inconsistent typed select result");
            if (zeroCountSourceName != null && (!typedCountedSelectI64 || zeroCountSourceName.isBlank()))
                throw new IllegalArgumentException("invalid zero-count select type witness");
            zeroCountWitnesses = List.copyOf(zeroCountWitnesses);
            if (zeroCountWitnesses.size() > 8 || (!zeroCountWitnesses.isEmpty() && !typedCountedSelectI64)
                    || (zeroCountSourceName != null && !zeroCountWitnesses.equals(
                            List.of(new CountedZeroWitness(zeroCountSourceName, ChannelOperation.READ)))))
                throw new IllegalArgumentException("invalid counted zero witness set");
            if (dynamicCountName != null && (!typedCountedSelectI64
                    || !zeroCountWitnesses.isEmpty() || dynamicCountName.isBlank()))
                throw new IllegalArgumentException("invalid dynamic counted select witness");
        }
        public TaskExpr(ExecutionDomain domain, List<Stmt> body, boolean legacyNb,
                        boolean typedDefaultSelectI64, boolean typedCountedSelectI64,
                        String zeroCountSourceName, String dynamicCountName,
                        List<CountedZeroWitness> zeroCountWitnesses) {
            this(domain, body, legacyNb, typedDefaultSelectI64, typedCountedSelectI64,
                    zeroCountSourceName, dynamicCountName, zeroCountWitnesses, null);
        }
        public TaskExpr(ExecutionDomain domain, List<Stmt> body, boolean legacyNb,
                        boolean typedDefaultSelectI64, boolean typedCountedSelectI64,
                        String zeroCountSourceName, String dynamicCountName) {
            this(domain, body, legacyNb, typedDefaultSelectI64, typedCountedSelectI64,
                    zeroCountSourceName, dynamicCountName, zeroCountSourceName == null ? List.of()
                        : List.of(new CountedZeroWitness(zeroCountSourceName, ChannelOperation.READ)));
        }
        public TaskExpr(ExecutionDomain domain, List<Stmt> body, boolean legacyNb,
                        boolean typedDefaultSelectI64, boolean typedCountedSelectI64,
                        String zeroCountSourceName) {
            this(domain, body, legacyNb, typedDefaultSelectI64, typedCountedSelectI64,
                    zeroCountSourceName, null);
        }
        public TaskExpr(ExecutionDomain domain, List<Stmt> body, boolean legacyNb,
                        boolean typedDefaultSelectI64, boolean typedCountedSelectI64) {
            this(domain, body, legacyNb, typedDefaultSelectI64, typedCountedSelectI64, null);
        }
        public TaskExpr(ExecutionDomain domain, List<Stmt> body, boolean legacyNb,
                        boolean typedDefaultSelectI64) {
            this(domain, body, legacyNb, typedDefaultSelectI64, false);
        }
        public TaskExpr(ExecutionDomain domain, List<Stmt> body, boolean legacyNb) {
            this(domain, body, legacyNb, false, false);
        }
        public TaskExpr(ExecutionDomain domain, List<Stmt> body) {
            this(domain, body, false);
        }
    }

    /**
     * Ownership-checker admission for the exact TaskExpr that may execute.
     *
     * <p>The capture set is published only after the complete ownership pass
     * succeeds. Runtime consumers must require this identity-bound proof
     * instead of re-deriving authority from source spelling. It is
     * intentionally absent from {@link #copyCheckedMetadata(Expr, Expr)}:
     * optimizer/rewrite clones must be rechecked rather than inheriting Task
     * execution authority from a structurally similar node.
     */
    public record TaskCaptureAdmission(
            long checkEpoch,
            ExecutionDomain domain,
            java.util.Map<String, TaskCaptureTransfer> captureTransfers) {
        public TaskCaptureAdmission {
            if (checkEpoch <= 0) {
                throw new IllegalArgumentException(
                        "Task capture check epoch must be positive");
            }
            java.util.Objects.requireNonNull(
                    domain, "Task capture execution domain");
            java.util.Objects.requireNonNull(
                    captureTransfers, "Task capture transfers");
            captureTransfers = java.util.Collections.unmodifiableMap(
                    new java.util.LinkedHashMap<>(captureTransfers));
        }
    }

    /**
     * Identity-bound ownership admission for executable TaskExpr nodes.
     *
     * <p>Authority is keyed by both the exact checked Program and exact
     * TaskExpr. A monotonic check epoch distinguishes successful rechecks of
     * the same immutable AST under different linked/imported ownership
     * metadata. Evaluators capture an epoch at construction and must keep
     * using that exact epoch.
     */
    public static final class CheckedTaskCaptures {
        private CheckedTaskCaptures() { }

        private static final java.util.concurrent.atomic.AtomicLong NEXT_CHECK_EPOCH =
                new java.util.concurrent.atomic.AtomicLong();
        private static final java.lang.ref.ReferenceQueue<TaskExpr> CLEARED_TASKS =
                new java.lang.ref.ReferenceQueue<>();
        private static final java.lang.ref.ReferenceQueue<Program> CLEARED_PROGRAMS =
                new java.lang.ref.ReferenceQueue<>();

        private static final java.util.Map<PairIdentityKey, TaskCaptureAdmission> CAPTURES =
                new java.util.HashMap<>();
        private static final java.util.Map<ProgramIdentityKey, Long> PROGRAM_EPOCHS =
                new java.util.HashMap<>();

        private static final class PairIdentityKey
                extends java.lang.ref.WeakReference<TaskExpr> {
            private final java.lang.ref.WeakReference<Program> program;
            private final int hash;

            private PairIdentityKey(
                    Program program,
                    TaskExpr task,
                    java.lang.ref.ReferenceQueue<TaskExpr> queue) {
                super(task, queue);
                this.program = new java.lang.ref.WeakReference<>(
                        java.util.Objects.requireNonNull(
                                program, "checked Task program"));
                java.util.Objects.requireNonNull(task, "checked Task expression");
                hash = 31 * System.identityHashCode(program)
                        + System.identityHashCode(task);
            }

            private Program program() {
                return program.get();
            }

            @Override public int hashCode() { return hash; }

            @Override public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof PairIdentityKey key)) return false;
                Program leftProgram = program();
                Program rightProgram = key.program();
                TaskExpr leftTask = get();
                TaskExpr rightTask = key.get();
                return leftProgram != null
                        && leftProgram == rightProgram
                        && leftTask != null
                        && leftTask == rightTask;
            }
        }

        private static final class ProgramIdentityKey
                extends java.lang.ref.WeakReference<Program> {
            private final int hash;

            private ProgramIdentityKey(
                    Program program,
                    java.lang.ref.ReferenceQueue<Program> queue) {
                super(java.util.Objects.requireNonNull(
                        program, "checked Task program"), queue);
                hash = System.identityHashCode(program);
            }

            @Override public int hashCode() { return hash; }

            @Override public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof ProgramIdentityKey key)) return false;
                Program value = get();
                return value != null && value == key.get();
            }
        }

        private static void expunge() {
            java.lang.ref.Reference<? extends TaskExpr> clearedTask;
            while ((clearedTask = CLEARED_TASKS.poll()) != null) {
                CAPTURES.remove(clearedTask);
            }
            java.lang.ref.Reference<? extends Program> clearedProgram;
            while ((clearedProgram = CLEARED_PROGRAMS.poll()) != null) {
                PROGRAM_EPOCHS.remove(clearedProgram);
            }
            // Pair keys are queued by TaskExpr lifetime. A deliberately shared
            // TaskExpr can outlive one Program, so opportunistically retire
            // pair entries whose weak Program side has cleared.
            CAPTURES.keySet().removeIf(key ->
                    key.program() == null || key.get() == null);
        }

        public static long newCheckEpoch() {
            long epoch = NEXT_CHECK_EPOCH.incrementAndGet();
            if (epoch <= 0) {
                throw new IllegalStateException(
                        "Task ownership check epoch space exhausted");
            }
            return epoch;
        }

        /**
         * A new ownership check revokes every older Task execution proof for
         * the same exact Program before validation begins. Failed rechecks
         * must not leave previously admitted Tasks executable. The negative
         * epoch records an in-progress attempt and prevents a slower,
         * superseded concurrent checker from publishing stale authority.
         */
        public static synchronized void beginCheck(
                Program program, long checkEpoch) {
            java.util.Objects.requireNonNull(program, "Task program");
            if (checkEpoch <= 0) {
                throw new IllegalArgumentException(
                        "Task ownership check epoch must be positive");
            }
            expunge();
            Long existing = PROGRAM_EPOCHS.get(
                    new ProgramIdentityKey(program, null));
            if (existing != null
                    && Math.abs(existing) >= checkEpoch) {
                throw new IllegalStateException(
                        "Task ownership check epoch is not newer than the latest attempt");
            }
            CAPTURES.keySet().removeIf(key -> key.program() == program);
            PROGRAM_EPOCHS.put(
                    new ProgramIdentityKey(program, CLEARED_PROGRAMS),
                    -checkEpoch);
        }

        public static synchronized void publish(
                Program program,
                long checkEpoch,
                java.util.Map<
                        TaskExpr,
                        java.util.Map<String, TaskCaptureTransfer>> staged) {
            java.util.Objects.requireNonNull(program, "checked Task program");
            java.util.Objects.requireNonNull(staged, "staged Task admissions");
            if (checkEpoch <= 0) {
                throw new IllegalArgumentException(
                        "Task ownership check epoch must be positive");
            }

            java.util.IdentityHashMap<TaskExpr, TaskCaptureAdmission> normalized =
                    new java.util.IdentityHashMap<>();
            for (java.util.Map.Entry<
                    TaskExpr,
                    java.util.Map<String, TaskCaptureTransfer>> entry
                    : staged.entrySet()) {
                TaskExpr task = java.util.Objects.requireNonNull(
                        entry.getKey(), "checked Task expression");
                java.util.Map<String, TaskCaptureTransfer> transfers =
                        validateTransfers(entry.getValue());
                // An admission may name only free variables actually used
                // by this exact Task. Extra staged captures would otherwise
                // grant MOVE/COPY authority to unrelated parent bindings.
                java.util.Set<String> referenced =
                        TaskCaptureNames.referencedIn(task.body());
                if (!referenced.containsAll(transfers.keySet())) {
                    throw new IllegalArgumentException(
                            "Task capture admission includes unreferenced bindings");
                }
                normalized.put(
                        task,
                        new TaskCaptureAdmission(
                                checkEpoch,
                                task.domain(),
                                transfers));
            }

            expunge();
            Long currentAttempt = PROGRAM_EPOCHS.get(
                    new ProgramIdentityKey(program, null));
            if (currentAttempt == null
                    || currentAttempt.longValue() != -checkEpoch) {
                throw new IllegalStateException(
                        "Task ownership check was superseded before publication");
            }

            // Only the current successful ownership attempt can publish
            // execution authority for this exact Program identity.
            CAPTURES.keySet().removeIf(key -> key.program() == program);
            for (java.util.Map.Entry<TaskExpr, TaskCaptureAdmission> entry
                    : normalized.entrySet()) {
                CAPTURES.put(
                        new PairIdentityKey(
                                program, entry.getKey(), CLEARED_TASKS),
                        entry.getValue());
            }
            PROGRAM_EPOCHS.put(
                    new ProgramIdentityKey(program, CLEARED_PROGRAMS),
                    checkEpoch);
        }

        private static java.util.Map<String, TaskCaptureTransfer> validateTransfers(
                java.util.Map<String, TaskCaptureTransfer> captureTransfers) {
            java.util.Objects.requireNonNull(
                    captureTransfers, "checked Task capture transfers");
            java.util.LinkedHashMap<String, TaskCaptureTransfer> checked =
                    new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<String, TaskCaptureTransfer> entry
                    : captureTransfers.entrySet()) {
                String name = entry.getKey();
                TaskCaptureTransfer transfer = entry.getValue();
                if (name == null || name.isBlank() || transfer == null) {
                    throw new IllegalArgumentException(
                            "checked Task capture admission requires non-blank names and transfer modes");
                }
                if (checked.putIfAbsent(name, transfer) != null) {
                    throw new IllegalArgumentException(
                            "checked Task capture set contains duplicate '"
                                    + name + "'");
                }
            }
            return java.util.Collections.unmodifiableMap(checked);
        }

        public static synchronized long requireProgramEpoch(Program program) {
            java.util.Objects.requireNonNull(program, "Task program");
            expunge();
            Long epoch = PROGRAM_EPOCHS.get(
                    new ProgramIdentityKey(program, null));
            if (epoch == null || epoch <= 0) {
                throw new IllegalStateException(
                        "Task execution requires the latest successfully ownership-checked Program");
            }
            return epoch;
        }

        public static synchronized TaskCaptureAdmission require(
                Program program,
                TaskExpr task,
                long expectedCheckEpoch) {
            java.util.Objects.requireNonNull(program, "Task program");
            java.util.Objects.requireNonNull(task, "Task expression");
            if (expectedCheckEpoch <= 0) {
                throw new IllegalArgumentException(
                        "expected Task ownership check epoch must be positive");
            }
            expunge();

            Long currentProgramEpoch = PROGRAM_EPOCHS.get(
                    new ProgramIdentityKey(program, null));
            if (currentProgramEpoch == null
                    || currentProgramEpoch.longValue() != expectedCheckEpoch) {
                throw new IllegalStateException(
                        "Task Program ownership admission is stale or was superseded by a recheck");
            }

            TaskCaptureAdmission admission = CAPTURES.get(
                    new PairIdentityKey(program, task, null));
            if (admission == null
                    || admission.checkEpoch() != expectedCheckEpoch
                    || admission.domain() != task.domain()) {
                throw new IllegalStateException(
                        "Task execution requires the exact Program/TaskExpr ownership admission; "
                                + "reparsed, cloned, unchecked, or stale Tasks are not executable");
            }
            return admission;
        }
    }

    /** What a trap does with an operand whose static type holds an Option. */
    public enum TrapOption {
        /** As the parser leaves it: the checker looks at the type of the operand. */
        BY_TYPE,
        /** {@code trap!?}: the Option stays. */
        KEEP,
        /** Set by the checker: one Option layer goes away, and None is an Err. */
        REMOVE
    }

    /** Caller-side capture of ordinary failure as a Result. */
    public record TrapExpr(Expr expression, TrapOption option) implements Expr {
        public TrapExpr(Expr expression) { this(expression, TrapOption.BY_TYPE); }
    }

    public record ChannelOpExpr(
            ChannelOperation operation,
            WaitMode mode,
            Expr channel,
            Expr value,
            boolean callback,
            List<Stmt> callbackBody) implements Expr {
        public ChannelOpExpr {
            if (operation != ChannelOperation.READ && operation != ChannelOperation.WRITE) {
                throw new IllegalArgumentException("only readch/writech are standalone channel operations");
            }
            if (channel == null) throw new IllegalArgumentException("channel operation requires a channel");
            if (operation == ChannelOperation.READ && value != null) {
                throw new IllegalArgumentException("readch cannot carry a write value");
            }
            if (operation == ChannelOperation.WRITE && value == null) {
                throw new IllegalArgumentException("writech requires a value");
            }
            callbackBody = List.copyOf(callbackBody == null ? List.of() : callbackBody);
            if (callback && (operation != ChannelOperation.WRITE || mode != WaitMode.NONBLOCKING)) {
                throw new IllegalArgumentException(
                        "channel callbacks are only valid for nonblocking writech");
            }
            if (!callback && !callbackBody.isEmpty()) {
                throw new IllegalArgumentException(
                        "non-callback channel operations cannot carry a callback body");
            }
        }

        public ChannelOpExpr(
                ChannelOperation operation,
                WaitMode mode,
                Expr channel,
                Expr value) {
            this(operation, mode, channel, value, false, List.of());
        }

        public ChannelOpExpr(
                ChannelOperation operation,
                WaitMode mode,
                Expr channel,
                Expr value,
                List<Stmt> callbackBody) {
            this(operation, mode, channel, value, true, callbackBody);
        }
    }

    /**
     * Dynamic select operates on a runtime SelectSet or iterable/map of
     * SelectCase values. Static select remains a statement so branch control
     * flow (return/break/continue) is checked in its enclosing callable.
     */
    public record DynamicSelectExpr(
            WaitMode mode,
            SelectPolicy policy,
            Expr cases,
            boolean explicitAwait) implements Expr {
        public DynamicSelectExpr(WaitMode mode, SelectPolicy policy, Expr cases) {
            this(mode, policy, cases, false);
        }
        public DynamicSelectExpr {
            if (explicitAwait && mode != WaitMode.BLOCKING)
                throw new IllegalArgumentException("awaited dynamic select requires blocking mode");
            if (cases == null) throw new IllegalArgumentException("dynamic select requires a case collection");
        }
    }

    // A body is syntax owned by the comprehension, never a free-standing
    // expression or an argument list. Only the clause operands are expressions.
    public sealed interface CompQualifier permits CompFor, CompWhen {}
    public record CompFor(String binder, Expr source) implements CompQualifier {}
    public record CompWhen(Expr predicate) implements CompQualifier {}
    public record CompProjection(Expr value) {}
    public record CompBody(List<CompQualifier> qualifiers, CompProjection projection) {
        public CompBody {
            qualifiers = List.copyOf(qualifiers);
            if (qualifiers.isEmpty() || !(qualifiers.getFirst() instanceof CompFor))
                throw new IllegalArgumentException("comprehension requires an initial generator");
            java.util.Objects.requireNonNull(projection);
        }
    }


    public enum ComprehensionForm { LIST_BANG, QUALIFIED_BANG, QUALIFIED_CALL }

    /** Coordinates refer to the initial list or std token. */
    public record ComprehensionExpr(ComprehensionForm form, CompBody body,
                                    int line, int column) implements Expr {
        public ComprehensionExpr {
            java.util.Objects.requireNonNull(form);
            java.util.Objects.requireNonNull(body);
            if (line < 1 || column < 1) throw new IllegalArgumentException("invalid comprehension location");
        }
    }

    /**
     * Array-shaped expression. A bare legacy [...] literal may be interpreted
     * contextually as a finite tuple. The explicit ~array(...) constructor
     * must remain an array even when the expected return type is Tuple[...].
     */
    public record ListExpr(List<Expr> elements, boolean explicitArrayConstructor) implements Expr {
        public ListExpr { elements = List.copyOf(elements); }
        public ListExpr(List<Expr> elements) { this(elements, false); }
    }

    public record TupleExpr(List<Expr> elements) implements Expr {
        public TupleExpr { elements = List.copyOf(elements); }
    }

    /**
     * One statically named field in an anonymous struct value.
     *
     * <p>The field name is part of the compile-time struct shape. Runtime or
     * computed field names are intentionally not representable in the AST.</p>
     */
    public record ObjectField(String name, Expr value, boolean spread) {
        public ObjectField {
            if (spread) {
                if (name != null) {
                    throw new IllegalArgumentException("aggregate spread must not carry a field name");
                }
            } else {
                requireStaticFieldName(name);
            }
            java.util.Objects.requireNonNull(value, "value");
        }
        /** Preserve the named-field AST builder for existing source and tests. */
        public ObjectField(String name, Expr value) {
            this(name, value, false);
        }
        public static ObjectField named(String name, Expr value) {
            return new ObjectField(java.util.Objects.requireNonNull(name, "name"), value, false);
        }
        /** Statically checked aggregate spread operand; not call-argument spread. */
        public static ObjectField spreading(Expr value) {
            return new ObjectField(null, value, true);
        }
    }

    public enum ObjectKind { RECORD, INFERRED_STRUCT, INFERRED_RECORD, EXPLICIT_STRUCT }

    /** A field declaration in the closed shape of an explicit anonymous struct. */
    public record StructFieldSpec(String name, TypeRef type) {
        public StructFieldSpec {
            requireStaticFieldName(name);
            java.util.Objects.requireNonNull(type, "struct field type");
        }
    }

    /**
     * Anonymous closed aggregate expression.
     *
     * <p>RECORD is the canonical structural record value and carries no
     * type-capture intent. INFERRED_RECORD is the compatibility infer-record
     * spelling and may participate in an explicit/short inferred alias.
     * Both are closed structural readonly value shapes. INFERRED_STRUCT is a
     * concrete closed struct shape whose field types are
     * inferred from the initializer; mutation authority remains a property of
     * the binding/borrow, not of the {@code infer} keyword. The distinct tags
     * therefore survive semantic lowering instead of collapsing to one record type.
     * EXPLICIT_STRUCT carries a separately
     * declared closed shape so declared fields may be initialized after
     * construction under an owned mutable binding. Oreslang has no open-ended
     * dynamic struct/object shape.</p>
     */
    public record ObjectExpr(
            List<ObjectField> fields,
            ObjectKind kind,
            List<StructFieldSpec> declaredFields) implements Expr {
        public ObjectExpr {
            fields = List.copyOf(fields);
            declaredFields = List.copyOf(declaredFields);
            java.util.Objects.requireNonNull(kind, "object kind");
            if (kind != ObjectKind.EXPLICIT_STRUCT && !declaredFields.isEmpty()) {
                throw new IllegalArgumentException("only explicit structs may carry a declared field shape");
            }
            // Direct AST builders and post-parse transforms are equally trusted
            // by codegen. Prevent ambiguous or overwritten field identities at
            // construction, not merely during parser/type-checker traversal.
            java.util.Set<String> fieldNames = new java.util.HashSet<>();
            for (ObjectField field : fields) {
                if (!field.spread() && !fieldNames.add(field.name())) {
                    throw new IllegalArgumentException("duplicate struct field '" + field.name() + "'");
                }
            }
            java.util.Set<String> declaredNames = new java.util.HashSet<>();
            for (StructFieldSpec field : declaredFields) {
                if (!declaredNames.add(field.name())) {
                    throw new IllegalArgumentException("duplicate struct field declaration '" + field.name() + "'");
                }
            }
            // Repetition across the two sets is intentional: an explicit
            // initializer supplies the value of a declared field.
        }
        public ObjectExpr(List<ObjectField> fields) {
            this(fields, ObjectKind.INFERRED_STRUCT, List.of());
        }
        public ObjectExpr(List<ObjectField> fields, boolean inferredStruct) {
            this(fields, requireInferredStructKind(inferredStruct), List.of());
        }
        private static ObjectKind requireInferredStructKind(boolean inferredStruct) {
            if (!inferredStruct) {
                throw new IllegalArgumentException(
                        "legacy non-struct ObjectExpr has been removed; use an inferred or explicit struct");
            }
            return ObjectKind.INFERRED_STRUCT;
        }
        /** True only when the source explicitly used infer and may introduce a captured type alias. */
        public boolean inferredAggregate() {
            return kind == ObjectKind.INFERRED_STRUCT || kind == ObjectKind.INFERRED_RECORD;
        }
        public boolean inferredStruct() { return kind == ObjectKind.INFERRED_STRUCT; }
        public boolean inferredRecord() { return kind == ObjectKind.INFERRED_RECORD; }
        public boolean plainRecord() { return kind == ObjectKind.RECORD; }
        public boolean structuralRecord() { return plainRecord() || inferredRecord(); }
        /** All non-explicit aggregate literals infer their field types from initializer values. */
        public boolean inferredFieldTypes() { return kind != ObjectKind.EXPLICIT_STRUCT; }
        /** Compatibility helper: structural records carry the readonly record capability. */
        public boolean readonlyInferredAggregate() { return structuralRecord(); }
        public boolean explicitStruct() { return kind == ObjectKind.EXPLICIT_STRUCT; }
    }

    /** {@code suspends} records a source {@code susp} marker; a checker must never erase it. */
    public record LambdaExpr(List<Param> parameters, Expr expressionBody, List<Stmt> blockBody,
                             boolean nonLexical, TypeRef declaredReturnType, boolean suspends) implements Expr {
        /** Standalone `_ : T -> e`: accepts and discards any statically resolved arity. */
        public static final String DISCARD_REST = "$discard_rest";
        public boolean discardsRest() {
            return parameters.size() == 1 && parameters.getFirst().name().equals("$rest")
                    && parameters.getFirst().type().name().equals(DISCARD_REST);
        }
        /**
         * The lambda as it was written. In an argument, the parser turns
         * `susp |x| -> body` into `|x| -> task { return body; }` for worker slots.
         */
        public LambdaExpr suspendingAsWritten() {
            if (!suspends || !(expressionBody instanceof TaskExpr task)) return this;
            Expr only = task.body().size() == 1 && task.body().getFirst() instanceof ReturnStmt returned
                    ? returned.value() : null;
            return new LambdaExpr(parameters, only, only == null ? task.body() : null, nonLexical,
                    task.payloadType(), true);
        }
        public LambdaExpr {
            parameters = List.copyOf(parameters);
            blockBody = blockBody == null ? null : List.copyOf(blockBody);
            if ((expressionBody == null) == (blockBody == null)) {
                throw new IllegalArgumentException(
                        "lambda requires exactly one expression body or block body");
            }
        }
        public LambdaExpr(List<Param> parameters, Expr expressionBody, List<Stmt> blockBody,
                          boolean nonLexical, TypeRef declaredReturnType) {
            this(parameters, expressionBody, blockBody, nonLexical, declaredReturnType, false);
        }
        public LambdaExpr(List<Param> parameters, Expr expressionBody, List<Stmt> blockBody,
                          boolean nonLexical) {
            this(parameters, expressionBody, blockBody, nonLexical, null);
        }
        public LambdaExpr(List<Param> parameters, Expr expressionBody, List<Stmt> blockBody) {
            this(parameters, expressionBody, blockBody, false, null);
        }
    }
}

