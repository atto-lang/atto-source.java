package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.StaticProxySynthesis;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.RefinementProofs.Interval;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.oreslang.parser.Token.Type.*;

public final class Parser {
    /** The old camelCase spellings are listed so that they get a clear error. */
    private static final Set<String> ACTOR_CONCURRENCY_FIELDS = Set.of("request_concurrency", "message_concurrency",
            "requestConcurrency", "messageConcurrency");

    public static final String ROOT_MODULE = "__root__";
    // '$' cannot appear in source identifiers; only parser can mint these namespaces.
    public static final String PKG_ROOT_NAMESPACE = "$pkg_root$";
    public static final String IMPORTS_NAMESPACE = "$imports$";
    /** Marker for `use default namespace(n);`, resolved against the source path. */
    public static final String DERIVED_NAMESPACE_PREFIX = "$default$";
    // One unspellable root preserves tuple evaluation and callable arity.
    public static final String TUPLE_PIPE_PATTERN_ROOT = "$tuple_pipe_pattern$";
    public static boolean isTuplePipePatternRoot(Ast.Expr expression) {
        return expression instanceof Ast.NameExpr name && name.name().startsWith(TUPLE_PIPE_PATTERN_ROOT);
    }
    public static boolean hasTuplePipePatternReturn(List<Ast.Stmt> body) {
        return body != null && body.size() == 2
                && body.getFirst() instanceof Ast.DestructureStmt d && isTuplePipePatternRoot(d.initializer())
                && body.getLast() instanceof Ast.ReturnStmt ret && ret.value() != null;
    }

    public enum AttoCallableVersion { V1, V2 }

    /** Explicit schema/query inspection, not an executable AST or guest authority. */
    public static SqlSourceInspectionV1.Inspection inspectSqlSource(String source) {
        return SqlSourceInspectionV1.inspect(source);
    }

    public record SyntaxWarning(int line, int column, String message) { }

    public record ParseResult(Ast.Program program, List<SyntaxWarning> warnings) {
        public ParseResult {
            warnings = List.copyOf(warnings);
        }
    }

    /** Non-executable, graph-resolved declaration inspection; indices are not persistent IDs. */
    public record FlatMachineEdge(String event, int target) { }
    public record FlatMachineNode(String name, boolean terminal, List<FlatMachineEdge> transitions) {
        public FlatMachineNode { transitions = List.copyOf(transitions); }
    }
    public record FlatActorMachine(int initial, List<FlatMachineNode> nodes) {
        public FlatActorMachine { nodes = List.copyOf(nodes); }
        public FlatMachineTable transitionTable() {
            return FlatMachineTable.verify(initial, nodes.stream()
                    .map(n -> new FlatMachineTable.Node(n.name(), n.terminal(),
                            n.transitions().stream().map(e -> new FlatMachineTable.Edge(e.event(), e.target())).toList()))
                    .toList());
        }
    }
    public record ActorMachineInspection(String actor, boolean storageDeclared,
                                         List<Ast.ProtectedStateField> storage, FlatActorMachine machine) {
        public ActorMachineInspection { storage = List.copyOf(storage); }
    }
    private boolean inspectMachines;
    private boolean attachedStateAuditOnly;

    /** Explicit static audit profile; ordinary parse and all guest entry points remain closed. */
    public static Ast.Program parseAttachedStateAudit(String source) {
        List<Token> scanned = new Lexer(source).scan();
        for (Token token : scanned) {
            if (token.type() == SYMBOL_LITERAL)
                throw new IllegalArgumentException("ATTACHED_STATE_AUDIT: symbol interning is not admitted");
        }
        var parser = new Parser(ContextualIntLowering.lower(scanned));
        parser.attachedStateAuditOnly = true;
        return parser.parseProgram();
    }
    private final List<ActorMachineInspection> machineInspections = new ArrayList<>();

    /** Returns metadata only, never the temporary Program or executable authority. */
    public static List<ActorMachineInspection> inspectActorMachines(String source) {
        var parser = new Parser(new Lexer(source).scan());
        parser.inspectMachines = true;
        parser.parseProgram();
        return List.copyOf(parser.machineInspections);
    }

    /** File-local declaration indices only, not typed MIR or message authority. */
    public record NominalMachineInspection(String actor, List<String> declarations,
                                            List<Integer> declarationIds, List<Integer> parsedClassIds,
                                            FlatMachineTable table) {
        public NominalMachineInspection {
            declarations = List.copyOf(declarations);
            declarationIds = List.copyOf(declarationIds);
            parsedClassIds = List.copyOf(parsedClassIds);
        }
    }

    /**
     * Resolve the restricted payload-free event profile against declarations
     * produced by this parser, not a caller-supplied symbol table.
     * No package resolution, type-checker or Sendable proof is claimed.
     */
    public static List<NominalMachineInspection> inspectNominalMachines(String source) {
        var parser = new Parser(new Lexer(source).scan());
        parser.inspectMachines = true;
        var program = parser.parseProgram();
        if (program.namespace() != null || !program.imports().isEmpty() || !program.exports().isEmpty()
                || program.modules().size() != 1 || !program.modules().get(0).name().equals(ROOT_MODULE))
            throw new IllegalArgumentException("E_MACHINE_EVENT_TYPE: file-root declarations only");
        var seen = new java.util.HashSet<String>();
        var emptyClasses = new java.util.TreeSet<String>((x, y) -> java.util.Arrays.compareUnsigned(
                x.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                y.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        // Source-order ordinary-class indices are AST-local, not checked type IDs.
        var classIds = new java.util.HashMap<String, Integer>();
        int nextClassId = 0;
        for (var decl : program.modules().get(0).declarations()) {
            if (!(decl instanceof Ast.ClassDecl c))
                throw new IllegalArgumentException("E_MACHINE_EVENT_TYPE: class and actor declarations only");
            if (!seen.add(c.name()))
                throw new IllegalArgumentException("E_MACHINE_EVENT_TYPE: duplicate nominal declaration");
            if (c.actorKind() == Ast.ActorKind.NONE) classIds.put(c.name(), nextClassId++);
            if (c.actorKind() == Ast.ActorKind.NONE && !c.isAbstract()
                    && c.genericParameters().isEmpty() && c.parents().isEmpty() && c.interfaces().isEmpty()
                    && c.fields().isEmpty() && c.methods().isEmpty() && c.constructor() == null
                    && c.annotations().isEmpty())
                emptyClasses.add(c.name());
        }
        var declarations = List.copyOf(emptyClasses);
        var result = new ArrayList<NominalMachineInspection>();
        for (var actor : parser.machineInspections) {
            if (actor.machine() == null) continue;
            var table = actor.machine().transitionTable();
            var ids = new ArrayList<Integer>();
            var parsedIds = new ArrayList<Integer>();
            for (String event : table.events()) {
                int id = declarations.indexOf(event);
                if (id < 0)
                    throw new IllegalArgumentException("E_MACHINE_EVENT_TYPE: event must resolve to a unique empty ordinary class in this file");
                ids.add(id);
                parsedIds.add(classIds.get(event));
            }
            result.add(new NominalMachineInspection(actor.actor(), declarations, ids, parsedIds, table));
        }
        return List.copyOf(result);
    }

    private final List<Token> tokens;
    /** Dotted module names of this file. Template interpolations are parsed separately and need them. */
    private java.util.Set<String> modulePaths;
    private final Map<String, VerifiedQuantityUnit> dimensions = new HashMap<>();
    private final Map<String, VerifiedQuantityUnit> units = new HashMap<>();
    private final Set<String> canonicalUnitDimensions = new HashSet<>();
    private final Map<String, RefinedQuantity> refinementAliases = new HashMap<>();
    private final Map<String, VerifiedFunction> verifiedFunctions = new HashMap<>();
    private final Map<String, RefinedQuantity> verifiedLocals = new HashMap<>();
    private final Map<String, Set<String>> verifiedUpperBounds = new HashMap<>();
    private final Map<String, RefinedQuantity> strictMutable = new HashMap<>();
    private static final class StrictLoopExitContext {
        final Map<String, RefinedQuantity> writes;
        boolean hasBreak;
        StrictLoopExitContext(Map<String, RefinedQuantity> writes) { this.writes=Map.copyOf(writes); }
    }
    private final java.util.ArrayDeque<StrictLoopExitContext> strictLoopExits=new java.util.ArrayDeque<>();
    private final Map<String,List<QuantityTerm>> strictArrays=new HashMap<>();
    private int strictArrayCells;
    private static final String STRICT_CELL_PREFIX="__atto_strict_cell_";
    private boolean verifiedCallable;
    private final boolean singletonCheckOnly;
    /** Compiler-only static proxy requests; no runtime reflection descriptors. */
    private final java.util.Set<String> staticProxyTargets = new java.util.LinkedHashSet<>();
    private final List<StaticProxySynthesis.InterceptorRequest> staticProxyInterceptors =
            new ArrayList<>();
    // Null preserves the shipping Oreslang parser's historical behavior.
    private final AttoCallableVersion attoCallableVersion;
    /** Canonical AttoLang source rules, never guessed from a legacy filename. */
    private final boolean canonicalAttoSource;
    private final boolean attoBlankFields;
    /** Whether the statements being read end at a "fi" of an enclosing "then" or "do". */
    private boolean insideKeywordArm;
    private boolean strictStaticTemplateKeys;
    private final List<SyntaxWarning> warnings = new ArrayList<>();
    private static final java.util.Set<String> BUILTIN_OF_TYPES =
            java.util.Set.of("Map", "Array", "Tuple", "Record");
    private static final java.util.Set<String> PENDING_OF_TYPES =
            java.util.Set.of("Entry", "Pair", "List", "Vector", "Set");
    private static final java.util.Set<String> COLLECTION_OF_TYPES =
            java.util.Set.of("Map", "Array", "Tuple", "Record",
                    "Entry", "Pair", "List", "Vector", "Set");
    // Conservative module-wide lexical collision gate. A factory rewrite may
    // not capture a user class, import alias, parameter or local binding.
    // Global conservatism is deliberate until typed-HIR symbol ownership is
    // available: preserving ordinary CallExpr beats inventing guest authority.
    private final java.util.Set<String> shadowedOfTypes = new java.util.HashSet<>();
    private final Set<String> pipelineNamespaceAliases = new HashSet<>();
    private int current;
    private boolean parsingNamedLifetimeSignature;
    // Exact token index of the standalone subject's closing single bar.
    private int delimitedSubjectEnd = -1;
    private final java.util.Map<String, Ast.Pattern> storedPatterns = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, java.util.Map<String, NamedTemplate>> namedPatternEnums = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, Ast.TypeRef> storedTypeSets = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, List<Ast.Pattern>> storedPatternArrays = new java.util.LinkedHashMap<>();
    private final java.util.Set<Integer> patternNameUses = new java.util.HashSet<>();
    // Parser-private identities; never emit these markers into checked AST.
    private final java.util.Map<Ast.Pattern, List<Long>> finiteMatchers = new java.util.IdentityHashMap<>();
    // A long chain of contextual ownership prefixes must not exhaust the JVM
    // call stack before the compiler can issue a deterministic parse error.
    // This budget also covers other recursive unary and parenthesized forms.
    private static final int MAX_UNARY_NESTING = 128;
    private int unaryNesting;
    private int unaryNestingLimit = MAX_UNARY_NESTING;
    // Contextual nullary underscore spelling only in a defer registration.
    private boolean deferRegistrationExpression;
    private boolean suppressRefinementOperators;
    private boolean strictVerifiedI64;
    /** Lexical names recognized as local aggregate constructors; never runtime type factories. */
    private final java.util.ArrayDeque<java.util.Set<String>> localTypeScopes =
            new java.util.ArrayDeque<>();
    // A match guard's outer '->' delimits an arm, not a lambda that happens
    // to follow a parenthesized guard expression.
    private int matchGuardStartToken = -1;

    // Forward type signatures are compile-time-only and intentionally absent
    // from executable ASTs. The v1 contract requires an exact same-scope
    // definition; cross-file and unresolved linker stubs fail closed.
    private record ForwardType(Token.Type kind, String name, Ast.Visibility visibility,
                               List<String> generics) { }
    // Identity-bound parser provenance, not a spelling-based name allowlist.
    private final List<Ast.ConstDecl> constants = new ArrayList<>();
    /** Names of `export pub const name;`, which may stand before the constant. */
    private final java.util.Map<String, Token> exportedConstants = new java.util.LinkedHashMap<>();
    /** The module whose members are read now; null is the file. */
    private String constantHome;

    private void publishExportedConstants() {
        exportedConstants.forEach((name, at) -> {
            for (int i = 0; i < constants.size(); i++) {
                Ast.ConstDecl each = constants.get(i);
                if (each.module() != null || !each.name().equals(name)) continue;
                if (each.fileOnly()) throw error(at, "E_EXPORT: const " + name + " is internal");
                constants.set(i, new Ast.ConstDecl(null, name, each.type(), each.value(), Ast.Visibility.PUBLIC, false));
                return;
            }
            throw error(at, "E_EXPORT: this file declares no const " + name);
        });
    }

    /** {@code const int limit = 5;} after {@code define}; also with `as`, `limit: int` or no type. */
    private void parseConstant(List<Ast.Annotation> annotations, Modifiers modifiers) {
        consume(CONST, "expected const");
        validateOnlyVisibilityModifiers(modifiers, "constants");
        rejectDiscardedDeclarationAnnotations(annotations, "constants");
        if (check(MUT)) throw error(peek(), "E_GLOBAL_MUTABLE: a top-level constant cannot be `mut`");
        Ast.TypeRef type = null;
        if (!(check(IDENT) && (checkNext(COLON) || checkNext(EQUAL) || checkNext(AS)))) type = parseTypeRef();
        String name = consume(IDENT, "expected a name for the constant").lexeme();
        if (type == null && match(COLON)) type = parseTypeRef();
        if (!match(AS)) consume(EQUAL, "expected '=' or 'as' and a value for the constant");
        Ast.Expr value = parseExpression();
        consume(SEMICOLON, "expected ';' after the constant");
        constants.add(new Ast.ConstDecl(constantHome, name, type, value, modifiers.visibility,
                modifiers.visibilitySeen && modifiers.visibility == Ast.Visibility.PRIVATE));
    }

    private final java.util.Set<Ast.Decl> explicitlyPrivate =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private <T extends Ast.Decl> T recordVisibility(T declaration, Modifiers modifiers) {
        if (modifiers.visibilitySeen && modifiers.visibility == Ast.Visibility.PRIVATE)
            explicitlyPrivate.add(declaration);
        return declaration;
    }
    // Denotations are complete aliases, not implementations of forward declarations.
    private final java.util.Set<Ast.TypeAliasDecl> typeDenotations =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final List<ForwardType> rootForwards = new ArrayList<>();
    private List<ForwardType> moduleForwards;
    // The current AST represents traits using InterfaceDecl. Keep the parsed
    // source kind during forward validation, rather than permitting trait and
    // interface declarations to substitute for one another silently.
    private final java.util.IdentityHashMap<Ast.InterfaceDecl, Token.Type> interfaceKinds =
            new java.util.IdentityHashMap<>();
    /** Trait/interface name to its bodied default methods, in source order. */
    private final java.util.LinkedHashMap<String, List<Ast.MethodDecl>> traitDefaults =
            new java.util.LinkedHashMap<>();

    /**
     * Splice trait defaults into each implementing class that does not declare
     * a method of the same name and arity. A default reachable from two
     * implemented traits is ambiguous and must be overridden explicitly.
     */
    /** Root `define struct`/`define record` names usable as `Name{...}` literals. */
    private final java.util.Map<String, RootAggregate> rootAggregateShapes = new java.util.HashMap<>();
    private record RootAggregate(boolean struct, List<Ast.StructFieldSpec> fields) { }

    /**
     * Prelude two-element products. Injected only when a program uses one.
     * A file with its own type of that name keeps it; `key := value` then
     * builds the same built-in pair under a name source text cannot spell.
     */
    static final java.util.Map<String, String> PRELUDE_PRODUCTS = java.util.Map.of(
            "Pair", """
                    define class Pair<V> as
                      pub val string key;
                      pub val V value;
                      constructor(string key, V value) {
                        self.key = key;
                        self.value = value;
                      }
                    end
                    """,
            "Entry", """
                    define class Entry<K, V> as
                      pub let K key;
                      pub let V value;
                      constructor(K key, V value) {
                        self.key = key;
                        self.value = value;
                      }
                    end
                    """,
            "Error", """
                    define class Error as
                      pub let string message;
                    end
                    """);
    public static final String PAIR = "Pair";
    public static final String HIDDEN_PAIR = "$Pair";
    private java.util.Set<String> usedPreludeProducts = new java.util.LinkedHashSet<>();

    /** Root `pure fnc` / `pure routine` declarations, verified after parsing. */
    private final List<Ast.FunctionDecl> pureFunctionDecls = new ArrayList<>();

    /** Token index ranges [start, end) of lowered `define state container` bodies. */
    private final List<int[]> stateContainerRanges = new ArrayList<>();

    /**
     * `define state container X as state { fields } members end` becomes the
     * ordinary class `define class X as fields members end`. A class instance
     * is owned by one actor (classes are not Send-shared), so ownership gives
     * handle_state its exclusive/read-only access without a runtime lock.
     */
    private static List<Token> lowerStateContainers(List<Token> in, List<int[]> ranges) {
        List<Token> out = new ArrayList<>(in.size());
        int i = 0;
        while (i < in.size()) {
            Token t = in.get(i);
            boolean head = t.type() == DEFINE && i + 2 < in.size()
                    && in.get(i + 1).type() == IDENT && in.get(i + 1).lexeme().equals("state")
                    && in.get(i + 2).type() == IDENT && in.get(i + 2).lexeme().equals("container");
            if (head && !canonicalStateContainerAt(in, i)) head = false;
            if (!head) {
                out.add(t);
                i++;
                continue;
            }
            out.add(t);
            Token stateWord = in.get(i + 1);
            out.add(new Token(CLASS, "class", stateWord.line(), stateWord.column()));
            i += 3;
            int start = out.size();
            while (i < in.size() && in.get(i).type() != AS) out.add(in.get(i++));
            if (i < in.size()) out.add(in.get(i++)); // as
            if (i + 1 < in.size() && in.get(i).type() == IDENT && in.get(i).lexeme().equals("state")
                    && in.get(i + 1).type() == LBRACE) {
                i += 2;
                int depth = 1;
                while (i < in.size()) {
                    Token field = in.get(i++);
                    if (field.type() == LBRACE) depth++;
                    if (field.type() == RBRACE && --depth == 0) break;
                    out.add(field);
                }
            }
            // The container runs through its own top-level `end` (column 1).
            while (i < in.size()) {
                Token member = in.get(i++);
                out.add(member);
                if (member.type() == END && member.column() == 1) break;
            }
            ranges.add(new int[] {start, out.size()});
        }
        return out;
    }

    /**
     * The canonical container surface has brace-bodied methods (`pub m(): T { }`)
     * and no protected `-> T :: ... end` bodies. Containers in the protected
     * MIR surface, or with state only, keep the existing fail-closed
     * StateContainerDecl path.
     */
    private static boolean canonicalStateContainerAt(List<Token> in, int defineIndex) {
        boolean braceMethod = false;
        int depth = 0;
        for (int i = defineIndex + 3; i < in.size(); i++) {
            Token t = in.get(i);
            if (t.type() == DOUBLE_COLON) return false;
            if (t.type() == LBRACE) {
                if (depth == 1 && i > 0 && in.get(i - 1).type() != IDENT) braceMethod = true;
                depth++;
            } else if (t.type() == RBRACE) {
                depth--;
            } else if (t.type() == END && t.column() == 1) {
                return braceMethod;
            } else if (t.type() == EOF) {
                return false;
            }
            if (depth == 0 && t.type() == RPAREN && i + 1 < in.size()
                    && (in.get(i + 1).type() == COLON || in.get(i + 1).type() == LBRACE)) {
                braceMethod = true;
            }
        }
        return false;
    }

    private boolean insideStateContainer() {
        for (int[] range : stateContainerRanges) {
            if (current >= range[0] && current < range[1]) return true;
        }
        return false;
    }

    /** Lambda parameter name currently standing for `self` inside handle_state. */
    private String handleStateAlias;

    /**
     * `handle_state(critical|critical-read|critical-write |s| -> body)` inside
     * a state container: the body runs in place with `s` meaning `self`.
     * Returns a BlockStmt for a braced body (statement position) or the
     * expression for an expression body.
     */
    private Object parseHandleState(boolean statementPosition) {
        Token start = advance(); // handle_state
        consume(LPAREN, "expected '(' after handle_state");
        if (!matchContextualIdentifier("critical")) {
            throw error(peek(), "handle_state requires critical, critical-read or critical-write");
        }
        boolean readOnly = false;
        if (check(MINUS) && checkNext(IDENT)) {
            advance();
            String mode = advance().lexeme();
            if (!mode.equals("read") && !mode.equals("write")) {
                throw error(previous(), "unknown handle_state mode critical-" + mode);
            }
            readOnly = mode.equals("read");
        }
        consume(PIPE, "expected '|' before handle_state parameter");
        String alias = consume(IDENT, "expected handle_state parameter name").lexeme();
        consume(PIPE, "expected '|' after handle_state parameter");
        consume(ARROW, "expected '->' in handle_state callback");
        String previousAlias = handleStateAlias;
        handleStateAlias = alias;
        try {
            if (check(LBRACE)) {
                if (!statementPosition) {
                    throw error(peek(), "a braced handle_state body is a statement; use an expression body to yield a value");
                }
                List<Ast.Stmt> body = parseBlock();
                if (readOnly && body.stream().anyMatch(stmt -> stmt instanceof Ast.ExprStmt e
                        && e.expression() instanceof Ast.AssignExpr)) {
                    throw error(start, "critical-read handle_state cannot assign state");
                }
                consume(RPAREN, "expected ')' after handle_state callback");
                return new Ast.BlockStmt(body);
            }
            Ast.Expr value = parseExpression();
            if (readOnly && value instanceof Ast.AssignExpr) {
                throw error(start, "critical-read handle_state cannot assign state");
            }
            consume(RPAREN, "expected ')' after handle_state callback");
            return value;
        } finally {
            handleStateAlias = previousAlias;
        }
    }

    /**
     * The method being parsed declares {@code using state.read/write}. Its
     * guards run on the leased state region (SealedScalarState); without the
     * clause a guard is lowered in place by SealedActorState.
     */
    private boolean declaresStateAuthority;
    private boolean serialScalarActor;
    private SerialValueGuard serialGuard;

    /** Plain fields of the actor being parsed. With them, {@code using} only limits the guards of its hook. */
    private List<Ast.FieldDecl> plainActorFields = List.of();
    /** Guard kinds the method being parsed declares over plain fields, or null without a declaration. */
    private java.util.Set<String> declaredGuards;
    private String guardedMethod;

    /** Whether `(critical-read|critical-write |s| ->` starts at {@code open}. */
    private boolean actorGuardAt(int open) {
        if (open + 7 >= tokens.size() || tokens.get(open).type() != LPAREN
                || tokens.get(open - 1).type() != IDENT
                || !tokens.get(open - 1).lexeme().equals("handle_state")) return false;
        Token.Type[] shape = {IDENT, MINUS, IDENT, PIPE, IDENT, PIPE, ARROW};
        for (int i = 0; i < shape.length; i++) {
            if (tokens.get(open + 1 + i).type() != shape[i]) return false;
        }
        String mode = tokens.get(open + 3).lexeme();
        return tokens.get(open + 1).lexeme().equals("critical") && (mode.equals("read") || mode.equals("write"));
    }

    /** Whether a guard of the actor being parsed has a loop or a {@code let} local. */
    private boolean guardsNeedFields() {
        for (int at = current; at < tokens.size() && tokens.get(at).type() != ACTOR; at++) {
            if (!actorGuardAt(at)) continue;
            int depth = 0;
            do {
                switch (tokens.get(at).type()) {
                    case LPAREN -> depth++;
                    case RPAREN -> depth--;
                    case FOR, WHILE, LOOP, LET -> { return true; }
                    default -> { }
                }
            } while (depth > 0 && ++at < tokens.size());
        }
        return false;
    }

    private boolean guardWrites(int open) {
        return tokens.get(open + 3).lexeme().equals("write");
    }

    /**
     * One `self.handle_state(...)` guard, from its '('. The body is checked and
     * rewritten by {@link dev.oreslang.ast.SealedActorState}; the actor's sealed
     * schema stays separate metadata until TypeChecker admits it.
     */
    private Object parseActorGuard(boolean statementPosition) {
        Token open = peek();
        boolean writes = guardWrites(current);
        String mode = writes ? "write" : "read";
        if (declaredGuards != null && !declaredGuards.contains(mode)) {
            throw error(open, "E_STATE_EFFECT: " + guardedMethod + " uses critical-" + mode
                    + " and must declare 'using state." + mode + "'");
        }
        String binder = tokens.get(current + 5).lexeme();
        current += 8;
        dev.oreslang.ast.SealedActorState.Guard guard = new dev.oreslang.ast.SealedActorState.Guard(binder, writes);
        try {
            if (!statementPosition) {
                if (writes && !check(LBRACE)) {
                    throw error(open, "ACTOR_STATE_GUARD: only critical-read |" + binder
                            + "| -> expression, or a block that ends with return, yields a value");
                }
                Ast.Expr value = check(LBRACE) ? guard.valueBlock(parseBlock()) : guard.value(parseExpression());
                consume(RPAREN, "expected ')' after handle_state callback");
                return value;
            }
            List<Ast.Stmt> body = check(LBRACE) ? parseBlock() : List.of(expressionStatement(parseExpression()));
            consume(RPAREN, "expected ')' after handle_state callback");
            return guard.statement(body);
        } catch (IllegalArgumentException refused) {
            if (!refused.getMessage().startsWith("ACTOR_STATE_GUARD")) throw refused;
            throw error(open, refused.getMessage());
        }
    }

    /** Declared `external fnc` symbols and every direct `name(...)` call site. */
    private final java.util.LinkedHashMap<String, Token> externalFunctions = new java.util.LinkedHashMap<>();
    private final List<java.util.Map.Entry<String, Token>> directCallSites = new ArrayList<>();

    private final java.util.Set<String> importedNames = new java.util.HashSet<>();

    /** Out-of-line `mtd (self: Owner)` methods by owner class, in source order. */
    private final java.util.LinkedHashMap<String, List<OutsideMethod>> outOfLineMethods =
            new java.util.LinkedHashMap<>();
    /** The same for the module that is being read, or null outside a module. */
    private List<OutsideMethod> moduleOutsideMethods;
    private int moduleStart;
    private final java.util.LinkedHashMap<String, Token> outOfLineHeads = new java.util.LinkedHashMap<>();
    private final java.util.Set<String> attachedOutOfLineOwners = new java.util.HashSet<>();

    private final java.util.Set<String> declaredSymbols = new java.util.HashSet<>();

    /**
     * {@code declare actor Name;} announces an actor that the same module
     * defines. The definition completes it, so only the definition is kept. A
     * header with a contract list, or a second header, stays and is refused later.
     */
    private static Ast.ModuleDecl completeForwardActors(Ast.ModuleDecl module) {
        java.util.Map<String, Ast.ClassDecl> defined = new java.util.HashMap<>();
        for (Ast.Decl declaration : module.declarations()) {
            if (declaration instanceof Ast.ClassDecl actor && actor.actorKind() != Ast.ActorKind.NONE) {
                defined.put(actor.name(), actor);
            }
        }
        List<Ast.Decl> declarations = new ArrayList<>();
        for (Ast.Decl declaration : module.declarations()) {
            if (declaration instanceof Ast.StandaloneActorDecl forward && forward.receiverName() == null
                    && forward.implementedContracts().isEmpty()) {
                Ast.ClassDecl definition = defined.remove(forward.name());
                if (definition != null) {
                    if (definition.visibility() != forward.visibility()) {
                        throw new IllegalArgumentException(
                                "forward actor '" + forward.name() + "' has a visibility mismatch with its definition");
                    }
                    continue;
                }
            }
            declarations.add(declaration);
        }
        return declarations.size() == module.declarations().size() ? module
                : new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(), declarations, module.visibility());
    }

    /** Entry points and intrinsics with admission rules of their own in an actor body. */
    private static final java.util.Set<String> RESERVED_ACTOR_METHODS = java.util.Set.of(
            "receive", "on_start", "tear_down", "handle_state", "handle_state_ro", "handle_state_w",
            "state_ro", "state_w", "on_panic", "on_throw", "on_throws", "on_raise", "on_recover");

    /**
     * A method written outside its class or actor. {@code typeParameters} are those of the
     * receiver, such as {@code T} in {@code mtd (Box<T> self)}, or null when they are not checked.
     */
    private record OutsideMethod(String owner, List<String> typeParameters, Ast.MethodDecl method, Token head) { }

    /** Adds the methods to those of the class. */
    private static void attach(List<OutsideMethod> outOfLine, Ast.ClassDecl klass, List<Ast.MethodDecl> methods) {
        for (OutsideMethod outside : outOfLine) {
            Ast.MethodDecl attached = outside.method();
            if (outside.typeParameters() != null && !outside.typeParameters().equals(klass.genericParameters())) {
                throw new IllegalArgumentException("E_GENERIC: the receiver of '" + attached.name()
                        + "' must repeat the type parameters of class " + klass.name());
            }
            if (klass.actorKind() != Ast.ActorKind.NONE && RESERVED_ACTOR_METHODS.contains(attached.name())) {
                throw new IllegalArgumentException("actor method '" + attached.name()
                        + "' is reserved and must be declared inside actor " + klass.name());
            }
            boolean duplicate = methods.stream().anyMatch(own ->
                    own.name().equals(attached.name())
                            && own.parameters().size() == attached.parameters().size());
            if (duplicate) {
                throw new IllegalArgumentException("out-of-line method '" + attached.name()
                        + "' duplicates a method already declared in class " + klass.name());
            }
            methods.add(attached);
        }
    }

    /** Adds the methods that a module writes outside its classes. */
    private Ast.ModuleDecl withOutsideMethods(Ast.ModuleDecl module, List<OutsideMethod> outside) {
        List<Ast.Decl> declarations = new ArrayList<>(module.declarations());
        for (OutsideMethod each : outside) {
            int at = 0;
            while (at < declarations.size() && !(declarations.get(at) instanceof Ast.ClassDecl klass
                    && klass.name().equals(each.owner()))) at++;
            if (at == declarations.size()) {
                throw error(each.head(), "out-of-line method receiver '" + each.owner()
                        + "' does not name a class declared in module " + module.name());
            }
            Ast.ClassDecl klass = (Ast.ClassDecl) declarations.get(at);
            List<Ast.MethodDecl> methods = new ArrayList<>(klass.methods());
            attach(List.of(each), klass, methods);
            declarations.set(at, withMethods(klass, methods));
        }
        return new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(), declarations, module.visibility());
    }

    private static Ast.ClassDecl withMethods(Ast.ClassDecl klass, List<Ast.MethodDecl> methods) {
        return new Ast.ClassDecl(klass.name(), klass.visibility(), klass.isAbstract(),
                klass.actorKind(), klass.genericParameters(), klass.parents(), klass.interfaces(),
                klass.fields(), klass.constructor(), methods, klass.actorConcurrency(),
                klass.sealedStateFields(), klass.annotations(), klass.actorMessageContract(),
                klass.migrations());
    }

    private Ast.ModuleDecl applyTraitDefaults(Ast.ModuleDecl module) {
        List<Ast.Decl> declarations = new ArrayList<>(module.declarations().size());
        boolean changed = false;
        for (Ast.Decl declaration : module.declarations()) {
            List<OutsideMethod> outOfLine = declaration instanceof Ast.ClassDecl owner
                    ? outOfLineMethods.getOrDefault(owner.name(), List.of()) : List.of();
            if (!(declaration instanceof Ast.ClassDecl klass)
                    || (klass.interfaces().isEmpty() && outOfLine.isEmpty())) {
                declarations.add(declaration);
                continue;
            }
            List<Ast.MethodDecl> methods = new ArrayList<>(klass.methods());
            attach(outOfLine, klass, methods);
            if (!outOfLine.isEmpty()) attachedOutOfLineOwners.add(klass.name());
            java.util.Map<String, String> inheritedFrom = new java.util.HashMap<>();
            for (Ast.TypeRef implemented : klass.interfaces()) {
                for (Ast.MethodDecl fallback : traitDefaults.getOrDefault(implemented.name(), List.of())) {
                    String key = fallback.name() + "/" + fallback.parameters().size();
                    boolean declared = klass.methods().stream().anyMatch(own ->
                            own.name().equals(fallback.name())
                                    && own.parameters().size() == fallback.parameters().size());
                    if (declared) continue;
                    String previousOwner = inheritedFrom.putIfAbsent(key, implemented.name());
                    if (previousOwner != null) {
                        throw new IllegalArgumentException("class " + klass.name()
                                + " inherits conflicting defaults for '" + fallback.name() + "' from "
                                + previousOwner + " and " + implemented.name() + "; override it explicitly");
                    }
                    methods.add(fallback);
                }
            }
            if (methods.size() == klass.methods().size()) {
                declarations.add(declaration);
                continue;
            }
            changed = true;
            declarations.add(withMethods(klass, methods));
        }
        return changed
                ? new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(), declarations, module.visibility())
                : module;
    }

    public Parser(List<Token> tokens) {
        this(tokens, null, false, false);
    }

    private Parser(List<Token> tokens, AttoCallableVersion version) {
        this(tokens, version, true, false);
    }

    private Parser(List<Token> tokens, boolean singletonCheckOnly) {
        this(tokens, null, false, singletonCheckOnly);
    }

    private Parser(List<Token> tokens, AttoCallableVersion version, boolean canonicalAttoSource,
                   boolean singletonCheckOnly) {
        this(tokens, version, canonicalAttoSource, singletonCheckOnly, canonicalAttoSource);
    }

    private Parser(List<Token> tokens, AttoCallableVersion version, boolean canonicalAttoSource,
                   boolean singletonCheckOnly, boolean attoBlankFields) {
        this.attoBlankFields = attoBlankFields;
        this.singletonCheckOnly = singletonCheckOnly;
        this.attoCallableVersion = version;
        this.canonicalAttoSource = canonicalAttoSource;
        DottedModuleNames.Joined joined = DottedModuleNames.join(tokens);
        this.modulePaths = joined.paths();
        this.tokens = new ArrayList<>(lowerStateContainers(joined.tokens(), stateContainerRanges)); // see renameReceiver
        // A public parser must not trust an externally supplied Token stream to
        // have come from Lexer. In particular, a synthesized IDENT("unsafe")
        // must not bypass the same G0 admission gate as ordinary source text.
        // Literal strings, template text and #unsafe symbols are data, not
        // executable identifier tokens.
        for (Token token : this.tokens) {
            if (token.type() == IDENT && token.lexeme().startsWith(TUPLE_PIPE_PATTERN_ROOT))
                throw error(token, "compiler-owned tuple pattern root");
            if (token.type() == UNSAFE ||
                    (token.type() == IDENT && "unsafe".equals(token.lexeme()))) {
                throw error(token, "unsafe is reserved until checked unsafe effects and backend lowering exist");
            }
        }
        // Read only lexer-produced token kinds, never source substrings.
        // This scans declarations forward so a later nominal Tuple does not
        // retroactively become an unowned compiler Tuple.of constructor.
        for (int i = 0; i < this.tokens.size(); i++) {
            Token token = this.tokens.get(i);
            if (token.type() != IDENT || !COLLECTION_OF_TYPES.contains(token.lexeme())) continue;
            Token.Type prior = i == 0 ? EOF : this.tokens.get(i - 1).type();
            Token.Type next = i + 1 == this.tokens.size()
                    ? EOF : this.tokens.get(i + 1).type();
            boolean nominal = prior == CLASS || prior == STRUCT || prior == MODULE
                    || prior == TYPE || prior == TYPES || prior == ACTOR
                    || prior == ISOACTOR || prior == CONTRACT
                    || prior == INTERFACE || prior == TRAIT || prior == ENUM
                    || prior == IDENT && i > 1 && this.tokens.get(i - 2).type() == DEFINE
                            && this.tokens.get(i - 1).lexeme().equals("record");
            boolean importAlias = prior == AS && next == FROM;
            boolean callableName = (prior == FNC || prior == ROUTINE)
                    && next == LPAREN;
            boolean bindingName = (next == EQUAL || next == COLON)
                    && (prior == VAL || prior == CONST || prior == LET
                        || prior == MUT || prior == IDENT);
            boolean formalName = (next == COMMA || next == RPAREN
                    || next == PIPE) && (prior == IDENT || prior == PIPE);
            // Only *declaration* type parameters shadow canonical factories.
            // A type reference such as Result<Map> or Map<string, Tuple> is
            // NOT a declaration of Map/Tuple; scanning '<Foo>' substrings
            // without tracking the declaration owner incorrectly suppresses
            // compiler-owned .of calls elsewhere in the compilation unit.
            boolean genericFormalCandidate = isDeclarationGenericParameter(i);
            boolean forBindingName = next == OF
                    && (prior == CONST || prior == LET || prior == VAL);
            boolean contextualTypeAlias = prior == IDENT
                    && this.tokens.get(i - 1).lexeme().equals("alias")
                    && i > 1 && this.tokens.get(i - 2).type() == TYPE;
            if (nominal || importAlias || callableName || bindingName
                    || formalName || genericFormalCandidate || forBindingName
                    || contextualTypeAlias) {
                shadowedOfTypes.add(token.lexeme());
            }
        }
    }

    /**
     * Distinguish a declaration's generic *formal* from an applied type
     * argument. This remains a conservative lexical safeguard, not final
     * symbol resolution. Only recognizable declaration heads may hide the
     * intrinsic owner; unrelated uses of '<Map>' or '<Tuple>' must not.
     */
    private boolean isDeclarationGenericParameter(int tokenIndex) {
        // Only a formal identifier immediately after '<' or a parameter
        // separator can declare/shadow a compiler-owned factory name.
        // A default type reference in 'fnc build<T = Tuple>()' is a use,
        // not a declaration of Tuple; nested defaults behave likewise.
        if (tokenIndex == 0) return false;
        Token.Type preceding = tokens.get(tokenIndex - 1).type();
        if (preceding != LT && preceding != COMMA) return false;
        int depth = 0;
        int opening = -1;
        for (int j = tokenIndex - 1; j >= 0; j--) {
            Token.Type t = tokens.get(j).type();
            if (t == GT) {
                depth++;
            } else if (t == LT) {
                if (depth == 0) {
                    opening = j;
                    break;
                }
                depth--;
            } else if (depth == 0 && (t == SEMICOLON || t == LBRACE
                    || t == RBRACE || t == LPAREN || t == RPAREN)) {
                return false;
            }
        }
        if (opening < 2 || tokens.get(opening - 1).type() != IDENT) return false;
        Token.Type head = tokens.get(opening - 2).type();
        return head == FNC || head == ROUTINE || head == CLASS
                || head == STRUCT || head == ACTOR || head == ISOACTOR
                || head == INTERFACE || head == TRAIT || head == MODULE
                || head == TYPE || head == TYPES || head == CONTRACT;
    }

    public static Ast.Program parse(String source) {
        return parseSourceUnit(source, "");
    }

    /** Keep the ordinary grammar while preserving blank-field semantics
     * for a named .atto unit. Legacy and unversioned inputs are unchanged. */
    public static Ast.Program parseSourceUnit(String source, String unitId) {
        var scanned = ContextualIntLowering.lower(
                ClosedStructLowering.lower(ReactiveSignalLowering.scan(
                        dev.oreslang.compiler.EventSourcedActorSourceV1.callers(source))));
        return new Parser(scanned, null, false, false, unitId.endsWith(".atto")).parseProgram();
    }

    /** Explicit draft v1/v2 source grammar. This is a real parser entrypoint,
     * not a completed package-edition/Truffle guest integration. Unsupported
     * compound/effectful comma body shapes fail before AST emission. */
    public static Ast.Program parseVersionedAtto(String source, int version) {
        if (version != 1 && version != 2)
            throw new IllegalArgumentException("E_LANGUAGE_VERSION: expected 1 or 2");
        return new Parser(new Lexer(source).scan(),
                version == 1 ? AttoCallableVersion.V1 : AttoCallableVersion.V2)
                .parseProgram();
    }

    /**
     * Narrow compiler-only query parser for the first closed-world AOT
     * reflection metadata bootstrap. This reuses the production expression
     * parser but does NOT admit a guest runtime type_of<T>() intrinsic.
     *
     * The caller must independently bind the returned nominal TypeRef against
     * a fully typechecked source program and a verified package identity.
     */
    public static Ast.TypeRef parseStaticTypeOfQueryV1(String sourceExpression) {
        if (sourceExpression == null || sourceExpression.isBlank()
                || sourceExpression.length() > 512) {
            throw new IllegalArgumentException("bounded type_of<T>() query required");
        }
        Parser parser = new Parser(new Lexer(sourceExpression).scan());
        Ast.Expr expression = parser.parseExpression();
        parser.consume(EOF, "expected end of static type_of query");
        if (!(expression instanceof Ast.CallExpr call)
                || call.origin() != Ast.CallOrigin.DIRECT
                || !(call.callee() instanceof Ast.NameExpr callee)
                || !callee.name().equals("type_of")
                || !call.typeArgumentsPresent()
                || call.typeArguments().size() != 1
                || !call.arguments().isEmpty()) {
            throw new IllegalArgumentException(
                    "static reflection query must be exactly type_of<Nominal>()");
        }
        Ast.TypeRef nominal = call.typeArguments().getFirst();
        if (nominal.inferArguments() || !nominal.arguments().isEmpty()
                || !nominal.name().matches("[A-Za-z_][A-Za-z0-9_]*")
                || nominal.name().startsWith("_")) {
            throw new IllegalArgumentException(
                    "static reflection v1 requires one closed public nominal type");
        }
        return nominal;
    }

    /**
     * TEST/CHECK ONLY: parse singleton ASTs without making them executable.
     * The normal parser and runtime entry points continue to fail closed.
     */
    public static Ast.Program parseSingletonsCheckOnly(String source) {
        // The normal parser interns Symbol process literals while building the
        // AST. A subsequently rejected check-only singleton must not consume
        // permanent domain Symbol capacity. Scan all tokens before parsing.
        List<Token> scanned = new Lexer(source).scan();
        for (Token token : scanned) {
            if (token.type() == SYMBOL_LITERAL) {
                throw new IllegalArgumentException(
                        "ORES-SINGLETON-CHECKONLY: Symbol literals cannot be "
                                + "interned during singleton check-only admission at "
                                + token.line() + ":" + token.column());
            }
        }
        return new Parser(scanned, true).parseProgram();
    }

    /**
     * Explicit opt-in strict AttoLang v1 syntax admission. This is not inferred
     * from the filename: existing .ores and .atto legacy callers remain intact.
     * Fail before AST lowering on C-style equality or opaque template payloads,
     * which would otherwise be reparsed outside the selected source profile.
     */
    private static boolean isBoundedCaughtRethrow(List<Token> tokens, int at) {
        // catch (e) { if e is type ArithmeticOverflowError { return [ - ] N ; }
        // else { throw e ; } }
        for (int signed = 0; signed <= 1; signed++) {
            int start = at - 17 - signed;
            if (start < 0 || at + 4 >= tokens.size()) continue;
            Token binder = tokens.get(start + 2);
            if (binder.type() != IDENT) continue;
            String name = binder.lexeme();
            String[] prefix = {"catch", "(", name, ")", "{", "if", name,
                    "is", "type", "ArithmeticOverflowError", "{", "return"};
            boolean matches = true;
            for (int j = 0; j < prefix.length; j++) {
                if (!tokens.get(start + j).lexeme().equals(prefix[j])) matches = false;
            }
            int n = start + prefix.length;
            if (signed == 1 && !tokens.get(n++).lexeme().equals("-")) matches = false;
            if (!tokens.get(n++).lexeme().matches("[0-9]+")) matches = false;
            String[] suffix = {";", "}", "else", "{", "throw", name, ";", "}", "}"};
            if (n + 4 != at) continue;
            for (int j = 0; j < suffix.length; j++) {
                if (!tokens.get(n + j).lexeme().equals(suffix[j])) matches = false;
            }
            if (matches) return true;
        }
        return false;
    }

    /** Opt-in scalar front end. Ordinary type and ownership checks still follow. */
    public static Ast.Program parsePureConditionals(String source) {
        return parseVerifiedConditionals(source).program();
    }

    public record VerifiedConditionals(Ast.Program program, java.util.Set<String> pureNames) {
        public VerifiedConditionals { pureNames = java.util.Set.copyOf(pureNames); }
    }

    public static VerifiedConditionals parseVerifiedConditionals(String source) {
        return parseStrictAtto(source, true, false);
    }

    public static Ast.Program parseStrictAtto(String source) {
        return parseStrictAtto(source, false, false).program();
    }

    /** As {@link #parseStrictAtto(String)}, and keeps {@code trap!} for an offline lowerer that checks each one. */
    public static Ast.Program parseStrictAttoForStaticAot(String source) {
        return parseStrictAtto(source, false, false, true).program();
    }

    private final List<Ast.Expr> strictValues = new ArrayList<>();
    private boolean pureConditionals;

    private static VerifiedConditionals parseStrictAtto(String source, boolean pureConditionals, boolean listProfile) {
        return parseStrictAtto(source, pureConditionals, listProfile, false);
    }

    private static VerifiedConditionals parseStrictAtto(String source, boolean pureConditionals, boolean listProfile,
                                                        boolean staticAot) {
        List<Token> scanned = pureConditionals || listProfile ? new Lexer(source).scan()
                : ReactiveSignalLowering.scan(source);
        for (int i = 0; i < scanned.size(); i++) {
            Token token = scanned.get(i);
            // Admit only the exact terminal overflow catch mismatch rethrow.
            // The type checker independently validates the resulting catch AST.
            if (token.type() == TRAP && !staticAot || token.type() == THROW && !isBoundedCaughtRethrow(scanned, i)) {
                throw new IllegalArgumentException("ATTO_STRICT_TYPED_TRAP_UNSUPPORTED at "
                        + token.line() + ":" + token.column()
                        + ": source trap/throw requires checked Error identity and ordinary throw lowering");
            }
        }
        if (!pureConditionals && !listProfile) scanned = ClosedStructLowering.lower(scanned);
        Parser parser = new Parser(scanned, null, true, false);
        parser.strictStaticTemplateKeys = true;
        parser.pureConditionals = pureConditionals;
        parser.listProfile = listProfile;
        Ast.Program program = parser.parseProgram();
        if (pureConditionals) ConditionalPurity.check(program, parser.pureFunctionDecls);
        else ConditionalPurity.checkStrict(program, parser.pureFunctionDecls, parser.strictValues);
        var verified = new java.util.HashSet<String>();
        for (var fn : parser.pureFunctionDecls) verified.add(fn.name());
        return new VerifiedConditionals(program, verified);
    }


    static Ast.Expr parseInterpolatedExpression(String source) {
        return parseInterpolatedExpression(source, null, java.util.Set.of(), java.util.Map.of());
    }

    /**
     * Parse one entire interpolation as an expression, never a statement.
     * Nested cpu/gpu domains cannot bypass the compilation-unit preflight.
     * {@code receiver} is the enclosing method's name for its receiver, or null for {@code self}.
     */
    private static Ast.Expr parseInterpolatedExpression(
            String source, String receiver, java.util.Set<String> modulePaths,
            java.util.Map<String, String> moduleEnums) {
        Parser parser = new Parser(DottedModuleNames.joinInterpolation(new Lexer(source).scan(), modulePaths));
        parser.modulePaths = modulePaths; // for a template inside this interpolation
        parser.moduleEnums = moduleEnums;
        nameModuleEnums(parser.tokens, moduleEnums);
        if (receiver != null) parser.renameReceiver(receiver);
        for (Token token : parser.tokens) {
            if (token.type() == UNSAFE) {
                throw parser.error(token, "unsafe is reserved until checked unsafe effects and backend lowering exist");
            }
            if (token.type() == GPU || token.type() == CPU || token.type() == QUANTUM) {
                throw parser.error(token, "execution domain requires checked backend lowering");
            }
        }
        Ast.Expr result = parser.parseExpression();
        parser.consume(EOF, "expected end of template interpolation expression");
        if (receiver != null) parser.rejectSelfInRenamedMethod(0);
        return result;
    }

    /**
     * Trusted GPU declaration AST admission. The existing full-source
     * parse(String) entry point intentionally rejects accelerator execution;
     * callers must opt into this compile-only effect domain explicitly.
     */
    /**
     * Typed source-level ActorStream admission shared with LLVM.
     * This is a restricted compile-only host execution plan; arbitrary
     * guest actor methods and hardware dispatch are NOT enabled here.
     */
    public static dev.oreslang.runtime.accel.PipelineSourceLowering.Plan
    parseTrustedPipelineSource(String source,
            dev.oreslang.runtime.DataOrientedLayout.Plan layout,
            dev.oreslang.runtime.accel.DopKernelIR.GpuTarget target) {
        return dev.oreslang.runtime.accel.PipelineSourceLowering
                .compile(source, layout, target);
    }

    public static Ast.GpuF32Decl parseTrustedGpuDeclaration(
            String source, dev.oreslang.runtime.DataOrientedLayout.Plan layout) {
        var result = dev.oreslang.runtime.accel.AcceleratorSourceLowering.compileGpu(source, layout);
        var kernel = result.kernel();
        return new Ast.GpuF32Decl(result.name(), result.parameter(),
                Ast.GpuF32Op.valueOf(kernel.operation().name()),
                kernel.scale(), kernel.bias());
    }

    /** Strict compile-only source -> immutable quantum AST. Never submits work. */
    public static Ast.QuantumCircuitDecl parseTrustedQuantumDeclaration(String source) {
        var result = dev.oreslang.runtime.accel.AcceleratorSourceLowering.compileQuantum(source);
        var circuit = result.circuit();
        java.util.List<Ast.QuantumGate> gates = new java.util.ArrayList<>();
        for (var gate : circuit.gates()) {
            gates.add(new Ast.QuantumGate(
                    Ast.QuantumGateKind.valueOf(gate.op().name()),
                    gate.target(), gate.control(), gate.classicalBit()));
        }
        return new Ast.QuantumCircuitDecl(result.name(), circuit.qubits(),
                circuit.classicalBits(), gates);
    }

    public static ParseResult parseWithWarnings(String source) {
        Parser parser = new Parser(ClosedStructLowering.lower(new Lexer(source).scan()));
        Ast.Program program = parser.parseProgram();
        return new ParseResult(program, parser.warnings);
    }

    /** Explicit strict source admission, with no ordinary-parser fallback. */
    public static Ast.Program parseVerifiedStrictI64(String source) {
        Parser parser = new Parser(new Lexer(source).scan());
        parser.strictVerifiedI64 = true;
        return parser.parseProgram();
    }

    public Ast.Program parseProgram() {
        // State-indexed actor protocols are parsed to bounded metadata, but no
        // guest code path may erase their unary/stream cardinality or claim
        // unverified runtime-issued affine authority.
        if (ActorProtocolTypestateV1.containsProtocol(tokens)) {
            ActorProtocolTypestateV1.Catalog protocol =
                    UnarySessionPreflight.declarations(tokens);
            if (ProtocolSessions.admits(protocol)) {
                Parser clients = new Parser(ProtocolSessions.expand(protocol, tokens),
                        attoCallableVersion, canonicalAttoSource, false, attoBlankFields);
                Ast.Program parsed = clients.parseProgram();
                warnings.addAll(clients.warnings);
                return ProtocolSessions.lower(protocol, parsed);
            }
            List<Token> withoutProtocol =
                    ActorProtocolTypestateV1.withoutProtocolPrelude(tokens);
            UnarySessionPreflight.check(protocol, withoutProtocol);
            // Use the REAL Parser and source-local nominal class/interface AST;
            // never manufacture reply modes from user-supplied string maps.
            Ast.Program nominalAst = new Parser(withoutProtocol,
                    attoCallableVersion, canonicalAttoSource, false, attoBlankFields).parseProgram();
            ActorProtocolNominalResolverV1.resolve(protocol, nominalAst);
            // The declaration proof is not a runtime-owned affine handle,
            // a stream continuation, or a validated guest backend.
            throw new IllegalArgumentException("E_UNSUPPORTED_PROTOCOL_LOWERING: "
                    + "source-local nominal response modes verified, but affine "
                    + "ownership, generation-fenced stream replies and guest AOT "
                    + "lowering are not implemented");
        }
        // CPU/GPU Task v2 has a real source AST. Keep unsupported synchronous
        // execution regions and quantum fail-closed, but allow canonical task
        // forms (plus legacy nb aliases) to reach typed lowering. GPU task is
        // deliberately rejected later until a physical device provider exists.
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.type() == UNSAFE) {
                throw error(token, "unsafe is reserved until checked unsafe effects and backend lowering exist");
            }
            if (token.type() == QUANTUM) {
                throw error(token, "execution domain 'quantum' requires explicit backend lowering; no implicit CPU fallback");
            }
            // GPU actor heads are declarations, NOT CPU-executable GPU
            // expressions. Preserve a distinct, non-executable protected AST
            // so no ordinary actor lowering can erase the GPU execution domain.
            boolean gpuActorHead = token.type() == GPU
                    && i + 1 < tokens.size()
                    && tokens.get(i + 1).type() == ACTOR;
            if (token.type() == CPU || token.type() == GPU) {
                boolean canonicalTask =
                        i + 2 < tokens.size()
                                && tokens.get(i + 1).type() == IDENT
                                && tokens.get(i + 1).lexeme().equals("task")
                                && tokens.get(i + 2).type() == LBRACE;
                boolean legacyNbTask =
                        i > 0 && tokens.get(i - 1).type() == NB
                                && i + 1 < tokens.size()
                                && tokens.get(i + 1).type() == LBRACE;
                if (!canonicalTask && !legacyNbTask && !gpuActorHead) {
                    throw error(token, "synchronous execution domain '" + token.lexeme()
                            + "' { ... } is reserved but not production-lowered yet;"
                            + " use '" + token.lexeme() + " task { ... }' for asynchronous work;"
                            + " no implicit CPU fallback");
                }
            }
        }
        // Atto's canonical first-line header is "use namespace foo;".
        // "use" is intentionally contextual (IDENT), not a new global keyword.
        // Preserve the older "namespace foo;" header with identical AST identity.
        String namespace = null;
        boolean useNamespaceHeader = isContextualIdentifier("use");
        boolean derivedNamespace = false;
        if (useNamespaceHeader) {
            advance();
            derivedNamespace = match(DEFAULT);
            consume(NAMESPACE, "expected 'namespace' after file-root 'use'");
        }
        if (derivedNamespace) {
            // `use default namespace;` / `use default namespace(n);` derives
            // the namespace from the last n folders of the package-relative
            // source path. The parser has no path, so it records the depth and
            // the compiler resolves it (DERIVED_NAMESPACE_PREFIX + n).
            int depth = 1;
            if (match(LPAREN)) {
                Token count = consume(INT, "expected a namespace folder depth from 1 to 32");
                try {
                    depth = Integer.parseInt(count.lexeme());
                } catch (NumberFormatException invalid) {
                    throw error(count, "namespace folder depth must be an integer from 1 to 32");
                }
                if (depth < 1 || depth > 32) {
                    throw error(count, "namespace folder depth must be an integer from 1 to 32");
                }
                consume(RPAREN, "expected ')' after namespace folder depth");
            }
            namespace = DERIVED_NAMESPACE_PREFIX + depth;
            consume(SEMICOLON, "namespace declaration must end with ';'");
        } else if (useNamespaceHeader || match(NAMESPACE)) {
            // Namespace names are dotted (commerce.storefront); file paths use
            // '/' and appear only inside import strings.
            StringBuilder dotted = new StringBuilder();
            do {
                String segment = consume(IDENT, "expected namespace name").lexeme();
                if (ROOT_MODULE.equals(segment)) {
                    throw error(previous(), "namespace name '" + ROOT_MODULE + "' is reserved for file-root declarations");
                }
                if (dotted.length() > 0) dotted.append('.');
                dotted.append(segment);
            } while (match(DOT));
            namespace = dotted.toString();
            consume(SEMICOLON, "namespace declaration must end with ';'");
        }

        List<Ast.ImportDecl> imports = new ArrayList<>();
        List<Ast.ExportDecl> exports = new ArrayList<>();
        // File exports can appear before imports as well as after them.
        while (true) {
            if (match(IMPORT)) {
                if (packageSelectionAhead()) {
                    imports.addAll(parsePackageSelection());
                    continue;
                }
                if (extensionImportAhead()) {
                    imports.addAll(parseExtensionImport());
                    continue;
                }
                Ast.ImportDecl imported = parseImport();
                if (imported != null) {
                    imports.add(imported);
                    importedNames.addAll(dev.oreslang.imports.ImportRules.exposedBindings(imported));
                }
            }
            else if (match(EXPORT)) parseExport(exports, imports);
            else break;
        }

        // Once a package namespace participates, require unique local import
        // bindings across *all* import forms, including legacy selections.
        // The later verified linker must additionally check top-level
        // declarations and declared public exports before guest lowering.
        if (imports.stream().anyMatch(i -> i.path().startsWith(UNLINKED_PACKAGE_PREFIX))) {
            var boundNames = new java.util.HashSet<String>();
            for (Ast.ImportDecl imported : imports) {
                for (String name : dev.oreslang.imports.ImportRules.exposedBindings(imported)) {
                    if (!boundNames.add(name)) {
                        throw error(previous(), "duplicate local import binding '" + name + "'");
                    }
                }
            }
        }

        // Use parser-resolved import selections as an additional identity
        // boundary: grouped imports and local aliases must not be captured
        // by a syntactic Type.of rewrite, even when token lookbehind misses
        // their brace-delimited declaration form.
        for (Ast.ImportDecl imported : imports) {
            if (imported.kind() == Ast.ImportKind.MODULE || imported.kind() == Ast.ImportKind.ALL) {
                pipelineNamespaceAliases.addAll(dev.oreslang.imports.ImportRules.exposedBindings(imported));
            }
            for (String name : imported.names()) {
                if (COLLECTION_OF_TYPES.contains(name)) shadowedOfTypes.add(name);
            }
            if (imported.namespace() != null
                    && COLLECTION_OF_TYPES.contains(imported.namespace())) {
                shadowedOfTypes.add(imported.namespace());
            }
        }

        List<Ast.ModuleDecl> modules = new ArrayList<>();
        List<Ast.Decl> rootDeclarations = new ArrayList<>();
        if (strictVerifiedI64) {
            if (namespace != null || !imports.isEmpty() || !exports.isEmpty())
                throw error(peek(), "E_REFINEMENT_SCOPE: Verified Core requires a standalone source file");
            parseQuantityDeclarations();
            if (!atRefinedQuantityAlias()) throw error(peek(), "E_VERIFY_UNSUPPORTED: strict refinement profile required");
            return new Ast.Program(null,List.of(),List.of(new Ast.ModuleDecl(ROOT_MODULE,List.of(),List.of(),parseVerifiedFunctions())),List.of());
        }

        while (namedPatternEnumAhead() || (check(CONST) && current + 1 < tokens.size()
                && tokens.get(current + 1).lexeme().equals("Pattern"))) {
            if (!imports.isEmpty()) throw error(peek(), "stored patterns with imported names require lexical resolution");
            if (namedPatternEnumAhead()) parseNamedPatternEnum();
            else parseStoredPatternDeclaration();
        }
        while (!check(EOF)) {
            rejectUnsupportedAcceleratorSyntax();
            if (match(EXPORT)) {
                parseExport(exports, imports);
                continue;
            }
            if (check(IMPL) && checkNext(IDENT)) {
                Token head = advance();
                String owner = consumeTypeDeclarationName("expected impl class name");
                List<String> implParameters = parseGenericParameters();
                implHeads.add(java.util.Map.entry(head, new Ast.TypeRef(owner,
                        implParameters.stream().map(Ast.TypeRef::simple).toList(), false)));
                elementParameters = new ElementParameters(implParameters);
                if (check(IMPLEMENTS) || check(FOR)) {
                    throw error(peek(), "E_IMPL: 'implements' is written on the class or struct, not on its impl block");
                }
                consume(AS, "expected 'as' after impl owner");
                do {
                    if (!isContextualIdentifier("mtd") && !(check(PUB)
                            && current + 1 < tokens.size() && tokens.get(current + 1).lexeme().equals("mtd"))) {
                        throw error(peek(), "E_IMPL: impl requires an instance mtd");
                    }
                    Modifiers member = parseModifiers();
                    if (!matchContextualIdentifier("mtd")) throw error(peek(), "expected mtd");
                    if (check(LPAREN)) throw error(peek(), "E_IMPL: the impl block already names the receiver type");
                    // As in the class itself, the body decides whether the method writes the object.
                    Ast.MethodDecl method = parseMethod(List.of(), member);
                    outOfLineMethods.computeIfAbsent(owner, ignored -> new ArrayList<>())
                            .add(new OutsideMethod(owner, null, method, null));
                    outOfLineHeads.putIfAbsent(owner, head);
                } while (!match(END));
                implElements.merge(owner, elementParameters, ElementParameters::and);
                elementParameters = new ElementParameters(List.of());
                continue;
            }
            List<Ast.Annotation> annotations = parseAnnotations();
            Modifiers modifiers = parseModifiers();

            // Namespace identity belongs to the whole source unit, never a mutable scope.
            if (check(NAMESPACE) || (isContextualIdentifier("use")
                    && (checkNext(NAMESPACE) || checkNext(DEFAULT)))) {
                throw error(peek(), "namespace header must occur once at the beginning of a source file; "
                        + "put another namespace in a separate .atto file");
            }

            if (isContextualIdentifier("declare")) {
                // Canonical file-level declaration-only actors have no body.
                // Body-free define-actor syntax is rejected in parseActorClass.
                if (checkNext(ACTOR) || ((checkNext(PUB) || checkNext(PRIVATE))
                        && current + 2 < tokens.size() && tokens.get(current + 2).type() == ACTOR)) {
                    rootDeclarations.add(parseDeclaredActor(annotations, modifiers));
                } else if (completeTypeAliasAhead()) {
                    rootDeclarations.add(parseCompleteDeclaredAlias(annotations, modifiers));
                } else {
                    rootForwards.add(parseForwardType(annotations, modifiers));
                }
                continue;
            }

            if (isContextualIdentifier("denote") && !looksLikeReturnFirstCallableHead()) {
                rootDeclarations.add(parseTypeDenotation(annotations, modifiers));
                continue;
            }

            if (match(CLASS)) {
                modifiers = mergeModifiers(modifiers, parseModifiers());
                // 'define' is optional; the old 'class ... define' order remains accepted.
                if (match(DEFINE)) modifiers = mergeModifiers(modifiers, parseModifiers());
                modifiers = mergeModifiers(modifiers, parseModifiers());
                rejectCallableStructuralAnnotation(annotations, "class declarations");
                validateCopyPolicyClassAnnotations(annotations);
                validateClassModifiers(modifiers);
                rootDeclarations.add(recordVisibility(parseClass(modifiers.visibility, modifiers.isAbstract, modifiers.visibility != Ast.Visibility.PUBLIC, annotations), modifiers));
                continue;
            }

            if (check(CONTRACT) && defineFollowsAfterVisibilityModifiers()) {
                advance();
                modifiers = mergeModifiers(modifiers, parseModifiers());
                consume(DEFINE, "compatibility contract declaration requires both 'contract' and 'define'");
                modifiers = mergeModifiers(modifiers, parseModifiers());
                validateOnlyVisibilityModifiers(modifiers, "contracts");
                rejectCallableStructuralAnnotation(annotations, "contract declarations");
                rejectDiscardedDeclarationAnnotations(annotations, "contract declarations");
                rootDeclarations.add(recordVisibility(parseContract(modifiers.visibility), modifiers));
                continue;
            }

            if (check(INTERFACE) && defineFollowsAfterVisibilityModifiers()) {
                advance();
                modifiers = mergeModifiers(modifiers, parseModifiers());
                consume(DEFINE, "compatibility interface declaration requires both 'interface' and 'define'");
                modifiers = mergeModifiers(modifiers, parseModifiers());
                validateOnlyVisibilityModifiers(modifiers, "interfaces");
                rejectCallableStructuralAnnotation(annotations, "interface declarations");
                rejectDiscardedDeclarationAnnotations(annotations, "interface declarations");
                rootDeclarations.add(recordVisibility(parseDefinedInterface(modifiers.visibility, INTERFACE), modifiers));
                continue;
            }

            // 'external' is a contextual actor receiver ingress marker, never
            // an unscoped function/visibility capability. 'define' is optional.
            if (isContextualIdentifier("external") && checkNextLexeme("mtd")) {
                advance();
                rootDeclarations.add(parseExternalActorMethod(annotations, modifiers, true));
                continue;
            }
            if (match(DEFINE)) {
                modifiers = mergeModifiers(modifiers, parseModifiers());
                if (isContextualIdentifier("state") && checkNext(IDENT)
                        && tokens.get(current + 1).lexeme().equals("on")) {
                    if (!attachedStateAuditOnly)
                        throw error(peek(), "ATTACHED_STATE_LOWERING_UNSUPPORTED: explicit static audit required");
                    if (namespace == null || namespace.startsWith(DERIVED_NAMESPACE_PREFIX))
                        throw error(peek(), "attached state requires explicit namespace");
                    validateNoModifiers(modifiers, "attached actor state");
                    rejectDiscardedDeclarationAnnotations(annotations, "attached actor state");
                    rootDeclarations.add(parseAttachedState());
                    continue;
                }
                if (isContextualIdentifier("singleton")) {
                    Token keyword = advance();
                    if (!singletonCheckOnly) throw unsupportedSingleton(keyword);
                    rootDeclarations.add(parseSingleton(modifiers, annotations, keyword));
                    continue;
                }
                boolean runtimeExternal = matchContextualKeyword("external");
                if (isExternalActorMethodHead()) {
                    rootDeclarations.add(parseExternalActorMethod(annotations, modifiers, runtimeExternal));
                    continue;
                }
                if (runtimeExternal) {
                    throw error(previous(), "'external' is allowed only for nominal actor mtd declarations");
                }
                if (isProtectedDeclarationHead()) {
                    rootDeclarations.add(parseProtectedDeclaration(modifiers, annotations));
                    continue;
                }
                if (isCanonicalIsolatedActorHead()) {
                    rootDeclarations.add(parseCanonicalIsolatedActor(modifiers, annotations));
                    continue;
                }
                rejectUnloweredRuntimeEntityDeclaration();
                ActorPrefix actorPrefix = parseActorPrefix();
                if (match(ACTOR, ISOACTOR)) {
                    rootDeclarations.add(parseDefinedActorClass(previous(), modifiers, annotations, actorPrefix));
                    continue;
                }
                if (modifiers.shared) {
                    throw error(previous(), "'shared' must modify an actor declaration; use 'shared actor <Name>'");
                }
                if (match(MODULE)) {
                    if (modifiers.async || modifiers.suspends || modifiers.generator || modifiers.structural || modifiers.nonLexical || modifiers.trapped
                            || modifiers.isStatic || modifiers.isAbstract || modifiers.shared || modifiers.untrusted) {
                        throw error(previous(), "modules accept only pub/private visibility; other declaration modifiers are forbidden");
                    }
                    rejectCallableStructuralAnnotation(annotations, "module declarations");
                    // An unmarked `define module` stays a public unit (the
                    // v1 library form); `define private module` opts out.
                    modules.add(parseModule(annotations,
                            modifiers.visibilitySeen ? modifiers.visibility : Ast.Visibility.PUBLIC));
                    continue;
                }
                if (match(CONTRACT)) {
                    modifiers = mergeModifiers(modifiers, parseModifiers());
                    validateOnlyVisibilityModifiers(modifiers, "contracts");
                    rejectCallableStructuralAnnotation(annotations, "contract declarations");
                    rejectDiscardedDeclarationAnnotations(annotations, "contract declarations");
                    rootDeclarations.add(recordVisibility(parseContract(modifiers.visibility), modifiers));
                    continue;
                }
                // Class hierarchy markers: sealed / non-sealed / final (checked by
                // TypeChecker.validateSealedHierarchies, ported from #1023).
                String classMarker = null;
                if (nominalStructAhead()) {
                    validateOnlyVisibilityModifiers(modifiers, "structs");
                    rejectCallableStructuralAnnotation(annotations, "struct declarations");
                    rejectDiscardedDeclarationAnnotations(annotations, "struct declarations");
                    rootDeclarations.add(recordVisibility(parseNominalStruct(modifiers.visibility), modifiers));
                    continue;
                }
                if (isContextualIdentifier("inverted") && checkNext(CLASS)) {
                    advance();
                    classMarker = INVERTED;
                } else if (isContextualIdentifier("sealed") && checkNext(CLASS)) {
                    advance();
                    classMarker = "$Sealed";
                } else if (isContextualIdentifier("final") && checkNext(CLASS)) {
                    advance();
                    classMarker = "$Final";
                } else if (isContextualIdentifier("non") && checkNext(MINUS) && current + 3 < tokens.size()
                        && tokens.get(current + 2).type() == IDENT
                        && tokens.get(current + 2).lexeme().equals("sealed")
                        && tokens.get(current + 3).type() == CLASS) {
                    advance();
                    advance();
                    advance();
                    classMarker = "$NonSealed";
                }
                if (match(CLASS)) {
                    modifiers = mergeModifiers(modifiers, parseModifiers());
                    rejectCallableStructuralAnnotation(annotations, "class declarations");
                    validateCopyPolicyClassAnnotations(annotations);
                    validateClassModifiers(modifiers);
                    Ast.ClassDecl klass = parseClass(modifiers.visibility, modifiers.isAbstract, modifiers.visibility != Ast.Visibility.PUBLIC, annotations);
                    if (classMarker != null) klass = withMarker(klass, classMarker);
                    rootDeclarations.add(recordVisibility(klass, modifiers));
                    continue;
                }
                if (classMarker != null) throw error(peek(), "expected class after " + classMarker.substring(1).toLowerCase());
                if (match(INTERFACE, TRAIT)) {
                    Token.Type declarationKind = previous().type();
                    modifiers = mergeModifiers(modifiers, parseModifiers());
                    validateOnlyVisibilityModifiers(modifiers, "interfaces/traits");
                    rejectCallableStructuralAnnotation(annotations, "interface declarations");
                    rejectDiscardedDeclarationAnnotations(annotations, "interface declarations");
                    rootDeclarations.add(recordVisibility(parseDefinedInterface(modifiers.visibility, declarationKind), modifiers));
                    continue;
                }
                if (match(TYPE)) {
                    modifiers = mergeModifiers(modifiers, parseModifiers());
                    validateOnlyVisibilityModifiers(modifiers, "type aliases");
                    rejectCallableStructuralAnnotation(annotations, "type aliases");
                    rejectDiscardedDeclarationAnnotations(annotations, "type aliases");
                    rootDeclarations.add(recordVisibility(parseTypeAlias(modifiers.visibility, true), modifiers));
                    continue;
                }
                if (hasDirectStructAttachment()) {
                    validateOnlyVisibilityModifiers(modifiers, "attached struct declarations");
                    rejectCallableStructuralAnnotation(annotations, "attached struct declarations");
                    rejectDiscardedDeclarationAnnotations(annotations, "attached struct declarations");
                    rootDeclarations.add(parseDirectStructAttachment(modifiers.visibility));
                    continue;
                }
                // Compatibility: both `pub define fnc` and `define pub fnc`
                // denote the same file-root callable, with identical modifiers.
                if (check(FNC) || check(ROUTINE) || looksLikeReturnFirstCallableHead(true) || looksLikeReceiverlessReturnFirstMethodHead()) {
                    Ast.Decl callable = parseDeclarationAfterModifiers(annotations, modifiers);
                    if (callable != null) {
                        rootDeclarations.add(callable);
                        continue;
                    }
                }
                if ((check(STRUCT) || isContextualIdentifier("record")) && checkNext(IDENT)) {
                    // `define struct P as int x; int y; end` / `define record R as ... end`
                    // lower to the existing nominal aliases `type P = struct {...}` and
                    // `type R = record {...}` (records are structurally readonly).
                    boolean struct = advance().type() == STRUCT;
                    validateOnlyVisibilityModifiers(modifiers, struct ? "structs" : "records");
                    rejectCallableStructuralAnnotation(annotations, struct ? "struct declarations" : "record declarations");
                    String aggregateName = consumeTypeDeclarationName("expected " + (struct ? "struct" : "record") + " name");
                    consume(AS, "expected 'as' after " + aggregateName);
                    java.util.LinkedHashMap<String, Ast.TypeRef> members = new java.util.LinkedHashMap<>();
                    while (!check(END) && !check(EOF)) {
                        Ast.TypeRef memberType;
                        String memberName;
                        if (check(IDENT) && checkNext(COLON)) {
                            memberName = advance().lexeme();
                            advance();
                            memberType = parseTypeRef();
                        } else {
                            memberType = parseTypeRef();
                            memberName = consume(IDENT, "expected field name").lexeme();
                        }
                        if (members.putIfAbsent(memberName, memberType) != null) {
                            throw error(previous(), "duplicate field '" + memberName + "' in " + aggregateName);
                        }
                        if (!match(SEMICOLON, COMMA) && !check(END) && !isImplicitNewlineTerminator()) {
                            throw error(peek(), "field declaration should end with ';'");
                        }
                    }
                    consume(END, "expected 'end' after " + aggregateName);
                    if (members.isEmpty()) throw error(previous(), aggregateName + " must declare at least one field");
                    List<Ast.StructFieldSpec> specs = new ArrayList<>();
                    for (java.util.Map.Entry<String, Ast.TypeRef> member : members.entrySet()) {
                        specs.add(new Ast.StructFieldSpec(member.getKey(), member.getValue()));
                    }
                    rootAggregateShapes.put(aggregateName, new RootAggregate(struct, specs));
                    rootDeclarations.add(new Ast.TypeAliasDecl(aggregateName, modifiers.visibility, List.of(),
                            struct ? Ast.TypeRef.structType(members) : Ast.TypeRef.recordType(members)));
                    continue;
                }
                if (matchContextualIdentifier("symbol")) {
                    // `define symbol #name;` declares a process-interned Symbol; it has no runtime decl.
                    validateOnlyVisibilityModifiers(modifiers, "symbol declarations");
                    rejectDiscardedDeclarationAnnotations(annotations, "symbol declarations");
                    Token symbol = consume(SYMBOL_LITERAL, "expected #name after 'define symbol'");
                    if (!declaredSymbols.add(symbol.lexeme())) {
                        throw error(symbol, "duplicate symbol declaration #" + symbol.lexeme());
                    }
                    consume(SEMICOLON, "expected ';' after symbol declaration");
                    continue;
                }
                if (matchContextualIdentifier("enum")) {
                    validateOnlyVisibilityModifiers(modifiers, "enums");
                    rejectCallableStructuralAnnotation(annotations, "enum declarations");
                    rootDeclarations.add(parseTaggedEnum().withVisibility(modifiers.visibility));
                    rootDeclarations.addAll(pendingEnumMethods);
                    pendingEnumMethods.clear();
                    continue;
                }
                if (check(CONST)) {
                    parseConstant(annotations, modifiers);
                    continue;
                }
                rejectUnimplementedInvertedAggregate();
                throw error(previous(), "expected module, class, enum, interface, trait, type, fnc, or routine after 'define'");
            }

            if (isContextualIdentifier("pure") && (checkNext(FNC) || checkNext(ROUTINE))) {
                advance(); // contextual pure: a checked effect contract (PureEffectChecker)
                Ast.Decl declaration = parseDeclarationAfterModifiers(annotations, modifiers);
                if (!(declaration instanceof Ast.FunctionDecl pureFunction)) {
                    throw error(previous(), "'pure' applies only to fnc and routine declarations");
                }
                pureFunctionDecls.add(pureFunction);
                rootDeclarations.add(declaration);
                continue;
            }
            if (isContextualIdentifier("external") && checkNext(FNC)) {
                // `external fnc name(params): T;` declares a foreign host symbol.
                // No host FFI binding/capability exists in this backend, so the
                // declaration is accepted but any call is rejected at compile time.
                advance(); // contextual external
                advance(); // fnc
                Token nameToken = consume(IDENT, "expected external function name");
                consume(LPAREN, "expected '(' after external function name");
                parseParametersUntil(RPAREN);
                consume(RPAREN, "expected ')' after external function parameters");
                parseReturnType(annotations);
                consume(SEMICOLON, "external function declaration must end with ';' and has no body");
                externalFunctions.putIfAbsent(nameToken.lexeme(), nameToken);
                continue;
            }
            if (isContextualIdentifier("extension") && checkNextLexeme("mtd")) {
                rootDeclarations.add(parseExtension(annotations, modifiers));
                continue;
            }
            if (outsideMethodAhead(1, tokens.size(), true)) {
                OutsideMethod outside = parseOutsideMethod(annotations, modifiers);
                outOfLineMethods.computeIfAbsent(outside.owner(), ignored -> new ArrayList<>()).add(outside);
                outOfLineHeads.putIfAbsent(outside.owner(), outside.head());
                continue;
            }
            Ast.Decl declaration = parseDeclarationAfterModifiers(annotations, modifiers);
            if (declaration == null) throw error(peek(), "expected module or top-level declaration");
            rootDeclarations.add(declaration);
        }

        for (String product : usedPreludeProducts) {
            if (!declaresProduct(rootDeclarations, product)) {
                rootDeclarations.add(preludeClass(product));
            }
        }
        List<Ast.Annotation> rootMarkers = resolveInvertedElements(rootDeclarations, modules, imports);
        checkImplHeads(rootDeclarations, modules);
        validateForwardTypes(rootForwards, rootDeclarations, "file root");
        resolveExtensions(rootDeclarations, imports);
        for (int i = 0; i < tokens.size(); i++) {
            Token t = tokens.get(i);
            if (t.type() == IDENT && (storedPatterns.containsKey(t.lexeme()) || storedPatternArrays.containsKey(t.lexeme()) || namedPatternEnums.containsKey(t.lexeme()))
                    && !patternNameUses.contains(i))
                throw error(t, "compile-time Pattern name cannot escape or be shadowed");
        }
        validateExports(exports, rootDeclarations);
        publishExportedConstants();
        if (!rootDeclarations.isEmpty()) {
            modules.add(new Ast.ModuleDecl(ROOT_MODULE, rootMarkers, List.of(), rootDeclarations));
        }
        if (modules.isEmpty() && (!constants.isEmpty()
                || imports.stream().anyMatch(dev.oreslang.imports.ImportRules::isReexport))) {
            // A file may hold only constants, or only publish other files' declarations.
            modules.add(new Ast.ModuleDecl(ROOT_MODULE, List.of(), List.of(), List.of()));
        }
        if (modules.isEmpty()) throw error(peek(), "a source file must define at least one module or top-level declaration");
        if (!traitDefaults.isEmpty() || !outOfLineMethods.isEmpty()) {
            List<Ast.ModuleDecl> withDefaults = new ArrayList<>(modules.size());
            for (Ast.ModuleDecl module : modules) withDefaults.add(applyTraitDefaults(module));
            modules = withDefaults;
        }
        if (!pureFunctionDecls.isEmpty()) {
            java.util.Set<String> pureNames = new java.util.HashSet<>();
            for (Ast.FunctionDecl pureFunction : pureFunctionDecls) pureNames.add(pureFunction.name());
            dev.oreslang.types.PureEffectChecker.check(pureFunctionDecls, pureNames);
        }
        for (java.util.Map.Entry<String, Token> call : directCallSites) {
            if (externalFunctions.containsKey(call.getKey())) {
                throw error(call.getValue(), "E_FFI_UNBOUND: external function '" + call.getKey()
                        + "' has no approved host binding or FFI capability in this backend");
            }
        }
        for (java.util.Map.Entry<String, Token> unresolved : outOfLineHeads.entrySet()) {
            if (!attachedOutOfLineOwners.contains(unresolved.getKey())) {
                throw error(unresolved.getValue(), "out-of-line method receiver '"
                        + unresolved.getKey() + "' does not name a class declared in this file");
            }
        }
        modules = modules.stream().map(Parser::completeForwardActors).toList();
        if (joinsFunctions) imports.add(libraryNamespace("callable", CALLABLE_LIBRARY, "atto.alloc/callable"));
        if (originClientAlias != null && !usesHttpLibrary()) imports.removeIf(imported -> originClientAlias.equals(imported.namespace()));
        return StaticProxySynthesis.expand(
                FunctionalLocalStreamLowering.lower(LocalStdinFlowLowering.lower(new Ast.Program(namespace, imports, modules, exports,
                        constants))), staticProxyTargets, staticProxyInterceptors);
    }

    /** Whether the alias names anything of std.http besides the host operations. */
    private boolean usesHttpLibrary() {
        for (int i = 1; i + 2 < tokens.size(); i++) {
            if (tokens.get(i).type() != IDENT || !tokens.get(i).lexeme().equals(originClientAlias)
                    || tokens.get(i - 1).type() == AS && tokens.get(i + 1).type() == FROM) continue;
            if (tokens.get(i + 1).type() != DOT || !ORIGIN_CLIENT_MEMBERS.contains(tokens.get(i + 2).lexeme())) return true;
        }
        return false;
    }

    /** `export pub Foo;` and `export pub[pkg] class Bar;` are file-level declarations. */
    private void parseExport(List<Ast.ExportDecl> exports, List<Ast.ImportDecl> imports) {
        Token at = previous();
        consume(PUB, "export requires 'pub' visibility");
        Ast.ExportScope scope = Ast.ExportScope.PUBLIC;
        if (match(LBRACKET)) {
            Token value = consume(IDENT, "expected pkg in pub[pkg]");
            if (!"pkg".equals(value.lexeme()))
                throw error(value, "only pub[pkg] export visibility is supported");
            consume(RBRACKET, "expected ']' after pub[pkg]");
            scope = Ast.ExportScope.PACKAGE;
        }
        Ast.ExportKind kind = null;
        if (match(CLASS)) kind = Ast.ExportKind.CLASS;
        else if (match(FNC)) kind = Ast.ExportKind.FNC;
        else if (match(ROUTINE)) kind = Ast.ExportKind.ROUTINE;
        else if (match(ACTOR)) kind = Ast.ExportKind.ACTOR;
        else if (match(INTERFACE)) kind = Ast.ExportKind.INTERFACE;
        else if (match(TRAIT)) kind = Ast.ExportKind.TRAIT;
        else if (match(TYPE)) kind = Ast.ExportKind.TYPE;
        else if (match(CONST)) kind = Ast.ExportKind.CONST;
        String name = consume(IDENT, "expected a declaration name after export").lexeme();
        if (check(AS) || check(COMMA) || check(FROM)) {
            parseReexport(name, scope, kind, at, imports);
            return;
        }
        consume(SEMICOLON, "export declaration requires ';'");
        if (kind == Ast.ExportKind.CONST) {
            if (scope != Ast.ExportScope.PUBLIC) throw error(at, "this compiler cannot export a const with pub[pkg] yet");
            exportedConstants.put(name, at);
            return;
        }
        exports.add(new Ast.ExportDecl(name, scope, kind));
    }

    /** {@code export pub fnc a, b as c from "./impl.atto";} after its first name. */
    private void parseReexport(String name, Ast.ExportScope scope, Ast.ExportKind kind, Token at,
                               List<Ast.ImportDecl> imports) {
        if (kind == null) throw error(at, "a re-export names its kind: export pub fnc " + name + " from ...");
        if (scope != Ast.ExportScope.PUBLIC) throw error(at, "this compiler cannot re-export with pub[pkg] yet");
        if (kind != Ast.ExportKind.FNC && kind != Ast.ExportKind.CLASS && kind != Ast.ExportKind.CONST) {
            throw error(at, "this compiler re-exports only fnc, class and const declarations");
        }
        java.util.LinkedHashMap<String, String> published = new java.util.LinkedHashMap<>();
        while (true) {
            String as = match(AS) ? consume(IDENT, "expected a published name after 'as'").lexeme() : name;
            if (kind == Ast.ExportKind.CLASS && !as.equals(name)) {
                throw error(previous(), "this compiler cannot rename a re-exported class yet");
            }
            String prior = published.putIfAbsent(as, name);
            if (prior != null && !prior.equals(name)) throw error(previous(), "'" + as + "' is re-exported twice");
            if (!match(COMMA)) break;
            name = consume(IDENT, "expected a declaration name after ','").lexeme();
        }
        consume(FROM, "expected 'from' in re-export");
        String path = consume(STRING, "expected a quoted file path in re-export").lexeme();
        if (!isFileSource(path)) throw error(previous(), "a re-export names a file of the same package");
        consume(SEMICOLON, "re-export requires ';'");
        Ast.ImportKind imported = switch (kind) {
            case FNC -> Ast.ImportKind.FUNCTION;
            case CONST -> Ast.ImportKind.CONST;
            default -> Ast.ImportKind.CLASS;
        };
        published.forEach((as, source) -> {
            var reexport = new Ast.ImportDecl(imported, List.of(source), false,
                    dev.oreslang.imports.ImportRules.REEXPORT_PREFIX + as, path);
            if (!imports.contains(reexport)) imports.add(reexport); // an exact repeat changes nothing
        });
    }

    /** Validate after all declarations, so placement never changes binding. */
    private void validateExports(List<Ast.ExportDecl> exports, List<Ast.Decl> declarations) {
        java.util.Map<String, Ast.ExportDecl> resolved = new java.util.LinkedHashMap<>();
        for (Ast.ExportDecl entry : exports) {
            Ast.ExportKind kind = null;
            for (Ast.Decl decl : declarations) {
                Ast.ExportKind found = null;
                Ast.Visibility visibility = Ast.Visibility.PRIVATE;
                String name = null;
                if (decl instanceof Ast.ClassDecl c) {
                    name = c.name(); visibility = c.visibility();
                    found = c.actorKind() == Ast.ActorKind.NONE
                            ? Ast.ExportKind.CLASS : Ast.ExportKind.ACTOR;
                } else if (decl instanceof Ast.FunctionDecl f) {
                    name = f.name(); visibility = f.visibility();
                    found = f.kind() == Ast.CallableKind.FNC
                            ? Ast.ExportKind.FNC : Ast.ExportKind.ROUTINE;
                } else if (decl instanceof Ast.TypeAliasDecl t) {
                    name = t.name(); visibility = t.visibility(); found = Ast.ExportKind.TYPE;
                } else if (decl instanceof Ast.InterfaceDecl i) {
                    name = i.name(); visibility = i.visibility();
                    found = i.declarationKind() == Ast.InterfaceKind.TRAIT
                            ? Ast.ExportKind.TRAIT : Ast.ExportKind.INTERFACE;
                }
                if (!entry.name().equals(name)) continue;
                if (explicitlyPrivate.contains(decl))
                    throw error(previous(), "explicit private declaration cannot be exported: " + entry.name());
                if (kind != null && kind != found)
                    throw error(previous(), "ambiguous export target: " + entry.name());
                if (entry.scope() == Ast.ExportScope.PACKAGE && visibility == Ast.Visibility.PUBLIC)
                    throw error(previous(), "pub[pkg] export conflicts with public declaration: " + entry.name());
                kind = found;
            }
            if (kind == null)
                throw error(previous(), "export references undeclared file-root symbol: " + entry.name());
            if (entry.kind() != null && entry.kind() != kind)
                throw error(previous(), "export declaration kind mismatch for " + entry.name());
            Ast.ExportDecl prior = resolved.get(entry.name());
            if (prior == null) {
                resolved.put(entry.name(), entry);
            } else {
                if (prior.scope() != entry.scope())
                    throw error(previous(), "conflicting export visibility: " + entry.name());
                // Every directive has independently passed the declaration-kind
                // check. Retain an explicit kind constraint in either order.
                if (prior.kind() == null && entry.kind() != null)
                    resolved.put(entry.name(), entry);
            }
        }
        exports.clear();
        exports.addAll(resolved.values());
    }

    private static final String UNLINKED_PACKAGE_PREFIX = "pkg:";

    private String packageImportPath(String identity) {
        // Separate package identity from all relative-file and Java host imports.
        // Until the package graph linker is implemented, ImportRules rejects
        // this tag before any filesystem or host-class resolution.
        if (identity == null || identity.isBlank() || identity.length() > 4096
                || identity.startsWith("namespace:")
                || identity.contains("..") || identity.endsWith(".")
                || identity.indexOf('\\') >= 0
                || identity.chars().anyMatch(Character::isISOControl)) {
            throw error(previous(), "invalid package identity in import");
        }
        return UNLINKED_PACKAGE_PREFIX + identity;
    }

    private String implicitPackageNamespace(String identity) {
        String name = identity.substring(identity.lastIndexOf('.') + 1);
        // Use the actual Atto lexer to reject reserved words instead of
        // duplicating an incomplete keyword table in the import parser.
        List<Token> candidate = new Lexer(name).scan();
        if (candidate.size() != 2 || candidate.getFirst().type() != IDENT
                || ROOT_MODULE.equals(name) || "pkg".equals(name)) {
            throw error(previous(), "package import requires explicit 'as <namespace>'");
        }
        return name;
    }

    /** Compiler-owned std packages: `import NAME from pkg "PATH";` binds a fixed intrinsic. */
    private static final java.util.Map<String, java.util.Set<String>> STD_PACKAGES = java.util.Map.of(
            "core.telemetry", java.util.Set.of("span"),
            "std.time", java.util.Set.of("sleep"));
    private final java.util.Map<String, String> stdImports = new java.util.HashMap<>();

    private boolean isStdImport(String local, String intrinsic) {
        return intrinsic.equals(stdImports.get(local)) && !declaredRootCallable(local);
    }

    /** At {@code [namespace|ns] a.b as c, default as d from pkg}? Consumes nothing. */
    private boolean packageSelectionAhead() {
        int at = current;
        if (typeAt(at) == NAMESPACE || typeAt(at) == IDENT && tokens.get(at).lexeme().equals("ns")
                && (typeAt(at + 1) == IDENT || typeAt(at + 1) == DEFAULT)) at++;
        else if (typeAt(at) == IDENT && typeAt(at + 1) == FROM && typeAt(at + 3) == STRING
                && STD_PACKAGES.containsKey(tokens.get(at + 3).lexeme())) return false;
        while (true) {
            if (typeAt(at) != IDENT && typeAt(at) != DEFAULT) return false;
            at++;
            while (typeAt(at) == DOT && typeAt(at + 1) == IDENT) at += 2;
            if (typeAt(at) == AS) {
                if (typeAt(at + 1) != IDENT) return false;
                at += 2;
            }
            if (typeAt(at) == FROM) {
                return typeAt(at + 1) == IDENT && tokens.get(at + 1).lexeme().equals("pkg");
            }
            if (typeAt(at) != COMMA) return false;
            at++;
        }
    }

    private Token.Type typeAt(int index) {
        return index < tokens.size() ? tokens.get(index).type() : EOF;
    }

    private static final java.util.regex.Pattern PACKAGE_SOURCE = java.util.regex.Pattern.compile(
            "@[a-z0-9][a-z0-9_-]{0,63}(?:\\.[a-z0-9][a-z0-9_-]{0,63}){2}(?:/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*"
                    + "|[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}(?:/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*");

    private List<Ast.ImportDecl> parsePackageSelection() {
        if (!match(NAMESPACE) && peek().lexeme().equals("ns") && typeAt(current + 1) != FROM
                && typeAt(current + 1) != AS && typeAt(current + 1) != DOT && typeAt(current + 1) != COMMA) advance();
        java.util.LinkedHashMap<String, String> selected = new java.util.LinkedHashMap<>();
        do {
            String name;
            String alias;
            if (match(DEFAULT)) {
                name = "default";
                consume(AS, "'import default' needs 'as <name>'; the package path never supplies a name");
                alias = consumeImportAlias("expected a name for the default namespace");
            } else {
                name = alias = consumeImportAlias("expected imported namespace");
                while (match(DOT)) {
                    alias = consumeImportAlias("expected namespace segment after '.'");
                    name += "." + alias;
                }
                if (name.length() > 512) throw error(previous(), "namespace selector too long");
                if (match(AS)) alias = consumeImportAlias("expected namespace alias");
            }
            if (selected.putIfAbsent(alias, name) != null) {
                throw error(previous(), "duplicate local import binding '" + alias + "'");
            }
        } while (match(COMMA));
        consume(FROM, "expected 'from' in namespace import");
        advance(); // pkg
        String source = consume(STRING, "expected a quoted package name after 'pkg'").lexeme();
        if (source.length() > 1024 || source.contains("..") || source.endsWith(".")
                || !PACKAGE_SOURCE.matcher(source).matches()) {
            throw error(previous(), "invalid package source '" + source + "'");
        }
        consume(SEMICOLON, "expected ';' after namespace import");
        List<Ast.ImportDecl> result = new ArrayList<>();
        selected.forEach((alias, name) -> result.add(new Ast.ImportDecl(Ast.ImportKind.ALL, List.of(), true, alias,
                dev.oreslang.imports.ImportRules.NAMESPACE_PACKAGE_PREFIX + source + ":" + name)));
        return result;
    }

    /**
     * Whether this import selects an extension or groups several kinds.
     * {@code import extension from "./x.atto";} binds a namespace of that name, and
     * {@code extension} remains an ordinary selected name after another kind.
     */
    private boolean extensionImportAhead() {
        if (typeAt(current) == LPAREN || constKindAt(current)) return true;
        for (int at = current; ; at++) {
            Token.Type type = typeAt(at);
            if (type == FROM || type == STRING || type == SEMICOLON || type == EOF) return false;
            if (extensionKindAt(at) && (at == current || typeAt(at - 1) == COMMA)) return true;
        }
    }

    private boolean extensionKindAt(int at) {
        Token.Type next = typeAt(at + 1);
        return typeAt(at) == IDENT && tokens.get(at).lexeme().equals("extension")
                && (next == IDENT || next == LPAREN || next == LBRACKET);
    }

    /** {@code enum} is an ordinary name unless a selected name follows. */
    private boolean enumKindAt(int at) {
        Token.Type next = typeAt(at + 1);
        return typeAt(at) == IDENT && tokens.get(at).lexeme().equals("enum")
                && (next == IDENT || next == LPAREN || next == LBRACKET || next == LBRACE);
    }

    /** {@code const} or, for several names, {@code consts}. */
    private boolean constKindAt(int at) {
        return typeAt(at) == CONST
                || typeAt(at) == IDENT && tokens.get(at).lexeme().equals("consts") && typeAt(at + 1) == IDENT;
    }

    /** The kind that starts a clause at the cursor, which moves past it; null when a name follows instead. */
    private Ast.ImportKind matchImportClauseKind() {
        if (match(FNC)) return Ast.ImportKind.FUNCTION;
        if (match(CLASS)) return Ast.ImportKind.CLASS;
        if (match(ACTOR)) return Ast.ImportKind.ACTOR;
        if (match(INTERFACE)) return Ast.ImportKind.INTERFACE;
        if (match(CONTRACT)) return Ast.ImportKind.CONTRACT;
        if (match(TRAIT)) return Ast.ImportKind.TRAIT;
        if (match(STRUCT)) return Ast.ImportKind.STRUCT;
        if (enumKindAt(current) && advance() != null) return Ast.ImportKind.ENUM;
        if (match(TYPE)) return Ast.ImportKind.TYPE;
        if (match(TYPES)) return Ast.ImportKind.TYPES;
        if (match(MODULE)) return Ast.ImportKind.MODULE;
        if (constKindAt(current) && advance() != null) return Ast.ImportKind.CONST;
        return null;
    }

    private record ImportedName(Ast.ImportKind kind, boolean extension, String name, String alias) { }

    private int extensionImports;

    /**
     * {@code import extension a, b as c from "./x.atto";}, several kinds after one
     * {@code import}, and the grouped form {@code import (extension [a, b], namespace n) from "./x.atto";}.
     */
    private List<Ast.ImportDecl> parseExtensionImport() {
        List<ImportedName> selected = new ArrayList<>();
        boolean grouped = match(LPAREN);
        do {
            if (match(NAMESPACE)) {
                String namespace = consumeImportAlias("expected imported namespace");
                selected.add(new ImportedName(Ast.ImportKind.ALL, false, namespace,
                        match(AS) ? consumeImportAlias("expected namespace alias") : namespace));
                continue;
            }
            boolean extension = extensionKindAt(current);
            if (extension) advance();
            Ast.ImportKind kind = extension ? Ast.ImportKind.FUNCTION : matchImportClauseKind();
            if (kind == null) throw error(peek(), "expected an import kind such as fnc, class, namespace or extension");
            Token.Type closing = match(LBRACKET) ? RBRACKET : match(LPAREN) ? RPAREN : null;
            do {
                String name = consumeImportName(kind);
                selected.add(new ImportedName(kind, extension, name,
                        match(AS) ? consumeImportAlias("expected import alias") : null));
            } while (check(COMMA) && (closing != null || !importClauseAt(current + 1)) && match(COMMA));
            if (closing != null) consume(closing, "expected the end of the imported names");
        } while (match(COMMA));
        if (grouped) consume(RPAREN, "expected ')' after grouped imports");
        Token from = consume(FROM, "expected 'from' in import");
        String library = matchLibraryName();
        if (library == null && !check(STRING)) throw error(from, "E_UNSUPPORTED: this compiler imports extensions, constants and grouped names from files only");
        String path = library == null ? advance().lexeme() : libraryPath(library);
        if (path.isBlank()) throw error(previous(), "import path cannot be empty");
        if (path.startsWith(dev.oreslang.imports.ImportRules.JAVA_PREFIX)
                || path.startsWith(dev.oreslang.imports.ImportRules.PACKAGE_PREFIX)) {
            throw error(previous(), "E_UNSUPPORTED: this compiler imports extensions, constants and grouped names from files only");
        }
        consume(SEMICOLON, "expected ';' after import");
        List<Ast.ImportDecl> result = new ArrayList<>();
        for (ImportedName each : selected) {
            if (each.kind() == Ast.ImportKind.ALL) {
                if (!isFileSource(path)) {
                    throw error(previous(), "E_UNSUPPORTED: a grouped namespace import names a file");
                }
                result.add(new Ast.ImportDecl(each.kind(), List.of(), true, each.alias(), path));
            } else if (each.extension()) {
                String local = each.alias() == null ? each.name() : each.alias();
                result.add(new Ast.ImportDecl(each.kind(),
                        List.of(dev.oreslang.ast.ExtensionMethods.functionName(each.name())), false,
                        dev.oreslang.ast.ExtensionMethods.importName(extensionImports++, local), path));
            } else {
                result.add(new Ast.ImportDecl(each.kind(), List.of(each.name()), false, each.alias(), path));
            }
        }
        return result;
    }

    private boolean importClauseAt(int at) {
        return extensionKindAt(at) || constKindAt(at) || enumKindAt(at) || switch (typeAt(at)) {
            case FNC, CLASS, ACTOR, INTERFACE, CONTRACT, TRAIT, STRUCT, TYPE, TYPES, MODULE, NAMESPACE -> true;
            default -> false;
        };
    }

    private Ast.ImportDecl parseImport() {
        if (check(IDENT) && current + 2 < tokens.size() && tokens.get(current + 1).type() == FROM
                && tokens.get(current + 2).type() == IDENT && tokens.get(current + 2).lexeme().equals("pkg")) {
            Token member = advance();
            advance(); advance(); // from pkg
            Token path = consume(STRING, "expected quoted std package path after 'pkg'");
            java.util.Set<String> members = STD_PACKAGES.get(path.lexeme());
            if (members == null) throw error(path, "unknown package '" + path.lexeme() + "'; only compiler-owned std packages resolve");
            if (!members.contains(member.lexeme())) {
                throw error(member, "package '" + path.lexeme() + "' has no member '" + member.lexeme() + "'");
            }
            String prior = stdImports.put(member.lexeme(), path.lexeme() + "." + member.lexeme());
            if (prior != null) throw error(member, "duplicate import of '" + member.lexeme() + "'");
            consume(SEMICOLON, "expected ';' after import");
            return null;
        }
        // Namespace selection is not a file/module wildcard. Keep the source
        // namespace and package identity in a reserved, non-filesystem tag.
        // ImportRules still rejects execution until a validated graph linker
        // explicitly consumes this selector.
        // "ns" is a contextual synonym: "import ns from ..." still binds ns.
        boolean namespaceKind = match(NAMESPACE);
        if (!namespaceKind && check(IDENT) && "ns".equals(peek().lexeme())
                && current + 1 < tokens.size() && tokens.get(current + 1).type() == IDENT) {
            advance();
            namespaceKind = true;
        }
        if (namespaceKind) {
            String selected=consumeImportAlias("expected imported namespace");
            String last=selected;
            while(match(DOT)){
                last=consumeImportAlias("expected namespace segment after '.'");
                selected += "."+last;
                if(selected.length()>512)throw error(previous(),"namespace selector too long");
            }
            boolean aliased=match(AS);
            String alias=aliased?consumeImportAlias("expected namespace alias"):last;
            consume(FROM,"expected 'from' in namespace import");
            Ast.ImportDecl library = parseLibraryNamespace(last, alias);
            if (library != null) return library;
            boolean packageSource=check(IDENT)&&"pkg".equals(peek().lexeme());
            if(packageSource)advance();
            String identity=consume(STRING,"expected quoted import source").lexeme();
            if (!packageSource && isFileSource(identity)) {
                // A file supplies one public view, bound under the requested name.
                if (!aliased && !last.equals(selected))
                    throw error(previous(), "a dotted namespace from a file needs 'as <name>'");
                consume(SEMICOLON, "expected ';' after namespace import");
                return new Ast.ImportDecl(Ast.ImportKind.ALL, List.of(), true, alias, identity);
            }
            if(!identity.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")||identity.contains("..")||identity.endsWith("."))
                throw error(previous(),"invalid namespace package alias");
            consume(SEMICOLON,"expected ';' after namespace import");
            return new Ast.ImportDecl(Ast.ImportKind.ALL,List.of(),true,alias,
                dev.oreslang.imports.ImportRules.NAMESPACE_PACKAGE_PREFIX+identity+":"+selected);
        }

        // Backend-qualified sugar for the existing capability-gated class import.
        // Produce the identical AST as: import class Math as M from "java:java.lang.Math".
        // No host class is resolved or initialized by this parser.
        if (check(IDENT) && "jvm".equals(peek().lexeme())) {
            advance();
            String binaryName = consume(STRING, "expected quoted JVM class name").lexeme();
            consume(AS, "JVM import requires 'as <alias>'");
            String alias = consume(IDENT, "expected JVM class alias").lexeme();
            consume(SEMICOLON, "expected ';' after JVM import");
            String path = "java:" + binaryName;
            String sourceName = dev.oreslang.imports.ImportRules.javaSimpleName(path);
            return new Ast.ImportDecl(Ast.ImportKind.CLASS,
                    List.of(sourceName), false, alias, path);
        }
        if (check(IDENT) && "dotnet".equals(peek().lexeme())) {
            throw error(peek(), "dotnet host imports require the .NET backend");
        }
        // import pkg 'z'; is a namespace binding, not a side-effect-only
        // import and not a source-file namespace declaration.
        if (check(IDENT) && "pkg".equals(peek().lexeme())) {
            advance();
            String identity = consume(STRING, "expected quoted package identity").lexeme();
            String namespace = match(AS)
                    ? consumeImportAlias("expected package namespace alias")
                    : implicitPackageNamespace(identity);
            consume(SEMICOLON, "expected ';' after package import");
            return new Ast.ImportDecl(Ast.ImportKind.ALL, List.of(), true,
                    namespace, packageImportPath(identity));
        }

        // import core.num; and import core.num as n;
        if (check(IDENT) && isLibraryLayer(peek().lexeme()) && current + 1 < tokens.size()
                && tokens.get(current + 1).type() == DOT) {
            String path = libraryPath(parseLibraryName());
            String unit = path.substring(path.lastIndexOf('/') + 1);
            String alias = match(AS) ? consumeImportAlias("expected namespace alias") : unit;
            consume(SEMICOLON, "expected ';' after library import");
            return libraryNamespace(unit, alias, path);
        }

        // Canonical compact static namespace import:
        //   import http from "std/http.atto";
        // Equivalent to import * as http from "std/http.atto".
        // A namespace is a checked linker binding, NEVER a runtime object,
        // and this sugar cannot grant a host or package capability.
        if (check(IDENT) && current + 1 < tokens.size()
                && (tokens.get(current + 1).type() == FROM
                || (tokens.get(current + 1).type() == AS && current + 3 < tokens.size()
                && tokens.get(current + 3).type() == FROM))) {
            String selected = consumeImportAlias("expected import namespace alias");
            String alias = match(AS) ? consumeImportAlias("expected namespace alias") : selected;
            consume(FROM, "expected 'from' in namespace import");
            Ast.ImportDecl library = parseLibraryNamespace(selected, alias);
            if (library != null) return library;
            boolean packageSelector = check(IDENT) && "pkg".equals(peek().lexeme());
            if (packageSelector) advance();
            String path = consume(STRING, "expected quoted namespace source").lexeme();
            if (path.isBlank()) throw error(previous(), "import path cannot be empty");
            if (packageSelector) path = packageImportPath(path);
            consume(SEMICOLON, "expected ';' after namespace import");
            return new Ast.ImportDecl(Ast.ImportKind.ALL, List.of(), true, alias, path);
        }

        Ast.ImportKind kind;
        List<String> names = new ArrayList<>();
        boolean wildcard = false;
        String namespace = null;

        if (match(STAR)) {
            kind = Ast.ImportKind.ALL;
            wildcard = true;
            consume(AS, "'import *' requires 'as <namespace>'");
            namespace = consumeImportAlias("expected import namespace");
        } else {
            if (isLegacyFnSpelling()) {
                throw error(peek(), "function imports use 'import fnc', not 'import fn'");
            }
            if (match(MODULE)) kind = Ast.ImportKind.MODULE;
            else if (match(ACTOR)) kind = Ast.ImportKind.ACTOR;
            else if (match(CLASS)) kind = Ast.ImportKind.CLASS;
            else if (match(FNC)) kind = Ast.ImportKind.FUNCTION;
            else if (match(INTERFACE)) kind = Ast.ImportKind.INTERFACE;
            else if (match(CONTRACT)) kind = Ast.ImportKind.CONTRACT;
            else if (match(TRAIT)) kind = Ast.ImportKind.TRAIT;
            else if (match(STRUCT)) kind = Ast.ImportKind.STRUCT;
            else if (enumKindAt(current) && advance() != null) kind = Ast.ImportKind.ENUM;
            else if (match(TYPE)) kind = Ast.ImportKind.TYPE;
            else if (match(TYPES)) kind = Ast.ImportKind.TYPES;
            else throw error(peek(), "expected module, actor, class, fnc, interface, contract, trait, struct, enum, type, types, or * after import");

            if (match(STAR)) {
                wildcard = true;
                consume(AS, "wildcard import requires 'as <namespace>'");
                namespace = consumeImportAlias("expected import namespace");
            } else {
                parseImportSelection(kind, names);
            }

            if (!wildcard && match(AS)) {
                if (names.size() != 1) {
                    throw error(previous(), "named import aliases require exactly one selected name");
                }
                namespace = consumeImportAlias("expected import alias");
            }
        }

        consume(FROM, "expected 'from' in import");
        String library = matchLibraryName();
        if (library != null) {
            consume(SEMICOLON, "expected ';' after library import");
            return new Ast.ImportDecl(kind, names, wildcard, namespace, libraryPath(library));
        }
        boolean isPackage = check(IDENT) && "pkg".equals(peek().lexeme());
        if (isPackage) advance();
        String path = consume(STRING, "expected quoted import path").lexeme();
        if (path.isBlank()) throw error(previous(), "import path cannot be empty");
        if (path.startsWith(dev.oreslang.imports.ImportRules.NAMESPACE_PACKAGE_PREFIX)
                || (isPackage && path.startsWith("namespace:")))
            throw error(previous(),"reserved namespace selector cannot be supplied as an import path");
        if (isPackage && kind == Ast.ImportKind.MODULE && !wildcard && names.size() == 1
                && path.startsWith("@") && PACKAGE_SOURCE.matcher(path).matches()
                && !path.contains("..") && !path.endsWith(".")) {
            path = dev.oreslang.imports.ImportRules.NAMESPACE_PACKAGE_PREFIX + path + ":" + names.getFirst();
        } else if (isPackage) path = packageImportPath(path);
        consume(SEMICOLON, "expected ';' after import");
        return new Ast.ImportDecl(kind, names, wildcard, namespace, path);
    }

    private static boolean isLibraryLayer(String name) {
        return name.equals("core") || name.equals("alloc") || name.equals("std");
    }

    private static boolean isFileSource(String source) {
        return source.startsWith("./") || source.startsWith("../") || source.startsWith("+");
    }

    /** Reads {@code layer.unit}. */
    private String parseLibraryName() {
        String layer = advance().lexeme();
        consume(DOT, "expected '.' after library layer");
        StringBuilder path = new StringBuilder(layer).append('.').append(libraryNamePart("expected library unit"));
        while (match(DOT)) path.append('.').append(libraryNamePart("expected library unit segment"));
        return path.toString();
    }

    /** A part of a library name may be a keyword, as in {@code core.types}. */
    private String libraryNamePart(String message) {
        if (peek().lexeme().matches("[a-z][a-z0-9_]*") && peek().type() != STRING) return advance().lexeme();
        return consume(IDENT, message).lexeme();
    }

    /** {@code core.num} and {@code "core.num"} name the same unit as {@code "atto.core/num"}. */
    private String libraryPath(String name) {
        int dot = name.indexOf('.');
        String unit = name.substring(dot + 1);
        if (!unit.matches("[a-z][a-z0-9_]{0,63}(\\.[a-z][a-z0-9_]{0,63}){0,31}"))
            throw error(previous(), "invalid library unit '" + name + "'");
        return "atto." + name.substring(0, dot) + "/" + unit.replace('.', '/');
    }

    /**
     * Host operations that `import namespace http as client from std.http` adds to
     * the library module. They have a receiver that no source name can spell.
     */
    public static final String ORIGIN_CLIENT = "$http_client";
    private static final java.util.Set<String> ORIGIN_CLIENT_MEMBERS =
            java.util.Set.of("configure_pool", "request", "forward");
    private String originClientAlias;

    /**
     * Reads a library name after {@code from}, as in {@code std.fs} or {@code "std.fs"}.
     * Returns null and consumes nothing when the source is a file or a package.
     */
    private String matchLibraryName() {
        // After `from`, actor is a library layer. Before it, actor is the kind of a declaration.
        if (check(IDENT) && isLibraryLayer(peek().lexeme()) || check(ACTOR) && checkNext(DOT))
            return parseLibraryName();
        if (check(STRING) && peek().lexeme().matches("(core|alloc|std|actor)\\.[^/]*")) return advance().lexeme();
        return null;
    }

    private Ast.ImportDecl parseLibraryNamespace(String selected, String alias) {
        String name = matchLibraryName();
        if (name == null) return null;
        String path = libraryPath(name);
        String unit = path.substring(path.lastIndexOf('/') + 1);
        if (name.equals("std.http") && !alias.equals(unit)) originClientAlias = alias;
        if (!selected.equals(unit))
            throw error(previous(), "library '" + name + "' has no namespace '" + selected + "'");
        consume(SEMICOLON, "expected ';' after library import");
        return libraryNamespace(unit, alias, path);
    }

    /**
     * A bare name binds the unit as a namespace. Most units have one module of
     * their own name, and the import selects it. std.task and a few others call
     * their module something else; those bind like {@code import * as task}.
     */
    private static Ast.ImportDecl libraryNamespace(String unit, String alias, String path) {
        if (dev.oreslang.stdlib.CoreLibrarySources.namesItsModuleDifferently(path))
            return new Ast.ImportDecl(Ast.ImportKind.ALL, List.of(), true, alias, path);
        return new Ast.ImportDecl(Ast.ImportKind.MODULE, List.of(unit), false,
                alias.equals(unit) ? null : alias, path);
    }

    private String consumeImportAlias(String message) {
        String alias = consume(IDENT, message).lexeme();
        if (ROOT_MODULE.equals(alias)) {
            throw error(previous(), "import alias '" + ROOT_MODULE + "' is reserved for file-root declarations");
        }
        return alias;
    }

    private void parseImportSelection(Ast.ImportKind kind, List<String> names) {
        Token.Type closing = null;
        if (match(LBRACE)) closing = RBRACE;
        else if (match(LPAREN)) closing = RPAREN;

        if (closing != null) {
            if (check(closing)) throw error(peek(), "import selection cannot be empty");
            do names.add(consumeImportName(kind)); while (match(COMMA));
            consume(closing, closing == RBRACE
                    ? "expected '}' after imported names"
                    : "expected ')' after imported names");
            return;
        }

        names.add(consumeImportName(kind));
        while (match(COMMA)) names.add(consumeImportName(kind));
    }

    private String consumeImportName(Ast.ImportKind kind) {
        if (kind == Ast.ImportKind.FUNCTION) {
            return consumeCallableName("expected imported function name");
        }
        String name = consume(IDENT, "expected imported name").lexeme();
        if (kind == Ast.ImportKind.MODULE && ROOT_MODULE.equals(name)) {
            throw error(previous(), "module name '" + ROOT_MODULE + "' is reserved for file-root declarations");
        }
        return name;
    }

    /**
     * Opaque module metadata is retained for source tooling, but compiler
     * directives bound to other targets cannot silently become no-ops.
     * This is deliberately placement-specific: callable and field annotations
     * are checked by their owning semantic passes.
     */
    private void rejectModuleCompilerAnnotations(List<Ast.Annotation> annotations) {
        java.util.Set<String> invalid = java.util.Set.of(
                "Ret", "FromJson", "AllowStructural", "structural",
                "ActorMaxThreads", "Critical", "CallerRole", "CallableBy",
                "ActorMiddleware", "NamedParams", "GrowthPolicy",
                "Allocator", "Align", "InlineCapacity", "MaxCapacity",
                "Storage", "Rank", "RequiresPermission", "Permission",
                "GrantPermission", "Unsafe", "Trusted", "Untrusted", "AllowAll");
        for (Ast.Annotation annotation : annotations) {
            if (invalid.contains(annotation.name())) {
                throw error(previous(), "@" + annotation.name()
                        + " is not a supported module annotation; compiler annotations cannot be inert metadata");
            }
        }
    }

    /** The built-in `Pair<V>`, under the name a file has for it. */
    public static Ast.ClassDecl builtInPair(String name) { return preludeClass(name); }

    private static Ast.ClassDecl preludeClass(String product) {
        String source = PRELUDE_PRODUCTS.get(product.equals(HIDDEN_PAIR) ? PAIR : product);
        Ast.ClassDecl klass = (Ast.ClassDecl) new Parser(new Lexer(source).scan()).parseProgram()
                .modules().getFirst().declarations().getFirst();
        // Mark compiler-provided prelude products so actor
        // dependency rules treat them as builtins, not siblings.
        List<Ast.Annotation> marked = new ArrayList<>(klass.annotations());
        marked.add(new Ast.Annotation("$Prelude", List.of()));
        return new Ast.ClassDecl(product, klass.visibility(), klass.isAbstract(),
                klass.actorKind(), klass.genericParameters(), klass.parents(),
                klass.interfaces(), klass.fields(), klass.constructor(), klass.methods(),
                klass.actorConcurrency(), klass.sealedStateFields(), marked,
                klass.actorMessageContract(), klass.migrations());
    }

    private static boolean declaresProduct(List<Ast.Decl> declarations, String name) {
        return declarations.stream().anyMatch(d ->
                d instanceof Ast.ClassDecl c && c.name().equals(name)
                || d instanceof Ast.TypeAliasDecl a && a.name().equals(name));
    }

    /** The enums of the module that is being parsed: {@code Color} to {@code paint.Color}. */
    private java.util.Map<String, String> moduleEnums = java.util.Map.of();

    /**
     * An enum of a module has one name everywhere, such as {@code paint.Color}. Inside the
     * module the source may say {@code Color}, also before the declaration. So a module with
     * enums is parsed once to find them and its end, and once more with the full names. One
     * token holds the full name, so a local called {@code paint} cannot be taken for the module.
     */
    private Ast.ModuleDecl parseModule(List<Ast.Annotation> annotations, Ast.Visibility visibility) {
        int start = current;
        int earlier = constants.size();
        List<Token> written = new ArrayList<>(tokens);
        Ast.ModuleDecl module = parseModuleOnce(annotations, visibility);
        java.util.Map<String, String> names = new java.util.HashMap<>();
        for (Ast.Decl declaration : module.declarations()) {
            if (declaration instanceof Ast.EnumDecl enumeration) {
                names.put(enumeration.name(), module.name() + "." + enumeration.name());
            }
        }
        if (names.isEmpty()) return module;
        int end = written.size() - (tokens.size() - current);
        tokens.clear();
        tokens.addAll(written);
        nameModuleEnums(tokens.subList(start, end), names);
        current = start;
        constants.subList(earlier, constants.size()).clear();
        moduleEnums = names;
        try {
            return parseModuleOnce(annotations, visibility);
        } finally {
            moduleEnums = java.util.Map.of();
        }
    }

    /** Leaves members such as {@code other.Color} and the keys of records alone. */
    private static void nameModuleEnums(List<Token> tokens, java.util.Map<String, String> names) {
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            String full = token.type() == IDENT ? names.get(token.lexeme()) : null;
            if (full == null || i > 0 && tokens.get(i - 1).type() == DOT) continue;
            if (i > 0 && (tokens.get(i - 1).type() == LBRACE || tokens.get(i - 1).type() == COMMA)
                    && i + 1 < tokens.size() && tokens.get(i + 1).type() == COLON) continue;
            tokens.set(i, new Token(IDENT, full, token.line(), token.column()));
        }
    }

    /** {@code Color}, also with its module as in {@code paint.Color}. */
    private static boolean isCapitalized(String name) {
        int simple = name.lastIndexOf('.') + 1;
        return simple < name.length() && Character.isUpperCase(name.codePointAt(simple));
    }

    /** The name of a variant, which may be spelled like an enum of the same module. */
    private static String variantName(Token name) {
        return name.lexeme().substring(name.lexeme().lastIndexOf('.') + 1);
    }

    private Ast.ModuleDecl parseModuleOnce(List<Ast.Annotation> annotations, Ast.Visibility visibility) {
        rejectModuleCompilerAnnotations(annotations);
        // DottedModuleNames has already joined `foo.bar.baz` into one IDENT.
        String name = consume(IDENT, "expected module name").lexeme();
        if (ROOT_MODULE.equals(name)) {
            throw error(previous(), "module name '" + ROOT_MODULE + "' is reserved for file-root declarations");
        }
        if (check(DOT)) throw error(peek(), "expected an identifier after '.' in module name");
        if (name.chars().filter(c -> c == '.').count() >= DottedModuleNames.MAX_COMPONENTS) {
            throw error(previous(), "module name exceeds " + DottedModuleNames.MAX_COMPONENTS + " components");
        }
        List<Ast.TypeRef> contracts = match(CONFORMS) ? parseTypeRefList() : List.of();
        // "define module Name as ... end" or "define module Name { ... }".
        // Keep the pre-"as" spelling accepted while existing source migrates.
        Token.Type closing = !match(AS) && match(LBRACE) ? RBRACE : END;
        List<Ast.Decl> declarations = new ArrayList<>();
        List<ForwardType> enclosing = moduleForwards;
        List<ForwardType> forwards = new ArrayList<>();
        moduleForwards = forwards;
        List<OutsideMethod> outside = new ArrayList<>();
        moduleOutsideMethods = outside;
        moduleStart = current;
        // Resolve forward references against the completed module before
        // requesting any file-root Pair, Entry or Error prelude declarations.
        var outerProducts = usedPreludeProducts;
        constantHome = name;
        usedPreludeProducts = new java.util.LinkedHashSet<>();
        try {
            while (!check(closing) && !check(EOF)) {
                Ast.Decl declaration = parseModuleMember();
                if (declaration != null) declarations.add(declaration);
            }
            consume(closing, "expected '" + (closing == END ? "end" : "}") + "' to close module " + name);
            validateForwardTypes(forwards, declarations, "module " + name);
            for (String product : usedPreludeProducts) {
                if (!declaresProduct(declarations, product)) outerProducts.add(product);
            }
        } finally {
            usedPreludeProducts = outerProducts;
            moduleForwards = enclosing;
            moduleOutsideMethods = null;
            constantHome = null;
        }
        return withOutsideMethods(new Ast.ModuleDecl(name, annotations, contracts, declarations, visibility), outside);
    }

    private void rejectUnsupportedAcceleratorSyntax() {
        if (check(GPU) || check(QUANTUM)) {
            throw error(peek(), "gpu/quantum execution requires validated effect and ownership checking, "
                    + "device lowering and explicit backend admission; implicit CPU fallback is forbidden");
        }
    }

    private IllegalArgumentException unsupportedSingleton(Token keyword) {
        return error(keyword, "ORES-SINGLETON-UNSUPPORTED: define singleton requires "
                + "compiler ownership, initialization and guest execution parity; "
                + "the check-only AST does not authorize runtime lowering");
    }

    private Ast.SingletonDecl parseSingleton(
            Modifiers modifiers, List<Ast.Annotation> annotations, Token keyword) {
        validateOnlyVisibilityModifiers(modifiers, "singletons");
        rejectDiscardedDeclarationAnnotations(annotations, "singleton declarations");
        Token declaredName = consume(IDENT, "expected singleton name");
        if (check(DOT)) throw error(peek(), "singleton names must be flat");
        consume(AS, "singleton declaration requires 'as' before fields");
        List<Ast.SingletonField> fields = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        while (!check(END) && !check(EOF)) {
            Token position = peek();
            List<Ast.Annotation> fieldAnnotations = parseAnnotations();
            Modifiers fieldModifiers = parseModifiers();
            validateOnlyVisibilityModifiers(fieldModifiers, "singleton fields");
            if (!isBindingKind(peek().type())) {
                throw error(peek(), "ORES-SINGLETON-CHECKONLY: only explicit const/val/let "
                        + "field bindings are parsed; methods and runtime behavior are not enabled");
            }
            Ast.FieldDecl field = parseModuleBinding(fieldAnnotations, fieldModifiers.visibility);
            if (!names.add(field.name())) {
                throw error(position, "duplicate singleton field '" + field.name() + "'");
            }
            fields.add(new Ast.SingletonField(field, position.line(), position.column()));
            if (fields.size() > 64) {
                throw error(position, "ORES-SINGLETON-CHECKONLY: field budget exceeded");
            }
        }
        consume(END, "expected 'end' to close singleton " + declaredName.lexeme());
        return new Ast.SingletonDecl(declaredName.lexeme(), modifiers.visibility,
                fields, keyword.line(), keyword.column());
    }

    private Ast.Decl parseModuleMember() {
        rejectUnsupportedAcceleratorSyntax();
        List<Ast.Annotation> annotations = parseAnnotations();
        Modifiers modifiers = parseModifiers();

        // A module is a file-level container. Its direct children may declare
        // types, but may not introduce another module scope.
        if (check(MODULE)) {
            throw error(peek(), "nested modules are not permitted; declare modules at file scope");
        }

        if (isContextualIdentifier("declare")) {
            if (completeTypeAliasAhead()) return parseCompleteDeclaredAlias(annotations, modifiers);
            if (moduleForwards == null) throw error(peek(), "forward declaration outside module scope");
            moduleForwards.add(parseForwardType(annotations, modifiers));
            return null;
        }

        if (isContextualIdentifier("denote") && !looksLikeReturnFirstCallableHead()) {
            return parseTypeDenotation(annotations, modifiers);
        }

        if (match(CLASS)) {
            modifiers = mergeModifiers(modifiers, parseModifiers());
            // 'define' is optional; retain the legacy class-first permutation.
            if (match(DEFINE)) modifiers = mergeModifiers(modifiers, parseModifiers());
            modifiers = mergeModifiers(modifiers, parseModifiers());
            rejectCallableStructuralAnnotation(annotations, "class declarations");
            validateCopyPolicyClassAnnotations(annotations);
            validateClassModifiers(modifiers);
            return parseClass(modifiers.visibility, modifiers.isAbstract, false, annotations);
        }

        if (check(CONTRACT) && defineFollowsAfterVisibilityModifiers()) {
            advance();
            modifiers = mergeModifiers(modifiers, parseModifiers());
            consume(DEFINE, "compatibility contract declaration requires both 'contract' and 'define'");
            modifiers = mergeModifiers(modifiers, parseModifiers());
            validateOnlyVisibilityModifiers(modifiers, "contracts");
            rejectCallableStructuralAnnotation(annotations, "contract declarations");
            rejectDiscardedDeclarationAnnotations(annotations, "contract declarations");
            return recordVisibility(parseContract(modifiers.visibility), modifiers);
        }

        if (check(INTERFACE) && defineFollowsAfterVisibilityModifiers()) {
            advance();
            modifiers = mergeModifiers(modifiers, parseModifiers());
            consume(DEFINE, "compatibility interface declaration requires both 'interface' and 'define'");
            modifiers = mergeModifiers(modifiers, parseModifiers());
            validateOnlyVisibilityModifiers(modifiers, "interfaces");
            rejectCallableStructuralAnnotation(annotations, "interface declarations");
            rejectDiscardedDeclarationAnnotations(annotations, "interface declarations");
            return parseDefinedInterface(modifiers.visibility, INTERFACE);
        }

        if (moduleOutsideMethods != null && outsideMethodAhead(moduleStart, moduleEnd(), false)) {
            moduleOutsideMethods.add(parseOutsideMethod(annotations, modifiers));
            return null;
        }
        if (isContextualIdentifier("extension") && checkNextLexeme("mtd")) {
            throw error(peek(), "E_UNSUPPORTED: this compiler supports extensions at file level only, not in a module");
        }
        if (isContextualIdentifier("external") && checkNextLexeme("mtd")) {
            advance();
            return parseExternalActorMethod(annotations, modifiers, true);
        }
        if (match(DEFINE)) {
            modifiers = mergeModifiers(modifiers, parseModifiers());
            if (check(MODULE)) {
                throw error(peek(), "nested modules are not permitted; declare modules at file scope");
            }
            if (isContextualIdentifier("singleton")) {
                Token keyword = advance();
                if (!singletonCheckOnly) throw unsupportedSingleton(keyword);
                return parseSingleton(modifiers, annotations, keyword);
            }
            boolean runtimeExternal = matchContextualKeyword("external");
            if (isExternalActorMethodHead()) {
                return parseExternalActorMethod(annotations, modifiers, runtimeExternal);
            }
            if (runtimeExternal) {
                throw error(previous(), "'external' is allowed only for nominal actor mtd declarations");
            }
            if (isProtectedDeclarationHead()) {
                return parseProtectedDeclaration(modifiers, annotations);
            }
            if (matchContextualIdentifier("enum")) {
                validateOnlyVisibilityModifiers(modifiers, "enums");
                rejectCallableStructuralAnnotation(annotations, "enum declarations");
                Ast.EnumDecl enumeration = parseTaggedEnum().withVisibility(modifiers.visibility);
                if (!pendingEnumMethods.isEmpty()) {
                    pendingEnumMethods.clear();
                    throw error(previous(), "enum methods are supported only on root enum declarations");
                }
                return enumeration;
            }
            if (isCanonicalIsolatedActorHead()) {
                return parseCanonicalIsolatedActor(modifiers, annotations);
            }
            rejectUnloweredRuntimeEntityDeclaration();
            ActorPrefix actorPrefix = parseActorPrefix();
            if (match(ACTOR, ISOACTOR)) {
                return parseDefinedActorClass(previous(), modifiers, annotations, actorPrefix);
            }
            if (modifiers.shared || modifiers.untrusted) {
                throw error(previous(), "'shared'/'untrusted' must modify an actor declaration");
            }
            if (match(CONTRACT)) {
                modifiers = mergeModifiers(modifiers, parseModifiers());
                validateOnlyVisibilityModifiers(modifiers, "contracts");
                rejectCallableStructuralAnnotation(annotations, "contract declarations");
                rejectDiscardedDeclarationAnnotations(annotations, "contract declarations");
                return recordVisibility(parseContract(modifiers.visibility), modifiers);
            }
            if (nominalStructAhead()) {
                validateOnlyVisibilityModifiers(modifiers, "structs");
                rejectCallableStructuralAnnotation(annotations, "struct declarations");
                rejectDiscardedDeclarationAnnotations(annotations, "struct declarations");
                return recordVisibility(parseNominalStruct(modifiers.visibility), modifiers);
            }
            boolean inverted = isContextualIdentifier("inverted") && checkNext(CLASS) && advance() != null;
            if (match(CLASS)) {
                modifiers = mergeModifiers(modifiers, parseModifiers());
                rejectCallableStructuralAnnotation(annotations, "class declarations");
                validateCopyPolicyClassAnnotations(annotations);
                validateClassModifiers(modifiers);
                Ast.ClassDecl klass = parseClass(modifiers.visibility, modifiers.isAbstract, false, annotations);
                return inverted ? withMarker(klass, INVERTED) : klass;
            }
            if (match(INTERFACE, TRAIT)) {
                Token.Type declarationKind = previous().type();
                modifiers = mergeModifiers(modifiers, parseModifiers());
                validateOnlyVisibilityModifiers(modifiers, "interfaces/traits");
                rejectCallableStructuralAnnotation(annotations, "interface declarations");
                rejectDiscardedDeclarationAnnotations(annotations, "interface declarations");
                return recordVisibility(parseDefinedInterface(modifiers.visibility, declarationKind), modifiers);
            }
            if (match(TYPE)) {
                modifiers = mergeModifiers(modifiers, parseModifiers());
                validateOnlyVisibilityModifiers(modifiers, "type aliases");
                rejectCallableStructuralAnnotation(annotations, "type aliases");
                rejectDiscardedDeclarationAnnotations(annotations, "type aliases");
                return recordVisibility(parseTypeAlias(modifiers.visibility, true), modifiers);
            }
            if (hasDirectStructAttachment()) {
                validateOnlyVisibilityModifiers(modifiers, "attached struct declarations");
                rejectCallableStructuralAnnotation(annotations, "attached struct declarations");
                rejectDiscardedDeclarationAnnotations(annotations, "attached struct declarations");
                return parseDirectStructAttachment(modifiers.visibility);
            }
            // Legacy nested `define` is accepted, but never creates a new
            // scope or changes the callable's public symbol identity.
            if (check(FNC) || check(ROUTINE) || looksLikeReturnFirstCallableHead(true) || looksLikeReceiverlessReturnFirstMethodHead()) {
                return parseDeclarationAfterModifiers(annotations, modifiers);
            }
            if (check(CONST)) {
                parseConstant(annotations, modifiers);
                return null;
            }
            rejectUnimplementedInvertedAggregate();
            throw error(previous(), "expected class, interface, trait, type, fnc, or routine after 'define'");
        }

        Ast.Decl declaration = parseDeclarationAfterModifiers(annotations, modifiers);
        if (declaration != null) return declaration;
        throw error(peek(), "expected function, routine, class, interface, trait, type, or binding declaration");
    }

    private Ast.Decl parseDeclarationAfterModifiers(List<Ast.Annotation> annotations, Modifiers modifiers) {
        rejectUnsupportedAcceleratorSyntax();
        // Allow 'mtd (Actor self) method(...)' without a redundant 'define'.
        // Receivers this file owns were already taken by the root declaration
        // loop. 'mtd' stays contextual, not a new global keyword.
        if (isExternalActorMethodHead()) {
            return parseExternalActorMethod(annotations, modifiers, false);
        }
        if (isLegacyFnSpelling()) {
            throw error(peek(), "functions are declared with 'fnc', not 'fn'");
        }
        if (match(ACTOR, ISOACTOR)) {
            Token actorToken = previous();
            boolean isolated = actorToken.type() == ISOACTOR;
            modifiers = mergeModifiers(modifiers, parseModifiers());

            if (isLegacyFnSpelling()) {
                throw error(peek(), "actor functions are declared with 'actor fnc', not 'actor fn'");
            }
            if (match(FNC)) {
                modifiers = mergeModifiers(modifiers, parseModifiers());
                Ast.ActorKind actorKind = resolveActorKind(actorToken, isolated, modifiers);
                return parseFunction(annotations, modifiers, Ast.CallableKind.FNC, actorKind);
            }
            if (match(ROUTINE)) {
                modifiers = mergeModifiers(modifiers, parseModifiers());
                Ast.ActorKind actorKind = resolveActorKind(actorToken, isolated, modifiers);
                return parseFunction(annotations, modifiers, Ast.CallableKind.ROUTINE, actorKind);
            }

            Ast.ActorKind actorKind = resolveActorKind(actorToken, isolated, modifiers);
            if (modifiers.async || modifiers.suspends || modifiers.generator || modifiers.structural || modifiers.nonLexical || modifiers.trapped
                    || modifiers.isStatic || modifiers.isAbstract) {
                throw error(actorToken, "actor class declarations accept only visibility and actor-kind modifiers");
            }
            rejectCallableStructuralAnnotation(annotations, "actor class declarations");
            rejectDiscardedDeclarationAnnotations(annotations, "actor class declarations");
            return recordVisibility(parseActorClass(actorKind, modifiers.visibility), modifiers);
        }
        if (match(FNC)) {
            modifiers = mergeModifiers(modifiers, parseModifiers());
            if (match(ACTOR, ISOACTOR)) {
                Token actorToken = previous();
                boolean isolated = actorToken.type() == ISOACTOR;
                modifiers = mergeModifiers(modifiers, parseModifiers());
                Ast.ActorKind actorKind = resolveActorKind(actorToken, isolated, modifiers);
                return parseFunction(annotations, modifiers, Ast.CallableKind.FNC, actorKind);
            }
            if (modifiers.shared || modifiers.untrusted) {
                throw error(previous(), "'shared'/'untrusted' must modify an actor declaration");
            }
            return parseFunction(annotations, modifiers, Ast.CallableKind.FNC);
        }
        if (match(ROUTINE)) {
            modifiers = mergeModifiers(modifiers, parseModifiers());
            if (match(ACTOR, ISOACTOR)) {
                Token actorToken = previous();
                boolean isolated = actorToken.type() == ISOACTOR;
                modifiers = mergeModifiers(modifiers, parseModifiers());
                Ast.ActorKind actorKind = resolveActorKind(actorToken, isolated, modifiers);
                return parseFunction(annotations, modifiers, Ast.CallableKind.ROUTINE, actorKind);
            }
            if (modifiers.shared || modifiers.untrusted) {
                throw error(previous(), "'shared'/'untrusted' must modify an actor declaration");
            }
            return parseFunction(annotations, modifiers, Ast.CallableKind.ROUTINE);
        }
        // Return-type-first declarations are ordinary free/module fnc values,
        // not a new callable kind. The marker is checked by the lexer.
        if (looksLikeReturnFirstCallableHead(true) || looksLikeReceiverlessReturnFirstMethodHead()) {
            if (looksLikeReceiverlessReturnFirstMethodHead()) advance();
            if (modifiers.shared || modifiers.untrusted || modifiers.isStatic) {
                throw error(peek(), "return-first free fnc cannot carry actor/static modifiers");
            }
            return parseFunction(annotations, modifiers, Ast.CallableKind.FNC);
        }
        if (modifiers.generator) {
            if (!modifiers.generatorStarred) {
                throw error(peek(),
                        "bare generator declarations require 'gen*' or 'generator*'; "
                                + "legacy 'generator' must modify fnc/routine");
            }
            if (modifiers.shared || modifiers.untrusted) {
                throw error(previous(), "'shared'/'untrusted' must modify an actor declaration");
            }
            return parseFunction(annotations, modifiers, Ast.CallableKind.FNC);
        }
        if (match(CONTRACT)) {
            validateOnlyVisibilityModifiers(modifiers, "contracts");
            rejectCallableStructuralAnnotation(annotations, "contract declarations");
            rejectDiscardedDeclarationAnnotations(annotations, "contract declarations");
            return recordVisibility(parseContract(modifiers.visibility), modifiers);
        }
        if (match(INTERFACE, TRAIT)) {
            Token.Type declarationKind = previous().type();
            validateOnlyVisibilityModifiers(modifiers, "interfaces/traits");
            rejectCallableStructuralAnnotation(annotations, "interface/trait declarations");
            rejectDiscardedDeclarationAnnotations(annotations, "interface/trait declarations");
            return recordVisibility(parseDefinedInterface(modifiers.visibility, declarationKind), modifiers);
        }
        if (match(TYPE)) {
            modifiers = mergeModifiers(modifiers, parseModifiers());
            validateOnlyVisibilityModifiers(modifiers, "type aliases");
            rejectCallableStructuralAnnotation(annotations, "type aliases");
            rejectDiscardedDeclarationAnnotations(annotations, "type aliases");
            return recordVisibility(parseTypeAlias(modifiers.visibility, false), modifiers);
        }
        if (isBindingKind(peek().type())) {
            validateOnlyVisibilityModifiers(modifiers, "module bindings");
            return parseModuleBinding(annotations, modifiers.visibility);
        }
        return null;
    }

    private Ast.ActorKind resolveActorKind(Token actorToken, boolean isolated, Modifiers modifiers) {
        if (isolated && (modifiers.shared || modifiers.untrusted)) {
            throw error(
                    actorToken,
                    "'shared/untrusted isoactor' is contradictory; use either shared actor, untrusted actor, or isoactor");
        }
        if (modifiers.shared && modifiers.untrusted) {
            throw error(actorToken, "an actor cannot be both shared and untrusted");
        }
        if (modifiers.untrusted) return Ast.ActorKind.UNTRUSTED;
        return isolated ? Ast.ActorKind.PRIVATE : Ast.ActorKind.SHARED;
    }

    private Ast.FunctionDecl parseFunction(List<Ast.Annotation> annotations, Modifiers modifiers, Ast.CallableKind kind) {
        return parseFunction(annotations, modifiers, kind, Ast.ActorKind.NONE);
    }

    /** A parsed extension whose receiver awaits the rest of the file. */
    private record PendingExtension(Token head, Ast.TypeRef receiver, boolean mutable) { }

    private final java.util.IdentityHashMap<Ast.Decl, PendingExtension> pendingExtensions =
            new java.util.IdentityHashMap<>();

    /** {@code [pub] extension mtd (T self) name(...)}: a function whose first parameter is self. */
    private Ast.FunctionDecl parseExtension(List<Ast.Annotation> annotations, Modifiers modifiers) {
        Token head = advance(); // contextual extension
        advance(); // contextual mtd
        if (!annotations.isEmpty() || modifiers.async || modifiers.suspends || modifiers.generator
                || modifiers.structural || modifiers.nonLexical || modifiers.trapped || modifiers.isStatic
                || modifiers.isAbstract || modifiers.shared || modifiers.untrusted) {
            throw error(head, "E_UNSUPPORTED: this compiler accepts only 'pub' before 'extension mtd'");
        }
        consume(LPAREN, "expected '(' before the extension receiver");
        boolean mutable = match(MUT);
        Ast.TypeRef receiver;
        if (mutable || check(SELF)) {
            consume(SELF, "an extension receiver must be named 'self'");
            consume(COLON, "expected ':' and the receiver type after 'self'");
            receiver = parseTypeRef();
        } else {
            receiver = parseTypeRef();
            consume(SELF, "an extension receiver must be written out and named 'self': extension mtd (T self) name(...)");
        }
        consume(RPAREN, "expected ')' after the extension receiver");
        // A taken name is the more useful report when the signature does not parse either.
        String builtin = mutable ? null : dev.oreslang.ast.ExtensionMethods.builtin(receiver);
        if (builtin != null && check(IDENT) && checkNext(LPAREN)) {
            try {
                dev.oreslang.ast.ExtensionMethods.requireFreeName(builtin, peek().lexeme());
            } catch (IllegalArgumentException refused) {
                throw error(head, refused.getMessage());
            }
        }
        Ast.FunctionDecl fn = parseFunction(List.of(), modifiers, Ast.CallableKind.FNC);
        if (!fn.genericParameters().isEmpty() || fn.async() || fn.suspends() || fn.generator()) {
            throw error(head, "E_UNSUPPORTED: this compiler does not support generic, suspending or generator extensions");
        }
        if (dev.oreslang.ast.ExtensionMethods.mentions(fn.body(), "arguments")) {
            // It would hold self as well, which no written parameter list shows.
            throw error(head, "E_UNSUPPORTED: this compiler does not support 'arguments' in an extension");
        }
        Ast.FunctionDecl extension = withReceiver(fn, receiver);
        pendingExtensions.put(extension, new PendingExtension(head, receiver, mutable));
        return recordVisibility(extension, modifiers);
    }

    private static Ast.FunctionDecl withReceiver(Ast.FunctionDecl fn, Ast.TypeRef receiver) {
        boolean first = !dev.oreslang.ast.ExtensionMethods.isExtension(fn.name());
        List<Ast.Param> params = new ArrayList<>();
        params.add(new Ast.Param(receiver, "self"));
        params.addAll(first ? fn.parameters() : fn.parameters().subList(1, fn.parameters().size()));
        return new Ast.FunctionDecl(first ? dev.oreslang.ast.ExtensionMethods.functionName(fn.name()) : fn.name(),
                fn.kind(), fn.visibility(), fn.async(), fn.suspends(), fn.generator(), fn.structural(),
                fn.nonLexical(), fn.trapped(), fn.actorKind(), fn.genericParameters(), params, fn.returnType(),
                fn.annotations(), fn.body(), fn.genericSpecs(), fn.effects());
    }

    /** Declaration rules D1 to D4 and D6, which need every declaration of the file. */
    private void resolveExtensions(List<Ast.Decl> declarations, List<Ast.ImportDecl> imports) {
        if (pendingExtensions.isEmpty()) return;
        java.util.Set<String> functions = new java.util.HashSet<>(externalFunctions.keySet());
        for (Ast.Decl declaration : declarations) {
            if (declaration instanceof Ast.FunctionDecl fn && !pendingExtensions.containsKey(fn)) functions.add(fn.name());
        }
        java.util.Map<String, Token> names = new java.util.HashMap<>();
        for (int i = 0; i < declarations.size(); i++) {
            PendingExtension pending = pendingExtensions.get(declarations.get(i));
            if (pending == null) continue;
            Ast.FunctionDecl fn = (Ast.FunctionDecl) declarations.get(i);
            String name = dev.oreslang.ast.ExtensionMethods.methodName(fn.name());
            try {
                String receiver = dev.oreslang.ast.ExtensionMethods.receiver(
                        pending.receiver(), pending.mutable(), declarations, imports);
                dev.oreslang.ast.ExtensionMethods.requireFreeName(receiver, name);
                declarations.set(i, recordExplicitPrivacy(fn, withReceiver(fn, Ast.TypeRef.simple(receiver))));
            } catch (IllegalArgumentException refused) {
                throw error(pending.head(), refused.getMessage());
            }
            Token previous = names.putIfAbsent(name, pending.head());
            if (previous != null || functions.contains(name)) {
                throw error(pending.head(), "E_DUPLICATE: '" + name + "' is already declared in this file"
                        + (previous == null ? " as a function" : " as an extension at " + previous.line() + ":" + previous.column())
                        + "; a file has one extension or function of a name");
            }
        }
    }

    private Ast.Decl recordExplicitPrivacy(Ast.Decl before, Ast.Decl after) {
        if (explicitlyPrivate.contains(before)) explicitlyPrivate.add(after);
        return after;
    }

    private Ast.FunctionDecl parseFunction(
            List<Ast.Annotation> annotations,
            Modifiers modifiers,
            Ast.CallableKind kind,
            Ast.ActorKind actorKind) {
        // Canonical generator head `fnc *gen name(...)`, equivalent to `gen* fnc name`.
        if (check(STAR) && current + 1 < tokens.size()
                && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 1).lexeme().equals("gen")) {
            if (modifiers.generator) throw error(peek(), "duplicate generator modifier");
            advance();
            advance();
            Modifiers m = modifiers;
            modifiers = new Modifiers(m.visibility(), m.visibilitySeen(), m.async(), m.suspends(),
                    true, true, m.structural(), m.nonLexical(), m.trapped(), m.isStatic(),
                    m.isAbstract(), m.shared(), m.untrusted());
        }
        if (modifiers.isStatic) throw error(previous(), "'static fnc' is only valid inside a class");
        if (modifiers.isAbstract) throw error(previous(), "top-level/module callables cannot be abstract");
        if (modifiers.trapped && modifiers.generator) {
            throw error(previous(), "trap generator fnc/routine is not enabled until trap spans generator suspension");
        }
        if (modifiers.trapped && actorKind != Ast.ActorKind.NONE) {
            throw error(previous(), "trap actor callables are not enabled until actor supervision preserves the trap effect");
        }
        CallableStructural structural = normalizeCallableStructural(annotations, modifiers.structural);
        annotations = structural.annotations();
        // Wrapped return type syntax is ordinary free-callable only until actor lifecycle lookahead supports it.
        boolean angleReturn = check(LT);
        if (angleReturn && actorKind != Ast.ActorKind.NONE) {
            throw error(peek(), "angle-bracket return types are not yet admitted in actor callables");
        }
        Ast.TypeRef prefixReturnType = parseReturnFirstTypeIfPresent(actorKind == Ast.ActorKind.NONE);
        String name = consumeCallableName("expected callable name");
        List<String> lifetimeBinders = new ArrayList<>();
        List<Ast.GenericParameter> specs = parseGenericParameterSpecs(lifetimeBinders);
        List<String> generics = specs.stream().map(Ast.GenericParameter::name).toList();

        if (match(EQUAL)) {
            if (!lifetimeBinders.isEmpty()) throw error(previous(), "E_LIFETIME: lifetime selector requires a typed parameter list");
            if (prefixReturnType != null) {
                throw error(previous(), "return-first declarations require a parameter list and callable body");
            }
            consume(PIPE, "lambda-style callable declarations use '= |Type name, ...| -> [ReturnType] { ... }'");
            List<Ast.Param> params = parseDeclaredPipeParameters();
            consume(PIPE, "expected closing '|' in lambda-style callable declaration");
            consume(ARROW, "lambda-style callable declarations use the slim arrow '->'");
            Ast.TypeRef returnType = check(LBRACE)
                    ? omittedNamedCallableReturn()
                    : parseTypeRef();
            Ast.EffectSpec effects = parseCheckedEffects();
            List<Ast.Stmt> body = parseBlock();
            return recordVisibility(new Ast.FunctionDecl(name, kind, modifiers.visibility, modifiers.async, modifiers.suspends, modifiers.generator, structural.enabled(), modifiers.nonLexical, modifiers.trapped, actorKind,
                    generics, settleMutParameters(params, body), returnType, annotations, body, specs, effects), modifiers);
        }

        consume(LPAREN, "expected '(' after callable name or '=' for lambda-style declaration");
        parsingNamedLifetimeSignature = !lifetimeBinders.isEmpty();
        java.util.Set<String> structuralNames = structuralAnnotationNames(annotations);
        List<Ast.Param> params = applyStructuralAnnotations(parseParametersUntil(RPAREN, structuralNames), annotations);
        consume(RPAREN, "expected ')' after parameters");
        boolean arrowReturn = check(ARROW);
        Ast.TypeRef returnType = prefixReturnType == null
                ? parseReturnType(annotations)
                : validateReturnFirstType(prefixReturnType, annotations);
        parsingNamedLifetimeSignature = false;
        Ast.NamedLifetimeContract lifetimeContract = null;
        if (!lifetimeBinders.isEmpty()) {
            if (prefixReturnType != null) throw error(previous(), "E_LIFETIME: lifetime selector requires a result annotation after its parameters");
            java.util.Map<String, String> regions = new java.util.LinkedHashMap<>();
            List<Ast.Param> normalized = new ArrayList<>();
            for (Ast.Param param : params) {
                if (param.type() != null && param.type().equals(Ast.TypeRef.simple("bool"))) {
                    normalized.add(param);
                    continue;
                }
                String region = namedBorrowRegion(param.type(), lifetimeBinders);
                regions.put(param.name(), region);
                normalized.add(new Ast.Param(Ast.TypeRef.borrowed(param.type().arguments().getFirst(), false),
                        param.name(), param.structural(), param.mutable(), param.consuming()));
            }
            String resultRegion = namedBorrowRegion(returnType, lifetimeBinders);
            returnType = Ast.TypeRef.borrowed(returnType.arguments().getFirst(), false);
            params = List.copyOf(normalized);
            lifetimeContract = new Ast.NamedLifetimeContract(lifetimeBinders, regions, resultRegion);
        }
        Ast.EffectSpec effects = parseCheckedEffects();
        // Canonical capability clause `using io, suspend, ...` before the body:
        // a declaration of the authorities used. Isolate policy still grants
        // or denies each capability at run time.
        if (isContextualIdentifier("using") && checkNext(IDENT)) {
            advance();
            do consume(IDENT, "expected capability name after 'using'"); while (match(COMMA));
        }
        if (!modifiers.generator && returnType != null && returnType.arguments().size() == 1
                && (returnType.name().equals("Generator") || returnType.name().equals("AsyncGenerator"))
                && bodyAheadYields()) {
            // Canonical `fnc f(): Generator<T>` / `suspends fnc f(): AsyncGenerator<T>`
            // with `yield` in its body is a generator (no separate *gen marker).
            Modifiers m = modifiers;
            boolean asyncGenerator = returnType.name().equals("AsyncGenerator");
            modifiers = new Modifiers(m.visibility(), m.visibilitySeen(),
                    m.async() || (asyncGenerator && m.suspends()), asyncGenerator ? false : m.suspends(),
                    true, true, m.structural(), m.nonLexical(), m.trapped(), m.isStatic(),
                    m.isAbstract(), m.shared(), m.untrusted());
        }
        if (modifiers.generator && modifiers.suspends) {
            // A suspending generator is one protocol (AsyncIterator) in every spelling:
            // `susp gen*`, `async gen*`, `async generator`.
            Modifiers m = modifiers;
            modifiers = new Modifiers(m.visibility(), m.visibilitySeen(), true, false,
                    true, m.generatorStarred(), m.structural(), m.nonLexical(), m.trapped(), m.isStatic(),
                    m.isAbstract(), m.shared(), m.untrusted());
        }
        List<Ast.Stmt> body;
        if (prefixReturnType == null && !arrowReturn && match(ARROW)) {
            if (actorKind != Ast.ActorKind.NONE || modifiers.generator) {
                throw error(previous(), "inline expression body requires an ordinary non-generator callable");
            }
            body = parseInlineCallableExpressionBody();
        } else {
            body = prefixReturnType != null
                    ? parseReturnFirstCallableBody(!effects.isEmpty())
                    : parseFreeCallableBody(arrowReturn && actorKind == Ast.ActorKind.NONE);
        }
        // Chapter 27, one-input elision. Represent a direct field result
        // as an ordinary read loan. Type and ownership analysis must still
        // resolve the field and check every use of the caller's place.
        if (lifetimeContract == null && returnType != null && returnType.name().equals("Borrow")
                && !returnType.inferArguments() && returnType.arguments().size() == 1
                && kind == Ast.CallableKind.FNC && actorKind == Ast.ActorKind.NONE
                && !modifiers.async && !modifiers.suspends && !modifiers.generator
                && !modifiers.trapped && !structural.enabled() && generics.isEmpty()
                && params.size() == 1 && body.size() == 1
                && body.getFirst() instanceof Ast.ReturnStmt returned
                && returned.value() instanceof Ast.MemberExpr field
                && field.receiver() instanceof Ast.NameExpr root) {
            Ast.Param input = params.getFirst();
            if (!input.mutable() && !input.consuming() && !input.structural() && input.receives() == null
                    && input.type() != null && !input.type().inferArguments()
                    && !input.type().mutableBorrow() && input.name().equals(root.name())) {
                Ast.TypeRef type = input.type().isBorrow()
                        ? input.type() : Ast.TypeRef.borrowed(input.type(), false);
                params = List.of(new Ast.Param(type, input.name(), false, false));
                returnType = Ast.TypeRef.borrowed(returnType.arguments().getFirst(), false);
                body = List.of(new Ast.ReturnStmt(new Ast.RuntimeCallExpr("borrow", List.of(field))));
            }
        }
        return recordVisibility(new Ast.FunctionDecl(name, kind, modifiers.visibility, modifiers.async, modifiers.suspends, modifiers.generator, structural.enabled(), modifiers.nonLexical, modifiers.trapped, actorKind, generics, settleMutParameters(params, body),
                returnType, annotations, body, specs, effects, lifetimeContract), modifiers);
    }

    /**
     * A type-first callable must have the complete form Type <- name(...)
     * or Type• name(...). Both markers lower to the existing typed callable
     * AST. Lookahead restores the cursor even on malformed generic types.
     */
    // Recognize <- only in declaration context. In expressions the same
    // unspaced characters mean '<' followed by unary '-', so the lexer
    // must continue emitting LT and MINUS as separate tokens.
    private boolean isAdjacentReturnFirstArrow() {
        return check(LT) && checkNext(MINUS)
                && adjacent(tokens.get(current), tokens.get(current + 1));
    }

    private boolean matchReturnFirstMarker() {
        if (match(BULLET)) return true;
        if (isAdjacentReturnFirstArrow()) {
            advance(); // <
            advance(); // -
            return true;
        }
        return false;
    }

    private boolean looksLikeReturnFirstCallableHead() {
        return looksLikeReturnFirstCallableHead(false);
    }

    private boolean looksLikeReturnFirstCallableHead(boolean allowWrapped) {
        int mark = current;
        try {
            boolean wrapped = allowWrapped && match(LT);
            parseTypeRef();
            if (wrapped) {
                consume(GT, "expected '>' after wrapped return type");
                matchReturnFirstMarker();
            } else if (!matchReturnFirstMarker()) return false;
            consumeCallableName("expected callable name after return-first marker");
            parseGenericParameterSpecs();
            return check(LPAREN);
        } catch (IllegalArgumentException malformed) {
            return false;
        } finally {
            current = mark;
        }
    }

    private String peekReturnFirstCallableName() {
        if (!looksLikeReturnFirstCallableHead()) return null;
        int mark = current;
        try {
            parseTypeRef();
            // '<-' consists of two contextual tokens (LT and MINUS).
            // Advancing only once leaves the cursor on MINUS, allowing
            // return-first actor lifecycle names to bypass their CONTROL
            // admission gate. Consume the complete validated marker.
            if (!matchReturnFirstMarker()) {
                throw error(peek(), "malformed return-first callable marker");
            }
            return peek().lexeme();
        } finally {
            current = mark;
        }
    }

    private Ast.TypeRef parseReturnFirstTypeIfPresent() {
        return parseReturnFirstTypeIfPresent(false);
    }

    private Ast.TypeRef parseReturnFirstTypeIfPresent(boolean allowWrapped) {
        if (!looksLikeReturnFirstCallableHead(allowWrapped)) return null;
        boolean wrapped = allowWrapped && match(LT);
        Ast.TypeRef type = parseTypeRef();
        if (wrapped) {
            consume(GT, "expected '>' after wrapped return type");
            matchReturnFirstMarker();
            return type;
        }
        if (!matchReturnFirstMarker()) {
            throw error(peek(), "return-first callable requires '<-' or '•'");
        }
        return type;
    }

    private boolean looksLikeReceiverlessReturnFirstMethodHead() {
        if (!isContextualIdentifier("mtd")) return false;
        if (checkNext(LT) && adjacent(tokens.get(current), tokens.get(current + 1))) return false;
        int mark = current;
        try {
            advance();
            return looksLikeReturnFirstCallableHead(true);
        } finally {
            current = mark;
        }
    }

    private Ast.TypeRef validateReturnFirstType(Ast.TypeRef type, List<Ast.Annotation> annotations) {
        if (check(COLON) || check(ARROW) || check(FAT_ARROW)) {
            throw error(peek(), "return-first callable cannot declare a second return type");
        }
        boolean annotated = annotations.stream().anyMatch(a -> a.name().equals("Ret"));
        // The return-first prefix already supplies the mandatory return
        // annotation. Do not ask the ordinary suffix parser to infer void.
        Ast.TypeRef annotationType = annotated ? parseReturnType(annotations) : type;
        if (annotated && !sameType(type, annotationType)) {
            throw error(previous(), "@Ret type and return-first declared type disagree");
        }
        return type.equals(Ast.TypeRef.simple("this")) ? Ast.TypeRef.receiver() : type;
    }

    /**
     * Return-first headers preserve the ordinary callable body families.
     * Braces are a complete block; contextual begin/end and bare statements/end
     * are both explicit end-terminated bodies with ordinary (non-tail-return)
     * statement semantics. Neither marker, '<-' nor U+2022 BULLET, changes
     * lexical scope, effects or the callable's declared return type.
     */
    private List<Ast.Stmt> parseReturnFirstCallableBody(boolean inlineEffects) {
        if (check(LBRACE)) return parseBlock();
        // Retain optional begin; :: is the other exact delimiter after a
        // complete checked effect list. Both use explicit statement returns,
        // never a legacy comma-tail implicit result.
        boolean explicitBegin = matchContextualKeyword("begin");
        boolean explicitColonColon = !explicitBegin && match(DOUBLE_COLON);
        if (inlineEffects && !explicitBegin && !explicitColonColon) {
            throw error(peek(), "return-first effects require begin, :: or braces before the body");
        }
        if (explicitColonColon && (check(LBRACE) || !isImplicitNewlineTerminator())) {
            throw error(peek(), "return-first :: requires statements/end on a later physical line");
        }
        localTypeScopes.push(new java.util.HashSet<>());
        try {
            List<Ast.Stmt> body = parseUntil(END);
            consume(END, "expected 'end' after return-first callable body");
            match(DOT, SEMICOLON);
            return body;
        } finally {
            localTypeScopes.pop();
        }
    }

    /** Contextual mtd accepts both receiver-first and name-first declarations. */
    /** A bare `name(...): T { ... }` interface member is a trait default, not a signature. */
    private boolean bareInterfaceMemberHasBody() {
        int depth = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN || type == LT) depth++;
            else if ((type == RPAREN || type == GT) && depth > 0) depth--;
            else if (depth == 0 && (type == SEMICOLON || type == END || type == EOF)) return false;
            else if (depth == 0 && type == LBRACE) return true;
        }
        return false;
    }

    /** True before {@code mtd (self: Owner)} and before a receiver that {@link #typeFirstReceiverAhead} accepts. */
    private boolean outsideMethodAhead(int from, int to, boolean actors) {
        if (!isContextualIdentifier("mtd") || !checkNext(LPAREN) || current + 3 >= tokens.size()) return false;
        int at = current + 2;
        return tokens.get(at).type() == SELF || tokens.get(at).type() == MUT && tokens.get(at + 1).type() == SELF
                || typeFirstReceiverAhead(from, to, actors);
    }

    /**
     * `mtd (Owner self)`, `mtd (mut Owner self)` or `mtd (Owner)` whose Owner is defined
     * between the two tokens. With an Owner from another file the method stays on the
     * cross-file binding path, and so does a method of an actor in a module.
     */
    private boolean typeFirstReceiverAhead(int from, int to, boolean actors) {
        int at = current + 2;
        boolean writable = tokens.get(at).type() == MUT;
        if (writable) at++;
        if (at + 2 >= tokens.size() || tokens.get(at).type() != IDENT) return false;
        String owner = tokens.get(at).lexeme();
        if (tokens.get(at + 1).type() == LT) {
            do at += 2; while (at + 1 < tokens.size() && tokens.get(at).type() == IDENT && tokens.get(at + 1).type() == COMMA);
            if (at + 3 >= tokens.size() || tokens.get(at).type() != IDENT || tokens.get(at + 1).type() != GT) return false;
            at++;
        }
        boolean named = tokens.get(at + 1).type() == SELF && tokens.get(at + 2).type() == RPAREN;
        if (!named && (writable || tokens.get(at + 1).type() != RPAREN)) return false;
        for (int i = Math.max(from, 1); i + 1 < to; i++) {
            Token.Type kind = tokens.get(i).type();
            if ((kind != CLASS && (kind != ACTOR || !actors)) || !tokens.get(i + 1).lexeme().equals(owner)) continue;
            if (tokens.get(i - 1).lexeme().equals("on")) continue; // define state on actor Owner
            int end = i + 2;
            while (end < tokens.size() && tokens.get(end).type() != SEMICOLON
                    && tokens.get(end).type() != AS && tokens.get(end).type() != LBRACE) end++;
            if (end < tokens.size() && tokens.get(end).type() != SEMICOLON
                    && !(tokens.get(end).type() == AS && end + 2 < tokens.size()
                        && tokens.get(end + 1).type() == IDENT && tokens.get(end + 2).type() == SEMICOLON)) return true;
        }
        return false;
    }

    /** The first token after the module that is being read, or an earlier one that starts another module. */
    private int moduleEnd() {
        int at = current;
        while (at < tokens.size() && tokens.get(at).type() != MODULE) at++;
        return at;
    }

    /**
     * {@code mtd (self: Owner) name(...)} or {@code mtd (Owner self) name(...)}: an ordinary
     * instance method of the class or actor Owner. With {@code mut} it may write the object,
     * without it may not, and {@code mtd (Owner)} leaves that to the body, as a method without
     * a written receiver does. A receiver of a generic class repeats its type parameters.
     */
    private OutsideMethod parseOutsideMethod(List<Ast.Annotation> annotations, Modifiers modifiers) {
        Token head = advance(); // contextual mtd
        consume(LPAREN, "expected '(' before out-of-line method receiver");
        boolean writable = match(MUT);
        boolean readonly = !writable;
        boolean typeFirst = check(IDENT);
        if (!typeFirst) {
            if (!match(SELF)) throw error(peek(), "out-of-line method receiver must be named 'self'");
            consume(COLON, "expected ':' after receiver name");
        }
        String owner = consumeTypeDeclarationName("expected receiver class name");
        List<String> typeParameters = new ArrayList<>();
        if (match(LT)) {
            do typeParameters.add(consumeTypeDeclarationName("expected a type parameter of the receiver class"));
            while (match(COMMA));
            consume(GT, "expected '>' after the type parameters of the receiver class");
        }
        if (typeFirst) {
            if (!writable && check(RPAREN)) readonly = false;
            else consume(SELF, "out-of-line method receiver must be named 'self'");
        }
        consume(RPAREN, "expected ')' after out-of-line method receiver");
        Ast.MethodDecl method = parseMethod(annotations, modifiers);
        if (readonly && method.annotations().stream().noneMatch(a -> a.name().equals("$ReadonlySelf"))) {
            List<Ast.Annotation> promised = new ArrayList<>(method.annotations());
            promised.add(new Ast.Annotation("$ReadonlySelf", List.of()));
            method = new Ast.MethodDecl(method.name(), method.visibility(), method.isStatic(), method.isAbstract(),
                    method.async(), method.suspends(), method.structural(), method.explicitReceiverType(),
                    method.genericParameters(), method.parameters(), method.returnType(), promised,
                    method.body(), method.effects(), method.critical());
        }
        return new OutsideMethod(owner, typeParameters, method, head);
    }

    private boolean isExternalActorMethodHead() {
        return isContextualIdentifier("mtd")
                && current + 1 < tokens.size()
                && (tokens.get(current + 1).type() == LPAREN
                    || (current + 2 < tokens.size()
                        && tokens.get(current + 1).type() == IDENT
                        && tokens.get(current + 2).type() == LPAREN));
    }

    private Ast.ExternalActorMethodDecl parseExternalActorMethod(
            List<Ast.Annotation> annotations, Modifiers modifiers, boolean runtimeExternal) {
        validateOnlyVisibilityModifiers(modifiers, "external actor receiver methods");
        rejectCallableStructuralAnnotation(annotations, "external actor receiver methods");
        rejectDiscardedDeclarationAnnotations(annotations, "external actor receiver methods");
        consumeContextualIdentifier("mtd", "expected external receiver method declaration");
        // The canonical form is 'define mtd (Worker w) update(...): void'.
        // Keep the earlier 'define mtd update(Worker w)(...): void' as
        // a compatibility spelling; both produce one identical typed AST.
        boolean receiverFirst = check(LPAREN);
        String name = receiverFirst ? null
                : consumeCallableName("expected external actor method name");
        consume(LPAREN, "external receiver method requires '(Actor receiver)'");
        Ast.TypeRef receiverType = parseTypeRef();
        if (receiverType.inferArguments() || !receiverType.arguments().isEmpty()
                || receiverType.isBorrow()) {
            throw error(previous(), "external receiver must be a non-generic nominal actor");
        }
        String receiverName = match(SELF) ? "self"
                : consume(IDENT, "expected external receiver binding name").lexeme();
        consume(RPAREN, "expected ')' after external actor receiver");
        if (receiverFirst) {
            name = consumeCallableName("expected external actor method name after receiver");
        }
        if (isStateAccessIntrinsic(name) || java.util.Set.of("on_panic", "on_throw", "on_raise",
                "on_recover").contains(name)) {
            throw error(previous(), "external actor receiver cannot declare compiler-owned or CONTROL hooks");
        }
        consume(LPAREN, "expected '(' before external receiver method parameters");
        List<Ast.Param> parameters = withoutDefaults(parseParametersUntil(RPAREN), "an actor receiver method");
        consume(RPAREN, "expected ')' after external receiver method parameters");
        if (parameters.stream().anyMatch(p -> p.structural()
                || p.name().equals(receiverName))) {
            throw error(previous(), "external receiver methods cannot use structural parameters "
                    + "or shadow the receiver binding");
        }
        Ast.TypeRef returns = match(FAT_ARROW, COLON)
                ? parseTypeRef() : omittedNamedCallableReturn();
        if (!parseCheckedEffects().isEmpty()) {
            throw error(previous(), "external receiver effects require checked actor-effect lowering");
        }
        List<Ast.Stmt> body = parseBlock();
        return new Ast.ExternalActorMethodDecl(
                receiverType.name(), receiverName, name,
                modifiers.visibility, parameters, returns, body, runtimeExternal);
    }

    // The explicit body arrow after a colon result uses the ordinary checked
    // return AST. A literal semicolon belongs to this declaration, not the
    // next member. Braced and return-first forms retain their own parsers.
    private List<Ast.Stmt> parseInlineCallableExpressionBody() {
        Ast.Expr value = parseExpression();
        consume(SEMICOLON, "expected ';' after inline callable expression body");
        return List.of(new Ast.ReturnStmt(value));
    }

    /** Free/module functions may use '-> Type' then newline/end or '::' body/end. */
    private List<Ast.Stmt> parseFreeCallableBody(boolean arrowReturn) {
        if (check(LBRACE) || !arrowReturn) return parseBlock();
        boolean explicit = match(DOUBLE_COLON);
        if (attoCallableVersion != null &&
                (explicit || attoCallableVersion == AttoCallableVersion.V1))
            return parseVersionedCommaTailBody();
        if (!explicit && attoCallableVersion == null && !isImplicitNewlineTerminator()) {
            throw error(peek(), "end-delimited callable needs a newline or '::' after its return type");
        }
        if (attoCallableVersion != null) {
            // Versioned v2 statement bodies keep their original grammar (no comma items).
            localTypeScopes.push(new java.util.HashSet<>());
            try {
                List<Ast.Stmt> body = parseUntil(END);
                consume(END, "expected 'end' after callable body");
                return body;
            } finally {
                localTypeScopes.pop();
            }
        }
        return parseEndDelimitedCallableBody("callable");
    }

    /** True when the brace body starting at the cursor contains its own `yield`. */
    private boolean bodyAheadYields() {
        if (!check(LBRACE)) return false;
        int depth = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LBRACE) depth++;
            else if (type == RBRACE && --depth == 0) return false;
            else if (type == YIELD) return true;
        }
        return false;
    }

    /** While true, ',' also terminates a statement (canonical comma bodies). */
    private boolean commaBodyMode;

    /**
     * Canonical end-delimited callable body: items are statements separated
     * by ';', newlines or ','; a final expression item is the callable's
     * result, e.g. `fnc f() -> int  let int x = 3, x + 2  end`.
     */
    private List<Ast.Stmt> parseEndDelimitedCallableBody(String what) {
        localTypeScopes.push(new java.util.HashSet<>());
        boolean outerCommaBody = commaBodyMode;
        commaBodyMode = true;
        try {
            List<Ast.Stmt> body = new ArrayList<>(parseUntil(END));
            consume(END, "expected 'end' after " + what + " body");
            if (!body.isEmpty() && body.getLast() instanceof Ast.ExprStmt last
                    && !(last.expression() instanceof Ast.AssignExpr)
                    && !(last.expression() instanceof Ast.CallExpr)
                    && !(last.expression() instanceof Ast.ChannelOpExpr)) {
                body.set(body.size() - 1, new Ast.ReturnStmt(last.expression()));
            }
            return body;
        } finally {
            commaBodyMode = outerCommaBody;
            localTypeScopes.pop();
        }
    }

    /** Restricted, executable pure expression sequence. The enclosing
     * checker/runtime still checks calls and types; declarations, statement
     * effects and nested control-flow are deliberately not flattened.
     * Commas inside call arguments are consumed by parseExpression and cannot
     * masquerade as body separators. */
    private List<Ast.Stmt> parseVersionedCommaTailBody() {
        localTypeScopes.push(new java.util.HashSet<>());
        try {
            List<Ast.Stmt> body = new ArrayList<>();
            for (int count = 0; count < 1024; ++count) {
                if (check(END) || check(EOF) || check(COMMA))
                    throw error(peek(), "E_SYNTAX: missing comma-body expression");
                if (check(LET) || check(VAL) || check(CONST)
                        || check(RETURN) || check(CARET))
                    throw error(peek(), "E_UNSUPPORTED: versioned comma body currently requires checked expression items");
                Ast.Expr value = parseExpression();
                if (match(COMMA)) {
                    if (check(END) || check(EOF) || check(COMMA))
                        throw error(peek(), "E_SYNTAX: empty/trailing comma-body item");
                    body.add(new Ast.ExprStmt(value));
                    continue;
                }
                if (check(SEMICOLON))
                    throw error(peek(), "E_SYNTAX: comma body uses ',' not ';'");
                body.add(new Ast.ReturnStmt(value));
                consume(END, "expected 'end' after versioned comma body");
                return List.copyOf(body);
            }
            throw error(peek(), "E_SOURCE_LIMIT: comma body exceeds 1024 items");
        } finally {
            localTypeScopes.pop();
        }
    }

    private Ast.ClassDecl parseClass(
            Ast.Visibility visibility,
            boolean isAbstract,
            boolean filePrivateScope,
            List<Ast.Annotation> classAnnotations) {
        ElementParameters outer = elementParameters;
        try {
            String name = consumeTypeDeclarationName("expected class name");
            List<String> generics = parseGenericParameters();
            elementParameters = new ElementParameters(generics);
            Ast.ClassDecl klass = parseClassAfter(name, generics, visibility, isAbstract, filePrivateScope, classAnnotations);
            return withElementParameters(klass, elementParameters);
        } finally {
            elementParameters = outer;
        }
    }

    private Ast.ClassDecl parseClassAfter(
            String name,
            List<String> generics,
            Ast.Visibility visibility,
            boolean isAbstract,
            boolean filePrivateScope,
            List<Ast.Annotation> classAnnotations) {
        List<Ast.TypeRef> parents = match(EXTENDS) ? parseTypeRefList() : List.of();
        List<Ast.TypeRef> interfaces = match(IMPLEMENTS, IMPL) ? parseTypeRefList() : List.of();
        consume(AS, "expected 'as' after class header");
        // Also accept 'class Name as implements Trait<T> as ... end'.
        // The first 'as' always opens the class declaration header.
        if (match(IMPLEMENTS, IMPL)) {
            if (!interfaces.isEmpty()) {
                throw error(previous(), "class cannot declare 'implements' both before and after 'as'");
            }
            interfaces = parseTypeRefList();
            consume(AS, "expected 'as' after class implements clause");
        }
        boolean braceStyle = match(LBRACE);
        Token.Type classTerminator = braceStyle ? RBRACE : END;
        List<Ast.FieldDecl> fields = new ArrayList<>();
        List<Ast.MethodDecl> methods = new ArrayList<>();
        Ast.ConstructorDecl constructor = null;
        java.util.Set<String> deferredFinals = new java.util.LinkedHashSet<>();
        boolean bareBlank = false;

        while (!check(classTerminator) && !check(EOF)) {
            List<Ast.Annotation> annotations = parseAnnotations();
            Modifiers mods = parseModifiers(false, true);

            // Nested members never require `define`, but admit either legacy
            // modifier ordering so formatting is not a prerequisite to parsing.
            if (match(DEFINE)) {
                mods = mergeModifiers(mods, parseModifiers(false, true));
            }
            if (check(DEFINE) || check(CLASS) || check(MODULE) || check(INTERFACE)
                    || check(TRAIT) || check(TYPE) || check(ACTOR) || check(ISOACTOR)) {
                throw error(peek(),
                        "declarations cannot be nested inside classes; declare nested types at file or module scope");
            }

            if (isContextualIdentifier("constructor")) {
                if (constructor != null) {
                    throw error(peek(), "class '" + name + "' may declare only one constructor");
                }
                constructor = parseConstructor(
                        annotations, mods, name, visibility, filePrivateScope);
                continue;
            }

            if (check(IDENT) && peek().lexeme().equals(name) && checkNext(LPAREN)) {
                throw error(peek(),
                        "constructors are declared with 'constructor(...)', not the class name '"
                                + name + "(...)'");
            }

            if (isLegacyFnSpelling()) {
                if (mods.isStatic) throw error(peek(), "static class functions use 'static fnc', not 'static fn'");
                throw error(peek(), "instance methods omit 'fn'/'fnc'; declare the method name directly");
            }
            if (isBindingKind(peek().type())) {
                validateClassFieldModifiers(mods);
                Ast.FieldDecl field = parseField(annotations, mods.visibility);
                if (field.bindingKind() == Ast.BindingKind.CONST
                        && field.initializer() == null) {
                    throw error(previous(), "final/const class field '" + field.name()
                            + "' requires a declaration-site initializer");
                }
                fields.add(field);
                continue;
            }
            if (check(IDENT) && checkNext(COLON)) {
                validateClassFieldModifiers(mods);
                fields.add(parseColonField(annotations, mods.visibility));
                continue;
            }
            // Type-first fields accept ':' canonically and '=' for compatibility.
            // 'final' is contextual, so final(...) remains an ordinary method.
            if ((isContextualIdentifier("final") && (checkNext(IDENT) || checkNext(MUT) || checkNext(CONST)))
                    || looksLikeTypeFirstClassField()) {
                validateClassFieldModifiers(mods);
                Ast.FieldDecl field = parseTypeFirstClassField(annotations, mods.visibility);
                // A bare .atto field follows the val dataflow rules. Only
                // explicit finals and legacy fields need the prefix gate.
                if (field.initializer() == null) {
                    if (field.finalDeclaration() || !attoBlankFields) deferredFinals.add(field.name());
                    else bareBlank = true;
                }
                fields.add(field);
                continue;
            }

            rejectObsoleteMethodIntroducer();
            boolean explicitFnc = match(FNC);
            // A visibility token after contextual mtd is a modifier only in
            // the class-member lane; preserve ordinary mtd(...) and other lanes.
            boolean explicitMethod;
            if (isContextualIdentifier("mtd") && (checkNext(PUB) || checkNext(PRIVATE))) {
                advance();
                explicitMethod = true;
            } else {
                explicitMethod = matchExplicitMethodMarker();
            }
            if (!explicitMethod && looksLikeReceiverlessReturnFirstMethodHead()) {
                advance();
                explicitMethod = true;
            }
            if (explicitFnc && explicitMethod) {
                throw error(previous(), "an instance member cannot combine 'fnc' and 'mtd' markers");
            }
            if (explicitFnc || explicitMethod) {
                mods = mergeModifiers(mods, parseModifiers(false, true));
            }
            if (mods.generator) throw error(peek(), "'generator' is not permitted on class methods or static class fnc; declare a module/top-level generator fnc or routine");
            if (mods.nonLexical) throw error(peek(), "'nlex' is unnecessary on class members; methods/static fnc never capture enclosing local scopes");
            if (mods.trapped) throw error(peek(), "'trap' on class methods/static fnc is not enabled until method callable metadata carries the trap effect");
            if (mods.shared || mods.untrusted) throw error(peek(), "actor-kind modifiers are not permitted on class members");
            if (mods.isStatic) {
                if (explicitMethod) {
                    throw error(previous(), "static class functions use 'static fnc', not 'static mtd'");
                }
                if (!explicitFnc) {
                    consume(FNC, "static class functions must be declared with 'static fnc'");
                }
                if (mods.isAbstract) throw error(previous(), "static class functions cannot be abstract");
            }
            // Legacy 'fnc name' and explicit 'mtd name' both describe instance
            // methods. The AST's isStatic flag, not the spelling, controls binding.
            Ast.MethodDecl member = parseMethod(annotations, mods, isAbstract, true);
            // Newable's explicitly declared `new` (legacy `fnc new`) is a type-level
            // factory even when the author omits the optional `static`
            // modifier. Do not alter other methods or synthesize a factory.
            if (member.name().equals("new") && !member.isStatic()
                    && interfaces.stream().anyMatch(ref -> ref.name().equals("Newable"))) {
                if (member.explicitReceiverType() != null) {
                    throw error(previous(), "Newable.new cannot declare a self receiver");
                }
                member = new Ast.MethodDecl(member.name(), member.visibility(),
                        true, member.isAbstract(), member.async(), member.suspends(),
                        member.structural(), member.explicitReceiverType(),
                        member.genericParameters(), member.parameters(), member.returnType(),
                        member.annotations(), member.body(), member.effects());
            }
            methods.add(member);
        }
        consume(
                classTerminator,
                braceStyle
                        ? "expected '}' to close class " + name
                        : "expected 'end' to close class " + name);
        // Newly admitted explicit deferred-final syntax is restricted to a
        // definite, straight-line initialization prefix. Do not mistake a
        // conditional/loop/deferred write or early return for initialization.
        if (bareBlank && constructor == null)
            throw error(previous(), "E_INIT: blank fields require an explicit constructor");
        if (!deferredFinals.isEmpty()) {
            if (constructor == null) throw error(previous(), "E_INIT: deferred final fields require an explicit constructor");
            java.util.Set<String> pending = new java.util.LinkedHashSet<>(deferredFinals);
            java.util.Set<String> parameters = new java.util.HashSet<>();
            for (Ast.Param param : constructor.parameters()) parameters.add(param.name());
            // Permit the same narrow fresh-empty Array<int> prefix as the
            // native LLVM profile. This is syntactic admission only; ordinary
            // type, ownership, constructor and runtime checks remain mandatory.
            int lastFreshArray = -1;
            Ast.TypeRef intArray = new Ast.TypeRef("Array", List.of(Ast.TypeRef.simple("int")), false);
            for (Ast.Stmt statement : constructor.body()) {
                if (pending.isEmpty()) break;
                if (!(statement instanceof Ast.ExprStmt expr
                        && expr.expression() instanceof Ast.AssignExpr assignment
                        && assignment.target() instanceof Ast.MemberExpr member
                        && member.receiver() instanceof Ast.NameExpr receiver
                        && receiver.name().equals("self")
                        && pending.contains(member.member()))) {
                    throw error(previous(), "E_INIT: deferred final fields require definite prefix initialization: " + pending);
                }
                if (assignment.value() instanceof Ast.NewExpr fresh) {
                    int index = -1;
                    for (int i = 0; i < fields.size(); i++) {
                        if (fields.get(i).name().equals(member.member())) { index = i; break; }
                    }
                    if (index < 0 || index <= lastFreshArray
                            || !fields.get(index).mutableReferent()
                            || !fields.get(index).type().equals(intArray)
                            || !fresh.type().equals(intArray)
                            || !fresh.arguments().isEmpty()) {
                        throw error(previous(), "E_CONSTRUCTOR_ARRAY_INIT: requires fresh empty mutable Array<int> in declaration order");
                    }
                    lastFreshArray = index;
                } else if (!(assignment.value() instanceof Ast.NameExpr value
                            && parameters.contains(value.name()) && !value.name().equals("self")
                            || assignment.value() instanceof Ast.LiteralExpr)) {
                    throw error(previous(), "E_INIT: deferred final fields require direct parameter or literal initialization before other statements: " + pending);
                }
                pending.remove(member.member());
            }
            if (!pending.isEmpty()) throw error(previous(), "E_INIT: constructor may complete without initializing final fields " + pending);
        }
        return new Ast.ClassDecl(
                name, visibility, isAbstract, Ast.ActorKind.NONE, generics,
                parents, interfaces, fields, constructor, methods,
                Ast.ActorConcurrency.serial(Ast.ActorTransport.GENERIC), List.of(), classAnnotations);
    }

    private Ast.ConstructorDecl parseConstructor(
            List<Ast.Annotation> annotations,
            Modifiers mods,
            String className,
            Ast.Visibility classVisibility,
            boolean filePrivateScope) {
        rejectNonCallableReturnAnnotation(annotations, "constructors");
        Token keyword = advance(); // contextual 'constructor'
        if (mods.async || mods.suspends || mods.generator || mods.structural || mods.nonLexical || mods.trapped
                || mods.isStatic || mods.isAbstract || mods.shared || mods.untrusted) {
            throw error(keyword,
                    "constructors accept only private/pub visibility; callable/actor modifiers are not permitted");
        }
        if (mods.visibility == Ast.Visibility.PUBLIC
                && (filePrivateScope || classVisibility != Ast.Visibility.PUBLIC)) {
            throw error(keyword,
                    "a public constructor requires a public class; private file-root or module classes cannot export constructors");
        }

        consume(LPAREN, "expected '(' after constructor");
        List<Ast.Param> params = parseParametersUntil(RPAREN);
        consume(RPAREN, "expected ')' after constructor parameters");
        if (check(COLON) || check(ARROW) || check(FAT_ARROW)) {
            throw error(peek(), "constructors do not declare a return type");
        }
        List<Ast.Stmt> body = parseBlock();
        return new Ast.ConstructorDecl(mods.visibility, settleMutParameters(params, body), annotations, body);
    }

    private boolean defineFollowsAfterVisibilityModifiers() {
        int lookahead = current + 1;
        while (lookahead < tokens.size()) {
            Token.Type type = tokens.get(lookahead).type();
            if (type == PUB || type == PRIVATE) {
                lookahead++;
                continue;
            }
            return type == DEFINE;
        }
        return false;
    }

    /**
     * `inverted` is a contextual keyword: it only means something directly after
     * `define` (and visibility/abstract modifiers), so `inverted` stays a legal
     * identifier elsewhere. Classes and structs were handled before this point,
     * so anything else after it is refused here.
     */
    private static final String INVERTED = dev.oreslang.types.TypeChecker.INVERTED;
    /** What InvertedArray<T>, and every other array type, is used with; and where first. */
    private final java.util.LinkedHashMap<Ast.TypeRef, Token> invertedElements = new java.util.LinkedHashMap<>();
    private final java.util.LinkedHashMap<Ast.TypeRef, Token> plainElements = new java.util.LinkedHashMap<>();

    /** The type parameters of the class or impl block that is read now, and those that are used in InvertedArray<T>. */
    private record ElementParameters(List<String> names, java.util.Set<String> used) {
        ElementParameters(List<String> names) { this(names, new java.util.LinkedHashSet<>()); }

        boolean use(Ast.TypeRef element) {
            if (!names.contains(element.name()) || !element.arguments().isEmpty()) return false;
            used.add(element.name());
            return true;
        }

        ElementParameters and(ElementParameters other) {
            used.addAll(other.used);
            return this;
        }
    }

    private ElementParameters elementParameters = new ElementParameters(List.of());
    private final java.util.Map<String, ElementParameters> implElements = new java.util.HashMap<>();

    /** TypeChecker checks the type arguments of this class: its rows need a class that fits in columns. */
    private static Ast.ClassDecl withElementParameters(Ast.ClassDecl klass, ElementParameters parameters) {
        for (String name : parameters.used()) {
            klass = withMarker(klass, dev.oreslang.types.TypeChecker.INVERTED_PARAMETER, Ast.TypeRef.simple(name));
        }
        return klass;
    }

    /**
     * The storage follows the class of the elements, so a class in this file that
     * is used with InvertedArray becomes inverted too. Each class then has one
     * kind of array in a file. Returns markers for the classes that come from
     * elsewhere: TypeChecker asks whether those are inverted.
     */
    private List<Ast.Annotation> resolveInvertedElements(
            List<Ast.Decl> declarations, List<Ast.ModuleDecl> modules, List<Ast.ImportDecl> imports) {
        List<Ast.Annotation> imported = new ArrayList<>();
        for (int i = 0; i < declarations.size(); i++) {
            if (declarations.get(i) instanceof Ast.ClassDecl klass && implElements.get(klass.name()) != null) {
                declarations.set(i, withElementParameters(klass, implElements.get(klass.name())));
            }
        }
        for (var use : invertedElements.entrySet()) {
            String name = use.getKey().name();
            boolean here = false;
            for (int i = 0; i < declarations.size(); i++) {
                if (!(declarations.get(i) instanceof Ast.ClassDecl klass) || !klass.name().equals(name)) continue;
                here = true;
                if (klass.actorKind() != Ast.ActorKind.NONE) {
                    throw error(use.getValue(), "E_INVERTED_ACTOR: an actor is not an array element; "
                            + "an actor may hold an InvertedArray in its state");
                }
                if (!dev.oreslang.types.TypeChecker.isInverted(klass)) {
                    declarations.set(i, withMarker(klass, INVERTED));
                }
            }
            for (Ast.ModuleDecl module : modules) {
                for (Ast.Decl declaration : module.declarations()) {
                    here |= declaration instanceof Ast.ClassDecl klass && klass.name().equals(name)
                            && dev.oreslang.types.TypeChecker.isInverted(klass);
                }
            }
            if (here) continue;
            if (imports.stream().noneMatch(each ->
                    dev.oreslang.imports.ImportRules.exposedBindings(each).contains(name))) {
                throw error(use.getValue(), "E_INVERTED_ELEMENT: InvertedArray needs a class that is declared in this"
                        + " file or imported, not " + name);
            }
            imported.add(new Ast.Annotation(dev.oreslang.types.TypeChecker.INVERTED_ELEMENT, List.of(use.getKey())));
        }
        List<Ast.Decl> everywhere = new ArrayList<>(declarations);
        for (Ast.ModuleDecl module : modules) everywhere.addAll(module.declarations());
        for (Ast.Decl declaration : everywhere) {
            if (!(declaration instanceof Ast.ClassDecl klass)
                    || !dev.oreslang.types.TypeChecker.isInverted(klass)) continue;
            for (var use : plainElements.entrySet()) {
                if (!use.getKey().name().equals(klass.name())) continue;
                throw error(use.getValue(), "E_INVERTED_COLLECTION: objects of " + klass.name()
                        + " are stored in columns here; write InvertedArray<" + klass.name() + ">");
            }
        }
        if (!imported.isEmpty() && declarations.isEmpty()) {
            throw error(peek(), "E_INVERTED_ELEMENT: InvertedArray of an imported class is supported at file level only");
        }
        return imported;
    }

    private static Ast.ClassDecl withMarker(Ast.ClassDecl klass, String marker, Ast.TypeRef... about) {
        List<Ast.Annotation> marked = new ArrayList<>(klass.annotations());
        marked.add(new Ast.Annotation(marker, List.of(about)));
        return new Ast.ClassDecl(klass.name(), klass.visibility(), klass.isAbstract(),
                klass.actorKind(), klass.genericParameters(), klass.parents(), klass.interfaces(),
                klass.fields(), klass.constructor(), klass.methods(), klass.actorConcurrency(),
                klass.sealedStateFields(), marked, klass.actorMessageContract(), klass.migrations());
    }

    /** The header of each impl block, such as `Pair<T, U>`. */
    private final List<java.util.Map.Entry<Token, Ast.TypeRef>> implHeads = new ArrayList<>();

    /** An impl block belongs to a class or struct of this file and repeats its type parameters. */
    private void checkImplHeads(List<Ast.Decl> declarations, List<Ast.ModuleDecl> modules) {
        List<Ast.Decl> everywhere = new ArrayList<>(declarations);
        for (Ast.ModuleDecl module : modules) everywhere.addAll(module.declarations());
        for (var head : implHeads) {
            for (Ast.Decl declaration : everywhere) {
                if (!(declaration instanceof Ast.ClassDecl klass) || !klass.name().equals(head.getValue().name())) continue;
                if (klass.actorKind() != Ast.ActorKind.NONE) {
                    throw error(head.getKey(), "E_IMPL: " + klass.name()
                            + " is an actor; an impl block belongs to a class or struct");
                }
                List<String> written = head.getValue().arguments().stream().map(Ast.TypeRef::name).toList();
                if (!written.equals(klass.genericParameters())) {
                    throw error(head.getKey(), "E_IMPL: an impl block repeats the type parameters of its class: "
                            + klass.name() + (klass.genericParameters().isEmpty() ? ""
                                    : "<" + String.join(", ", klass.genericParameters()) + ">"));
                }
            }
        }
    }

    /**
     * Structs of this file that are classes with only fields: inverted, stored in columns, with an
     * impl block or an interface, or with fields that say who may use or assign them. The others
     * are aliases of a closed aggregate type, whose fields can also be moved out one by one.
     */
    private java.util.Set<String> nominalStructs;

    private java.util.Set<String> nominalStructs() {
        if (nominalStructs != null) return nominalStructs;
        java.util.Set<String> nominal = new java.util.HashSet<>();
        java.util.Set<String> plain = new java.util.HashSet<>();
        java.util.Set<String> wanted = new java.util.HashSet<>();
        for (int i = 1; i + 2 < tokens.size(); i++) {
            Token token = tokens.get(i);
            Token next = tokens.get(i + 1);
            if (token.type() == STRUCT && next.type() == IDENT && tokens.get(i + 2).type() != LBRACE) {
                (tokens.get(i - 1).lexeme().equals("inverted") || declaresAccess(i + 2) ? nominal : plain).add(next.lexeme());
            } else if (token.type() == IMPL && next.type() == IDENT
                    && (tokens.get(i + 2).type() == AS || tokens.get(i + 2).type() == LT)) {
                wanted.add(next.lexeme());
            } else if (token.lexeme().equals("InvertedArray") && next.type() == LT) {
                wanted.add(tokens.get(i + 2).lexeme());
            }
        }
        plain.retainAll(wanted);
        nominal.addAll(plain);
        return nominalStructs = nominal;
    }

    /** Whether the struct whose name ends before `at` has an interface, braces, or a field with `pub`, `let` or `val`. */
    private boolean declaresAccess(int at) {
        if (tokens.get(at).type() != AS || tokens.get(at + 1).type() == LBRACE) return true;
        for (int i = at + 1; i < tokens.size() && tokens.get(i).type() != END; i++) {
            switch (tokens.get(i).type()) {
                case PUB, PRIVATE, LET, VAL -> { return true; }
                default -> { }
            }
        }
        return false;
    }

    private boolean nominalStructAhead() {
        if (isContextualIdentifier("inverted")) return checkNext(STRUCT);
        return check(STRUCT) && checkNext(IDENT) && nominalStructs().contains(tokens.get(current + 1).lexeme());
    }

    /** `define [inverted] struct P as int x; pub let y: int; end`: a class that only has fields. */
    private Ast.ClassDecl parseNominalStruct(Ast.Visibility visibility) {
        boolean inverted = matchContextualIdentifier("inverted");
        consume(STRUCT, "expected struct");
        String name = consumeTypeDeclarationName("expected struct name");
        List<String> generics = parseGenericParameters();
        List<Ast.TypeRef> interfaces = match(IMPLEMENTS, IMPL) ? parseTypeRefList() : List.of();
        consume(AS, "expected 'as' after " + name);
        boolean braces = match(LBRACE);
        Token.Type close = braces ? RBRACE : END;
        java.util.LinkedHashMap<String, Ast.FieldDecl> fields = new java.util.LinkedHashMap<>();
        while (!check(close) && !check(EOF)) {
            Ast.Visibility shown = match(PUB) ? Ast.Visibility.PUBLIC : Ast.Visibility.PRIVATE;
            if (shown == Ast.Visibility.PRIVATE) match(PRIVATE);
            Ast.BindingKind binding = match(LET) ? Ast.BindingKind.LET : Ast.BindingKind.VAL;
            if (binding == Ast.BindingKind.VAL) match(VAL);
            if (check(FNC) || check(STATIC) || isContextualIdentifier("mtd") || isContextualIdentifier("constructor")
                    || check(IDENT) && checkNext(LPAREN)) {
                throw error(peek(), "E_STRUCT: struct " + name + " has only fields; write its methods in 'impl "
                        + name + " as ... end'");
            }
            boolean named = check(IDENT) && checkNext(COLON);
            String field = named ? advance().lexeme() : null;
            if (named) advance();
            Ast.TypeRef type = parseTypeRef();
            if (!named) field = consume(IDENT, "expected field name").lexeme();
            if (check(EQUAL)) {
                throw error(peek(), "E_STRUCT: a struct field has no initial value; the literal gives every field");
            }
            if (!match(SEMICOLON, COMMA) && !check(close) && !isImplicitNewlineTerminator()) {
                throw error(peek(), "field declaration should end with ';'");
            }
            if (fields.putIfAbsent(field, new Ast.FieldDecl(
                    field, shown, binding, type, List.of(), null, false, false)) != null) {
                throw error(previous(), "duplicate field '" + field + "' in " + name);
            }
        }
        consume(close, "expected '" + (braces ? "}" : "end") + "' after " + name);
        if (braces) match(END);
        if (fields.isEmpty()) throw error(previous(), name + " must declare at least one field");
        List<Ast.Annotation> markers = new ArrayList<>();
        markers.add(new Ast.Annotation(dev.oreslang.types.TypeChecker.STRUCT, List.of()));
        if (inverted) markers.add(new Ast.Annotation(INVERTED, List.of()));
        return new Ast.ClassDecl(name, visibility, false, Ast.ActorKind.NONE, generics, List.of(), interfaces,
                List.copyOf(fields.values()), null, List.of(),
                new Ast.ActorConcurrency(Ast.ActorTransport.GENERIC, 1, 1), List.of(), markers);
    }

    /** `Two<int> { value: 1 }`: the type arguments of a struct literal, and then its first field. */
    private boolean genericStructLiteralAhead() {
        if (!check(LT) || !adjacent(previous(), peek())) return false;
        int depth = 0;
        for (int i = current; i + 3 < tokens.size() && i - current <= 256; i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LT) depth++;
            else if (type == GT && --depth == 0) {
                return tokens.get(i + 1).type() == LBRACE && tokens.get(i + 3).type() == COLON;
            } else if (type == SEMICOLON || type == LBRACE || type == RBRACE || type == EOF) return false;
        }
        return false;
    }

    private boolean nominalStructLiteral(String name) {
        if (nominalStructs().contains(name)) return true;
        // An imported name may be a struct too; TypeChecker knows.
        return current + 2 < tokens.size() && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 2).type() == COLON && importedNames.contains(name);
    }

    /** `P{y: 2, x: 1}`: the values are computed in the order in which they are written. */
    private Ast.Expr parseNominalStructLiteral(String name, List<Ast.TypeRef> types) {
        consume(LBRACE, "expected '{' after " + name);
        java.util.LinkedHashMap<String, Ast.Expr> values = new java.util.LinkedHashMap<>();
        while (!check(RBRACE)) {
            String field = consumeStaticObjectKeyName("expected struct field name");
            consume(COLON, "expected ':' after struct field name");
            if (values.putIfAbsent(field, new Ast.NamedArgExpr(field, parseExpression())) != null) {
                throw error(previous(), "E_STRUCT: " + name + " gives the field " + field + " twice");
            }
            if (!match(COMMA)) break;
        }
        consume(RBRACE, "expected '}' after struct literal");
        return new Ast.NewExpr(new Ast.TypeRef(name, types, false), List.copyOf(values.values()), true);
    }

    private void rejectUnimplementedInvertedAggregate() {
        if (!check(IDENT) || !peek().lexeme().equals("inverted")) return;
        Token keyword = peek();
        if (checkNext(ACTOR)) {
            throw error(keyword, "E_INVERTED_ACTOR: 'inverted' must be followed by 'class' or 'struct'; "
                    + "an actor may hold an InvertedArray in its state");
        }
        throw error(keyword, "E_INVERTED_SYNTAX: 'inverted' must be followed by 'class' or 'struct'");
    }

    private void validateClassModifiers(Modifiers modifiers) {
        if (modifiers.async || modifiers.suspends || modifiers.generator || modifiers.structural || modifiers.nonLexical || modifiers.trapped
                || modifiers.isStatic || modifiers.shared || modifiers.untrusted) {
            throw error(previous(),
                    "classes accept only private/pub visibility and abstract; callable/actor modifiers are not permitted");
        }
    }

    private void validateClassFieldModifiers(Modifiers modifiers) {
        if (modifiers.async || modifiers.suspends || modifiers.generator || modifiers.structural || modifiers.nonLexical || modifiers.trapped
                || modifiers.isStatic || modifiers.isAbstract || modifiers.shared || modifiers.untrusted) {
            throw error(peek(), "class fields accept only private/pub visibility modifiers");
        }
    }

    private void validateOnlyVisibilityModifiers(Modifiers modifiers, String context) {
        if (modifiers.async || modifiers.suspends || modifiers.generator || modifiers.structural || modifiers.nonLexical
                || modifiers.trapped || modifiers.isStatic || modifiers.isAbstract || modifiers.shared || modifiers.untrusted) {
            throw error(previous(), context + " accept only private/pub visibility modifiers");
        }
    }

    private void validateInterfaceCallableModifiers(Modifiers modifiers, boolean mayWait) {
        if (modifiers.visibilitySeen || !mayWait && waits(modifiers) || modifiers.generator || modifiers.nonLexical || modifiers.trapped
                || modifiers.isStatic || modifiers.isAbstract || modifiers.shared || modifiers.untrusted) {
            throw error(previous(),
                    mayWait ? "interface callable signatures accept only the modifiers susp and structural"
                            : "module contract signatures accept only the structural callable modifier");
        }
    }

    private static boolean waits(Modifiers modifiers) {
        return modifiers.async || modifiers.suspends;
    }

    private void validateNoModifiers(Modifiers modifiers, String context) {
        if (modifiers.visibilitySeen || modifiers.async || modifiers.suspends || modifiers.generator || modifiers.structural
                || modifiers.nonLexical || modifiers.trapped || modifiers.isStatic || modifiers.isAbstract
                || modifiers.shared || modifiers.untrusted) {
            throw error(previous(), context + " do not accept declaration modifiers");
        }
    }

    /** Takes an operator word. Call it only where an infix operator can stand. */
    private boolean matchOperatorWord(String word) {
        if (!isContextualIdentifier(word)) return false;
        advance();
        return true;
    }

    /** Whether `not` at the cursor is the operator word rather than a name. */
    private boolean isNotOperator() {
        if (!isContextualIdentifier("not") || current + 1 >= tokens.size()) return false;
        Token next = tokens.get(current + 1);
        return switch (next.type()) {
            case LPAREN, BANG, UNICODE_NOT, TRUE, FALSE, SELF, AWAIT, TRAP -> true;
            case IDENT -> !java.util.Set.of("and", "or", "xor", "eq", "neq", "is", "as", "in")
                    .contains(next.lexeme());
            default -> false;
        };
    }

    private boolean isContextualIdentifier(String lexeme) {
        return check(IDENT) && peek().lexeme().equals(lexeme);
    }

    /**
     * "define actor Name as ... end" is a declaration spelling, not a new actor
     * allocation primitive. Actor construction/spawn must still be lowered by
     * the runtime before source programs may instantiate actor classes.
     */
    private record ActorPrefix(Ast.ActorTransport transport, boolean serial, boolean unary, boolean durable) {
        private static final ActorPrefix DEFAULT =
                new ActorPrefix(Ast.ActorTransport.GENERIC, false, false, false);
    }

    /**
     * Contextual actor-only modifiers preserve ordinary variables named
     * "serial", "http", "tcp", "websocket" in unrelated grammar positions.
     * Recognizes both "define http actor" and "define serial http actor".
     */
    private ActorPrefix parseActorPrefix() {
        boolean serial = false;
        boolean unary = false;
        boolean durable = false;
        Ast.ActorTransport transport = Ast.ActorTransport.GENERIC;
        boolean recognized = false;
        for (;;) {
            if (isContextualIdentifier("persistent") || isContextualIdentifier("durable")) {
                Token modifier = advance();
                if (durable || isContextualIdentifier("persistent") || isContextualIdentifier("durable"))
                    throw error(modifier, "E_ACTOR_PERSISTENCE_MODIFIER: an actor has at most one of 'persistent' and 'durable'");
                if (check(CLASS) || check(INTERFACE) || check(TRAIT) || check(FNC) || check(ENUM))
                    throw error(modifier, "E_ACTOR_PERSISTENCE_MODIFIER: '" + modifier.lexeme() + "' is only for actors");
                if (modifier.lexeme().equals("persistent"))
                    throw error(modifier, "persistent actors, with their own load_state and save_state, are not supported yet;"
                            + " the runtime stores the state of a 'durable actor'");
                durable = recognized = true;
                continue;
            }
            if (matchContextualIdentifier("serial")) {
                if (serial) throw error(previous(), "duplicate serial actor modifier");
                serial = true;
                recognized = true;
            } else if (matchContextualIdentifier("unary")) {
                if (unary) throw error(previous(), "duplicate unary actor modifier");
                unary = true;
                recognized = true;
            } else if (matchContextualIdentifier("http")) {
                if (transport != Ast.ActorTransport.GENERIC)
                    throw error(previous(), "actor cannot have multiple transport kinds");
                transport = Ast.ActorTransport.HTTP;
                recognized = true;
            } else if (matchContextualIdentifier("tcp")) {
                if (transport != Ast.ActorTransport.GENERIC)
                    throw error(previous(), "actor cannot have multiple transport kinds");
                transport = Ast.ActorTransport.TCP;
                recognized = true;
            } else if (matchContextualIdentifier("websocket")
                    || matchContextualIdentifier("ws")) {
                if (transport != Ast.ActorTransport.GENERIC)
                    throw error(previous(), "actor cannot have multiple transport kinds");
                transport = Ast.ActorTransport.WEBSOCKET;
                recognized = true;
            } else break;
        }
        if (recognized && !check(ACTOR) && !check(ISOACTOR))
            throw error(peek(), "serial/http/tcp/websocket modifiers require an actor declaration");
        if (unary && transport != Ast.ActorTransport.HTTP)
            throw error(peek(), "unary actor modifier requires HTTP transport in this profile");
        if (durable && transport != Ast.ActorTransport.GENERIC)
            throw error(peek(), "a durable actor cannot have a transport: its messages are stored before they run");
        return new ActorPrefix(transport, serial, unary, durable);
    }

    private Ast.Decl parseDefinedActorClass(
            Token actorToken,
            Modifiers modifiers,
            List<Ast.Annotation> annotations,
            ActorPrefix prefix) {
        modifiers = mergeModifiers(modifiers, parseModifiers());
        Ast.ActorKind kind = resolveActorKind(
                actorToken, actorToken.type() == ISOACTOR, modifiers);
        if (modifiers.async || modifiers.suspends || modifiers.generator || modifiers.structural
                || modifiers.nonLexical || modifiers.trapped || modifiers.isStatic
                ) {
            throw error(actorToken,
                    "actor class declarations accept only visibility, abstract and actor-kind modifiers");
        }
        rejectCallableStructuralAnnotation(annotations, "actor class declarations");
        rejectDiscardedDeclarationAnnotations(annotations, "actor class declarations");
        return recordVisibility(parseActorClass(kind, modifiers.visibility, prefix, modifiers.isAbstract), modifiers);
    }

    private boolean isCanonicalIsolatedActorHead() {
        return isContextualIdentifier("isolated") && checkNext(ACTOR);
    }

    /** An isolated actor keeps its state in `state { }`. Plain fields are refused, also
     * those that a parent or a type parameter could bring in. */
    private Ast.Decl parseCanonicalIsolatedActor(
            Modifiers modifiers, List<Ast.Annotation> annotations) {
        Token head = advance();
        consume(ACTOR, "expected actor after isolated");
        modifiers = mergeModifiers(modifiers, parseModifiers());
        validateOnlyVisibilityModifiers(modifiers, "isolated actors");
        rejectCallableStructuralAnnotation(annotations, "isolated actor declarations");
        rejectDiscardedDeclarationAnnotations(annotations, "isolated actor declarations");
        Ast.Decl declaration = parseActorClass(
                Ast.ActorKind.PRIVATE, modifiers.visibility, ActorPrefix.DEFAULT, false);
        if (declaration instanceof Ast.ClassDecl withFields && !dev.oreslang.ast.SealedActorState.holdsBlock(withFields)) {
            for (Ast.FieldDecl field : withFields.fields()) {
                if (field.bindingKind() != Ast.BindingKind.CONST || field.initializer() == null)
                    throw error(head, "E_ACTOR_FIELD: actor '" + withFields.name() + "' has the plain field '"
                            + field.name() + "'; declare its state in state { }");
            }
        }
        if (!(declaration instanceof Ast.ClassDecl actor)
                || !actor.genericParameters().isEmpty() || !actor.parents().isEmpty()
                || actor.methods().stream().noneMatch(method -> method.name().equals("receive"))) {
            throw error(head, "define isolated actor requires compiler-owned arena isolation and sealed "
                    + "state-loan lowering; only stateless or sealed-state receive profiles are enabled");
        }
        return recordVisibility(actor, modifiers);
    }

    /** Preserve first-class syntax; executable lowering stays type-gated. */
    private boolean isProtectedDeclarationHead() {
        if (current + 1 >= tokens.size()) return false;
        return (isContextualIdentifier("state")
                    && tokens.get(current + 1).lexeme().equals("container"))
                || (isContextualIdentifier("virtual")
                    && tokens.get(current + 1).type() == ACTOR)
                || (check(GPU) && tokens.get(current + 1).type() == ACTOR);
    }

    private static boolean isStateAccessIntrinsic(String name) {
        return name != null && java.util.Set.of(
                "handle_state", "handle_state_ro", "handle_state_w", "state_ro", "state_w").contains(name);
    }

    private Ast.Decl parseProtectedDeclaration(
            Modifiers modifiers, List<Ast.Annotation> annotations) {
        validateOnlyVisibilityModifiers(modifiers, "protected declarations");
        rejectCallableStructuralAnnotation(annotations, "protected declarations");
        rejectDiscardedDeclarationAnnotations(annotations, "protected declarations");
        boolean gpuActor = check(GPU);
        boolean virtualActor = !gpuActor && isContextualIdentifier("virtual");
        if (gpuActor) {
            consume(GPU, "expected gpu");
            consume(ACTOR, "expected actor after gpu");
        } else if (virtualActor) {
            consumeContextualIdentifier("virtual", "expected virtual");
            consume(ACTOR, "expected actor after virtual");
        } else {
            consumeContextualIdentifier("state", "expected state");
            consumeContextualIdentifier("container", "expected container after state");
        }
        String name = consume(IDENT, "expected protected declaration name").lexeme();
        consume(AS, "protected declarations require 'as'");
        consumeContextualIdentifier("state", "expected sealed state block");
        consume(LBRACE, "expected '{' after state");
        List<Ast.ProtectedStateField> fields = new ArrayList<>();
        java.util.HashSet<String> fieldNames = new java.util.HashSet<>();
        while (!check(RBRACE) && !check(EOF)) {
            consume(LET, "sealed state fields must begin with 'let'");
            Ast.TypeRef type = parseTypeRef();
            String field = consume(IDENT, "expected sealed state field name").lexeme();
            consume(COLON, "sealed state field requires ':' initializer");
            Ast.Expr initial = parseExpression();
            consume(SEMICOLON, "sealed state field requires ';'");
            if (!fieldNames.add(field))
                throw error(previous(), "duplicate protected state field '" + field + "'");
            fields.add(new Ast.ProtectedStateField(field, type, initial));
            if (fields.size() > 128)
                throw error(previous(), "protected state field budget exceeded (128)");
        }
        consume(RBRACE, "expected '}' after sealed state");
        List<Ast.ProtectedMethod> methods = new ArrayList<>();
        java.util.HashSet<String> methodsSeen = new java.util.HashSet<>();
        while (!check(END) && !check(EOF)) {
            String method = consume(IDENT, "expected protected method name").lexeme();
            if (isStateAccessIntrinsic(method))
                throw error(previous(), "protected state access is compiler-owned; user-defined authority is forbidden");
            consume(LPAREN, "expected '(' after protected method name");
            List<Ast.Param> parameters = new ArrayList<>();
            java.util.HashSet<String> parameterNames = new java.util.HashSet<>();
            if (!check(RPAREN)) {
                do {
                    Ast.TypeRef type = parseTypeRef();
                    String parameter = consume(IDENT, "expected protected method parameter").lexeme();
                    if (isStateAccessIntrinsic(parameter))
                        throw error(previous(), "protected parameter cannot shadow compiler-owned state access");
                    if (!parameterNames.add(parameter))
                        throw error(previous(), "duplicate protected parameter '" + parameter + "'");
                    parameters.add(new Ast.Param(type, parameter));
                } while (match(COMMA));
            }
            consume(RPAREN, "expected ')' after protected method parameters");
            consume(ARROW, "protected method return type requires '->'");
            Ast.TypeRef result = parseTypeRef();
            consume(DOUBLE_COLON, "protected method body requires '::'");
            List<String> body = new ArrayList<>();
            List<String> bodyKinds = new ArrayList<>();
            int braceDepth = 0;
            while (!check(EOF)) {
                if (check(END) && braceDepth == 0) break;
                if (check(DEFINE) || check(MODULE) || check(CLASS))
                    throw error(peek(), "nested declarations are forbidden in protected methods");
                Token t = advance();
                if (t.type() == LBRACE) braceDepth++;
                if (t.type() == RBRACE && --braceDepth < 0)
                    throw error(t, "unbalanced protected method body braces");
                body.add(t.lexeme());
                bodyKinds.add(t.type().name());
                if (body.size() > 1024)
                    throw error(t, "protected method token budget exceeded (1024)");
            }
            if (braceDepth != 0 || body.isEmpty())
                throw error(peek(), "unterminated or empty protected method body");
            consume(END, "expected 'end' after protected method");
            String methodIdentity = method + "/" + parameters.size();
            if (!methodsSeen.add(methodIdentity))
                throw error(previous(), "duplicate protected method name/arity '" + methodIdentity + "'");
            methods.add(new Ast.ProtectedMethod(method, parameters, result, body, bodyKinds));
            if (methods.size() > 64)
                throw error(previous(), "protected method budget exceeded (64)");
        }
        consume(END, "expected 'end' after protected declaration");
        if (gpuActor)
            return new Ast.GpuActorDecl(name, modifiers.visibility, fields, methods);
        if (virtualActor)
            return new Ast.VirtualActorDecl(name, modifiers.visibility, fields, methods);
        return new Ast.StateContainerDecl(name, modifiers.visibility, fields, methods);
    }

    /**
     * Do not treat supervision, proxying, scheduling or mail routing as a
     * class/actor alias before compiler-enforced CONTROL, isolation and
     * versioned hot-code replacement exist in both backends.
     */
    private void rejectUnloweredRuntimeEntityDeclaration() {
        if (check(EOF)) return;
        String name = peek().lexeme();
        if (name.equals("singleton")) {
            throw error(peek(), "ORES-SINGLETON-UNSUPPORTED: singleton declarations require "
                    + "exactly-once complete publication, cycle/failure semantics, "
                    + "runtime-derived actor authority for shared state, and "
                    + "five-backend guest execution parity; not yet enabled");
        }
        // Reserve the two-word declaration heads without mislowering them as
        // ordinary actor/class declarations. These are contextual identifiers,
        // so 'state' and 'virtual' remain valid names outside declaration heads.
        if (current + 1 < tokens.size()) {
            Token next = tokens.get(current + 1);
            if (name.equals("state") && next.lexeme().equals("container")) {
                throw error(peek(), "source state container declarations require "
                        + "compiler-checked protected-heap ownership, critical access "
                        + "and cross-backend lowering; not yet enabled");
            }
            if (name.equals("virtual") && next.type() == ACTOR) {
                throw error(peek(), "source virtual actor declarations require "
                        + "compiler-checked stable logical identity, activation fencing "
                        + "and cross-backend lowering; not yet enabled");
            }
        }
        // Do not silently lower the requested syntax to legacy isoactor,
        // which does not certify a physical actor-owned heap or sealed state.
        if (name.equals("isolated") && current + 1 < tokens.size()
                && tokens.get(current + 1).type() == ACTOR) {
            throw error(peek(), "define isolated actor requires compiler-owned "
                    + "arena isolation and sealed state-loan lowering; not yet enabled");
        }
        if (name.equals("readable") || name.equals("transform")
                || name.equals("writable") || name.equals("duplex")) {
            if (current + 2 < tokens.size()
                    && tokens.get(current + 1).lexeme().equals("pipe")
                    && tokens.get(current + 2).type() == ACTOR) {
                throw error(peek(), "source " + name + " pipe actor declarations "
                        + "require compiler-checked pipe role typing, bounded "
                        + "edge transport and cross-backend lowering; not yet enabled");
            }
            return;
        }
        // These are proposed *nominal* source kinds, not synonyms for class/actor.
        // Keep the spellings contextual so unrelated identifiers remain valid.
        // ('state container' is a first-class protected declaration on main and
        // is parsed by parseProtectedDeclaration, which requires a sealed state block.)
        if (name.equals("grain")) {
            throw error(peek(), "source grain declarations require stable keyed identity, "
                    + "activation/passivation fencing and actor isolation; not yet enabled");
        }
        if (name.equals("model")) {
            throw error(peek(), "source model declarations require typed ModelGraph "
                    + "admission and verified code generation; not yet enabled");
        }
        if (!name.equals("supervisor") && !name.equals("mailman")
                && !name.equals("scheduler") && !name.equals("proxy")
                && !name.equals("pipe")) return;
        throw error(peek(), "source " + name + " declarations require "
                + "compiler-checked runtime entity lowering, supervisor "
                + "CONTROL admission and cross-backend parity; not yet enabled");
    }

    private boolean matchContextualIdentifier(String lexeme) {
        if (!isContextualIdentifier(lexeme)) return false;
        advance();
        return true;
    }

    private void consumeContextualIdentifier(String lexeme, String message) {
        if (!matchContextualIdentifier(lexeme)) throw error(peek(), message);
    }

    private boolean matchCaseKeyword() {
        // CASE is retained for token-stream/backward compatibility, but the
        // lexer emits ordinary IDENT for "case" so it remains legal elsewhere.
        return match(CASE) || matchContextualIdentifier("case");
    }

    private boolean matchWhenKeyword() {
        // WHEN is retained for token-stream/backward compatibility, but the
        // lexer emits ordinary IDENT for "when" so it remains legal elsewhere.
        return match(WHEN) || matchContextualIdentifier("when");
    }

    /**
     * Parse only the bounded payload-free flat machine profile; even a valid
     * graph must fail closed until typed state/ownership lowering exists.
     */
    private FlatActorMachine parseFlatActorMachine() {
        Token start = peek();
        consumeContextualIdentifier("state", "expected state");
        consumeContextualIdentifier("machine", "expected machine");
        consume(AS, "expected as after state machine");
        String initial = null;
        var nodes = new java.util.LinkedHashMap<String, java.util.Map<String, String>>();
        int edgeCount = 0;
        var terminals = new java.util.HashSet<String>();
        while (!match(END)) {
            if (matchContextualIdentifier("initial")) {
                consumeContextualIdentifier("state", "expected state after initial");
                Token name = consume(IDENT, "expected initial state name");
                consume(SEMICOLON, "initial state requires ';'");
                if (initial != null)
                    throw error(name, "E_MACHINE_GRAPH: duplicate initial state");
                initial = name.lexeme();
                continue;
            }
            if (nodes.size() >= 256)
                throw error(peek(), "E_SOURCE_LIMIT: too many machine nodes");
            boolean terminal = matchContextualIdentifier("final");
            consumeContextualIdentifier("state", "expected behavioral state");
            Token name = consume(IDENT, "expected behavioral state name");
            if (nodes.containsKey(name.lexeme()))
                throw error(name, "E_MACHINE_GRAPH: duplicate behavioral state");
            var edges = new java.util.LinkedHashMap<String, String>();
            if (terminal) {
                terminals.add(name.lexeme());
                consume(SEMICOLON, "final state requires ';'");
            } else {
                consume(AS, "expected as after behavioral state");
                while (!match(END)) {
                    consumeContextualIdentifier("on", "expected on");
                    Token event = consume(IDENT, "expected event name");
                    consume(LPAREN, "expected '('");
                    consume(RPAREN, "expected ')' (payload-free profile only)");
                    consume(ARROW, "expected '->'");
                    Token target = consume(IDENT, "expected successor state");
                    consume(SEMICOLON, "transition requires ';'");
                    if (++edgeCount > 256)
                        throw error(event, "E_SOURCE_LIMIT: too many machine transitions");
                    if (edges.putIfAbsent(event.lexeme(), target.lexeme()) != null)
                        throw error(event, "E_MACHINE_GRAPH: duplicate event in state");
                }
            }
            nodes.put(name.lexeme(), edges);
        }
        if (initial == null)
            throw error(start, "E_MACHINE_GRAPH: missing initial state");
        if (!nodes.containsKey(initial)
                || nodes.values().stream().flatMap(edges -> edges.values().stream())
                        .anyMatch(target -> !nodes.containsKey(target)))
            throw error(start, "E_MACHINE_GRAPH: unknown initial or successor state");
        var seen = new java.util.HashSet<String>();
        var pending = new java.util.ArrayDeque<String>();
        pending.push(initial);
        while (!pending.isEmpty()) {
            String node = pending.pop();
            if (seen.add(node)) pending.addAll(nodes.get(node).values());
        }
        if (seen.size() != nodes.size())
            throw error(start, "E_MACHINE_GRAPH: unreachable behavioral state");
        // These are local indices only. No durable identity or runtime authority.
        java.util.Comparator<String> utf8Order = (a, b) -> java.util.Arrays.compareUnsigned(
                a.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                b.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var names = new ArrayList<>(nodes.keySet());
        names.sort(utf8Order);
        var ids = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < names.size(); i++) ids.put(names.get(i), i);
        var resolved = new ArrayList<FlatMachineNode>();
        for (String name : names) {
            var edges = new ArrayList<FlatMachineEdge>();
            var events = new ArrayList<>(nodes.get(name).keySet());
            events.sort(utf8Order);
            for (String event : events)
                edges.add(new FlatMachineEdge(event, ids.get(nodes.get(name).get(event))));
            resolved.add(new FlatMachineNode(name, terminals.contains(name), edges));
        }
        return new FlatActorMachine(ids.get(initial), resolved);
    }

    private Ast.Decl parseActorClass(Ast.ActorKind actorKind, Ast.Visibility visibility) {
        return parseActorClass(actorKind, visibility, ActorPrefix.DEFAULT, false);
    }

    private Ast.Decl parseActorClass(
            Ast.ActorKind actorKind, Ast.Visibility visibility, ActorPrefix prefix) {
        return parseActorClass(actorKind, visibility, prefix, false);
    }

    // This is parser/AST admission ONLY. The compiler must separately resolve
    // the nominal parent, validate actor-kind compatibility, stateless ancestry,
    // effect/purity constraints, overrides and runtime capability inheritance.
    private Ast.Decl parseActorClass(
            Ast.ActorKind actorKind, Ast.Visibility visibility,
            ActorPrefix prefix, boolean isAbstract) {
        String name = consumeTypeDeclarationName("expected actor name");
        List<String> generics = parseGenericParameters();
        // Actor-header keywords are contextual, not reserved in other
        // declarations. Pipeline emits has its own type, separate from sends.
        Ast.TypeRef receives = null;
        Ast.TypeRef emits = null;
        Ast.TypeRef sends = null;
        while (isContextualIdentifier("receives") || isContextualIdentifier("emits")
                || isContextualIdentifier("sends")) {
            Token clause = advance();
            Ast.TypeRef declared = parseTypeRef();
            if (clause.lexeme().equals("receives")) {
                if (receives != null) throw error(clause, "E_ACTOR_CONTRACT: duplicate actor receives clause");
                receives = declared;
            } else if (clause.lexeme().equals("emits")) {
                if (emits != null) throw error(clause, "E_ACTOR_CONTRACT: duplicate actor emits clause");
                if (declared.name().equals("void"))
                    throw error(clause, "E_ACTOR_EMITS: emits void does not declare a data port");
                emits = declared;
            } else {
                if (sends != null) throw error(clause, "E_ACTOR_CONTRACT: duplicate actor sends clause");
                if (declared.name().equals("void"))
                    throw error(clause, "E_ACTOR_SEND_CONTRACT: sends void is invalid; use sends never for an empty DATA effect");
                sends = declared;
            }
        }
        List<Ast.TypeRef> parents = match(EXTENDS, FROM) ? parseTypeRefList() : List.of();
        // Actors have one runtime-owned mailbox, one lifecycle and one state
        // ownership domain. Multiple actor superclasses would merge those
        // domains without an admission or layout proof; reject at parse time
        // rather than letting ordinary-class diamond dispatch choose a parent.
        if (parents.size() > 1) {
            throw error(peek(), "actor '" + name
                    + "' may extend at most one actor superclass");
        }
        if (isAbstract && (prefix.transport() != Ast.ActorTransport.GENERIC || prefix.serial())) {
            throw error(previous(), "abstract actor parents cannot declare transport/concurrency policy");
        }
        if (isAbstract && prefix.durable()) throw error(previous(), "a durable actor cannot be abstract");
        List<Ast.TypeRef> interfaces = match(IMPLEMENTS, IMPL) ? parseTypeRefList() : List.of();
        if (prefix.durable() && interfaces.stream().anyMatch(type -> type.name().equals("EventSourced")))
            throw error(previous(), "an event-sourced actor is compiled on its own, with --event-sourced-actor-v1");

        // A definition must not be silently treated as a body-free nominal
        // declaration. Use the explicit, static-only declare actor grammar.
        if (check(SEMICOLON)) {
            throw error(peek(), "ACTOR_BODY_FREE_USE_DECLARE: use 'declare actor' "
                    + "for a body-free actor header");
        }

        // Standalone actor declaration: retain the receiver-binding name in
        // its own AST node. Never synthesize an empty class, dispatch table,
        // or executable actor when receiver lowering has not been certified.
        if (check(AS) && current + 2 < tokens.size()
                && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 2).type() == SEMICOLON) {
            if (receives != null || emits != null || sends != null)
                throw error(peek(), "E_ACTOR_CONTRACT: typed actor header requires a class body");
            if (!generics.isEmpty() || !parents.isEmpty() || !interfaces.isEmpty()
                    || actorKind != Ast.ActorKind.SHARED
                    || prefix.transport() != Ast.ActorTransport.GENERIC || prefix.serial()) {
                throw error(peek(), "standalone actor declarations currently require a plain "
                        + "non-generic actor without transport or inheritance modifiers");
            }
            advance(); // as
            String receiverName = consume(IDENT, "expected standalone actor receiver binding").lexeme();
            consume(SEMICOLON, "standalone actor declaration requires ';'");
            return new Ast.StandaloneActorDecl(name, receiverName, visibility, actorKind);
        }

        boolean braceStyle = match(LBRACE);
        if (!braceStyle) match(AS);
        Token.Type terminator = braceStyle ? RBRACE : END;
        List<Ast.FieldDecl> fields = new ArrayList<>();
        plainActorFields = fields;
        List<Ast.MethodDecl> methods = new ArrayList<>();
        // Sealed actor state is typed, private AST metadata: NEVER an
        // ordinary Actor/Class field, mutable Java object or user-visible
        // state-loan capability. SealedActorState lowers it at admission.
        List<Ast.ProtectedStateField> sealedStateFields = new ArrayList<>();
        boolean declaredSealedState = false;
        Token unsetState = null; // a number, bool or text in the block without a start value
        int blockFields = 0; // those of a state block that became private fields
        List<PendingMigration> pendingMigrations = new ArrayList<>();
        List<String> initInts = new ArrayList<>();
        Token machineStart = null;
        FlatActorMachine machine = null;
        int requestConcurrency = 1;
        int messageConcurrency = 1;
        boolean declaredRequestConcurrency = false;
        boolean declaredMessageConcurrency = false;

        while (!check(terminator) && !check(EOF)) {
            List<Ast.Annotation> annotations = parseAnnotations();
            Modifiers mods = parseModifiers(true);
            if (match(DEFINE)) {
                mods = mergeModifiers(mods, parseModifiers());
            }
            if (isContextualIdentifier("state") && current + 2 < tokens.size()
                    && tokens.get(current + 1).type() == IDENT
                    && tokens.get(current + 1).lexeme().equals("machine")
                    && tokens.get(current + 2).type() == AS) {
                if (!annotations.isEmpty() || mods.visibilitySeen || mods.async
                        || mods.suspends || mods.generator || mods.isStatic || mods.isAbstract
                        || mods.shared || mods.untrusted || mods.structural
                        || mods.nonLexical || mods.trapped)
                    throw error(peek(), "state machine cannot have modifiers or annotations");
                if (machineStart != null)
                    throw error(peek(), "E_MACHINE_GRAPH: duplicate state machine");
                machineStart = peek();
                machine = parseFlatActorMachine();
                continue;
            }
            if (isContextualIdentifier("upgrade") && nextLexemeIs("from")
                    || isContextualIdentifier("downgrade") && nextLexemeIs("to")) {
                if (!annotations.isEmpty() || mods.visibilitySeen || mods.async
                        || mods.suspends || mods.generator || mods.isStatic || mods.isAbstract
                        || mods.shared || mods.untrusted || mods.structural
                        || mods.nonLexical || mods.trapped)
                    throw error(peek(), "a migration block cannot have modifiers or annotations");
                pendingMigrations.add(parseActorMigration());
                continue;
            }
            if (isContextualIdentifier("init") && checkNext(LBRACE)) {
                if (!initInts.isEmpty() || !annotations.isEmpty() || mods.visibilitySeen || mods.async
                        || mods.suspends || mods.generator || mods.isStatic || mods.isAbstract
                        || mods.shared || mods.untrusted || mods.structural || mods.nonLexical || mods.trapped)
                    throw error(peek(), "E_INIT_SCHEMA: duplicate or modified init schema");
                advance();
                consume(LBRACE, "expected '{' after init");
                while (!check(RBRACE) && !check(EOF)) {
                    if (initInts.size() >= 256) throw error(peek(), "E_SPAWN_OPTION_LIMIT");
                    if (!isContextualIdentifier("int"))
                        throw error(peek(), "E_INIT_TYPE: only int startup fields are supported");
                    advance();
                    String field = consume(IDENT, "expected init field").lexeme();
                    if (initInts.contains(field)) throw error(previous(), "E_INIT_DUPLICATE: " + field);
                    initInts.add(field);
                    consume(SEMICOLON, "expected ';' after init field");
                }
                consume(RBRACE, "unterminated init schema");
                if (initInts.isEmpty()) throw error(previous(), "E_INIT_SCHEMA: empty declaration");
                continue;
            }
            if (isContextualIdentifier("state") && checkNext(LBRACE)) {
                if (declaredSealedState)
                    throw error(peek(), "duplicate sealed actor state container");
                if (!annotations.isEmpty() || mods.visibilitySeen || mods.async
                        || mods.suspends || mods.generator || mods.isStatic || mods.isAbstract
                        || mods.shared || mods.untrusted || mods.structural
                        || mods.nonLexical || mods.trapped)
                    throw error(peek(), "sealed actor state cannot have modifiers or annotations");
                declaredSealedState = true;
                advance(); // contextual 'state', not an actor field
                consume(LBRACE, "expected '{' after actor state");
                boolean wide = false;
                while (!check(RBRACE) && !check(EOF)) {
                    if (sealedStateFields.size() >= 64)
                        throw error(peek(), "sealed actor state exceeds 64-field bound");
                    Ast.BindingKind binding;
                    if (match(LET)) binding = Ast.BindingKind.LET;
                    else if (match(VAL)) binding = Ast.BindingKind.VAL;
                    else throw error(peek(), "sealed actor state requires private 'let' or 'val' fields");
                    Ast.TypeRef type = parseTypeRef();
                    boolean scalar = dev.oreslang.runtime.SealedOwnedState.scalar(type);
                    if (!scalar && prefix.durable())
                        throw error(previous(), "E_NON_PERSISTABLE_STATE: the state of a durable actor holds int, bool and String fields");
                    // Owned slots exist only in a serial actor.
                    wide |= !scalar && (!prefix.serial() || !dev.oreslang.runtime.SealedOwnedState.slotShape(type));
                    String fieldName = consume(IDENT, "expected sealed actor state field name").lexeme();
                    if (sealedStateFields.stream().anyMatch(x -> x.name().equals(fieldName)))
                        throw error(previous(), "duplicate sealed actor state field '" + fieldName + "'");
                    Ast.Expr initializer;
                    if (match(EQUAL, COLON)) {
                        initializer = parseExpression();
                        if (scalar) {
                            if (!(initializer instanceof Ast.LiteralExpr literal))
                                throw error(previous(), "sealed actor state initializer must be a literal");
                            Object initialValue = literal.value();
                            if ((type.name().equals("int") && !(initialValue instanceof Long))
                                    || (type.name().equals("bool") && !(initialValue instanceof Boolean))
                                    || ((type.name().equals("String") || type.name().equals("string")) && !(initialValue instanceof String)))
                                throw error(previous(), "sealed actor state initializer type must match " + type.name());
                        } else if (!dev.oreslang.runtime.SealedOwnedState.noneInitializer(type, initializer)) {
                            wide = true;
                        }
                    } else {
                        // Keep serial slots in the sealed store when the handler declares
                        // state effects. Their checked startup transfer precedes READY.
                        if (scalar && !prefix.durable()) {
                            wide |= !prefix.serial();
                            if (unsetState == null) unsetState = peek();
                        }
                        initializer = new Ast.LiteralExpr(null);
                    }
                    // The initializer is one literal, so the next 'let', 'val' or '}'
                    // already ends the field: ';' is optional, as in spec chapter 05.
                    if (!match(SEMICOLON) && !check(LET) && !check(VAL) && !check(RBRACE))
                        throw error(peek(), "sealed actor state field requires ';' or the next field");
                    sealedStateFields.add(new Ast.ProtectedStateField(fieldName, type, initializer, binding));
                }
                consume(RBRACE, "unterminated sealed actor state container");
                wide |= !prefix.durable() && !inspectMachines && methods.isEmpty() && guardsNeedFields();
                if (wide) {
                    // The sealed region holds numbers, text and owned slots that start empty.
                    // Its guards have no loops and no locals that change.
                    // Every other block becomes private fields, which only a guard can reach.
                    if (!methods.isEmpty())
                        throw error(previous(), "a state block with these types must come before the actor's methods");
                    for (Ast.ProtectedStateField field : sealedStateFields) {
                        boolean started = !(field.initializer() instanceof Ast.LiteralExpr literal) || literal.value() != null;
                        fields.add(new Ast.FieldDecl(field.name(), Ast.Visibility.PRIVATE, field.bindingKind(), field.type(),
                                List.of(), started ? field.initializer() : null,
                                field.rebindable() && !dev.oreslang.runtime.SealedOwnedState.scalar(field.type())));
                    }
                    blockFields = fields.size();
                    sealedStateFields.clear();
                    continue;
                }
                // Serial slots can instead be initialized by a checked,
                // unconditional startup transfer before the actor publishes READY.
                if (sealedStateFields.isEmpty() && !inspectMachines && !prefix.durable())
                    throw error(previous(), "sealed actor state must contain at least one field");
                continue;
            }
            if (isContextualIdentifier("int") && current + 1 < tokens.size()
                    && ACTOR_CONCURRENCY_FIELDS.contains(tokens.get(current + 1).lexeme())) {
                if (prefix.transport() == Ast.ActorTransport.GENERIC)
                    throw error(peek(), "request_concurrency/message_concurrency require an http/tcp/websocket actor");
                if (!annotations.isEmpty() || mods.visibilitySeen || mods.async
                        || mods.generator || mods.isStatic || mods.isAbstract
                        || mods.shared || mods.untrusted || mods.structural
                        || mods.nonLexical || mods.trapped)
                    throw error(peek(), "actor concurrency declarations cannot use modifiers or annotations");
                advance(); // int is a contextual type name
                Token propertyName = consume(IDENT, "expected actor concurrency property");
                String property = propertyName.lexeme();
                if (property.equals("requestConcurrency"))
                    throw error(propertyName, "requestConcurrency is now spelled request_concurrency");
                if (property.equals("messageConcurrency"))
                    throw error(propertyName, "messageConcurrency is now spelled message_concurrency");
                consume(EQUAL, "actor concurrency configuration requires a constant initializer");
                Token value = consume(INT, "actor concurrency must be a positive integer literal");
                int count;
                try {
                    count = Integer.parseInt(value.lexeme().replace("_", ""));
                } catch (NumberFormatException overflow) {
                    throw error(value, "actor concurrency limit exceeds the supported int range");
                }
                if (count < 1) throw error(value, "actor concurrency must be >= 1");
                consume(SEMICOLON, "actor concurrency configuration requires ';'");
                if (property.equals("request_concurrency")) {
                    if (declaredRequestConcurrency) throw error(value, "duplicate request_concurrency");
                    requestConcurrency = count;
                    declaredRequestConcurrency = true;
                } else {
                    if (declaredMessageConcurrency) throw error(value, "duplicate message_concurrency");
                    messageConcurrency = count;
                    declaredMessageConcurrency = true;
                }
                continue;
            }
            if (isLegacyFnSpelling()) {
                if (mods.isStatic) throw error(peek(), "static actor functions use 'static fnc', not 'static fn'");
                throw error(peek(), "actor methods omit 'fn'/'fnc'; declare the method name directly");
            }
            if (isContextualIdentifier("constructor")) {
                throw error(peek(),
                        "actors do not declare constructors; actor state is initialized by the actor runtime");
            }
            if (check(DEFINE) || check(CLASS) || check(MODULE) || check(INTERFACE)
                    || check(TRAIT) || check(TYPE) || check(ACTOR) || check(ISOACTOR)) {
                throw error(peek(),
                        "declarations cannot be nested inside actors; declare nested types at file or module scope");
            }

            if (isBindingKind(peek().type())) {
                if (isAbstract) {
                    throw error(peek(), "abstract actor parents must be stateless; only leaf actors own state");
                }
                validateActorFieldModifiers(mods);
                Token declared = peek();
                Ast.FieldDecl field = parseField(annotations, mods.visibility);
                // A const is not state and may stay in the body.
                if (declared.type() != CONST)
                    throw error(declared, "E_ACTOR_FIELD: actor '" + name + "' has the plain field '" + field.name()
                            + "'; declare its state in state { }");
                fields.add(field);
                continue;
            }
            if (isContextualIdentifier("final") && checkNext(IDENT)) {
                if (isAbstract) {
                    throw error(peek(), "abstract actor parents must be stateless; no inherited state fields");
                }
                validateActorFieldModifiers(mods);
                fields.add(parseFinalActorField(annotations, mods.visibility));
                continue;
            }

            rejectObsoleteMethodIntroducer();
            boolean explicitFnc = match(FNC);
            boolean explicitMethod = matchExplicitMethodMarker();
            if (explicitFnc && explicitMethod) {
                throw error(previous(), "an instance member cannot combine 'fnc' and 'mtd' markers");
            }
            if (explicitFnc || explicitMethod) {
                mods = mergeModifiers(mods, parseModifiers());
            }
            if (prefix.durable() && check(IDENT) && java.util.Set.of("load_state", "save_state").contains(peek().lexeme()))
                throw error(peek(), "E_DURABLE_HOOK_OVERRIDE: the runtime stores the state of a durable actor; remove " + peek().lexeme());
            validateActorMethodModifiers(mods, isAbstract);
            if (mods.isStatic && explicitMethod) {
                throw error(previous(), "static actor functions use 'static fnc', not 'static mtd'");
            }
            if (mods.isStatic && !explicitFnc) {
                consume(FNC, "static actor functions must be declared with 'static fnc'");
            }
            if (check(LT) || (isContextualIdentifier("mtd") && checkNext(LT)
                    && !adjacent(tokens.get(current), tokens.get(current + 1)))) {
                throw error(peek(), "wrapped return-first actor methods require dedicated lifecycle admission");
            }
            // A return-type-first head leaves the return type at peek(), not
            // the method name. Do not let this spelling bypass the dedicated
            // lifecycle/CONTROL admission rules below.
            String returnFirstActorName = peekReturnFirstCallableName();
            if (returnFirstActorName != null && java.util.Set.of(
                    "tear_down", "handle_state", "handle_state_ro", "handle_state_w", "state_ro", "state_w", "on_panic", "on_throw",
                    "on_throws", "on_raise", "on_recover").contains(returnFirstActorName)) {
                throw error(peek(), "return-first actor lifecycle/CONTROL method '"
                        + returnFirstActorName + "' is reserved; use the checked legacy hook declaration");
            }
            // Reserved lifecycle and unhandled-failure methods must not be
            // silently treated as ordinary actor methods before runtime
            // teardown dispatch and typed exceptional-effect lowering exist.
            if (check(IDENT) && peek().lexeme().equals("tear_down")) {
                Ast.MethodDecl teardown = parseMethod(annotations, mods);
                // tear_down is a runtime-only lifecycle entry point, not an
                // ordinary user-invokable actor method. One that waits is a susp method.
                if (teardown.isStatic() || teardown.async()
                        || teardown.arity() != 0
                        || !teardown.genericParameters().isEmpty()
                        || !teardown.returnType().name().equals("void")
                        || !teardown.returnType().arguments().isEmpty()) {
                    throw error(previous(),
                            "actor tear_down must be a nonstatic, zero-argument, "
                                    + "nongeneric void lifecycle method");
                }
                if (methods.stream().anyMatch(m -> m.name().equals("tear_down"))) {
                    throw error(previous(), "actor tear_down may be declared only once");
                }
                methods.add(teardown);
                continue;
            }
            // handle_state is reserved for a future intrinsic. A user
            // method with this name can spoof the critical-loan API, so no
            // actor may declare it while compiler-owned lowering is absent.
            if (check(IDENT) && isStateAccessIntrinsic(peek().lexeme())) {
                throw error(peek(), "actor " + peek().lexeme() + " is compiler-owned; "
                        + "user-defined state-loan authority is forbidden");
            }
            // Preserve critical as explicit AST metadata. It is never an
            // ordinary method called 'critical', and generic execution is
            // still rejected before TypeChecker expansion or raw evaluation.
            if (isContextualIdentifier("critical")) {
                Token criticalToken = advance();
                if (!annotations.isEmpty() || mods.visibilitySeen || mods.async
                        || mods.suspends || mods.generator || mods.isStatic
                        || mods.isAbstract || mods.shared || mods.untrusted
                        || mods.structural || mods.nonLexical || mods.trapped) {
                    throw error(criticalToken,
                            "critical actor method cannot have modifiers or annotations");
                }
                int criticalBodyStartToken = current;
                Ast.MethodDecl parsed = parseMethod(List.of(), mods);
                // No nested await or cooperative yield can run while an
                // actor-owned exclusive state loan is held. Scan the complete
                // parsed method token span, including lambda/defer/loop bodies;
                // merely checking the outer method's suspends flag is unsafe.
                // Once checked MIR exists it must enforce this transitively
                // through the complete call graph as well.
                for (int i = criticalBodyStartToken; i < current; i++) {
                    Token token = tokens.get(i);
                    if (token.type() == AWAIT
                            || (token.type() == RT && i + 1 < current
                                    && tokens.get(i + 1).lexeme().equals("cooperate"))) {
                        throw error(token,
                                "critical state loan cannot await or cooperate");
                    }
                }
                if (parsed.name().equals("receive") || parsed.name().equals("on_start")
                        || parsed.name().equals("tear_down") || isStateAccessIntrinsic(parsed.name())
                        || parsed.name().equals("on_panic")) {
                    throw error(criticalToken,
                            "critical actor method cannot define runtime lifecycle or intrinsics");
                }
                if (parsed.body().isEmpty() || parsed.isAbstract()
                        || parsed.isStatic() || parsed.async() || parsed.suspends()
                        || parsed.structural() || !parsed.genericParameters().isEmpty()
                        || !parsed.effects().equals(Ast.EffectSpec.none())) {
                    throw error(criticalToken,
                            "critical method requires non-suspending checked body");
                }
                methods.add(new Ast.MethodDecl(
                        parsed.name(), parsed.visibility(), false, false,
                        false, false, false, parsed.explicitReceiverType(),
                        parsed.genericParameters(), parsed.parameters(), parsed.returnType(),
                        parsed.annotations(), parsed.body(), parsed.effects(), true));
                continue;
            }
            if (check(IDENT) && peek().lexeme().equals("on_panic")) {
                throw error(peek(), "actor-local on_panic is forbidden: "
                        + "panic goes directly to the supervisor CONTROL lane");
            }
            if (check(IDENT) && (peek().lexeme().equals("on_throw")
                    || peek().lexeme().equals("on_throws")
                    || peek().lexeme().equals("on_raise")
                    || peek().lexeme().equals("on_recover"))) {
                throw error(peek(), "actor unhandled-failure on_* handlers require "
                        + "compiler-enforced exhaustiveness and CONTROL dispatch; "
                        + "source handlers are not yet enabled");
            }
            serialScalarActor = prefix.serial() && prefix.transport() == Ast.ActorTransport.GENERIC
                    && actorKind != Ast.ActorKind.UNTRUSTED && !sealedStateFields.isEmpty()
                    && sealedStateFields.stream().allMatch(field -> dev.oreslang.runtime.SealedOwnedState.scalar(field.type()));
            try { methods.add(parseMethod(annotations, mods, isAbstract, false)); }
            finally { serialScalarActor = false; serialGuard = null; }
        }

        consume(terminator, braceStyle
                ? "expected '}' to close actor " + name
                : "expected 'end' to close actor " + name);
        plainActorFields = List.of();
        declaredGuards = null;
        if (methods.stream().anyMatch(m -> m.name().equals("take_init")))
            throw error(previous(), "E_INIT_TAKE: take_init is reserved for actor startup");
        if (!initInts.isEmpty()) {
            if (!parents.isEmpty() || !generics.isEmpty() || prefix.transport() != Ast.ActorTransport.GENERIC
                    || actorKind == Ast.ActorKind.UNTRUSTED)
                throw error(previous(), "E_INIT_SCHEMA: unsupported actor profile");
            if (methods.stream().filter(m -> m.name().equals("on_start")).count() != 1)
                throw error(previous(), "E_INIT_SCHEMA: expected one on_start");
        }
        if (prefix.serial() && (requestConcurrency != 1 || messageConcurrency != 1)) {
            throw error(previous(), "serial actors require requestConcurrency = 1 and messageConcurrency = 1");
        }
        if (unsetState != null && methods.stream().noneMatch(m -> m.name().equals("init") || m.name().equals("on_start")))
            throw error(unsetState, "sealed actor state field needs a literal initializer, or an init or on_start that sets it");
        if (declaredSealedState && fields.size() != blockFields)
            throw error(previous(), "sealed actor state cannot mix ordinary actor fields");
        if (prefix.durable() && !declaredSealedState)
            throw error(previous(), "a durable actor needs a state block: 'state { let int count = 0; }'");
        List<Ast.MethodDecl> ownMethods = List.copyOf(methods);
        List<dev.oreslang.ast.ActorMigration> migrations = new ArrayList<>();
        for (PendingMigration pending : pendingMigrations) {
            try {
                migrations.add(lowerActorMigration(pending, migrations.size(), fields, sealedStateFields,
                        ownMethods, methods));
                dev.oreslang.ast.ActorMigration.requireDistinct(migrations);
            } catch (IllegalArgumentException refused) {
                throw error(pending.start(), refused.getMessage());
            }
        }
        if (inspectMachines) {
            if (machine != null || declaredSealedState)
                machineInspections.add(new ActorMachineInspection(name, declaredSealedState, sealedStateFields, machine));
        } else if (machineStart != null) {
            throw error(machineStart, "E_MACHINE_LOWERING_UNSUPPORTED: flat actor state machine parsed; typed ownership/effect lowering is not implemented");
        }
        return new Ast.ClassDecl(
                name, visibility, isAbstract, actorKind, generics, parents, interfaces, fields, null, methods,
                new Ast.ActorConcurrency(prefix.transport(), requestConcurrency, messageConcurrency,
                        prefix.serial(), prefix.unary()),
                sealedStateFields, prefix.durable()
                        ? List.of(new Ast.Annotation(dev.oreslang.types.TypeChecker.DURABLE, List.of()))
                        : blockFields > 0 ? List.of(new Ast.Annotation(dev.oreslang.ast.SealedActorState.BLOCK, List.of())) : List.of(),
                new Ast.ActorMessageContract(receives, emits, sends, initInts), migrations);
    }

    /** A migration block as written. It is checked once the actor's own fields and on_start are known. */
    private record PendingMigration(Token start, boolean reverse, List<dev.oreslang.ast.ActorMigration.Field> header,
                                    String from, String to, List<Object> steps) { }

    private PendingMigration parseActorMigration() {
        Token start = advance();
        boolean reverse = start.lexeme().equals("downgrade");
        String title = dev.oreslang.ast.ActorMigration.title(reverse);
        advance(); // from, to
        List<dev.oreslang.ast.ActorMigration.Field> header = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        consume(LPAREN, "expected '(' after " + title);
        do {
            Token at = peek();
            String type = dev.oreslang.ast.ActorMigration.fieldType(parseTypeRef());
            if (type == null) throw error(at, title + ": state fields are int, bool, double, String, an enum, an array of them, InvertedArray<Name> or ActorRef<Name> here");
            String name = consume(IDENT, "expected a field name").lexeme();
            if (!names.add(name)) throw error(previous(), title + ": duplicate field '" + name + "'");
            header.add(new dev.oreslang.ast.ActorMigration.Field(name, type));
        } while (match(COMMA));
        consume(RPAREN, "expected ')' after the fields of the other version");
        consume(AS, "expected 'as' after the fields of the other version");
        consume(PIPE, "expected '|'");
        String from = consume(IDENT, "expected a name for the state being read").lexeme();
        consume(COMMA, "expected ','");
        String to = consume(IDENT, "expected a name for the state being built").lexeme();
        consume(PIPE, "expected '|'");
        consume(ARROW, "expected '->'");
        consume(LBRACE, "expected '{'");
        List<Object> steps = new ArrayList<>();
        while (!check(RBRACE) && !check(EOF)) {
            if (peek().lexeme().equals("drop") && nextLexemeIs("!") || peek().lexeme().equals("drop!")) {
                if (advance().lexeme().equals("drop")) advance();
                if (!isContextualIdentifier(from)) throw error(peek(), title + ": drop! takes a field of '" + from + "'");
                advance();
                consume(DOT, "expected '.'");
                steps.add(consume(IDENT, "expected a field name").lexeme());
            } else if (isContextualIdentifier(to) && checkNext(DOT)) {
                advance();
                advance();
                String field = consume(IDENT, "expected a field name").lexeme();
                consume(EQUAL, "expected '='");
                steps.add(new dev.oreslang.ast.ActorMigration.Assignment(field, parseExpression()));
            } else {
                throw error(peek(), "E_UPGRADE_MIGRATE_IMPURE: a migration block may only assign fields of '" + to
                        + "' and drop! fields of '" + from + "'");
            }
            consume(SEMICOLON, "expected ';'");
        }
        consume(RBRACE, "unterminated migration block");
        return new PendingMigration(start, reverse, header, from, to, steps);
    }

    private static dev.oreslang.ast.ActorMigration lowerActorMigration(
            PendingMigration block, int index, List<Ast.FieldDecl> fields,
            List<Ast.ProtectedStateField> sealed, List<Ast.MethodDecl> own, List<Ast.MethodDecl> functions) {
        String title = dev.oreslang.ast.ActorMigration.title(block.reverse());
        List<dev.oreslang.ast.ActorMigration.Field> ownFields = dev.oreslang.ast.ActorMigration.fields(fields, sealed);
        if (ownFields == null || ownFields.isEmpty()) {
            throw new IllegalArgumentException(title + ": every state field of the actor must be an int, bool, double, String, enum, array of them, InvertedArray or ActorRef");
        }
        var ownSchema = dev.oreslang.ast.ActorMigration.schema(ownFields);
        var otherSchema = dev.oreslang.ast.ActorMigration.schema(block.header());
        if (ownSchema.equals(otherSchema)) {
            throw new IllegalArgumentException(title
                    + ": these are the actor's own fields, so there is nothing to migrate");
        }
        if (block.from().equals(block.to()) || java.util.stream.Stream.of(block.from(), block.to())
                .anyMatch(name -> name.equals("Integer") || ownSchema.containsKey(name) || otherSchema.containsKey(name)
                        || ownSchema.containsValue(name) || otherSchema.containsValue(name))) {
            throw new IllegalArgumentException(title + ": the two binders need names of their own");
        }
        var source = block.reverse() ? ownFields : block.header();
        var target = block.reverse() ? otherSchema : ownSchema;
        var readable = dev.oreslang.ast.ActorMigration.schema(source);
        java.util.Set<String> read = new java.util.HashSet<>();
        List<String> dropped = new ArrayList<>();
        java.util.LinkedHashMap<String, Ast.Expr> computed = new java.util.LinkedHashMap<>();
        java.util.LinkedHashMap<String, String> arrays = new java.util.LinkedHashMap<>();
        for (Object step : block.steps()) {
            if (step instanceof dev.oreslang.ast.ActorMigration.Assignment assignment) {
                String field = assignment.field();
                if (!target.containsKey(field)) throw new IllegalArgumentException("unknown actor field '" + field + "'");
                if (computed.containsKey(field) || arrays.containsKey(field)) {
                    throw new IllegalArgumentException(
                            "E_UPGRADE_STATE_DUPLICATED: field '" + field + "' is assigned twice");
                }
                if (dev.oreslang.ast.ActorMigration.isArray(target.get(field))) {
                    arrays.put(field, dev.oreslang.ast.ActorMigration.array(title, field, target.get(field),
                            assignment.value(), block.from(), readable, dropped, read));
                    continue;
                }
                computed.put(field, dev.oreslang.ast.ActorMigration.pure(
                        assignment.value(), block.from(), readable, dropped, read));
            } else {
                String field = (String) step;
                if (!readable.containsKey(field)) throw new IllegalArgumentException("unknown actor field '" + field + "'");
                if (dropped.contains(field)) throw new IllegalArgumentException("field '" + field + "' is dropped twice, or after take!");
                dropped.add(field);
            }
        }
        List<String> assigned = new ArrayList<>(computed.keySet());
        assigned.addAll(arrays.keySet());
        var migration = new dev.oreslang.ast.ActorMigration(index, block.reverse(), block.header(),
                assigned, dropped, arrays);
        migration.requireDisposed(ownFields, read, block.from());
        migration.requireSourced(ownFields, dev.oreslang.ast.ActorMigration.literals(fields, sealed, own));
        computed.forEach((field, value) -> functions.add(dev.oreslang.ast.ActorMigration.function(
                migration.function(field), source, target.get(field), value)));
        return migration;
    }

    private void validateActorFieldModifiers(Modifiers modifiers) {
        if (modifiers.visibility == Ast.Visibility.PUBLIC) {
            throw error(peek(), "actor state fields are private; expose state through actor methods");
        }
        if (modifiers.async || modifiers.suspends || modifiers.generator || modifiers.structural || modifiers.nonLexical
                || modifiers.trapped || modifiers.isStatic || modifiers.isAbstract || modifiers.shared || modifiers.untrusted) {
            throw error(peek(), "actor state fields do not accept callable/static/actor modifiers");
        }
    }

    private void validateActorMethodModifiers(Modifiers modifiers, boolean enclosingAbstractActor) {
        if (modifiers.generator || modifiers.nonLexical || modifiers.trapped
                || (modifiers.isAbstract && !enclosingAbstractActor)
                || modifiers.shared || modifiers.untrusted) {
            throw error(peek(), "actor methods do not accept generator, nlex, abstract outside abstract actor, shared, or untrusted modifiers");
        }
    }

    private void rejectForgedCompilerProtocol(String name) {
        // Trait, interface and contract declarations all participate in
        // nominal conformance. No spelling may forge an actor/ownership proof.
        if (java.util.Set.of("Sendable", "Shareable", "Copy", "Drop",
                "Receives", "Supervisor", "ActorLifecycle").contains(name)) {
            throw error(previous(), "protocol '" + name
                    + "' is compiler/runtime-owned; guest declarations cannot grant safety authority");
        }
    }

    private Ast.InterfaceDecl parseContract(Ast.Visibility visibility) {
        if (check(IDENT) && checkNext(FOR)) return parseActorContract(visibility);
        Ast.InterfaceDecl iface = parseInterface(visibility, true);
        return new Ast.InterfaceDecl(iface.name(), iface.visibility(), iface.genericParameters(), iface.parents(), iface.members(), true);
    }

    // Actor-only requirements retain a separate lexical identity. They are
    // never ordinary interface defaults or module-level actor requirements.
    private Ast.InterfaceDecl parseActorContract(Ast.Visibility visibility) {
        String name = consumeTypeDeclarationName("expected actor contract name");
        rejectForgedCompilerProtocol(name);
        consume(FOR, "expected 'for' in actor contract");
        consume(ACTOR, "expected 'actor' as contract target");
        consume(AS, "expected 'as' before actor contract signatures");
        List<Ast.InterfaceMember> members = new ArrayList<>();
        java.util.Set<String> slots = new java.util.HashSet<>();
        java.util.Set<String> fieldNames = new java.util.HashSet<>();
        java.util.Set<String> methodNames = new java.util.HashSet<>();
        while (!check(END) && !check(EOF)) {
            if (attachedStateAuditOnly && (check(LET) || check(VAL))) {
                Ast.BindingKind binding = match(LET) ? Ast.BindingKind.LET : Ast.BindingKind.VAL;
                if (binding == Ast.BindingKind.VAL) consume(VAL, "expected val");
                Ast.TypeRef type = parseTypeRef();
                if (type.inferArguments() || !type.arguments().isEmpty()
                        || (!type.name().equals("int") && !type.name().equals("bool")))
                    throw error(previous(), "actor contract fields require scalar int/bool");
                String field = consume(IDENT, "expected actor contract field name").lexeme();
                if (!fieldNames.add(field) || methodNames.contains(field))
                    throw error(previous(), "duplicate or conflicting actor contract field: " + field);
                consume(SEMICOLON, "actor contract field must be an uninitialized requirement");
                members.add(new Ast.InterfaceFieldDecl(field,type,binding,false));
                continue;
            }
            if (!isContextualIdentifier("mtd"))
                throw error(peek(), "actor contracts accept only mtd signatures");
            advance();
            String method = consumeCallableName("expected actor contract method name");
            if (java.util.Set.of("init", "receive", "send", "end", "end_with_cleanup",
                    "tear_down", "handle_state", "on_panic", "on_throw", "on_throws",
                    "on_raise", "on_recover", "on_start", "on_stop", "on_restart").contains(method))
                throw error(previous(), "actor contract cannot expose runtime-owned hook: " + method);
            consume(LPAREN, "expected '(' before actor contract parameters");
            List<Ast.Param> params = withoutDefaults(parseParametersUntil(RPAREN), "an actor contract method");
            consume(RPAREN, "expected ')' after actor contract parameters");
            if (params.stream().anyMatch(Ast.Param::structural))
                throw error(previous(), "structural actor contract parameters require ownership proof");
            if (!match(COLON, FAT_ARROW))
                throw error(peek(), "actor contract requires explicit return type");
            Ast.TypeRef returns = parseTypeRef();
            consume(SEMICOLON, "actor contract method must be a signature ending with ';'");
            if (!slots.add(method + "/" + params.size()))
                throw error(previous(), "duplicate actor contract method slot: " + method);
            if (fieldNames.contains(method))
                throw error(previous(), "actor contract field/method collision: " + method);
            methodNames.add(method);
            members.add(new Ast.InterfaceFunctionDecl(method, false, List.of(), params, returns));
        }
        consume(END, "expected 'end' after actor contract");
        if (members.isEmpty()) throw error(previous(), "actor contract requires at least one member");
        return new Ast.InterfaceDecl(name, visibility, List.of(), List.of(), members,
                false, Ast.InterfaceKind.ACTOR_CONTRACT);
    }

    private Ast.InterfaceDecl parseDefinedInterface(Ast.Visibility visibility, Token.Type kind) {
        if (kind != TRAIT && kind != INTERFACE) {
            throw error(previous(), "expected trait or interface declaration kind");
        }
        Ast.InterfaceDecl declaration = parseInterface(visibility);
        return new Ast.InterfaceDecl(
                declaration.name(), declaration.visibility(), declaration.genericParameters(),
                declaration.parents(), declaration.members(), false,
                kind == TRAIT ? Ast.InterfaceKind.TRAIT : Ast.InterfaceKind.INTERFACE);
    }

    private Ast.InterfaceDecl parseInterface(Ast.Visibility visibility) { return parseInterface(visibility, false); }

    private Ast.InterfaceDecl parseInterface(Ast.Visibility visibility, boolean moduleContract) {
        String name = consumeTypeDeclarationName("expected interface name");
        // Deny compiler/runtime authority at the shared declaration parser,
        // before parsing parents or members. Every trait/interface/contract
        // spelling (including future parser entrypoints) passes this gate.
        rejectForgedCompilerProtocol(name);
        List<String> generics = parseGenericParameters();
        List<Ast.TypeRef> parents = match(EXTENDS) ? parseTypeRefList() : List.of();
        boolean braceStyle = match(LBRACE);
        if (!braceStyle) match(AS);
        Token.Type terminator = braceStyle ? RBRACE : END;

        List<Ast.InterfaceMember> members = new ArrayList<>();
        while (!check(terminator) && !check(EOF)) {
            List<Ast.Annotation> memberAnnotations = parseAnnotations();
            Modifiers memberModifiers = parseModifiers();
            if (match(DEFINE)) {
                memberModifiers = mergeModifiers(memberModifiers, parseModifiers());
            }
            if (check(MODULE) || check(CLASS) || check(INTERFACE)
                    || check(TRAIT) || check(TYPE)) {
                throw error(peek(),
                        "named type and module declarations are not permitted inside interfaces, traits, or contracts");
            }

            // A module contract may require the presence of a public nominal
            // actor type. This is a type requirement, not a callable or a
            // second actor declaration. It must not confer state authority.
            if (moduleContract && match(ACTOR)) {
                validateNoModifiers(memberModifiers, "module contract actor requirements");
                if (!memberAnnotations.isEmpty()) {
                    throw error(previous(), "contract actor requirements do not accept annotations");
                }
                String actorName = consumeTypeDeclarationName("expected actor type name in module contract");
                consumeMemberTerminator(terminator, "contract actor requirement should end with ';'");
                members.add(new Ast.InterfaceActorDecl(actorName));
                continue;
            }
            if (!moduleContract && check(ACTOR)) {
                throw error(peek(), "actor requirements belong only in module contracts");
            }
            // A receiver method in a module contract requires an actor's
            // existing mailbox-dispatched instance method. This spelling is
            // deliberately NOT an executable free-function declaration.
            // Keep "mtd" available as a type/identifier in field positions.
            boolean actorMethodHead = isContextualIdentifier("mtd")
                    && current + 2 < tokens.size()
                    && tokens.get(current + 1).type() == IDENT
                    && tokens.get(current + 2).type() == LPAREN;
            if (moduleContract && actorMethodHead) {
                advance(); // contextual mtd
                validateOnlyVisibilityModifiers(memberModifiers, "module contract receiver requirements");
                if (!memberAnnotations.isEmpty()) {
                    throw error(previous(), "contract receiver requirements do not accept annotations");
                }
                String methodName = consumeCallableName("expected receiver method name");
                consume(LPAREN, "expected '(' before nominal actor receiver");
                Ast.TypeRef receiver = parseTypeRef();
                if (!receiver.arguments().isEmpty() || receiver.inferArguments()
                        || receiver.isBorrow()) {
                    throw error(previous(), "contract receiver must name a non-generic nominal actor");
                }
                consume(IDENT, "expected actor receiver parameter name");
                consume(RPAREN, "expected ')' after actor receiver");
                consume(LPAREN, "expected '(' before receiver method parameters");
                List<Ast.Param> parameters = withoutDefaults(parseParametersUntil(RPAREN), "an actor receiver method");
                consume(RPAREN, "expected ')' after receiver method parameters");
                if (parameters.stream().anyMatch(Ast.Param::structural)) {
                    throw error(previous(), "structural arguments cannot cross an actor receiver boundary");
                }
                Ast.TypeRef returns = match(FAT_ARROW, COLON) ? parseResultType() : omittedNamedCallableReturn();
                if (!parseCheckedEffects().isEmpty()) {
                    throw error(previous(), "receiver contract checked effects require typed actor-effect lowering");
                }
                consumeMemberTerminator(terminator, "actor receiver requirement should end with ';'");
                members.add(new Ast.InterfaceActorMethodDecl(
                        receiver.name(), methodName, memberModifiers.visibility, parameters, returns));
                continue;
            }
            if (isLegacyFnSpelling()) {
                throw error(peek(), "interface functions are declared with 'fnc', not 'fn'");
            }
            // The optional contextual mtd marker belongs to nominal instance
            // signatures. Module receiver requirements keep their distinct
            // receiver grammar. A method named mtd() or a field typed mtd
            // must not be consumed as a marker.
            if (!moduleContract) rejectObsoleteMethodIntroducer();
            boolean explicitFnc = match(FNC);
            boolean explicitMtd = !moduleContract && isContextualIdentifier("mtd")
                    && !(checkNext(LT) && adjacent(tokens.get(current), tokens.get(current + 1)))
                    && looksLikeNominalInterfaceCallableHead(current + 1);
            if (explicitMtd) {
                if (explicitFnc) {
                    throw error(peek(), "an instance signature cannot combine 'fnc' and 'mtd' markers");
                }
                advance();
            }
            // A bare member with a body is a trait default (handled below), not a signature.
            if (explicitFnc || explicitMtd
                    || ((moduleContract ? check(IDENT) && checkNext(LPAREN)
                                        : looksLikeNominalInterfaceCallableHead(current))
                        && !bareInterfaceMemberHasBody())) {
                memberModifiers = mergeModifiers(memberModifiers, parseModifiers());
                validateInterfaceCallableModifiers(memberModifiers, !moduleContract);
                CallableStructural callableStructural = normalizeCallableStructural(memberAnnotations, memberModifiers.structural);
                if (!callableStructural.annotations().isEmpty()) {
                    throw error(previous(),
                            "interface-member annotations are not represented by the current AST; "
                                    + "only @structural is accepted here and unsupported annotations must not be silently discarded");
                }
                // Newable may declare an explicitly named factory contract.
                // Keep `new` reserved as a local identifier and constructor
                // keyword; only declaration-member names admit this token.
                Ast.TypeRef prefixResult = moduleContract ? null : parseReturnFirstTypeIfPresent(true);
                String memberName = match(NEW)
                        ? "new"
                        : consumeCallableName("expected interface function name");
                List<String> memberGenerics = parseGenericParameters();
                consume(LPAREN, "expected '(' after interface function name");
                boolean mutableReceiver = !moduleContract && parseInterfaceReceiver();
                List<Ast.Param> params = parseParametersUntil(RPAREN);
                consume(RPAREN, "expected ')' after interface parameters");
                Ast.TypeRef returns = prefixResult != null
                        ? validateReturnFirstType(prefixResult, List.of())
                        : match(FAT_ARROW, COLON) ? parseResultType() : omittedNamedCallableReturn();
                Ast.EffectSpec effects = parseCheckedEffects();
                if (prefixResult != null) {
                    consume(SEMICOLON, "return-first interface/trait signature should end with ';'");
                } else {
                    consumeMemberTerminator(terminator, "interface function signature should end with ';'");
                }
                members.add(new Ast.InterfaceFunctionDecl(memberName, callableStructural.enabled(), memberGenerics, params, returns, effects,
                        mutableReceiver, waits(memberModifiers)));
                continue;
            }

            // Canonical callable members without 'fnc': `name(): T;` is a
            // required signature; `name(): T { ... }` additionally supplies a
            // trait default that implementing classes inherit unless they
            // declare the same method themselves.
            if (!moduleContract && looksLikeInterfaceMethodHead(current)
                    && !isBindingKind(peek().type())) {
                Modifiers m = memberModifiers;
                // Interface/trait members are public contract members.
                Modifiers methodModifiers = new Modifiers(Ast.Visibility.PUBLIC, true, m.async(),
                        m.suspends(), m.generator(), m.generatorStarred(), m.structural(),
                        m.nonLexical(), m.trapped(), m.isStatic(), m.isAbstract(), m.shared(),
                        m.untrusted());
                Ast.MethodDecl method = parseMethod(memberAnnotations, methodModifiers, true, false);
                members.add(new Ast.InterfaceFunctionDecl(method.name(), method.structural(),
                        method.genericParameters(), method.parameters(), method.returnType(),
                        method.effects(), OwnershipChecker.declaresWritableReceiver(method)
                                || OwnershipChecker.infersReceiver(method)
                                        && OwnershipChecker.assignsSelfField(method.body()), method.async() || method.suspends()));
                if (!method.isAbstract()) {
                    traitDefaults.computeIfAbsent(name, ignored -> new ArrayList<>()).add(method);
                }
                match(SEMICOLON);
                continue;
            }

            validateNoModifiers(memberModifiers, "interface fields");
            if (!memberAnnotations.isEmpty()) {
                throw error(previous(),
                        "interface-field annotations are not represented by the current AST and must not be silently discarded");
            }

            // A bare module-contract field requires readable access only.
            // Explicit bindings retain the current rebindability/referent model.
            Ast.BindingKind fieldBindingKind = moduleContract ? null : Ast.BindingKind.VAL;
            boolean fieldMutableReferent = !moduleContract;
            if (isBindingKind(peek().type())) {
                fieldBindingKind = parseBindingKind();
                fieldMutableReferent = parseReferentMutability(fieldBindingKind);
            }

            if (check(IDENT) && checkNext(COLON)) {
                String fieldName = advance().lexeme();
                consume(COLON, "expected ':' after interface field name");
                Ast.TypeRef type = parseEnclosedTypeRef();
                consumeMemberTerminator(terminator, "interface field signature should end with ';'");
                members.add(new Ast.InterfaceFieldDecl(
                        fieldName, type, fieldBindingKind, fieldMutableReferent));
                continue;
            }

            Ast.TypeRef type = parseEnclosedTypeRef();
            String fieldName = consume(IDENT, "expected interface field name").lexeme();
            consumeMemberTerminator(terminator, "interface field signature should end with ';'");
            members.add(new Ast.InterfaceFieldDecl(
                    fieldName, type, fieldBindingKind, fieldMutableReferent));
        }

        consume(terminator, braceStyle ? "expected '}' to close interface " + name : "expected 'end' to close interface " + name);
        return new Ast.InterfaceDecl(name, visibility, generics, parents, members, moduleContract);
    }

    // A generic type-first field (e.g. Box<T> value;) is not a method.
    // Inspect token kinds only; declaration validation is performed once by
    // parseGenericParameters after admission, without speculative parsing.
    // Reject only a distinguishable obsolete declaration header, not an
    // ordinary callable named method() or a type-first field method value.
    // Token-based lookahead naturally handles comments and newlines.
    private void rejectObsoleteMethodIntroducer() {
        if (isContextualIdentifier("method") && looksLikeInterfaceMethodHead(current + 1)) {
            throw error(peek(), "OBSOLETE_METHOD_INTRODUCER: obsolete method introducer; use mtd");
        }
    }

    /**
     * The receiver of an interface signature: {@code (self)(...)}, {@code (mut self)(...)}
     * or {@code (mut self, ...)}. A signature has no body, so it can't rename the receiver.
     * Returns whether the method may write its object. There is no body to infer that from.
     */
    private boolean parseInterfaceReceiver() {
        int start = current;
        boolean mutable = match(MUT);
        boolean ownList = checkNext(RPAREN) && current + 2 < tokens.size()
                && tokens.get(current + 2).type() == LPAREN;
        if (mutable && ownList && check(IDENT)) {
            throw error(peek(), "an interface method names its receiver 'self', not '" + peek().lexeme() + "'");
        }
        if (!check(SELF) || !checkNext(RPAREN) && !checkNext(COMMA)) {
            current = start;
            return false;
        }
        advance();
        if (match(COMMA)) {
            if (check(RPAREN)) {
                throw error(peek(), "receiver 'self' must be followed by a value parameter after ','");
            }
        } else if (ownList) {
            advance();
            advance();
        }
        rejectSecondReceiver(current);
        return mutable;
    }

    private boolean looksLikeNominalInterfaceCallableHead(int index) {
        if (looksLikeInterfaceMethodHead(index)) return true;
        int mark = current;
        try {
            current = index;
            return looksLikeReturnFirstCallableHead(true);
        } finally {
            current = mark;
        }
    }

    private boolean looksLikeInterfaceMethodHead(int index) {
        if (index + 1 >= tokens.size() || tokens.get(index).type() != IDENT) return false;
        if (tokens.get(index + 1).type() == LPAREN) return true;
        if (tokens.get(index + 1).type() != LT) return false;
        int cursor = index + 2;
        while (cursor < tokens.size() && tokens.get(cursor).type() == IDENT) {
            cursor++;
            if (cursor >= tokens.size()) return false;
            if (tokens.get(cursor).type() == GT) {
                return cursor + 1 < tokens.size() && tokens.get(cursor + 1).type() == LPAREN;
            }
            if (tokens.get(cursor++).type() != COMMA) return false;
        }
        return false;
    }

    private List<Ast.TypeRef> parseTypeRefList() {
        List<Ast.TypeRef> refs = new ArrayList<>();
        do refs.add(parseTypeRef()); while (match(COMMA));
        return refs;
    }

    private Ast.FieldDecl parseField(List<Ast.Annotation> annotations, Ast.Visibility visibility) {
        rejectNonCallableReturnAnnotation(annotations, "fields");
        rejectCallableStructuralAnnotation(annotations, "fields");
        Ast.BindingKind kind = parseBindingKind();
        rejectConstTypeDeclaration(kind);
        boolean mutableReferent = parseReferentMutability(kind);
        Ast.TypeRef type = null;
        String name;
        if (check(IDENT) && checkNext(EQUAL)) {
            name = advance().lexeme();
        } else {
            type = parseEnclosedTypeRef();
            name = consume(IDENT, "expected field name").lexeme();
        }
        Ast.Expr initializer = (match(EQUAL) || (type != null && match(COLON))) ? parseExpression() : null;
        if (type == null && initializer == null) {
            throw error(previous(), "inferred field '" + name + "' requires an initializer");
        }
        consumeExpressionStatementTerminator(initializer, "field declaration should end with ';'");
        if (type != null) type = applyTypeMetadataAnnotations(type, annotations, false);
        return new Ast.FieldDecl(name, visibility, kind, type, annotations, initializer, mutableReferent);
    }

    private boolean looksLikeTypeFirstClassField() {
        int mark = current;
        try {
            match(MUT); // Explicit mutable referent is independent of finality.
            parseEnclosedTypeRef();
            if (!check(IDENT)) return false;
            advance();
            return check(COLON) || check(EQUAL) || check(SEMICOLON);
        } catch (IllegalArgumentException ex) {
            return false;
        } finally {
            current = mark;
        }
    }

    private Ast.FieldDecl parseTypeFirstClassField(
            List<Ast.Annotation> annotations, Ast.Visibility visibility) {
        rejectNonCallableReturnAnnotation(annotations, "fields");
        rejectCallableStructuralAnnotation(annotations, "fields");
        boolean isFinal = matchContextualIdentifier("final");
        boolean compileTimeOnly = isFinal && match(CONST);
        boolean mutableReferent = match(MUT);
        if (compileTimeOnly && mutableReferent) {
            throw error(previous(), "'final const' fields cannot request a mutable referent");
        }
        Ast.TypeRef type = applyTypeMetadataAnnotations(parseEnclosedTypeRef(), annotations, false);
        String name = consume(IDENT, "expected class field name after type").lexeme();
        // `T name;` defers initialization to the constructor (definite assignment
        // is checked there); `final` fields keep immutable val storage.
        if (match(SEMICOLON)) {
            if (compileTimeOnly) {
                throw error(previous(), "'final const' field '" + name + "' requires a constant initializer");
            }
            return new Ast.FieldDecl(name, visibility, isFinal || attoBlankFields ? Ast.BindingKind.VAL : Ast.BindingKind.LET,
                    type, annotations, null, mutableReferent, isFinal, false);
        }
        if (!match(COLON, EQUAL)) {
            throw error(peek(), "class field initializer requires ':' or '='");
        }
        Ast.Expr initializer = parseExpression();
        consumeExpressionClassFieldTerminator(initializer, "field declaration should end with ';'");
        // Slot reassignment and mutation through its stored referent are
        // separate capabilities. 'final' does NOT silently grant mutable
        // referent access; only an explicit 'mut' modifier requests it.
        // AttoLang v2: an omitted class-field binder means val, irrespective
        // of the referent's mutability. Historical unversioned .ores parsing
        // remains intentionally unchanged until an explicit migration.
        Ast.BindingKind kind = isFinal || canonicalAttoSource
                ? Ast.BindingKind.VAL : Ast.BindingKind.LET;
        return new Ast.FieldDecl(name, visibility, kind, type, annotations, initializer,
                mutableReferent, isFinal, compileTimeOnly);
    }

    private Ast.FieldDecl parseColonField(List<Ast.Annotation> annotations, Ast.Visibility visibility) {
        rejectNonCallableReturnAnnotation(annotations, "fields");
        rejectCallableStructuralAnnotation(annotations, "fields");
        String name = consume(IDENT, "expected field name").lexeme();
        consume(COLON, "expected ':' after field name");
        Ast.TypeRef type = parseEnclosedTypeRef();
        Ast.Expr initializer = match(EQUAL) ? parseExpression() : null;
        Ast.BindingKind kind = hasAnnotation(annotations, "FromJson") ? Ast.BindingKind.LET : Ast.BindingKind.VAL;
        type = applyTypeMetadataAnnotations(type, annotations, false);
        consumeExpressionClassFieldTerminator(initializer, "field declaration should end with ';'");
        return new Ast.FieldDecl(name, visibility, kind, type, annotations, initializer);
    }

    /** Actor-state 'final name: Type' is a const/immutable field spelling. */
    private Ast.FieldDecl parseFinalActorField(List<Ast.Annotation> annotations, Ast.Visibility visibility) {
        rejectNonCallableReturnAnnotation(annotations, "actor fields");
        rejectCallableStructuralAnnotation(annotations, "fields");
        consumeContextualIdentifier("final", "expected 'final' actor field");
        String name = consume(IDENT, "expected field name after 'final'").lexeme();
        consume(COLON, "expected ':' after final field name");
        Ast.TypeRef type = applyTypeMetadataAnnotations(parseEnclosedTypeRef(), annotations, false);
        Ast.Expr initializer = match(EQUAL) ? parseExpression() : null;
        consumeExpressionClassFieldTerminator(initializer, "final actor field should end with ';'");
        return new Ast.FieldDecl(name, visibility, Ast.BindingKind.CONST,
                type, annotations, initializer, false, true, false);
    }

    private Ast.FieldDecl parseModuleBinding(List<Ast.Annotation> annotations, Ast.Visibility visibility) {
        rejectNonCallableReturnAnnotation(annotations, "module bindings");
        rejectCallableStructuralAnnotation(annotations, "module bindings");
        Ast.BindingKind kind = parseBindingKind();
        rejectConstTypeDeclaration(kind);
        boolean mutableReferent = parseReferentMutability(kind);
        Ast.TypeRef type = null;
        String name;
        // `fnc(` starts a function type; the shorthand is `const fnc name = ...`.
        boolean functionShorthand = !checkNext(LPAREN) && match(FNC);
        if (functionShorthand && (kind != Ast.BindingKind.CONST || mutableReferent)) {
            throw error(previous(), "lambda binding shorthand requires 'const fnc'");
        }
        if (functionShorthand) name = consume(IDENT, "expected function binding name").lexeme();
        else if (looksLikeNamedCallableBindingSignature()) {
            name = advance().lexeme();
            type = parseNamedCallableBindingSignature();
        } else if (check(IDENT) && checkNext(EQUAL)) name = advance().lexeme();
        else {
            type = parseEnclosedTypeRef();
            name = consume(IDENT, "expected binding name").lexeme();
        }
        if (type != null) type = applyTypeMetadataAnnotations(type, annotations, false);
        consume(EQUAL, "module bindings require an initializer");
        Ast.Expr initializer = parseExpression();
        if (functionShorthand && !(initializer instanceof Ast.LambdaExpr)) {
            throw error(previous(), "'const fnc' requires a lambda initializer");
        }
        consumeExpressionStatementTerminator(initializer, "module binding should end with ';'");
        return new Ast.FieldDecl(name, visibility, kind, type, annotations, initializer, mutableReferent);
    }

    private Ast.MethodDecl parseMethod(List<Ast.Annotation> annotations, Modifiers mods) {
        return parseMethod(annotations, mods, false, false);
    }

    private Ast.MethodDecl parseMethod(List<Ast.Annotation> annotations, Modifiers mods,
                                       boolean enclosingAbstractClass, boolean allowWrapped) {
        java.util.NavigableMap<Integer, Token> outer = renamedReceiver;
        String outerName = receiverName;
        renamedReceiver = null;
        receiverName = null;
        int start = current;
        try {
            Ast.MethodDecl method = parseMethodDeclaration(
                    annotations, mods, enclosingAbstractClass, allowWrapped);
            if (renamedReceiver != null) rejectSelfInRenamedMethod(start);
            return method;
        } finally {
            // Tokens after this method belong to other declarations.
            if (renamedReceiver != null) renamedReceiver.tailMap(current, true).forEach(tokens::set);
            renamedReceiver = outer;
            receiverName = outerName;
        }
    }

    /** Original tokens of the method being parsed when its receiver is renamed, by index. */
    private java.util.NavigableMap<Integer, Token> renamedReceiver;
    /** The receiver's name in that method; null while it is {@code self}. */
    private String receiverName;

    /**
     * {@code name(mut this)(params)} names the receiver {@code this}. The
     * receiver name is local to the method (atto-spec
     * field-sensitive-borrow-effects-v1, receiver binding), so its uses are
     * read as the receiver token and every rule for {@code self} applies.
     * A declaration of the same name is then not an identifier, which is how
     * shadowing the receiver is rejected.
     */
    private void renameReceiver(String name) {
        receiverName = name;
        renamedReceiver = new java.util.TreeMap<>();
        for (int i = current; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.type() != IDENT || !token.lexeme().equals(name)) continue;
            Token.Type before = i == 0 ? null : tokens.get(i - 1).type();
            if (before == DOT || before == DOUBLE_COLON) continue; // a member with the same name
            renamedReceiver.put(i, token);
            tokens.set(i, new Token(SELF, token.lexeme(), token.line(), token.column()));
        }
    }

    /**
     * A method has one receiver. In the parameter list starting at {@code at},
     * {@code mut self}, or {@code self} with no name after it, is a second one;
     * {@code self other} is a parameter of the enclosing class type.
     */
    private void rejectSecondReceiver(int at) {
        int depth = 0;
        for (int i = at; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == EOF || type == RPAREN && depth == 0) return;
            if (type == LPAREN || type == LBRACKET || type == LBRACE) depth++;
            if (type == RPAREN || type == RBRACKET || type == RBRACE) depth--;
            if (type != SELF || depth != 0 || i + 1 >= tokens.size()) continue;
            Token.Type next = tokens.get(i + 1).type();
            boolean starts = i == at || tokens.get(i - 1).type() == COMMA || tokens.get(i - 1).type() == MUT;
            if (starts && (next == COMMA || next == RPAREN)) {
                throw error(tokens.get(i), "a method has one receiver; '" + tokens.get(i).lexeme()
                        + "' is a second one");
            }
        }
    }

    /** Renaming the receiver does not leave {@code self} behind as a second name for it. */
    private void rejectSelfInRenamedMethod(int start) {
        for (int i = start; i < current; i++) {
            if (tokens.get(i).type() == SELF && !renamedReceiver.containsKey(i)) {
                throw error(tokens.get(i), "this method names its receiver '"
                        + receiverName + "'; 'self' is not bound here");
            }
        }
    }

    private Ast.MethodDecl parseMethodDeclaration(List<Ast.Annotation> annotations, Modifiers mods,
                                       boolean enclosingAbstractClass, boolean allowWrapped) {
        CallableStructural structural = normalizeCallableStructural(annotations, mods.structural);
        annotations = structural.annotations();
        Ast.TypeRef prefixReturnType = parseReturnFirstTypeIfPresent(allowWrapped);
        String name = parseMethodName();
        List<String> generics = parseGenericParameters();
        consume(LPAREN, "expected '(' after method name");

        Ast.TypeRef receiverType = null;
        List<Ast.Param> params;
        // `mut name` followed by `)(` has no type, so it cannot be a parameter.
        if (check(MUT) && checkNext(IDENT) && current + 3 < tokens.size()
                && tokens.get(current + 2).type() == RPAREN && tokens.get(current + 3).type() == LPAREN) {
            Token receiver = tokens.get(current + 1);
            if (receiver.lexeme().equals("_")) throw error(receiver, "'_' cannot name a mutable receiver");
            renameReceiver(receiver.lexeme());
        }
        boolean mutableReceiver = check(MUT) && checkNext(SELF);
        if (mods.isStatic && (check(SELF) || mutableReceiver)) {
            throw error(peek(), "static class functions do not have a self receiver");
        }

        // A leading receiver is never a value parameter or overload discriminator:
        //   method(self, Type value)       -> default read-only receiver
        //   method(self)                   -> default read-only receiver, zero args
        //   method(mut self, Type value)   -> mutable receiver
        // The receiver may have its own parentheses:
        //   method(self)(params)           -> default read-only receiver
        //   method(mut self)(params)       -> mutable receiver
        //   method(mut this)(params)       -> mutable receiver named 'this'
        //   method(self Foo)(params)       -> explicitly typed receiver
        // Ordinary instance methods without a receiver marker also receive self.
        int parameterStart = current;
        boolean explicitReceiver = false;
        boolean inlineReceiver = false;
        boolean inlineReceiverComma = false;
        if (mutableReceiver) {
            advance(); // mut
            consume(SELF, "mutable receiver syntax is 'mut self'");
            if (match(COMMA)) {
                inlineReceiver = true;
                inlineReceiverComma = true;
            } else if (check(RPAREN) && !checkNext(LPAREN)) {
                inlineReceiver = true;
            } else {
                Ast.TypeRef target = check(RPAREN) ? Ast.TypeRef.simple("self") : parseTypeRef();
                receiverType = Ast.TypeRef.borrowed(target, true);
                explicitReceiver = true;
            }
            if (inlineReceiver) {
                receiverType = Ast.TypeRef.borrowed(Ast.TypeRef.simple("self"), true);
            }
        } else if (check(SELF)) {
            advance();
            if (match(COMMA)) {
                inlineReceiver = true;
                inlineReceiverComma = true;
            } else if (check(RPAREN)) {
                inlineReceiver = true;
                if (checkNext(LPAREN)) { // method(self)(params) is method(self, params)
                    advance();
                    advance();
                }
            } else {
                Ast.TypeRef candidateReceiver = parseTypeRef();
                if (check(RPAREN) && checkNext(LPAREN)) {
                    receiverType = candidateReceiver;
                    explicitReceiver = true;
                } else {
                    current = parameterStart;
                }
            }
        }

        if (inlineReceiver || explicitReceiver) rejectSecondReceiver(explicitReceiver ? current + 2 : current);
        if (inlineReceiver) {
            if (inlineReceiverComma && check(RPAREN)) {
                throw error(peek(), "receiver 'self' must be followed by a value parameter after ','");
            }
            params = parseParametersUntil(RPAREN);
            consume(RPAREN, "expected ')' after inline self receiver and method parameters");
        } else if (explicitReceiver) {
            consume(RPAREN, "expected ')' after explicit self receiver");
            consume(LPAREN, mutableReceiver
                    ? "explicit mutable receiver form is method(mut self)(params)"
                    : "explicit receiver form is method(self Type)(params)");
            params = parseParametersUntil(RPAREN);
            consume(RPAREN, "expected ')' after method parameters");
        } else {
            params = parseParametersUntil(RPAREN);
            consume(RPAREN, "expected ')' after method parameters");
        }

        // A keyword-delimited method requires the explicit slim-arrow return
        // spelling and a contiguous '::' header/body boundary. Braced
        // methods continue accepting either return-type spelling.
        boolean arrowMethodBody = check(ARROW);
        Ast.TypeRef returnType = prefixReturnType == null
                ? parseReturnType(annotations)
                : validateReturnFirstType(prefixReturnType, annotations);
        Ast.EffectSpec effects = parseCheckedEffects();
        declaresStateAuthority = matchContextualIdentifier("using");
        serialGuard = serialScalarActor && !declaresStateAuthority && !mods.isStatic && name.equals("receive")
                ? SerialValueGuard.forMail(params) : null;
        declaredGuards = null;
        if (declaresStateAuthority) {
            annotations = new ArrayList<>(annotations);
            java.util.Set<String> modes = new java.util.HashSet<>();
            do {
                if (!matchContextualIdentifier("state")) throw error(peek(), "expected state.read or state.write");
                consume(DOT, "expected '.' after state");
                String mode = consumeMemberName();
                if (!java.util.Set.of("read", "write").contains(mode) || !modes.add(mode))
                    throw error(previous(), "invalid or duplicate state capability");
                annotations.add(new Ast.Annotation(mode.equals("read")
                        ? dev.oreslang.runtime.SealedScalarState.READ_AUTHORITY
                        : dev.oreslang.runtime.SealedScalarState.WRITE_AUTHORITY, List.of()));
            } while (match(COMMA));
            if (!plainActorFields.isEmpty()) {
                annotations.removeIf(annotation -> annotation.name().equals(dev.oreslang.runtime.SealedScalarState.READ_AUTHORITY)
                        || annotation.name().equals(dev.oreslang.runtime.SealedScalarState.WRITE_AUTHORITY));
                declaredGuards = modes;
                guardedMethod = name;
                declaresStateAuthority = false;
            }
        }
        // An abstract class may declare required slots as `name(args): Type;`.
        // Such signatures are abstract, but remain private unless explicitly pub.
        // Their identity is still name + arity only.
        // Outside abstract classes, a stray semicolon is never a method body.
        boolean implicitAbstract = check(SEMICOLON) && !mods.isAbstract && enclosingAbstractClass;
        if (check(SEMICOLON) && !mods.isAbstract && !enclosingAbstractClass) {
            throw error(peek(), "signature-only method '" + name
                    + "' requires an abstract class or explicit 'abstract' modifier");
        }
        List<Ast.Stmt> body;
        if (mods.isAbstract || implicitAbstract) {
            // A required slot has no body regardless of return-type position.
            // Require the literal semicolon; an empty block is not a signature.
            consume(SEMICOLON, "abstract method should end with ';'");
            body = List.of();
        } else if (prefixReturnType != null) {
            body = parseReturnFirstCallableBody(!effects.isEmpty());
        } else if (mods.isStatic && !arrowMethodBody && match(ARROW)) {
            body = parseInlineCallableExpressionBody();
        } else if (match(DOUBLE_COLON)) {
            if (!arrowMethodBody) {
                throw error(previous(), "end-delimited methods require '-> ReturnType ::'");
            }
            if (attoCallableVersion != null) {
                body = parseVersionedCommaTailBody();
            } else {
                body = parseEndDelimitedCallableBody("method '" + name + "'");
            }
        } else if (attoCallableVersion == null && arrowMethodBody && !check(LBRACE)) {
            body = parseEndDelimitedCallableBody("method '" + name + "'");
        } else if (attoCallableVersion == AttoCallableVersion.V1
                && arrowMethodBody && !check(LBRACE)) {
            body = parseVersionedCommaTailBody();
        } else if (attoCallableVersion == AttoCallableVersion.V2
                && arrowMethodBody && !check(LBRACE)) {
            body = parseUntil(END);
            consume(END, "expected 'end' after v2 statement method body");
        } else body = parseBlock();
        if (serialGuard != null && serialGuard.used()) {
            body = serialGuard.lower(body);
            annotations = new ArrayList<>(annotations);
            annotations.add(new Ast.Annotation(dev.oreslang.runtime.SealedScalarState.WRITE_AUTHORITY, List.of()));
        }
        if (inlineReceiver && !mutableReceiver) {
            // Explicit read-only `self` receiver: field-mutation inference must not upgrade it.
            annotations = new ArrayList<>(annotations);
            annotations.add(new Ast.Annotation("$ReadonlySelf", List.of()));
        }
        // Elide the lifetime of a direct readonly field of self. The
        // ownership pass still proves the actual receiver and its scope.
        if (!mods.isStatic && !mods.async && !mods.suspends && !mods.isAbstract
                && !mutableReceiver && !structural.enabled() && generics.isEmpty()
                && params.isEmpty() && returnType != null && returnType.name().equals("Borrow")
                && !returnType.inferArguments() && returnType.arguments().size() == 1
                && body.size() == 1 && body.getFirst() instanceof Ast.ReturnStmt returned
                && returned.value() instanceof Ast.MemberExpr field
                && field.receiver() instanceof Ast.NameExpr self && self.name().equals("self")) {
            returnType = Ast.TypeRef.borrowed(returnType.arguments().getFirst(), false);
            body = List.of(new Ast.ReturnStmt(new Ast.RuntimeCallExpr("borrow", List.of(field))));
        }
        return new Ast.MethodDecl(name, mods.visibility, mods.isStatic, mods.isAbstract || implicitAbstract, mods.async, mods.suspends, structural.enabled(),
                receiverType, generics, settleMutParameters(params, body), returnType, annotations, body, effects);
    }

    private String parseMethodName() {
        // Canonical `override` member modifier: an explicit redefinition of an
        // inherited method (same meaning as @Override on the method).
        if (isContextualIdentifier("override") && checkNext(IDENT)
                && current + 2 < tokens.size()
                && (tokens.get(current + 2).type() == LPAREN || tokens.get(current + 2).type() == LT)) {
            advance();
        }
        // `new` remains reserved as an expression keyword, but an explicit
        // user-authored method/factory signature may name it. This alone does
        // not synthesize a static factory or grant Newable implementation.
        if (match(NEW)) {
            return "new";
        }
        if (match(LBRACKET)) {
            String namespace = consume(IDENT, "expected symbol namespace").lexeme();
            consume(DOT, "expected '.' in symbol method");
            String symbol = consume(IDENT, "expected symbol name").lexeme();
            consume(RBRACKET, "expected ']' after symbol method");
            if (!namespace.equals("Symbol")) throw error(previous(), "symbol methods must use Symbol.<name>");
            return namespace + "." + symbol;
        }
        return consumeCallableName("expected method name (methods omit 'fnc')");
    }


    /**
     * '_' is a wildcard/inference hole, not a bindable user type identity.
     * Keep the same admission boundary for all nominal/structural type names
     * and for forward declarations to prevent accidental namespace aliases.
     */
    private String consumeTypeDeclarationName(String diagnostic) {
        Token name = consume(IDENT, diagnostic);
        if ("_".equals(name.lexeme())) {
            throw error(name, "'_' cannot be used as a declared type name");
        }
        return name.lexeme();
    }

    private Ast.AttachedActorStateDecl parseAttachedState() {
        consumeContextualIdentifier("state", "expected state");
        consumeContextualIdentifier("on", "expected on");
        consume(ACTOR, "expected actor after state on");
        String actor = consumeTypeDeclarationName("expected nominal actor name");
        consume(AS, "attached state requires as");
        consume(LBRACE, "attached state requires a private field block");
        var fields = new ArrayList<Ast.ProtectedStateField>();
        var names = new java.util.HashSet<String>();
        while (!check(RBRACE) && !check(EOF)) {
            if (fields.size() >= 64) throw error(peek(), "attached state exceeds 64 fields");
            Ast.BindingKind binding;
            if (match(LET)) binding = Ast.BindingKind.LET;
            else if (match(VAL)) binding = Ast.BindingKind.VAL;
            else throw error(peek(), "attached state requires private let/val fields");
            Ast.TypeRef type = parseTypeRef();
            if (type.inferArguments() || !type.arguments().isEmpty()
                    || (!type.name().equals("int") && !type.name().equals("bool")))
                throw error(previous(), "attached state requires scalar int/bool fields");
            String name = consume(IDENT, "expected state field name").lexeme();
            if (!names.add(name)) throw error(previous(), "duplicate attached state field");
            consume(COLON, "attached state requires ':' literal initializer");
            Ast.Expr init = parseExpression();
            if (!(init instanceof Ast.LiteralExpr literal)
                    || (type.name().equals("int") ? !(literal.value() instanceof Long)
                                                  : !(literal.value() instanceof Boolean)))
                throw error(previous(), "attached state requires exact scalar literal initializer");
            consume(SEMICOLON, "attached state field requires ';'");
            fields.add(new Ast.ProtectedStateField(name,type,init,binding));
        }
        consume(RBRACE, "unterminated attached state");
        if (fields.isEmpty()) throw error(previous(), "attached state requires at least one field");
        return new Ast.AttachedActorStateDecl(actor,fields);
    }

    private Ast.StandaloneActorDecl parseDeclaredActor(List<Ast.Annotation> annotations, Modifiers before) {
        Token start = advance(); // contextual declare
        if (!annotations.isEmpty() || before.visibilitySeen || before.async || before.suspends
                || before.generator || before.structural || before.nonLexical || before.trapped
                || before.isStatic || before.isAbstract || before.shared || before.untrusted) {
            throw error(start, "actor declarations must start with 'declare'; visibility follows it");
        }
        Modifiers after = parseModifiers();
        validateOnlyVisibilityModifiers(after, "declared actors");
        consume(ACTOR, "expected actor after declare");
        String name = consumeTypeDeclarationName("expected declared actor name");
        List<Ast.TypeRef> interfaces = match(IMPLEMENTS, IMPL) ? parseTypeRefList() : List.of();
        consume(SEMICOLON, "declared actor must end with ';' and cannot supply a body");
        return new Ast.StandaloneActorDecl(name, null, after.visibility, Ast.ActorKind.SHARED, interfaces);
    }

    // Complete non-generic alias declarations use the same AST and checker
    // as define type. Keep legacy semicolon-only forwards on their own path.
    private boolean completeTypeAliasAhead() {
        int i = current + 1;
        if (i < tokens.size() && (tokens.get(i).type() == PUB || tokens.get(i).type() == PRIVATE)) i++;
        return i + 2 < tokens.size() && tokens.get(i).type() == TYPE
                && tokens.get(i + 1).type() == IDENT && tokens.get(i + 2).type() == EQUAL;
    }

    private Ast.TypeAliasDecl parseCompleteDeclaredAlias(List<Ast.Annotation> annotations, Modifiers before) {
        Token start = advance();
        if (!annotations.isEmpty() || before.visibilitySeen || before.async || before.suspends
                || before.generator || before.structural || before.nonLexical || before.trapped
                || before.isStatic || before.isAbstract || before.shared || before.untrusted) {
            throw error(start, "complete type declarations must start with 'declare'; visibility follows it");
        }
        Modifiers after = parseModifiers();
        validateOnlyVisibilityModifiers(after, "complete type declarations");
        consume(TYPE, "expected type after declare");
        String name = consumeTypeDeclarationName("expected declared alias name");
        consume(EQUAL, "expected '=' in complete type declaration");
        Ast.TypeRef target = parseTypeRef();
        // Strict terminator: never discard refinements or attached bodies.
        consume(SEMICOLON, "complete type declaration must end with ';'");
        return recordVisibility(new Ast.TypeAliasDecl(name, after.visibility, List.of(), target), after);
    }

    private ForwardType parseForwardType(List<Ast.Annotation> annotations, Modifiers before) {
        Token start = advance(); // contextual 'declare'; do not reserve it globally
        if (!annotations.isEmpty() || before.visibilitySeen || before.async || before.suspends
                || before.generator || before.structural || before.nonLexical || before.trapped
                || before.isStatic || before.isAbstract || before.shared || before.untrusted) {
            throw error(start, "forward declarations must start with 'declare'; visibility follows it");
        }
        Modifiers after = parseModifiers();
        if (after.async || after.suspends || after.generator || after.structural
                || after.nonLexical || after.trapped || after.isStatic || after.isAbstract
                || after.shared || after.untrusted) {
            throw error(start, "forward declarations accept only private/pub visibility");
        }
        if (!match(TYPE, TRAIT, INTERFACE)) {
            throw error(peek(), "'declare' supports only type, trait or interface");
        }
        Token.Type kind = previous().type();
        String name = consumeTypeDeclarationName("expected forward type name");
        List<String> generics = parseGenericParameters();
        consume(SEMICOLON, "forward declaration must end with ';' and cannot supply a body");
        return new ForwardType(kind, name, after.visibility, List.copyOf(generics));
    }

    private static String definedName(Ast.Decl declaration) {
        if (declaration instanceof Ast.TypeAliasDecl alias) return alias.name();
        if (declaration instanceof Ast.InterfaceDecl iface) return iface.name();
        if (declaration instanceof Ast.ClassDecl klass) return klass.name();
        if (declaration instanceof Ast.FunctionDecl fn) return fn.name();
        if (declaration instanceof Ast.FieldDecl field) return field.name();
        return null;
    }

    private void validateForwardTypes(List<ForwardType> declarations, List<Ast.Decl> definitions, String scope) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (ForwardType forward : declarations) {
            if (!seen.add(forward.name())) {
                throw new IllegalArgumentException("duplicate forward declaration '" + forward.name() + "' in " + scope);
            }
            Ast.Decl definition = null;
            for (Ast.Decl candidate : definitions) {
                // Value-side functions and bindings occupy a distinct namespace.
                // They cannot satisfy a forward type, but also must not make an
                // otherwise valid type signature spuriously ambiguous.
                if (!(candidate instanceof Ast.TypeAliasDecl
                        || candidate instanceof Ast.InterfaceDecl
                        || candidate instanceof Ast.ClassDecl)) continue;
                if (!forward.name().equals(definedName(candidate))) continue;
                if (candidate instanceof Ast.TypeAliasDecl alias && typeDenotations.contains(alias)) {
                    throw new IllegalArgumentException("type denotation '" + forward.name()
                            + "' cannot complete a forward declaration in " + scope);
                }
                if (definition != null) {
                    throw new IllegalArgumentException("ambiguous forward type '" + forward.name()
                            + "': multiple definitions in " + scope);
                }
                definition = candidate;
            }
            if (definition == null) {
                throw new IllegalArgumentException("unresolved forward declaration '"
                        + forward.name() + "' in " + scope + "; cross-file forwards are not supported");
            }
            Token.Type actual;
            List<String> generics;
            Ast.Visibility visibility;
            if (definition instanceof Ast.TypeAliasDecl alias) {
                actual = TYPE;
                generics = alias.genericParameters();
                visibility = alias.visibility();
            } else if (definition instanceof Ast.InterfaceDecl iface) {
                actual = switch (iface.declarationKind()) {
                    case CONTRACT -> CONTRACT;
                    case TRAIT -> TRAIT;
                    case INTERFACE -> INTERFACE;
                    case ACTOR_CONTRACT -> throw new IllegalArgumentException(
                            "actor-only contracts cannot complete ordinary forward declarations: " + iface.name());
                };
                generics = iface.genericParameters();
                visibility = iface.visibility();
            } else {
                throw new IllegalArgumentException("forward type '" + forward.name()
                        + "' resolved to a value declaration instead of a type/trait/interface in " + scope);
            }
            if (actual != forward.kind()) {
                throw new IllegalArgumentException("forward declaration kind mismatch for '"
                        + forward.name() + "' in " + scope + ": expected " + forward.kind()
                        + " but definition is " + actual);
            }
            if (!generics.equals(forward.generics())) {
                throw new IllegalArgumentException("forward declaration generic parameter mismatch for '"
                        + forward.name() + "' in " + scope);
            }
            if (visibility != forward.visibility()) {
                throw new IllegalArgumentException("forward declaration visibility mismatch for '"
                        + forward.name() + "' in " + scope + "; cannot widen or narrow visibility");
            }
        }
    }

    /**
     * Closed nominal enum declaration. Newlines, commas, or semicolons separate
     * cases. Tags are stable positive identities; omitted tags increase from 1.
     */
    /** Methods declared in an enum body, lowered to `Enum$method(Enum self, ...)` functions. */
    private final List<Ast.Decl> pendingEnumMethods = new ArrayList<>();

    private void parseEnumMethod(String enumName, java.util.Set<String> names) {
        Token start = consume(IDENT, "expected enum method name");
        if (!names.add(start.lexeme())) {
            throw error(start, "duplicate enum method and case identifier " + start.lexeme());
        }
        consume(LPAREN, "expected '(' after enum method name");
        List<Ast.Param> params = new ArrayList<>();
        params.add(new Ast.Param(Ast.TypeRef.simple(enumName), "self"));
        params.addAll(withoutDefaults(parseParametersUntil(RPAREN), "an enum method"));
        consume(RPAREN, "expected ')' after enum method parameters");
        Ast.TypeRef returns = match(COLON, FAT_ARROW) ? parseTypeRef() : Ast.TypeRef.simple("void");
        List<Ast.Stmt> body = parseBlock();
        match(SEMICOLON);
        pendingEnumMethods.add(new Ast.FunctionDecl(enumName + "$" + start.lexeme(), Ast.CallableKind.FNC,
                Ast.Visibility.PUBLIC, false, false, false, false, false, Ast.ActorKind.NONE, List.of(),
                params, returns, List.of(), body));
    }

    /**
     * Brace-delimited enum declarations use local declaration-order tags.
     * Explicit stable tags and enum methods retain the existing as/end syntax.
     * Both forms enter the same nominal enum registry and payload checks.
     */
    /** `<T, K: Eq>` after the name of an enum. */
    private List<Ast.EnumParameter> parseEnumParameters() {
        if (!match(LT)) return List.of();
        List<Ast.EnumParameter> parameters = new ArrayList<>();
        do {
            Token name = consume(IDENT, "expected generic parameter name");
            if (name.lexeme().equals("_") || parameters.stream().anyMatch(each -> each.name().equals(name.lexeme()))) {
                throw error(name, "invalid or duplicate generic parameter '" + name.lexeme() + "'");
            }
            Token bound = match(COLON) ? consume(IDENT, "expected a generic bound after ':'") : null;
            if (bound != null && !bound.lexeme().equals("Eq")) {
                throw error(bound, "E_GENERIC_BOUND: an enum takes the bound Eq, not " + bound.lexeme());
            }
            parameters.add(new Ast.EnumParameter(name.lexeme(), bound != null));
        } while (match(COMMA));
        consume(GT, "expected '>' after generic parameters");
        return parameters;
    }

    private Ast.EnumDecl parseCanonicalEnum(String name, List<Ast.EnumParameter> parameters) {
        List<Ast.EnumCase> cases = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        while (!check(RBRACE) && !check(EOF)) {
            Token start = consume(IDENT, "expected enum case name");
            if (!names.add(variantName(start))) {
                throw error(start, "duplicate enum case " + start.lexeme());
            }
            if (cases.size() >= 4096) {
                throw error(start, "enum exceeds 4096 cases");
            }
            Ast.TypeRef payload = check(LBRACE) ? parseTypeRef() : null;
            if (payload != null && !payload.isRecordType()) {
                throw error(start, "canonical enum payload must be a closed record type");
            }
            cases.add(new Ast.EnumCase(variantName(start), payload, cases.size() + 1));
            if (!match(COMMA) && !check(RBRACE)) {
                throw error(peek(), "canonical enum cases require commas");
            }
        }
        consume(RBRACE, "expected '}' after enum " + name);
        if (cases.isEmpty()) {
            throw error(previous(), "enum must declare at least one case");
        }
        return new Ast.EnumDecl(name, parameters, cases);
    }

    private Ast.EnumDecl parseTaggedEnum() {
        String name = consume(IDENT, "expected enum name").lexeme();
        List<Ast.EnumParameter> parameters = parseEnumParameters();
        if (match(LBRACE)) return parseCanonicalEnum(name, parameters);
        consume(AS, "expected 'as' after enum name");
        List<Ast.EnumCase> cases = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        java.util.Set<Integer> tags = new java.util.HashSet<>();
        int nextTag = 1;
        while (!check(END) && !check(EOF)) {
            if (check(IDENT) && checkNext(LPAREN)) {
                if (!parameters.isEmpty()) throw error(peek(), "methods of a generic enum are not supported");
                parseEnumMethod(name, names);
                continue;
            }
            Token start = consume(IDENT, "expected enum case name");
            if (!names.add(variantName(start))) {
                throw error(start, "duplicate enum case " + start.lexeme());
            }
            Ast.TypeRef payload = match(COLON) || check(LBRACE) ? parseTypeRef() : null;
            int tag;
            if (match(EQUAL)) {
                long raw = Long.parseLong(
                        consume(INT, "expected positive enum tag")
                                .lexeme().replace("_", ""));
                if (raw < 1 || raw > Integer.MAX_VALUE) {
                    throw error(previous(),
                            "enum tags must be positive 32-bit integers");
                }
                tag = (int) raw;
            } else {
                tag = nextTag;
            }
            if (tag < nextTag) {
                throw error(start,
                        "enum tags must increase monotonically; retired tags cannot be reused");
            }
            if (!tags.add(tag)) {
                throw error(start, "duplicate enum tag " + tag);
            }
            cases.add(new Ast.EnumCase(variantName(start), payload, tag));
            if (tag == Integer.MAX_VALUE) {
                nextTag = Integer.MAX_VALUE;
            } else {
                nextTag = tag + 1;
            }
            boolean separator = match(COMMA, SEMICOLON);
            if (tag == Integer.MAX_VALUE && !check(END)) {
                throw error(start,
                        "cannot implicitly increment enum tag after INT32_MAX");
            }
            if (!separator && !check(END)
                    && peek().line() <= previous().line()) {
                throw error(peek(),
                        "enum cases require separate lines, commas, or semicolons");
            }
        }
        consume(END, "expected 'end' after enum " + name);
        if (cases.isEmpty()) {
            throw error(previous(), "enum must declare at least one case");
        }
        if (cases.size() > 4096) {
            throw error(previous(), "enum exceeds 4096 cases");
        }
        return new Ast.EnumDecl(name, parameters, cases);
    }

    private Ast.TypeAliasDecl parseTypeDenotation(List<Ast.Annotation> annotations, Modifiers before) {
        Token start = advance(); // contextual, only at a declaration boundary
        validateNoModifiers(before, "modifiers before denote");
        if (!annotations.isEmpty()) throw error(start, "denote does not accept declaration annotations");
        Modifiers after = parseModifiers();
        validateOnlyVisibilityModifiers(after, "type denotations");
        consume(TYPE, "expected 'type' after denote");
        String name = consumeTypeDeclarationName("expected denoted type name");
        List<String> generics = parseGenericParameters();
        consume(EQUAL, "expected '=' in type denotation");
        Ast.TypeRef target = enclosedType(this::parseAliasTarget);
        // Never route through the legacy alias parser's attachment or optional
        // terminator rules. This construct creates only a transparent type slot.
        consume(SEMICOLON, "type denotation must end with ';'");
        Ast.TypeAliasDecl alias = new Ast.TypeAliasDecl(name, after.visibility, generics, target);
        typeDenotations.add(alias);
        return recordVisibility(alias, after);
    }

    /**
     * {@code defined} is true after {@code define}: there {@code define type X as T;}
     * means the same as {@code define type X = T;} (atto-spec
     * decisions/2027-01-01-type-definitions-and-bare-shapes.md, TDS-01).
     */
    private Ast.TypeAliasDecl parseTypeAlias(Ast.Visibility visibility, boolean defined) {
        // The contextual marker must be followed by a name. In particular,
        // legacy declarations such as `type alias = int;` continue to use
        // "alias" as their actual identifier rather than a new reserved word.
        boolean namedAlias = check(IDENT) && peek().lexeme().equals("alias") && checkNext(IDENT);
        if (namedAlias) advance();
        String name = consumeTypeDeclarationName("expected type alias name");
        List<String> generics = parseGenericParameters();
        if (namedAlias) {
            consume(AS, "expected 'as' after named type alias");
        } else if (!(defined && match(AS))) {
            consume(EQUAL, defined ? "expected '=' or 'as' in type alias" : "expected '=' in type alias");
        }
        if ((check(TILDE) || check(STRUCTURAL) || isContextualIdentifier("structural")) && checkNext(LBRACE)) {
            // TDS-05: `~{x: int}` and `structural {x: int}` name an open shape.
            advance();
            Ast.TypeRef shape = parseTypeAtom();
            consumeStatementTerminator("type alias should end with ';'");
            return new Ast.TypeAliasDecl(name, visibility, generics, Ast.TypeRef.openShape(shape));
        }
        boolean directStruct = check(STRUCT) && checkNext(LBRACE);
        Ast.TypeRef target = enclosedType(this::parseAliasTarget);
        if (directStruct && isContextualIdentifier("with") &&
                (checkNext(LBRACE) || (current + 1 < tokens.size()
                    && List.of("constructor", "mtd", "pub", "private").contains(tokens.get(current + 1).lexeme())))) {
            parseStructAttachmentTarget(name, visibility);
        }
        // A refinement is not an ordinary transparent alias: never erase
        // its predicate at this parser boundary. Enable this syntax only
        // together with typed proof-preserving rules + Zorde lowering.
        if (isContextualIdentifier("with") || check(AS)) {
            throw error(peek(), "refined type alias requires checked constraint HIR, "
                    + "Zorde exact-value validation and proof-preserving runtime lowering; "
                    + "with/as constraints are not yet executable");
        }
        consumeStatementTerminator("type alias should end with ';'");
        return new Ast.TypeAliasDecl(name, visibility, generics, target);
    }

    private boolean hasDirectStructAttachment() {
        if (!check(STRUCT) || !checkNext(IDENT) || current + 2 >= tokens.size()
                || tokens.get(current + 2).type() != LBRACE) return false;
        int depth = 0;
        for (int i = current + 2; i < tokens.size(); i++) {
            Token.Type kind = tokens.get(i).type();
            if (kind == LBRACE) depth++;
            else if (kind == RBRACE && --depth == 0)
                return i + 1 < tokens.size() && tokens.get(i + 1).lexeme().equals("with");
        }
        return false;
    }

    private Ast.Decl parseDirectStructAttachment(Ast.Visibility visibility) {
        consume(STRUCT, "expected struct after define");
        String name = consumeTypeDeclarationName("expected struct name");
        parseClosedAggregateType(true);
        parseStructAttachmentTarget(name, visibility);
        throw error(peek(), "attached struct value ABI required before execution");
    }

    /** Validate grouped/chained struct member headers through the ordinary
     * callable parser; never return a transparent alias after discarding them.
     * A real nominal struct member AST and value ABI are still required. */
    private void parseStructAttachmentTarget(String name, Ast.Visibility visibility) {
        Token attachment = peek();
        List<Ast.ConstructorDecl> constructors = new ArrayList<>();
        List<Ast.MethodDecl> methods = new ArrayList<>();
        do {
            advance(); // contextual 'with'
            boolean grouped = match(LBRACE);
            if (grouped && check(RBRACE)) {
                throw error(peek(), "struct with block requires a constructor or mtd");
            }
            do {
                if (constructors.size() + methods.size() >= 256) {
                    throw error(peek(), "too many attached struct members");
                }
                Modifiers mods = parseModifiers();
                validateOnlyVisibilityModifiers(mods, "attached struct target members");
                if (isContextualIdentifier("constructor")) {
                    Token member = peek();
                    Ast.ConstructorDecl ctor = parseConstructor(List.of(), mods, name, visibility, false);
                    if (constructors.stream().anyMatch(prior ->
                            sameAttachedParameterTypes(prior.parameters(), ctor.parameters()))) {
                        throw error(member, "duplicate attached struct constructor signature");
                    }
                    constructors.add(ctor);
                } else if (isContextualIdentifier("mtd")) {
                    Token member = advance();
                    Ast.MethodDecl method = parseMethod(List.of(), mods);
                    if (methods.stream().anyMatch(prior -> prior.name().equals(method.name())
                            && sameAttachedParameterTypes(prior.parameters(), method.parameters()))) {
                        throw error(member, "duplicate attached struct method signature");
                    }
                    methods.add(method);
                } else {
                    throw error(peek(), "expected attached struct constructor or mtd");
                }
            } while (grouped && !check(RBRACE) && !check(EOF));
            if (grouped) consume(RBRACE, "expected '}' after struct with members");
        } while (isContextualIdentifier("with"));
        throw error(attachment, "attached struct members parsed; nominal value ABI and checked initialization required before execution");
    }

    private boolean sameAttachedParameterTypes(List<Ast.Param> left, List<Ast.Param> right) {
        if (left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) {
            if (!sameType(left.get(i).type(), right.get(i).type())) return false;
        }
        return true;
    }

    private List<Ast.Annotation> parseAnnotations() {
        List<Ast.Annotation> result = new ArrayList<>();
        // The current compiler has no registered repeatable annotation schema.
        // Reject duplicates before any target-specific transformation or AST retention.
        java.util.Set<String> seen = new java.util.HashSet<>();
        while (match(AT)) {
            String name = consume(IDENT, "expected annotation name").lexeme();
            // These names claim code generation, target selection or ABI effects.
            // Until a typed annotation registry and AOT lowering exist, retaining
            // them as inert metadata would silently change program semantics.
            if (List.of("derive", "Derive", "repr", "Repr", "align",
                    "cfg", "Cfg", "inline", "Inline", "expand", "GenerateBuilder",
                    "GenerateSchema", "GenerateClient", "ActorMessage",
                    "PipelineStage", "RequiresState",
                    "Critical", "Effects", "RequiresPermission", "Permission",
                    "GrantPermission", "Unsafe", "Trusted", "Untrusted",
                    "AllowAll", "CallerRole", "CallableBy", "ActorMiddleware",
                    "ActorMaxThreads",
                    // An injected state handle is a capability, not inert metadata.
                    // Reject before parsing nested arguments such as
                    // @Inject(MutableStateContainer()) to avoid parse-error
                    // misclassification and, more importantly, silent admission.
                    "Inject", "StateBacked", "MutableStateContainer",
                    "StateContainer", "DefaultArgVals").contains(name)) {
                throw error(previous(), "@" + name
                        + " requires compile-time semantic validation and guest-AOT lowering; not implemented");
            }
            // A mutable-state injection is a compiler effect, never inert
            // annotation metadata. Reserve only this requested intrinsic;
            // other annotation names keep their existing source behavior.
            if (name.equals("Inject") && (check(LPAREN) || check(LT))
                    && current + 1 < tokens.size()
                    && tokens.get(current + 1).type() == IDENT
                    && tokens.get(current + 1).lexeme().equals("MutableStateContainer")) {
                throw error(previous(), "@Inject(MutableStateContainer(...)) requires "
                        + "compiler-checked private state-region lowering; not implemented");
            }
            List<Ast.TypeRef> args = new ArrayList<>();
            Token.Type close = null;
            if (match(LT)) close = GT;
            else if (match(LPAREN)) close = RPAREN;
            if (close != null) {
                if (!check(close)) {
                    do {
                        if (check(IDENT) && checkNext(EQUAL)) {
                            String parameterName = advance().lexeme();
                            consume(EQUAL, "expected '=' after named annotation parameter");
                            args.add(Ast.TypeRef.namedParameter(parameterName, parseMetaValue()));
                        } else {
                            args.add(parseMetaValue());
                        }
                    } while (match(COMMA));
                }
                consume(close, "expected annotation terminator");
            }
            List<Ast.TypeRef> canonicalArgs = canonicalizeNamedParameters(args);
            if (!seen.add(name)) {
                throw error(previous(), "duplicate @" + name
                        + " annotation; repeatable annotations require a registered schema");
            }
            result.add(new Ast.Annotation(name, canonicalArgs));
        }
        return result;
    }

    private Modifiers parseModifiers() { return parseModifiers(false); }

    private Modifiers parseModifiers(boolean actorBareCriticalAstOnly) {
        return parseModifiers(actorBareCriticalAstOnly, false);
    }

    // Only a complete existing iterator method head in a class member lane
    // is distinct from the unsupported package-visibility qualifier.
    private boolean looksLikePublicIteratorMethodHead() {
        return current + 5 < tokens.size()
                && tokens.get(current).type() == LBRACKET
                && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 1).lexeme().equals("Symbol")
                && tokens.get(current + 2).type() == DOT
                && tokens.get(current + 3).type() == IDENT
                && (tokens.get(current + 3).lexeme().equals("iterator")
                    || tokens.get(current + 3).lexeme().equals("asyncIterator"))
                && tokens.get(current + 4).type() == RBRACKET
                && tokens.get(current + 5).type() == LPAREN;
    }

    private Modifiers parseModifiers(boolean actorBareCriticalAstOnly, boolean classMember) {
        Ast.Visibility visibility = Ast.Visibility.PRIVATE;
        boolean async = false;
        boolean suspends = false;
        boolean generator = false;
        boolean generatorStarred = false;
        boolean structural = false;
        boolean nonLexical = false;
        boolean trapped = false;
        boolean isStatic = false;
        boolean isAbstract = false;
        boolean shared = false;
        boolean untrusted = false;
        boolean visibilitySeen = false;
        boolean suspendsSeen = false;
        boolean generatorSeen = false;
        boolean structuralSeen = false;
        boolean nonLexicalSeen = false;
        boolean trapSeen = false;
        boolean staticSeen = false;
        boolean abstractSeen = false;
        boolean sharedSeen = false;
        boolean untrustedSeen = false;

        while (true) {
            // The target critical-fnc contract is intentionally NOT enabled
            // by this parser: no typed guard owner, FIFO admission or transitive
            // no-suspend proof is wired for arbitrary methods. Reject the
            // modifier explicitly rather than allowing a misleading
            // fall-through parse error or a silently unsynchronized function.
            // A method literally named critical(...) is left to the normal
            // callable-name path during migration.
            if (isContextualIdentifier("critical") && !checkNext(LPAREN)) {
                // The narrow actor-local legacy AST lane retains the critical
                // bit for checked rejection. Never enable the generic modifier,
                // return-first signatures, or critical-read/write here.
                if (actorBareCriticalAstOnly && checkNext(IDENT)
                        && current + 2 < tokens.size()
                        && tokens.get(current + 2).type() == LPAREN
                        && !isAdjacentCompoundKeyword("critical", "read")
                        && !isAdjacentCompoundKeyword("critical", "write")) break;
                if (suspends || checkNext(SUSPENDS)) {
                    throw error(peek(), "E_CALLABLE_MODIFIERS: critical suspends callable is forbidden");
                }
                throw error(peek(), "E_CRITICAL_UNSUPPORTED: critical fnc requires an authenticated owned guard and verified no-suspend effects");
            }
            // These spellings are recognized but deliberately unavailable
            // until typed RW admission / actor pipeline source lowering is
            // implemented. Never admit them as ordinary method names or
            // silently degrade the read mode to an exclusive write gate.
            if (isAdjacentCompoundKeyword("critical", "read")
                    || isAdjacentCompoundKeyword("critical", "write")) {
                throw error(peek(), "reader/writer critical declaration requires "
                        + "checked protected-state effects and scheduler-owned RW permits");
            }
            if (isAdjacentCompoundKeyword("transform", "pipe")) {
                throw error(peek(), "transform-pipe actor requires "
                        + "typed pipeline role, forwarding and transport lowering");
            }
            if (match(PUB)) {
                // A package-scoped member cannot be represented by today's
                // two-valued PRIVATE/PUBLIC AST. Never erase [pkg] and widen
                // access across tenant or package boundaries.
                if (check(LBRACKET) && !(classMember && looksLikePublicIteratorMethodHead())) {
                    throw error(peek(), "E_PKG_VISIBILITY_UNSUPPORTED: pub[pkg] requires "
                            + "an authenticated package scope and non-widening compiler lowering");
                }
                if (visibilitySeen) throw error(previous(), "duplicate/conflicting visibility modifier");
                visibilitySeen = true;
                visibility = Ast.Visibility.PUBLIC;
            } else if (match(PRIVATE)) {
                if (visibilitySeen) throw error(previous(), "duplicate/conflicting visibility modifier");
                visibilitySeen = true;
                visibility = Ast.Visibility.PRIVATE;
            } else if ((isContextualIdentifier("protected") || isContextualIdentifier("internal"))
                    && current + 1 < tokens.size()
                    && tokens.get(current + 1).type() != LPAREN
                    && tokens.get(current + 1).type() != DOT
                    && tokens.get(current + 1).type() != EQUAL
                    && tokens.get(current + 1).type() != COLON
                    && tokens.get(current + 1).type() != SEMICOLON
                    && tokens.get(current + 1).type() != COMMA) {
                // `protected` (class + subclasses) and `internal` (this
                // module/file) are both closed to outside callers. This
                // backend has two visibilities, so both map fail-closed to
                // PRIVATE; subclass access to protected members is not modelled.
                advance();
                if (visibilitySeen) throw error(previous(), "duplicate/conflicting visibility modifier");
                visibilitySeen = true;
                visibility = Ast.Visibility.PRIVATE;
            } else if (match(ASYNC)) {
                // `async` is an alias of `susp`: a call yields T, not Future<T>.
                // Decision 2026-12-31 in atto-spec. The formatter prefers `susp`.
                if (suspendsSeen) throw error(previous(), "duplicate suspension modifier: 'susp', 'suspends' and 'async' mean the same");
                suspendsSeen = true;
                suspends = true;
            } else if (match(SUSPENDS) || matchContextualSuspendModifier()) {
                if (suspendsSeen) throw error(previous(), "duplicate suspension modifier: 'susp', 'suspends' and 'async' mean the same");
                suspendsSeen = true;
                suspends = true;
            } else if (match(GENERATOR)) {
                if (generatorSeen) throw error(previous(), "duplicate 'generator' modifier");
                generatorSeen = true;
                generator = true;
                // Plain 'generator' remains a legacy modifier only when a
                // callable kind follows. Bare declarations require a starred
                // marker so 'generator values()' cannot become accidental syntax.
                generatorStarred = match(STAR);
            } else if (check(IDENT) && peek().lexeme().equals("gen") && checkNext(STAR)) {
                Token gen = advance();
                advance(); // '*'
                if (generatorSeen) throw error(gen, "duplicate generator modifier");
                generatorSeen = true;
                generator = true;
                generatorStarred = true;
            } else if (matchContextualStructuralModifier()) {
                if (structuralSeen) throw error(previous(), "duplicate 'structural' modifier");
                structuralSeen = true;
                structural = true;
            } else if (match(NLEX)) {
                if (nonLexicalSeen) throw error(previous(), "duplicate 'nlex' modifier");
                nonLexicalSeen = true;
                nonLexical = true;
            } else if (match(TRAP)) {
                if (trapSeen) throw error(previous(), "duplicate 'trap' modifier");
                if (previous().lexeme().endsWith("?")) {
                    throw error(previous(), "'trap!?' is for a call; a function is declared with 'trap!'");
                }
                trapSeen = true;
                trapped = true;
            } else if (match(STATIC)) {
                if (staticSeen) throw error(previous(), "duplicate 'static' modifier");
                staticSeen = true;
                isStatic = true;
            } else if (match(ABSTRACT)) {
                if (abstractSeen) throw error(previous(), "duplicate 'abstract' modifier");
                abstractSeen = true;
                isAbstract = true;
            } else if (matchContextualShared()) {
                if (sharedSeen) throw error(previous(), "duplicate 'shared' modifier");
                sharedSeen = true;
                shared = true;
            } else if (match(UNTRUSTED)) {
                if (untrustedSeen) throw error(previous(), "duplicate 'untrusted' modifier");
                untrustedSeen = true;
                untrusted = true;
            } else {
                break;
            }
        }
        if (async && suspends) throw error(previous(), "'async suspends' is redundant; choose one");
        return new Modifiers(visibility, visibilitySeen, async, suspends, generator, generatorStarred, structural, nonLexical, trapped, isStatic, isAbstract, shared, untrusted);
    }

    private Modifiers mergeModifiers(Modifiers before, Modifiers after) {
        if (before.visibilitySeen && after.visibilitySeen) {
            throw error(previous(), "duplicate/conflicting visibility modifier");
        }
        if (before.async && after.async) throw error(previous(), "duplicate 'async' modifier");
        if (before.suspends && after.suspends) throw error(previous(), "duplicate suspension modifier: 'susp', 'suspends' and 'async' mean the same");
        if (before.async && after.suspends || before.suspends && after.async)
            throw error(previous(), "'async suspends' is redundant; choose one");
        if (before.generator && after.generator) throw error(previous(), "duplicate 'generator' modifier");
        if (before.structural && after.structural) throw error(previous(), "duplicate 'structural' modifier");
        if (before.nonLexical && after.nonLexical) throw error(previous(), "duplicate 'nlex' modifier");
        if (before.trapped && after.trapped) throw error(previous(), "duplicate 'trap' modifier");
        if (before.isStatic && after.isStatic) throw error(previous(), "duplicate 'static' modifier");
        if (before.isAbstract && after.isAbstract) throw error(previous(), "duplicate 'abstract' modifier");
        if (before.shared && after.shared) throw error(previous(), "duplicate 'shared' modifier");
        if (before.untrusted && after.untrusted) throw error(previous(), "duplicate 'untrusted' modifier");

        return new Modifiers(
                after.visibilitySeen ? after.visibility : before.visibility,
                before.visibilitySeen || after.visibilitySeen,
                before.async || after.async,
                before.suspends || after.suspends,
                before.generator || after.generator,
                before.generatorStarred || after.generatorStarred,
                before.structural || after.structural,
                before.nonLexical || after.nonLexical,
                before.trapped || after.trapped,
                before.isStatic || after.isStatic,
                before.isAbstract || after.isAbstract,
                before.shared || after.shared,
                before.untrusted || after.untrusted);
    }

    /**
     * Parse signature-only checked exceptional effects. These names remain
     * contextual so source-level throw/raise/panic keywords cannot be
     * misinterpreted as executable statements.
     */
    private Ast.EffectSpec parseCheckedEffects() {
        List<Ast.TypeRef> thrown = List.of();
        List<Ast.TypeRef> raised = List.of();
        List<Ast.TypeRef> panicked = List.of();
        java.util.Set<String> seen = new java.util.HashSet<>();
        while (isContextualIdentifier("throws")
                || isContextualIdentifier("raises")
                || isContextualIdentifier("panics")) {
            String category = advance().lexeme();
            if (!seen.add(category)) {
                throw error(previous(), "duplicate checked " + category + " clause");
            }
            List<Ast.TypeRef> types = new ArrayList<>();
            if (check(LBRACE) || check(SEMICOLON) || check(END)
                    || check(EOF) || check(RBRACE)
                    || isContextualIdentifier("throws")
                    || isContextualIdentifier("raises")
                    || isContextualIdentifier("panics")) {
                throw error(peek(), "checked " + category + " requires a type");
            }
            types.add(parseTypeRef());
            // A top-level comma before the next contextual kind separates
            // *kinds*, whereas a comma before a type extends this kind's
            // nominal error-type list. The balanced type parser consumes
            // commas inside generic arguments itself.
            while (check(COMMA)) {
                if (current + 1 < tokens.size()
                        && tokens.get(current + 1).type() == IDENT
                        && java.util.Set.of("throws", "raises", "panics")
                                .contains(tokens.get(current + 1).lexeme())) {
                    advance(); // clause separator, not a new error type
                    break;
                }
                advance();
                types.add(parseTypeRef());
            }
            if (new java.util.HashSet<>(types).size() != types.size()) {
                throw error(previous(), "duplicate checked " + category + " type");
            }
            switch (category) {
                case "throws" -> thrown = List.copyOf(types);
                case "raises" -> raised = List.copyOf(types);
                case "panics" -> panicked = List.copyOf(types);
                default -> throw new IllegalStateException("unknown checked effect");
            }
        }
        return new Ast.EffectSpec(thrown, raised, panicked);
    }

    /** Canonical AttoLang never turns omitted named-callable results into void. */
    private Ast.TypeRef omittedNamedCallableReturn() {
        if (canonicalAttoSource) {
            throw error(peek(), "E_RETURN_ANNOTATION: named callable requires "
                    + "an explicit result (: T, -> T, : void, -> void or infer)");
        }
        return Ast.TypeRef.simple("void");
    }

    /**
     * A whole result type {@code this} promises the receiver itself; {@code self}
     * promises only its type. Inside {@code name(mut this)(...)} the token is the
     * receiver token, which a type position reads as {@code self}.
     */
    private Ast.TypeRef parseResultType() {
        boolean receiver = (check(IDENT) || check(SELF)) && peek().lexeme().equals("this");
        int start = current;
        Ast.TypeRef type = parseTypeRef();
        return receiver && current == start + 1 ? Ast.TypeRef.receiver() : type;
    }

    private Ast.TypeRef parseReturnType(List<Ast.Annotation> annotations) {
        Ast.TypeRef annotated = null;
        for (Ast.Annotation annotation : annotations) {
            if (annotation.name().equals("Ret")) {
                if (annotated != null) throw error(previous(), "duplicate @Ret return annotation");
                if (annotation.arguments().size() != 1) throw error(previous(), "@Ret requires exactly one type");
                annotated = annotation.arguments().getFirst();
            }
        }

        if (check(FAT_ARROW)) {
            throw error(peek(),
                    "fat arrow '=>' is reserved for function types/interface callable signatures; "
                            + "named executable callables use ': ReturnType' or '-> ReturnType'");
        }

        Ast.TypeRef declared = null;
        if (match(COLON) || match(ARROW)) {
            declared = parseResultType();
            // Canonical `: T -> { ... }`: the arrow before a brace body is redundant.
            if (check(ARROW) && checkNext(LBRACE)) advance();
        }
        if (annotated != null && declared != null && !sameType(annotated, declared)) {
            throw error(previous(), "@Ret type and declared return type disagree");
        }
        return declared != null ? declared : annotated != null ? annotated : omittedNamedCallableReturn();
    }

    // A pipe after a name-first type may be a union separator or the
    // parameter-list terminator. The latter is followed by the slim arrow.
    // Preserve unrestricted unions in ordinary (...) parameter declarations.
    private boolean isPipeParameterTerminator(int pipeIndex) {
        if (pipeIndex + 1 >= tokens.size() || tokens.get(pipeIndex).type() != PIPE) return false;
        return switch (tokens.get(pipeIndex + 1).type()) {
            case ARROW, COLON, FAT_ARROW -> true;
            case LPAREN -> pipeIndex + 2 < tokens.size()
                    && (tokens.get(pipeIndex + 2).type() == COLON
                        || tokens.get(pipeIndex + 2).type() == FAT_ARROW);
            default -> false;
        };
    }

    private Ast.TypeRef parsePipeParameterType() {
        Ast.TypeRef first = parsePostfixTypeAtom();
        if (!check(PIPE) || isPipeParameterTerminator(current)) return first;

        List<Ast.TypeRef> options = new ArrayList<>();
        options.add(first);
        do {
            consume(PIPE, "expected '|' between union parameter types");
            options.add(parsePostfixTypeAtom());
        } while (check(PIPE) && !isPipeParameterTerminator(current));
        return Ast.TypeRef.union(options);
    }

    private List<Ast.Param> parseDeclaredPipeParameters() {
        if (check(PIPE)) return List.of();
        List<Ast.Param> params = new ArrayList<>();
        do {
            boolean rebind = loanModifier(tokens, current, "rebind") && tokens.get(current + 2).type() != PIPE;
            if (rebind || check(MUT)) {
                if (rebind) advance();
                refuseSignatureOperator();
                boolean writes = match(MUT);
                Ast.TypeRef type = parsePipeParameterType();
                String name = consume(IDENT, "expected parameter name after type").lexeme();
                params.add(writes ? writableParameter(type, name, rebind) : rebindParameter(type, name));
                continue;
            }
            refuseSignatureOperator();
            boolean structural = matchContextualKeyword("structural") || match(TILDE);

            // Migration spelling for named-argument-friendly declarations:
            // |value: Type| is accepted, while oreslang-format emits |Type value|.
            if (!structural && check(IDENT) && checkNext(COLON)) {
                String name = advance().lexeme();
                consume(COLON, "expected ':' after compatibility parameter name");
                Ast.TypeRef type = parsePipeParameterType();
                boolean mutable = match(MUT);
                params.add(new Ast.Param(type, name, false, mutable));
                continue;
            }

            Ast.TypeRef type = parsePipeParameterType();
            boolean mutable = match(MUT);
            String name = consume(IDENT, "lambda-style callable declaration parameters require canonical 'Type name'").lexeme();
            if (structural && mutable) {
                throw error(previous(), "structural parameters are read-only borrowed views and cannot be 'mut'");
            }
            params.add(new Ast.Param(type, name, structural, mutable));
        } while (match(COMMA));
        requireDistinctParameterNames(params);
        return List.copyOf(params);
    }

    private boolean matchContextualKeyword(String keyword) {
        if (!check(IDENT) || !peek().lexeme().equals(keyword)) return false;
        advance();
        return true;
    }

    private boolean sameType(Ast.TypeRef a, Ast.TypeRef b) {
        return a.name().equals(b.name()) && a.arguments().equals(b.arguments()) && a.inferArguments() == b.inferArguments();
    }

    private String namedBorrowRegion(Ast.TypeRef type, List<String> binders) {
        if (type == null || !type.name().equals("Borrow") || type.inferArguments()
                || type.arguments().size() != 2 || !type.arguments().getFirst().arguments().isEmpty())
            throw error(previous(), "E_LIFETIME: expected Borrow<PlainClass, lt=name>");
        Ast.TypeRef region = type.arguments().getLast();
        if (!region.isNamedParameter())
            throw error(previous(), "E_SYNTAX: a lifetime argument must use lt=name");
        if (!region.namedParameterName().equals("lt")
                || !region.namedParameterValue().arguments().isEmpty()
                || !binders.contains(region.namedParameterValue().name()))
            throw error(previous(), "E_LIFETIME: expected a bound named lifetime argument lt=name");
        return region.namedParameterValue().name();
    }

    private List<Ast.GenericParameter> parseGenericParameterSpecs() {
        return parseGenericParameterSpecs(new ArrayList<>());
    }

    // Type and lifetime variables inhabit separate namespaces. A lifetime
    // never increases the number of type arguments supplied at a call.
    private List<Ast.GenericParameter> parseGenericParameterSpecs(List<String> lifetimes) {
        if (!match(LT)) return List.of();
        List<Ast.GenericParameter> specs = new ArrayList<>();
        java.util.Set<String> declared = new java.util.HashSet<>();
        do {
            if (check(IDENT) && Set.of("lt", "lifetime").contains(peek().lexeme()) && checkNext(BANG)) {
                Token head = advance();
                Token bang = advance();
                if (!adjacent(head, bang) || !bang.asciiWhitespaceAfterBang())
                    throw error(bang, "E_LIFETIME: attached lt! or lifetime! requires immediate ASCII whitespace");
                Token identifier = consume(IDENT, "E_LIFETIME: expected lifetime identifier");
                String region = identifier.lexeme();
                if (!region.matches("[A-Za-z_][A-Za-z0-9_]*") || region.equals("_") || region.equals("static")
                        || lifetimes.contains(region) || lifetimes.size() == 2)
                    throw error(identifier, "E_LIFETIME: invalid, duplicate or unsupported lifetime binder");
                lifetimes.add(region);
                continue;
            }
            String name = consume(IDENT, "expected generic parameter name").lexeme();
            if (name.equals("_") || !declared.add(name)) {
                throw error(previous(), "invalid or duplicate generic parameter '" + name + "'");
            }
            String bound = match(COLON) ? consume(IDENT, "expected a generic bound after ':'").lexeme() : null;
            Ast.TypeRef defaultType = match(EQUAL) ? parseTypeRef() : null;
            specs.add(new Ast.GenericParameter(name, defaultType, bound));
        } while (match(COMMA));
        consume(GT, "expected '>' after generic parameters");
        return List.copyOf(specs);
    }

    private List<String> parseGenericParameters() {
        if (!match(LT)) return List.of();
        List<String> names = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        do {
            String name = consume(IDENT, "expected generic parameter name").lexeme();
            // All declaration families must reserve inference-only '_' consistently.
            // Functions already enforce this through parseGenericParameterSpecs.
            if ("_".equals(name)) {
                throw error(previous(), "'_' is a generic argument inference hole, not a declaration parameter name");
            }
            if (name.startsWith("$")) {
                throw error(previous(), "invalid generic parameter name '" + name + "'");
            }
            if (!seen.add(name)) {
                throw error(previous(), "duplicate generic parameter name '" + name + "'");
            }
            if (check(COLON)) {
                throw error(peek(), "E_GENERIC_BOUND: generic bounds are supported only on fnc declarations");
            }
            names.add(name);
        } while (match(COMMA));
        consume(GT, "expected '>' after generic parameters");
        return List.copyOf(names);
    }

    private void requireDistinctParameterNames(List<Ast.Param> params) {
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Ast.Param param : params) {
            if (!names.add(param.name())) {
                throw error(previous(), "duplicate parameter name '" + param.name() + "'");
            }
        }
    }

    // Keep the physical request separate from the read loan and local assignment.
    // Only the verified aggregate emitter may consume a direct formal today.
    record LoanFormal(Ast.Param parameter, boolean direct, boolean rebindable, int end) {}

    private static boolean loanModifier(List<Token> input, int at, String spelling) {
        if (at + 2 >= input.size()) return false;
        Token token = input.get(at);
        if (token.type() != IDENT || !spelling.equals(token.lexeme())) return false;
        Token.Type next = input.get(at + 1).type();
        // `rebind (fnc(A) => B) f`, `rebind fnc(A) => B f`, `rebind (A) => B f`,
        // `rebind (int, Job) pair` and `rebind { job: Job } box`.
        if (spelling.equals("rebind") && (next == FNC || next == LBRACE
                || next == LPAREN && namesAfterType(input, at + 1))) return true;
        // Preserve nominal types named byval/rebind and name-first parameters.
        if (next != IDENT && next != MUT) return false;
        Token.Type after = input.get(at + 2).type();
        return after != COMMA && after != RPAREN;
    }

    /** Whether the brackets that open at {@code open} are a parameter's type, so its name or an arrow follows. */
    private static boolean namesAfterType(List<Token> input, int open) {
        int depth = 0;
        for (int i = open; i + 1 < input.size(); i++) {
            Token.Type type = input.get(i).type();
            if (type == LPAREN) depth++;
            else if (type == RPAREN && --depth == 0) {
                Token.Type next = input.get(i + 1).type();
                return next == IDENT || next == MUT || next == FAT_ARROW || next == DOT;
            }
        }
        return false;
    }

    static LoanFormal readLoanFormal(List<Token> input, int start) {
        int i = start;
        boolean rebind = loanModifier(input, i, "rebind");
        if (rebind) i++;
        boolean direct = loanModifier(input, i, "byval");
        if (direct) i++;
        Token head = input.get(i);
        if (head.type() == IDENT && head.lexeme().equals("borrow")
                && i + 1 < input.size() && input.get(i + 1).type() == BANG) {
            Token bang = input.get(i + 1);
            if (head.line() != bang.line() || head.column() + 6 != bang.column()
                    || i + 2 >= input.size() || (input.get(i + 2).line() == bang.line()
                    && input.get(i + 2).column() <= bang.column() + 1))
                throw new IllegalArgumentException("E_BYVAL_BORROW at line " + head.line());
            i += 2;
        }
        if (i + 2 >= input.size() || input.get(i).type() != IDENT || input.get(i + 1).type() != IDENT
                || (input.get(i + 2).type() != COMMA && input.get(i + 2).type() != RPAREN))
            throw new IllegalArgumentException("E_BYVAL_MODE at line " + head.line());
        Ast.TypeRef type = Ast.TypeRef.simple(input.get(i).lexeme());
        Ast.Param loan = new Ast.Param(Ast.TypeRef.borrowed(type, false), input.get(i + 1).lexeme());
        return new LoanFormal(loan, direct, rebind, i + 2);
    }

    private List<Ast.Param> parseParametersUntil(Token.Type terminator) {
        return parseParametersUntil(terminator, java.util.Set.of());
    }

    /**
     * Ownership operators are written at call sites only (atto-spec, decision of
     * 2026-12-31). Refuses `take! T x`, `take! x: T` and `x: take! T`, and names
     * the declaration to write instead.
     */
    private void refuseSignatureOperator() {
        int at = check(IDENT) && checkNext(COLON) ? current + 2 : current;
        if (at + 2 >= tokens.size()) return;
        Token word = tokens.get(at);
        Token bang = tokens.get(at + 1);
        // A separated `!` is a type complement, not an operator.
        if (word.type() != IDENT || bang.type() != BANG || !adjacent(word, bang)) return;
        boolean writes = tokens.get(at + 2).type() == MUT;
        String instead = switch (word.lexeme()) {
            case "borrow" -> writes ? "`mut T x`" : "`T x`";
            case "take", "move" -> "`rebind T x`, or `mut T x` to write through it";
            case "share" -> "`Shared<T> x`";
            case "copy" -> "`T x` and copy at the call";
            default -> null;
        };
        if (instead == null) return;
        String operator = word.lexeme().equals("borrow") && writes ? "borrow! mut" : word.lexeme() + "!";
        throw error(word, "E_SIGNATURE: " + operator + " belongs at the call, not on a parameter; write " + instead);
    }

    private List<Ast.Param> parseParametersUntil(Token.Type terminator, java.util.Set<String> annotationStructuralNames) {
        if (check(terminator)) return List.of();
        List<Ast.Param> params = new ArrayList<>();
        do {
            if (loanModifier(tokens, current, "byval") ||
                    (loanModifier(tokens, current, "rebind") && loanModifier(tokens, current + 1, "byval"))) {
                readLoanFormal(tokens, current);
                throw error(peek(), "E_BYVAL_LAYOUT: direct formal requires verified aggregate lowering");
            }
            // The parameter-specific structural sigil must not bypass
            // the retired lowercase collection type alias rejection.
            if (check(TILDE) && current + 2 < tokens.size()
                    && tokens.get(current + 1).type() == IDENT) {
                String kind = tokens.get(current + 1).lexeme();
                Token.Type suffix = tokens.get(current + 2).type();
                if ((suffix == LT || suffix == LBRACKET || suffix == LPAREN)
                        && switch (kind) {
                            case "array", "tuple", "vector", "fixed_array", "fixed_list",
                                    "list", "slice", "set", "map", "entry", "pair", "record" -> true;
                            default -> false;
                        }) {
                    throw error(peek(), "removed collection alias; '~' denotes structural typing");
                }
            }
            Ast.Param.Receives receives = null;
            if (loanModifier(tokens, current, "rebind")) {
                advance();
                receives = Ast.Param.Receives.REBIND;
            }
            refuseSignatureOperator();
            boolean structural = matchContextualKeyword("structural") || match(TILDE);
            if (structural && receives != null) {
                throw error(previous(), "E_SIGNATURE: a structural parameter is a read-only view and cannot be `rebind`");
            }

            // `mut Foo f`: an exclusive (writable) loan formal, the same as `borrow mut Foo f`.
            if (!structural && check(MUT) && current + 2 < tokens.size()
                    && tokens.get(current + 1).type() == IDENT
                    && (tokens.get(current + 2).type() == IDENT || tokens.get(current + 2).type() == LT
                        || tokens.get(current + 2).type() == DOT)) {
                advance();
                Ast.TypeRef type = parseTypeRef();
                String name = consume(IDENT, "expected parameter name after mut type").lexeme();
                params.add(writableParameter(type, name, receives != null));
                continue;
            }

            // Canonical type-first structural spelling: structural Foo y
            if (structural) {
                Ast.TypeRef type = parseTypeRef();
                boolean mutable = match(MUT);
                String name = consume(IDENT, "expected parameter name").lexeme();
                if (mutable) {
                    throw error(previous(), "structural parameters are read-only borrowed views and cannot be 'mut'");
                }
                params.add(new Ast.Param(type, name, true, false));
                continue;
            }

            // Compatibility name-first structural spelling: y structural Foo
            if (check(IDENT) && checkNextLexeme("structural")) {
                String name = advance().lexeme();
                Token marker = consume(IDENT, "expected structural");
                if (!marker.lexeme().equals("structural")) throw error(marker, "expected structural");
                Ast.TypeRef type = parseTypeRef();
                boolean mutable = match(MUT);
                if (mutable) {
                    throw error(previous(), "structural parameters are read-only borrowed views and cannot be 'mut'");
                }
                params.add(new Ast.Param(type, name, true, false));
                continue;
            }

            // Function annotation spelling: @AllowStructural(y) fnc x(y Foo)
            if (check(IDENT) && annotationStructuralNames.contains(peek().lexeme()) && checkNext(IDENT)) {
                String name = advance().lexeme();
                Ast.TypeRef type = parseTypeRef();
                boolean mutable = match(MUT);
                if (mutable) {
                    throw error(previous(), "structural parameters are read-only borrowed views and cannot be 'mut'");
                }
                params.add(new Ast.Param(type, name, true, false));
                continue;
            }

            // Existing type-first compatibility spelling: @Structural Foo y
            if (match(AT)) {
                String annotation = consume(IDENT, "expected parameter annotation").lexeme();
                if (!annotation.equals("Structural")) throw error(previous(), "only @Structural is currently supported on parameters");
                structural = true;
            }

            // Temporary compatibility spelling: name: Type. Canonical source
            // remains Type name so ':' stays available for named call arguments.
            if (!structural && check(IDENT) && (checkNext(COLON) || checkNext(QUESTION) && current + 2 < tokens.size()
                    && tokens.get(current + 2).type() == COLON)) {
                String name = advance().lexeme();
                boolean optional = matchOptionalMark();
                consume(COLON, "expected ':' after compatibility parameter name");
                if (check(MUT) || receives != null) {
                    boolean writes = match(MUT);
                    Ast.TypeRef type = parseTypeRef();
                    params.add(defaultOf(writes ? writableParameter(type, name, receives != null)
                            : rebindParameter(type, name), optional));
                    continue;
                }
                Ast.TypeRef type = parseEnclosedTypeRef();
                boolean mutable = match(MUT);
                params.add(defaultOf(new Ast.Param(type, name, false, mutable), optional));
                continue;
            }

            Ast.TypeRef type = parseEnclosedTypeRef();
            boolean mutable = match(MUT);
            String name = consume(IDENT, "expected parameter name after type").lexeme();
            if (structural && mutable) {
                throw error(previous(), "structural parameters are read-only borrowed views and cannot be 'mut'");
            }
            Ast.Param param = receives != null ? rebindParameter(type, name)
                    : new Ast.Param(type, name, structural, mutable);
            params.add(defaultOf(param, matchOptionalMark()));
        } while (match(COMMA));
        requireDistinctParameterNames(params);
        return params;
    }

    private java.util.Set<String> structuralAnnotationNames(List<Ast.Annotation> annotations) {
        java.util.Set<String> allowed = new java.util.HashSet<>();
        for (Ast.Annotation annotation : annotations) {
            if (!annotation.name().equals("AllowStructural")) continue;
            for (Ast.TypeRef argument : annotation.arguments()) {
                if (!argument.arguments().isEmpty() || argument.inferArguments() || argument.isStringLiteral()) {
                    throw error(previous(), "@AllowStructural arguments must be parameter names");
                }
                allowed.add(argument.name());
            }
        }
        return java.util.Set.copyOf(allowed);
    }

    /** The `?` that directly follows a parameter name: a call may leave this argument out. */
    private boolean matchOptionalMark() {
        return check(QUESTION) && adjacent(previous(), peek()) && match(QUESTION);
    }

    /**
     * Reads the default of a parameter: {@code int n? = 3} or {@code int n? ??= 3}. An
     * optional type without a written default gets {@code None}.
     */
    private Ast.Param defaultOf(Ast.Param param, boolean optional) {
        boolean written = match(EQUAL);
        if (!written && check(QUESTION) && checkNext(FALLIBLE_BIND)) { // `??=`
            advance();
            advance();
            written = true;
        } else if (!written && (check(FALLIBLE_BIND) || check(QUESTION))) {
            throw error(peek(), "E_UNSUPPORTED: this compiler does not support a default that replaces a given None; "
                    + "'= value' and '??= value' set the default for an argument that is left out");
        }
        if (!optional) {
            if (!written) return param;
            throw error(previous(), "a default needs '?' after the parameter name: '" + param.name() + "?'");
        }
        if (param.structural() || param.mutable() || param.type().isBorrow()) {
            throw error(previous(), "E_UNSUPPORTED: parameter '" + param.name()
                    + "' is borrowed or can be changed, so a call cannot leave it out");
        }
        if (written) return param.withDefault(parseDefaultValue());
        if (!param.type().name().equals("Option") || param.type().arguments().size() != 1) {
            throw error(previous(), "parameter '" + param.name() + "?' needs a default value, such as '= 0', "
                    + "because its type is not optional");
        }
        return param.withDefault(new Ast.NameExpr("None"));
    }

    /** A constant: a literal, a negative number, {@code None} or {@code Some(constant)}. */
    private Ast.Expr parseDefaultValue() {
        Token start = peek();
        Ast.Expr value = parseUnary();
        if (!constantDefault(value)) {
            throw error(start, "E_DEFAULT_NOT_CONSTANT: a default must be a literal, None or Some(literal)");
        }
        return value;
    }

    private static boolean constantDefault(Ast.Expr value) {
        return switch (value) {
            case Ast.LiteralExpr ignored -> true;
            case Ast.NameExpr name -> name.name().equals("None");
            case Ast.UnaryExpr negative -> negative.operator().equals("-")
                    && negative.operand() instanceof Ast.LiteralExpr number && number.value() instanceof Number;
            case Ast.CallExpr some -> some.callee() instanceof Ast.NameExpr name && name.name().equals("Some")
                    && !some.typeArgumentsPresent() && some.arguments().size() == 1
                    && constantDefault(some.arguments().getFirst());
            default -> false;
        };
    }

    private List<Ast.Param> withoutDefaults(List<Ast.Param> params, String where) {
        for (Ast.Param param : params) {
            if (param.defaultValue() != null) {
                throw error(previous(), "E_UNSUPPORTED: " + where + " cannot have a default for parameter '"
                        + param.name() + "'");
            }
        }
        return params;
    }

    /** A `mut` or `rebind mut` parameter; see settleMutParameters. */
    private static Ast.Param writableParameter(Ast.TypeRef type, String name, boolean rebind) {
        return new Ast.Param(Ast.TypeRef.borrowed(type, true), name, false, false)
                .withReceives(rebind ? Ast.Param.Receives.REBIND_MUT : Ast.Param.Receives.MUT);
    }

    /** A `rebind` parameter. A built-in value such as `int` can also be assigned in the body. */
    private static Ast.Param rebindParameter(Ast.TypeRef type, String name) {
        boolean builtIn = type.arguments().isEmpty() && type.name().matches("[a-z][a-z0-9]*");
        return new Ast.Param(type, name, false, builtIn).withReceives(Ast.Param.Receives.REBIND);
    }

    /**
     * `mut T x` is an exclusive loan unless the body gives the value away with
     * `return x` or `take! x`, or keeps an HTTP exchange through its response. Then
     * the parameter owns it, and calls must give it up.
     */
    private static List<Ast.Param> settleMutParameters(List<Ast.Param> params, List<Ast.Stmt> body) {
        if (params.stream().noneMatch(p -> p.receives() != null && p.type().isBorrow())) return params;
        return params.stream().map(p -> p.receives() != null && p.type().isBorrow()
                        && dev.oreslang.types.OwnershipChecker.givesAway(body, p)
                ? new Ast.Param(p.type().borrowedTarget(), p.name(), false, false, false, p.receives()) : p).toList();
    }

    private List<Ast.Param> applyStructuralAnnotations(List<Ast.Param> params, List<Ast.Annotation> annotations) {
        java.util.Set<String> allowed = new java.util.HashSet<>(structuralAnnotationNames(annotations));
        if (allowed.isEmpty()) return params;
        java.util.Set<String> found = new java.util.HashSet<>();
        List<Ast.Param> result = new ArrayList<>(params.size());
        for (Ast.Param param : params) {
            boolean structural = param.structural() || allowed.contains(param.name());
            if (structural && param.mutable()) {
                throw error(previous(), "structural parameters are read-only borrowed views and cannot be 'mut'");
            }
            if (allowed.contains(param.name())) found.add(param.name());
            result.add(structural == param.structural() ? param : new Ast.Param(
                    param.type(), param.name(), structural, param.mutable(), param.consuming(), param.receives()));
        }
        if (!found.equals(allowed)) {
            java.util.Set<String> missing = new java.util.HashSet<>(allowed);
            missing.removeAll(found);
            throw error(previous(), "@AllowStructural names unknown parameter(s): " + missing);
        }
        return List.copyOf(result);
    }

    /** Postfix type '?' is Option<T> sugar and binds more tightly than union '|'. */
    private Ast.TypeRef parseTypeRef() {
        return finishTypeRef(parsePostfixTypeAtom());
    }

    /**
     * Right-hand side of a type alias. Integer singleton arms (`5 | 6 | 7`) are
     * types only here: elsewhere a number after a type position is an expression.
     */
    private Ast.TypeRef parseAliasTarget() {
        List<Ast.TypeRef> options = new ArrayList<>();
        do {
            options.add(match(INT) ? Ast.TypeRef.intLiteral(previous().lexeme()) : parsePostfixTypeAtom());
        } while (match(PIPE));
        return options.size() == 1 ? options.getFirst() : Ast.TypeRef.union(options);
    }

    private Ast.TypeRef finishTypeRef(Ast.TypeRef first) {
        if (closesPipeCallableParameters(current) || !match(PIPE)) return first;

        List<Ast.TypeRef> options = new ArrayList<>();
        options.add(first);
        do options.add(parsePostfixTypeAtom());
        while (!closesPipeCallableParameters(current) && match(PIPE));
        return Ast.TypeRef.union(options);
    }

    /** Group a union explicitly before '?' to wrap the complete union. */
    private Ast.TypeRef parsePostfixTypeAtom() {
        return finishPostfixTypeAtom(parseTypeAtom());
    }

    private Ast.TypeRef finishPostfixTypeAtom(Ast.TypeRef type) {
        // `int ??= 5` starts a default; its first mark is not the type's suffix.
        if (!check(QUESTION) || checkNext(FALLIBLE_BIND) && adjacent(peek(), tokens.get(current + 1))) return type;
        advance();
        if (type.name().equals("void") || type.name().equals("null")
                || type.inferArguments()) {
            throw error(previous(), "type-level '?' requires a concrete value type");
        }
        type = new Ast.TypeRef("Option", List.of(type), false);
        if (check(QUESTION) && !(checkNext(FALLIBLE_BIND) && adjacent(peek(), tokens.get(current + 1)))) {
            throw error(peek(), "a type may have only one postfix '?' suffix; use Option<Option<T>> for nested Option");
        }
        return type;
    }

    private Ast.TypeRef parseTypeAtom() {
        if (match(SUSPENDS)) {
            Token marker = previous();
            Ast.TypeRef function = parseTypeAtom();
            if (!function.name().equals("Fnc")) {
                throw error(marker, "'susp' in a type belongs to a function type, such as susp fnc(int) => int");
            }
            return Ast.TypeRef.suspending(function);
        }
        if (check(FNC) && checkNext(LPAREN)) {
            // `fnc(A, B) => R` and `fnc(A, B) -> R` are the same type as `(A, B) => R`.
            advance();
            return parseFunctionTypeSignature(true);
        }
        if (match(BANG)) return Ast.TypeRef.complement(parseTypeAtom());
        if (match(TRUE)) return Ast.TypeRef.boolLiteral(true);
        if (match(FALSE)) return Ast.TypeRef.boolLiteral(false);
        if ((check(STRUCT) || isContextualIdentifier("record"))
                && checkNext(LBRACE)) {
            boolean struct = check(STRUCT);
            advance();
            return parseClosedAggregateType(struct);
        }
        if (match(TYPE)) {
            Ast.TypeRef marked = parseTypeAtom();
            if (marked.name().startsWith("$")) {
                throw error(previous(), "'type' alias marker must prefix a named type");
            }
            return marked;
        }

        if (match(AMP)) {
            throw error(previous(),
                    "Oreslang does not use '&' for borrowed/reference types (no pointer syntax); use 'borrow T' or 'borrow mut T'");
        }
        if (matchContextualKeyword("borrow")) {
            boolean mutable = match(MUT);
            return Ast.TypeRef.borrowed(parseTypeAtom(), mutable);
        }
        if (match(AMP)) {
            throw error(previous(),
                    "borrowed types use 'borrow T' or 'borrow mut T'; pointer sigils are not Oreslang source syntax");
        }
        if (match(STRING)) return Ast.TypeRef.stringLiteral(previous().lexeme());

        if (match(LBRACKET)) {
            List<Ast.TypeRef> elements = new ArrayList<>();
            if (!check(RBRACKET)) {
                do elements.add(parseTypeRef()); while (match(COMMA));
            }
            consume(RBRACKET, "expected ']' after finite tuple type");
            return Ast.TypeRef.tupleType(elements);
        }

        if (match(LBRACE)) {
            java.util.LinkedHashMap<String, Ast.TypeRef> members = new java.util.LinkedHashMap<>();
            if (!check(RBRACE)) {
                do {
                    String field = consumeStaticObjectKeyName("expected record type field name");
                    consume(COLON, "expected ':' after record type field name");
                    Ast.TypeRef fieldType = parseTypeRef();
                    if (members.putIfAbsent(field, fieldType) != null) {
                        throw error(previous(), "duplicate record type field '" + field + "'");
                    }
                } while (match(COMMA));
            }
            consume(RBRACE, "expected '}' after record type");
            return Ast.TypeRef.recordType(members);
        }

        if (match(TYPEOF)) {
            if (isLegacyFnSpelling()) {
                throw error(peek(), "function types use 'typeof fnc(...) => ReturnType', not 'typeof fn(...)'");
            }
            // Existing callable-signature syntax has priority. A type query
            // is an independent static AST node, never a value expression.
            if (match(FNC)) return parseFunctionTypeSignature(true);
            if (check(BANG)) {
                throw error(peek(), "typeof! is not an ownership operator; use 'typeof name'");
            }
            if (match(LPAREN)) {
                Token binding = consume(IDENT, "typeof(...) expects exactly one binding name");
                consume(RPAREN, "typeof(...) expects exactly one binding name");
                return Ast.TypeRef.typeQuery(binding.lexeme());
            }
            return Ast.TypeRef.typeQuery(
                    consume(IDENT, "typeof requires a binding name").lexeme());
        }

        // `|A, B|. => R` and `|A, B|. -> R` are callable types, not tuples or unions.
        if (check(PIPE) && looksLikePipeCallableType()) return parsePipeCallableType();
        if (check(LPAREN) && looksLikeFunctionType()) return parseFunctionTypeSignature(slimArrowBelongsToType);
        if (match(LPAREN)) {
            Ast.TypeRef grouped = parseEnclosedTypeRef();
            if (match(COMMA)) {
                // `(A, B, ...)` is the positional tuple type, same as Tuple<A, B, ...>.
                List<Ast.TypeRef> elements = new ArrayList<>(List.of(grouped));
                do elements.add(parseEnclosedTypeRef()); while (match(COMMA));
                consume(RPAREN, "expected ')' after tuple type");
                return Ast.TypeRef.tupleType(elements);
            }
            consume(RPAREN, "expected ')' after grouped type");
            return grouped;
        }

        // The tilde is reserved for structural typing, not the former
        // lowercase collection type aliases. Structural parameter syntax
        // consumes the sigil before entering parseTypeRef.
        if (match(TILDE)) {
            Token structuralSigil = previous();
            throw error(structuralSigil, "'~' marks structural typing, not a nominal collection alias; "
                    + "use 'structural T' in this position and canonical Type.of(...) for construction");
        }
        String name;
        if (match(VOID)) name = "void";
        else if (match(SELF)) name = "self";
        else if (match(NULL)) name = "null";
        else name = parseQualifiedName();

        List<Ast.TypeRef> args = new ArrayList<>();
        boolean infer = false;
        if ((name.equals("Pointer") || name.equals("RawPointer")) && check(LT)) {
            throw error(peek(),
                    name + "<T> is not Oreslang source syntax; use explicit rt copy/share/take/borrow operations");
        }
        // '<-' is a declaration marker, never the start of generic type
        // arguments. Keep LT+MINUS as separate lexer tokens to preserve
        // the old expression meaning of a<-b (a < -b).
        // Likewise '<<' is the channel read of `val name: T << source;`: a
        // type argument list never starts with '<'.
        splitTypeArgumentPipe();
        if (!isAdjacentReturnFirstArrow() && !checkAdjacentPair(LT) && match(LT)) {
            if (match(GT)) {
                infer = true;
            } else if (name.equals("Fnc") || name.equals("Function")) {
                /*
                 * Callable types support:
                 *   Fnc<Result, (Arg1, Arg2)>     (return first; also .(A, B) and (|A, B|))
                 *   Fnc<Result(Arg1, Arg2)>       (signature-in-generics form)
                 *   Fnc<Arg1, Arg2, Result>       (legacy comma form)
                 *
                 * The first two are normalized immediately to the same
                 * TypeRef representation used by "(Args...) => Result".
                 */
                Ast.TypeRef first = parseEnclosedTypeRef();
                if (match(LPAREN)) {
                    List<Ast.TypeRef> params = parseFunctionTypeParametersAfterOpen();
                    consume(GT, "expected '>' after callable signature type");
                    return Ast.TypeRef.functionType(params, first);
                }

                // atto-spec unit-tuple-record-v3, "Fnc return and parameter-tuple
                // type constructor": a parenthesized second and last argument is
                // the parameter list, never a grouped or tuple result.
                if (looksLikeReturnFirstParameterList()) {
                    consume(COMMA, "expected ',' before callable parameter list");
                    match(DOT);
                    consume(LPAREN, "expected '(' before callable parameters");
                    List<Ast.TypeRef> params;
                    if (match(PIPE)) {
                        params = parsePipeTypeList();
                        consume(PIPE, "expected '|' after callable parameter types");
                        consume(RPAREN, "expected ')' after callable parameter types");
                    } else {
                        params = parseFunctionTypeParametersAfterOpen();
                    }
                    consume(GT, "expected '>' after callable signature");
                    return Ast.TypeRef.functionType(params, first);
                }

                // `Fnc<R, (P).>` is the older dotted spelling of the same type.
                if (looksLikeDottedCallableArgumentList()) {
                    consume(COMMA, "expected ',' before callable parameter list");
                    consume(LPAREN, "expected '(' before callable parameters");
                    List<Ast.TypeRef> params = parseFunctionTypeParametersAfterOpen();
                    consume(DOT, "expected '.' after callable parameter list");
                    consume(GT, "expected '>' after dotted callable signature");
                    return Ast.TypeRef.functionType(params, first);
                }
                args.add(first);
                while (match(COMMA)) args.add(parseEnclosedTypeRef());
                consume(GT, "expected '>' after type arguments");
            } else {
                boolean seenNamedTypeArgument = false;
                do {
                    if (check(IDENT) && checkNext(EQUAL)) {
                        String parameterName = advance().lexeme();
                        if (parameterName.equals("lt") && (name.equals("Borrow") || name.equals("BorrowMut"))
                                && !parsingNamedLifetimeSignature) {
                            throw error(previous(), "E_LIFETIME: named borrow lifetime requires an admitted callable binder");
                        }
                        consume(EQUAL, "expected '=' after named type parameter");
                        if (parsingNamedLifetimeSignature && parameterName.equals("lt") && check(STATIC)
                                && (name.equals("Borrow") || name.equals("BorrowMut"))) {
                            throw error(peek(), "E_LIFETIME: the static lifetime requires independently verified storage");
                        }
                        seenNamedTypeArgument = true;
                        args.add(Ast.TypeRef.namedParameter(parameterName, parseMetaValue()));
                    } else {
                        if (seenNamedTypeArgument) {
                            throw error(peek(),
                                    "positional type argument cannot follow a named type argument");
                        }
                        args.add(parseEnclosedTypeRef());
                    }
                } while (match(COMMA));
                consume(GT, "expected '>' after type arguments / named parameters");
            }
        }

        // Newable[T] is a type-level static factory trait application,
        // not an array/collection sequence shape. Other bracketed type
        // syntax retains the existing sequence-shape interpretation.
        if (name.equals("Newable") && args.isEmpty() && match(LBRACKET)) {
            if (check(RBRACKET)) throw error(peek(), "Newable[T] requires a type argument");
            args.add(parseTypeRef());
            if (match(COMMA)) {
                throw error(previous(), "Newable[T] accepts exactly one type argument");
            }
            consume(RBRACKET, "expected ']' after Newable[T]");
        }
        args = canonicalizeNamedParameters(args);
        // Map[K,V] is the designated two-slot collection spelling, not a
        // sequence shape. Normalize before any nominal/type/ownership pass.
        if (name.equals("Map") && check(LBRACKET)) {
            if (infer || !args.isEmpty())
                throw error(peek(), "Map bracket shorthand cannot follow generic arguments");
            advance();
            args.add(parseTypeRef());
            consume(COMMA, "Map[K,V] requires key and value types");
            args.add(parseTypeRef());
            consume(RBRACKET, "expected ']' after Map key and value types");
            if (check(LBRACKET))
                throw error(peek(), "Map bracket shorthand accepts exactly one dimension");
            return new Ast.TypeRef(name, args, false);
        }
        // Intrinsic Tuple[T1,...,Tn] is the finite positional type, not
        // a sequence dimension or a generic collection with erased arity.
        if (canonicalAttoSource && name.equals("Tuple") && check(LBRACKET)) {
            if (infer || !args.isEmpty())
                throw error(peek(), "Tuple bracket type cannot follow generic arguments");
            advance();
            List<Ast.TypeRef> elements = new ArrayList<>();
            while (!check(RBRACKET)) {
                if (elements.size() >= 4096)
                    throw error(peek(), "E_SOURCE_LIMIT: tuple type exceeds 4096 elements");
                elements.add(parseTypeRef());
                if (!match(COMMA)) break;
                if (check(RBRACKET)) throw error(peek(), "empty tuple type element");
            }
            consume(RBRACKET, "expected ']' after finite Tuple type");
            return Ast.TypeRef.tupleType(elements);
        }
        while (match(LBRACKET)) {
            if (name.equals("Tuple") && !infer && args.isEmpty() && check(RBRACKET)) {
                advance();
                return Ast.TypeRef.tupleType(List.of());
            }
            args.add(parseSequenceShapeDimension());
            consume(RBRACKET, "expected ']' after sequence type shape");
        }

        // The spec's name for binary64, which this compiler calls float.
        if (name.equals("double") && args.isEmpty() && !infer) name = "float";
        if (name.equals("InvertedArray")) {
            // The element's class decides the storage, so every rule for arrays of objects applies as it is.
            if (infer || args.size() != 1) throw error(previous(), "InvertedArray<T> needs one element class");
            if (!elementParameters.use(args.getFirst())) invertedElements.putIfAbsent(args.getFirst(), previous());
            return new Ast.TypeRef("Array", args, false);
        }
        if (name.equals("Pair") && !infer && !args.isEmpty() && !shadowedOfTypes.contains(name)) {
            // Pair<string, V> is the older spelling of Pair<V>; a key is always a string.
            if (args.size() == 2) {
                Ast.TypeRef key = args.removeFirst();
                if (!key.arguments().isEmpty() || !key.name().equalsIgnoreCase("string"))
                    throw error(previous(), "E_TYPE: the key of a Pair is a string; write Pair<V>");
            }
            if (args.size() != 1) throw error(previous(), "E_ARITY: Pair<V> takes the type of its value");
            usedPreludeProducts.add(name);
        }
        if (args.size() == 1 && List.of("Array", "List", "Vector", "Slice").contains(name)) {
            plainElements.putIfAbsent(args.getFirst(), previous());
        }
        return new Ast.TypeRef(name, args, infer);
    }

    private Ast.TypeRef parseMetaValue() {
        if (match(INT)) return Ast.TypeRef.intLiteral(previous().lexeme());
        if (match(STRING)) return Ast.TypeRef.stringLiteral(previous().lexeme());
        if (match(TRUE)) return Ast.TypeRef.boolLiteral(true);
        if (match(FALSE)) return Ast.TypeRef.boolLiteral(false);
        return parseTypeRef();
    }

    private Ast.TypeRef parseSequenceShapeDimension() {
        if (check(RBRACKET)) throw error(peek(), "sequence type shape cannot be empty");
        List<Ast.TypeRef> patterns = new ArrayList<>();
        do patterns.add(parseSequenceTypePattern()); while (match(COMMA));
        return Ast.TypeRef.sequenceShape(patterns);
    }

    private Ast.TypeRef parseSequenceTypePattern() {
        if (match(ELLIPSIS)) {
            if (match(LPAREN)) {
                if (check(RPAREN)) throw error(peek(), "repeating sequence group cannot be empty");
                List<Ast.TypeRef> group = new ArrayList<>();
                do group.add(parseSequenceTypePattern()); while (match(COMMA));
                consume(RPAREN, "expected ')' after repeating sequence group");
                return Ast.TypeRef.repeatMany(group);
            }
            return Ast.TypeRef.repeatMany(List.of(parseSequenceTypePattern()));
        }
        if (check(INT) && checkNext(OF)) {
            String count = advance().lexeme();
            consume(OF, "expected 'of' in counted sequence pattern");
            return Ast.TypeRef.repeatExact(count, parseTypeRef());
        }
        return parseTypeRef();
    }

    private List<Ast.TypeRef> canonicalizeNamedParameters(List<Ast.TypeRef> args) {
        List<Ast.TypeRef> positional = new ArrayList<>();
        java.util.TreeMap<String, Ast.TypeRef> named = new java.util.TreeMap<>();
        List<Ast.TypeRef> shapes = new ArrayList<>();
        for (Ast.TypeRef arg : args) {
            if (arg.isNamedParameter()) {
                String key = arg.namedParameterName();
                if (named.putIfAbsent(key, arg) != null) {
                    throw error(previous(), "duplicate named type parameter '" + key + "'");
                }
            } else if (arg.isSequenceShape()) shapes.add(arg);
            else positional.add(arg);
        }
        positional.addAll(named.values());
        positional.addAll(shapes);
        return positional;
    }

    /**
     * Distinguish 'const name<(Args) => Result> = expression' from a
     * conventional type-first binding such as 'const Option<int> x = ...'.
     * Commit only after the entire signature and '=' have been recognized.
     */
    private boolean looksLikeNamedCallableBindingSignature() {
        if (!check(IDENT) || !checkNext(LT)
                || current + 2 >= tokens.size()
                || tokens.get(current + 2).type() != LPAREN) {
            return false;
        }
        int mark = current;
        try {
            advance(); // candidate binding name
            parseNamedCallableBindingSignature();
            return check(EQUAL);
        } catch (IllegalArgumentException malformed) {
            return false;
        } finally {
            current = mark;
        }
    }

    /**
     * Named binding signatures are type ascriptions, not generic declaration
     * parameters. 'const callback<(int, int) => int> = ...' is equivalent to
     * a typed Fnc<int, int, int> binding. The RHS must be compatible with this
     * exact callback contract, including its return type.
     */
    private Ast.TypeRef parseNamedCallableBindingSignature() {
        consume(LT, "named callable binding requires '<'");
        if (!check(LPAREN)) {
            throw error(peek(), "named callable binding requires '(Args...) => ReturnType'");
        }
        Ast.TypeRef signature = parseFunctionTypeSignature(true);
        consume(GT, "named callable binding requires '>' after its function signature");
        return signature;
    }

    /** @param slimArrow whether an undotted `->` here belongs to the type */
    private Ast.TypeRef parseFunctionTypeSignature(boolean slimArrow) {
        consume(LPAREN, "expected '(' in function type");
        List<Ast.TypeRef> params = parseFunctionTypeParametersAfterOpen();
        if (match(DOT)) {
            if (!match(ARROW, FAT_ARROW)) throw error(peek(), "expected callable type arrow after '.'");
        } else if (!(slimArrow && match(ARROW))) {
            consume(FAT_ARROW, slimArrow ? "expected '=>' or '->' in function type"
                    : "function types use the fat arrow '=>' here; '->' would start a body");
        }
        Ast.TypeRef result = parseTypeRef();
        return Ast.TypeRef.functionType(params, result);
    }

    // Pure lookahead: identify the top-level close of the parenthesized
    // parameter list, not a nested callable/tuple close. No parser state changes.
    private boolean looksLikeDottedCallableArgumentList() {
        if (!check(COMMA) || !checkNext(LPAREN)) return false;
        int depth = 0;
        for (int i = current + 1; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN) depth++;
            else if (type == RPAREN && --depth == 0)
                return i + 1 < tokens.size() && tokens.get(i + 1).type() == DOT
                        && !(i + 2 < tokens.size()
                            && (tokens.get(i + 2).type() == ARROW || tokens.get(i + 2).type() == FAT_ARROW));
            else if (type == EOF || type == SEMICOLON) return false;
        }
        return false;
    }

    private List<Ast.TypeRef> parseFunctionTypeParametersAfterOpen() {
        List<Ast.TypeRef> params = new ArrayList<>();
        if (!check(RPAREN)) {
            do {
                Ast.TypeRef paramType = parseEnclosedTypeRef();
                if (check(IDENT)) advance(); // optional documentation-only parameter name
                params.add(paramType);
            } while (match(COMMA));
        }
        consume(RPAREN, "expected ')' after function type parameters");
        return params;
    }

    /**
     * True while the type being parsed is enclosed by a delimiter or followed by
     * a name, so an undotted `(A, B) -> R` cannot be a tuple type followed by the
     * arrow of a lambda body, match arm or method body.
     */
    private boolean slimArrowBelongsToType;

    private Ast.TypeRef parseEnclosedTypeRef() {
        return enclosedType(this::parseTypeRef);
    }

    private Ast.TypeRef enclosedType(java.util.function.Supplier<Ast.TypeRef> parse) {
        boolean outer = slimArrowBelongsToType;
        slimArrowBelongsToType = true;
        try {
            return parse.get();
        } finally {
            slimArrowBelongsToType = outer;
        }
    }

    private boolean closesPipeCallableParameters(int index) {
        return index + 2 < tokens.size() && tokens.get(index).type() == PIPE
                && tokens.get(index + 1).type() == DOT
                && (tokens.get(index + 2).type() == ARROW || tokens.get(index + 2).type() == FAT_ARROW);
    }

    /** Pure lookahead for `|A, B|.` followed by either arrow. */
    private boolean looksLikePipeCallableType() {
        if (checkNext(ARROW) || checkNext(COLON) || checkNext(FAT_ARROW)) return false; // `|| -> body`
        int depth = 0;
        for (int i = current + 1; i < tokens.size(); i++) {
            if (depth == 0 && closesPipeCallableParameters(i)) return true;
            switch (tokens.get(i).type()) {
                case LPAREN, LBRACKET, LT -> depth++;
                case RPAREN, RBRACKET, GT -> { if (--depth < 0) return false; }
                case SEMICOLON, EQUAL, LBRACE, RBRACE, EOF -> { return false; }
                default -> { }
            }
        }
        return false;
    }

    /** `Option<|A|. => R>`: the lexer reads `<|` as one pipeline operator. */
    private void splitTypeArgumentPipe() {
        if (!check(PIPE_REVERSE)) return;
        Token joined = peek();
        tokens.set(current, new Token(LT, "<", joined.line(), joined.column()));
        tokens.add(current + 1, new Token(PIPE, "|", joined.line(), joined.column() + 1));
        advance();
        boolean callable = looksLikePipeCallableType();
        current--;
        if (callable) return;
        tokens.remove(current + 1);
        tokens.set(current, joined);
    }

    private Ast.TypeRef parsePipeCallableType() {
        consume(PIPE, "expected '|' before callable parameter types");
        List<Ast.TypeRef> params = parsePipeTypeList();
        consume(PIPE, "expected '|' after callable parameter types");
        consume(DOT, "expected '.' after callable parameter list");
        if (!match(ARROW, FAT_ARROW)) throw error(peek(), "expected callable type arrow after '.'");
        return Ast.TypeRef.functionType(params, parseTypeRef());
    }

    private List<Ast.TypeRef> parsePipeTypeList() {
        List<Ast.TypeRef> params = new ArrayList<>();
        if (check(PIPE)) return params;
        do {
            params.add(parsePipeListType());
            if (check(IDENT)) advance(); // optional documentation-only parameter name
        } while (match(COMMA));
        return params;
    }

    // Inside a pipe list the closing '|' must not be read as a union separator.
    private Ast.TypeRef parsePipeListType() {
        List<Ast.TypeRef> options = new ArrayList<>();
        do options.add(parsePostfixTypeAtom());
        while (!closesPipeCallableParameters(current) && !checkNext(RPAREN) && match(PIPE));
        return options.size() == 1 ? options.getFirst() : Ast.TypeRef.union(options);
    }

    /** `, (A, B) >`, `, .(A, B) >` or `, (|A, B|) >`: the list must be the last argument. */
    private boolean looksLikeReturnFirstParameterList() {
        if (!check(COMMA)) return false;
        int open = checkNext(DOT) ? current + 2 : current + 1;
        if (open >= tokens.size() || tokens.get(open).type() != LPAREN) return false;
        int depth = 0;
        for (int i = open; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN) depth++;
            else if (type == RPAREN && --depth == 0)
                return i + 1 < tokens.size() && tokens.get(i + 1).type() == GT;
            else if (type == EOF || type == SEMICOLON) return false;
        }
        return false;
    }

    private boolean looksLikeFunctionType() {
        int depth = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN) depth++;
            else if (type == RPAREN) {
                depth--;
                if (depth == 0) return i + 1 < tokens.size() && (tokens.get(i + 1).type() == FAT_ARROW
                        || (slimArrowBelongsToType && tokens.get(i + 1).type() == ARROW)
                        || (tokens.get(i + 1).type() == DOT && i + 2 < tokens.size()
                            && (tokens.get(i + 2).type() == ARROW || tokens.get(i + 2).type() == FAT_ARROW)));
            }
        }
        return false;
    }

    private String parseQualifiedName() {
        StringBuilder name = new StringBuilder(consume(IDENT, "expected name").lexeme());
        while (match(DOT)) name.append('.').append(consume(IDENT, "expected name after '.'").lexeme());
        return name.toString();
    }

    private List<Ast.Stmt> parseBlock() {
        return parseBlock(false);
    }

    private List<Ast.Stmt> parseBlock(boolean zeroArityHead) {
        consume(LBRACE, "expected '{'");
        if (zeroArityHead) consume(ARROW, "expected '->' inside zero-arity lambda");
        localTypeScopes.push(new java.util.HashSet<>());
        boolean outerCommaBody = commaBodyMode;
        commaBodyMode = false; // braces restore ordinary statement terminators
        boolean outerArm = insideKeywordArm;
        insideKeywordArm = false;
        try {
            List<Ast.Stmt> body = new ArrayList<>();
            while (!check(RBRACE) && !check(EOF)) body.add(parseStatement());
            consume(RBRACE, "expected '}'");
            return body;
        } finally {
            commaBodyMode = outerCommaBody;
            insideKeywordArm = outerArm;
            localTypeScopes.pop();
        }
    }

    /** Distinguish a statically declared local aggregate from an arbitrary name
     *  followed by a control-flow block. Only prior lexical declarations qualify.
     */
    private boolean isLocalTypeName(String name) {
        for (java.util.Set<String> scope : localTypeScopes) {
            if (scope.contains(name)) return true;
        }
        return false;
    }

    private Ast.LocalTypeDeclStmt parseLocalTypeDeclaration(boolean nominal, boolean structShortForm) {
        String name = consume(IDENT, "expected local type name").lexeme();
        Ast.TypeRef target;
        if (structShortForm) {
            target = parseClosedAggregateType(nominal);
        } else {
            consume(EQUAL, "expected '=' after local type name");
            target = parseTypeRef();
        }
        if (localTypeScopes.isEmpty() || !localTypeScopes.peek().add(name)) {
            throw error(previous(), "duplicate local type declaration '" + name + "'");
        }
        match(SEMICOLON);
        return new Ast.LocalTypeDeclStmt(name, target, nominal);
    }

    private Ast.TypeRef parseClosedAggregateType(boolean struct) {
        consume(LBRACE, "expected '{' in aggregate type");
        java.util.Map<String, Ast.TypeRef> fields = new java.util.LinkedHashMap<>();
        while (!check(RBRACE) && !check(EOF)) {
            String field;
            Ast.TypeRef type;
            if (check(IDENT) && checkNext(COLON)) {
                field = consumeStaticObjectKeyName("expected aggregate field name");
                consume(COLON, "expected ':' after aggregate field name");
                type = parseTypeRef();
            } else {
                type = parseTypeRef();
                field = consumeStaticObjectKeyName("expected aggregate field after its type");
            }
            if (fields.putIfAbsent(field, type) != null) {
                throw error(previous(), "duplicate aggregate field '" + field + "'");
            }
            if (!match(COMMA, SEMICOLON)) break;
        }
        consume(RBRACE, "expected '}' after aggregate type");
        return struct ? Ast.TypeRef.structType(fields) : Ast.TypeRef.recordType(fields);
    }

    private Ast.LocalAggregateConstructExpr parseLocalAggregateConstructor(String name) {
        consume(LBRACE, "expected '{' in local aggregate constructor");
        List<Ast.Expr> positional = new ArrayList<>();
        List<Ast.ObjectField> named = new ArrayList<>();
        if (!check(RBRACE)) {
            do {
                if (check(IDENT) && checkNext(COLON)) {
                    String field = consumeStaticObjectKeyName("expected aggregate field name");
                    consume(COLON, "expected ':' after aggregate field name");
                    named.add(Ast.ObjectField.named(field, parseExpression()));
                } else {
                    positional.add(parseExpression());
                }
                if (!positional.isEmpty() && !named.isEmpty()) {
                    throw error(previous(), "cannot mix positional and named aggregate constructor fields");
                }
            } while (match(COMMA));
        }
        consume(RBRACE, "expected '}' after local aggregate constructor");
        return new Ast.LocalAggregateConstructExpr(name, positional, named);
    }

    /**
     * First executable AttoLang maybe slice. This is deliberately lowered to
     * the existing *procedural* checked match CFG; value-match arm-result
     * rewriting would turn an inner function return into the wrong control
     * transfer. Failure handlers are copied only to their compatible variant
     * (Err for Ok, None for Some); the existing checker proves exhaustiveness,
     * binding type and moves on each branch.
     *
     * V1 admits contiguous fallible bindings and a terminal body; independent
     * statements before/among bindings and body-local defer need dedicated
     * cleanup CFG lowering. Reject rather than silently change cleanup order.
     */
    private record MaybeBinding(Ast.Pattern success, Ast.Expr value, String failedVariant) { }

    private boolean isMaybeBindingAt(int index) {
        if (index + 2 >= tokens.size()
                || tokens.get(index).type() != IDENT
                || tokens.get(index + 1).type() != LPAREN) return false;
        String name = tokens.get(index).lexeme();
        if (!name.equals("Ok") && !name.equals("Some")) return false;
        int depth = 0;
        for (int i = index + 1; i < tokens.size(); i++) {
            Token.Type kind = tokens.get(i).type();
            if (kind == LPAREN) depth++;
            else if (kind == RPAREN && --depth == 0) {
                return i + 1 < tokens.size()
                        && tokens.get(i + 1).type() == FALLIBLE_BIND;
            }
        }
        return false;
    }

    /** maybe failure arms keep the declared variant arity: `Err()` is not `Err(_)` there. */
    private boolean strictVariantArity;

    private Ast.Pattern parseStrictArityPattern() {
        boolean outer = strictVariantArity;
        strictVariantArity = true;
        try {
            return parsePattern();
        } finally {
            strictVariantArity = outer;
        }
    }

    private Ast.Stmt parseMaybe(boolean returning) {
        List<MaybeBinding> bindings = new ArrayList<>();
        while (isMaybeBindingAt(current)) {
            Ast.Pattern pattern = parseStrictArityPattern();
            if (!(pattern instanceof Ast.ConstructorPattern constructor)
                    || constructor.arguments().size() != 1
                    || !(constructor.arguments().getFirst() instanceof Ast.BindingPattern
                        || constructor.arguments().getFirst() instanceof Ast.WildcardPattern)
                    || !(constructor.constructor().equals("Ok")
                        || constructor.constructor().equals("Some"))) {
                throw error(previous(), "maybe v1 requires Ok(name) or Some(name) fallible bindings");
            }
            consume(FALLIBLE_BIND, "maybe binding requires the atomic '?=' operator");
            Ast.Expr value = parseExpression();
            consume(SEMICOLON, "maybe fallible bindings must end with ';'");
            bindings.add(new MaybeBinding(pattern, value,
                    constructor.constructor().equals("Ok") ? "Err" : "None"));
        }
        if (bindings.isEmpty()) {
            throw error(peek(), "maybe requires at least one Ok(name) ?= or Some(name) ?= binding");
        }

        List<Ast.Stmt> normal = parseUntil(ELSE, END);
        if (normal.isEmpty()) {
            throw error(peek(), "maybe success path must explicitly return or produce a result");
        }
        rejectMaybeBodyDefer(normal);
        if (returning) normal = functionReturnMaybeTail(normal);
        consume(ELSE, "maybe v1 requires exhaustive 'else' failure arms");

        List<Ast.MatchArm> handlers = new ArrayList<>();
        boolean seenErr = false;
        boolean seenNone = false;
        boolean seenWildcard = false;
        while (!check(END) && !check(EOF)) {
            // Legacy match-arm examples may prefix variants with contextual
            // 'on'. Never allow a previous wildcard to swallow later arms.
            if (seenWildcard) {
                throw error(peek(), "maybe else wildcard '_' must be the final arm");
            }
            matchContextualIdentifier("on");
            Ast.Pattern pattern = parseStrictArityPattern();
            if (pattern instanceof Ast.ConstructorPattern constructor) {
                if (constructor.constructor().equals("Err")) {
                    if (constructor.arguments().size() != 1) {
                        throw error(previous(), "maybe Err handler requires exactly one payload pattern");
                    }
                    if (seenErr) throw error(previous(), "duplicate maybe Err failure arm");
                    seenErr = true;
                } else if (constructor.constructor().equals("None")) {
                    if (!constructor.arguments().isEmpty()) {
                        throw error(previous(), "maybe None handler must not bind a payload");
                    }
                    if (seenNone) throw error(previous(), "duplicate maybe None failure arm");
                    seenNone = true;
                } else {
                    throw error(previous(), "maybe else requires Err(...), None, or _ failure pattern");
                }
            } else if (pattern instanceof Ast.WildcardPattern) {
                seenWildcard = true;
            } else {
                throw error(previous(), "maybe else requires Err(...), None, or _ failure pattern");
            }
            consume(ARROW, "maybe failure arms require '->'");
            boolean braced = check(LBRACE);
            List<Ast.Stmt> handler = braced ? parseBlock() : List.of(parseStatement());
            if (braced) match(SEMICOLON);
            if (handler.isEmpty()) {
                throw error(previous(), "maybe failure arm cannot be empty");
            }
            if (returning) handler = functionReturnMaybeTail(handler);
            handlers.add(new Ast.MatchArm(pattern, null, handler));
        }
        consume(END, "expected 'end' to close maybe");
        if (returning) {
            consume(SEMICOLON, "return maybe expression requires ';' after end");
        } else {
            match(SEMICOLON);
        }
        if (handlers.isEmpty()) {
            throw error(previous(), "maybe requires at least one failure arm");
        }

        List<Ast.Stmt> next = normal;
        for (int i = bindings.size() - 1; i >= 0; i--) {
            MaybeBinding binding = bindings.get(i);
            List<Ast.MatchArm> arms = new ArrayList<>();
            arms.add(new Ast.MatchArm(binding.success(), null, next));
            for (Ast.MatchArm handler : handlers) {
                if (maybeFailureVariant(handler.pattern(), binding.failedVariant())
                        || handler.pattern() instanceof Ast.WildcardPattern) {
                    arms.add(handler);
                }
            }
            if (arms.size() == 1) {
                throw error(previous(), "non-exhaustive maybe: missing "
                        + binding.failedVariant() + " failure arm");
            }
            // Procedural matching must propagate inner returns to the callable.
            next = List.of(new Ast.MatchStmt(binding.value(), true, arms, true));
        }
        return new Ast.BlockStmt(next);
    }

    private static boolean maybeFailureVariant(Ast.Pattern pattern, String variant) {
        return pattern instanceof Ast.ConstructorPattern constructor
                && constructor.constructor().equals(variant);
    }

    private List<Ast.Stmt> functionReturnMaybeTail(List<Ast.Stmt> body) {
        if (body.isEmpty()) throw error(previous(), "return maybe branch requires a value or return");
        Ast.Stmt last = body.getLast();
        if (last instanceof Ast.ReturnStmt) return body;
        if (!(last instanceof Ast.ExprStmt expression)) {
            throw error(previous(), "return maybe branch needs terminal value or explicit function return");
        }
        List<Ast.Stmt> normalized = new ArrayList<>(body);
        normalized.set(normalized.size() - 1, new Ast.ReturnStmt(expression.expression()));
        return List.copyOf(normalized);
    }

    private void rejectMaybeBodyDefer(List<Ast.Stmt> body) {
        // A shared function-scope defer is already correct. But an in-body
        // defer cannot be pushed into nested match success arms: on a later
        // failure, it must run BEFORE the else handler, not after it.
        for (Ast.Stmt stmt : body) {
            if (stmt instanceof Ast.DeferStmt
                    || stmt instanceof Ast.BlockStmt
                    || stmt instanceof Ast.IfStmt
                    || stmt instanceof Ast.MatchStmt
                    || stmt instanceof Ast.TryStmt
                    || stmt instanceof Ast.LoopStmt
                    || stmt instanceof Ast.ForStmt
                    || stmt instanceof Ast.ForOfStmt
                    || stmt instanceof Ast.ForOfDestructureStmt
                    || stmt instanceof Ast.DoWhileStmt
                    || stmt instanceof Ast.SelectStmt
                    || stmt instanceof Ast.TaskScopeStmt
                    || stmt instanceof Ast.UsingBorrowStmt) {
                throw error(previous(), "maybe v1 body admits only expression statements "
                        + "and a terminal return; nested scopes/defer need typed cleanup CFG");
            }
        }
    }

    // Closed scalar slice of atto-spec #330. Explicit selectors supply
    // the checked scalar type. Unambiguous operator forms use a checked
    // candidate type; ambiguous implicit operands still require typed HIR.
    private boolean conditionalReturnHere() {
        return (check(CARET) || check(RETURN))
                && current + 1 < tokens.size()
                && (checkNext(QUESTION) || checkNext(FALLIBLE_BIND))
                && adjacent(peek(), tokens.get(current + 1));
    }

    // Decimal magnitude 2^63 is valid only with a preceding minus.
    // Preserve the separator checks before stripping padding and grouping.
    private static boolean isMinI64Magnitude(String literal) {
        if (literal.startsWith("_") || literal.endsWith("_") || literal.contains("__")) return false;
        // Leading zeros are legal in decimal runs, so compare the numeric
        // magnitude and not one canonical spelling.
        String digits = literal.replace("_", "");
        int first = 0;
        while (first < digits.length() && digits.charAt(first) == '0') first++;
        return digits.substring(first).equals("9223372036854775808");
    }

    private Object conditionalReturnSelector() {
        if (match(TRUE)) return Boolean.TRUE;
        if (match(FALSE)) return Boolean.FALSE;
        boolean negative = match(MINUS);
        Token number = consume(INT, "conditional return selector requires a scalar literal");
        if (negative && isMinI64Magnitude(number.lexeme())) return Long.MIN_VALUE;
        long value = parseSignedI64(number);
        if (!negative) return value;
        if (value == Long.MIN_VALUE) throw error(number, "conditional return selector overflows i64");
        return -value;
    }

    // Syntactic candidate type only, never a substitute for the ordinary
    // type checker. The immutable typed snapshot below must still check the
    // actual expression. Ambiguous names, calls and overloads remain gated
    // until semantic (rather than parser) operand classification is available.
    private String conditionalScalarCandidate(Ast.Expr operand) {
        return conditionalScalarCandidate(operand, 0);
    }

    private String conditionalScalarCandidate(Ast.Expr operand, int depth) {
        if (depth > 128) return null;
        if (operand instanceof Ast.ConditionalExpr conditional) {
            String yes = conditionalScalarCandidate(conditional.whenTrue(), depth + 1);
            String no = conditionalScalarCandidate(conditional.whenFalse(), depth + 1);
            return yes != null && yes.equals(no) ? yes : null;
        }
        if (operand instanceof Ast.LiteralExpr literal && literal.value() instanceof Boolean)
            return "bool";
        // Preserve the candidate restriction for ambiguous names and calls.
        if (operand instanceof Ast.UnaryExpr unary && unary.operator().equals("-"))
            return "int".equals(conditionalScalarCandidate(unary.operand(), depth + 1)) ? "int" : null;
        if (colonSwitchInteger(operand) != null) return "int";
        if (operand instanceof Ast.CallExpr call && call.arguments().size() == 2
                && call.callee() instanceof Ast.MemberExpr member && member.member().equals("div_trunc")
                && member.receiver() instanceof Ast.NameExpr owner && owner.name().equals("Integer")) return "int";
        if (operand instanceof Ast.BinaryExpr binary) {
            return switch (binary.valueOperator()) {
                // "/" is no candidate: int / int is a double.
                case "+", "-", "*", "^^" -> "int";
                case "eq", "neq", "<", "<=", ">", ">=", "&&", "||" -> "bool";
                default -> null;
            };
        }
        return null;
    }

    private Ast.Stmt parseConditionalReturn() {
        int site = current;
        advance();
        boolean explicit = advance().type() == FALLIBLE_BIND;
        List<Object> selectors = new ArrayList<>();
        if (explicit) {
            boolean list = match(LBRACKET);
            do {
                Object selector = conditionalReturnSelector();
                if (selectors.contains(selector)) throw error(previous(), "duplicate conditional return selector");
                if (!selectors.isEmpty() && selectors.getFirst().getClass() != selector.getClass())
                    throw error(previous(), "conditional return mixed selectors need typed union lowering");
                if (selectors.size() >= 64) throw error(previous(), "conditional return selector limit is 64");
                selectors.add(selector);
            } while (list && match(COMMA));
            if (list) consume(RBRACKET, "conditional return selector list requires ']'");
        }
        Ast.Expr operand = parseExpression();
        consumeExpressionStatementTerminator(operand, "conditional return requires ';'");
        String type;
        if (explicit) {
            type = selectors.getFirst() instanceof Boolean ? "bool" : "int";
        } else {
            type = conditionalScalarCandidate(operand);
            if (type == null)
                throw error(previous(), "E_CONDITIONAL_RETURN_TYPED_UNSUPPORTED: ambiguous implicit operand requires typed approval lowering");
            if (type.equals("bool")) selectors.add(Boolean.TRUE);
        }
        // Source-inaccessible, immutable slot: ordinary checker enforces the
        // initializer and return types. Existing lexical block/if cleanup
        // handles the success return and the rejected continuation.
        String slot = "$conditional_return_" + site;
        Ast.Expr condition = null;
        for (Object selector : selectors) {
            Ast.Expr equal = new Ast.BinaryExpr("eq", new Ast.NameExpr(slot), new Ast.LiteralExpr(selector));
            condition = condition == null ? equal : new Ast.BinaryExpr("||", condition, equal);
        }
        if (condition == null) {
            condition = new Ast.BinaryExpr("neq", new Ast.NameExpr(slot), new Ast.LiteralExpr(0L));
        }
        return new Ast.BlockStmt(List.of(
                new Ast.BindingStmt(Ast.BindingKind.VAL, Ast.TypeRef.simple(type), slot, operand, false),
                new Ast.IfStmt(List.of(new Ast.IfBranch(condition,
                        List.of(new Ast.ReturnStmt(new Ast.NameExpr(slot))))), List.of())));
    }

    private Ast.Stmt parseStatement() {
        rejectUnsupportedAcceleratorSyntax();
        if (conditionalReturnHere()) return parseConditionalReturn();
        rejectArrowWithoutSet();
        if (insideStateContainer() && isContextualIdentifier("handle_state") && checkNext(LPAREN)) {
            Object lowered = parseHandleState(true);
            match(SEMICOLON);
            return lowered instanceof Ast.Stmt statement ? statement : new Ast.ExprStmt((Ast.Expr) lowered);
        }
        if (!declaresStateAuthority && check(SELF) && actorGuardAt(current + 3) && (guardWrites(current + 3)
                || tokens.get(current + 11).type() == LBRACE)) {
            current += 3; // self.handle_state
            Ast.Stmt guard = (Ast.Stmt) parseActorGuard(true);
            match(SEMICOLON);
            return guard;
        }
        if (explicitLocalUpdateHere()) {
            Ast.Expr update = parseExplicitLocalUpdate();
            consumeExpressionStatementTerminator(update, "explicit update should end with ';'");
            return new Ast.ExprStmt(update);
        }
        if (check(STOP)) {
            Token operator = advance();
            consumeActorOperatorBang(operator, "E_STOP_BANG_BOUNDARY");
            if (check(SELF)) {
                throw error(operator, "E_STOP_BACKEND_UNSUPPORTED: self shutdown requires an actor turn");
            }
            Token target = consume(IDENT, "stop requires a named ActorRef");
            consume(SEMICOLON, "stop requires a terminating ';'");
            // Preserve the distinction from the immediate .stop() host operation.
            return new Ast.ExprStmt(new Ast.RuntimeCallExpr("$actor_graceful_stop",
                    List.of(new Ast.NameExpr(target.lexeme()))));
        }
        if (isContextualIdentifier("stop") && (checkNext(IDENT) || checkNext(SELF))
                && current + 2 < tokens.size()
                && tokens.get(current + 2).type() == SEMICOLON) {
            throw error(peek(), "E_STOP_REQUIRES_BANG: the actor stop operation is written "
                    + "'stop! " + tokens.get(current + 1).lexeme() + ";'");
        }
        // Contextual fallible-value scope: this is not an exception catch.
        // Keep local identifiers named maybe legal outside the two admitted forms.
        if (check(DO) && checkNext(IDENT)
                && tokens.get(current + 1).lexeme().equals("maybe")) {
            advance(); // do
            advance(); // maybe
            return parseMaybe(false);
        }
        if (match(CARET)) { // canonical `^ value;` early return (^ is never statement-initial XOR)
            Ast.Expr value = match(VOID) || check(SEMICOLON) || isSafeStatementBoundary()
                    ? null : parseBareInvocationRoot(false);
            consumeExpressionStatementTerminator(value, "caret return requires ';'");
            return new Ast.ReturnStmt(value);
        }
        if (isContextualIdentifier("with") && current + 2 < tokens.size()
                && tokens.get(current + 1).type() == IDENT && tokens.get(current + 1).lexeme().equals("timeout")
                && tokens.get(current + 2).type() == LPAREN) {
            // `with timeout(ms) { ... }` is a deadline task scope: on expiry the
            // scope's child tasks are cancelled; the body runs to its exit, then joins.
            advance(); advance();
            consume(LPAREN, "expected '(' after timeout");
            Ast.Expr deadline = parseExpression();
            consume(RPAREN, "expected ')' after timeout milliseconds");
            return new Ast.TaskScopeStmt(parseBlock(), deadline, false);
        }
        // A contextual statement keyword: calls to a function named using(...)
        // retain their existing expression behavior. Scoped borrow syntax is
        // parsed distinctly so compiler admission cannot silently desugar it.
        if (check(IDENT) && peek().lexeme().equals("using")
                && (checkNext(IDENT) || checkNext(SELF))) {
            advance();
            // 'as' delimits the scoped alias here, rather than Oreslang's
            // ordinary checked-cast expression. Restore prior refinement
            // mode even if the resource expression is malformed.
            boolean previousRefinementMode = suppressRefinementOperators;
            Ast.Expr resource;
            try {
                suppressRefinementOperators = true;
                resource = parseExpression();
            } finally {
                suppressRefinementOperators = previousRefinementMode;
            }
            if (resource instanceof Ast.CallExpr lockCall && !lockCall.typeArgumentsPresent()
                    && lockCall.arguments().isEmpty()
                    && lockCall.callee() instanceof Ast.MemberExpr lockMember
                    && (lockMember.member().equals("lock") || lockMember.member().equals("lock_async"))) {
                // `using m.lock_async() as g { ... }`: a scoped lease. The guard binding is
                // released at block exit (normal, throw or cancellation) like any held guard,
                // and the existing checks forbid awaiting while a synchronous lease is held.
                consume(AS, "using lock lease requires 'as <lease>'");
                Token lease = consume(IDENT, "using lock lease requires a binding name");
                Ast.Expr acquired = lockMember.member().equals("lock_async") ? new Ast.AwaitExpr(resource) : resource;
                List<Ast.Stmt> scoped = new ArrayList<>();
                scoped.add(new Ast.BindingStmt(Ast.BindingKind.VAL, null, lease.lexeme(), acquired));
                scoped.addAll(parseBlock());
                return new Ast.BlockStmt(scoped);
            }
            boolean importedSpan = resource instanceof Ast.CallExpr spanCall
                    && !spanCall.typeArgumentsPresent()
                    && spanCall.callee() instanceof Ast.NameExpr spanName
                    && isStdImport(spanName.name(), "core.telemetry.span");
            if (!(resource instanceof Ast.CallExpr call)
                    || !(call.callee() instanceof Ast.MemberExpr || importedSpan)
                    || call.typeArgumentsPresent()) {
                throw error(previous(),
                        "using borrowed scope requires a zero-argument resource.borrow() call");
            }
            Ast.MemberExpr member = call.callee() instanceof Ast.MemberExpr named
                    ? named : new Ast.MemberExpr(new Ast.NameExpr("telemetry"), "span");
            boolean telemetrySpan = importedSpan || member.member().equals("span")
                    && member.receiver() instanceof Ast.NameExpr namespace
                    && namespace.name().equals("telemetry");
            boolean borrowedView = !importedSpan && member.member().equals("borrow")
                    && call.arguments().isEmpty();
            if (!telemetrySpan && !borrowedView) {
                throw error(previous(),
                        "using borrowed scope requires a zero-argument resource.borrow() call");
            }
            if (telemetrySpan && call.arguments().size() > 1) {
                throw error(previous(),
                        "using telemetry.span accepts zero or one span-name argument");
            }
            consume(AS, telemetrySpan
                    ? "using telemetry.span requires 'as <span>'"
                    : "using borrowed scope requires 'as <view>'");
            Token name = consume(IDENT, telemetrySpan
                    ? "using telemetry.span requires a binding name"
                    : "using borrowed scope requires a binding name");
            if (name.lexeme().equals("_") || name.lexeme().equals("using")) {
                throw error(name, telemetrySpan
                        ? "using telemetry.span needs a named, usable span binding"
                        : "using borrowed scope needs a named, usable view binding");
            }
            List<Ast.Stmt> body = parseBlock();
            if (telemetrySpan) {
                // Contextual intrinsic; bypass ordinary call evaluation so a
                // guest binding named telemetry cannot spoof runtime authority.
                Ast.Expr spanName = call.arguments().isEmpty()
                        ? new Ast.LiteralExpr("span")
                        : call.arguments().getFirst();
                return new Ast.UsingTelemetrySpanStmt(spanName, name.lexeme(), body);
            }
            return new Ast.UsingBorrowStmt(resource, name.lexeme(), body);
        }
        // Keep these distinct from ordinary calls/identifiers. Exception
        // effect checking, typed recovery and actor CONTROL delivery have
        // not yet been lowered in the Java/Graal production compiler.
        if (match(THROW, RAISE, PANIC, RECOVER)) {
            // Source exceptional effects (atto-spec defer-recover-unwind-v1):
            // throw/raise/panic E and `recover handler;` lower to checked
            // runtime operations with distinct catch/trap/recover behaviour.
            // `throw!` / `raise!` / `panic!` are the canonical spellings of the same effects.
            String effect = previous().lexeme().endsWith("!")
                    ? previous().lexeme().substring(0, previous().lexeme().length() - 1) : previous().lexeme();
            Ast.Expr operand = parseExpression();
            consumeExpressionStatementTerminator(operand, effect + " statement should end with ';'");
            usedPreludeProducts.add("Error");
            String operation = strictStaticTemplateKeys && effect.equals("throw") ? "$caught_rethrow" : effect;
            return new Ast.ExprStmt(new Ast.RuntimeCallExpr(operation, List.of(operand)));
        }
        // The value-producing static select expression is not lowered yet.
        // Preserve historical statement sources until expression migration
        // provides an executable replacement; do-select stays procedural.
        // Contextual, not reserved: this form is lowered to typed, procedural
        // Result/Option matches. Normal identifiers named maybe are unaffected.
        if (check(DO) && checkNext(IDENT)
                && tokens.get(current + 1).lexeme().equals("maybe")) {
            advance(); // do
            advance(); // maybe
            return parseMaybe(false);
        }
        if (looksLikeStaticSelectStatement()) return parseStaticSelectStatement();
        // "cb" is reserved for callback-bearing writech; it is not the
        // no-result/static-select marker. "do" is the canonical spelling.
        if (check(CB) && checkNext(SELECT)) {
            throw error(peek(), "use 'do select { ... }' or 'do select over ... end' instead of 'cb select'");
        }
        if (check(NB) && checkNext(CB)
                && current + 2 < tokens.size()
                && tokens.get(current + 2).type() == SELECT) {
            throw error(peek(), "use 'do nb select { ... }' or 'do nb select over ... end' instead of 'nb cb select'");
        }
        if (check(DO) && (checkNext(SELECT)
                || (checkNext(NB) && current + 2 < tokens.size()
                    && tokens.get(current + 2).type() == SELECT))) {
            throw error(peek(), "'do select' requires static cases using '{ ... }' or 'over ... end'; "
                    + "dynamic 'select from cases' produces a result and "
                    + "has no callback arms to handle discarded reads");
        }
        if (looksLikeImmediateChannelExpression()) {
            Ast.Expr expression = parseExpression();
            consumeStatementTerminator("channel probe expression should end with ';'");
            return new Ast.ExprStmt(expression);
        }
        // Runtime blocks may create values, never declaration identities. This
        // keeps source semantics compatible with both closed-world AOT and JIT:
        // JIT may specialize known declarations, but it cannot invent modules,
        // namespaces, classes, or trait/impl identities while executing code.
        if (check(NAMESPACE)) {
            throw error(peek(), "namespace declarations are file-scope compile-time declarations and cannot execute inside a block");
        }
        if (check(DEFINE)) {
            Token define = peek();
            Token.Type next = current + 1 < tokens.size() ? tokens.get(current + 1).type() : EOF;
            if (next == MODULE) {
                throw error(define, "module declarations are compile-time declarations and cannot execute inside a block");
            }
            if (next == CLASS) {
                throw error(define, "class declarations are compile-time declarations and cannot execute inside a block");
            }
            if (next == TRAIT) {
                throw error(define, "trait declarations are compile-time declarations and cannot execute inside a block");
            }
        }
        if (check(TRAIT)) {
            throw error(peek(), "trait declarations are static/module-scope declarations; runtime trait creation is forbidden");
        }
        if (check(CLASS)) {
            throw error(peek(), "class declarations are module-scope and cannot be declared inside a callable");
        }
        if (check(CONST) && checkNext(TYPE)) {
            throw error(peek(), "'const type' is redundant; types are compile-time immutable declarations");
        }
        if (check(STRUCT) && checkNext(IDENT)) {
            advance();
            return parseLocalTypeDeclaration(true, true);
        }
        if (isContextualIdentifier("record") && checkNext(IDENT)) {
            advance();
            return parseLocalTypeDeclaration(false, true);
        }
        if (match(TYPE)) {
            return parseLocalTypeDeclaration(false, false);
        }

        if (check(AT)) {
            if (looksLikeLocalConstSigil()) {
                advance(); // declaration-only const shorthand
                return parseBindingStatement(List.of(), Ast.BindingKind.CONST, null);
            }
            List<Ast.Annotation> annotations = parseAnnotations();
            if (!isBindingKind(peek().type())) {
                throw error(peek(), "local annotations currently apply only to typed bindings");
            }
            return parseBindingStatement(annotations);
        }
        if (check(IDENT) && checkNext(AT)
                && List.of("int", "bool", "string", "String").contains(peek().lexeme())) {
            Ast.TypeRef type = parseTypeRef();
            consume(AT, "expected local const sigil");
            return parseBindingStatement(List.of(), Ast.BindingKind.CONST, type);
        }
        if (canonicalAttoSource && looksLikeLocalCaptureHeader()) {
            // Validate the real pattern syntax first. Never let an unsupported
            // capture become an old flat destructure or ordinary assignment.
            parseLocalCaptureHeader();
            throw error(peek(), "E_DESTRUCTURE_CAPTURE_UNSUPPORTED: aggregate capture requires checked path ownership and lowering");
        }
        if (isBindingKind(peek().type()) && looksLikePrefixedDestructure()) {
            Ast.BindingKind inherited = parseBindingKind();
            boolean inheritedMutableReferent = parseReferentMutability(inherited);
            return parseDestructure(
                    (check(LBRACKET) || check(LPAREN)) ? Ast.DestructureKind.SEQUENCE : Ast.DestructureKind.OBJECT,
                    inherited,
                    inheritedMutableReferent);
        }
        if (isBindingKind(peek().type())) return parseBindingStatement();
        // 'mut' modifies a referent capability only after an explicit
        // binding qualifier. It never implicitly means 'const mut'.
        if (check(MUT)) {
            throw error(peek(), "E_MUT_QUALIFIER: bare 'mut' needs explicit const, val or let");
        }
        if (looksLikePrimitiveTypeFirstImmutableBinding()) {
            return parsePrimitiveTypeFirstImmutableBinding();
        }
        if (check(LBRACKET) && looksLikeDestructure()) {
            return parseDestructure(Ast.DestructureKind.SEQUENCE, null, false);
        }
        if (check(LBRACE) && looksLikeDestructure()) {
            return parseDestructure(Ast.DestructureKind.OBJECT, null, false);
        }
        if (canonicalAttoSource && match(CARET)) {
            Ast.Expr value = match(VOID) || check(SEMICOLON) || isSafeStatementBoundary() ? null : parseBareInvocationRoot(false);
            consumeExpressionStatementTerminator(value, "return statement should end with ';'");
            return new Ast.ReturnStmt(value);
        }
        if (match(RETURN)) {
            // Contextual return-maybe: its inner return statements are true
            // FUNCTION_RETURN. It is NOT the value-match ARM_RESULT construct.
            // No synthetic outer ReturnStmt is emitted for diverging arms.
            if (isContextualIdentifier("maybe") && isMaybeBindingAt(current + 1)) {
                advance();
                return parseMaybe(true);
            }
            Ast.Expr value = (canonicalAttoSource && match(VOID)) || check(SEMICOLON) || isSafeStatementBoundary() ? null : parseBareInvocationRoot(false);
            consumeExpressionStatementTerminator(value, "return statement should end with ';'");
            return new Ast.ReturnStmt(value);
        }
        if (match(YIELD)) {
            boolean delegated = match(STAR);
            if (check(SEMICOLON) || isSafeStatementBoundary()) {
                throw error(previous(), delegated ? "yield* requires an iterable value" : "yield requires a value");
            }
            Ast.Expr value = parseExpression();
            consumeExpressionStatementTerminator(
                    value,
                    delegated
                            ? "yield* statement should end with ';'"
                            : "yield statement should end with ';'");
            return new Ast.YieldStmt(value, delegated);
        }
        if (check(SUSPENDS) && checkNext(DEFER)) {
            // The block may wait. It runs in place, as a part of this function.
            advance();
            advance();
            if (match(PIPE)) {
                consume(PIPE, "a deferred cleanup takes no parameters");
                consume(ARROW, "expected '->' after '||'");
            }
            if (!check(LBRACE)) throw error(peek(), "susp defer takes a block, such as susp defer { await close(); };");
            List<Ast.Stmt> cleanup = parseDeferNullaryBlock().blockBody();
            consumeStatementTerminator("defer statement should end with ';'");
            return new Ast.DeferStmt(new Ast.LambdaExpr(List.of(), null, cleanup, false, null, true));
        }
        if (match(DEFER)) {
            Ast.Expr expression;
            boolean savedRegistration = deferRegistrationExpression;
            deferRegistrationExpression = true;
            try {
                if (check(LBRACE) && !checkNext(ARROW)) {
                    expression = parseDeferNullaryBlock();
                } else if (startsDeferUnderscoreBlock()) {
                    advance(); advance();
                    expression = parseDeferNullaryBlock();
                } else {
                    expression = parseExpression();
                }
            } finally {
                deferRegistrationExpression = savedRegistration;
            }
            consumeExpressionStatementTerminator(expression, "defer statement should end with ';'");
            // A pipeline ending in a literal callback factory is registration,
            // not the ordinary delayed-expression form of defer. Normalize
            // ONCE here so the type checker, ownership checker and both
            // runtime paths see the SAME bound-factory AST identity.
            // Earlier pipeline stages retain their original provenance.
            if (expression instanceof Ast.CallExpr call
                    && call.origin() != Ast.CallOrigin.DIRECT) {
                if (call.origin() != Ast.CallOrigin.VALUE_PIPE_ARGUMENT
                        || call.typeArgumentsPresent()
                        || call.arguments().size() != 1
                        || !(call.callee() instanceof Ast.LambdaExpr outer)
                        || !(outer.expressionBody() instanceof Ast.LambdaExpr)) {
                    throw error(previous(), "defer pipeline requires a checked inline callback factory; "
                            + "named and general callback-producing stages are not enabled");
                }
                Ast.Expr input = call.arguments().getFirst();
                List<Ast.Expr> captures = input instanceof Ast.TupleExpr tuple
                        ? tuple.elements() : List.of(input);
                expression = new Ast.CallExpr(outer, List.of(), false,
                        captures, Ast.CallOrigin.DIRECT);
            }
            return new Ast.DeferStmt(expression);
        }
        if (check(BLOCK) && checkNext(LBRACE)) {
            advance();
            return new Ast.BlockStmt(parseBlock());
        }
        if (match(BREAK)) {
            consumeStatementTerminator("break statement should end with ';'");
            return new Ast.BreakStmt();
        }
        if (match(CONTINUE)) {
            consumeStatementTerminator("continue statement should end with ';'");
            return new Ast.ContinueStmt();
        }
        if (match(WHILE)) {
            // Route the while backedge through the existing source-task
            // ForStmt trampoline: one continuation and one budget mechanism.
            ConditionHead head = parseConditionHead(true);
            match(SEMICOLON);
            List<Ast.Stmt> body = parseLoopBody();
            if (head.binding() == null) {
                if (dev.oreslang.ast.ConditionCaptures.contains(head.predicate())
                        || head.predicate() instanceof Ast.PatternTestExpr
                        || head.predicate() instanceof Ast.BinaryExpr binary
                            && binary.left() instanceof Ast.PatternTestExpr) {
                    // Use an if's condition/branch scope afresh on every test.
                    return new Ast.ForStmt(null, new Ast.LiteralExpr(true), null,
                            List.of(new Ast.IfStmt(List.of(new Ast.IfBranch(
                                    head.predicate(), body)), List.of(new Ast.BreakStmt()))));
                }
                return new Ast.ForStmt(null, head.predicate(), null, body);
            }
            // Re-enter the binding scope on every test, including after continue.
            List<Ast.Stmt> turn = new ArrayList<>();
            turn.add(head.binding());
            turn.add(new Ast.IfStmt(List.of(new Ast.IfBranch(
                    new Ast.UnaryExpr("!", head.predicate()),
                    List.of(new Ast.BreakStmt()))), List.of()));
            turn.addAll(body);
            return new Ast.ForStmt(null, new Ast.LiteralExpr(true), null, turn);
        }
        if (match(GUARD)) return parseGuard();
        if (canonicalAttoSource && check(DO) && (checkNext(IF) || checkNext(IFNOT) || checkNext(UNLESS))) {
            advance();
            return parseIf(advance().type(), true);
        }
        if (match(IF, IFNOT, UNLESS)) return parseIf(previous().type(), false);
        if ((check(NB)
                || (check(IDENT) && peek().lexeme().equals("task")))
                && current + 2 < tokens.size()
                && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 1).lexeme().equals("scope")
                && (tokens.get(current + 2).type() == LBRACE
                    || (tokens.get(current + 2).type() == IDENT
                        && (tokens.get(current + 2).lexeme().equals("deadline")
                            || tokens.get(current + 2).lexeme().equals("supervise"))))) {
            advance(); // nb or contextual task
            advance(); // contextual scope
            Ast.Expr deadline = null;
            boolean supervise = false;
            while (check(IDENT)) {
                String option = peek().lexeme();
                if (option.equals("deadline") && deadline == null) {
                    advance();
                    consume(LPAREN, "expected '(' after task scope deadline");
                    deadline = parseExpression();
                    consume(RPAREN, "expected ')' after task scope deadline milliseconds");
                } else if (option.equals("supervise") && !supervise) {
                    advance();
                    supervise = true;
                } else {
                    throw error(peek(), "task scope accepts deadline(ms) and supervise, each at most once");
                }
            }
            Ast.Stmt scoped = new Ast.TaskScopeStmt(parseBlock(), deadline, supervise);
            match(SEMICOLON);
            return scoped;
        }
        if (check(IDENT) && peek().lexeme().equals("task")
                && current + 2 < tokens.size()
                && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 1).lexeme().equals("context")
                && tokens.get(current + 2).type() == LPAREN) {
            // task context(#key, value) { body }  desugars to
            // block { $task_context_enter(#key, value); defer $task_context_exit(); body }
            // so the binding is restored exactly once on every exit path,
            // including cancellation unwind. '$' names are not source-lexable.
            advance(); // task
            advance(); // context
            consume(LPAREN, "expected '(' after task context");
            Ast.Expr key = parseExpression();
            consume(COMMA, "task context expects (#key, value)");
            Ast.Expr value = parseExpression();
            consume(RPAREN, "expected ')' after task context binding");
            List<Ast.Stmt> body = new ArrayList<>();
            body.add(new Ast.ExprStmt(new Ast.CallExpr(
                    new Ast.NameExpr("$task_context_enter"), List.of(), false, List.of(key, value))));
            body.add(new Ast.DeferStmt(new Ast.CallExpr(
                    new Ast.NameExpr("$task_context_exit"), List.of(), false, List.of())));
            body.addAll(parseBlock());
            match(SEMICOLON);
            return new Ast.BlockStmt(body);
        }
        if (check(DO) && checkNext(LBRACE)) {
            advance();
            return parseDoWhile();
        }
        // Procedural dispatch returns from its enclosing callable. Keep this
        // distinction in the AST instead of relying on source spelling later.
        if (match(DO)) {
            // Explicit procedural conditional: keep the same checked IfStmt
            // lowering as its undelimited statement form. Only the first
            // condition of ifnot/unless is negated; elif stays unchanged.
            if (match(IF, IFNOT, UNLESS)) return parseIf(previous().type(), true);
            // The void inline task owns a lexical block, not a scheduler task.
            // An optional terminal bare return is local to the block.
            // Bounded conditional exits use the same lexical ARM_RESULT
            // lowering as value tasks; the internal bool is discarded.
            if (isContextualIdentifier("sync") && checkNext(IDENT)
                    && tokens.get(current + 1).lexeme().equals("task")) {
                advance();
                advance();
                consume(LT, "do sync task requires <void>");
                Ast.TypeRef payload = parseTypeRef();
                consume(GT, "expected '>' after do sync task result type");
                if (!payload.name().equals("void") || !payload.arguments().isEmpty()
                        || payload.inferArguments() || payload.isBorrow()) {
                    throw error(previous(), "E_SYNC_TASK_VOID_RESULT: do sync task requires <void>");
                }
                List<Ast.Stmt> body = parseBlock();
                if (!body.isEmpty() && body.getLast() instanceof Ast.ReturnStmt returned
                        && returned.value() == null) {
                    body = List.copyOf(body.subList(0, body.size() - 1));
                }
                if (inlineTaskHasEscapingTransfer(body, 0)) {
                    throw error(previous(), "E_SYNC_TASK_CONTROL_TRANSFER: inline break/continue must target a task-local loop; yield requires dedicated lowering");
                }
                Ast.Stmt lowered = valueArmPrefixContainsReturn(body)
                        ? new Ast.ExprStmt(lowerInlineConditionalReturns(body, new Ast.LiteralExpr(true),
                                Ast.TypeRef.simple("bool"), 0, false, true))
                        : new Ast.BlockStmt(body);
                match(SEMICOLON);
                return lowered;
            }
            if (match(MATCH)) return parseMatch(true);
            if (match(SWITCH)) return parseSwitch(true);
            // The statement form of try. Without 'do', 'try … end' is a value.
            if (match(TRY)) {
                if (check(LBRACE)) throw error(peek(), "E_TRY_VALUE: 'do try' takes no braces; write 'try { … }' or 'do try … end'");
                if (check(READCH) || check(WRITECH)) {
                    throw error(peek(), "E_TRY_VALUE: 'try " + peek().lexeme() + "' is one attempt that does not wait; "
                            + "begin a try body with 'do " + peek().lexeme() + "'");
                }
                Ast.TryStmt attempted = parseTry();
                match(SEMICOLON);
                return attempted;
            }
            // Explicitly discard a channel read result (or write's unit result)
            // without changing the operation's cooperative suspension mode.
            // An nb channel operation returns a Future and must not be silently
            // detached by 'do'; retain the handle or await it instead.
            if (match(READCH, WRITECH)) {
                Token operation = previous();
                Ast.Expr channelOp = parseChannelOperation(
                        operation.type() == READCH
                                ? Ast.ChannelOperation.READ
                                : Ast.ChannelOperation.WRITE,
                        Ast.WaitMode.BLOCKING);
                consumeExpressionStatementTerminator(
                        channelOp, "do channel operation should end with ';'");
                return new Ast.ExprStmt(channelOp);
            }
            if (check(NB) && (checkNext(READCH) || checkNext(WRITECH))) {
                throw error(peek(), TWO_CHANNEL_WORDS + "; 'do nb' would discard a pending Future, so bind or await it");
            }
            if (isContextualIdentifier("task") && (checkNext(LBRACE) || checkNext(LT))) {
                // `do task { ... };` explicitly detaches a task: the
                // statement discards its Future by declaration, not by accident.
                Ast.Expr detached = parseExpression();
                consumeExpressionStatementTerminator(detached, "do task should end with ';'");
                return new Ast.ExprStmt(new Ast.RuntimeCallExpr("detach", List.of(detached)));
            }
            if (check(AWAIT)) {
                // `do await call;` discards the awaited result by declaration.
                Ast.Expr awaited = parseExpression();
                consumeExpressionStatementTerminator(awaited, "do await should end with ';'");
                return new Ast.ExprStmt(awaited);
            }
            throw error(previous(),
                    "'do' requires match, switch, try, await, readch, writech, or a braced select");
        }
        // Legacy statement syntax remains accepted during migration.
        if (match(MATCH)) {
            // Canonical bare match is a discarded value, not a callable exit.
            if (canonicalAttoSource || firstArmIsExpression()) {
                Ast.Expr value = parseValueMatch();
                match(SEMICOLON);
                return new Ast.ExprStmt(value);
            }
            return parseMatch(false);
        }
        if (match(SWITCH)) return parseSwitch(false);
        if (match(TRY)) {
            boolean braced = check(LBRACE);
            Ast.TryStmt attempted = parseTry();
            // Programs still use 'try … end' as a statement. At the end of a value body it is a value.
            if (!braced) {
                keywordTries.add(attempted);
                match(SEMICOLON);
            }
            return attempted;
        }
        if (check(LOOP) && (checkNext(LBRACE) || checkNext(DO))) {
            advance();
            return new Ast.LoopStmt(parseLoopBody());
        }
        if (match(FOR)) {
            if (check(LBRACE) || check(DO)) {
                return new Ast.LoopStmt(parseLoopBody());
            }
            boolean asyncIteration = match(AWAIT);
            return parseFor(asyncIteration);
        }

        Ast.Expr expression = parseBareInvocationRoot(false);
        if (checkIoReadBinder()) return parseSourceFirstChannelRead(expression);
        if (expression instanceof Ast.BinaryExpr write && write.operator().equals("<<")) {
            // `sink << value;` is exactly `writech sink, value;`. A chained or
            // nested `<<` stays a BinaryExpr and the checker rejects it.
            expression = Ast.IoShorthand.write(write.left(), write.right());
        }
        consumeExpressionStatementTerminator(expression, "expression statement should end with ';'");
        return expressionStatement(expression);
    }

    /** A statement that is one expression; `rows.sort_by_key(key)` becomes its steps. */
    private Ast.Stmt expressionStatement(Ast.Expr expression) {
        // A class of this file may have a method of that name.
        if (declaresRowSort == null) declaresRowSort = java.util.stream.IntStream.range(1, tokens.size() - 1)
                .anyMatch(at -> tokens.get(at).lexeme().equals(RowSort.WORD) && tokens.get(at - 1).type() != DOT);
        return declaresRowSort ? new Ast.ExprStmt(expression) : RowSort.statement(expression);
    }

    private Boolean declaresRowSort;

    /** At {@code >> val|let|const}: a read that declares its binding (never a shift). */
    private boolean checkIoReadBinder() {
        return checkAdjacentPair(GT)
                && current + 2 < tokens.size()
                && !(tokens.get(current + 2).type() == GT && adjacent(tokens.get(current + 1), tokens.get(current + 2)))
                && isBindingKind(tokens.get(current + 2).type());
    }

    /** The token after this binding name starts {@code <<} (not {@code <<<}). */
    private boolean nameIsFollowedByIoDeclarationRead() {
        current++;
        try {
            return checkIoDeclarationRead();
        } finally {
            current--;
        }
    }

    /** At {@code <<} but not {@code <<<}: the declaration-first read {@code val name << source;}. */
    private boolean checkIoDeclarationRead() {
        return checkAdjacentPair(LT)
                && !(current + 2 < tokens.size() && tokens.get(current + 2).type() == LT
                        && adjacent(tokens.get(current + 1), tokens.get(current + 2)));
    }

    private IllegalArgumentException constChannelRead(Token at) {
        return error(at, "E_CONST_EFFECT: a runtime channel read cannot initialize 'const'"
                + " (const is compile-time); use 'val' or 'let'");
    }

    /**
     * {@code source >> val name;}, {@code source >> let name: T;} or
     * {@code source >> val T name;}: exactly {@code val name = readch source;}.
     */
    private Ast.Stmt parseSourceFirstChannelRead(Ast.Expr source) {
        advance();
        advance(); // >>
        if (check(CONST)) throw constChannelRead(peek());
        Ast.BindingKind kind = parseBindingKind();
        boolean mutableReferent = parseReferentMutability(kind);
        Ast.TypeRef type = null;
        String name;
        if (check(IDENT) && checkNext(COLON)) {
            name = advance().lexeme();
            consume(COLON, "expected ':' after read binding name");
            type = parseTypeRef();
        } else if (check(IDENT) && (checkNext(SEMICOLON) || current + 1 >= tokens.size()
                || tokens.get(current + 1).type() == RBRACE)) {
            name = advance().lexeme();
        } else {
            type = parseTypeRef();
            name = consume(IDENT, "expected read binding name after '>> val|let'").lexeme();
        }
        Ast.Expr read = Ast.IoShorthand.read(source);
        consumeExpressionStatementTerminator(read, "channel read should end with ';'");
        return new Ast.BindingStmt(kind, type, name, read, mutableReferent);
    }

    private boolean looksLikeImmediateChannelExpression() {
        if (!check(TRY) || current + 1 >= tokens.size()) return false;
        Token.Type next = tokens.get(current + 1).type();
        return next == READCH || next == WRITECH || next == SELECT;
    }

    /** At index i (just after `select`): an optional policy, then `{` or `over`. */
    private boolean looksLikeStaticSelectValue(int i) {
        if (i < tokens.size() && (tokens.get(i).type() == FIRST
                || (tokens.get(i).type() == IDENT && (tokens.get(i).lexeme().equals("first")
                        || tokens.get(i).lexeme().equals("fair")
                        || tokens.get(i).lexeme().equals("random"))))) i++;
        return i < tokens.size() && (tokens.get(i).type() == LBRACE
                || tokens.get(i).type() == OVER
                || (tokens.get(i).type() == IDENT && tokens.get(i).lexeme().equals("over")));
    }

    private boolean looksLikeStaticSelectStatement() {
        int i = current;
        if (i >= tokens.size()) return false;
        if (tokens.get(i).type() == DO) i++;
        if (i < tokens.size()
                && (tokens.get(i).type() == NB || tokens.get(i).type() == TRY)) i++;
        if (i >= tokens.size() || tokens.get(i).type() != SELECT) return false;
        i++;

        if (i < tokens.size()
                && (tokens.get(i).type() == FIRST
                        || (tokens.get(i).type() == IDENT
                                && tokens.get(i).lexeme().equals("first")))) {
            i++;
        } else if (i < tokens.size()
                && tokens.get(i).type() == IDENT
                && (tokens.get(i).lexeme().equals("first")
                        || tokens.get(i).lexeme().equals("fair")
                        || tokens.get(i).lexeme().equals("random"))) {
            i++;
        }
        return i < tokens.size()
                && (tokens.get(i).type() == LBRACE
                        || tokens.get(i).type() == OVER
                        || (tokens.get(i).type() == IDENT
                                && tokens.get(i).lexeme().equals("over")));
    }

    /** A select arm participates in one atomic selection; only the enclosing select sets its wait mode. */
    private void rejectPerArmChannelWaitModifier() {
        if ((check(NB) || check(TRY))
                && (checkNext(READCH) || checkNext(WRITECH))) {
            Token modifier = peek();
            Token operation = tokens.get(current + 1);
            throw error(modifier,
                    "select arm cannot use '" + modifier.lexeme() + " "
                            + operation.lexeme()
                            + "'; put the wait mode on the enclosing select "
                            + "('select', 'nb select', or 'try select') and use "
                            + "plain 'readch' or 'writech' in each arm");
        }
    }

    private Ast.SelectStmt parseStaticSelectStatement() {
        boolean explicitDo = match(DO);
        Ast.WaitMode mode = Ast.WaitMode.BLOCKING;
        if (match(NB)) mode = Ast.WaitMode.NONBLOCKING;
        else if (match(TRY)) {
            if (explicitDo) {
                throw error(previous(),
                        "'do try select' is not supported; use 'try select'");
            }
            mode = Ast.WaitMode.IMMEDIATE;
        }

        consume(SELECT, "expected 'select'");
        return parseStaticSelectBody(mode, explicitDo);
    }

    private Ast.SelectStmt parseStaticSelectBody(Ast.WaitMode mode, boolean explicitDo) {
        Ast.SelectPolicy policy = parseSelectPolicy();
        boolean endDelimited = match(OVER) || matchContextualIdentifier("over");
        if (!endDelimited) {
            consume(LBRACE,
                    "static select requires '{ ... }' or 'select over ... end'; "
                            + "use 'select from cases' for dynamic select");
        }

        List<Ast.SelectArm> arms = new ArrayList<>();
        boolean seenDefault = false;
        while (!(endDelimited ? check(END) : check(RBRACE)) && !check(EOF)) {
            if (matchContextualKeyword("when", "case", "upon", "ready")) {
                if (seenDefault) {
                    throw error(previous(), "select default arm must be last");
                }
                rejectPerArmChannelWaitModifier();
                Ast.ChannelOperation operation;
                Ast.Expr channel;
                Ast.Expr value = null;
                Ast.BindingKind bindingKind = null;
                String bindingName = null;
                Ast.TypeRef bindingType = null;
                boolean mutableReferent = false;

                if (match(READCH) || match(AWAIT)) {
                    Token.Type op = previous().type();
                    operation = op == READCH ? Ast.ChannelOperation.READ : Ast.ChannelOperation.AWAIT;
                    channel = parseExpression();
                    consume(COLON, (op == READCH ? "readch" : "await") + " select arm requires ':'");
                    SelectReadBinding binding = parseSelectReadBinding();
                    bindingKind = binding.kind();
                    bindingName = binding.name();
                    bindingType = binding.type();
                    mutableReferent = binding.mutableReferent();
                } else if (match(WRITECH)) {
                    operation = Ast.ChannelOperation.WRITE;
                    channel = parseExpression();
                    consume(COMMA, "writech select arm requires 'channel, value'");
                    value = parseExpression();
                    consume(COLON, "writech select arm requires ':'");
                    // Typed write arms have no value binding. Arrow is optional
                    // compatibility syntax and cannot alter send admission.
                    // The common arm boundary consumes the arrow exactly once.
                } else {
                    // Legacy binding-first: when const msg = readch(input) -> { ... }
                    if (match(MUT)) {
                        bindingKind = Ast.BindingKind.LET;
                        mutableReferent = true;
                    } else if (isBindingKind(peek().type())) {
                        bindingKind = parseBindingKind();
                        mutableReferent = parseReferentMutability(bindingKind);
                    } else {
                        bindingKind = Ast.BindingKind.CONST;
                    }
                    bindingName = consume(IDENT, "select read case requires binding name").lexeme();
                    consume(EQUAL, "select case binding requires '='");
                    rejectPerArmChannelWaitModifier();
                    consume(READCH, "select case binding requires readch");
                    consume(LPAREN, "binding-first select readch requires '('");
                    channel = parseExpression();
                    consume(RPAREN, "binding-first select readch requires ')'");
                    if (!check(ARROW)) {
                        throw error(peek(), "binding-first select case requires '->'");
                    }
                    operation = Ast.ChannelOperation.READ;
                }

                // Accept the canonical '->' arm boundary while preserving
                // legacy arrowless select arms through the formatter migration.
                // Fat arrows remain reserved for type-level callable signatures.
                if (check(FAT_ARROW)) {
                    throw error(peek(),
                            "select executable arms use the slim arrow '->'; '=>' is not an arm delimiter");
                }
                match(ARROW);
                if (check(ARROW) || check(FAT_ARROW)) {
                    throw error(peek(), "select arm permits exactly one slim arrow '->'");
                }
                if (!check(LBRACE)) {
                    throw error(peek(), "select arm requires a braced body '{ ... }', optionally introduced by '->'; "
                            + "a select with expression arms is a Future<T>: bind it, 'await select' it, "
                            + "or use 'do select' with block arms");
                }
                List<Ast.Stmt> body = parseBlock();
                arms.add(new Ast.SelectArm(
                        operation,
                        channel,
                        value,
                        bindingKind,
                        bindingName,
                        body,
                        mutableReferent,
                        bindingType));
                continue;
            }

            if (match(DEFAULT)) {
                if (seenDefault) {
                    throw error(previous(), "select permits at most one default arm");
                }
                seenDefault = true;
                consume(COLON, "select default arm requires ':'");
                if (check(FAT_ARROW)) {
                    throw error(peek(),
                            "select default arms use the slim arrow '->'; '=>' is not an arm delimiter");
                }
                match(ARROW);
                if (!check(LBRACE)) {
                    throw error(peek(), "select default arm requires a braced body '{ ... }'");
                }
                List<Ast.Stmt> body = parseBlock();
                arms.add(new Ast.SelectArm(
                        Ast.ChannelOperation.DEFAULT,
                        null,
                        null,
                        null,
                        null,
                        body));
                continue;
            }

            throw error(peek(), "expected when/case/upon/ready/default inside select");
        }

        if (endDelimited) {
            consume(END, "expected 'end' after select over");
        } else {
            consume(RBRACE, "expected '}' after select");
        }
        if (arms.isEmpty()) {
            throw error(previous(), "select requires at least one arm");
        }
        return new Ast.SelectStmt(mode, policy, arms, explicitDo);
    }

    private record SelectReadBinding(
            Ast.BindingKind kind, String name, Ast.TypeRef type, boolean mutableReferent) { }

    /**
     * Typed arrow bindings deliberately require a result type; the legacy
     * untyped `const name { ... }` form remains source compatible.
     * This parser never speculatively consumes an event while checking types.
     */
    private SelectReadBinding parseSelectReadBinding() {
        return parseSelectReadBinding(false);
    }

    private SelectReadBinding parseSelectReadBinding(boolean valueArm) {
        if (check(LBRACE) || check(ARROW) || (valueArm && startsGroupedValueArmResult())) {
            // A typed operation can return void; it has no value to bind.
            return new SelectReadBinding(null, null, null, false);
        }
        Ast.BindingKind kind = Ast.BindingKind.CONST;
        boolean mutable = false;
        if (isBindingKind(peek().type())) {
            kind = parseBindingKind();
            mutable = parseReferentMutability(kind);
            if (check(IDENT) && (checkNext(LBRACE) || checkNext(ARROW) || checkNext(FAT_ARROW)
                    || (valueArm && checkNext(LPAREN) && current + 2 < tokens.size()
                        && (tokens.get(current + 2).type() == COLON
                            || tokens.get(current + 2).type() == FAT_ARROW)))) {
                String name = advance().lexeme();
                return new SelectReadBinding(kind, name, null, mutable);
            }
        }
        Ast.TypeRef type = parseTypeRef();
        String name = consume(IDENT, "typed select arm requires a binding name").lexeme();
        if (!check(ARROW) && !(valueArm && startsGroupedValueArmResult())) {
            if (!check(LBRACE)) {
                throw error(peek(), "select arm requires a braced body '{ ... }'");
            }
            throw error(peek(), "typed select arm requires '->' before its body");
        }
        return new SelectReadBinding(kind, name, type, mutable);
    }

    private Ast.SelectPolicy parseSelectPolicy() {
        if (match(FIRST)) return Ast.SelectPolicy.PRIORITY;
        if (check(IDENT) && peek().lexeme().equals("first")) {
            advance();
            return Ast.SelectPolicy.PRIORITY;
        }
        if (check(IDENT) && peek().lexeme().equals("fair")) {
            advance();
            return Ast.SelectPolicy.FAIR;
        }
        if (check(IDENT) && peek().lexeme().equals("random")) {
            advance();
            return Ast.SelectPolicy.RANDOM;
        }
        return Ast.SelectPolicy.FAIR;
    }

    private Ast.Stmt parseDoWhile() {
        List<Ast.Stmt> body = parseBlock();
        consume(WHILE, "expected 'while' after do-while body");
        consume(LPAREN, "post-test do-while requires 'while (<condition>);'");
        if (check(RPAREN)) {
            throw error(peek(), "do-while requires a condition; use 'loop { ... }' for an unconditional loop");
        }
        Ast.Expr condition = parseExpression();
        consume(RPAREN, "expected ')' after do-while condition");
        consume(SEMICOLON, "do-while must end with ';'");
        return new Ast.DoWhileStmt(body, condition);
    }

    private Ast.Stmt parseFor(boolean asyncIteration) {
        // Canonical `for x in iterable do ... done` / `for await x in ...`:
        // an implicit fixed `val` binding, the same loop as `for val x of iterable`.
        if (check(IDENT) && current + 1 < tokens.size()
                && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 1).lexeme().equals("in")) {
            String name = advance().lexeme();
            advance(); // contextual in
            return parseIteratorLoopRest(Ast.BindingKind.VAL, name, asyncIteration, true, false);
        }
        if (looksLikeBorrowingForOf(current) || check(LPAREN) && looksLikeBorrowingForOf(current + 1)) {
            return parseBorrowingForOf(asyncIteration);
        }
        if (!match(LPAREN)) {
            if (looksLikeUnparenthesizedForOf()) {
                if (!isBindingKind(peek().type())) {
                    throw forOfUndeclaredBindingError();
                }
                Ast.BindingKind kind = parseForOfBindingKind();
                boolean mutableReferent = parseReferentMutability(kind);
                if (looksLikeTypedForOfBinding()) {
                    throw typedForOfBindingError();
                }
                if (looksLikeForOfDestructurePattern()) {
                    List<Ast.DestructureBinding> bindings =
                            parseForSequenceBindings(kind, mutableReferent);
                    consume(OF, "iterator destructuring uses 'for [a, b] of iterable'");
                    Ast.Expr iterable = parseExpression();
                    return new Ast.ForOfDestructureStmt(bindings, iterable, asyncIteration, parseLoopBody());
                }
                String name = consume(IDENT, "iterator for-loop requires a binding name").lexeme();
                consume(OF, "iterator for-loop shorthand uses 'for x of iterable'");
                return parseIteratorLoopRest(kind, name, asyncIteration, mutableReferent, false);
            }

            if (asyncIteration) {
                throw error(peek(), "'for await' requires iterator syntax: for await x of asyncIterable");
            }
            if (looksLikeTypedForOfBinding()) {
                throw typedForOfUndeclaredBindingError();
            }

            Ast.Stmt initializer = parseUnparenthesizedForInitializer();
            consume(SEMICOLON, "expected ';' after for initializer");
            Ast.Expr condition = check(SEMICOLON) ? null : parseExpression();
            consume(SEMICOLON, "expected ';' after for condition");
            Ast.Expr update = check(LBRACE) || check(DO) ? null : parseForUpdate();
            return new Ast.ForStmt(initializer, condition, update, parseLoopBody());
        }

        if (isBindingKind(peek().type())) {
            Ast.BindingKind kind = parseBindingKind();
            rejectConstTypeDeclaration(kind);
            boolean mutableReferent = parseReferentMutability(kind);
            if (looksLikeTypedForOfBinding()) {
                requireForOfBindingKind(kind);
                throw typedForOfBindingError();
            }
            if (check(LBRACKET)) {
                requireForOfBindingKind(kind);
                List<Ast.DestructureBinding> bindings =
                        parseForSequenceBindings(kind, mutableReferent);
                consume(OF, "expected 'of' after for-of destructure pattern");
                Ast.Expr iterable = parseExpression();
                consume(RPAREN, "expected ')' after for-of header");
                return new Ast.ForOfDestructureStmt(bindings, iterable, asyncIteration, parseLoopBody());
            }
            if (check(IDENT) && checkNext(OF)) {
                requireForOfBindingKind(kind);
                String name = advance().lexeme();
                consume(OF, "expected 'of' in for-of loop");
                return parseIteratorLoopRest(kind, name, asyncIteration, mutableReferent, true);
            }

            if (asyncIteration) {
                throw error(peek(), "'for await' requires iterator syntax: for await (x of asyncIterable)");
            }
            Ast.TypeRef type = null;
            String name;
            if (check(IDENT) && checkNext(EQUAL)) name = advance().lexeme();
            else {
                type = parseTypeRef();
                name = consume(IDENT, "expected loop initializer binding name").lexeme();
            }
            consume(EQUAL, "for initializer binding requires '='");
            Ast.Expr initializer = parseExpression();
            Ast.BindingStmt init = new Ast.BindingStmt(
                    kind, type, name, initializer, mutableReferent);
            consume(SEMICOLON, "expected ';' after for initializer");
            Ast.Expr condition = check(SEMICOLON) ? null : parseExpression();
            consume(SEMICOLON, "expected ';' after for condition");
            Ast.Expr update = check(RPAREN) ? null : parseForUpdate();
            consume(RPAREN, "expected ')' after for header");
            return new Ast.ForStmt(init, condition, update, parseLoopBody());
        }

        if (looksLikeTypedForOfBinding()) {
            throw typedForOfUndeclaredBindingError();
        }

        if (asyncIteration) {
            if (looksLikeForOfDestructurePattern() || (check(IDENT) && checkNext(OF))) {
                throw forOfUndeclaredBindingError();
            }
            throw error(peek(), "'for await' requires iterator syntax: for await (const x of asyncIterable)");
        }

        if (!explicitLocalUpdateHere() && looksLikeTypedForInitializer()) {
            Ast.TypeRef type = parseTypeRef();
            String name = consume(IDENT, "expected typed loop binding name").lexeme();
            consume(EQUAL, "typed for initializer requires '='");
            Ast.BindingStmt init = new Ast.BindingStmt(
                    Ast.BindingKind.LET,
                    type,
                    name,
                    parseExpression());
            consume(SEMICOLON, "expected ';' after for initializer");
            Ast.Expr condition = check(SEMICOLON) ? null : parseExpression();
            consume(SEMICOLON, "expected ';' after for condition");
            Ast.Expr update = check(RPAREN) ? null : parseForUpdate();
            consume(RPAREN, "expected ')' after for header");
            return new Ast.ForStmt(init, condition, update, parseLoopBody());
        }

        if (looksLikeForOfDestructurePattern()) {
            throw forOfUndeclaredBindingError();
        }

        if (check(IDENT) && checkNext(OF)) {
            throw forOfUndeclaredBindingError();
        }

        Ast.Stmt initializer = null;
        if (!check(SEMICOLON)) initializer = new Ast.ExprStmt(
                explicitLocalUpdateHere() ? parseExplicitLocalUpdate() : parseExpression());
        consume(SEMICOLON, "expected ';' after for initializer");
        Ast.Expr condition = check(SEMICOLON) ? null : parseExpression();
        consume(SEMICOLON, "expected ';' after for condition");
        Ast.Expr update = check(RPAREN) ? null : parseForUpdate();
        consume(RPAREN, "expected ')' after for header");
        return new Ast.ForStmt(initializer, condition, update, parseLoopBody());
    }

    private boolean looksLikeBorrowingForOf(int at) {
        return at + 1 < tokens.size() && tokens.get(at).type() == IDENT && tokens.get(at).lexeme().equals("borrow")
                && tokens.get(at + 1).type() == BANG && adjacent(tokens.get(at), tokens.get(at + 1));
    }

    /**
     * {@code for (borrow! mut p of ps)} and {@code for (borrow! p: T in ps)}: the
     * loop variable says that it borrows each element. That is what a loop over
     * objects does anyway, so this is the loop with `const mut p` or `const p`.
     */
    private Ast.Stmt parseBorrowingForOf(boolean asyncIteration) {
        boolean parenthesized = match(LPAREN);
        advance();
        advance();
        boolean mutable = match(MUT);
        String name = consume(IDENT, "expected the name of the borrowed element").lexeme();
        if (match(COLON)) parseTypeRef();
        if (!(check(IDENT) && peek().lexeme().equals("in") && advance() != null)) {
            consume(OF, "expected 'of' after the borrowed element");
        }
        return parseIteratorLoopRest(Ast.BindingKind.CONST, name, asyncIteration, mutable, parenthesized);
    }

    /** The rest of an iterator loop, from its iterable on. A range there becomes a counting loop. */
    private Ast.Stmt parseIteratorLoopRest(Ast.BindingKind kind, String name, boolean asyncIteration,
            boolean mutableReferent, boolean parenthesized) {
        int start = current, outerStart = loopIterableStart;
        RangeBounds outerRange = loopRange;
        loopIterableStart = start;
        loopRange = null;
        Ast.Expr iterable;
        RangeBounds range;
        try {
            iterable = parseExpression();
            range = loopRange;
        } finally {
            loopIterableStart = outerStart;
            loopRange = outerRange;
        }
        if (range != null && iterable != range.first())
            throw error(tokens.get(start), "a range can only be the whole iterable of a 'for' loop");
        if (range != null && asyncIteration)
            throw error(tokens.get(start), "'for await' cannot iterate over a range; use 'for'");
        if (parenthesized) consume(RPAREN, "expected ')' after for-of header");
        List<Ast.Stmt> body = parseLoopBody();
        return range == null
                ? new Ast.ForOfStmt(kind, name, iterable, asyncIteration, body, mutableReferent)
                : lowerRangeLoop(kind, name, mutableReferent, range, body, start);
    }

    private record RangeBounds(Ast.Expr first, Ast.Expr last, boolean inclusive) { }

    /** Token index where the iterable now being parsed begins; a range is accepted only there. */
    private int loopIterableStart = -1;
    private RangeBounds loopRange;

    /**
     * {@code for x in a..b} as an ordinary counting loop, so every later pass
     * sees only statements it already knows. Each bound is evaluated once, left
     * to right. The next value is computed only when there is one, so a range
     * ending at the largest int does not overflow. The user's body is a block of
     * its own: it gets a fresh binding per pass and may shadow it, and
     * {@code continue} cannot skip the step because the step comes first.
     */
    private Ast.Stmt lowerRangeLoop(Ast.BindingKind kind, String name, boolean mutableReferent,
            RangeBounds range, List<Ast.Stmt> body, int site) {
        Ast.TypeRef integer = Ast.TypeRef.simple("int"), bool = Ast.TypeRef.simple("bool");
        String next = "$range_next_" + site, end = "$range_end_" + site, more = "$range_more_" + site;
        Ast.Expr nextValue = new Ast.NameExpr(next), endValue = new Ast.NameExpr(end);
        Ast.Expr successor = new Ast.BinaryExpr("+", nextValue, new Ast.LiteralExpr(1L));
        // next < end here, so next + 1 cannot overflow in the exclusive form.
        Ast.Expr isLast = new Ast.BinaryExpr("==", range.inclusive() ? nextValue : successor, endValue);
        List<Ast.Stmt> pass = List.of(
                new Ast.BindingStmt(kind, integer, name, nextValue, mutableReferent),
                new Ast.IfStmt(List.of(new Ast.IfBranch(isLast,
                        List.of(new Ast.ExprStmt(new Ast.AssignExpr(new Ast.NameExpr(more), new Ast.LiteralExpr(false)))))),
                        List.of(new Ast.ExprStmt(new Ast.AssignExpr(new Ast.NameExpr(next), successor)))),
                new Ast.BlockStmt(body));
        return new Ast.BlockStmt(List.of(
                new Ast.BindingStmt(Ast.BindingKind.LET, integer, next, range.first()),
                new Ast.BindingStmt(Ast.BindingKind.CONST, integer, end, range.last()),
                new Ast.BindingStmt(Ast.BindingKind.LET, bool, more,
                        new Ast.BinaryExpr(range.inclusive() ? "<=" : "<", nextValue, endValue)),
                new Ast.ForStmt(null, new Ast.NameExpr(more), null, pass)));
    }

    private boolean looksLikeUnparenthesizedForOf() {
        int mark = current;
        try {
            if (isBindingKind(peek().type())) {
                parseBindingKind();
                match(MUT);
                if (looksLikeTypedForOfBinding()) return true;
            }
            if (looksLikeForOfDestructurePattern()) return true;
            return check(IDENT) && checkNext(OF);
        } finally {
            current = mark;
        }
    }

    private boolean looksLikeTypedForOfBinding() {
        int mark = current;
        try {
            parseTypeRef();
            return check(IDENT) && checkNext(OF);
        } catch (IllegalArgumentException ignored) {
            return false;
        } finally {
            current = mark;
        }
    }

    private IllegalArgumentException typedForOfBindingError() {
        return error(peek(),
                "for-of element types are inferred; use 'for const/val/let name of iterable' "
                        + "(optionally 'let mut') and constrain/cast the iterable instead");
    }

    private IllegalArgumentException typedForOfUndeclaredBindingError() {
        int mark = current;
        Token name;
        try {
            parseTypeRef();
            name = consume(IDENT, "expected iterator binding name after type");
        } finally {
            current = mark;
        }
        return error(name,
                "variable used before declared '" + name.lexeme()
                        + "'; for-of bindings require an explicit const/val/let declaration");
    }

    private boolean looksLikeForOfDestructurePattern() {
        if (!check(LBRACKET)) return false;
        int depth = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LBRACKET) depth++;
            else if (type == RBRACKET) {
                depth--;
                if (depth == 0) {
                    return i + 1 < tokens.size() && tokens.get(i + 1).type() == OF;
                }
            }
        }
        return false;
    }

    private Ast.Stmt parseUnparenthesizedForInitializer() {
        if (check(SEMICOLON)) return null;
        if (explicitLocalUpdateHere()) return new Ast.ExprStmt(parseExplicitLocalUpdate());

        if (isBindingKind(peek().type())) {
            Ast.BindingKind kind = parseBindingKind();
            rejectConstTypeDeclaration(kind);
            boolean mutableReferent = parseReferentMutability(kind);
            Ast.TypeRef type = null;
            String name;
            if (check(IDENT) && checkNext(EQUAL)) {
                name = advance().lexeme();
            } else {
                type = parseTypeRef();
                name = consume(IDENT, "expected loop initializer binding name").lexeme();
            }
            consume(EQUAL, "for initializer binding requires '='");
            return new Ast.BindingStmt(
                    kind, type, name, parseExpression(), mutableReferent);
        }

        if (!explicitLocalUpdateHere() && looksLikeTypedForInitializer()) {
            Ast.TypeRef type = parseTypeRef();
            String name = consume(IDENT, "expected typed loop binding name").lexeme();
            consume(EQUAL, "typed for initializer requires '='");
            return new Ast.BindingStmt(Ast.BindingKind.LET, type, name, parseExpression());
        }

        return new Ast.ExprStmt(parseExpression());
    }

    private boolean looksLikeTypedForInitializer() {
        int mark = current;
        try {
            parseTypeRef();
            return check(IDENT) && checkNext(EQUAL);
        } catch (IllegalArgumentException ignored) {
            return false;
        } finally {
            current = mark;
        }
    }

    // Contextual, statement-only preview; calls to set(...) remain legal.
    // Existing assignment checking/lowering still owns write authority.
    private boolean explicitLocalUpdateHere() {
        if (!check(IDENT) || !peek().lexeme().equals("set")) return false;
        if (checkNext(IDENT) || checkNext(BANG)) return true;
        // `set self.field ...`: a field write always names its receiver.
        if (checkNext(SELF) && current + 2 < tokens.size()
                && (tokens.get(current + 2).type() == DOT || tokens.get(current + 2).type() == LT)) return true;
        if (current + 2 >= tokens.size()) return false;
        Token first = tokens.get(current + 1);
        Token second = tokens.get(current + 2);
        return (first.type() == PLUS || first.type() == MINUS)
                && first.type() == second.type() && adjacent(first, second);
    }

    private Ast.Expr parseExplicitLocalUpdate() {
        advance(); // contextual set
        boolean bang = match(BANG);
        boolean wrapped = bang && match(LPAREN);
        String op = null;
        if (matchAdjacentPair(PLUS)) op = "+";
        else if (matchAdjacentPair(MINUS)) op = "-";
        Ast.Expr target = parseExplicitUpdatePlace();
        Ast.Expr value;
        if (op != null) {
            value = new Ast.BinaryExpr(op, copyUpdatePlace(target), new Ast.LiteralExpr(1L));
        } else if (matchAdjacentPair(PLUS)) {
            value = new Ast.BinaryExpr("+", copyUpdatePlace(target), new Ast.LiteralExpr(1L));
        } else if (matchAdjacentPair(MINUS)) {
            value = new Ast.BinaryExpr("-", copyUpdatePlace(target), new Ast.LiteralExpr(1L));
        } else if ((check(PLUS) || check(MINUS) || check(STAR) || check(SLASH))
                && checkNext(EQUAL) && adjacent(peek(), tokens.get(current + 1))) {
            op = advance().lexeme();
            consume(EQUAL, "expected contiguous compound update");
            value = new Ast.BinaryExpr(op, copyUpdatePlace(target), parseExpression());
        } else if (isAdjacentReturnFirstArrow()) {
            if (bang) throw error(peek(), "E_OWNERSHIP: set! does not admit a transfer arrow");
            advance(); // <
            advance(); // -
            Ast.Expr rhs = parseExpression();
            // OwnershipChecker refuses a self-move; the wrapper tells it that an arrow was written.
            boolean takesItself = target instanceof Ast.NameExpr local && rhs instanceof Ast.RuntimeCallExpr taken
                    && taken.operation().equals("take") && taken.arguments().equals(List.of(local));
            value = takesItself ? new Ast.RuntimeCallExpr("$binding_transfer", List.of(rhs)) : arrowValue(rhs);
        } else {
            consume(EQUAL, "expected '=' or explicit update operator");
            if (!bang && target instanceof Ast.NameExpr local) throw error(previous(), oldLocalWrite(local.name()));
            value = parseExpression();
        }
        if (wrapped) consume(RPAREN, "expected ')' after explicit update");
        return new Ast.AssignExpr(target, value);
    }

    // atto-spec decisions/2026-12-31-arrow-borrows.md: a plain place after
    // `<-` is read, not moved. OwnershipChecker decides from its type whether
    // that is a value (number, bool, string) or a loan of an object.
    private static Ast.Expr arrowValue(Ast.Expr value) {
        if (isFreshUpdateValue(value)) return value;
        // An exclusive loan is always written out and means what it does after `=`.
        if (value instanceof Ast.UnaryExpr loan && loan.operator().equals("&mut")) return value;
        // `<- borrow! b` says the same as `<- b`.
        Ast.Expr source = value instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow")
                && loan.arguments().size() == 1 ? loan.arguments().getFirst() : value;
        return new Ast.RuntimeCallExpr("$binding_transfer", List.of(source));
    }

    private static boolean isFreshUpdateValue(Ast.Expr value) {
        return switch (value) {
            case Ast.LiteralExpr literal ->
                    literal.value() instanceof Long || literal.value() instanceof Boolean
                            || literal.value() instanceof Double
                            || literal.value() instanceof String;
            case Ast.ListExpr list -> true;
            case Ast.AwaitExpr awaited -> true;
            case Ast.TaskExpr task -> true;
            case Ast.ObjectExpr object -> true;
            case Ast.TupleExpr tuple -> true;
            case Ast.MapLiteralExpr map -> true;
            case Ast.LambdaExpr lambda -> true;
            // Only operators that compute a new scalar or string. An operator
            // that can yield one of its operands must stay on the copy lane.
            case Ast.BinaryExpr binary -> FRESH_UPDATE_OPERATORS.contains(binary.valueOperator());
            case Ast.UnaryExpr unary -> java.util.Set.of("-", "!", "~").contains(unary.operator());
            // A new object, a call result, a received message and an explicit
            // `take!` already hand over the value, so the ordinary assignment
            // checks own the update. `None` carries no value to hand over.
            // An element read can return the stored object itself, so it stays
            // on the transfer lane, which proves that the value is independent.
            case Ast.NewExpr created -> true;
            case Ast.CallExpr call -> !(call.callee() instanceof Ast.MemberExpr read
                    && ELEMENT_READS.contains(read.member()));
            case Ast.ChannelOpExpr received -> true;
            case Ast.NameExpr name -> name.name().equals("None");
            case Ast.RuntimeCallExpr moved -> moved.operation().equals("take");
            // A value with branches is new when every branch gives a new value.
            case Ast.ConditionalExpr chosen -> isFreshUpdateValue(chosen.whenTrue())
                    && isFreshUpdateValue(chosen.whenFalse());
            case Ast.MatchExpr matched -> matched.arms().stream().allMatch(arm -> isFreshUpdateValue(arm.value()));
            case Ast.TryExpr tried -> tried.results().stream().allMatch(result -> isFreshUpdateValue(result.expression())
                    || result.expression() instanceof Ast.NameExpr name
                            && (bindsLocal(tried.attempt().body(), name.name())
                                    || bindsLocal(tried.attempt().catchBody(), name.name())));
            case Ast.SelectExpr selected -> selected.armValues().stream().allMatch(Parser::isFreshUpdateValue);
            default -> false;
        };
    }

    /** Whether a body of a try value has a local of this name, which ends with the body. */
    private static boolean bindsLocal(List<Ast.Stmt> body, String name) {
        return body.stream().anyMatch(stmt -> stmt instanceof Ast.BindingStmt local && local.name().equals(name)
                || stmt instanceof Ast.IfStmt caught && (bindsLocal(caught.elseBody(), name)
                        || caught.branches().stream().anyMatch(branch -> bindsLocal(branch.body(), name))));
    }

    private static final java.util.Set<String> ELEMENT_READS = java.util.Set.of(
            "get", "get_or", "at", "first", "last", "peek", "value");

    private static final java.util.Set<String> FRESH_UPDATE_OPERATORS = java.util.Set.of(
            "+", "-", "*", "/", "<<<", ">>>", "&", "|", "^^",
            "<", "<=", ">", ">=", "==", "!=", "eq", "neq", "&&", "||");

    // The place of an explicit update: a local (`set x ...`), a field of an
    // explicit receiver (`set self.f ...`, `set obj.f.g ...`). Field writes
    // must name their receiver; a bare `set f` never reaches a field, and the
    // type checker rejects it with a `set self.f` hint when `f` is a field.
    // Only identifiers and `.member` steps are admitted, so the place is
    // side-effect free and may be re-read by `++`, `--` and `op=` forms.
    private Ast.Expr parseExplicitUpdatePlace() {
        Ast.Expr place;
        if (match(SELF)) {
            if (!check(DOT)) {
                throw error(previous(), "E_IMMUTABLE_REBIND: 'self' always names the receiver; explicit update requires a place; write `set self.field <- value`");
            }
            place = new Ast.NameExpr("self");
        } else {
            place = new Ast.NameExpr(
                    consume(IDENT, "explicit update requires a local binding name or a `self.field` place").lexeme());
        }
        while (check(DOT) && checkNext(IDENT)) {
            advance(); // .
            place = new Ast.MemberExpr(place, advance().lexeme());
        }
        if (check(DOT)) throw error(peek(), "explicit update place must be a field name after '.'");
        return place;
    }

    private static Ast.Expr copyUpdatePlace(Ast.Expr place) {
        if (place instanceof Ast.MemberExpr member) {
            return new Ast.MemberExpr(copyUpdatePlace(member.receiver()), member.member());
        }
        return new Ast.NameExpr(((Ast.NameExpr) place).name());
    }

    /**
     * {@code a <- b;} is not an assignment. Without this check it reads as the comparison {@code a < -b},
     * whose result nobody uses, so a forgotten {@code set} would lose the update without an error.
     */
    private void rejectArrowWithoutSet() {
        if (!check(IDENT) && !check(SELF)) return;
        int at = current + 1;
        boolean element = false;
        while (true) {
            Token.Type type = tokens.get(at).type();
            if (type == DOT && tokens.get(at + 1).type() == IDENT) {
                element = false;
                at += 2;
            } else if (type == LBRACKET) {
                int depth = 0;
                do {
                    type = tokens.get(at++).type();
                    if (type == LBRACKET) depth++;
                    else if (type == RBRACKET) depth--;
                    else if (type == EOF) return;
                } while (depth > 0);
                element = true;
            } else {
                break;
            }
        }
        if (tokens.get(at).type() != LT || tokens.get(at + 1).type() != MINUS
                || !adjacent(tokens.get(at), tokens.get(at + 1))) return;
        throw error(tokens.get(at), element
                ? "E_ARROW_NEEDS_SET: an element is replaced with '=', as in 'items[0] = value'"
                : "E_ARROW_NEEDS_SET: write 'set' before the name, as in 'set a <- value', "
                        + "or 'let' to declare a new name");
    }

    /** A variable is written only with the arrow, in statements and in loop steps alike. */
    private static String oldLocalWrite(String name) {
        return "E_ASSIGN_NEEDS_ARROW: a variable is written with 'set' and an arrow, as in 'set "
                + name + " <- value'";
    }

    private Ast.Expr parseForUpdate() {
        rejectArrowWithoutSet();
        if (explicitLocalUpdateHere()) return parseExplicitLocalUpdate();
        int mark = current;
        if (check(IDENT)) {
            String name = advance().lexeme();
            if (matchAdjacentPair(PLUS)) {
                Ast.NameExpr target = new Ast.NameExpr(name);
                return new Ast.AssignExpr(
                        target,
                        new Ast.BinaryExpr("+", new Ast.NameExpr(name), new Ast.LiteralExpr(1L)));
            }
            if (matchAdjacentPair(MINUS)) {
                Ast.NameExpr target = new Ast.NameExpr(name);
                return new Ast.AssignExpr(
                        target,
                        new Ast.BinaryExpr("-", new Ast.NameExpr(name), new Ast.LiteralExpr(1L)));
            }
            current = mark;
        }
        return parseExpression();
    }

    private List<Ast.DestructureBinding> parseForSequenceBindings(
            Ast.BindingKind inheritedKind,
            boolean inheritedMutableReferent) {
        consume(LBRACKET, "expected '[' to start for-of destructure pattern");
        if (check(RBRACKET)) throw error(peek(), "for-of destructure pattern cannot be empty");

        if (inheritedKind == null) {
            throw forOfUndeclaredBindingError();
        }

        List<Ast.DestructureBinding> bindings = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        Ast.BindingKind currentKind = inheritedKind;
        boolean currentMutableReferent = inheritedMutableReferent;
        do {
            if (isBindingKind(peek().type())) {
                currentKind = parseForOfBindingKind();
                currentMutableReferent = parseReferentMutability(currentKind);
            }
            boolean rest = match(ELLIPSIS);
            if (isDiscardToken(peek())) {
                if (rest) throw error(peek(), "rest destructure binding cannot be a discard");
                advance();
                bindings.add(Ast.DestructureBinding.discard());
            } else {
                String name = consume(IDENT, "expected binding name in for-of destructure pattern").lexeme();
                if (!names.add(name)) {
                    throw error(previous(), "duplicate binding '" + name + "' in for-of destructure pattern");
                }
                bindings.add(new Ast.DestructureBinding(
                        currentKind, name, rest, currentMutableReferent));
            }
            if (rest && check(COMMA)) {
                throw error(peek(), "rest destructure binding must be the final binding");
            }
        } while (match(COMMA));

        consume(RBRACKET, "expected ']' after for-of destructure pattern");
        return List.copyOf(bindings);
    }

    private List<Ast.Stmt> parseLoopBody() {
        if (check(LBRACE)) return parseBlock();
        if (!match(DO)) {
            throw error(peek(), "loop body must use '{ ... }' or 'do ... done'");
        }

        List<Ast.Stmt> body = new ArrayList<>();
        while (!check(EOF) && !isBareDoneDelimiter()) {
            body.add(parseStatement());
        }
        consume(DONE, "expected 'done' to close loop body");
        return body;
    }

    private boolean isBareDoneDelimiter() {
        return check(DONE) && !reservedCallableNameFollowedByInvocation(current);
    }

    /**
     * 'type' in a binding's type position is a legal named-alias marker, e.g.
     * 'const type T value = ...'. Only 'const type T = ...' attempts to
     * re-declare a compile-time type as a value binding.
     */
    private void rejectConstTypeDeclaration(Ast.BindingKind kind) {
        if (kind == Ast.BindingKind.CONST && check(TYPE)
                && current + 2 < tokens.size()
                && isIdentifierLikeToken(tokens.get(current + 1).type())
                && tokens.get(current + 2).type() == EQUAL) {
            throw error(peek(), "'const type' is not a declaration: types are immutable; use 'type T = ...;'");
        }
    }

    private boolean looksLikePrimitiveTypeFirstImmutableBinding() {
        if (!check(IDENT) || current + 2 >= tokens.size()) return false;
        String type = peek().lexeme();
        if (!(type.equals("int") || type.equals("bool")
                || type.equals("string") || type.equals("String"))) return false;
        return tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 2).type() == EQUAL;
    }

    private Ast.BindingStmt parsePrimitiveTypeFirstImmutableBinding() {
        Ast.TypeRef type = parseTypeRef();
        String name = consume(IDENT,
                "expected binding name after immutable-default local type").lexeme();
        consume(EQUAL, "immutable-default local binding requires initializer");
        Ast.Expr initializer = parseBareInvocationRoot(false);
        consumeExpressionStatementTerminator(
                initializer, "immutable-default binding should end with ';'");
        return new Ast.BindingStmt(
                Ast.BindingKind.CONST, type, name, initializer, false, null);
    }

    /**
     * Resolve contextual Map.of(...) / Map.of() only in an immediate, explicitly
     * typed binding. This is a syntax-level witness, NOT an inferred runtime
     * dictionary. Aliases, generics and implicit expected types fail closed
     * until independently verified typed-HIR contextual lowering exists.
     */
    private Ast.Expr resolveDirectContextualEmptyMap(
            Ast.TypeRef declaredType, Ast.Expr initializer) {
        boolean untypedEntries = initializer instanceof Ast.MapLiteralExpr map
                && map.mapType() == null;
        if (!(initializer instanceof Ast.ContextualEmptyMapExpr) && !untypedEntries) {
            return initializer;
        }
        // All-scalar-literal entries of one key type and one value type fix the
        // exact Map<K,V> witness without a declared binding type.
        if (declaredType == null && initializer instanceof Ast.MapLiteralExpr literalMap && untypedEntries) {
            Ast.TypeRef uniform = uniformScalarMapType(literalMap.entries());
            if (uniform != null) return new Ast.MapLiteralExpr(uniform, literalMap.entries());
        }
        if (declaredType == null || !declaredType.name().equals("Map")
                || declaredType.inferArguments() || declaredType.arguments().size() != 2) {
            String spelling = untypedEntries ? "Map.of(...)" : "Map.of()";
            throw error(previous(), spelling
                    + " requires a directly declared, fully typed Map<K,V> binding");
        }
        // Never lose the exact key/value witness. TypeChecker and
        // OwnershipChecker still independently validate both domains.
        return initializer instanceof Ast.MapLiteralExpr map
                ? new Ast.MapLiteralExpr(declaredType, map.entries())
                : new Ast.TypedEmptyAggregateExpr(declaredType);
    }

    private Ast.BindingStmt parseBindingStatement() {
        return parseBindingStatement(List.of());
    }

    // Only the intrinsic finite tuple witness (e.g. [int]) is resolved at
    // parse time. A user-declared Tuple alias/class must not gain intrinsic
    // authority. Broader named/generic/return/call contexts need typed HIR.
    // Preserve a real construction AST for every downstream checker/emitter.
    private Ast.Expr parseDirectIntrinsicTupleInitializer(Ast.TypeRef type) {
        // Direct local typed empty Record only. The checker still authenticates
        // the declared nominal/builtin type; do not consult call overloads.
        if (type != null && type.name().equals("Record")
                && type.arguments().isEmpty() && !type.inferArguments()
                && check(LBRACE) && checkNext(RBRACE)
                && current + 2 < tokens.size() && tokens.get(current + 2).type() == SEMICOLON) {
            return parseAnonymousRecord(true);
        }
        int start = current;
        Ast.Expr expression = parseBareInvocationRoot(false);
        if (canonicalAttoSource && type != null && type.isTupleType()
                && type.arguments().size() == 1 && !type.inferArguments()
                && expression instanceof Ast.LiteralExpr
                && current == start + 3
                && tokens.get(start).type() == LPAREN
                && tokens.get(start + 2).type() == RPAREN
                && check(SEMICOLON)) {
            return new Ast.TupleExpr(List.of(expression));
        }
        return expression;
    }

    // Distinguish unambiguous local heads from real annotations without
    // guessing by name, type resolution or rewriting lexer tokens globally.
    private boolean looksLikeLocalConstSigil() {
        if (!check(AT) || current + 1 >= tokens.size()) return false;
        var first = tokens.get(current + 1).type();
        if (first == MUT) return true;
        if (first != IDENT || current + 2 >= tokens.size()) return false;
        var second = tokens.get(current + 2).type();
        if (second == EQUAL || second == COLON || second == AS) return true;
        return second == IDENT && current + 3 < tokens.size()
                && tokens.get(current + 3).type() == EQUAL;
    }

    private Ast.BindingStmt parseBindingStatement(List<Ast.Annotation> annotations) {
        return parseBindingStatement(annotations, parseBindingKind(), null);
    }

    private Ast.BindingStmt parseBindingStatement(List<Ast.Annotation> annotations,
                                                   Ast.BindingKind kind, Ast.TypeRef prefixType) {
        rejectConstTypeDeclaration(kind);
        boolean mutableReferent = parseReferentMutability(kind);
        // Ordinary local const mut is exactly val; normalize before any
        // initializer admission, so the checker cannot apply const-only rules.
        if (kind == Ast.BindingKind.CONST && mutableReferent) {
            kind = Ast.BindingKind.VAL;
        }
        Ast.TypeRef type = prefixType;
        String name;
        // `fnc(` starts a function type; the shorthand is `const fnc name = ...`.
        boolean functionShorthand = prefixType == null && !checkNext(LPAREN) && match(FNC);
        if (functionShorthand && (kind != Ast.BindingKind.CONST || mutableReferent)) {
            throw error(previous(), "lambda binding shorthand requires 'const fnc'");
        }
        if (prefixType != null) {
            name = consume(IDENT, "expected binding name after typed const sigil").lexeme();
        } else if (functionShorthand) {
            name = consume(IDENT, "expected function binding name").lexeme();
        } else if (check(IDENT) && checkNext(COLON_ASSIGN)) {
            // `const y := 5;` is exactly `const y = y := 5;`.
            name = peek().lexeme();
            Ast.Expr pair = parsePair();
            consume(SEMICOLON, "expected ';' after the value of a pair");
            return new Ast.BindingStmt(kind, null, name, pair, mutableReferent);
        } else if (check(IDENT) && nameIsFollowedByIoDeclarationRead()) {
            name = advance().lexeme(); // `val name << source;`
        } else if (looksLikeNamedCallableBindingSignature()) {
            name = advance().lexeme();
            type = parseNamedCallableBindingSignature();
        } else if (check(IDENT) && (checkNext(COLON) || checkNext(AS))) {
            name = advance().lexeme();
            advance(); // name-first ':' or 'as' type annotation; not an expression cast
            type = parseEnclosedTypeRef();
        } else if (check(IDENT) && (checkNext(EQUAL)
                || (current + 2 < tokens.size() && tokens.get(current + 1).type() == LT
                    && tokens.get(current + 2).type() == MINUS
                    && adjacent(tokens.get(current + 1), tokens.get(current + 2))))) {
            name = advance().lexeme();
        } else {
            type = parseEnclosedTypeRef();
            name = consume(IDENT, "expected binding name").lexeme();
        }
        if (!annotations.isEmpty()) {
            if (type == null) {
                throw error(previous(), "type metadata annotations require an explicit declared type");
            }
            type = applyTypeMetadataAnnotations(type, annotations, true);
        }
        if (!functionShorthand && checkIoDeclarationRead()) {
            // Declaration-first read: exactly `val name = readch source;`.
            if (kind == Ast.BindingKind.CONST) throw constChannelRead(peek());
            advance();
            advance(); // <<
            Ast.Expr read = Ast.IoShorthand.read(parseExpression());
            consumeExpressionStatementTerminator(read, "channel read should end with ';'");
            return new Ast.BindingStmt(kind, type, name, read, mutableReferent);
        }
        boolean transfer = isAdjacentReturnFirstArrow();
        if (transfer) {
            if (kind != Ast.BindingKind.LET || functionShorthand) {
                throw error(peek(), "E_OWNERSHIP: transfer arrow is restricted to let");
            }
            advance(); // <
            advance(); // -
        } else {
            consume(EQUAL, "binding requires initializer");
        }
        String inferredTypeName = null;
        Ast.Expr initializer;
        if (!transfer && isContextualIdentifier("infer") && checkNext(LT)) {
            advance(); // contextual 'infer'
            consume(LT, "expected '<' after infer");
            inferredTypeName = consume(IDENT, "expected inferred type name in infer<T>").lexeme();
            consume(GT, "expected '>' after inferred type name");
            if (kind != Ast.BindingKind.CONST || mutableReferent) {
                throw error(previous(), "infer<T> requires an immutable const binding");
            }
            if (type == null || !type.name().equals(inferredTypeName)
                    || !type.arguments().isEmpty() || type.inferArguments()) {
                throw error(previous(), "binding type must match infer<T> exactly");
            }
            if (match(STRUCT)) {
                initializer = parseObjectLiteral(Ast.ObjectKind.INFERRED_STRUCT, List.of());
            } else if (matchContextualIdentifier("record")) {
                // Explicit alias capture remains available for structural records.
                initializer = parseObjectLiteral(Ast.ObjectKind.INFERRED_RECORD, List.of());
            } else if (matchContextualKeyword("tuple")) {
                consume(LPAREN, "expected '(' after infer<T> tuple");
                List<Ast.Expr> items = parseArgumentsUntil(RPAREN);
                consume(RPAREN, "expected ')' after inferred tuple");
                if (items.isEmpty()) {
                    throw error(previous(), "infer<T> tuple requires at least one element");
                }
                initializer = new Ast.TupleExpr(items);
            } else {
                throw error(peek(), "infer<T> requires a struct {...}, record {...}, or tuple (...) literal");
            }
        } else {
            initializer = !transfer && (startsListBang() || startsStdComp(BANG))
                    ? parseComprehensionExpr() : parseDirectIntrinsicTupleInitializer(type);
        }
        if (functionShorthand && !(initializer instanceof Ast.LambdaExpr)) {
            throw error(previous(), "'const fnc' requires a lambda initializer");
        }
        // Local raw Future spelling is a type-inference witness only for
        // compiler-proven select profiles. Normalize before the independent
        // type and ownership passes; never introduce an erased Future type.
        if (Ast.TypeRef.simple("Future").equals(type)
                && initializer instanceof Ast.TaskExpr task) {
            if (task.typedDefaultSelectI64()) {
                type = new Ast.TypeRef("Future", List.of(Ast.TypeRef.simple("int")), false);
            } else if (task.typedCountedSelectI64()) {
                type = new Ast.TypeRef("Future", List.of(
                        new Ast.TypeRef("Array", List.of(Ast.TypeRef.simple("int")), false)), false);
            }
        }
        if (transfer) initializer = arrowValue(initializer);
        initializer = resolveDirectContextualEmptyMap(type, initializer);
        // A fixed local with an explicit shared loan initializer names the
        // referent type, not a new owner. Both contextual bang and legacy rt
        // borrow lower to the same RuntimeCallExpr. Normalize before either
        // type or ownership admission; retain the declared nominal target
        // so a wrong referent annotation still fails type checking.
        // VAL's legacy referent flag can be true even without an explicit mut.
        // Preserve that flag exactly as in the explicitly typed shared-loan
        // form; the borrowed type, not that flag, governs write authority.
        // Fixed readonly const is also a referent annotation, never a new owner.
        // Rebindable locals, mutable const, mutable loans and inferred aliases
        // are outside this narrow migration slice.
        if ((kind == Ast.BindingKind.VAL
                || (kind == Ast.BindingKind.CONST && !mutableReferent))
                && inferredTypeName == null && type != null && !type.isBorrow()
                && initializer instanceof Ast.RuntimeCallExpr loan
                && loan.operation().equals("borrow") && loan.arguments().size() == 1) {
            type = Ast.TypeRef.borrowed(type, false);
        }
        consumeExpressionStatementTerminator(initializer, "binding should end with ';'");
        return new Ast.BindingStmt(kind, type, name, initializer, mutableReferent, inferredTypeName);
    }

    private Ast.TypeRef applyTypeMetadataAnnotations(
            Ast.TypeRef type,
            List<Ast.Annotation> annotations,
            boolean rejectUnknown) {
        java.util.LinkedHashMap<String, Ast.TypeRef> additions = new java.util.LinkedHashMap<>();
        for (Ast.Annotation annotation : annotations) {
            String annotationName = annotation.name();
            if (annotationName.equals("NamedParams")) {
                if (annotation.arguments().isEmpty()) {
                    throw error(previous(), "@NamedParams requires at least one name=value entry");
                }
                for (Ast.TypeRef argument : annotation.arguments()) {
                    if (!argument.isNamedParameter()) {
                        throw error(previous(), "@NamedParams arguments must use name=value syntax");
                    }
                    putMetadataAnnotation(additions, argument.namedParameterName(), argument.namedParameterValue());
                }
                continue;
            }

            String parameterName = switch (annotationName) {
                case "GrowthPolicy" -> "growth_policy";
                case "Allocator" -> "allocator";
                case "Align" -> "align";
                case "InlineCapacity" -> "inline_capacity";
                case "MaxCapacity" -> "max_capacity";
                case "Storage" -> "storage";
                case "Rank" -> "rank";
                default -> null;
            };
            if (parameterName == null) {
                if (rejectUnknown) {
                    throw error(previous(), "unsupported local annotation @" + annotationName
                            + "; local annotations must map to named type parameters");
                }
                continue;
            }
            if (annotation.arguments().size() != 1 || annotation.arguments().getFirst().isNamedParameter()) {
                throw error(previous(), "@" + annotationName + " requires exactly one positional compile-time value");
            }
            putMetadataAnnotation(additions, parameterName, annotation.arguments().getFirst());
        }
        if (additions.isEmpty()) return type;

        List<Ast.TypeRef> positional = new ArrayList<>();
        java.util.TreeMap<String, Ast.TypeRef> named = new java.util.TreeMap<>();
        List<Ast.TypeRef> shapes = new ArrayList<>();
        for (Ast.TypeRef argument : type.arguments()) {
            if (argument.isNamedParameter()) {
                String key = argument.namedParameterName();
                named.put(key, argument);
            } else if (argument.isSequenceShape()) shapes.add(argument);
            else positional.add(argument);
        }
        for (java.util.Map.Entry<String, Ast.TypeRef> entry : additions.entrySet()) {
            if (named.containsKey(entry.getKey())) {
                throw error(previous(), "named type parameter '" + entry.getKey()
                        + "' is specified both inline and by annotation");
            }
            named.put(entry.getKey(), Ast.TypeRef.namedParameter(entry.getKey(), entry.getValue()));
        }
        positional.addAll(named.values());
        positional.addAll(shapes);
        return new Ast.TypeRef(type.name(), positional, type.inferArguments());
    }

    private void putMetadataAnnotation(
            java.util.Map<String, Ast.TypeRef> values,
            String name,
            Ast.TypeRef value) {
        if (values.putIfAbsent(name, value) != null) {
            throw error(previous(), "duplicate named type parameter '" + name + "' in annotations");
        }
    }

    /**
     * Syntax inspection only, with an EOF check. Deliberately does not produce
     * a Program or grant type, ownership, or guest execution admission.
     */
    public static Ast.LocalPatternGroup parseStrictLocalCaptureHeader(String header) {
        Parser parser = new Parser(new Lexer(header).scan(), AttoCallableVersion.V2);
        Ast.LocalPatternGroup group = parser.parseLocalCaptureHeader();
        parser.consume(EOF, "expected end of capture header");
        return group;
    }

    private static Token.Type localPatternClose(Token.Type open) {
        return switch (open) {
            case LPAREN -> RPAREN;
            case LBRACE -> RBRACE;
            case LBRACKET -> RBRACKET;
            default -> null;
        };
    }

    private boolean looksLikeLocalCaptureHeader() {
        int start = current;
        boolean prefixed = isBindingKind(tokens.get(start).type());
        if (prefixed) {
            start++;
            if (start < tokens.size() && tokens.get(start).type() == MUT) start++;
        }
        if (start >= tokens.size() || localPatternClose(tokens.get(start).type()) == null) return false;
        // Bare patterns require an explicit first binding kind. This prevents
        // ordinary cast/as expressions and blocks from being reclassified.
        if (!prefixed && (start + 1 >= tokens.size()
                || !isBindingKind(tokens.get(start + 1).type()))) return false;
        java.util.ArrayDeque<Token.Type> closes = new java.util.ArrayDeque<>();
        for (int i = start; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            Token.Type close = localPatternClose(type);
            if (close != null) closes.push(close);
            else if (type == RPAREN || type == RBRACE || type == RBRACKET) {
                if (closes.isEmpty() || closes.pop() != type) return false;
                if (closes.isEmpty()) return i + 1 < tokens.size() && tokens.get(i + 1).type() == AS;
            } else if (type == SEMICOLON || type == EOF) return false;
        }
        return false;
    }

    private Ast.LocalBindingPolicy localPatternPolicy(Ast.LocalBindingPolicy inherited) {
        if (isBindingKind(peek().type())) {
            Ast.BindingKind kind = parseBindingKind();
            return new Ast.LocalBindingPolicy(kind, parseReferentMutability(kind));
        }
        if (match(MUT)) {
            if (inherited == null || inherited.mutableReferent())
                throw error(previous(), "E_DESTRUCTURE_POLICY: missing inherited kind or duplicate mut");
            return new Ast.LocalBindingPolicy(inherited.kind(), true);
        }
        return inherited;
    }

    private Ast.LocalPatternGroup parseLocalCaptureHeader() {
        Ast.LocalBindingPolicy inherited = localPatternPolicy(null);
        Ast.LocalPatternGroup group = parseLocalPatternGroup(inherited,
                new java.util.HashSet<>(), new int[]{0}, 0);
        if (group.capture() == null)
            throw error(peek(), "E_DESTRUCTURE_CAPTURE: root capture required in this profile slice");
        return group;
    }

    private void reserveLocalPatternName(String name, java.util.Set<String> names) {
        if (name.equals("_") || !names.add(name))
            throw error(previous(), "E_DESTRUCTURE_DUPLICATE: invalid or duplicate binding " + name);
    }

    private Ast.LocalPatternGroup parseLocalPatternGroup(Ast.LocalBindingPolicy inherited,
            java.util.Set<String> names, int[] budget, int depth) {
        if (depth >= 64 || ++budget[0] > 4096)
            throw error(peek(), "E_DESTRUCTURE_LIMIT: pattern exceeds depth or node budget");
        Token open = advance();
        Token.Type close = localPatternClose(open.type());
        if (close == null) throw error(open, "expected aggregate pattern delimiter");
        Ast.LocalPatternKind kind = switch (open.type()) {
            case LPAREN -> Ast.LocalPatternKind.TUPLE;
            case LBRACE -> Ast.LocalPatternKind.RECORD;
            case LBRACKET -> Ast.LocalPatternKind.ARRAY;
            default -> throw error(open, "expected aggregate pattern");
        };
        List<Ast.LocalPattern> items = new ArrayList<>();
        while (!check(close)) {
            Ast.LocalBindingPolicy policy = localPatternPolicy(inherited);
            if (localPatternClose(peek().type()) != null) {
                if (kind == Ast.LocalPatternKind.RECORD)
                    throw error(peek(), "E_DESTRUCTURE_FIELD: nested Record member requires explicit field selector");
                items.add(parseLocalPatternGroup(policy, names, budget, depth + 1));
            } else {
                if (++budget[0] > 4096)
                    throw error(peek(), "E_DESTRUCTURE_LIMIT: pattern exceeds node budget");
                if (check(ELLIPSIS) || check(RT) || (check(IDENT) && checkNext(BANG)))
                    throw error(peek(), "E_DESTRUCTURE_POLICY_UNSUPPORTED: rest and ownership-token placement require checked profile");
                String name = consume(IDENT, "expected local pattern leaf").lexeme();
                boolean discard = name.equals("_");
                if (discard && kind == Ast.LocalPatternKind.RECORD)
                    throw error(previous(), "E_DESTRUCTURE_FIELD: Record discard requires explicit selector");
                if (!discard) {
                    if (policy == null)
                        throw error(previous(), "E_DESTRUCTURE_POLICY: leaf needs explicit or inherited binding kind");
                    reserveLocalPatternName(name, names);
                }
                items.add(new Ast.LocalPatternLeaf(name, policy, discard));
            }
            if (!match(COMMA)) break;
        }
        consume(close, "expected matching aggregate pattern delimiter");
        Ast.LocalPatternCapture capture = null;
        if (match(AS)) {
            Ast.LocalBindingPolicy policy = localPatternPolicy(inherited);
            if (policy == null) policy = new Ast.LocalBindingPolicy(Ast.BindingKind.CONST, false);
            Ast.LocalPatternKind target = kind;
            if (check(IDENT) && checkNext(IDENT)) {
                target = switch (peek().lexeme()) {
                    case "Tuple" -> Ast.LocalPatternKind.TUPLE;
                    case "Record" -> Ast.LocalPatternKind.RECORD;
                    case "Array" -> Ast.LocalPatternKind.ARRAY;
                    default -> throw error(peek(), "E_DESTRUCTURE_CAPTURE: expected canonical aggregate type");
                };
                advance();
            }
            String name = consume(IDENT, "expected capture binding name").lexeme();
            reserveLocalPatternName(name, names);
            capture = new Ast.LocalPatternCapture(name, target, policy);
        }
        if (items.isEmpty() && capture == null)
            throw error(peek(), "E_DESTRUCTURE_CAPTURE: empty pattern requires capture");
        return new Ast.LocalPatternGroup(kind, items, capture);
    }

    private Ast.DestructureStmt parseDestructure(
            Ast.DestructureKind kind,
            Ast.BindingKind inheritedKind,
            boolean inheritedMutableReferent) {
        Token.Type close;
        if (kind == Ast.DestructureKind.SEQUENCE) {
            if (match(LPAREN)) close = RPAREN;
            else {
                consume(LBRACKET, "expected '['");
                close = RBRACKET;
            }
        } else {
            consume(LBRACE, "expected '{'");
            close = RBRACE;
        }

        if (check(close)) throw error(peek(), "destructure pattern cannot be empty");

        List<Ast.DestructureBinding> bindings = new ArrayList<>();
        Ast.BindingKind currentKind = inheritedKind;
        boolean currentMutableReferent = inheritedMutableReferent;
        java.util.Set<String> declaredNames = new java.util.HashSet<>();
        do {
            if (canonicalAttoSource) {
                // The outer policy is a default, not a rolling state.
                currentKind = inheritedKind;
                currentMutableReferent = inheritedMutableReferent;
            }
            if (isBindingKind(peek().type())) {
                currentKind = parseBindingKind();
                currentMutableReferent = parseReferentMutability(currentKind);
            } else if (canonicalAttoSource && match(MUT)) {
                if (currentKind == null)
                    throw error(previous(), "E_DESTRUCTURE_POLICY: mut requires inherited binding kind");
                if (currentMutableReferent)
                    throw error(previous(), "E_DESTRUCTURE_POLICY: duplicate mut");
                currentMutableReferent = true;
            }
            boolean rest = match(ELLIPSIS);

            if (isDiscardToken(peek())) {
                if (rest) throw error(peek(), "rest destructure binding cannot be a discard");
                if (kind == Ast.DestructureKind.OBJECT) {
                    throw error(peek(), "bare '_' discard is only valid in sequence destructuring");
                }
                advance();
                bindings.add(Ast.DestructureBinding.discard());
                continue;
            }

            if (currentKind == null) {
                throw error(peek(), "destructure binding kind must be declared before the first binding");
            }
            String name = consume(IDENT, "expected binding name in destructure").lexeme();
            if (canonicalAttoSource && !declaredNames.add(name))
                throw error(previous(), "E_DESTRUCTURE_DUPLICATE: duplicate binding " + name);
            bindings.add(new Ast.DestructureBinding(
                    currentKind, name, rest, currentMutableReferent));
            if (rest && check(COMMA)) {
                throw error(peek(), "rest destructure binding must be the final binding");
            }
        } while (match(COMMA) && !check(close)); // `(x,)` is the singleton pattern

        consume(close, kind == Ast.DestructureKind.SEQUENCE ? "expected ']'" : "expected '}'");
        if (canonicalAttoSource && check(AS))
            throw error(peek(), "E_DESTRUCTURE_CAPTURE_UNSUPPORTED: aggregate capture requires checked path ownership and lowering");
        consume(EQUAL, "expected '=' after destructure pattern");
        Ast.Expr initializer = parseExpression();
        consumeExpressionStatementTerminator(initializer, "destructure should end with ';'");
        return new Ast.DestructureStmt(kind, bindings, initializer);
    }

    private boolean looksLikeDestructure() {
        if (current + 1 >= tokens.size()) return false;
        Token first = tokens.get(current + 1);
        return isBindingKind(first.type()) || isDiscardToken(first);
    }

    private boolean looksLikePrefixedDestructure() {
        int openIndex = current + 1;
        if (openIndex < tokens.size() && tokens.get(openIndex).type() == MUT) openIndex++;
        if (openIndex + 1 >= tokens.size()) return false;
        Token.Type open = tokens.get(openIndex).type();
        Token.Type close;
        if (open == LBRACKET) close = RBRACKET;
        else if (open == LBRACE) close = RBRACE;
        else if (open == LPAREN) close = RPAREN;
        else return false;

        int depth = 0;
        for (int i = openIndex; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == open) depth++;
            else if (type == close) {
                depth--;
                if (depth == 0) {
                    return i + 1 < tokens.size() && (tokens.get(i + 1).type() == EQUAL
                            || canonicalAttoSource && tokens.get(i + 1).type() == AS);
                }
            }
        }
        return false;
    }

    private boolean isDiscardToken(Token token) {
        return token.type() == IDENT && token.lexeme().equals("_");
    }


    /**
     * AttoLang guard inverts a boolean precondition and runs its mandatory
     * terminal failure block (return, break or continue). Both
     * `guard cond { ... }` and `guard cond else ... end` lower through the
     * same checked IfStmt with the same termination proof. The positive path
     * stays in the current scope; ownership/effects, condition-once
     * evaluation and cleanup must not depend on the spelling.
     *
     * Keep Option payload refinement closed until the type checker has
     * ownership-aware, stable payload projections.
     */
    private Ast.Stmt parseGuard() {
        if (check(LBRACE) || check(ELSE)) {
            throw error(peek(), "guard requires a boolean condition");
        }
        // Presence narrowing is a separate ownership-checked language slice.
        // Stop at either failure delimiter so the body cannot be mistaken
        // for a condition's `is Some` refinement.
        for (int at = current; at + 1 < tokens.size()
                && tokens.get(at).type() != LBRACE
                && tokens.get(at).type() != ELSE; at++) {
            if (tokens.get(at).type() == IS
                    && tokens.get(at + 1).lexeme().equals("Some")) {
                throw error(tokens.get(at), "guard is Some requires ownership-checked Option narrowing");
            }
        }
        Ast.Expr condition = parseCondition();
        List<Ast.Stmt> failureBody;
        if (check(LBRACE)) {
            failureBody = parseBlock();
            // A following ELSE can belong to an enclosing keyword-delimited
            // if. Only an immediately braced guard-else is unambiguously
            // illegal; the surrounding parser owns an outer else/fi.
            if (check(ELSE) && checkNext(LBRACE)) {
                throw error(peek(), "guard cannot mix braced and keyword failure blocks");
            }
        } else if (match(ELSE)) {
            // The keyword spelling owns the same lexical type scope as the
            // braced spelling. Do not leak declarations from its terminal
            // failure arm into the successful continuation.
            localTypeScopes.push(new java.util.HashSet<>());
            try {
                failureBody = parseUntil(END);
                consume(END, "expected 'end' to close keyword guard");
            } finally {
                localTypeScopes.pop();
            }
        } else {
            throw error(peek(), "guard requires '{ ... }' or 'else ... end' failure block");
        }
        if (!guardFailureTerminates(failureBody)) {
            throw error(previous(), "guard failure block must exit with return, break or continue");
        }
        return new Ast.IfStmt(
                List.of(new Ast.IfBranch(new Ast.UnaryExpr("!", condition), failureBody)),
                List.of());
    }

    private boolean guardFailureTerminates(List<Ast.Stmt> body) {
        if (body.isEmpty()) return false;
        Ast.Stmt last = body.getLast();
        if (last instanceof Ast.ReturnStmt || last instanceof Ast.BreakStmt
                || last instanceof Ast.ContinueStmt) return true;
        if (last instanceof Ast.BlockStmt block) return guardFailureTerminates(block.body());
        if (last instanceof Ast.IfStmt branch) {
            if (branch.elseBody().isEmpty() || !guardFailureTerminates(branch.elseBody()))
                return false;
            for (Ast.IfBranch arm : branch.branches()) {
                if (!guardFailureTerminates(arm.body())) return false;
            }
            return true;
        }
        return false;
    }

    private Ast.Stmt parseIf(Token.Type introducer, boolean explicitImperative) {
        List<Ast.IfBranch> branches = new ArrayList<>();
        List<Ast.BindingStmt> bindings = new ArrayList<>();
        // Inverting a refutable pattern does not establish its captures in the
        // then arm. Do not admit implicit narrowing without a scope proof.
        if (introducer != IF && (check(LET) || (check(LPAREN) && checkNext(LET)))) {
            throw error(peek(), "ifnot/unless do not support pattern bindings; use if");
        }
        ConditionHead head = parseConditionHead(false);
        if (introducer != IF && head.binding() != null) {
            throw error(previous(), "ifnot/unless do not support condition bindings; use if");
        }
        bindings.add(head.binding());
        Ast.Expr condition = introducer == IF
                ? head.predicate() : new Ast.UnaryExpr("!", head.predicate());

        // Canonical braces are self-delimiting. Prefix do-if owns a
        // keyword-delimited statement chain, never a braced spelling.
        if (check(LBRACE)) {
            if (explicitImperative) {
                throw error(peek(), "prefix 'do if' requires 'then', not a brace");
            }
            branches.add(new Ast.IfBranch(condition, parseConditionalBraceBody()));
            // In "if a then if b { } else c fi" the else belongs to the outer if.
            while ((!insideKeywordArm || armContinuesWithBrace()) && matchConditionalBranch()) {
                head = parseConditionHead(false);
                bindings.add(head.binding());
                condition = head.predicate();
                branches.add(new Ast.IfBranch(condition, parseConditionalBraceBody()));
            }

            List<Ast.Stmt> elseBody = List.of();
            if (check(ELSE) && (!insideKeywordArm || checkNext(LBRACE))) {
                advance();
                elseBody = parseConditionalBraceBody();
            }
            if (!canonicalAttoSource) skipRedundantFi();
            return lowerConditionBindings(branches, bindings, elseBody);
        }

        if (canonicalAttoSource && !explicitImperative && !check(DO)) {
            consume(THEN, "bare keyword if requires 'do' for statements or 'then' for values");
            if (check(RETURN) || check(CARET)) {
                Ast.Expr value = parseConditionalValueArm();
                if (match(FI)) {
                    return lowerConditionBindings(
                            List.of(new Ast.IfBranch(condition, List.of(new Ast.ExprStmt(value)))),
                            bindings, List.of());
                }
                if (head.binding() != null) {
                    throw error(peek(), "functional if requires an unbound condition");
                }
                return new Ast.ExprStmt(parseValueIfElse(condition, value));
            }
            return parseActionIf(condition, head.binding());
        }

        // Canonical keyword-delimited form:
        //   if condition do
        //   elif condition do
        //   else
        //   fi
        //
        // Compatibility forms remain accepted while source migrates:
        // - 'if ... do' / 'elif ... do' are canonical imperative spellings.
        // - 'elseif' aliases canonical 'elif'.
        // - 'else if ... then' is accepted as a single-fi branch alias.
        match(SEMICOLON);
        boolean suffixDo = check(DO);
        consumeConditionalThen(introducer == IF ? "if" : introducer == IFNOT ? "ifnot" : "unless", explicitImperative);
        List<Ast.Stmt> body = parseUntil(ELSEIF, ELSE, FI);
        branches.add(new Ast.IfBranch(condition, body));

        while (matchConditionalBranch()) {
            head = parseConditionHead(false);
            bindings.add(head.binding());
            condition = head.predicate();
            match(SEMICOLON);
            consumeConditionalThen("elif", explicitImperative);
            body = parseUntil(ELSEIF, ELSE, FI);
            branches.add(new Ast.IfBranch(condition, body));
        }

        List<Ast.Stmt> elseBody = List.of();
        if (match(ELSE)) {
            // Preserve a nested prefix "do if ... then" after a bare else.
            if (suffixDo && check(DO) && previous().line() == peek().line()
                    && !(peek().line() == tokens.get(current + 1).line() && doStartsNextStatement())) advance();
            elseBody = parseUntil(FI);
        }
        consume(FI, "expected 'fi' to close if");
        return lowerConditionBindings(branches, bindings, elseBody);
    }

    private Ast.Stmt parseActionIf(Ast.Expr condition, Ast.BindingStmt binding) {
        List<Ast.IfBranch> branches = new ArrayList<>();
        List<Ast.BindingStmt> bindings = new ArrayList<>();
        branches.add(new Ast.IfBranch(condition, parseConditionalActions()));
        bindings.add(binding);
        while (matchConditionalBranch()) {
            ConditionHead head = parseConditionHead(false);
            consume(THEN, "expected 'then' after elif condition");
            branches.add(new Ast.IfBranch(head.predicate(), parseConditionalActions()));
            bindings.add(head.binding());
        }
        List<Ast.Stmt> otherwise = match(ELSE) ? parseConditionalActions() : List.of();
        consume(FI, "expected 'fi' to close imperative if");
        return lowerConditionBindings(branches, bindings, otherwise);
    }

    private List<Ast.Stmt> parseConditionalActions() {
        List<Ast.Stmt> body = new ArrayList<>();
        do {
            consume(DO, "bare imperative if arms require 'do action'; use 'do if' for unmarked statement arms");
            Ast.Expr action = parseExpression();
            consumeExpressionStatementTerminator(action, "conditional action should end with ';'");
            body.add(new Ast.ExprStmt(action));
        } while (check(DO));
        return body;
    }

    /** Braces delimit a branch on their own; they never end in "fi" (atto-spec chapter 27). */
    private List<Ast.Stmt> parseConditionalBraceBody() {
        if (canonicalAttoSource) return parseBlock();
        consume(LBRACE, "expected '{' before conditional branch");
        List<Ast.Stmt> body = parseUntil(RBRACE, FI);
        consume(RBRACE, "expected '}': a branch that opens with '{' closes with '}', not 'fi'");
        return body;
    }

    /** Whether the next "elif" or "else if" arm, if there is one, also has a braced body. */
    private boolean armContinuesWithBrace() {
        if (!check(ELSEIF) && !check(ELSE)) return false;
        int depth = 0;
        for (int i = current + 1; i < tokens.size(); i++) {
            switch (tokens.get(i).type()) {
                case LPAREN, LBRACKET -> depth++;
                case RPAREN, RBRACKET -> depth--;
                case LBRACE -> { if (depth == 0) return true; }
                case THEN, DO, FI, SEMICOLON, RBRACE, EOF -> { if (depth <= 0) return false; }
                default -> { }
            }
        }
        return false;
    }

    /** Whether the "do" here begins a statement of its own, such as "do if" or "do match". */
    private boolean doStartsNextStatement() {
        Token next = tokens.get(current + 1);
        return switch (next.type()) {
            case IF, IFNOT, UNLESS -> true;
            case MATCH, SWITCH, AWAIT, READCH, WRITECH, NB -> !canonicalAttoSource;
            case IDENT -> !canonicalAttoSource && (next.lexeme().equals("task")
                    || next.lexeme().equals("sync") || next.lexeme().equals("select"));
            default -> !canonicalAttoSource && next.lexeme().equals("select");
        };
    }

    /** Accepts the old spelling "} fi" with a warning, unless an outer "then" or "do" owns the fi. */
    private void skipRedundantFi() {
        if (!check(FI) || (insideKeywordArm && !checkNext(FI))) return;
        Token redundant = advance();
        warnings.add(new SyntaxWarning(redundant.line(), redundant.column(),
                "redundant 'fi' after '}'; braces already end the if"));
    }

    private void consumeConditionalThen(String branch, boolean prefixDo) {
        if (canonicalAttoSource) {
            consume(prefixDo ? THEN : DO, "expected '" + (prefixDo ? "then" : "do")
                    + "' after " + branch + " condition");
            return;
        }
        // Retain historical migration admission outside canonical source.
        if (match(DO, THEN)) return;
        throw error(peek(), "expected 'do' or 'then' after " + branch + " condition");
    }

    private boolean matchConditionalBranch() {
        if (match(ELSEIF)) return true; // Lexer maps both 'elif' and legacy 'elseif' here.
        // "else if" is a branch alias only when both keywords are on the
        // same source line. Otherwise a normal else body is allowed to begin
        // with a nested if statement on the following line.
        if (check(ELSE)
                && checkNext(IF)
                && peek().line() == tokens.get(current + 1).line()) {
            advance();
            advance();
            return true;
        }
        return false;
    }

    private record ConditionHead(Ast.BindingStmt binding, Ast.Expr predicate) { }

    private ConditionHead parseConditionHead(boolean whileHead) {
        boolean wrapped = check(LPAREN) && (checkNext(LET)
                || (whileHead && wholeConditionParentheses()) || hasParenthesizedConditionBinding());
        if (wrapped) advance();
        if (match(LET)) {
            Ast.Pattern pattern = parsePattern();
            if (pattern instanceof Ast.BindingPattern || pattern instanceof Ast.WildcardPattern) {
                throw error(previous(), "if/while let requires a refutable pattern, such as Some(value); use an as let capture for ordinary values");
            }
            consume(EQUAL, "conditional pattern requires '=' before its value");
            Ast.Expr predicate = new Ast.PatternTestExpr(parseBitwiseOr(), pattern);
            if (matchAdjacentPair(AMP)) {
                predicate = new Ast.BinaryExpr("&&", predicate, parseCondition());
            }
            if (wrapped) consume(RPAREN, "expected ')' after conditional pattern");
            return new ConditionHead(null, predicate);
        }
        Ast.Expr value = parseLogicalOr();
        Ast.BindingStmt binding = null;
        Ast.Expr predicate;
        if (check(AS) && checkNext(LET)) {
            advance();
            advance();
            String name = consume(IDENT, "condition binding requires a name").lexeme();
            if (!matchContextualKeyword("when")) {
                throw error(peek(), "condition binding requires 'when' and a boolean predicate");
            }
            binding = new Ast.BindingStmt(Ast.BindingKind.LET, null, name, value, false);
            predicate = parseCondition();
        } else {
            predicate = normalizeLegacyConditionPipe(value);
            while (match(COMMA)) {
                predicate = new Ast.BinaryExpr("&&", predicate,
                        normalizeLegacyConditionPipe(parseLogicalOr()));
            }
        }
        if (wrapped) consume(RPAREN, "expected ')' after condition");
        return new ConditionHead(binding, predicate);
    }

    private boolean wholeConditionParentheses() {
        int depth = 0;
        for (int i = current; i + 1 < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN) depth++;
            if (type == RPAREN && --depth == 0) {
                Token.Type next = tokens.get(i + 1).type();
                // A postfix index/call/member or infix operator continues the
                // expression; its '(' belongs to that value, not the head.
                return next == LBRACE || next == DO || next == SEMICOLON;
            }
        }
        return false;
    }

    private boolean hasParenthesizedConditionBinding() {
        int depth = 0;
        int nestedValues = 0;
        for (int i = current; i + 1 < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN) depth++;
            if (type == RPAREN && --depth == 0) return false;
            if (type == LBRACE || type == LBRACKET) nestedValues++;
            if (type == RBRACE || type == RBRACKET) nestedValues--;
            if (depth == 1 && nestedValues == 0 && type == AS
                    && tokens.get(i + 1).type() == LET && i + 3 < tokens.size()
                    && tokens.get(i + 3).lexeme().equals("when")) return true;
        }
        return false;
    }

    private Ast.Stmt lowerConditionBindings(List<Ast.IfBranch> branches,
            List<Ast.BindingStmt> bindings, List<Ast.Stmt> elseBody) {
        if (bindings.stream().allMatch(java.util.Objects::isNull)) {
            return new Ast.IfStmt(branches, elseBody);
        }
        // A later initializer is evaluated only if every preceding test failed.
        List<Ast.Stmt> fallback = elseBody;
        Ast.Stmt result = null;
        for (int i = branches.size() - 1; i >= 0; i--) {
            result = new Ast.IfStmt(List.of(branches.get(i)), fallback);
            if (bindings.get(i) != null) {
                result = new Ast.BlockStmt(List.of(bindings.get(i), result));
            }
            fallback = List.of(result);
        }
        return result;
    }

    private Ast.Expr parseCondition() {
        Ast.Expr expression = normalizeLegacyConditionPipe(parseLogicalOr());
        // Condition-only comma means logical AND and bare '|' means OR (spec ch.16).
        // Prefer && and || in new code.
        while (match(COMMA)) {
            expression = new Ast.BinaryExpr(
                    "&&",
                    expression,
                    normalizeLegacyConditionPipe(parseLogicalOr()));
        }
        return expression;
    }

    private Ast.Expr normalizeLegacyConditionPipe(Ast.Expr expr) {
        if (expr instanceof Ast.BinaryExpr binary) {
            String operator = binary.operator().equals("|") ? "||" : binary.operator();
            return new Ast.BinaryExpr(
                    operator,
                    normalizeLegacyConditionPipe(binary.left()),
                    normalizeLegacyConditionPipe(binary.right()));
        }
        return expr;
    }

    /**
     * Parse a standalone subject header, not a callable parameter list.
     * Scan only the bounded, balanced header to identify the closing single bar;
     * paired logical OR and nested grouping keep their ordinary grammar.
     * The real expression parser must consume exactly the delimited tokens.
     */
    private Ast.Expr parseDelimitedSubject(boolean allowProduct) {
        if (!match(PIPE)) return parseExpression();
        if (check(PIPE) || check(COMMA) || check(EOF)) {
            throw error(peek(), "expected a nonempty delimited subject");
        }
        java.util.ArrayDeque<Token.Type> closers = new java.util.ArrayDeque<>();
        int closing = -1;
        for (int i = current; i < tokens.size() && i - current < 4096; i++) {
            Token.Type kind = tokens.get(i).type();
            if (kind == EOF) break;
            if (kind == LPAREN) closers.push(RPAREN);
            else if (kind == LBRACKET) closers.push(RBRACKET);
            else if (kind == LBRACE) closers.push(RBRACE);
            else if (kind == RPAREN || kind == RBRACKET || kind == RBRACE) {
                if (closers.isEmpty() || closers.pop() != kind) {
                    throw error(tokens.get(i), "unbalanced delimited subject");
                }
            } else if (closers.isEmpty() && kind == PIPE) {
                if (i + 1 < tokens.size() && tokens.get(i + 1).type() == PIPE
                        && adjacent(tokens.get(i), tokens.get(i + 1))) {
                    i++;
                } else {
                    closing = i;
                    break;
                }
            }
        }
        if (closing < 0) throw error(peek(), "missing closing bar or delimited subject exceeds token budget");
        int saved = delimitedSubjectEnd;
        delimitedSubjectEnd = closing;
        try {
            List<Ast.Expr> subjects = new ArrayList<>();
            subjects.add(parseExpression());
            while (match(COMMA)) {
                if (!allowProduct) throw error(previous(), "multiple delimited switch subjects require checked product dispatch");
                if (current == closing) throw error(peek(), "trailing comma in delimited subject");
                if (subjects.size() >= 128) throw error(peek(), "delimited subject arity exceeds 128");
                subjects.add(parseExpression());
            }
            if (current != closing) throw error(peek(), "expected closing bar of delimited subject");
            consume(PIPE, "expected closing bar of delimited subject");
            return subjects.size() == 1 ? subjects.getFirst() : new Ast.TupleExpr(subjects);
        } finally {
            delimitedSubjectEnd = saved;
        }
    }

    /** Whether the first arm of the match whose subject starts here is an expression, as in {@code on 1 -> 5}. */
    private boolean firstArmIsExpression() {
        for (int at = current; at + 1 < tokens.size(); at++) {
            switch (tokens.get(at).type()) {
                case ARROW -> { return tokens.get(at + 1).type() != LBRACE; }
                case SEMICOLON, END, EOF -> { return false; }
                default -> { }
            }
        }
        return false;
    }

    private Ast.MatchStmt parseMatch(boolean procedural) {
        // Canonical match is ordered and spells its boundary explicitly:
        //   match value over
        //     on Pattern -> { ... }
        //   end
        //
        // Preserve the pre-over grammar as a compatibility surface. Legacy
        // match remains proof-checked unless the historical contextual
        // `first` marker is present.
        if (procedural && check(LT) && checkNext(VOID)) {
            // `do match<void>` states that no arm yields a value.
            advance();
            advance();
            consume(GT, "expected '>' after match result type");
        }
        boolean legacyFirst = matchFirstPolicy(false);
        boolean delimited = check(PIPE);

        boolean previousSuppression = suppressRefinementOperators;
        suppressRefinementOperators = true;
        Ast.Expr subject;
        try {
            subject = parseDelimitedSubject(true);
        } finally {
            suppressRefinementOperators = previousSuppression;
        }

        boolean canonicalOver = match(OVER) || matchContextualIdentifier("over");
        if (delimited && !canonicalOver) throw error(peek(), "delimited match requires 'over'");
        if (!canonicalOver) match(SEMICOLON);
        // "over { ... }" owns the outer braces, while "over ... end"
        // retains its established terminator. Neither form may consume the
        // enclosing function's closing brace as if it ended the match.
        boolean braced = canonicalOver && match(LBRACE);
        if (procedural && !canonicalOver) {
            throw error(peek(), "'do match' requires 'over' before its arms");
        }

        List<Ast.MatchArm> arms = new ArrayList<>();
        boolean seenDefault = false;
        boolean seenUnconditionalWildcard = false;
        while (!check(EOF) && !(braced ? check(RBRACE) : check(END))) {
            // 'on _' is a compatibility spelling for an unguarded fallback.
            // It must not make later arms (including 'default') unreachable.
            if (canonicalOver && seenUnconditionalWildcard) {
                throw error(peek(), "unguarded wildcard match arm must be last");
            }
            boolean defaultArm = false;
            if (canonicalOver) {
                defaultArm = match(DEFAULT);
                if (!defaultArm) {
                    if (seenDefault) throw error(peek(), "default match arm must be last");
                    if (!matchContextualIdentifier("on") && !check(IS) && !isContextualIdentifier("in") && !isDirectStoredPatternHead()) {
                        if (check(ELSE)) throw error(peek(), "match fallback is 'default ->', not else");
                        throw error(peek(), "match arm must start with 'on' or 'is'");
                    }
                    // Accept legacy fallback spelling as a final wildcard.
                    defaultArm = match(DEFAULT);
                }
                if (defaultArm) {
                    if (seenDefault) throw error(previous(), "duplicate default match arm");
                    seenDefault = true;
                }
            }

            Ast.Pattern pattern;
            if (defaultArm || (!canonicalOver && match(ELSE))) {
                pattern = new Ast.WildcardPattern();
            } else {
                pattern = parsePattern();
            }

            Ast.Expr guard = null;
            if (matchWhenKeyword()) {
                if (defaultArm) throw error(previous(), "default match arm cannot have a guard");
                int previousGuardStart = matchGuardStartToken;
                matchGuardStartToken = current;
                try {
                    guard = parseExpression();
                } finally {
                    matchGuardStartToken = previousGuardStart;
                }
            }
            if (canonicalOver && pattern instanceof Ast.WildcardPattern && guard == null) {
                seenUnconditionalWildcard = true;
            }
            if (check(FAT_ARROW)) {
                throw error(peek(), "match implementations use the slim arrow '->'; '=>' is reserved for type definitions");
            }
            // Canonical braced match permits an immediately braced arm:
            //   do match x over { on Some(v) { ... } }
            // Legacy and over/end arms retain the explicit slim arrow.
            if (!match(ARROW) && !braced) {
                throw error(peek(), "match arms in 'over ... end' use '->'");
            }
            List<Ast.Stmt> body = parseBlock();
            arms.add(new Ast.MatchArm(pattern, guard, body));
            if (procedural) match(COMMA);
        }
        if (braced) consume(RBRACE, "expected '}' to close braced match");
        else consume(END, "expected 'end' to close match");
        if (arms.isEmpty()) {
            throw error(previous(), canonicalOver
                    ? "match requires at least one match arm"
                    : "match requires at least one arm");
        }

        // Canonical match is source-ordered. Legacy bare match retains the
        // old exclusivity/proof semantics unless explicitly written
        // `match first ...`.
        if (delimited || procedural) match(SEMICOLON);
        return new Ast.MatchStmt(subject, canonicalOver || legacyFirst, arms, procedural);
    }

    /**
     * A value match cannot be implemented by reinterpreting a procedural
     * return. Each arm yields exactly one expression; the return belongs to
     * MatchExpr rather than the enclosing callable's control flow.
     */
    private Ast.MatchExpr parseValueMatch() {
        return parseValueMatch(null);
    }

    /** A forward pipeline supplies the subject directly, without a synthetic call or lambda. */
    private Ast.MatchExpr parseValueMatch(Ast.Expr injectedSubject) {
        return parseValueMatch(injectedSubject, false);
    }

    private boolean startsGroupedValueArmResult() {
        return check(LPAREN) && (checkNext(COLON) || checkNext(FAT_ARROW));
    }

    private Ast.TypeRef parseOptionalValueArmResultType() {
        if (startsGroupedValueArmResult()) {
            advance();
            if (!match(COLON)) consume(FAT_ARROW, "expected ':' or '=>' in arm result");
            Ast.TypeRef type = parseTypeRef();
            consume(RPAREN, "expected ')' after arm result clause");
            return type;
        }
        return match(COLON) ? parseTypeRef() : null;
    }

    private Ast.TypeRef parseTrailingValueArmResultType(Ast.TypeRef previousType) {
        if (!check(AS) || !checkNext(LT)) return previousType;
        if (previousType != null) throw error(peek(), "duplicate value arm result annotation");
        advance();
        consume(LT, "expected '<' before arm result type");
        Ast.TypeRef type = parseTypeRef();
        consume(GT, "expected '>' after arm result type");
        if (check(AS) && checkNext(LT)) throw error(peek(), "duplicate value arm result annotation");
        return type;
    }

    private boolean atOuterMatchGuard() {
        if (matchGuardStartToken < 0 || current < matchGuardStartToken) return false;
        int depth = 0;
        for (int i = matchGuardStartToken; i < current; i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN || type == LBRACKET || type == LBRACE) depth++;
            else if (type == RPAREN || type == RBRACKET || type == RBRACE) depth--;
        }
        return depth == 0;
    }

    /** Consumes the {@code first} policy word. {@code match first over} matches a variable named first. */
    private boolean matchFirstPolicy(boolean subjectFromPipeline) {
        if (!subjectFromPipeline && isContextualIdentifier("first") && current + 1 < tokens.size()
                && (checkNext(OVER) || tokens.get(current + 1).lexeme().equals("over"))) return false;
        return matchContextualIdentifier("first");
    }

    private Ast.MatchExpr parseValueMatch(Ast.Expr injectedSubject, boolean valueSwitch) {
        // A single result type is an expression constraint, not the subject type.
        // Preserve the historical <ret=T> spelling while preferring <T>.
        boolean canonicalFirst = !valueSwitch && matchFirstPolicy(injectedSubject != null);
        Ast.TypeRef declaredResult = null;
        if (match(LT)) {
            if (check(IDENT) && checkNext(EQUAL)) {
                String name = advance().lexeme();
                consume(EQUAL, "expected '=' in named match result parameter");
                if (!name.equals("ret")) {
                    throw error(previous(), "match supports only the named result parameter 'ret'");
                }
            }
            declaredResult = parseTypeRef();
            consume(GT, "match result parameter requires exactly one type argument and closing '>'");
        }

        // Selected canonical order: match first<T> subject over ...
        // Preserve historical match<T> first subject over ... as input.
        // Unlike ordinary match, the first form authorizes ordered overlaps.
        boolean legacyFirst = !valueSwitch && !canonicalFirst && matchFirstPolicy(injectedSubject != null);

        Ast.Expr subject = injectedSubject;
        if (subject == null) {
            boolean previousSuppression = suppressRefinementOperators;
            suppressRefinementOperators = true;
            try {
                subject = parseDelimitedSubject(true);
            } finally {
                suppressRefinementOperators = previousSuppression;
            }
        }

        if (!(match(OVER) || matchContextualIdentifier("over"))) {
            throw error(peek(), injectedSubject == null
                    ? "value match requires 'over' before its arms"
                    : "pipeline match requires 'over' and takes its subject from the left-hand value");
        }

        // Both outer delimiter styles are equivalent value matches.
        boolean braced = match(LBRACE);
        if (valueSwitch && (isContextualIdentifier("case") || check(DEFAULT))) {
            return parseScalarValueSwitchArms(subject, declaredResult, braced);
        }
        // Preserve the previously admitted typed switch-as-match input alias.
        // Untyped case/default switches use the new restricted scalar grammar.
        if (valueSwitch && declaredResult == null) {
            throw error(peek(), "value switch requires case/default arms");
        }
        List<Ast.MatchValueArm> valueArms = new ArrayList<>();
        boolean namedPatternSeen = false;
        boolean namedRangeSeen = false;
        boolean finiteMatcherSeen = false;
        var namedIntervals = new ArrayList<NamedInterval>();
        boolean seenDefault = false;
        boolean seenUnconditionalWildcard = false;

        while (!check(EOF) && !(braced ? check(RBRACE) : check(END))) {
            java.util.Map<String, Ast.Expr> outerAliases = new java.util.HashMap<>(listPatternAliases);
            try {
            if (seenUnconditionalWildcard) {
                throw error(peek(), "unguarded wildcard match arm must be last");
            }
            boolean defaultArm = match(DEFAULT);
            if (!defaultArm) {
                if (seenDefault) throw error(peek(), "default match arm must be last");
                if (!matchContextualIdentifier("on") && !check(IS) && !isContextualIdentifier("in") && !isDirectStoredPatternHead()) {
                    if (check(ELSE)) throw error(peek(), "match fallback is 'default ->', not else");
                    throw error(peek(), "match arm must start with 'on' or 'is'");
                }
                // Historical 'on default' is an input-only alias of final 'default'.
                defaultArm = match(DEFAULT);
            }
            if (defaultArm) {
                if (seenDefault) throw error(previous(), "duplicate default match arm");
                seenDefault = true;
            }

            // Normalize explicit Err() only for a syntactic trap Result;
            // arbitrary nominal constructors retain their declared arity.
            boolean discardTrapError = !defaultArm && subject instanceof Ast.TrapExpr
                    && check(IDENT) && peek().lexeme().equals("Err")
                    && checkNext(LPAREN) && current + 2 < tokens.size()
                    && tokens.get(current + 2).type() == RPAREN;
            listPatternGuard = null;
            boolean outerListPatterns = listPatternsAllowed;
            listPatternsAllowed = true;
            Ast.Pattern pattern;
            NamedInterval interval = null;
            try {
                if (!defaultArm && check(IDENT) && namedPatternEnums.containsKey(peek().lexeme())) {
                    if (declaredResult == null || !declaredResult.name().equals("int") || canonicalFirst || legacyFirst || valueSwitch)
                        throw error(peek(), "named pattern requires ordinary typed int match");
                    namedPatternSeen = true;
                    interval = readNamedPattern(true);
                    if (interval.lo().equals(interval.hi()) && interval.lo().compareTo(NAMED_MIN)>=0 && interval.hi().compareTo(NAMED_MAX)<=0) {
                        pattern = new Ast.LiteralPattern(interval.lo().longValueExact());
                    } else { namedRangeSeen = true; pattern = new Ast.BindingPattern("$named_range_placeholder_" + current); }
                } else if (!defaultArm && check(IDENT) && (storedPatterns.containsKey(peek().lexeme())
                        || storedPatternArrays.containsKey(peek().lexeme()))) {
                    pattern = readDirectStoredPattern(true);
                    if (finiteMatchers.containsKey(pattern)) finiteMatcherSeen = true;
                } else pattern = defaultArm ? new Ast.WildcardPattern() : parsePattern();
                if (!defaultArm && pattern instanceof Ast.WildcardPattern && match(AS)) {
                    // A named catch-all is the existing immutable pattern binding,
                    // not a cast or a second evaluation of the subject.
                    pattern = new Ast.BindingPattern(
                            consume(IDENT, "expected name after wildcard 'as'").lexeme());
                }
            } finally {
                listPatternsAllowed = outerListPatterns;
            }
            namedIntervals.add(interval);
            Ast.Expr structuralGuard = listPatternGuard;
            listPatternGuard = null;
            if (discardTrapError) {
                pattern = new Ast.ConstructorPattern("Err", List.of(new Ast.WildcardPattern()));
            }
            Ast.TypeRef armType = parseOptionalValueArmResultType();
            Ast.Expr guard = null;
            if (matchWhenKeyword()) {
                if (defaultArm) throw error(previous(), "default match arm cannot have a guard");
                int previousGuardStart = matchGuardStartToken;
                matchGuardStartToken = current;
                try {
                    guard = parseExpression();
                } finally {
                    matchGuardStartToken = previousGuardStart;
                }
            }
            if (structuralGuard != null) {
                guard = guard == null ? structuralGuard : new Ast.BinaryExpr("&&", structuralGuard, guard);
            }

            Ast.TypeRef afterGuardType = parseOptionalValueArmResultType();
            if (afterGuardType != null) {
                if (armType != null) throw error(previous(), "duplicate value arm result annotation");
                armType = afterGuardType;
            }
            if (pattern instanceof Ast.WildcardPattern && guard == null) {
                seenUnconditionalWildcard = true;
            }

            if (check(FAT_ARROW)) {
                throw error(peek(),
                        "match implementations use the slim arrow '->'; '=>' is reserved for type definitions");
            }

            // Both outer delimiter styles use the same expression and block
            // arms. Retain the historical arrow-less braced block spelling.
            if (!match(ARROW) && !(armType == null && braced && check(LBRACE))) {
                throw error(peek(), "value match arms use the slim arrow '->'");
            }
            if (match(LT)) {
                if (armType != null) throw error(previous(), "duplicate value arm result annotation");
                armType = parseTypeRef();
                consume(GT, "expected '>' after value arm result type");
            }

            if (match(DOUBLE_COLON)) {
                List<Ast.Stmt> body = parseUntil(END);
                consume(END, "expected 'end' to close value match block arm");
                if (body.isEmpty()
                        || !(body.getLast() instanceof Ast.ReturnStmt returned)
                        || returned.value() == null) {
                    throw error(previous(),
                            "value match block arm must end with explicit 'return value;'");
                }
                List<Ast.Stmt> prefix = body.subList(0, body.size() - 1);
                if (valueArmPrefixContainsReturn(prefix)) {
                    throw error(previous(),
                            "value match block arm v1 permits only its terminal top-level 'return value;' result");
                }
                valueArms.add(new Ast.MatchValueArm(
                        pattern, guard, List.copyOf(prefix), returned.value(),
                        parseTrailingValueArmResultType(armType)));
                match(COMMA);
                continue;
            }

            if (check(LBRACE)) {
                // A block arm is independent of the outer match delimiter.
                List<Ast.Stmt> body = parseBlock();
                if (canonicalAttoSource) {
                    valueArms.add(canonicalBracedValueMatchArm(pattern, guard, body)
                            .withResultType(parseTrailingValueArmResultType(armType)));
                } else {
                    if (body.size() != 1
                            || !(body.getFirst() instanceof Ast.ReturnStmt returned)
                            || returned.value() == null) {
                        throw error(previous(),
                                "legacy braced value match arms require exactly one 'return expression;'");
                    }
                    valueArms.add(new Ast.MatchValueArm(pattern, guard, List.of(), returned.value(),
                            parseTrailingValueArmResultType(armType)));
                }
                match(COMMA);
                continue;
            }

            Ast.Expr value = parseExpression();
            armType = parseTrailingValueArmResultType(armType);
            // Arm delimiters are token-boundary based, never newline-sensitive.
            // Retain ';' for compatibility, but the canonical over/on/default/end
            // grammar also allows adjacent arms without redundant punctuation.
            // Do not let arbitrary expressions substitute for an arm terminator.
            if (!match(SEMICOLON, COMMA)
                    && !check(DEFAULT)
                    && !(braced ? check(RBRACE) : check(END))
                    && !(check(IDENT) && peek().lexeme().equals("on"))) {
                throw error(peek(), "value match arm requires ',', ';', 'on', 'default' or the match closing delimiter");
            }
            valueArms.add(new Ast.MatchValueArm(pattern, guard, List.of(), value, armType));
            } finally {
                listPatternAliases.clear();
                listPatternAliases.putAll(outerAliases);
            }
        }

        if (braced) consume(RBRACE, "expected '}' to close braced value match");
        else consume(END, "expected 'end' to close value match");

        if (valueArms.isEmpty()) {
            throw error(previous(), "value match requires at least one match arm");
        }
        if (finiteMatcherSeen) {
            if (namedPatternSeen || declaredResult == null || !declaredResult.name().equals("int")
                    || canonicalFirst || legacyFirst || valueSwitch)
                throw error(previous(), "finite matcher requires ordinary typed int value match");
            return lowerFiniteMatcher(subject, valueArms, declaredResult);
        }
        if (namedRangeSeen) return lowerNamedRange(subject, valueArms, namedIntervals, declaredResult);
        if (namedPatternSeen) {
            var values = new java.util.HashSet<Long>();
            boolean fallback = false;
            for (int i = 0; i < valueArms.size(); i++) {
                var arm = valueArms.get(i);
                if (arm.guard() != null) throw error(previous(), "guarded named pattern unsupported");
                if (arm.pattern() instanceof Ast.LiteralPattern literal && literal.value() instanceof Long n) {
                    if (!values.add(n)) throw error(previous(), "overlapping named pattern");
                } else if (arm.pattern() instanceof Ast.WildcardPattern && i + 1 == valueArms.size()) {
                    fallback = true;
                } else throw error(previous(), "named pattern requires integer arms or final wildcard");
            }
            if (!fallback) throw error(previous(), "non-exhaustive named pattern");
        }
        return new Ast.MatchExpr(subject, valueArms, declaredResult,
                canonicalFirst || legacyFirst);
    }

    /**
     * Bounded scalar switch expression profile: one signed integer literal per
     * case and a final default. Lower to existing checked value-match joins,
     * not a synthetic callable or a procedural SwitchStmt. Grouped labels,
     * predicates and other case domains require a separately checked lowering.
     */
    private Ast.MatchExpr parseScalarValueSwitchArms(
            Ast.Expr subject, Ast.TypeRef resultType, boolean braced) {
        List<Ast.MatchValueArm> arms = new ArrayList<>();
        java.util.Set<Long> labels = new java.util.HashSet<>();
        boolean seenDefault = false;
        while (!check(EOF) && !(braced ? check(RBRACE) : check(END))) {
            if (seenDefault) throw error(peek(), "value switch default must be last");
            Ast.Pattern pattern;
            if (matchContextualKeyword("case")) {
                // Reuse the existing outer guard delimiter protection for
                // a scalar label followed by a grouped result clause. Ordinary
                // grouped label expressions retain their existing grammar.
                int previousGuardStart = matchGuardStartToken;
                Ast.Expr label;
                matchGuardStartToken = current;
                try {
                    label = parseExpression();
                } finally {
                    matchGuardStartToken = previousGuardStart;
                }
                Long value = colonSwitchInteger(label);
                if (value == null) {
                    throw error(previous(), "value switch requires a scalar integer literal case");
                }
                if (!labels.add(value)) throw error(previous(), "duplicate value switch case");
                pattern = new Ast.LiteralPattern(value);
            } else if (match(DEFAULT)) {
                seenDefault = true;
                pattern = new Ast.WildcardPattern();
            } else {
                throw error(peek(), "value switch requires case/default arms");
            }
            Ast.TypeRef armType = parseOptionalValueArmResultType();
            consume(ARROW, "value switch requires '->' result arms");
            if (match(LT)) {
                if (armType != null) throw error(previous(), "duplicate value arm result annotation");
                armType = parseTypeRef();
                consume(GT, "expected '>' after switch arm result type");
            }
            if (check(LBRACE)) {
                List<Ast.Stmt> body = parseBlock();
                // Use the same lexical prefix/result validation as value match.
                // In particular, reject nested early transfers before CFG support.
                arms.add(canonicalBracedValueMatchArm(pattern, null, body)
                        .withResultType(parseTrailingValueArmResultType(armType)));
            } else {
                Ast.Expr value = parseExpression();
                arms.add(new Ast.MatchValueArm(pattern, null, List.of(), value,
                        parseTrailingValueArmResultType(armType)));
            }
            if (!match(COMMA)) match(SEMICOLON);
        }
        if (!seenDefault) throw error(peek(), "value switch requires a default arm");
        consume(braced ? RBRACE : END, "expected closing delimiter for value switch");
        return new Ast.MatchExpr(subject, arms, resultType, false);
    }

    private Ast.MatchValueArm canonicalBracedValueMatchArm(
            Ast.Pattern pattern, Ast.Expr guard, List<Ast.Stmt> body) {
        if (body.isEmpty()) throw error(previous(), "value match arm requires a result");
        Ast.Stmt terminal = body.getLast();
        Ast.Expr result;
        if (terminal instanceof Ast.ReturnStmt returned && returned.value() != null) {
            result = returned.value();
        } else if (terminal instanceof Ast.ExprStmt expression) {
            result = expression.expression();
        } else {
            throw error(previous(), "value match arm requires a terminal result expression");
        }
        List<Ast.Stmt> prefix = body.subList(0, body.size() - 1);
        if (valueArmPrefixContainsReturn(prefix)) {
            throw error(previous(), "value match block arm v1 permits only a terminal top-level result");
        }
        return new Ast.MatchValueArm(pattern, guard, List.copyOf(prefix), result);
    }

    /**
     * V1 block arms use one terminal top-level ARM_RESULT. Reject earlier
     * return statements even when nested in ordinary control flow; enabling
     * those requires a dedicated value-arm CFG completeness proof.
     *
     * Nested lambda/task expression bodies are not walked here because their
     * returns belong to their own callable/task control-flow domain.
     */
    // Match-arm lowering shares the enclosing callable's loop/generator
    // context. A sync task must not accidentally inherit a nonlocal target.
    /**
     * Bounded structured lowering, not a general task-return CFG. Each
     * condition is evaluated once as the subject of a typed boolean match.
     * Preserve the original task scope and never move declarations or cleanup
     * into a synthetic fallthrough scope.
     */
    private Ast.Expr lowerInlineConditionalReturns(List<Ast.Stmt> prefix, Ast.Expr terminal,
            Ast.TypeRef payload, int depth, boolean fallthrough, boolean voidTask) {
        String unsupported = voidTask ? "E_SYNC_TASK_VOID_RETURN_UNSUPPORTED" : "E_SYNC_TASK_EARLY_RETURN_UNSUPPORTED";
        if (depth > 16) {
            throw error(previous(), "E_SYNC_TASK_EARLY_RETURN_BUDGET: conditional return nesting exceeds 16");
        }
        int split = 0;
        while (split < prefix.size()
                && !valueArmPrefixContainsReturn(List.of(prefix.get(split)))) split++;
        List<Ast.Stmt> before = prefix.subList(0, split);
        if (fallthrough && before.stream().anyMatch(stmt -> !(stmt instanceof Ast.ExprStmt))) {
            throw error(previous(), unsupported + ": fallthrough must contain only expressions");
        }
        Ast.Expr result = terminal;
        if (split < prefix.size()) {
            if (!(prefix.get(split) instanceof Ast.IfStmt conditional)
                    || !conditional.elseBody().isEmpty()) {
                throw error(previous(), unsupported + ": inline branch returns require dedicated CFG lowering");
            }
            if (conditional.branches().size() > 16 - depth) {
                throw error(previous(), "E_SYNC_TASK_EARLY_RETURN_BUDGET: conditional return nesting exceeds 16");
            }
            // The false path is evaluated only after all earlier branches fail.
            result = lowerInlineConditionalReturns(prefix.subList(split + 1, prefix.size()),
                    terminal, payload, depth + conditional.branches().size(), true, voidTask);
            for (int i = conditional.branches().size() - 1; i >= 0; i--) {
                Ast.IfBranch branch = conditional.branches().get(i);
                Ast.Expr condition = branch.condition();
                if (!inlineReturnPredicate(condition, 0)) {
                    throw error(previous(), unsupported + ": conditional return predicate requires capture-free scalar syntax");
                }
                List<Ast.Stmt> yes = branch.body();
                if (yes.isEmpty() || !(yes.getLast() instanceof Ast.ReturnStmt early)
                        || (voidTask ? early.value() != null : early.value() == null)) {
                    throw error(previous(), unsupported + ": each early branch must end in a matching return");
                }
                // Keep a branch-local lexical cleanup region, including nested
                // conditional returns; no early return can target the caller.
                Ast.Expr branchResult = lowerInlineConditionalReturns(yes.subList(0, yes.size() - 1),
                        voidTask ? new Ast.LiteralExpr(true) : early.value(), payload,
                        depth + conditional.branches().size(), false, voidTask);
                // Double negation enforces bool without truthiness or a cast.
                result = new Ast.MatchExpr(
                        new Ast.UnaryExpr("!", new Ast.UnaryExpr("!", condition)),
                        List.of(new Ast.MatchValueArm(new Ast.LiteralPattern(true), null,
                                        List.of(), branchResult),
                                new Ast.MatchValueArm(new Ast.LiteralPattern(false), null, result)),
                        payload);
            }
        }
        if (fallthrough && before.isEmpty()) return result;
        return new Ast.MatchExpr(new Ast.LiteralExpr(true),
                List.of(new Ast.MatchValueArm(new Ast.WildcardPattern(), null, before, result)),
                payload);
    }

    // Do not erase pattern/type refinements, captures, ownership operations,
    // or arbitrary expression blocks when changing the condition's AST shape.
    private boolean inlineReturnPredicate(Ast.Expr expr, int depth) {
        if (depth > 32) return false;
        if (expr instanceof Ast.NameExpr || expr instanceof Ast.LiteralExpr) return true;
        if (expr instanceof Ast.UnaryExpr unary) {
            return java.util.Set.of("!", "+", "-").contains(unary.operator())
                    && inlineReturnPredicate(unary.operand(), depth + 1);
        }
        if (expr instanceof Ast.BinaryExpr binary) {
            return java.util.Set.of("&&", "||", "^^", "eq", "neq", "==", "!=",
                            "<", "<=", ">", ">=", "+", "-", "*", "/", "%").contains(binary.operator())
                    && inlineReturnPredicate(binary.left(), depth + 1)
                    && inlineReturnPredicate(binary.right(), depth + 1);
        }
        if (expr instanceof Ast.CallExpr call) {
            return call.origin() == Ast.CallOrigin.DIRECT && call.callee() instanceof Ast.NameExpr
                    && call.arguments().stream().allMatch(arg -> inlineReturnPredicate(arg, depth + 1));
        }
        return false;
    }

    private boolean inlineTaskHasEscapingTransfer(List<Ast.Stmt> body, int loopDepth) {
        for (Ast.Stmt stmt : body) {
            boolean escapes = switch (stmt) {
                case Ast.BreakStmt ignored -> loopDepth == 0;
                case Ast.ContinueStmt ignored -> loopDepth == 0;
                case Ast.YieldStmt ignored -> true;
                case Ast.BlockStmt block -> inlineTaskHasEscapingTransfer(block.body(), loopDepth);
                case Ast.TaskScopeStmt scope -> inlineTaskHasEscapingTransfer(scope.body(), loopDepth);
                case Ast.UsingBorrowStmt loan -> inlineTaskHasEscapingTransfer(loan.body(), loopDepth);
                case Ast.UsingTelemetrySpanStmt span -> inlineTaskHasEscapingTransfer(span.body(), loopDepth);
                case Ast.IfStmt conditional -> conditional.branches().stream().anyMatch(
                        branch -> inlineTaskHasEscapingTransfer(branch.body(), loopDepth))
                        || inlineTaskHasEscapingTransfer(conditional.elseBody(), loopDepth);
                case Ast.MatchStmt matched -> matched.arms().stream().anyMatch(
                        arm -> inlineTaskHasEscapingTransfer(arm.body(), loopDepth));
                case Ast.SwitchStmt switched -> switched.cases().stream().anyMatch(
                        arm -> inlineTaskHasEscapingTransfer(arm.body(), loopDepth))
                        || inlineTaskHasEscapingTransfer(switched.defaultBody(), loopDepth);
                case Ast.TryStmt attempted -> inlineTaskHasEscapingTransfer(attempted.body(), loopDepth)
                        || inlineTaskHasEscapingTransfer(attempted.catchBody(), loopDepth)
                        || inlineTaskHasEscapingTransfer(attempted.finallyBody(), loopDepth);
                case Ast.SelectStmt selected -> selected.arms().stream().anyMatch(
                        arm -> inlineTaskHasEscapingTransfer(arm.body(), loopDepth));
                case Ast.ForStmt loop -> (loop.initializer() != null
                        && inlineTaskHasEscapingTransfer(List.of(loop.initializer()), loopDepth))
                        || inlineTaskHasEscapingTransfer(loop.body(), loopDepth + 1);
                case Ast.ForOfStmt loop -> inlineTaskHasEscapingTransfer(loop.body(), loopDepth + 1);
                case Ast.ForOfDestructureStmt loop -> inlineTaskHasEscapingTransfer(loop.body(), loopDepth + 1);
                case Ast.DoWhileStmt loop -> inlineTaskHasEscapingTransfer(loop.body(), loopDepth + 1);
                case Ast.LoopStmt loop -> inlineTaskHasEscapingTransfer(loop.body(), loopDepth + 1);
                case Ast.BindingStmt ignored -> false;
                case Ast.DestructureStmt ignored -> false;
                case Ast.ExprStmt ignored -> false;
                case Ast.DeferStmt ignored -> false;
                case Ast.LocalTypeDeclStmt ignored -> false;
                case Ast.ReturnStmt ignored -> false; // separately checked by the return gate
            };
            if (escapes) return true;
        }
        return false;
    }

    private boolean valueArmPrefixContainsReturn(List<Ast.Stmt> body) {
        for (Ast.Stmt stmt : body) {
            if (stmt instanceof Ast.ReturnStmt) return true;
            if (stmt instanceof Ast.BlockStmt block
                    && valueArmPrefixContainsReturn(block.body())) return true;
            if (stmt instanceof Ast.TaskScopeStmt scope
                    && valueArmPrefixContainsReturn(scope.body())) return true;
            if (stmt instanceof Ast.IfStmt conditional) {
                for (Ast.IfBranch branch : conditional.branches()) {
                    if (valueArmPrefixContainsReturn(branch.body())) return true;
                }
                if (valueArmPrefixContainsReturn(conditional.elseBody())) return true;
            }
            if (stmt instanceof Ast.MatchStmt matched) {
                for (Ast.MatchArm arm : matched.arms()) {
                    if (valueArmPrefixContainsReturn(arm.body())) return true;
                }
            }
            if (stmt instanceof Ast.SwitchStmt switched) {
                for (Ast.SwitchCase arm : switched.cases()) {
                    if (valueArmPrefixContainsReturn(arm.body())) return true;
                }
                if (valueArmPrefixContainsReturn(switched.defaultBody())) return true;
            }
            if (stmt instanceof Ast.TryStmt attempted) {
                if (valueArmPrefixContainsReturn(attempted.body())
                        || valueArmPrefixContainsReturn(attempted.catchBody())
                        || valueArmPrefixContainsReturn(attempted.finallyBody())) return true;
            }
            if (stmt instanceof Ast.ForOfStmt loop
                    && valueArmPrefixContainsReturn(loop.body())) return true;
            if (stmt instanceof Ast.ForOfDestructureStmt loop
                    && valueArmPrefixContainsReturn(loop.body())) return true;
            if (stmt instanceof Ast.ForStmt loop
                    && valueArmPrefixContainsReturn(loop.body())) return true;
            if (stmt instanceof Ast.DoWhileStmt loop
                    && valueArmPrefixContainsReturn(loop.body())) return true;
            if (stmt instanceof Ast.LoopStmt loop
                    && valueArmPrefixContainsReturn(loop.body())) return true;
            if (stmt instanceof Ast.SelectStmt selected) {
                for (Ast.SelectArm arm : selected.arms()) {
                    if (valueArmPrefixContainsReturn(arm.body())) return true;
                }
            }
            if (stmt instanceof Ast.UsingBorrowStmt loan
                    && valueArmPrefixContainsReturn(loan.body())) return true;
            if (stmt instanceof Ast.UsingTelemetrySpanStmt scope
                    && valueArmPrefixContainsReturn(scope.body())) return true;
        }
        return false;
    }

    /**
     * Field patterns never allocate, inspect host dictionaries, or convert a
     * nominal object into a record. Static type/ownership proof is mandatory
     * before the existing pattern dispatcher evaluates any field.
     */
    private Ast.RecordPattern parseTildeRecordPattern(boolean structural) {
        consume(LPAREN, "record field patterns require '~(field: Pattern, ...)'");
        java.util.List<Ast.RecordFieldPattern> fields = new java.util.ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        if (check(RPAREN)) {
            throw error(peek(), "empty record field pattern does not constrain a value");
        }
        do {
            if (check(ELLIPSIS)) {
                throw error(peek(), "record pattern spread requires separate ownership proof");
            }
            String name = consumeStaticObjectKeyName("expected static record pattern field");
            if (!names.add(name)) {
                throw error(previous(), "duplicate record field pattern '" + name + "'");
            }
            consume(COLON, "record patterns use ':', never computed map '=>'");
            fields.add(new Ast.RecordFieldPattern(name, parsePattern()));
            if (fields.size() > 64) {
                throw error(previous(), "record field pattern exceeds 64 fields");
            }
            if (!match(COMMA)) break;
        } while (!check(RPAREN));
        consume(RPAREN, "expected ')' to close record field pattern");
        return new Ast.RecordPattern(structural, fields);
    }

    /**
     * Positional byte/bit prefixes in match position only. A sequence element
     * is a decimal literal, a fresh capture, or '_'; tail is always final.
     * This is deliberately separate from binary { field: bytes[length] }.
     */
    private Ast.SequencePattern parseByteBitSequencePattern() {
        Token head = advance();
        boolean bytes = head.lexeme().equals("bytes");
        consume(LBRACKET, "expected '[' after byte/bit pattern name");
        List<Ast.SequenceElement> elements = new ArrayList<>();
        String tail = null;
        while (!check(RBRACKET) && !check(EOF)) {
            if (match(PIPE)) {
                if (elements.isEmpty()) {
                    throw error(previous(), "sequence tail requires a nonempty prefix");
                }
                tail = consume(IDENT, "expected final sequence tail name").lexeme();
                if (!check(RBRACKET)) {
                    throw error(peek(), "sequence pattern tail must be final");
                }
                break;
            }
            if (elements.size() == 256) {
                throw error(peek(), "sequence pattern exceeds 256 elements");
            }
            if (match(INT)) {
                long value = parseSignedI64(previous());
                if (value < 0 || value > (bytes ? 255 : 1)) {
                    throw error(previous(), bytes
                            ? "byte pattern literal must be 0..255"
                            : "bit pattern literal must be 0 or 1");
                }
                elements.add(new Ast.SequenceElement((int) value, null));
            } else if (match(MINUS)) {
                throw error(previous(), "negative byte/bit pattern literal is invalid");
            } else if (check(IDENT)) {
                elements.add(new Ast.SequenceElement(null, advance().lexeme()));
            } else {
                throw error(peek(), "expected byte/bit literal, binding, or final tail");
            }
            if (check(RBRACKET)) break;
            if (match(COMMA)) {
                if (check(RBRACKET)) throw error(peek(), "trailing comma in sequence pattern");
                continue;
            }
            if (check(PIPE)) continue;
            throw error(peek(), "expected ',' or '|' in sequence pattern");
        }
        consume(RBRACKET, "expected ']' after byte/bit sequence pattern");
        return new Ast.SequencePattern(
                bytes ? Ast.SequenceUnit.BYTE : Ast.SequenceUnit.BIT, elements, tail);
    }

    /**
     * `on List.of(p0, ..., ..._) when g -> e` in a value match lowers to a binding
     * of the subject plus a guard: the length test, each element literal or `is T`
     * test, then g. Element bindings read `$listN[i]` in the guard and arm body.
     * Nested element patterns and a named rest fail closed.
     */
    private final java.util.Map<String, Ast.Expr> listPatternAliases = new java.util.HashMap<>();
    private Ast.Expr listPatternGuard;
    private boolean listPatternsAllowed;
    private int listPatternCounter;

    private Ast.Pattern parseListPattern() {
        Token start = advance(); // List
        advance(); advance(); // . of
        consume(LPAREN, "expected '(' after List.of in a pattern");
        if (!listPatternsAllowed) throw error(start, "List.of patterns are supported only in value match arms");
        String subject = "$list" + (listPatternCounter++);
        Ast.Expr list = new Ast.NameExpr(subject);
        List<Ast.Expr> checks = new ArrayList<>();
        int fixed = 0;
        boolean rest = false;
        if (!check(RPAREN)) {
            do {
                if (match(ELLIPSIS)) {
                    Token tail = consume(IDENT, "expected '_' after '...' in a list pattern");
                    if (!tail.lexeme().equals("_")) throw error(tail, "named list pattern rests are not supported yet; use ..._");
                    rest = true;
                    if (!check(RPAREN)) throw error(peek(), "a list pattern rest must be last");
                    break;
                }
                Ast.Expr element = new Ast.IndexExpr(list, new Ast.LiteralExpr((long) fixed));
                Ast.Pattern item = parsePattern();
                if (item instanceof Ast.WildcardPattern) {
                    // matches any element
                } else if (item instanceof Ast.BindingPattern binding) {
                    bindListAlias(start, binding.name(), element);
                } else if (item instanceof Ast.LiteralPattern literal) {
                    checks.add(new Ast.BinaryExpr("eq", element, new Ast.LiteralExpr(literal.value())));
                } else if (item instanceof Ast.TypePattern typed && !typed.type().name().startsWith("$")) {
                    checks.add(new Ast.TypeTestExpr(element, typed.type(), null));
                    if (typed.binding() != null) bindListAlias(start, typed.binding(), element);
                } else {
                    throw error(start, "nested list element patterns are not supported yet");
                }
                fixed++;
            } while (match(COMMA));
        }
        consume(RPAREN, "expected ')' after list pattern");
        Ast.Expr length = new Ast.BinaryExpr(rest ? ">=" : "eq",
                new Ast.MemberExpr(list, "length"), new Ast.LiteralExpr((long) fixed));
        Ast.Expr guard = length;
        for (Ast.Expr item : checks) guard = new Ast.BinaryExpr("&&", guard, item);
        listPatternGuard = guard;
        return new Ast.BindingPattern(subject);
    }

    private void bindListAlias(Token at, String name, Ast.Expr element) {
        if (listPatternAliases.put(name, element) != null) throw error(at, "duplicate list pattern binding " + name);
    }

    // First type-list slice uses the same checked union pattern as 'is T | U'.
    // Do not silently accept unknown descriptors, structural shapes or
    // generic erasure; those require canonical identity validation separately.
    private Ast.TypeRef readStoredTypeSet() {
        Token name = consume(IDENT, "expected compile-time Pattern[] name");
        Ast.TypeRef result = storedTypeSets.get(name.lexeme());
        if (result == null) throw error(name, "expected type-test-only Pattern[]");
        patternNameUses.add(current - 1);
        return result;
    }

    private Ast.TypeRef readStoredScalarType() {
        Token name = consume(IDENT, "expected scalar type in stored pattern");
        String canonical = switch (name.lexeme()) {
            case "int" -> "int";
            case "bool" -> "bool";
            case "float" -> "float";
            case "string" -> "string";
            default -> throw error(name, "stored type test requires a canonical scalar type in this profile");
        };
        return new Ast.TypeRef(canonical, List.of(), false);
    }

    // Named pattern enums are a compile-time namespace, not nominal enum values.
    private static final java.math.BigInteger NAMED_MIN = java.math.BigInteger.valueOf(Long.MIN_VALUE);
    private static final java.math.BigInteger NAMED_MAX = java.math.BigInteger.valueOf(Long.MAX_VALUE);
    private record NamedInterval(java.math.BigInteger lo, java.math.BigInteger hi) {}
    private enum NamedOp { CLOSED, EXACT, BETWEEN, BELOW, ABOVE, AT_MOST, AT_LEAST }
    private record NamedTemplate(NamedOp op, NamedInterval interval) {}

    // Admission is proven on widened endpoints. Only then lower into an
    // ordered guarded match with a final residual arm. The outer binding
    // evaluates the subject once and checks its int type even for full range.
    private Ast.MatchExpr lowerNamedRange(Ast.Expr subject, List<Ast.MatchValueArm> arms,
            List<NamedInterval> intervals, Ast.TypeRef resultType) {
        if (arms.size() > 64 || intervals.size() != arms.size()) throw error(previous(), "named range arm limit");
        var spans = new ArrayList<NamedInterval>();
        var original = new ArrayList<NamedInterval>();
        boolean fallback = false;
        for (int i=0; i<arms.size(); i++) {
            var arm = arms.get(i);
            if (arm.guard()!=null || !arm.prefixStatements().isEmpty()) throw error(previous(), "guarded or block named range unsupported");
            var span = intervals.get(i);
            if (span == null) {
                if (arm.pattern() instanceof Ast.LiteralPattern literal && literal.value() instanceof Long n) {
                    var b = java.math.BigInteger.valueOf(n); span = new NamedInterval(b,b);
                } else if (arm.pattern() instanceof Ast.WildcardPattern && i+1==arms.size()) fallback = true;
                else throw error(previous(), "named range requires integer arms or final wildcard");
            }
            if (span != null) {
                if (span.lo().compareTo(NAMED_MIN)<0 || span.hi().compareTo(NAMED_MAX)>0 || span.lo().compareTo(span.hi())>0)
                    throw error(previous(), "unreachable empty named range");
                spans.add(span);
            }
            original.add(span);
        }
        spans.sort(java.util.Comparator.comparing(NamedInterval::lo));
        var frontier = NAMED_MIN;
        java.math.BigInteger gap = null, last = null;
        for (var span : spans) {
            if (last!=null && span.lo().compareTo(last)<=0) throw error(previous(), "overlapping named range at "+span.lo());
            if (gap==null && span.lo().compareTo(frontier)>0) gap=frontier;
            frontier=span.hi().add(java.math.BigInteger.ONE);
            last=span.hi();
        }
        if (gap==null && frontier.compareTo(NAMED_MAX)<=0) gap=frontier;
        if (!fallback && gap!=null) throw error(previous(), "non-exhaustive named range; uncovered value "+gap);
        if (fallback && gap==null) throw error(previous(), "unreachable wildcard after complete named range coverage");
        String captured="$named_range_capture_"+current, slot="$named_range_subject_"+current;
        var lowered = new ArrayList<Ast.MatchValueArm>();
        for (int i=0;i<arms.size();i++) {
            var arm=arms.get(i);
            Ast.Expr guard=null;
            if (i+1<arms.size()) {
                var span=original.get(i);
                var lo=new Ast.LiteralExpr(span.lo().longValueExact());
                var hi=new Ast.LiteralExpr(span.hi().longValueExact());
                guard=span.lo().equals(span.hi()) ? new Ast.BinaryExpr("eq",new Ast.NameExpr(slot),lo)
                    : new Ast.BinaryExpr("&&",new Ast.BinaryExpr(">=",new Ast.NameExpr(slot),lo),new Ast.BinaryExpr("<=",new Ast.NameExpr(slot),hi));
            }
            lowered.add(new Ast.MatchValueArm(new Ast.WildcardPattern(),guard,List.of(),arm.value(),arm.resultType()));
        }
        var inner=new Ast.MatchExpr(new Ast.NameExpr(slot),lowered,resultType,true);
        var binding=new Ast.BindingStmt(Ast.BindingKind.VAL,Ast.TypeRef.simple("int"),slot,new Ast.NameExpr(captured),false);
        return new Ast.MatchExpr(subject,List.of(new Ast.MatchValueArm(new Ast.BindingPattern(captured),null,List.of(binding),inner,resultType)),resultType,true);
    }

    private boolean namedPatternEnumAhead() {
        return current + 5 < tokens.size() && check(DEFINE)
                && tokens.get(current + 1).lexeme().equals("enum")
                && tokens.get(current + 2).type() == IDENT
                && tokens.get(current + 3).type() == AS
                && tokens.get(current + 4).type() == IDENT
                && (tokens.get(current + 5).type() == ARROW || tokens.get(current + 5).type() == LPAREN);
    }

    private long namedPatternI64() {
        boolean negative = match(MINUS);
        Token token = consume(INT, "named pattern input requires signed integer literal");
        String digits = token.lexeme();
        if (!digits.matches("[0-9]+(?:_[0-9]+)*")) throw error(token, "named pattern requires decimal integer literal");
        try {
            return new java.math.BigInteger((negative ? "-" : "") + digits.replace("_", "")).longValueExact();
        } catch (ArithmeticException ex) {
            throw error(token, "named pattern input exceeds signed i64");
        }
    }

    private void parseNamedPatternEnum() {
        consume(DEFINE, "expected define");
        if (!peek().lexeme().equals("enum")) throw error(peek(), "expected enum");
        advance();
        int at = current;
        Token name = consume(IDENT, "expected pattern enum name");
        String namespace = name.lexeme();
        if (java.util.Set.of("Pattern", "int", "bool", "float", "string", "Int", "String", "Some", "None", "Ok", "Err", "Option", "Result", "Integer", "Symbol").contains(namespace)
                || storedPatterns.containsKey(namespace) || storedPatternArrays.containsKey(namespace)
                || namedPatternEnums.containsKey(namespace) || namedPatternEnums.size() >= 64)
            throw error(name, "duplicate, reserved or excessive named pattern enum");
        patternNameUses.add(at);
        var members = new java.util.LinkedHashMap<String, NamedTemplate>();
        namedPatternEnums.put(namespace, members);
        consume(AS, "expected as");
        while (!match(END)) {
            Token member = consume(IDENT, "expected named pattern member");
            if (member.lexeme().equals(namespace) || members.containsKey(member.lexeme()) || members.size() >= 64)
                throw error(member, "duplicate, reserved or excessive named pattern member");
            var params = new ArrayList<String>();
            if (match(LPAREN)) {
                do {
                    if (!peek().lexeme().equals("int")) throw error(peek(), "named parameter requires int");
                    advance();
                    Token param = consume(IDENT, "expected named pattern parameter");
                    if (params.size()>=2 || params.contains(param.lexeme()) || param.lexeme().equals(namespace) || param.lexeme().equals(member.lexeme()))
                        throw error(param, "invalid or duplicate named pattern parameter");
                    params.add(param.lexeme());
                } while (match(COMMA));
                consume(RPAREN, "expected ')' after named pattern parameters");
            }
            consume(ARROW, "expected '->' in named pattern declaration");
            NamedTemplate value;
            if (!params.isEmpty()) {
                if (!matchContextualIdentifier("on")) throw error(peek(), "parameter pattern requires on");
                NamedOp op;
                if (params.size()==2) {
                    requireNamedParameter(params.get(0));
                    consume(RANGE_DOTS, "expected '..' in parameterized range");
                    requireNamedParameter(params.get(1));
                    op=NamedOp.BETWEEN;
                } else {
                    op=switch(peek().type()) {
                        case LT -> NamedOp.BELOW;
                        case GT -> NamedOp.ABOVE;
                        case LTE -> NamedOp.AT_MOST;
                        case GTE -> NamedOp.AT_LEAST;
                        default -> NamedOp.EXACT;
                    };
                    if (op!=NamedOp.EXACT) advance();
                    requireNamedParameter(params.get(0));
                }
                value=new NamedTemplate(op,null);
            } else if (matchContextualIdentifier("on")) {
                Token.Type op=peek().type();
                NamedInterval interval;
                if(op==LT||op==LTE||op==GT||op==GTE) {
                    advance();
                    var n=java.math.BigInteger.valueOf(namedPatternI64());
                    interval=switch(op) {
                        case LT -> new NamedInterval(NAMED_MIN,n.subtract(java.math.BigInteger.ONE));
                        case LTE -> new NamedInterval(NAMED_MIN,n);
                        case GT -> new NamedInterval(n.add(java.math.BigInteger.ONE),NAMED_MAX);
                        default -> new NamedInterval(n,NAMED_MAX);
                    };
                } else {
                    var n=java.math.BigInteger.valueOf(namedPatternI64());
                    interval=match(RANGE_DOTS) ? new NamedInterval(n,java.math.BigInteger.valueOf(namedPatternI64())) : new NamedInterval(n,n);
                }
                value=new NamedTemplate(NamedOp.CLOSED,interval);
            } else value=new NamedTemplate(NamedOp.CLOSED,readNamedPattern(false));
            members.put(member.lexeme(), value);
            match(SEMICOLON);
        }
        if (members.isEmpty()) throw error(name, "empty named pattern enum");
    }

    private void requireNamedParameter(String expected) {
        Token body=consume(IDENT,"expected bound pattern parameter");
        if(!body.lexeme().equals(expected)) throw error(body,"pattern body must use its bound input");
    }

    private NamedInterval readNamedPattern(boolean allowParameter) {
        int at = current;
        Token name = consume(IDENT, "expected named pattern enum");
        consume(DOT, "expected '.' before named pattern member");
        Token member = consume(IDENT, "expected named pattern member");
        var entries = namedPatternEnums.get(name.lexeme());
        var value = entries == null ? null : entries.get(member.lexeme());
        if (value == null) throw error(member, "unknown or forward/cyclic named pattern member");
        patternNameUses.add(at);
        if (value.op()==NamedOp.CLOSED) {
            if (check(LPAREN)) throw error(peek(), "closed named pattern takes no arguments");
            return value.interval();
        }
        if (!allowParameter) throw error(member, "parameterized named alias unsupported");
        consume(LPAREN, "expected '(' before named input");
        var n=java.math.BigInteger.valueOf(namedPatternI64());
        var interval=switch(value.op()) {
            case EXACT -> new NamedInterval(n,n);
            case BETWEEN -> {
                consume(COMMA,"expected ',' between named inputs");
                yield new NamedInterval(n,java.math.BigInteger.valueOf(namedPatternI64()));
            }
            case BELOW -> new NamedInterval(NAMED_MIN,n.subtract(java.math.BigInteger.ONE));
            case ABOVE -> new NamedInterval(n.add(java.math.BigInteger.ONE),NAMED_MAX);
            case AT_MOST -> new NamedInterval(NAMED_MIN,n);
            case AT_LEAST -> new NamedInterval(n,NAMED_MAX);
            case CLOSED -> throw new IllegalStateException("closed template already resolved");
        };
        consume(RPAREN, "expected ')' after named input");
        return interval;
    }

    private Ast.Pattern readClosedFiniteMatcher() {
        consume(PIPE, "expected '|' before matcher parameter");
        Token parameter = consume(IDENT, "expected matcher parameter");
        String name = parameter.lexeme();
        if (name.equals("_") || name.equals("Pattern") || storedPatterns.containsKey(name)
                || storedPatternArrays.containsKey(name) || namedPatternEnums.containsKey(name))
            throw error(parameter, "reserved or shadowed matcher parameter");
        consume(PIPE, "expected '|' after matcher parameter");
        consume(ARROW, "expected '->' before matcher predicate");
        var values = new java.util.LinkedHashSet<Long>();
        do {
            if (values.size() >= 64) throw error(peek(), "matcher alternatives exceed 64");
            Token subject = consume(IDENT, "expected matcher subject");
            if (!subject.lexeme().equals(name)) throw error(subject, "matcher must compare its own subject");
            if (!match(EQ, EQUAL_EQUAL)) throw error(peek(), "matcher requires exact integer equality");
            long value = namedPatternI64();
            if (!values.add(value)) throw error(previous(), "duplicate matcher alternative");
        } while (matchAdjacentPair(PIPE));
        var marker = new Ast.LiteralPattern(values.getFirst());
        finiteMatchers.put(marker, List.copyOf(values));
        return marker;
    }

    // Lower only the audited typed scalar value-match slice. Explicit guards,
    // blocks and mixed structural domains need a separate admission rule.
    private Ast.MatchExpr lowerFiniteMatcher(Ast.Expr subject, List<Ast.MatchValueArm> arms,
            Ast.TypeRef resultType) {
        if (arms.size() > 64) throw error(previous(), "finite matcher arm limit");
        var seen = new java.util.HashSet<Long>();
        var lowered = new ArrayList<Ast.MatchValueArm>();
        String capture = "$finite_matcher_capture_" + current, slot = "$finite_matcher_subject_" + current;
        boolean fallback = false;
        for (int i=0; i<arms.size(); i++) {
            var arm=arms.get(i);
            if (arm.guard()!=null || !arm.prefixStatements().isEmpty())
                throw error(previous(), "guarded or block finite matcher unsupported");
            List<Long> values=finiteMatchers.get(arm.pattern());
            if (values==null && arm.pattern() instanceof Ast.LiteralPattern literal && literal.value() instanceof Long n)
                values=List.of(n);
            Ast.Expr guard=null;
            if (values!=null) {
                for (long n: values) {
                    if (!seen.add(n)) throw error(previous(), "overlapping finite matcher");
                    var term=new Ast.BinaryExpr("eq",new Ast.NameExpr(slot),new Ast.LiteralExpr(n));
                    guard=guard==null ? term : new Ast.BinaryExpr("||",guard,term);
                }
            } else if (arm.pattern() instanceof Ast.WildcardPattern && i+1==arms.size()) fallback=true;
            else throw error(previous(), "finite matcher requires integer arms or final wildcard");
            lowered.add(new Ast.MatchValueArm(new Ast.WildcardPattern(),guard,List.of(),arm.value(),arm.resultType()));
        }
        if (!fallback) throw error(previous(), "non-exhaustive finite matcher");
        var inner=new Ast.MatchExpr(new Ast.NameExpr(slot),lowered,resultType,true);
        var binding=new Ast.BindingStmt(Ast.BindingKind.VAL,Ast.TypeRef.simple("int"),slot,new Ast.NameExpr(capture),false);
        return new Ast.MatchExpr(subject,List.of(new Ast.MatchValueArm(new Ast.BindingPattern(capture),null,List.of(binding),inner,resultType)),resultType,true);
    }

    private void parseStoredPatternDeclaration() {
        consume(CONST, "expected const");
        consume(IDENT, "expected Pattern");
        boolean array = match(LBRACKET);
        if (array) consume(RBRACKET, "expected Pattern[]");
        Token name = consume(IDENT, "expected Pattern name");
        int at = current - 1;
        if (storedPatterns.containsKey(name.lexeme()) || storedPatternArrays.containsKey(name.lexeme()) || namedPatternEnums.containsKey(name.lexeme())
                || java.util.Set.of("Pattern", "on", "in", "_", "int", "bool", "float", "string", "Some", "None", "Ok", "Err").contains(name.lexeme())
                || storedPatterns.size() + storedPatternArrays.size() >= 128)
            throw error(name, "duplicate, reserved or over-budget Pattern name");
        consume(EQUAL, "expected '=' in Pattern declaration");
        if (array) {
            consume(LBRACKET, "expected '[' in Pattern[]");
            List<Ast.Pattern> elements = new ArrayList<>();
            List<Ast.TypeRef> members = new ArrayList<>();
            boolean typeOnly = true;
            do {
                if (elements.size() >= 64) throw error(peek(), "Pattern[] exceeds 64 elements");
                Ast.Pattern element;
                if (match(IS)) {
                    Ast.TypeRef member = readStoredScalarType();
                    if (members.contains(member)) throw error(previous(), "duplicate canonical type in Pattern[]");
                    members.add(member);
                    element = new Ast.TypePattern(member, null);
                } else if (match(MATCH)) {
                    typeOnly = false;
                    element = readClosedFiniteMatcher();
                } else if (isClosedOptionHead()) {
                    typeOnly = false;
                    element = readClosedOptionDescriptor(0);
                } else {
                    typeOnly = false;
                    if (!matchContextualIdentifier("on")) throw error(peek(), "stored Pattern[] element requires on or is");
                    if (!(check(INT) || check(FLOAT) || check(STRING) || check(TRUE) || check(FALSE) || check(SYMBOL_LITERAL)))
                        throw error(peek(), "stored Pattern[] requires closed scalar literal");
                    element = parsePattern();
                    if (!(element instanceof Ast.LiteralPattern))
                        throw error(previous(), "stored Pattern[] requires literal pattern");
                }
                if (elements.contains(element)) throw error(previous(), "duplicate stored Pattern[] element");
                elements.add(element);
            } while (match(COMMA));
            consume(RBRACKET, "expected ']' in Pattern[]");
            storedPatternArrays.put(name.lexeme(), List.copyOf(elements));
            if (typeOnly) storedTypeSets.put(name.lexeme(), Ast.TypeRef.union(members));
        } else {
            Ast.Pattern pattern;
            if (match(IS)) {
                Ast.TypeRef type = matchContextualIdentifier("in") ? parseScalarMatchTypeList() : readStoredScalarType();
                pattern = new Ast.TypePattern(type, null);
            } else if (match(MATCH)) {
                pattern = readClosedFiniteMatcher();
            } else if (isClosedOptionHead()) {
                pattern = readClosedOptionDescriptor(0);
            } else {
                if (!matchContextualIdentifier("on")) throw error(peek(), "stored scalar pattern requires on or is");
                if (check(IDENT) && storedPatterns.containsKey(peek().lexeme())) {
                    patternNameUses.add(current);
                    pattern = storedPatterns.get(advance().lexeme());
                } else {
                    if (!(check(INT) || check(FLOAT) || check(STRING) || check(TRUE) || check(FALSE) || check(SYMBOL_LITERAL)))
                        throw error(peek(), "stored pattern requires a compile-time scalar literal");
                    pattern = parsePattern();
                }
            }
            storedPatterns.put(name.lexeme(), pattern);
        }
        consume(SEMICOLON, "Pattern declaration requires ';'");
        patternNameUses.add(at);
    }

    private Ast.TypeRef parseScalarMatchTypeList() {
        if (!check(LBRACKET)) return readStoredTypeSet();
        consume(LBRACKET, "expected '[' after 'is in'");
        if (check(RBRACKET)) throw error(peek(), "type list must not be empty");
        List<Ast.TypeRef> types = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        do {
            Token name = consume(IDENT, "expected scalar type in type list");
            String canonical = switch (name.lexeme()) {
                case "int" -> "int";
                case "bool", "boolean" -> "bool";
                case "float", "f64" -> "float";
                case "string", "String" -> "string";
                default -> throw error(name, "type-list member requires a supported scalar type");
            };
            if (!seen.add(canonical)) throw error(name, "duplicate canonical type in type list");
            types.add(new Ast.TypeRef(canonical, List.of(), false));
        } while (match(COMMA));
        consume(RBRACKET, "expected ']' after type list");
        return Ast.TypeRef.union(types);
    }

    // Stored Option descriptors have no lexical binding authority. Do not
    // reuse the general parser, whose identifier patterns introduce bindings.
    private boolean isClosedOptionHead() {
        return check(IDENT) && (peek().lexeme().equals("Some") || peek().lexeme().equals("None"));
    }

    private Ast.Pattern readClosedOptionDescriptor(int depth) {
        if (depth >= 16) throw error(peek(), "closed Option descriptor nesting limit");
        Token tag = consume(IDENT, "expected Some or None");
        if (tag.lexeme().equals("None")) {
            if (check(LPAREN)) throw error(peek(), "None has no payload");
            return new Ast.ConstructorPattern("None", List.of());
        }
        if (!tag.lexeme().equals("Some")) throw error(tag, "expected closed Option descriptor");
        consume(LPAREN, "expected '(' after Some");
        Ast.Pattern child;
        if (match(RPAREN)) {
            return new Ast.ConstructorPattern("Some", List.of(new Ast.WildcardPattern()));
        }
        if (check(IDENT) && peek().lexeme().equals("_")) {
            advance();
            child = new Ast.WildcardPattern();
        } else if (isClosedOptionHead()) {
            child = readClosedOptionDescriptor(depth + 1);
        } else if (matchContextualIdentifier("on")) {
            if (!(check(INT) || check(FLOAT) || check(STRING) || check(TRUE) || check(FALSE) || check(SYMBOL_LITERAL)))
                throw error(peek(), "closed Option payload requires scalar literal after on");
            child = parsePattern();
            if (!(child instanceof Ast.LiteralPattern))
                throw error(previous(), "closed Option payload requires literal");
        } else {
            throw error(peek(), "stored Option descriptor cannot bind a name; use _, on literal or closed Option");
        }
        consume(RPAREN, "expected ')' after closed Some descriptor");
        return new Ast.ConstructorPattern("Some", List.of(child));
    }

    private boolean isDirectStoredPatternHead() {
        return check(IDENT) && (java.util.Set.of("_", "Some", "None", "Ok", "Err").contains(peek().lexeme())
                || storedPatterns.containsKey(peek().lexeme())
                || namedPatternEnums.containsKey(peek().lexeme()) && checkNext(DOT)
                || storedPatternArrays.containsKey(peek().lexeme()) && checkNext(LBRACKET));
    }

    private Ast.Pattern readDirectStoredPattern(boolean allowMatcher) {
        if (check(IDENT) && storedPatternArrays.containsKey(peek().lexeme())) {
            Token name = advance();
            int at = current - 1;
            consume(LBRACKET, "Pattern[] direct arm requires literal index");
            Token index = consume(INT, "Pattern index requires nonnegative integer literal");
            final long value;
            try { value = Long.parseLong(index.lexeme().replace("_", "")); }
            catch (NumberFormatException ex) { throw error(index, "invalid Pattern index"); }
            consume(RBRACKET, "expected ']' after Pattern index");
            List<Ast.Pattern> elements = storedPatternArrays.get(name.lexeme());
            if (value < 0 || value >= elements.size()) throw error(index, "Pattern index out of bounds");
            patternNameUses.add(at);
            Ast.Pattern pattern=elements.get((int) value);
            if (!allowMatcher && finiteMatchers.containsKey(pattern)) throw error(name, "finite matcher requires direct typed value arm");
            return pattern;
        }
        Token name=consume(IDENT,"expected stored Pattern");
        patternNameUses.add(current-1);
        Ast.Pattern pattern=storedPatterns.get(name.lexeme());
        if (pattern==null || (!allowMatcher && finiteMatchers.containsKey(pattern)))
            throw error(name,"finite matcher requires direct typed value arm");
        return pattern;
    }

    // Distinguish a named field list from the existing brace-delimited arm body.
    // This slice accepts qualified enum cases and shorthand scalar field bindings
    // only. Whole-case aliases and arbitrary nested field patterns are deferred.
    private boolean startsQualifiedEnumFieldList() {
        if (!check(LBRACE)) return false;
        int i = current + 1;
        while (i < tokens.size() && tokens.get(i).type() == IDENT) {
            ++i;
            if (i >= tokens.size()) return false;
            if (tokens.get(i).type() == RBRACE) {
                if (++i >= tokens.size()) return false;
                Token next = tokens.get(i);
                return next.type() == ARROW || next.type() == LBRACE
                        || next.type() == WHEN
                        || next.type() == IDENT && next.lexeme().equals("when");
            }
            if (tokens.get(i++).type() != COMMA) return false;
        }
        return false;
    }

    private Ast.ConstructorPattern parseQualifiedEnumFields(String variant) {
        consume(LBRACE, "expected enum field list");
        List<Ast.RecordFieldPattern> fields = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>();
        do {
            Token field = consume(IDENT, "expected enum payload field name");
            if (field.lexeme().equals("_") || !names.add(field.lexeme())) {
                throw error(field, "invalid or duplicate enum pattern field '" + field.lexeme() + "'");
            }
            if (fields.size() >= 64) throw error(field, "enum pattern exceeds 64 fields");
            fields.add(new Ast.RecordFieldPattern(field.lexeme(),
                    new Ast.BindingPattern(field.lexeme())));
        } while (match(COMMA));
        consume(RBRACE, "expected '}' after enum pattern fields");
        // Reuse the existing statically checked copy-only record projection.
        return new Ast.ConstructorPattern(variant,
                List.of(new Ast.RecordPattern(false, fields)));
    }

    private Ast.Pattern parsePattern() {
        if (check(IDENT) && (storedPatterns.containsKey(peek().lexeme()) || storedPatternArrays.containsKey(peek().lexeme())))
            return readDirectStoredPattern(false);
        if (check(IDENT) && peek().lexeme().equals("List") && current + 3 < tokens.size()
                && tokens.get(current + 1).type() == DOT && tokens.get(current + 2).lexeme().equals("of")
                && tokens.get(current + 3).type() == LPAREN) {
            return parseListPattern();
        }
        if (matchContextualIdentifier("in")) {
            return new Ast.TypePattern(readStoredTypeSet(), null);
        }
        if (match(BANG)) {
            // A negative type pattern is a complement of the runtime-reifiable
            // type test, not a cast to the excluded type.
            Ast.TypeRef negative = Ast.TypeRef.complement(parseTypeAtom());
            String binding = match(AS) ? consume(IDENT, "expected name after 'as'").lexeme() : null;
            return new Ast.TypePattern(negative, binding);
        }
        if (match(STRUCTURAL) || matchContextualIdentifier("structural")) {
            if (match(TILDE)) {
                if (isContextualIdentifier("record") && checkNext(LPAREN)) {
                    advance(); // explicit ~record field-pattern head
                }
                return parseTildeRecordPattern(true);
            }
            Ast.TypeRef target = parseTypeRef();
            // Explicit 'as' is the canonical pattern binder. Preserve the
            // historical positional binder for existing structural TypeName code.
            String binding = match(AS)
                    ? consume(IDENT, "expected structural match binding name after 'as'").lexeme()
                    : check(IDENT) && !peek().lexeme().equals("_")
                            ? advance().lexeme()
                            : null;
            return new Ast.StructuralPattern(target, binding);
        }

        if (match(TILDE)) {
            // '~ {field: Type, ...} as name' is the short spelling of
            // 'structural {field: Type, ...} as name'.
            if (check(LBRACE)) {
                Ast.TypeRef shape = parseTypeRef();
                String binding = match(AS)
                        ? consume(IDENT, "expected structural match binding name after 'as'").lexeme()
                        : null;
                return new Ast.StructuralPattern(shape, binding);
            }
            // Bare "on ~Point" is a structural VALUE pattern, not the same
            // operation as the type test "on is ~Point". Until the value-
            // intersection contract has lowering, do not silently treat the
            // two forms as equivalent or steal the nominal TypePattern path.
            if (isContextualIdentifier("record") && checkNext(LPAREN)) {
                throw error(peek(), "on ~record(...) is retired; use an explicit structural field pattern");
            }
            if (!check(LPAREN)) {
                throw error(peek(), "on ~Type is a structural value pattern requiring checked intersection lowering; use 'on is ~Type' for a structural type test");
            }
            return parseTildeRecordPattern(false);
        }

        if (match(IS)) {
            // "is ~Point" is a structural TYPE test (not a collection factory
            // and not the value-equality/destructuring "on ~Point" form).
            // Keep the existing structural checker and runtime semantics:
            // do not erase the sigil into a nominal TypePattern.
            boolean typeList = matchContextualIdentifier("in");
            boolean structuralTest = !typeList && (match(TILDE)
                    || match(STRUCTURAL)
                    || matchContextualIdentifier("structural"));
            Ast.TypeRef target = typeList ? parseScalarMatchTypeList() : parseTypeRef();
            String binding = null;
            if (match(AS)) {
                // Pattern bindings are currently readonly VAL in both
                // StructuralPattern and TypePattern; do not accept "as let"
                // or "as const" and silently discard its distinct semantics.
                if (match(LET, CONST))
                    throw error(previous(), "type pattern binding qualifier requires 'val' in this backend");
                match(VAL);
                binding = consume(IDENT, "expected bound name after type pattern 'as val'").lexeme();
            } else if (check(IDENT) && !peek().lexeme().equals("_")
                    && !peek().lexeme().equals("when")) {
                binding = advance().lexeme();
            }
            return structuralTest
                    ? new Ast.StructuralPattern(target, binding)
                    : new Ast.TypePattern(target, binding);
        }

        if (match(LPAREN)) {
            List<Ast.Pattern> elements = new ArrayList<>();
            elements.add(parsePattern());
            consume(COMMA, "tuple match patterns require at least two elements");
            do elements.add(parsePattern()); while (match(COMMA));
            consume(RPAREN, "expected ')' after tuple match pattern");
            return new Ast.TuplePattern(elements);
        }

        if (check(IDENT) && checkNext(LBRACKET)
                && (peek().lexeme().equals("bytes") || peek().lexeme().equals("bits"))) {
            return parseByteBitSequencePattern();
        }
        if (match(INT)) return new Ast.LiteralPattern(parseSignedI64(previous()));
        if (match(FLOAT)) return new Ast.LiteralPattern(Double.parseDouble(previous().lexeme().replace("_", "")));
        if (match(STRING)) return new Ast.LiteralPattern(previous().lexeme());
        if (match(SYMBOL_LITERAL)) return new Ast.LiteralPattern(dev.oreslang.runtime.OresSymbol.process(previous().lexeme()));
        if (match(TRUE)) return new Ast.LiteralPattern(Boolean.TRUE);
        if (match(FALSE)) return new Ast.LiteralPattern(Boolean.FALSE);
        if (check(IDENT) && peek().lexeme().equals("_")) {
            advance();
            return new Ast.WildcardPattern();
        }

        // Canonical nominal binding syntax is `Type name`.
        // Parse it speculatively so constructor patterns such as Some(value)
        // and ordinary catch-all bindings remain unambiguous.
        if (check(IDENT)) {
            int patternStart = current;
            try {
                Ast.TypeRef target = parseTypeRef();
                if (match(AS)) {
                    return new Ast.TypePattern(
                            target, consume(IDENT, "expected binding name after 'as'").lexeme());
                }
                if (check(IDENT) && !peek().lexeme().equals("_")
                        && !peek().lexeme().equals("when")) {
                    // 'when' starts an arm guard, never a typed binding name.
                    String binding = advance().lexeme();
                    return new Ast.TypePattern(target, binding);
                }
            } catch (IllegalArgumentException ignored) {
                // Fall through to constructor/binding parsing from the same token.
            }
            current = patternStart;
        }

        // Qualified variant bindings are retained as *nominal* constructor
        // patterns in the AST. Backends without enum-payload lowering reject
        // them at the checker rather than silently treating a variant as a
        // catch-all type or erasing its payload.
        if (check(IDENT) && checkNext(DOT)) {
            StringBuilder variant = new StringBuilder(advance().lexeme());
            do {
                consume(DOT, "expected '.' in qualified match variant");
                variant.append('.').append(consume(IDENT,
                        "expected variant member after '.'").lexeme());
            } while (check(DOT));
            if (startsQualifiedEnumFieldList()) {
                return parseQualifiedEnumFields(variant.toString());
            }
            // Canonical nominal enum patterns: bare `E.Case` (nullary) and
            // `E.Case(binding)`; `E.Case as (a, b)` remains accepted.
            if (!check(AS) && (!check(LPAREN) || startsGroupedValueArmResult())) {
                return new Ast.ConstructorPattern(variant.toString(), List.of());
            }
            boolean asForm = match(AS);
            consume(LPAREN, "expected '(' after variant 'as'");
            List<Ast.Pattern> fields = new ArrayList<>();
            if (!check(RPAREN)) {
                do {
                    // `as (a, b)` binds names; canonical `E.Case(p)` takes nested patterns.
                    fields.add(asForm
                            ? new Ast.BindingPattern(consume(IDENT,
                                    "expected binding name in variant payload").lexeme())
                            : parsePattern());
                } while (match(COMMA));
            }
            consume(RPAREN, "expected ')' after variant payload bindings");
            return new Ast.ConstructorPattern(variant.toString(), fields);
        }

        if (check(IDENT)) {
            String name = advance().lexeme();
            boolean qualifiedConstructor = false;
            boolean capital = isCapitalized(name);
            if (match(DOT)) {
                qualifiedConstructor = true;
                name += "." + consume(
                        IDENT,
                        "expected enum case after '.' in match pattern").lexeme();
            }
            if (capital && startsQualifiedEnumFieldList()) {
                return parseQualifiedEnumFields(name);
            }
            if (!startsGroupedValueArmResult() && match(LPAREN)) {
                List<Ast.Pattern> args = new ArrayList<>();
                if (!check(RPAREN)) {
                    do args.add(parsePattern()); while (match(COMMA));
                }
                if (args.isEmpty() && !strictVariantArity && (name.equals("Err") || name.equals("Some"))) {
                    // `on Err() ->` matches the variant and ignores its payload (= `Err(_)`).
                    // `Ok()` keeps its meaning: the zero-payload Ok of Result<void, E>.
                    args.add(new Ast.WildcardPattern());
                }
                consume(RPAREN, "expected ')' after constructor pattern");
                return new Ast.ConstructorPattern(name, args);
            }
            // A qualified Enum.Case spelling is always a constructor.
            // For legacy unqualified patterns, retain the upper-case convention.
            if (qualifiedConstructor || capital) {
                return new Ast.ConstructorPattern(name, List.of());
            }
            return new Ast.BindingPattern(name);
        }

        if (check(LBRACKET)) {
            throw error(peek(), "list patterns are not supported; use tuples for fixed structural matching");
        }
        throw error(peek(), "expected match pattern");
    }

    private Ast.Stmt parseSwitch(boolean procedural) {
        int switchToken = current;
        boolean delimited = check(PIPE);
        Ast.Expr subject = parseDelimitedSubject(false);
        boolean over = match(OVER) || matchContextualIdentifier("over");
        if (delimited && !over) {
            throw error(peek(), "delimited switch requires 'over'");
        }
        boolean braced = over && match(LBRACE);
        if (!braced) match(SEMICOLON);
        List<Ast.SwitchCase> cases = new ArrayList<>();
        List<Ast.Stmt> defaultBody = List.of();
        boolean sawDefault = false;
        Boolean colonStyle = null;
        java.util.Set<Long> integerLabels = new java.util.HashSet<>();
        List<Ast.Expr> guards = new ArrayList<>();
        boolean hasPredicate = false;

        while (!check(braced ? RBRACE : END) && !check(EOF)) {
            if (matchContextualKeyword("case")) {
                if (sawDefault) throw error(previous(), "switch case cannot appear after default");
                List<Ast.Expr> constants = new ArrayList<>();
                do constants.add(parseExpression()); while (match(COMMA));
                boolean colon = readSwitchBodyDelimiter(colonStyle, over, procedural || braced);
                colonStyle = colon;
                Ast.Expr guard = null;
                if (colon && constants.size() == 1 && colonSwitchComparison(constants.getFirst())) {
                    guard = constants.getFirst();
                    hasPredicate = true;
                    constants = List.of();
                } else if (colon) {
                    List<Ast.Expr> normalized = new ArrayList<>();
                    for (Ast.Expr label : constants) {
                        Long value = colonSwitchInteger(label);
                        if (value == null) throw error(previous(),
                                "E_SWITCH_LABEL_UNSUPPORTED: colon switch requires scalar integer literal labels; predicate lowering is not implemented");
                        if (!integerLabels.add(value)) throw error(previous(), "duplicate integer switch label");
                        normalized.add(new Ast.LiteralExpr(value));
                    }
                    constants = normalized;
                }
                cases.add(new Ast.SwitchCase(constants, colon ? parseColonSwitchBody() : parseBlock()));
                guards.add(guard);
                continue;
            }
            if (match(DEFAULT)) {
                if (sawDefault) throw error(previous(), "switch can contain only one default arm");
                sawDefault = true;
                boolean colon = readSwitchBodyDelimiter(colonStyle, over, procedural || braced);
                colonStyle = colon;
                defaultBody = colon ? parseColonSwitchBody() : parseBlock();
                continue;
            }
            throw error(peek(), "expected 'case', 'default', or 'end' in switch");
        }

        consume(braced ? RBRACE : END, braced ? "expected '}' to close switch" : "expected 'end' to close switch");
        if (braced || delimited || Boolean.TRUE.equals(colonStyle)) match(SEMICOLON);
        if (!hasPredicate) return new Ast.SwitchStmt(subject, cases, defaultBody);
        if (!sawDefault || integerLabels.isEmpty()) throw error(previous(),
                "E_SWITCH_PREDICATE: requires an integer case and final default");
        // A source-inaccessible scalar slot holds the once-evaluated subject.
        // The existing checked lexical if chain preserves returns and
        // initialization flow. Each grouped label shares exactly one body.
        String slot = "$switch_subject_" + switchToken;
        List<Ast.IfBranch> branches = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            Ast.SwitchCase arm = cases.get(i);
            Ast.Expr condition = guards.get(i);
            if (condition == null) {
                for (Ast.Expr label : arm.constants()) {
                    Ast.Expr equal = new Ast.BinaryExpr("eq", new Ast.NameExpr(slot), label);
                    condition = condition == null ? equal : new Ast.BinaryExpr("||", condition, equal);
                }
            }
            branches.add(new Ast.IfBranch(condition, arm.body()));
        }
        return new Ast.BlockStmt(List.of(
                new Ast.BindingStmt(Ast.BindingKind.VAL, Ast.TypeRef.simple("int"), slot, subject, false),
                new Ast.IfStmt(branches, defaultBody)));
    }

    private static boolean colonSwitchComparison(Ast.Expr expr) {
        return expr instanceof Ast.BinaryExpr binary
                && java.util.Set.of("eq", "neq", "<", "<=", ">", ">=").contains(binary.valueOperator())
                && colonSwitchScalarOperand(binary.left()) && colonSwitchScalarOperand(binary.right());
    }

    private static boolean colonSwitchScalarOperand(Ast.Expr expr) {
        return expr instanceof Ast.NameExpr || colonSwitchInteger(expr) != null;
    }

    private boolean readSwitchBodyDelimiter(Boolean previousStyle, boolean over, boolean imperative) {
        if (check(FAT_ARROW)) {
            throw error(peek(), "switch implementations use the slim arrow '->'; '=>' is reserved for type definitions");
        }
        boolean colon = match(COLON);
        if (!colon) consume(ARROW, "expected ':' or '->' after switch label");
        if (colon && !over) throw error(previous(), "colon switch requires 'over'");
        if (colon && !imperative) throw error(previous(), "imperative colon switch requires 'do switch' or 'switch over { ... }'");
        if (previousStyle != null && previousStyle != colon) {
            throw error(previous(), "cannot mix colon and arrow switch arms");
        }
        return colon;
    }

    private static Long colonSwitchInteger(Ast.Expr expr) {
        if (expr instanceof Ast.LiteralExpr literal && literal.value() instanceof Long number) {
            return number;
        }
        if (expr instanceof Ast.UnaryExpr unary && unary.operator().equals("-")
                && unary.operand() instanceof Ast.LiteralExpr literal
                && literal.value() instanceof Long number && number != Long.MIN_VALUE) {
            return -number;
        }
        return null;
    }

    private List<Ast.Stmt> parseColonSwitchBody() {
        localTypeScopes.push(new java.util.HashSet<>());
        try {
            List<Ast.Stmt> body = new ArrayList<>();
            // Nested statements own their own case/default/end tokens. At
            // this arm's statement boundary, contextual case starts a label.
            // Group a statement starting with an identifier named case in
            // a block to avoid ambiguity in this restricted colon profile.
            while (!check(END) && !check(RBRACE) && !check(DEFAULT) && !check(EOF)
                    && !isContextualIdentifier("case")) {
                body.add(parseStatement());
            }
            if (body.isEmpty()) throw error(peek(), "empty colon switch arm; use an explicit block");
            return body;
        } finally {
            localTypeScopes.pop();
        }
    }

    /**
     * Both "try { ... } catch (...) { ... }" and
     * "try ... catch (...) ... finally ... end" lower to the same TryStmt.
     * The opening delimiter selects the style for every arm; a keyword try
     * owns exactly one END, and braced tries must not consume an END.
     * {@code catch (T e)} handles only a T. Any other error goes to the next
     * catch, or on to the caller, after `finally` in both cases.
     */
    private Ast.TryStmt parseTry() { return parseTry(false); }

    /** 'try … end' statements without 'do', by identity. */
    private final Set<Ast.TryStmt> keywordTries = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    private Ast.TryExpr parseTryValue() {
        Token start = previous();
        if (check(LBRACE)) throw error(peek(), "E_TRY_VALUE: 'try { … }' is a statement and gives no value; write 'try … end'");
        Ast.TryStmt attempted = parseTry(true);
        if (inlineTaskHasEscapingTransfer(List.of(attempted), 0)) {
            throw error(start, "E_TRY_VALUE: break, continue and yield cannot leave a try value; write 'do try … end'");
        }
        return new Ast.TryExpr(attempted);
    }

    /** Ends a body of a try value in the expression that gives the value. */
    private List<Ast.Stmt> tryValueBody(List<Ast.Stmt> body) {
        Ast.Expr value = body.isEmpty() ? null : switch (body.getLast()) {
            case Ast.ExprStmt last when !(last.expression() instanceof Ast.AssignExpr) -> last.expression();
            case Ast.ReturnStmt last -> last.value();
            case Ast.TryStmt last when keywordTries.contains(last) -> new Ast.TryExpr(new Ast.TryStmt(
                    tryValueBody(last.body()), last.errorName(),
                    last.hasCatch() ? catchValueBody(last.catchBody()) : List.of(), last.finallyBody()));
            default -> null;
        };
        if (value == null) {
            throw error(previous(), "E_TRY_VALUE: this body of a try value ends without an expression; "
                    + "add one, or write 'do try … end' for the statement");
        }
        List<Ast.Stmt> prefix = body.subList(0, body.size() - 1);
        if (valueArmPrefixContainsReturn(prefix)) {
            throw error(previous(), "E_TRY_VALUE: 'return' may only stand at the end of a try value; "
                    + "write 'do try … end' to leave the function");
        }
        List<Ast.Stmt> ended = new ArrayList<>(prefix);
        ended.add(new Ast.ExprStmt(value));
        return ended;
    }

    /** As {@link #tryValueBody}, for each of several catches with a type. */
    private List<Ast.Stmt> catchValueBody(List<Ast.Stmt> body) {
        if (body.size() == 1 && body.getFirst() instanceof Ast.IfStmt choice
                && choice.branches().getFirst().condition() instanceof Ast.TypeTestExpr test
                && test.value() instanceof Ast.NameExpr caught && caught.name().equals("$caught")) {
            return List.of(new Ast.IfStmt(
                    List.of(new Ast.IfBranch(test, tryValueBody(choice.branches().getFirst().body()))),
                    catchValueBody(choice.elseBody())));
        }
        return tryValueBody(body);
    }

    /** do waits, nb gives a Future and try is one attempt (atto-spec decisions/2027-01-02-channel-words.md). */
    private static final String TWO_CHANNEL_WORDS =
            "E_CHANNEL_WORD: only one of do, nb and try can stand before a channel operation";

    private Ast.TryStmt parseTry(boolean value) {
        boolean braced = check(LBRACE);
        if (check(NB) && (checkNext(READCH) || checkNext(WRITECH))) throw error(peek(), TWO_CHANNEL_WORDS);
        List<Ast.Stmt> body = braced ? parseBlock() : parseTryKeywordBody(CATCH, FINALLY, END);
        if (value) body = tryValueBody(body);
        if (!check(CATCH) && !check(FINALLY)) {
            throw error(peek(), "expected catch or finally after try block");
        }

        String errorName = null;
        List<Ast.Stmt> catchBody = List.of();
        if (check(CATCH)) {
            List<CatchClause> clauses = new ArrayList<>();
            do {
                if (!clauses.isEmpty() && clauses.getLast().type() == null)
                    throw error(peek(), "this catch is never reached; the one before it handles every error");
                clauses.add(parseCatchClause(braced));
            } while (check(CATCH) && (!braced || isBracedCatch()));
            CatchClause last = clauses.getLast();
            if (clauses.size() == 1 && last.type() == null) {
                errorName = last.name();
                catchBody = last.body();
            } else {
                // No name in the source can be this one, so the clauses cannot see it.
                errorName = "$caught";
                // An error class from another file extends Error, also when this file never names it.
                usedPreludeProducts.add("Error");
                catchBody = List.of(new Ast.ExprStmt(new Ast.RuntimeCallExpr("throw",
                        List.of(new Ast.NameExpr(errorName)))));
                for (CatchClause clause : clauses.reversed()) {
                    if (clause.name().startsWith("$")) {
                        catchBody = clause.body();
                        continue;
                    }
                    Ast.TypeRef type = clause.type() == null ? Ast.TypeRef.simple("Error") : clause.type();
                    catchBody = List.of(new Ast.IfStmt(List.of(new Ast.IfBranch(new Ast.TypeTestExpr(
                            new Ast.NameExpr(errorName), type, clause.name()), clause.body())), catchBody));
                }
            }
            if (value) catchBody = catchValueBody(catchBody);
        }

        List<Ast.Stmt> finallyBody = List.of();
        if (match(FINALLY)) {
            if (!braced && check(LBRACE)) {
                throw error(peek(), "keyword try finally body cannot use braces; use end");
            }
            finallyBody = braced ? parseBlock() : parseTryKeywordBody(END);
            if (!braced && (check(CATCH) || check(FINALLY))) {
                throw error(peek(), "catch must precede finally; at most one finally is allowed");
            }
        }
        if (!braced) consume(END, "expected 'end' to close keyword try");
        return new Ast.TryStmt(body, errorName, catchBody, finallyBody);
    }

    /** One `catch (...) body`. The type is null when it handles every error. */
    private record CatchClause(Ast.TypeRef type, String name, List<Ast.Stmt> body) {}

    /** A catch without braces after a braced one belongs to the keyword try around both. */
    private boolean isBracedCatch() {
        int at = current;
        while (at < tokens.size() && tokens.get(at).type() != RPAREN && tokens.get(at).type() != EOF) at++;
        return at + 1 < tokens.size() && tokens.get(at + 1).type() == LBRACE;
    }

    private CatchClause parseCatchClause(boolean braced) {
        consume(CATCH, "expected catch");
        consume(LPAREN, "expected '(' after catch");
        Ast.TypeRef type = null;
        String name;
        if (check(RPAREN)) {
            // An unspellable internal binder ensures catch() never makes
            // an exception variable visible to user code.
            name = "$catch_ignored";
        } else if (check(IDENT) && checkNext(RPAREN)) {
            name = advance().lexeme();
        } else {
            type = parseTypeRef();
            if (type.equals(Ast.TypeRef.simple("Error"))) type = null;
            name = consume(IDENT, "expected a name after the error type of catch").lexeme();
        }
        consume(RPAREN, "expected ')' after catch binding");
        if (!braced && check(LBRACE)) {
            throw error(peek(), "keyword try catch body cannot use braces; use end");
        }
        return new CatchClause(type, name, braced ? parseBlock() : parseTryKeywordBody(CATCH, FINALLY, END));
    }

    private List<Ast.Stmt> parseTryKeywordBody(Token.Type... stops) {
        localTypeScopes.push(new java.util.HashSet<>());
        try {
            return parseUntil(stops);
        } finally {
            localTypeScopes.pop();
        }
    }

    private List<Ast.Stmt> parseUntil(Token.Type... terminators) {
        List<Ast.Stmt> body = new ArrayList<>();
        boolean outerArm = insideKeywordArm;
        insideKeywordArm = false;
        for (Token.Type terminator : terminators) {
            if (terminator == RBRACE) { insideKeywordArm = false; break; }
            if (terminator == FI) insideKeywordArm = true;
        }
        try {
            outer: while (!check(EOF)) {
                for (Token.Type terminator : terminators) if (check(terminator)) break outer;
                body.add(parseStatement());
            }
        } finally {
            insideKeywordArm = outerArm;
        }
        return body;
    }

    public Ast.Expr parseExpression() { return parseAssignment(); }

    /**
     * `<<<=`, `>>>=` or `ashr=` at the current position (atto-spec
     * bitwise-and-stream-operators-v1). The lexer keeps `<=`/`>=` whole, so
     * the operators are adjacent `<` `<` `<=`, `>` `>` `>=` and `ashr` `=`.
     * Returns the shift operator, or null.
     */
    private String checkCompoundShift() {
        if (current + 1 >= tokens.size()) return null;
        Token first = tokens.get(current);
        Token second = tokens.get(current + 1);
        if (first.type() == IDENT && first.lexeme().equals("ashr")
                && second.type() == EQUAL && adjacent(first, second)) return "ashr";
        if (current + 2 >= tokens.size()) return null;
        Token third = tokens.get(current + 2);
        if (!adjacent(first, second) || !adjacent(second, third)) return null;
        if (first.type() == LT && second.type() == LT && third.type() == LTE) return "<<<";
        if (first.type() == GT && second.type() == GT && third.type() == GTE) return ">>>";
        return null;
    }

    /** `key := value` at the current token. The name on the left is the key itself and is never looked up. */
    private Ast.Expr parsePair() {
        Ast.Expr key = new Ast.LiteralExpr(advance().lexeme());
        consume(COLON_ASSIGN, "expected ':=' after the key of a pair");
        if (inlinePairLiteral()) throw pairChain();
        Ast.Expr value = parsePipeline();
        if (check(COLON_ASSIGN) || check(FAT_ARROW)) throw pairChain();
        return newPair(List.of(), List.of(key, value));
    }

    private IllegalArgumentException pairChain() {
        return error(peek(), "E_PAIR_CHAIN: put parentheses around one of the pairs; ':=' does not chain");
    }

    /** The built-in pair, also where a file has its own type called Pair. */
    private Ast.NewExpr newPair(List<Ast.TypeRef> arguments, List<Ast.Expr> items) {
        String product = shadowedOfTypes.contains(PAIR) ? HIDDEN_PAIR : PAIR;
        usedPreludeProducts.add(product);
        return new Ast.NewExpr(new Ast.TypeRef(product, arguments, arguments.isEmpty()), items);
    }

    private Ast.Expr parseAssignment() {
        if (inlinePairLiteral()) return parsePair();
        Ast.Expr expr = parsePipeline();
        if (check(COLON_ASSIGN)) {
            throw error(peek(), "E_PAIR_KEY: the left side of ':=' is a name or a string literal");
        }
        rejectUnsupportedActorPipeline();
        String compound = checkCompoundShift();
        if (compound != null) {
            // `x op= n` is exactly `x = x op n` on a named local; the ordinary
            // assignment mutability and int shift checks apply.
            Token at = peek();
            current += compound.equals("ashr") ? 2 : 3;
            if (!(expr instanceof Ast.NameExpr name)) {
                throw error(at, "compound shift assignment requires a named local");
            }
            return new Ast.AssignExpr(expr,
                    new Ast.BinaryExpr(compound, new Ast.NameExpr(name.name()), parseAssignment()));
        }
        if (match(EQUAL)) {
            if (!(expr instanceof Ast.NameExpr) && !(expr instanceof Ast.MemberExpr) && !(expr instanceof Ast.IndexExpr)) {
                throw error(previous(), "assignment target must be a local, field, or index");
            }
            if (expr instanceof Ast.NameExpr local) throw error(previous(), oldLocalWrite(local.name()));
            return new Ast.AssignExpr(expr, parseAssignment());
        }
        if (compoundAssignmentAhead()) {
            // `x op= e` is `x = x op e` for a side-effect-free local or field target.
            Token op = advance();
            advance(); // '='
            if (!(expr instanceof Ast.NameExpr) && !(expr instanceof Ast.MemberExpr)) {
                throw error(op, "compound assignment target must be a local or field");
            }
            return new Ast.AssignExpr(expr, new Ast.BinaryExpr(op.lexeme(), expr, parseAssignment()));
        }
        return expr;
    }

    /** `+=`, `-=`, `*=`, `/=` with no space between the operator and '='. */
    private boolean compoundAssignmentAhead() {
        if (current + 1 >= tokens.size()) return false;
        Token op = tokens.get(current);
        Token eq = tokens.get(current + 1);
        return (op.type() == PLUS || op.type() == MINUS || op.type() == STAR || op.type() == SLASH)
                && eq.type() == EQUAL && adjacent(op, eq);
    }

    /**
     * Value pipelines currently execute as eager calls, but retain their
     * syntax provenance for future typed lifting. Do not infer a pipeline
     * from an ordinary stage(Future) call. The leading value is evaluated
     * once as the first argument. Namespace combinators
     * (Option.map, Result.map_err, etc.) lower to receiver members so that
     * the normal sum-type checker and ownership rules apply unchanged.
     */
    private Ast.Expr parsePipeline() {
        Ast.Expr value = parseConditional();
        int stages = 0;
        while (true) {
            if (isContextualIdentifier("pipe") && sourcePipeInput(value)) {
                List<Ast.Expr> operands = new ArrayList<>();
                while (isContextualIdentifier("pipe")) {
                    Token operator = advance();
                    consumeActorOperatorBang(operator, "E_PIPE_BANG_BOUNDARY");
                    if (operands.size() >= 32) throw error(operator, "actor pipeline exceeds 32 operands");
                    operands.add(parseConditional());
                }
                return new Ast.RuntimeCallExpr("$source_actor_pipe", List.copyOf(operands));
            }
            rejectUnsupportedActorPipeline();
            if (!match(PIPE_FORWARD)) break;
            Token operator = previous();
            if (++stages > 128) {
                throw error(operator, "pipeline exceeds 128 stages");
            }
            if (canonicalAttoSource && check(FNC) && checkNext(IDENT)) {
                value = parseClosedNamedPipelineStage(value);
                continue;
            }
            // Subject-elided conditional stages share the ordinary checked
            // expression nodes. Do not substitute or repeat the receiver.
            if (canonicalAttoSource && match(IF, IFNOT, UNLESS)) {
                Token.Type introducer = previous().type();
                Ast.Expr predicate = parsePipelinePredicate(value);
                if (introducer != IF) predicate = new Ast.UnaryExpr("!", predicate);
                consume(THEN, "pipeline if requires 'then' after its receiver predicate");
                value = parseValueIfElse(predicate, parseConditionalValueArm());
                continue;
            }
            Ast.TypeRef leadingResult = tryLeadingLambdaResult();
            if (leadingResult != null) {
                Ast.LambdaExpr lambda = parsePipeLambda(false, true, leadingResult);
                value = new Ast.CallExpr(lambda, List.of(), false, List.of(value),
                        Ast.CallOrigin.VALUE_PIPE_ARGUMENT);
                continue;
            }
            if (canonicalAttoSource && (check(QUESTION) || pipelinePredicateStarts())) {
                value = parsePipelinePredicate(value);
                if (match(QUESTION)) {
                    Ast.Expr yes = check(LBRACE)
                            ? parseSingleResultTernaryBlock() : parseAssignment();
                    consume(COLON, "expected ':' in pipeline ternary");
                    Ast.Expr no = check(LBRACE)
                            ? parseSingleResultTernaryBlock() : parseConditional();
                    value = new Ast.ConditionalExpr(value, yes, no);
                    if (strictStaticTemplateKeys) strictValues.add(value);
                }
                continue;
            }
            // A match stage consumes the accumulated expression as its subject.
            // Reuse the normal match AST, including its type and ownership checks.
            if (match(MATCH)) {
                value = parseValueMatch(value);
                continue;
            }
            // Bare await is the ordinary prefix operator with its operand
            // supplied by the accumulated pipeline value, not std.await.
            if (match(AWAIT)) {
                if (check(LPAREN) || check(LT)) {
                    throw error(peek(), "pipeline await takes only the left-hand value");
                }
                value = new Ast.AwaitExpr(value);
                continue;
            }
            // std.await is a *unary*, compiler-owned suspension stage, not a
            // callable value, factory, or Future.map/flat_map. Reuse the same
            // checked AwaitExpr as the prefix keyword. Its origin flag lets
            // the checker reject shadowing of the reserved core namespace.
            if (isContextualIdentifier("std") && checkNext(DOT)
                    && current + 2 < tokens.size()
                    && tokens.get(current + 2).type() == AWAIT) {
                advance(); // std
                advance(); // .
                advance(); // await
                if (check(LPAREN) || check(LT)) {
                    throw error(peek(), "std.await is a unary pipeline adapter, not a callable factory");
                }
                value = new Ast.AwaitExpr(value, true);
                continue;
            }
            // A bare lambda stage uses the existing lambda AST. Parse its
            // expression body below pipeline precedence so the next top-level
            // |> starts the NEXT stage, not part of this lambda body.
            // Parentheses allow a nested pipeline in the lambda expression.
            Ast.Expr stage;
            if (check(ARROW)) {
                stage = parseZeroArityArrow(true);
            } else if (check(PIPE)) {
                stage = parsePipeLambda(false, true);
            } else if (check(NLEX) && checkNext(PIPE)) {
                advance();
                stage = parsePipeLambda(true, true);
            } else {
                stage = parsePostfix();
            }
            if (stage instanceof Ast.CallExpr call) {
                if (call.callee() instanceof Ast.MemberExpr member
                        && member.receiver() instanceof Ast.NameExpr namespace
                        && (namespace.name().equals("Option") || namespace.name().equals("Result"))) {
                    value = new Ast.CallExpr(new Ast.MemberExpr(value, member.member()),
                            call.typeArguments(), call.typeArgumentsPresent(),
                            call.arguments(), Ast.CallOrigin.VALUE_PIPE_RECEIVER);
                } else if (isPipelineCallable(call.callee())) {
                    List<Ast.Expr> args = new ArrayList<>();
                    args.add(value);
                    args.addAll(call.arguments());
                    value = new Ast.CallExpr(call.callee(), call.typeArguments(),
                            call.typeArgumentsPresent(), args, Ast.CallOrigin.VALUE_PIPE_ARGUMENT);
                } else {
                    throw error(operator, "pipeline stage must call a named function or Option/Result combinator");
                }
            } else if (isPipelineCallable(stage)) {
                value = new Ast.CallExpr(stage, List.of(), false, List.of(value),
                        Ast.CallOrigin.VALUE_PIPE_ARGUMENT);
            } else {
                throw error(operator, "pipeline stage must be a named callable");
            }
        }
        if (check(PIPE_REVERSE) && stages > 0) {
            throw error(peek(), "E_PIPE_DIRECTION: mixing '|>' and '<|' without parentheses is ambiguous");
        }
        // Reverse functional application is right-associative:
        // f <| g <| value == f(g(value)). Unlike 'rpipe', this is one-value
        // callable composition, not a continuous actor/stream connection.
        if (match(PIPE_REVERSE)) {
            List<Ast.Expr> reverseStages = new ArrayList<>();
            Token operator = previous();
            reverseStages.add(value);
            while (true) {
                if (reverseStages.size() > 128) {
                    throw error(operator, "reverse functional pipeline exceeds 128 stages");
                }
                Ast.Expr right = parseConditional();
                if (match(PIPE_REVERSE)) {
                    reverseStages.add(right);
                    operator = previous();
                    continue;
                }
                if (check(PIPE_FORWARD)) {
                    throw error(peek(), "E_PIPE_DIRECTION: mixing '<|' and '|>' without parentheses is ambiguous");
                }
                for (int i = reverseStages.size() - 1; i >= 0; i--) {
                    Ast.Expr callable = reverseStages.get(i);
                    if (callable instanceof Ast.CallExpr call) {
                        // Exact forward-pipe Option/Result receiver lowering:
                        // preserve the tagged-sum value and the original
                        // typechecker, ownership and exception effect gates.
                        // Never auto-unwrap Err or None while reversing syntax.
                        if (call.callee() instanceof Ast.MemberExpr member
                                && member.receiver() instanceof Ast.NameExpr namespace
                                && (namespace.name().equals("Option")
                                    || namespace.name().equals("Result"))) {
                            right = new Ast.CallExpr(new Ast.MemberExpr(right, member.member()),
                                    call.typeArguments(), call.typeArgumentsPresent(),
                                    call.arguments(), Ast.CallOrigin.VALUE_PIPE_RECEIVER);
                        } else if (isPipelineCallable(call.callee())) {
                            List<Ast.Expr> args = new ArrayList<>();
                            args.add(right);
                            args.addAll(call.arguments());
                            right = new Ast.CallExpr(call.callee(), call.typeArguments(),
                                    call.typeArgumentsPresent(), args, Ast.CallOrigin.VALUE_PIPE_ARGUMENT);
                        } else {
                            throw error(operator, "reverse pipeline requires a named callable or Option/Result combinator");
                        }
                    } else if (isPipelineCallable(callable)) {
                        right = new Ast.CallExpr(callable, List.of(), false, List.of(right),
                                Ast.CallOrigin.VALUE_PIPE_ARGUMENT);
                    } else {
                        throw error(operator, "reverse pipeline stage must be a named callable");
                    }
                }
                value = right;
                break;
            }
        }
        return value;
    }

    private static boolean sourcePipeInput(Ast.Expr value) {
        return value instanceof Ast.CallExpr call && !call.typeArgumentsPresent() && call.arguments().isEmpty()
                && call.callee() instanceof Ast.MemberExpr stream && stream.member().equals("stream")
                && stream.receiver() instanceof Ast.MemberExpr in && in.member().equals("in")
                && in.receiver() instanceof Ast.NameExpr stdio && stdio.name().equals("stdio");
    }

    private void rejectUnsupportedActorPipeline() {
        if (!isContextualIdentifier("pipe") && !isContextualIdentifier("rpipe")) return;
        Token operator = advance();
        consumeActorOperatorBang(operator, "E_PIPE_BANG_BOUNDARY");
        throw error(operator, "E_PIPE_BACKEND_UNSUPPORTED: continuous actor pipeline 'pipe' "
                + "flows left-to-right and 'rpipe' flows right-to-left; typed ports, bounded "
                + "transport, checked completion and supervisor lowering are required");
    }

    private void consumeActorOperatorBang(Token operator, String diagnostic) {
        if (!check(BANG) || !adjacent(operator, peek())) return;
        Token bang = advance();
        Token suffix = peek();
        if (!suffix.lexeme().isEmpty() && adjacent(bang, suffix)) {
            int first = suffix.lexeme().codePointAt(0);
            if (Character.isLetterOrDigit(first) || first == '_' || first == '!') {
                throw error(bang, diagnostic + ": '" + operator.lexeme()
                        + "!' requires a token boundary");
            }
        }
    }

    private boolean pipelinePredicateStarts() {
        return check(IS) || check(LT) || check(LTE) || check(GT) || check(GTE)
                || check(EQ) || check(EQUAL_EQUAL) || check(NEQ) || check(BANG_EQUAL);
    }

    private Ast.Expr parsePipelinePredicate(Ast.Expr receiver) {
        if (match(IS)) {
            // In receiver position only, 'is int' is short for 'is type int'.
            // Parse a type atom, not a postfix optional type: the next '?' is
            // the ternary operator. Compound types can be parenthesized.
            match(TYPE);
            Ast.TypeRef target = parseTypeAtom();
            return new Ast.TypeTestExpr(receiver, target, null);
        }
        if (match(LT, LTE, GT, GTE)) {
            String op = previous().lexeme();
            return new Ast.BinaryExpr(op, receiver, parseShift());
        }
        if (match(EQ)) return new Ast.BinaryExpr("eq", receiver, parseComparison());
        if (match(EQUAL_EQUAL)) return new Ast.BinaryExpr("==", receiver, parseComparison());
        if (match(NEQ)) return new Ast.BinaryExpr("neq", receiver, parseComparison());
        if (match(BANG_EQUAL)) return new Ast.BinaryExpr("!=", receiver, parseComparison());
        return receiver;
    }

    /**
     * First named-expression convergence slice. Reuse the existing typed
     * recursive local lambda binding and ordinary value-pipeline invocation.
     * The upstream is an argument of the wrapper, never a captured AST or a
     * repeated expression. The self-name exists only in the wrapper scope.
     * This is not a direct/AOT allocation-elision or escaping-closure proof.
     */
    private Ast.Expr parseClosedNamedPipelineStage(Ast.Expr upstream) {
        Token start = consume(FNC, "expected fnc");
        String name = consume(IDENT, "expected named pipeline function").lexeme();
        consume(LPAREN, "expected '(' after named function");
        List<Ast.Param> parameters = withoutDefaults(parseParametersUntil(RPAREN), "a pipeline function");
        consume(RPAREN, "expected ')' after named function parameters");
        Ast.TypeRef integer = Ast.TypeRef.simple("int");
        if (parameters.size() != 1 || !integer.equals(parameters.getFirst().type())
                || parameters.getFirst().mutable() || parameters.getFirst().structural()
                || parameters.getFirst().name().equals(name)) {
            throw error(start, "E_NAMED_STAGE_PROFILE: requires one immutable int parameter distinct from the self-name");
        }
        if (!match(COLON, ARROW)) {
            throw error(peek(), "E_RETURN_ANNOTATION: named function requires explicit int result");
        }
        if (!integer.equals(parseTypeRef()) || !check(LBRACE)) {
            throw error(peek(), "E_NAMED_STAGE_PROFILE: requires explicit int result and braced body");
        }
        List<Ast.Stmt> body = parseBlock();
        String parameter = parameters.getFirst().name();
        if (body.size() != 1 || !(body.getFirst() instanceof Ast.ReturnStmt returned)
                || returned.value() == null
                || !closedNamedStageValue(returned.value(), parameter, name, 0)) {
            throw error(start, "E_NAMED_STAGE_PROFILE: only closed scalar returns and direct lexical self-calls are admitted");
        }
        // The lexer cannot spell '$' as an ordinary identifier. Keep the
        // internal upstream slot out of the source namespace.
        String slot = "$named_stage_upstream";
        Ast.LambdaExpr recursive = new Ast.LambdaExpr(parameters, null, body, false, integer);
        Ast.BindingStmt binding = new Ast.BindingStmt(Ast.BindingKind.CONST,
                Ast.TypeRef.functionType(List.of(integer), integer), name, recursive);
        Ast.ReturnStmt invoke = new Ast.ReturnStmt(new Ast.CallExpr(new Ast.NameExpr(name),
                List.of(new Ast.NameExpr(slot))));
        Ast.LambdaExpr wrapper = new Ast.LambdaExpr(
                List.of(new Ast.Param(integer, slot, false, false)), null,
                List.of(binding, invoke), false, integer);
        return new Ast.CallExpr(wrapper, List.of(), false, List.of(upstream),
                Ast.CallOrigin.VALUE_PIPE_ARGUMENT);
    }

    // Closed before introducing the binding: neither a free reference nor
    // another source callable may accidentally resolve in the synthetic scope.
    private static boolean closedNamedStageValue(
            Ast.Expr expression, String parameter, String self, int depth) {
        if (depth >= 64) return false;
        if (expression instanceof Ast.LiteralExpr literal) return literal.value() instanceof Long;
        if (expression instanceof Ast.NameExpr variable) return variable.name().equals(parameter);
        if (expression instanceof Ast.UnaryExpr unary) {
            return (unary.operator().equals("-") || unary.operator().equals("+"))
                    && closedNamedStageValue(unary.operand(), parameter, self, depth + 1);
        }
        if (expression instanceof Ast.BinaryExpr binary) {
            return (binary.operator().equals("+") || binary.operator().equals("-")
                    || binary.operator().equals("*") || binary.operator().equals("/"))
                    && closedNamedStageValue(binary.left(), parameter, self, depth + 1)
                    && closedNamedStageValue(binary.right(), parameter, self, depth + 1);
        }
        if (expression instanceof Ast.CallExpr call) {
            return call.origin() == Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent()
                    && call.callee() instanceof Ast.NameExpr target && target.name().equals(self)
                    && call.arguments().size() == 1
                    && closedNamedStageValue(call.arguments().getFirst(), parameter, self, depth + 1);
        }
        if (expression instanceof Ast.MatchExpr matched) {
            if (matched.arms().size() > 64 || (matched.resultType() != null
                    && !Ast.TypeRef.simple("int").equals(matched.resultType()))
                    || !closedNamedStageValue(matched.subject(), parameter, self, depth + 1)) {
                return false;
            }
            for (Ast.MatchValueArm arm : matched.arms()) {
                if (!(arm.pattern() instanceof Ast.WildcardPattern)
                        && !(arm.pattern() instanceof Ast.LiteralPattern literal && literal.value() instanceof Long)) {
                    return false;
                }
                if (arm.guard() != null || !arm.prefixStatements().isEmpty()
                        || !closedNamedStageValue(arm.value(), parameter, self, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private boolean isPipelineCallable(Ast.Expr stage) {
        // The linked checker must resolve a qualified stage as a static module
        // function. Merely spelling a member expression does not turn an
        // arbitrary dynamic receiver into a functional pipeline target.
        return stage instanceof Ast.NameExpr || stage instanceof Ast.LambdaExpr
                || stage instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr namespace
                && pipelineNamespaceAliases.contains(namespace.name());
    }

    /** Canonical value if shares the checked conditional-expression AST. */
    private Ast.Expr parseValueIf(Token.Type introducer) {
        Ast.Expr predicate = parseCondition();
        Ast.Expr condition = introducer == IF ? predicate : new Ast.UnaryExpr("!", predicate);
        consume(THEN, "value-producing 'if' requires 'then'");
        return parseValueIfElse(condition, parseConditionalValueArm());
    }

    private Ast.Expr parseValueIfElse(Ast.Expr condition, Ast.Expr whenTrue) {
        List<Ast.Expr> predicates = new ArrayList<>();
        List<Ast.Expr> values = new ArrayList<>();
        predicates.add(condition);
        values.add(whenTrue);
        while (match(ELSEIF)) {
            if (predicates.size() >= 127) {
                throw error(previous(), "E_VALUE_ARM: value if exceeds 128 total arms");
            }
            predicates.add(parseCondition());
            consume(THEN, "value-producing 'elif' requires 'then'");
            values.add(parseConditionalValueArm());
        }
        consume(ELSE, "value-producing 'if' requires an 'else' value; use 'do if' for statements");
        Ast.Expr result = parseConditionalValueArm();
        consume(FI, "expected 'fi' to close value-producing 'if'");
        for (int i = predicates.size() - 1; i >= 0; i--) {
            result = new Ast.ConditionalExpr(predicates.get(i), values.get(i), result);
        }
        if (strictStaticTemplateKeys) strictValues.add(result);
        return result;
    }

    private Ast.Expr parseConditionalValueArm() {
        if (pureConditionals || (!check(RETURN) && !check(CARET)
                && (strictStaticTemplateKeys || isBindingKind(peek().type()) || check(AT))))
            return parsePureValueArm(null);
        boolean explicitResult = match(RETURN, CARET);
        if (check(BREAK) || check(CONTINUE) || check(DO) || check(SEMICOLON)
                || check(VOID) || check(FI) || check(ELSE)) {
            throw error(peek(), "value-producing 'if' branch must produce a value; use 'do if' for imperative control flow");
        }
        Ast.Expr value = parseExpression();
        if (explicitResult) match(SEMICOLON);
        else if (check(SEMICOLON) || check(COMMA)) return parsePureValueArm(value);
        return value;
    }

    /** Bindings and expressions that end in the value of the arm; {@code first} is already read. */
    private Ast.Expr parsePureValueArm(Ast.Expr first) {
        List<Ast.Stmt> prefix = new ArrayList<>();
        while (true) {
            if (first == null && (isBindingKind(peek().type()) || check(AT))) {
                Ast.Stmt local = parseStatement();
                if (!(local instanceof Ast.BindingStmt b) || b.kind() == Ast.BindingKind.LET
                        || (b.kind() == Ast.BindingKind.CONST && b.mutableReferent()) || b.initializer() == null) {
                    throw error(previous(), "E_IF_EFFECT: expected immutable initialized binding");
                }
                prefix.add(local);
                continue;
            }
            if (first == null && (check(RETURN) || check(CARET) || check(DO) || check(FI)
                    || check(ELSE) || check(ELSEIF))) {
                throw error(peek(), "E_VALUE_ARM: expected implicit final expression");
            }
            if (first == null && explicitLocalUpdateHere()) {
                throw error(peek(), "E_IF_EFFECT: a value branch cannot change a variable with 'set'");
            }
            Ast.Expr value = first == null ? parseExpression() : first;
            first = null;
            boolean comma = match(COMMA);
            boolean semi = !comma && match(SEMICOLON);
            if (check(ELSEIF) || check(ELSE) || check(FI)) {
                if (comma) throw error(previous(), "E_VALUE_ARM: missing value after comma");
                if (prefix.isEmpty()) return value;
                // Reuse the lexical scope and ordered prefix of a single exhaustive match.
                var arm = new Ast.MatchValueArm(new Ast.WildcardPattern(), null, prefix, value);
                return new Ast.MatchExpr(new Ast.LiteralExpr(true), List.of(arm));
            }
            if (!semi && !comma) throw error(peek(), "E_VALUE_ARM: expected separator or arm end");
            prefix.add(new Ast.ExprStmt(value));
        }
    }

    /** {@code a..b} or {@code a..=b}: below logical-or, above the ternary, and not chainable. */
    private Ast.Expr parseLoopRange(Ast.Expr first, int start) {
        Token dots = advance();
        if (start != loopIterableStart)
            throw error(dots, "a range is supported only as the iterable of a 'for' loop, as in 'for x in 1..5'");
        boolean inclusive = check(EQUAL) && adjacent(dots, peek()) && match(EQUAL);
        Ast.Expr last = parseLogicalOr();
        if (check(RANGE_DOTS)) throw error(peek(), "non_associative_range: ranges cannot be chained");
        loopRange = new RangeBounds(first, last, inclusive);
        return first;
    }

    private Ast.Expr parseConditional() {
        int start = current;
        Ast.Expr condition = parseLogicalOr();
        if (check(RANGE_DOTS)) return parseLoopRange(condition, start);
        if (!match(QUESTION)) return condition;
        Ast.Expr whenTrue = canonicalAttoSource && check(LBRACE)
                ? parseSingleResultTernaryBlock() : parseAssignment();
        consume(COLON, "expected ':' in ternary expression");
        Ast.Expr whenFalse = canonicalAttoSource && check(LBRACE)
                ? parseSingleResultTernaryBlock() : parseConditional();
        var result = new Ast.ConditionalExpr(condition, whenTrue, whenFalse);
        if (strictStaticTemplateKeys) strictValues.add(result);
        return result;
    }

    // A single explicit result needs no lexical bindings or closure. General
    // statement sequences remain unsupported until lexical block lowering.
    private Ast.Expr parseSingleResultTernaryBlock() {
        consume(LBRACE, "expected ternary arm block");
        if (check(RBRACE)) {
            throw error(peek(), "E_VALUE_ARM: empty ternary block requires a value");
        }
        if (!match(RETURN, CARET)) {
            throw error(peek(), "E_VALUE_ARM: ternary block requires explicit return or ^; "
                    + "multi-statement arms require lexical value-block lowering");
        }
        Ast.Expr result = parseExpression();
        match(SEMICOLON);
        consume(RBRACE, "E_VALUE_ARM: single-result ternary block requires closing '}'");
        return result;
    }

    private Ast.Expr parseLogicalOr() {
        Ast.Expr expr = parseLogicalAnd();
        while (current != delimitedSubjectEnd && !isChannelCallbackDelimiter()
                && (matchAdjacentPair(PIPE) || matchOperatorWord("or"))) {
            expr = new Ast.BinaryExpr("||", expr, parseLogicalAnd());
        }
        return expr;
    }

    private boolean isChannelCallbackDelimiter() {
        return current + 2 < tokens.size()
                && tokens.get(current).type() == PIPE
                && tokens.get(current + 1).type() == PIPE
                && tokens.get(current + 2).type() == ARROW
                && adjacent(tokens.get(current), tokens.get(current + 1));
    }

    private Ast.Expr parseLogicalAnd() {
        Ast.Expr expr = parseBitwiseOr();
        while (matchAdjacentPair(AMP) || matchOperatorWord("and")) {
            expr = new Ast.BinaryExpr("&&", expr, parseBitwiseOr());
        }
        return expr;
    }

    private Ast.Expr parseBitwiseOr() {
        Ast.Expr expr = parseBitwiseXor();
        while (current != delimitedSubjectEnd && !isChannelCallbackDelimiter() && matchSingleOperator(PIPE)) {
            Token operator = previous();
            Ast.Expr right = parseBitwiseXor();
            // Distinct from legacy integer/conditional bitwise OR and from
            // functional |>; until v3 actor graph lowering is executable,
            // symbolic spawn-to-spawn pipes must fail at the compiler
            // boundary, not become an untyped scalar BinaryExpr.
            if (isActorSpawnExpression(expr) || isActorSpawnExpression(right)) {
                throw error(operator, "actor pipeline '|' requires typed emit, "
                        + "owned actor graph and bounded mailbox lowering; not yet enabled");
            }
            expr = new Ast.BinaryExpr("|", expr, right);
        }
        return expr;
    }

    private static boolean isActorSpawnExpression(Ast.Expr value) {
        return value instanceof Ast.RuntimeCallExpr call
                && call.operation().equals("spawn");
    }

    /**
     * Integer bitwise XOR (atto-spec ch. 16 / bitwise-and-stream-operators-v1,
     * owner decision 2026-11-20): {@code bit_or = bit_xor { "|" bit_xor }},
     * {@code bit_xor = bit_and { "^^" bit_and }}. Only an adjacent double
     * caret is recognized; a single infix '^' stays reserved. Boolean XOR is
     * the explicit {@code Xor(bool, bool)} call, never {@code ^^}.
     */
    private Ast.Expr parseBitwiseXor() {
        Ast.Expr expr = parseBitwiseAnd();
        while (matchAdjacentPair(CARET)) {
            expr = new Ast.BinaryExpr("^^", expr, parseBitwiseAnd());
        }
        if (matchSingleOperator(CARET)) throw error(previous(),
                "'^' is reserved and is not AttoLang source syntax; use a ^^ b or Integer.bit_xor(a, b)");
        return expr;
    }

    private Ast.Expr parseBitwiseAnd() {
        Ast.Expr expr = parseEquality();
        while (matchSingleOperator(AMP)) expr = new Ast.BinaryExpr("&", expr, parseEquality());
        return expr;
    }

    private static final java.util.Set<String> IS_TYPE_TEST_NAMES = java.util.Set.of(
            "int", "string", "bool", "float", "decimal", "byte", "char", "Any");

    /**
     * Canonical `value is int` / `value is Shape` is a runtime type test; the
     * historical identity spelling `a is b` remains for value operands.
     */
    private boolean isTypeTestAfterIs() {
        if (current + 1 >= tokens.size()) return false;
        Token next = tokens.get(current + 1);
        if (next.type() != IDENT) return false;
        String name = next.lexeme();
        if (IS_TYPE_TEST_NAMES.contains(name)) return true;
        if (!isCapitalized(name)) return false;
        if (current + 2 >= tokens.size()) return true;
        Token.Type after = tokens.get(current + 2).type();
        return after != DOT && after != LPAREN;
    }

    private Ast.Expr parseEquality() {
        Ast.Expr expr = parseComparison();
        while (true) {
            String op;
            if (match(EQ)) op = "eq";
            else if (match(EQUAL_EQUAL)) op = "==";
            else if (match(NEQ)) op = "neq";
            else if (match(BANG_EQUAL)) op = "!=";
            else if (matchAdjacentBangEqKeyword()) op = "neq";
            else if (!suppressRefinementOperators && check(IS) && isTypeTestAfterIs()) {
                advance();
                Ast.TypeRef target = parseTypeRef();
                expr = new Ast.TypeTestExpr(expr, target, null);
                continue;
            }
            else if (!suppressRefinementOperators && match(IS)) op = "is";
            else break;
            expr = new Ast.BinaryExpr(op, expr, parseComparison());
        }
        return expr;
    }

    private Ast.Expr parseComparison() {
        Ast.Expr expr = parseShift();
        while (true) {
            if (checkIoReadBinder()) break; // `source >> val name;`, not `>` twice
            if (checkCompoundShift() != null) break; // `x <<<= n`, not a comparison
            if (match(LT, LTE, GT, GTE)) {
                String op = previous().lexeme();
                expr = new Ast.BinaryExpr(op, expr, parseShift());
                continue;
            }
            if (!suppressRefinementOperators && check(IS) && checkNext(TYPE)) {
                advance();
                consume(TYPE, "expected 'type' after 'is' in a nominal type test");
                Ast.TypeRef target = parseTypeRef();
                String binding = check(IDENT) && !peek().lexeme().equals("_") ? advance().lexeme() : null;
                expr = new Ast.TypeTestExpr(expr, target, binding);
                continue;
            }
            if (!suppressRefinementOperators && match(MATCHES)) {
                expr = new Ast.PatternTestExpr(expr, parsePattern());
                continue;
            }
            // In a condition head, `as let name when ...` ends the value.
            // Other `as T` uses retain ordinary checked-cast precedence.
            if (check(AS) && checkNext(LET)) {
                // Keep the earlier whole-head `as let name when predicate`
                // spelling; otherwise this is a value-preserving capture.
                if (current + 3 < tokens.size()
                        && tokens.get(current + 3).lexeme().equals("when")) break;
                advance();
                advance();
                String name = consume(IDENT, "capture requires a binding name").lexeme();
                expr = new Ast.CaptureExpr(expr, name);
                continue;
            }
            // The enclosing value-arm parser owns a trailing static result clause.
            // Other uses remain unsupported rather than becoming a checked cast.
            if (check(AS) && checkNext(LT)) break;
            if (!suppressRefinementOperators && match(AS)) {
                boolean optional = match(QUESTION);
                expr = new Ast.CastExpr(expr, parseTypeRef(),
                        optional ? Ast.CastMode.OPTIONAL : Ast.CastMode.CHECKED);
                continue;
            }
            break;
        }
        return expr;
    }

    private Ast.Expr parseShift() {
        Ast.Expr expr = parseAdditive();
        while (true) {
            String op;
            if (checkCompoundShift() != null) break; // `x <<<= n` belongs to parseAssignment
            if (matchAdjacentTriple(GT)) op = ">>>";
            else if (matchAdjacentTriple(LT)) op = "<<<";
            // Arithmetic (sign-filling) right shift is the contextual infix word
            // `ashr` (atto-spec bitwise-and-stream-operators-v1).
            else if (isContextualIdentifier("ashr")) { advance(); op = "ashr"; }
            // `source >> val name;` belongs to the enclosing statement.
            else if (checkIoReadBinder()) break;
            // `<<` and `>>` are channel I/O (Ast.IoShorthand), never shifts: the
            // statement parser desugars them and the checker rejects any other use.
            else if (matchAdjacentPair(LT)) op = "<<";
            else if (matchAdjacentPair(GT)) {
                // Canonical postfix channel read: `(ch >>)`.
                if (check(RPAREN)) {
                    expr = new Ast.ChannelOpExpr(Ast.ChannelOperation.READ,
                            Ast.WaitMode.BLOCKING, expr, null);
                    continue;
                }
                op = ">>";
            }
            else break;
            expr = new Ast.BinaryExpr(op, expr, parseAdditive());
        }
        return expr;
    }

    private Ast.Expr parseAdditive() {
        Ast.Expr expr = parseMultiplicative();
        while (!compoundAssignmentAhead() && match(PLUS, MINUS)) {
            String op = previous().lexeme();
            expr = new Ast.BinaryExpr(op, expr, parseMultiplicative());
        }
        return expr;
    }

    private Ast.Expr parseMultiplicative() {
        Ast.Expr expr = parseWithUpdate();
        while (!compoundAssignmentAhead() && match(STAR, SLASH, PERCENT)) {
            if (previous().type() == PERCENT) {
                throw error(previous(), "noncanonical '%' source operator: '%' is reserved; use named Integer.rem or Integer.mod");
            }
            if (previous().type() == PERCENT) throw error(previous(),
                    "'%' is reserved and is not AttoLang source syntax; use Integer.rem(a, b) or Integer.mod(a, b)");
            String op = previous().lexeme();
            expr = new Ast.BinaryExpr(op, expr, parseWithUpdate());
        }
        return expr;
    }

    /**
     * Immutable updates bind after unary rt copy/take, not inside the rt
     * operation. Thus 'rt copy p with {...}' parses as (rt copy p) with {...}.
     * Keep 'with' contextual so existing names remain valid without an update.
     */
    private Ast.Expr parseWithUpdate() {
        Ast.Expr expr = parseUnary();
        while (isContextualIdentifier("with") && checkNext(LBRACE)) {
            advance();
            consume(LBRACE, "expected '{' after with");
            List<Ast.WithField> changes = new ArrayList<>();
            if (check(RBRACE)) throw error(peek(), "with update requires at least one field");
            do {
                Token field = consume(IDENT, "expected field name in with update");
                consume(FAT_ARROW, "expected '=>' after with field name");
                changes.add(new Ast.WithField(field.lexeme(), parseExpression()));
            } while (match(COMMA) && !check(RBRACE));
            consume(RBRACE, "expected '}' after with fields");
            expr = new Ast.WithExpr(expr, changes);
        }
        return expr;
    }

    /** Detect removed collection-factory spellings only in expression
     * context; structural type and match parsing have separate entry paths.
     */
    private boolean isTildeAggregateConstructorHead() {
        if (!check(TILDE) || current + 2 >= tokens.size()
                || tokens.get(current + 1).type() != IDENT) return false;
        Token tilde = tokens.get(current);
        Token kind = tokens.get(current + 1);
        Token next = tokens.get(current + 2);
        // Whitespace is insignificant for a removed constructor call:
        // reject both ~tuple(...) and ~ tuple (...). A spaced '<' still
        // parses as comparison rather than a former generic witness.
        Token.Type suffix = next.type();
        if (suffix != LPAREN && (suffix != LT || !adjacent(kind, next))) return false;
        return switch (tokens.get(current + 1).lexeme()) {
            case "array", "tuple", "vector", "fixed_array", "fixed_list",
                    "list", "slice", "set", "map", "entry", "pair", "record" -> true;
            default -> false;
        };
    }

    private Ast.Expr parseBangOwnershipAlias() {
        // This is a contextual unary operator, not a macro and not a new
        // ownership semantic path. The lexer still emits IDENT / MUT / BANG.
        boolean mutableBorrow = check(MUT);
        if (mutableBorrow) advance();
        String operation = advance().lexeme();
        if (operation.equals("move")) operation = "take";
        Token marker = consume(BANG, "expected '!' attached to ownership operation");
        if (operation.equals("copy") && check(BANG) && adjacent(marker, peek())) {
            advance();
            operation = "copy!!";
        }
        // Canonical borrow! mut and compatibility mut borrow! lower to the
        // SAME checked &mut AST. 'mutfoo' remains an ordinary identifier.
        // The qualifier is consumed only after the complete attached verb!.
        if (operation.equals("borrow") && match(MUT)) {
            if (mutableBorrow) throw error(previous(), "duplicate mutable borrow qualifier");
            mutableBorrow = true;
        }
        // Check explicitly before descending into the operand. Otherwise a
        // malformed borrow! mut mut item can fail as unrelated unary syntax
        // and masquerade as a targeted borrow-checker negative test.
        if (mutableBorrow && check(MUT)) {
            throw error(peek(), "duplicate mutable borrow qualifier");
        }
        Ast.Expr operand = parseUnary(); // postfix binds more tightly than ownership
        return mutableBorrow ? new Ast.UnaryExpr("&mut", operand)
                : new Ast.RuntimeCallExpr(operation, List.of(operand));
    }

    private boolean hasBangOwnershipAlias() {
        // Only the operation verb must be adjacent to '!'. Whitespace after
        // '!' is valid; no ordinary identifier's trailing ! becomes a macro.
        int verbIndex = current;
        if (check(MUT)) {
            verbIndex++;
            if (verbIndex >= tokens.size() || tokens.get(verbIndex).type() != IDENT
                    || !tokens.get(verbIndex).lexeme().equals("borrow")) return false;
        } else if (!check(IDENT)) {
            return false;
        }
        String verb = tokens.get(verbIndex).lexeme();
        if (!verb.equals("copy") && !verb.equals("take") && !verb.equals("move")
                && !verb.equals("borrow") && !verb.equals("share")) return false;
        if (verbIndex + 1 >= tokens.size()) return false;
        Token marker = tokens.get(verbIndex + 1);
        return marker.type() == BANG && adjacent(tokens.get(verbIndex), marker);
    }

    private Ast.Expr parseUnary() {
        if (unaryNesting >= unaryNestingLimit) {
            throw error(peek(), "expression nesting exceeds parser budget");
        }
        unaryNesting++;
        try {
            return parseUnaryBody();
        } finally {
            unaryNesting--;
        }
    }

    private boolean looksLikeTypedTaskBlock() {
        return looksLikeTypedTaskSuffix(false);
    }

    private boolean looksLikeTypedTaskSuffix(boolean scheduling) {
        if (!checkNext(LT)) return false;
        int depth = 0;
        for (int i = current + 1; i < tokens.size() && i - current <= 256; i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LT) depth++;
            else if (type == GT && --depth == 0)
                return i + 1 < tokens.size() && (scheduling
                        ? tokens.get(i + 1).lexeme().equals("with")
                        : tokens.get(i + 1).type() == LBRACE);
            else if (type == SEMICOLON || type == LBRACE || type == RBRACE || type == EOF)
                return false;
        }
        return false;
    }

    private Ast.Expr parseUnaryBody() {
        if (hasBangOwnershipAlias()) return parseBangOwnershipAlias();
        // Expression `typeof value`: a runtime TypeInfo (name, to_string()).
        if (match(TYPEOF)) return new Ast.RuntimeCallExpr("typeof", List.of(parseUnary()));
        // Canonical prefix channel read: `(<< ch)` takes the next value out of ch.
        if (checkAdjacentPair(LT)) {
            advance();
            advance();
            return new Ast.ChannelOpExpr(Ast.ChannelOperation.READ, Ast.WaitMode.BLOCKING,
                    parseUnary(), null);
        }
        // Signed i64's negative endpoint requires magnitude 2^63, which
        // cannot be parsed as a positive Java long. Treat exactly that
        // token sequence as a single negative literal, without broadening
        // positive literal admission or accepting malformed separators.
        if (match(MINUS)) {
            if (check(INT) && isMinI64Magnitude(peek().lexeme())) {
                advance();
                return new Ast.LiteralExpr(Long.MIN_VALUE);
            }
            return new Ast.UnaryExpr("-", parseUnary());
        }
        // Former ~kind(...) collection constructors are invalid regardless of
        // whether canonical Type.of lowering exists in this backend.
        if (isTildeAggregateConstructorHead()) {
            String kind = tokens.get(current + 1).lexeme();
            String canonical = switch (kind) {
                case "fixed_array" -> "FixedArray";
                case "fixed_list" -> "FixedList";
                default -> Character.toUpperCase(kind.charAt(0)) + kind.substring(1);
            };
            throw error(peek(), "removed collection constructor; '~' is reserved for structural typing; use "
                    + canonical + ".of(...) to construct collections");
        }
        if (match(UNICODE_NOT)) return new Ast.UnaryExpr("!", parseUnary());
        // `not x` is `!x`, with the same precedence. Like the other operator
        // words, `not` is the operator only where it can be one.
        if (isNotOperator()) {
            advance();
            return new Ast.UnaryExpr("!", parseUnary());
        }
        if (match(BANG, PLUS)) return new Ast.UnaryExpr(previous().lexeme(), parseUnary());
        if (match(TILDE)) {
            Token sigil = previous();
            // Typed-empty ~<T>() was a constructor alias, not structural
            // syntax; explicit typed empties use Type.of<T>().
            if (check(LT) && adjacent(sigil, peek())) {
                throw error(peek(), "'~<T>()' collection constructors are removed; "
                        + "use the canonical Type.of<T>() spelling");
            }
            // The ordinary unary ~(expr) path is independent of collection
            // construction. Bare ~(field: value) or ~(key => value) used
            // to select implicit Record/Map construction; those are also
            // removed, because tilde must not manufacture aggregates.
            if (check(LPAREN)) {
                if (checkNext(RPAREN)) {
                    throw error(peek(), "empty '~()' cannot construct an aggregate; use Type.of(...)");
                }
                int first = current + 1;
                if (first < tokens.size() && tokens.get(first).type() == ELLIPSIS) {
                    throw error(peek(), "tilde aggregate spread constructors are removed; use Type.of(...)");
                }
                if (first + 1 < tokens.size()) {
                    Token.Type keyKind = tokens.get(first).type();
                    Token.Type separator = tokens.get(first + 1).type();
                    if ((keyKind == IDENT || keyKind == STRING) && separator == COLON
                            || separator == FAT_ARROW) {
                        throw error(peek(), "tilde Map/Record construction is removed; use Map.of(...) or Record.of(...)");
                    }
                }
                if (tildeHasTopLevelMapSeparator()) {
                    throw error(peek(), "tilde Map construction is removed; use Map.of(...)");
                }
            }
            return new Ast.UnaryExpr("~", parseUnary());
        }
        if (match(AMP)) {
            if (match(MUT)) {
                throw error(previous(),
                        "Oreslang does not use '&mut' for mutable borrowing (unary pointer syntax is not supported); use 'rt mut borrow value'");
            }
            throw error(previous(),
                    "Oreslang does not use '&' for borrowing (unary pointer syntax is not supported); use 'rt borrow value'");
        }
        if (match(AWAIT)) {
            // `await select { ... }` with expression arms waits for the winning
            // arm and evaluates it in place, so that arm's value may suspend.
            // Block arms fall through to the closed default-only task lowering.
            if (check(SELECT) && looksLikeStaticSelectValue(current + 1)) {
                int beforeSelect = current;
                advance();
                Ast.SelectExpr valueSelect = parseSelectValue(Ast.WaitMode.BLOCKING, parseSelectPolicy());
                if (valueSelect != null) return valueSelect;
                current = beforeSelect;
            }
            boolean typedSelect = check(SELECT) && checkNext(LT);
            Ast.Expr operand = parseUnary();
            if (operand instanceof Ast.DynamicSelectExpr selected
                    && selected.mode() == Ast.WaitMode.BLOCKING) {
                return new Ast.DynamicSelectExpr(Ast.WaitMode.BLOCKING,
                        selected.policy(), selected.cases(), true);
            }
            if (typedSelect && operand instanceof Ast.SelectExpr selected) {
                // Fuse only the immediately awaited selection. The winning arm
                // runs on this continuation, and may itself suspend.
                return new Ast.SelectExpr(new Ast.SelectStmt(Ast.WaitMode.BLOCKING,
                        selected.select().policy(), selected.select().arms(), false),
                        selected.armValues(), selected.armResultTypes(), selected.resultType());
            }
            // First direct callable-await slice: a closed zero-argument
            // integer lambda, invoked through ordinary checked call lowering.
            // Keep the outer await for effect checking and the existing int
            // identity path. Do not flatten callable-returned Futures or
            // grant suspension authority to a synchronous closure.
            if (operand instanceof Ast.LambdaExpr lambda
                    && lambda.parameters().isEmpty()
                    && lambda.expressionBody() != null
                    && isCountedScalarProjection(lambda.expressionBody(), "")) {
                operand = new Ast.CallExpr(lambda, List.of());
            }
            return new Ast.AwaitExpr(operand);
        }

        // A synchronous task is a caller-owned lexical value block, not a
        // scheduled child. Lower the admitted terminal-return slice through
        // the existing checked ARM_RESULT path (ownership, defer and resumable
        // caller control flow). Never create a TaskExpr or wrap it in Future.
        if (isContextualIdentifier("sync") && checkNext(IDENT)
                && tokens.get(current + 1).lexeme().equals("task")) {
            advance();
            advance();
            consume(LT, "sync task requires an explicit result type");
            Ast.TypeRef payload = parseTypeRef();
            consume(GT, "expected '>' after sync task result type");
            if (payload.name().equals("void")) {
                throw error(previous(), "E_SYNC_TASK_VOID_UNSUPPORTED: inline void task control flow is not yet admitted");
            }
            List<Ast.Stmt> body = parseBlock();
            if (body.isEmpty() || !(body.getLast() instanceof Ast.ReturnStmt returned)
                    || returned.value() == null) {
                throw error(previous(), "E_SYNC_TASK_RESULT: sync task requires a terminal return value");
            }
            List<Ast.Stmt> prefix = body.subList(0, body.size() - 1);
            if (inlineTaskHasEscapingTransfer(prefix, 0)) {
                throw error(previous(), "E_SYNC_TASK_CONTROL_TRANSFER: inline break/continue must target a task-local loop; yield requires dedicated lowering");
            }
            return lowerInlineConditionalReturns(prefix, returned.value(), payload, 0, false, false);
        }

        // Contextual names and generic calls remain distinct from task<T>.
        // Only an exactly empty scheduling profile can use the existing AST.
        if (check(IDENT) && peek().lexeme().equals("task")
                && (checkNext(LBRACE) || looksLikeTypedTaskBlock()
                    || (current + 1 < tokens.size() && tokens.get(current + 1).lexeme().equals("with"))
                    || looksLikeTypedTaskSuffix(true))) {
            advance();
            Ast.TypeRef payload = null;
            if (match(LT)) {
                payload = parseTypeRef();
                consume(GT, "expected '>' after task payload");
            }
            if (isContextualIdentifier("with")) {
                Token site = advance();
                if (!match(LBRACE) || !match(RBRACE)) {
                    throw error(site, "E_TASK_OPTIONS_UNSUPPORTED: nonempty task scheduling requires typed runtime admission");
                }
            }
            // Concrete payloads are validated recursively by the type checker;
            // an explicit task annotation must not infer unresolved arguments.
            if (payload != null && payload.inferArguments()) {
                throw error(previous(), "E_TASK_RETURN_TYPE: explicit task payload requires concrete type arguments");
            }
            return new Ast.TaskExpr(Ast.ExecutionDomain.CPU, parseBlock(), false,
                    false, false, null, null, List.of(), payload);
        }
        if (match(CPU, GPU)) {
            Token domainToken = previous();
            Ast.ExecutionDomain domain = domainToken.type() == CPU
                    ? Ast.ExecutionDomain.CPU : Ast.ExecutionDomain.GPU;
            if (!matchContextualKeyword("task")) {
                throw error(domainToken,
                        "synchronous " + domainToken.lexeme()
                                + " { ... } lowering is not enabled yet; use "
                                + domainToken.lexeme() + " task { ... }");
            }
            return new Ast.TaskExpr(domain, parseBlock(), false);
        }

        if (match(TRAP)) {
            Ast.TrapOption option = previous().lexeme().endsWith("?")
                    ? Ast.TrapOption.KEEP : Ast.TrapOption.BY_TYPE;
            return new Ast.TrapExpr(parseUnary(), option);
        }
        if (match(RT)) return parseRuntimeExpression();

        if (match(NB)) {
            if (check(LBRACE)) {
                return new Ast.TaskExpr(Ast.ExecutionDomain.CPU, parseBlock(), true);
            }
            if (match(CPU, GPU)) {
                Ast.ExecutionDomain domain = previous().type() == CPU
                        ? Ast.ExecutionDomain.CPU : Ast.ExecutionDomain.GPU;
                if (!check(LBRACE)) {
                    throw error(peek(), "legacy 'nb cpu/gpu' task form requires a block");
                }
                return new Ast.TaskExpr(domain, parseBlock(), true);
            }
            if (match(CB)) {
                if (!match(WRITECH)) {
                    throw error(previous(), "'nb cb' must prefix writech");
                }
                Ast.ChannelOpExpr operation =
                        (Ast.ChannelOpExpr) parseChannelOperation(
                                Ast.ChannelOperation.WRITE,
                                Ast.WaitMode.NONBLOCKING);
                consume(PIPE, "channel callback requires '|| -> { ... }'");
                consume(PIPE, "channel callback requires '|| -> { ... }'");
                consume(ARROW, "channel callback requires '|| -> { ... }'");
                return new Ast.ChannelOpExpr(
                        operation.operation(),
                        operation.mode(),
                        operation.channel(),
                        operation.value(),
                        parseBlock());
            }
            if (match(READCH)) return parseChannelOperation(Ast.ChannelOperation.READ, Ast.WaitMode.NONBLOCKING);
            if (match(WRITECH)) return parseChannelOperation(Ast.ChannelOperation.WRITE, Ast.WaitMode.NONBLOCKING);
            if (match(SELECT)) return parseDynamicSelect(Ast.WaitMode.NONBLOCKING);
            if ((check(TRY) || check(DO)) && (checkNext(READCH) || checkNext(WRITECH))) throw error(peek(), TWO_CHANNEL_WORDS);
            throw error(previous(), "'nb' must prefix readch, writech, select, or cb writech");
        }

        if (check(TRY) && current + 1 < tokens.size()) {
            Token.Type next = tokens.get(current + 1).type();
            if (next == READCH || next == WRITECH || next == SELECT) {
                advance();
                if (match(READCH)) return parseChannelOperation(Ast.ChannelOperation.READ, Ast.WaitMode.IMMEDIATE);
                if (match(WRITECH)) return parseChannelOperation(Ast.ChannelOperation.WRITE, Ast.WaitMode.IMMEDIATE);
                consume(SELECT, "expected select");
                return parseDynamicSelect(Ast.WaitMode.IMMEDIATE);
            }
        }

        if (match(READCH)) return parseChannelOperation(Ast.ChannelOperation.READ, Ast.WaitMode.BLOCKING);
        if (match(WRITECH)) return parseChannelOperation(Ast.ChannelOperation.WRITE, Ast.WaitMode.BLOCKING);
        if (match(SELECT)) return parseDynamicSelect(Ast.WaitMode.BLOCKING);

        return parsePostfix();
    }

    private Ast.Expr parseRuntimeExpression() {
        boolean mutableBorrow = false;
        Token operation;
        if (match(MUT)) {
            Token mut = previous();
            operation = consume(IDENT, "expected 'borrow' after 'rt mut'");
            if (!operation.lexeme().equals("borrow")) {
                throw error(operation,
                        "'rt mut' only supports borrowing; use 'rt mut borrow value'");
            }
            mutableBorrow = true;
        } else if (match(YIELD)) {
            operation = previous(); // compatibility spelling: rt yield
        } else {
            operation = consume(IDENT, "expected runtime operation after 'rt'");
        }

        String name = operation.lexeme();
        if (mutableBorrow && !name.equals("borrow")) {
            throw error(operation, "'rt mut' may only modify borrow; use 'rt mut borrow value'");
        }
        if (operation.type() == YIELD || name.equals("yield") || name.equals("cooperate")) {
            if (match(LPAREN)) {
                if (!check(RPAREN)) {
                    throw error(peek(),
                            "rt cooperate currently takes no arguments; scheduling policy hints are not enabled yet");
                }
                consume(RPAREN, "expected ')' after rt cooperate");
            }
            return new Ast.RuntimeCallExpr("cooperate", List.of());
        }

        if (name.equals("ref") || name.equals("deref") || name.equals("unref") || name.equals("raw")) {
            throw error(operation,
                    "pointer-style rt operation '" + name
                            + "' is not valid Oreslang source; use rt copy/share/take/borrow or rt mut borrow");
        }

        if (name.equals("workflow_request")) {
            if (mutableBorrow) {
                throw error(operation, "rt mut workflow_request is not supported");
            }
            consume(LPAREN, "rt workflow_request requires one parenthesized payload");
            Ast.Expr payload = parseExpression();
            if (payload instanceof Ast.ListExpr literal && literal.elements().size() != 15) {
                throw error(operation, "rt workflow_request list literal must contain exactly 15 fields");
            }
            consume(RPAREN, "expected ')' after rt workflow_request payload");
            // The runtime validates a fixed 15-element scalar list, never an
            // arbitrary Java object, JNI pointer or host policy callback.
            return new Ast.RuntimeCallExpr("workflow_request", List.of(payload));
        }

        if (!name.equals("copy") && !name.equals("take")
                && !name.equals("borrow") && !name.equals("share") && !name.equals("fail")) {
            throw error(operation,
                    "unknown rt operation '" + name
                            + "'; supported operations are cooperate, copy, take, borrow, share, and fail");
        }

        // Both historical orders are compatibility spellings. They must
        // produce the same checked &mut AST, without weakening the borrow
        // checker or allowing a second mutable qualifier.
        if (name.equals("borrow") && match(MUT)) {
            if (mutableBorrow) throw error(previous(), "duplicate mutable borrow qualifier");
            mutableBorrow = true;
        }
        if (mutableBorrow && check(MUT)) {
            throw error(peek(), "duplicate mutable borrow qualifier");
        }
        Ast.Expr argument;
        if (match(LPAREN)) {
            if (check(RPAREN)) {
                throw error(peek(), "rt " + name + " expects exactly one argument");
            }
            argument = parseExpression();
            consume(RPAREN, "expected ')' after rt " + name + " argument");
        } else {
            // Command form has unary precedence: rt borrow value.member
            argument = parseUnary();
        }
        if (mutableBorrow) {
            // Internal AST marker only; '&mut' is never admitted as Oreslang source syntax.
            return new Ast.UnaryExpr("&mut", argument);
        }
        return new Ast.RuntimeCallExpr(name, List.of(argument));
    }

    private Ast.Expr parseChannelOperation(
            Ast.ChannelOperation operation,
            Ast.WaitMode mode) {
        if (operation == Ast.ChannelOperation.DEFAULT) {
            throw new AssertionError("default is not a standalone channel operation");
        }

        if (match(LPAREN)) {
            Ast.Expr channel = parseExpression();
            Ast.Expr value = null;
            if (operation == Ast.ChannelOperation.WRITE) {
                consume(COMMA, "writech(channel, value) requires two arguments");
                value = parseExpression();
            }
            consume(RPAREN, "expected ')' after channel operation");
            return new Ast.ChannelOpExpr(operation, mode, channel, value);
        }

        Ast.Expr channel = parseUnary();
        Ast.Expr value = null;
        if (operation == Ast.ChannelOperation.WRITE) {
            consume(COMMA, "writech command form requires 'writech channel, value'");
            value = parseExpression();
        }
        return new Ast.ChannelOpExpr(operation, mode, channel, value);
    }

    // Restricted executable source slice: bounded lexical Channel<int> and
    // Future<int> arms with pure integer projections. The synthetic select
    // bodies pass normal type/ownership checks before scheduler lowering.
    // General dynamic expressions and arbitrary arm bodies fail closed.
    private Ast.Expr parseRestrictedCountedSelect() {
        // Counted scalar grouping/unary recursion shares the restricted
        // backends' 64-level ceiling, without altering general expressions.
        int previousLimit = unaryNestingLimit;
        unaryNestingLimit = Math.min(previousLimit, unaryNesting + 64);
        try {
            return parseRestrictedCountedSelectBody();
        } finally {
            unaryNestingLimit = previousLimit;
        }
    }

    private Ast.Expr parseRestrictedCountedSelectBody() {
        String unsupported = "counted select requires tracked Future result lowering outside restricted scalar read/Future slice";
        long count = -1;
        String dynamicCount = null;
        Token countStart = peek();
        Ast.Expr countExpression = parseExpression();
        if (!match(RPAREN)) throw error(peek(), unsupported);
        if (countExpression instanceof Ast.NameExpr name && countStart.type() == IDENT) {
            dynamicCount = name.name();
            if (dynamicCount.startsWith("$")) throw error(countStart, unsupported);
        } else {
            // The restricted count plan is pure checked lexical i64 arithmetic.
            // No calls, global lookups, assignment or suspension are admitted.
            try {
                var names = dev.oreslang.ast.CountedSelectCount.names(countExpression);
                if (names.isEmpty()) {
                    count = foldCountedConstant(countExpression, new int[]{64});
                    if (count < 0 || count > 16)
                        throw new IllegalArgumentException("count out of range");
                } else {
                    dynamicCount = dev.oreslang.ast.CountedSelectCount.SNAPSHOT;
                }
            } catch (ArithmeticException | IllegalArgumentException invalid) {
                throw error(countStart, unsupported + ": invalid or unsupported count expression");
            }
        }
        Ast.SelectStmt selected = parseStaticSelectBody(Ast.WaitMode.BLOCKING, true);
        if (selected.policy() == Ast.SelectPolicy.RANDOM || selected.arms().isEmpty()
                || selected.arms().size() > 8)
            throw error(previous(), unsupported);
        for (Ast.SelectArm arm : selected.arms()) {
            if ((arm.operation() != Ast.ChannelOperation.READ && arm.operation() != Ast.ChannelOperation.AWAIT)
                    || !(arm.channel() instanceof Ast.NameExpr source)
                    || source.name().startsWith("$") || arm.bindingName() == null
                    || arm.bindingName().startsWith("$") || arm.mutableReferent()
                    || !Ast.TypeRef.simple("int").equals(arm.bindingType())
                    || arm.body().size() != 1
                    || !(arm.body().getFirst() instanceof Ast.ReturnStmt returned)
                    || !isCountedScalarProjection(returned.value(), arm.bindingName()))
                throw error(previous(), unsupported);
        }
        if (dynamicCount != null) {
            // Runtime snapshots the lexical count once before source admission.
            // Fixed-size checked body; no count-dependent AST unrolling.
            String output = "$counted_select_output";
            var array = new Ast.TypeRef("Array", List.of(Ast.TypeRef.simple("int")), false);
            var result = new Ast.BindingStmt(Ast.BindingKind.VAL, array, output,
                    new Ast.NewExpr(array, List.of()));
            var reserve = new Ast.ExprStmt(new Ast.CallExpr(
                    new Ast.MemberExpr(new Ast.NameExpr(output), "reserve"),
                    List.of(new Ast.NameExpr(dynamicCount))));
            var stop = new Ast.IfStmt(List.of(new Ast.IfBranch(
                    new Ast.BinaryExpr(">=", new Ast.MemberExpr(new Ast.NameExpr(output), "size"),
                            new Ast.NameExpr(dynamicCount)), List.of(new Ast.BreakStmt()))), List.of());
            List<Ast.SelectArm> roundArms = new ArrayList<>();
            for (Ast.SelectArm arm : selected.arms()) {
                var returned = (Ast.ReturnStmt) arm.body().getFirst();
                var source = (Ast.NameExpr) arm.channel();
                var add = new Ast.ExprStmt(new Ast.CallExpr(
                        new Ast.MemberExpr(new Ast.NameExpr(output), "add"),
                        List.of(copyCountedScalarProjection(returned.value()))));
                roundArms.add(new Ast.SelectArm(arm.operation(), new Ast.NameExpr(source.name()),
                        null, arm.bindingKind(), arm.bindingName(), List.of(add), false, arm.bindingType()));
            }
            var round = new Ast.SelectStmt(Ast.WaitMode.BLOCKING, selected.policy(),
                    List.copyOf(roundArms), true);
            List<Ast.Stmt> body = new ArrayList<>();
            if (dynamicCount.equals(dev.oreslang.ast.CountedSelectCount.SNAPSHOT)) {
                // Type/ownership passes check this synthetic initializer.
                // Runtime evaluates it in the caller and injects the snapshot
                // rather than executing the initializer again on the task lane.
                body.add(new Ast.BindingStmt(Ast.BindingKind.VAL, Ast.TypeRef.simple("int"),
                        dynamicCount, countExpression, false));
            }
            body.addAll(List.of(result, reserve, new Ast.LoopStmt(List.of(stop, round)),
                    new Ast.ReturnStmt(new Ast.NameExpr(output))));
            return new Ast.TaskExpr(Ast.ExecutionDomain.CPU, body,
                    false, false, true, null, dynamicCount);
        }
        if (count == 0) {
            // Type-check all lexical sources but never capture/evaluate them.
            var witnesses = selected.arms().stream().map(arm ->
                    new Ast.CountedZeroWitness(((Ast.NameExpr) arm.channel()).name(), arm.operation())).toList();
            var array = new Ast.TypeRef("Array", List.of(Ast.TypeRef.simple("int")), false);
            return new Ast.TaskExpr(Ast.ExecutionDomain.CPU,
                    List.of(new Ast.ReturnStmt(new Ast.NewExpr(array, List.of()))),
                    false, false, true, null, null, witnesses);
        }
        List<Ast.Stmt> taskBody = new ArrayList<>();
        List<Ast.Expr> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String slot = "$counted_select_value_" + i;
            taskBody.add(new Ast.BindingStmt(Ast.BindingKind.LET, Ast.TypeRef.simple("int"),
                    slot, new Ast.LiteralExpr(0L)));
            List<Ast.SelectArm> roundArms = new ArrayList<>();
            for (Ast.SelectArm arm : selected.arms()) {
                var returned = (Ast.ReturnStmt) arm.body().getFirst();
                var source = (Ast.NameExpr) arm.channel();
                var projected = copyCountedScalarProjection(returned.value());
                var assignment = new Ast.ExprStmt(new Ast.AssignExpr(new Ast.NameExpr(slot), projected));
                roundArms.add(new Ast.SelectArm(arm.operation(), new Ast.NameExpr(source.name()),
                        null, arm.bindingKind(), arm.bindingName(), List.of(assignment), false, arm.bindingType()));
            }
            taskBody.add(new Ast.SelectStmt(Ast.WaitMode.BLOCKING,
                    selected.policy(), List.copyOf(roundArms), true));
            values.add(new Ast.NameExpr(slot));
        }
        taskBody.add(new Ast.ReturnStmt(new Ast.ListExpr(values, true)));
        return new Ast.TaskExpr(Ast.ExecutionDomain.CPU, taskBody, false, false, true);
    }

    private static long foldCountedConstant(Ast.Expr expression, int[] budget) {
        if (--budget[0] < 0) throw new IllegalArgumentException("count expression budget");
        if (expression instanceof Ast.LiteralExpr literal && literal.value() instanceof Long value)
            return value;
        if (expression instanceof Ast.UnaryExpr unary && unary.operator().equals("-"))
            return Math.negateExact(foldCountedConstant(unary.operand(), budget));
        if (expression instanceof Ast.BinaryExpr binary) {
            long left = foldCountedConstant(binary.left(), budget);
            long right = foldCountedConstant(binary.right(), budget);
            return switch (binary.operator()) {
                case "+" -> Math.addExact(left, right);
                case "-" -> Math.subtractExact(left, right);
                case "*" -> Math.multiplyExact(left, right);
                default -> throw new IllegalArgumentException("unsupported count operator");
            };
        }
        throw new IllegalArgumentException("nonconstant count expression");
    }

    private static boolean isCountedScalarProjection(Ast.Expr expression, String binding) {
        // Check the projection with a bounded iterative walk before cloning.
        // Unrolling a large source tree must not amplify compiler stack or AST use.
        if (expression == null) return false;
        java.util.ArrayDeque<Ast.Expr> pending = new java.util.ArrayDeque<>();
        pending.push(expression);
        int budget = 64;
        while (!pending.isEmpty()) {
            if (--budget < 0) return false;
            Ast.Expr item = pending.pop();
            if (item instanceof Ast.LiteralExpr literal && literal.value() instanceof Long) continue;
            if (item instanceof Ast.NameExpr name && name.name().equals(binding)) continue;
            if (item instanceof Ast.UnaryExpr unary && unary.operator().equals("-")) {
                pending.push(unary.operand());
                continue;
            }
            if (!(item instanceof Ast.BinaryExpr binary)
                    || !List.of("+", "-", "*").contains(binary.operator())) return false;
            pending.push(binary.right());
            pending.push(binary.left());
        }
        return true;
    }

    private static Ast.Expr copyCountedScalarProjection(Ast.Expr expression) {
        if (expression instanceof Ast.LiteralExpr literal) return new Ast.LiteralExpr(literal.value());
        if (expression instanceof Ast.NameExpr name) return new Ast.NameExpr(name.name());
        if (expression instanceof Ast.UnaryExpr unary)
            return new Ast.BinaryExpr("-", new Ast.LiteralExpr(0L),
                    copyCountedScalarProjection(unary.operand()));
        Ast.BinaryExpr binary = (Ast.BinaryExpr) expression;
        return new Ast.BinaryExpr(binary.operator(),
                copyCountedScalarProjection(binary.left()), copyCountedScalarProjection(binary.right()));
    }

    private boolean looksLikeClosedTypedDefaultExpression() {
        int i = current;
        if (i < tokens.size() && (tokens.get(i).type() == FIRST
                || (tokens.get(i).type() == IDENT && List.of("first", "fair", "random").contains(tokens.get(i).lexeme())))) i++;
        return i + 4 < tokens.size()
                && (tokens.get(i).type() == LBRACE || tokens.get(i).type() == OVER
                    || (tokens.get(i).type() == IDENT && tokens.get(i).lexeme().equals("over")))
                && tokens.get(i + 1).type() == DEFAULT
                && tokens.get(i + 2).type() == COLON
                && tokens.get(i + 3).type() == ARROW
                && tokens.get(i + 4).type() != LBRACE;
    }

    private Ast.Expr parseDynamicSelect(Ast.WaitMode mode) {
        // Static select is Future-first for every result/cardinality spelling.
        // Reject the removed nb value modifier before typed/count lowering can
        // bypass the ordinary brace/over-end check. Keep legacy dynamic
        // select-from admission and detached statement migration independent.
        if (mode == Ast.WaitMode.NONBLOCKING && (check(LPAREN) || check(LT))) {
            throw error(peek(), "'nb select' is not a static value form: 'select' already returns a Future");
        }
        if (match(LPAREN)) {
            if (mode == Ast.WaitMode.IMMEDIATE)
                throw error(previous(), "counted select requires tracked Future result lowering");
            // The same narrow typed binding + pure int projection establishes
            // the inferred result independently of contextual annotation.
            return parseRestrictedCountedSelect();
        }
        if (match(LT)) {
            Ast.TypeRef payload = parseTypeRef();
            consume(GT, "select<T> requires exactly one result type");
            boolean intPayload = payload.equals(Ast.TypeRef.simple("int"));
            if (match(LPAREN)) {
                if (!intPayload || mode == Ast.WaitMode.IMMEDIATE)
                    throw error(previous(), "counted select requires tracked Future<Array<int>> lowering");
                return parseRestrictedCountedSelect();
            }
            int policyStart = current;
            Ast.SelectPolicy policy = parseSelectPolicy();
            // Preserve the existing int-only default task and its cleanup
            // semantics. All event forms share the atomic SelectSet lowering.
            if (!intPayload || !checkNext(DEFAULT) || mode == Ast.WaitMode.IMMEDIATE) {
                return parseSelectValue(mode == Ast.WaitMode.IMMEDIATE
                        ? mode : Ast.WaitMode.NONBLOCKING, policy, payload);
            }
            current = policyStart;
            // The closed int expression arm is the same checked default
            // selection as a block containing one return.
            if (looksLikeClosedTypedDefaultExpression()) {
                Ast.SelectExpr expression = parseSelectValue(Ast.WaitMode.NONBLOCKING, parseSelectPolicy());
                if (expression.select().arms().size() != 1
                        || expression.select().arms().getFirst().operation() != Ast.ChannelOperation.DEFAULT
                        || expression.armResultTypes().getFirst().isPresent()
                        || !isCountedScalarProjection(expression.armValues().getFirst(), ""))
                    throw error(previous(), "incompatible-arm-result: typed default expression requires a closed int projection");
                return new Ast.TaskExpr(Ast.ExecutionDomain.CPU,
                        List.of(new Ast.ReturnStmt(expression.armValues().getFirst())), false, true);
            }
            Ast.SelectStmt selected = parseStaticSelectBody(Ast.WaitMode.NONBLOCKING, false);
            if (selected.arms().size() != 1
                    || selected.arms().getFirst().operation() != Ast.ChannelOperation.DEFAULT)
                throw error(previous(), "event select requires tracked Future result lowering");
            return new Ast.TaskExpr(Ast.ExecutionDomain.CPU,
                    selected.arms().getFirst().body(), false, true);
        }
        // Admit an untyped default-only expression only when its int result
        // can be established by a bounded, closed scalar projection. Reuse
        // the existing checked typed-default lowering; do not admit event
        // cases, arbitrary inferred effects, or immediate probes here.
        int policyStart = current;
        Ast.SelectPolicy policy = parseSelectPolicy();
        if (check(LBRACE) || check(OVER) || isContextualIdentifier("over")) {
            // A value select is a Future<T> (`select { ... }`), awaited with
            // `await select { ... }`; `try select { ... }` probes once. There
            // is no `nb select` value form (atto-spec ch. 6).
            if (mode == Ast.WaitMode.NONBLOCKING) {
                throw error(previous(), "'nb select { ... }' is not a value form: 'select { ... }' "
                        + "already returns a Future<T>; use 'await select { ... }' to wait for the result");
            }
            int armsStart = current;
            Ast.SelectExpr valueSelect = parseSelectValue(
                    mode == Ast.WaitMode.BLOCKING ? Ast.WaitMode.NONBLOCKING : mode, policy);
            if (valueSelect != null) return valueSelect;
            current = armsStart;
            // Block arms: the closed default-only task lowering.
            if (mode == Ast.WaitMode.IMMEDIATE)
                throw error(peek(), "static select expression requires tracked Future result lowering");
            current = policyStart;
            Ast.SelectStmt selected = parseStaticSelectBody(Ast.WaitMode.NONBLOCKING, false);
            if (selected.arms().size() != 1
                    || selected.arms().getFirst().operation() != Ast.ChannelOperation.DEFAULT)
                throw error(previous(), "event select requires tracked Future result lowering");
            List<Ast.Stmt> body = selected.arms().getFirst().body();
            if (body.size() != 1 || !(body.getFirst() instanceof Ast.ReturnStmt returned)
                    || !isCountedScalarProjection(returned.value(), ""))
                throw error(previous(), "inferred static select requires a closed int projection");
            return new Ast.TaskExpr(Ast.ExecutionDomain.CPU, body, false, true);
        }
        consume(FROM, "dynamic select requires 'select from cases'");
        Ast.Expr cases = parseUnary();
        return new Ast.DynamicSelectExpr(mode, policy, cases);
    }

    /**
     * Compiler-owned factories must lower to the same aggregate AST as the
     * corresponding literals, not to dynamic members or host collections.
     * Only kinds with an existing checked value representation are admitted.
     */
    private String builtinOfFactory(Ast.Expr callee) {
        if (!(callee instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr owner)) return null;
        String name = owner.name();
        if (member.member().equals("of_entries") && name.equals("Map")
                && !shadowedOfTypes.contains(name)) return "Map.of_entries";
        if (!member.member().equals("of")) return null;
        if (!BUILTIN_OF_TYPES.contains(name) || shadowedOfTypes.contains(name))
            return null;
        return name;
    }

    private boolean unsupportedBuiltInOf(Ast.Expr callee) {
        if (!(callee instanceof Ast.MemberExpr member)
                || !member.member().equals("of")
                || !(member.receiver() instanceof Ast.NameExpr owner)) return false;
        return PENDING_OF_TYPES.contains(owner.name())
                && !shadowedOfTypes.contains(owner.name())
                // List/Pair/Entry.of lower through canonicalOfFactory to checked literals.
                && canonicalOfFactory(callee) == null;
    }

    private Ast.Expr parseFactoryOf(String kind, List<Ast.TypeRef> explicitTypes) {
        if (kind.equals("Map") || kind.equals("Map.of_entries")) {
            boolean entryOnly = kind.equals("Map.of_entries");
            Ast.TypeRef witness = null;
            if (explicitTypes != null) {
                if (explicitTypes.size() != 2
                        || explicitTypes.stream().anyMatch(Ast.TypeRef::isNamedParameter)) {
                    throw error(previous(), "Map.of<K,V> requires exactly two positional type witnesses");
                }
                witness = new Ast.TypeRef("Map", explicitTypes, false);
            }
            if (match(RPAREN)) {
                return witness == null
                        ? new Ast.ContextualEmptyMapExpr()
                        : new Ast.TypedEmptyAggregateExpr(witness);
            }
            return parseMapOfEntries(witness, entryOnly);
        }
        if (explicitTypes != null) {
            throw error(previous(), kind + ".of<T>(...) requires independently checked typed factory lowering");
        }
        if (kind.equals("Record")) {
            throw error(previous(), "Record.of must be parsed through the checked static-field record parser");
        }
        // This is exactly the existing array/tuple literal argument grammar:
        // spreads, named call labels and foreign argument dispatch are not
        // silently enabled by a new factory spelling.
        List<Ast.Expr> elements = parseArgumentsUntil(RPAREN);
        consume(RPAREN, "expected ')' after " + kind + ".of arguments");
        if (kind.equals("Array") && elements.isEmpty()) {
            throw error(previous(), "Array.of() needs a checked element type; an empty untyped array cannot infer T");
        }
        return kind.equals("Tuple") ? new Ast.TupleExpr(elements) : new Ast.ListExpr(elements, true);
    }

    /**
     * Value select (atto-spec ch. 6): {@code select}, {@code await select} or
     * {@code try select} in expression position with expression arms:
     * {@code when readch ch: val x -> expr}, {@code when await f: v -> expr},
     * {@code when writech ch, v: -> expr} and {@code default: -> expr},
     * optionally separated by ',' or ';'. The statement form with block arms
     * is {@code do select} and produces no value.
     */
    private Ast.SelectExpr parseSelectValue(Ast.WaitMode mode, Ast.SelectPolicy policy) {
        return parseSelectValue(mode, policy, null);
    }

    private Ast.SelectExpr parseSelectValue(
            Ast.WaitMode mode, Ast.SelectPolicy policy, Ast.TypeRef payload) {
        boolean endDelimited = match(OVER) || matchContextualIdentifier("over");
        if (!endDelimited) consume(LBRACE, "value select requires '{ ... }' or 'over ... end'");
        List<Ast.SelectArm> arms = new ArrayList<>();
        List<Ast.Expr> values = new ArrayList<>();
        List<java.util.Optional<Ast.TypeRef>> resultTypes = new ArrayList<>();
        boolean seenDefault = false;
        while (!(endDelimited ? check(END) : check(RBRACE)) && !check(EOF)) {
            Ast.ChannelOperation operation;
            Ast.Expr channel = null;
            Ast.Expr written = null;
            SelectReadBinding binding = null;
            if (matchContextualKeyword("when", "case", "upon", "ready")) {
                if (seenDefault) throw error(previous(), "select default arm must be last");
                rejectPerArmChannelWaitModifier();
                if (match(READCH) || match(AWAIT)) {
                    Token.Type op = previous().type();
                    operation = op == READCH ? Ast.ChannelOperation.READ : Ast.ChannelOperation.AWAIT;
                    channel = parseExpression();
                    consume(COLON, (op == READCH ? "readch" : "await") + " select arm requires ':'");
                    binding = parseSelectReadBinding(true);
                } else if (match(WRITECH)) {
                    operation = Ast.ChannelOperation.WRITE;
                    channel = parseExpression();
                    consume(COMMA, "writech select arm requires 'channel, value'");
                    written = parseExpression();
                    consume(COLON, "writech select arm requires ':'");
                } else {
                    throw error(peek(), "value select arm requires 'when readch', 'when await' or 'when writech'");
                }
            } else if (match(DEFAULT)) {
                if (seenDefault) throw error(previous(), "select permits at most one default arm");
                seenDefault = true;
                consume(COLON, "select default arm requires ':'");
                operation = Ast.ChannelOperation.DEFAULT;
            } else {
                throw error(peek(), "expected when/case/upon/ready/default inside select");
            }
            if (check(FAT_ARROW)) {
                throw error(peek(), "select arms use the slim arrow '->'; '=>' is not an arm delimiter");
            }
            Ast.TypeRef armType = parseOptionalValueArmResultType();
            consume(ARROW, "value select arm requires '-> expression'");
            if (match(LT)) {
                if (armType != null) throw error(previous(), "duplicate value arm result annotation");
                armType = parseTypeRef();
                consume(GT, "expected '>' after select arm result type");
            }
            if (check(LBRACE)) {
                // Block arm `-> { ...; return v; }` (atto-spec ch. 6): the arm's
                // return supplies the select's value, not a callable return.
                // That is exactly an immediately invoked zero-argument lambda,
                // so its typing (inferred result), closure, ownership and
                // evaluation rules are reused unchanged.
                Token armStart = peek();
                List<Ast.Stmt> armBody = parseBlock();
                if (armBody.isEmpty()) throw error(armStart, "value select block arm must return a value");
                armType = parseTrailingValueArmResultType(armType);
                // Preserve existing block-arm lowering; the same checked result
                // type constrains the lambda and the enclosing select payload.
                values.add(new Ast.CallExpr(
                        new Ast.LambdaExpr(List.of(), null, armBody, false,
                                armType != null ? armType : payload), List.of()));
            } else {
                values.add(parseExpression());
                armType = parseTrailingValueArmResultType(armType);
            }
            resultTypes.add(java.util.Optional.ofNullable(armType));
            if (!match(COMMA)) match(SEMICOLON);
            arms.add(operation == Ast.ChannelOperation.DEFAULT
                    ? new Ast.SelectArm(operation, null, null, null, null, List.of())
                    : new Ast.SelectArm(operation, channel, written,
                            binding == null ? null : binding.kind(),
                            binding == null ? null : binding.name(),
                            List.of(),
                            binding != null && binding.mutableReferent(),
                            binding == null ? null : binding.type()));
        }
        if (endDelimited) consume(END, "expected 'end' after select over");
        else consume(RBRACE, "expected '}' after select");
        if (arms.isEmpty()) throw error(previous(), "select requires at least one arm");
        return new Ast.SelectExpr(new Ast.SelectStmt(mode, policy, arms, false), values, resultTypes, payload);
    }

    /** The name that {@code alloc.callable} has in a file that joins functions. No source can write it. */
    private static final String CALLABLE_LIBRARY = "$callable";
    private boolean joinsFunctions;

    private boolean atFunctionMethod() {
        return check(DOUBLE_COLON) && current + 1 < tokens.size() && tokens.get(current + 1).type() == IDENT
                && java.util.Set.of("compose", "and_then").contains(tokens.get(current + 1).lexeme());
    }

    /**
     * {@code f::compose g} is {@code compose(f, g)} of the shared file alloc/callable, and
     * {@code f::and_then g} is {@code and_then(f, g)}. {@code f::compose(g)}, {@code f::compose::call g}
     * and {@code f::compose::do g} mean the same (atto-spec explicit-invocation-v1).
     */
    private Ast.Expr parseFunctionMethod(Ast.Expr function) {
        consume(DOUBLE_COLON, "expected '::'");
        String method = advance().lexeme();
        if (match(DOUBLE_COLON)) {
            if (!java.util.Set.of("call", "do").contains(peek().lexeme()))
                throw error(peek(), "E_INTRINSIC: ::" + method + " can only be called, as in `f::" + method + " g`");
            advance();
        }
        List<Ast.Expr> second;
        if (match(LPAREN)) {
            second = parseCallArgumentsUntil(RPAREN);
            consume(RPAREN, "expected ')' after arguments");
        } else {
            second = List.of(parseUnary());
            if (second.getFirst() instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr inner
                    && inner.receiver().equals(new Ast.NameExpr(CALLABLE_LIBRARY)))
                throw error(previous(), "E_INTRINSIC: put parentheses around one of the calls of ::" + method);
        }
        if (second.size() != 1) throw error(previous(), "E_ARITY: ::" + method + " takes one function, found " + second.size());
        joinsFunctions = true;
        return new Ast.CallExpr(new Ast.MemberExpr(new Ast.NameExpr(CALLABLE_LIBRARY), method), List.of(function, second.getFirst()));
    }

    private Ast.Expr parsePostfix() {
        return parsePostfixSuffix(parsePrimary());
    }

    /** True when this source declares a top-level fnc/routine with that name. */
    private boolean declaredRootCallable(String name) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            Token.Type kind = tokens.get(i).type();
            if ((kind == FNC || kind == ROUTINE) && tokens.get(i + 1).type() == IDENT
                    && tokens.get(i + 1).lexeme().equals(name)) return true;
        }
        return false;
    }

    private static final java.util.Set<String> CANONICAL_OF_FACTORIES =
            java.util.Set.of("List", "Array", "Tuple", "Pair", "Entry", "Map", "Record");

    /** `List.of`, `Map.of`, ... unless the name is a local value or user-declared type. */
    private String canonicalOfFactory(Ast.Expr callee) {
        if (!(callee instanceof Ast.MemberExpr member) || !member.member().equals("of")
                || !(member.receiver() instanceof Ast.NameExpr owner)
                || !CANONICAL_OF_FACTORIES.contains(owner.name())
                || shadowedOfTypes.contains(owner.name())
                || isLocalTypeName(owner.name()) || rootAggregateShapes.containsKey(owner.name())) return null;
        return owner.name();
    }

    /**
     * Canonical `Type.of(...)` factories lower to main's existing checked
     * literal ASTs (the same as ~tuple / ~map / ~record and array literals),
     * so every type and ownership check applies unchanged.
     */
    private Ast.Expr parseCanonicalOf(String kind) {
        if (kind.equals("Record")) {
            List<Ast.ObjectField> fields = new ArrayList<>();
            java.util.Set<String> names = new java.util.HashSet<>();
            if (!check(RPAREN)) {
                do {
                    String name = consume(IDENT, "Record.of fields are 'name = value'").lexeme();
                    if (!names.add(name)) throw error(previous(), "duplicate Record.of field '" + name + "'");
                    if (!match(EQUAL)) consume(COLON, "Record.of fields use '=' or ':' after the name");
                    fields.add(Ast.ObjectField.named(name, parseExpression()));
                } while (match(COMMA));
            }
            consume(RPAREN, "expected ')' after Record.of fields");
            return new Ast.ObjectExpr(fields, Ast.ObjectKind.RECORD, List.of());
        }
        if (kind.equals("Map")) {
            if (match(RPAREN)) return new Ast.ContextualEmptyMapExpr();
            List<Ast.MapLiteralEntry> entries = new ArrayList<>();
            do {
                Ast.Expr key = parseExpression();
                // Map.of(k1, v1, k2, v2) alternates; `k => v` stays accepted.
                if (!match(FAT_ARROW)) consume(COMMA, "Map.of entries are 'key, value' or 'key => value'");
                if (check(RPAREN)) throw error(peek(), "Map.of key " + (entries.size() + 1) + " has no value");
                entries.add(new Ast.MapLiteralEntry(key, parseExpression()));
            } while (match(COMMA));
            consume(RPAREN, "expected ')' after Map.of entries");
            return new Ast.MapLiteralExpr(uniformScalarMapType(entries), entries);
        }
        List<Ast.Expr> items = parseArgumentsUntil(RPAREN);
        consume(RPAREN, "expected ')' after " + kind + ".of arguments");
        switch (kind) {
            case "Tuple":
                return new Ast.TupleExpr(items);
            case "Pair":
            case "Entry":
                if (items.size() != 2) throw error(previous(), "E_ARITY: " + kind + ".of takes a key and a value");
                if (kind.equals("Pair")) return newPair(List.of(), items);
                usedPreludeProducts.add(kind);
                return new Ast.NewExpr(new Ast.TypeRef(kind, List.of(), true), items);
            default:
                if (items.isEmpty()) {
                    throw error(previous(), kind + ".of() needs a checked element type; an empty untyped "
                            + kind.toLowerCase() + " cannot infer T");
                }
                return new Ast.ListExpr(items, true);
        }
    }

    /** All-scalar-literal entries of one key and one value type fix the exact Map<K,V> witness. */
    private static Ast.TypeRef uniformScalarMapType(List<Ast.MapLiteralEntry> entries) {
        String keyType = null, valueType = null;
        for (Ast.MapLiteralEntry entry : entries) {
            String k = scalarLiteralTypeName(entry.key()), v = scalarLiteralTypeName(entry.value());
            if (k == null || v == null || (keyType != null && !keyType.equals(k))
                    || (valueType != null && !valueType.equals(v))) return null;
            keyType = k;
            valueType = v;
        }
        return keyType == null ? null : new Ast.TypeRef("Map",
                List.of(Ast.TypeRef.simple(keyType), Ast.TypeRef.simple(valueType)), false);
    }

    private static String scalarLiteralTypeName(Ast.Expr expr) {
        if (!(expr instanceof Ast.LiteralExpr literal)) return null;
        Object value = literal.value();
        if (value instanceof Long) return "int";
        if (value instanceof String) return "string";
        if (value instanceof Boolean) return "bool";
        if (value instanceof Double) return "float";
        return null;
    }

    // Shared ordinary invocation path. Bare syntax must not bypass actor
    // factory denial, prelude product lowering or direct-call provenance.
    private Ast.Expr parseOrdinaryCall(Ast.Expr callee, Token.Type terminator, Token callSite) {
        rejectUnsupportedActorFactory(callee);
        if (serialGuard != null && callee instanceof Ast.NameExpr name && name.name().equals("handle_state")
                && actorGuardAt(current - 1) && guardWrites(current - 1)) {
            current += 3; // critical-write
            return serialGuard.write(parsePipeLambda(false));
        }
        if (callee instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr owner
                && owner.name().equals("self") && member.member().equals("handle_state")
                && declaresStateAuthority && matchContextualIdentifier("critical")) {
            consume(MINUS, "state guard requires critical-read or critical-write");
            String mode = consumeMemberName();
            if (!mode.equals("read") && !mode.equals("write")) throw error(previous(), "invalid critical state mode");
            Ast.LambdaExpr lambda = parsePipeLambda(false);
            return new Ast.RuntimeCallExpr(mode.equals("read") ? dev.oreslang.runtime.SealedScalarState.READ
                    : dev.oreslang.runtime.SealedScalarState.WRITE, List.of(lambda));
        }
        if (callee instanceof Ast.NameExpr sleeperName && (sleeperName.name().equals("sleeper")
                && !declaredRootCallable("sleeper") || isStdImport(sleeperName.name(), "std.time.sleep"))) {
            return new Ast.CallExpr(new Ast.MemberExpr(new Ast.NameExpr("process"), "sleep_async"),
                    parseCallArgumentsUntil(terminator));
        }
        if (callee instanceof Ast.NameExpr name) {
            directCallSites.add(java.util.Map.entry(name.name(), callSite));
            if (PRELUDE_PRODUCTS.containsKey(name.name())) {
                List<Ast.Expr> arguments = parseCallArgumentsUntil(terminator);
                usedPreludeProducts.add(name.name());
                return new Ast.NewExpr(new Ast.TypeRef(name.name(), List.of(),
                        !name.name().equals("Error")), arguments);
            }
        }
        return new Ast.CallExpr(callee, lowerSuspendingWorkers(callee, parseCallArgumentsUntil(terminator)));
    }

    /**
     * A worker slot, a parameter of type `Sendable<fnc(...) -> R>`, admits
     * suspension. Lower `susp |x| -> body` in an argument to
     * `|x| -> task { return body; }`: the caller awaits the handle it returns,
     * owns it, and cancels it when it is cancelled itself. The lambda stays
     * marked as suspending, so every other slot still refuses it.
     */
    private static List<Ast.Expr> lowerSuspendingWorkers(Ast.Expr callee, List<Ast.Expr> arguments) {
        return arguments.stream().map(argument -> argument instanceof Ast.ListExpr steps
                && steps.elements().stream().anyMatch(Parser::suspendingLambda)
                ? new Ast.ListExpr(steps.elements().stream().map(Parser::lowerSuspendingWorker).toList(),
                        steps.explicitArrayConstructor())
                : lowerSuspendingWorker(argument)).toList();
    }

    private static boolean suspendingLambda(Ast.Expr expression) {
        return expression instanceof Ast.LambdaExpr lambda && lambda.suspends();
    }

    private static Ast.Expr lowerSuspendingWorker(Ast.Expr worker) {
        if (!(worker instanceof Ast.LambdaExpr lambda) || !lambda.suspends()) return worker;
        List<Ast.Stmt> body = lambda.blockBody() != null
                ? lambda.blockBody() : List.of(new Ast.ReturnStmt(lambda.expressionBody()));
        Ast.TaskExpr task = new Ast.TaskExpr(Ast.ExecutionDomain.CPU, body, false, false, false,
                null, null, List.of(), lambda.declaredReturnType());
        return new Ast.LambdaExpr(lambda.parameters(), task, null, lambda.nonLexical(), null, true);
    }

    /** Undoes {@link #lowerSuspendingWorker} for a compiler-owned stage that runs the body in place. */
    static Ast.LambdaExpr suspendingWorkerAsWritten(Ast.LambdaExpr worker) {
        return worker.suspends() && worker.expressionBody() instanceof Ast.TaskExpr task
                ? new Ast.LambdaExpr(worker.parameters(), null, task.body(), worker.nonLexical(),
                        task.payloadType(), true)
                : worker;
    }

    // Bounded literal-led direct and one-member invocation in explicit
    // statement/group roots. Leave identifier-led, generic and signed-first
    // ambiguities to the existing expression grammar until qualified.
    private Ast.Expr parseBareInvocationRoot(boolean grouped) {
        if (!canonicalAttoSource || (commaBodyMode && !grouped)
                || peek().type() != IDENT) return parseExpression();
        int root = current;
        int last = root;
        if (root + 2 < tokens.size() && tokens.get(root + 1).type() == DOT
                && tokens.get(root + 2).type() == IDENT) last = root + 2;
        if (last + 1 >= tokens.size()) return parseExpression();
        Token head = tokens.get(last);
        Token first = tokens.get(last + 1);
        if (!java.util.Set.of(INT, FLOAT, STRING, TRUE, FALSE).contains(first.type())
                || (first.line() == head.line()
                    && first.column() <= head.column() + head.sourceLength())) return parseExpression();
        Ast.Expr callee = parsePostfix();
        if (current != last + 1 || !(callee instanceof Ast.NameExpr || callee instanceof Ast.MemberExpr))
            throw error(peek(), "E_BARE_CALL_CALLEE: unsupported unparenthesized callee");
        Token.Type terminator = grouped ? RPAREN : SEMICOLON;
        int argStart = current;
        Ast.Expr result = parseOrdinaryCall(callee, terminator, head);
        int depth = 0;
        for (int i = argStart; i < current; i++) {
            Token t = tokens.get(i);
            switch (t.type()) {
                case LPAREN, LBRACKET, LBRACE -> depth++;
                case RPAREN, RBRACKET, RBRACE -> depth--;
                case PIPE_FORWARD, PIPE_REVERSE -> {
                    if (depth == 0) throw error(t, "group a pipeline argument or the whole bare call");
                }
                default -> {}
            }
        }
        if (!check(terminator))
            throw error(peek(), grouped ? "grouped bare call requires ')'"
                    : "E_BARE_CALL_TERMINATOR: unparenthesized invocation requires explicit ';'");
        return result;
    }

    /** Preserve postfix member/index behavior for typed aggregate literals. */
    /** {@code with { name = …; stack_size = …; }} after {@code thread.create(f, x)}. An absent option is a false. */
    private Ast.Expr parseThreadOptions(Ast.CallExpr created, Ast.MemberExpr create) {
        advance();
        consume(LBRACE, "expected '{' after with");
        Map<String, Ast.Expr> options = new java.util.LinkedHashMap<>();
        while (!match(RBRACE)) {
            Token site = peek();
            String option = consumeMemberName();
            if (!option.equals("name") && !option.equals("stack_size"))
                throw error(site, "E_THREAD: unknown thread option " + option + "; there are name and stack_size");
            consume(EQUAL, "expected '=' after a thread option");
            if (options.put(option, parseExpression()) != null)
                throw error(site, "E_THREAD: thread option " + option + " is repeated");
            if (!match(SEMICOLON) && !check(RBRACE)) throw error(peek(), "expected ';' after a thread option");
        }
        List<Ast.Expr> arguments = new ArrayList<>(created.arguments());
        if (arguments.size() != 2)
            throw error(previous(), "E_THREAD: thread.create takes a function and its one argument");
        for (String option : List.of("name", "stack_size"))
            arguments.add(options.getOrDefault(option, new Ast.LiteralExpr(false)));
        return new Ast.CallExpr(
                new Ast.MemberExpr(create.receiver(), dev.oreslang.types.ThreadUseChecker.CREATE_WITH), arguments);
    }

    private Ast.Expr parsePostfixSuffix(Ast.Expr expr) {
        while (true) {
            if (startsGroupedValueArmResult() && atOuterMatchGuard()) break;
            // A pending standard-library factory is not a dynamic host
            // member. User-defined/shadowed nominal methods remain ordinary
            // calls so the typechecker, not this parser, resolves identity.
            if (unsupportedBuiltInOf(expr)) {
                throw error(peek(), "collection factory requires compiler-owned "
                        + "type, ownership and guest lowering; unsupported: "
                        + ((Ast.NameExpr) ((Ast.MemberExpr) expr).receiver()).name()
                        + ".of");
            }
            String factory = builtinOfFactory(expr);
            if (factory != null && check(LT) && adjacent(previous(), peek())
                    && looksLikeTypeArgumentCall()) {
                List<Ast.TypeRef> types = parseCallTypeArguments();
                consume(LPAREN, "expected '(' after " + (factory.equals("Map.of_entries") ? factory : factory + ".of") + " type arguments");
                if (factory.equals("Record")) {
                    throw error(previous(), "Record.of does not admit explicit generic arguments");
                }
                expr = parseFactoryOf(factory, types);
            } else if (factory != null && check(LPAREN)) {
                if (factory.equals("Record")) {
                    expr = parseRecordOfLiteral();
                } else {
                    advance(); // '('; factory owns closing ')'
                    expr = parseFactoryOf(factory, null);
                }
            } else if (factory != null) {
                // Do not allow a bare compiler-owned factory to escape as
                // a first-class dynamic/host member until it has a typed
                // function-value representation with ownership and AOT proof.
                throw error(peek(), (factory.equals("Map.of_entries") ? factory : factory + ".of")
                        + " must be invoked as a checked collection factory");
            } else if (PAIR.equals(canonicalOfFactory(expr)) && check(LT) && adjacent(previous(), peek())
                    && looksLikeTypeArgumentCall()) {
                List<Ast.TypeRef> types = parseCallTypeArguments();
                if (types.size() != 1) throw error(previous(), "E_ARITY: Pair.of<V> takes the type of its value");
                consume(LPAREN, "expected '(' after Pair.of type arguments");
                List<Ast.Expr> items = parseArgumentsUntil(RPAREN);
                consume(RPAREN, "expected ')' after Pair.of arguments");
                if (items.size() != 2) throw error(previous(), "E_ARITY: Pair.of takes a key and a value");
                expr = newPair(types, items);
            } else if (check(LT) && adjacent(previous(), peek()) && looksLikeTypeArgumentCall()) {
                List<Ast.TypeRef> typeArguments = parseCallTypeArguments();
                consume(LPAREN, "expected '(' after call type arguments");
                rejectUnsupportedActorFactory(expr);
                List<Ast.Expr> args = parseCallArgumentsUntil(RPAREN);
                consume(RPAREN, "expected ')' after arguments");
                expr = new Ast.CallExpr(expr, typeArguments, lowerSuspendingWorkers(expr, args));
            } else if (check(QUESTION) && adjacent(previous(), peek()) && current + 1 < tokens.size()
                    && java.util.Set.of(SEMICOLON, RPAREN, COMMA, RBRACKET, RBRACE)
                            .contains(tokens.get(current + 1).type())) {
                // Postfix `e?`: unwrap Ok/Some or return Err/None from the callable.
                advance();
                expr = new Ast.RuntimeCallExpr("propagate", List.of(expr));
            } else if (canonicalOfFactory(expr) != null && check(LPAREN)) {
                advance(); // '('
                expr = parseCanonicalOf(canonicalOfFactory(expr));
            } else if (expr instanceof Ast.MemberExpr guard && guard.member().equals("handle_state")
                    && guard.receiver() instanceof Ast.NameExpr owner && owner.name().equals("self")
                    && !declaresStateAuthority && actorGuardAt(current)) {
                expr = (Ast.Expr) parseActorGuard(false);
            } else if (match(LPAREN)) {
                expr = parseOrdinaryCall(expr, RPAREN, previous());
                consume(RPAREN, "expected ')' after arguments");
                if (isContextualIdentifier("with") && checkNext(LBRACE)
                        && expr instanceof Ast.CallExpr created && created.callee() instanceof Ast.MemberExpr create
                        && create.member().equals("create")
                        && dev.oreslang.types.ThreadUseChecker.isNamespace(create.receiver()))
                    expr = parseThreadOptions(created, create);
            } else if (atFunctionMethod()) {
                expr = parseFunctionMethod(expr);
            } else if (match(DOT, DOUBLE_COLON)) {
                Token.Type qualifier = previous().type();
                String member = consumeMemberName();
                if (qualifier == DOUBLE_COLON && expr instanceof Ast.NameExpr namespace) {
                    if (namespace.name().equals("pkg")) {
                        expr = new Ast.MemberExpr(new Ast.NameExpr(PKG_ROOT_NAMESPACE), member);
                    } else if (namespace.name().equals("imports")) {
                        expr = new Ast.MemberExpr(new Ast.NameExpr(IMPORTS_NAMESPACE), member);
                    } else {
                        expr = new Ast.MemberExpr(expr, member);
                    }
                } else if (expr instanceof Ast.NameExpr client && client.name().equals(originClientAlias)
                        && ORIGIN_CLIENT_MEMBERS.contains(member)) {
                    expr = new Ast.MemberExpr(new Ast.NameExpr(ORIGIN_CLIENT), member);
                } else {
                    expr = new Ast.MemberExpr(expr, member);
                }
            } else if (expr instanceof Ast.NameExpr name && check(LBRACE) && nominalStructLiteral(name.name())) {
                expr = parseNominalStructLiteral(name.name(), List.of());
            } else if (expr instanceof Ast.NameExpr name && genericStructLiteralAhead()) {
                expr = parseNominalStructLiteral(name.name(), parseCallTypeArguments());
            } else if (expr instanceof Ast.MemberExpr inModule && inModule.receiver() instanceof Ast.NameExpr module
                    && (genericStructLiteralAhead()
                            || check(LBRACE) && nominalStructs().contains(inModule.member()))) {
                List<Ast.TypeRef> types = check(LT) ? parseCallTypeArguments() : List.of();
                expr = parseNominalStructLiteral(module.name() + "." + inModule.member(), types);
            } else if (expr instanceof Ast.NameExpr name && check(LBRACE)
                    && rootAggregateShapes.containsKey(name.name())) {
                // `Point{ x: 3 }` for a root define struct/record: the same checked
                // literal as `struct{x: int}{x: 3}` / `record{...}`.
                RootAggregate shape = rootAggregateShapes.get(name.name());
                Ast.ObjectExpr literal = parseObjectLiteral(
                        shape.struct() ? Ast.ObjectKind.EXPLICIT_STRUCT : Ast.ObjectKind.RECORD,
                        shape.struct() ? shape.fields() : List.of());
                if (shape.struct() && literal.fields().stream().noneMatch(Ast.ObjectField::spread)) {
                    for (Ast.StructFieldSpec field : shape.fields()) {
                        if (literal.fields().stream().anyMatch(given -> given.name().equals(field.name()))) continue;
                        throw error(previous(), "E_STRUCT: field " + field.name() + " of " + name.name() + " has no value");
                    }
                }
                expr = literal;
            } else if (expr instanceof Ast.MemberExpr enumCase && startsEnumPayload(enumCase)) {
                // `Level.High { by: 1 }` is `Level.High({ by: 1 })`.
                expr = new Ast.CallExpr(expr, List.of(parseAnonymousRecord(true)));
            } else if (startsVariantTypeArguments(expr)) {
                // `Poll<int>.Ready { value: 1 }`: the call carries the type arguments of the enum.
                List<Ast.TypeRef> types = parseCallTypeArguments();
                consume(DOT, "expected '.' after the type arguments of an enum");
                Ast.MemberExpr variant = new Ast.MemberExpr(expr, consume(IDENT, "expected an enum variant").lexeme());
                List<Ast.Expr> fields = List.of();
                if (startsEnumPayload(variant)) {
                    fields = List.of(parseAnonymousRecord(true));
                } else if (match(LPAREN)) {
                    fields = parseCallArgumentsUntil(RPAREN);
                    consume(RPAREN, "expected ')' after arguments");
                }
                expr = new Ast.CallExpr(variant, types, true, fields);
            } else if (isContextualIdentifier("with") && checkNext(LT) && namesVariant(
                    expr instanceof Ast.CallExpr made ? made.callee() : expr)) {
                // `Poll.Pending with <T=int>` says the same as `Poll<int>.Pending`.
                Token clause = advance();
                List<Ast.TypeRef> types = parseCallTypeArguments();
                if (expr instanceof Ast.CallExpr made) {
                    if (made.typeArgumentsPresent()) {
                        throw error(clause, "the type arguments of this variant are written twice; "
                                + "keep the ones after the enum or the `with` clause");
                    }
                    expr = new Ast.CallExpr(made.callee(), types, true, made.arguments());
                } else {
                    expr = new Ast.CallExpr(expr, types, true, List.of());
                }
            } else if (expr instanceof Ast.NameExpr name
                    && check(LBRACE) && isLocalTypeName(name.name())) {
                expr = parseLocalAggregateConstructor(name.name());
            } else if (match(LBRACKET)) {
                Ast.Expr index = parseExpression();
                consume(RBRACKET, "expected ']' after index");
                expr = new Ast.IndexExpr(expr, index);
            } else break;
        }
        return expr;
    }

    /**
     * These reserved Actor namespace operations are compiler intrinsics, not
     * dynamically dispatched user methods. Until typed actor graph IR and
     * transactional graph admission exist, reject the call at the parser gate.
     * Otherwise an unknown method or host interop fallback could bypass
     * staged actor ownership, CONTROL exclusion or generation fencing.
     */
    private void rejectUnsupportedActorFactory(Ast.Expr callee) {
        if (!(callee instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr owner)
                || !owner.name().equals("Actor")) return;
        if (!member.member().equals("pipe") && !member.member().equals("connect")) return;
        throw error(previous(), "Actor." + member.member()
                + "(...) requires compiler-owned actor factory graph IR, "
                + "typed port and ActorRef admission, and atomic supervised publication; "
                + "not yet enabled on the Java backend");
    }

    private List<Ast.TypeRef> parseCallTypeArguments() {
        consume(LT, "expected '<' before call type arguments");
        List<Ast.TypeRef> arguments = new ArrayList<>();
        boolean seenNamed = false;
        if (!check(GT)) {
            do {
                if (check(IDENT) && checkNext(EQUAL)) {
                    String name = advance().lexeme();
                    consume(EQUAL, "expected '=' after named generic argument");
                    arguments.add(Ast.TypeRef.namedParameter(name, parseEnclosedTypeRef()));
                    seenNamed = true;
                } else {
                    if (seenNamed) {
                        throw error(peek(), "positional generic arguments must precede named arguments");
                    }
                    arguments.add(parseEnclosedTypeRef());
                }
            } while (match(COMMA));
        }
        consume(GT, "expected '>' after call type arguments");
        return List.copyOf(arguments);
    }

    private boolean looksLikeTypeArgumentCall() {
        return looksLikeTypeArgumentCallAt(current);
    }

    private boolean looksLikeTypeArgumentCallAt(int startIndex) {
        int depth = 0;
        for (int i = startIndex; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LT) depth++;
            else if (type == GT) {
                depth--;
                if (depth == 0) return i + 1 < tokens.size() && tokens.get(i + 1).type() == LPAREN;
                if (depth < 0) return false;
            } else if (type == SEMICOLON || type == QUESTION || type == COLON || type == EOF
                    || (type == EQUAL && (depth == 0 || i == 0
                            || tokens.get(i - 1).type() != IDENT))) {
                // '=' is allowed only after a generic parameter name inside <...>.
                return false;
            }
        }
        return false;
    }

    private String consumeCallableName(String message) {
        Token token = peek();
        if (token.type() == IDENT
                || isReservedCallableName(token.type())
                || isContextualStatementCallableName(token.type())
                || token.type() == TRUE || token.type() == FALSE) {
            advance();
            return token.lexeme();
        }
        throw error(token, message);
    }

    private boolean reservedCallableNameFollowedByInvocation(int nameIndex) {
        int nextIndex = nameIndex + 1;
        if (nextIndex >= tokens.size()) return false;
        Token next = tokens.get(nextIndex);
        if (next.type() == LPAREN) return true;
        return next.type() == LT
                && adjacent(tokens.get(nameIndex), next)
                && looksLikeTypeArgumentCallAt(nextIndex);
    }

    private static boolean isReservedCallableName(Token.Type type) {
        return type == DO || type == DONE;
    }

    private static boolean isContextualStatementCallableName(Token.Type type) {
        return type == LOOP || type == BLOCK || type == SELECT
                || type == READCH || type == WRITECH || type == NB;
    }

    private String consumeStaticObjectKeyName(String message) {
        if (match(STRING)) return previous().lexeme();
        Token token = peek();
        if (isMemberNameToken(token.type())) {
            advance();
            return token.lexeme();
        }
        throw error(token, message);
    }

    private String consumeMemberName() {
        Token token = peek();
        if (isMemberNameToken(token.type())) {
            if (isReservedCallableName(token.type())
                    && token.type() != DONE
                    && !reservedCallableNameFollowedByInvocation(current)) {
                throw error(token, "'" + token.lexeme()
                        + "' is reserved and may only be used as a function name in a call or as an object/map key");
            }
            advance();
            return token.lexeme();
        }
        throw error(token, "expected member name after '.'");
    }

    /**
     * Reserved words remain illegal lexical identifiers, but member names live
     * in a separate namespace. This permits APIs such as SharedMutex.new(...)
     * without allowing declarations such as `val new = ...`.
     */
    private static boolean isMemberNameToken(Token.Type type) {
        return switch (type) {
            case IDENT,
                    DEFINE, CLASS, ENUM, MODULE, NAMESPACE, IMPORT, FROM, AS, EXTENDS, IMPLEMENTS,
                    TRY, CATCH, FINALLY, END, FI, IF, DO, ELSE, THEN,
                    NEW, SPAWN, DONE, RECOVER, AWAIT, ASYNC, NLEX, TRAP, NB, SELECT, READCH, WRITECH, ACTOR, ISOACTOR, SHARED, DEF, FNC, ROUTINE, FOR, OF, LOOP, BLOCK, BREAK, CONTINUE, YIELD, SUPER, ELSEIF, SWITCH, MATCH, MATCHES, EQ, NEQ, IS, WHEN, CASE, DEFAULT, FIRST, CB, UNTRUSTED, TYPE, TYPES, TYPEOF,
                    INTERFACE, TRAIT, STRUCT, IMPL, ABSTRACT, VOID, STATIC, PUB, PRIVATE, STRUCTURAL, RETURN, DEFER,
                    VAL, CONST, LET, MUT, SELF, TRUE, FALSE, NULL, OBJ, ARR -> true;
            default -> false;
        };
    }

    // A guest-language literal must not leak Java's NumberFormatException.
    // Both expression and pattern literals use the same signed-i64 bound.
    // Wider integers require a separately admitted type and backend contract.
    private long parseSignedI64(Token token) {
        String literal = token.lexeme();
        // Do not silently turn malformed token separators into valid integers.
        if (literal.endsWith("_") || literal.contains("__")) {
            throw error(token, "malformed integer separator: " + literal);
        }
        try {
            String digits = literal.replace("_", "");
            // 0b/0o/0x literals denote the same signed 64-bit two's-complement bit pattern.
            if (digits.length() > 2 && digits.charAt(0) == '0') {
                char radixMark = Character.toLowerCase(digits.charAt(1));
                int radix = radixMark == 'b' ? 2 : radixMark == 'o' ? 8 : radixMark == 'x' ? 16 : 0;
                if (radix != 0) return Long.parseUnsignedLong(digits.substring(2), radix);
            }
            return Long.parseLong(digits);
        } catch (NumberFormatException invalid) {
            throw error(token, "integer literal overflows signed 64-bit: " + literal);
        }
    }

    private Ast.Expr parseClosedRecur() {
        Token site = consume(LOOP, "expected loop");
        consume(LPAREN, "expected state bindings");
        List<String> names = new ArrayList<>();
        List<Ast.Expr> initial = new ArrayList<>(), guards = new ArrayList<>(),
                results = new ArrayList<>(), updates = new ArrayList<>();
        do {
            if (names.size() >= 8) throw error(site, "E_RECUR_LIMIT: state count");
            consume(VAL, "state binding requires val");
            String name = consume(IDENT, "state name").lexeme();
            if (names.contains(name) || name.equals("recur") || name.equals("loop"))
                throw error(site, "E_RECUR_BINDING: duplicate or reserved state");
            if (match(COLON)) {
                if (!consume(IDENT, "expected int").lexeme().equals("int"))
                    throw error(site, "E_VALUE_LOOP_PROFILE: int state required");
            }
            consume(EQUAL, "state initializer required");
            names.add(name); initial.add(parseExpression());
        } while (match(COMMA));
        consume(RPAREN, "expected ')' after state");
        consume(LBRACE, "expected loop body");
        boolean terminalElse = false;
        while (match(IF)) {
            if (guards.size() >= 32) throw error(site, "E_RECUR_LIMIT: guard count");
            guards.add(parseExpression());
            consume(LBRACE, "expected guard body");
            consume(BREAK, "expected valued break");
            results.add(parseExpression());
            consume(SEMICOLON, "expected ';' after break");
            consume(RBRACE, "expected '}' after break");
            if (match(ELSE)) { consume(LBRACE, "expected else body"); terminalElse = true; break; }
        }
        if (!matchContextualIdentifier("recur")) throw error(peek(), "E_RECUR_TAIL: expected recur");
        consume(LPAREN, "expected recur operands");
        do {
            if (updates.size() >= 8) throw error(site, "E_RECUR_LIMIT: operand count");
            updates.add(parseExpression());
        } while (match(COMMA));
        consume(RPAREN, "expected ')' after recur");
        consume(SEMICOLON, "expected ';' after recur");
        if (terminalElse) { consume(RBRACE, "expected '}' after else"); match(FI); }
        consume(RBRACE, "expected '}' after loop");
        if (check(LPAREN)) throw error(peek(), "calling a computed value loop");
        return new Ast.ClosedRecurExpr(dev.oreslang.ast.ClosedRecurPlan.create(names, initial, guards, results, updates));
    }

    // Explicit dotted Tuple is an expression at any nesting level, never
    // an argument-list spread or a grouped scalar. Keep a bounded AST.
    private Ast.TupleExpr parseDottedTuple() {
        consume(LPAREN, "expected '(' after explicit Tuple dot");
        List<Ast.Expr> elements = new ArrayList<>();
        while (!check(RPAREN)) {
            if (elements.size() >= 4096)
                throw error(peek(), "E_SOURCE_LIMIT: tuple exceeds 4096 items");
            if (startsParenthesizedRecordItem() || startsInlinePairRecordItem())
                throw error(peek(), "E_LITERAL_KIND: named item in explicit Tuple");
            elements.add(parseExpression());
            if (!match(COMMA)) break;
        }
        consume(RPAREN, "expected ')' after explicit Tuple");
        return new Ast.TupleExpr(List.copyOf(elements));
    }

    // Contextual list! is restricted to direct local initializers.
    // Preserve ordinary list(...), receiver.list(...) and lambda arguments.
    private boolean startsListBang() {
        return current + 2 < tokens.size() && isContextualIdentifier("list")
                && checkNext(BANG) && adjacent(peek(), tokens.get(current + 1))
                && tokens.get(current + 2).type() == FOR;
    }

    private boolean startsStdComp(Token.Type delimiter) {
        if (current + 4 >= tokens.size() || !isContextualIdentifier("std") || !checkNext(DOT))
            return false;
        Token name = tokens.get(current + 2);
        Token open = tokens.get(current + 3);
        return name.type() == IDENT && name.lexeme().equals("comprehension")
                && open.type() == delimiter && (delimiter != BANG || adjacent(name, open))
                && tokens.get(current + 4).type() == FOR;
    }

    private Ast.Expr compOperand(String role) {
        if (check(COMMA) || check(RPAREN) || check(SEMICOLON) || check(EOF))
            throw error(peek(), "E_COMP_OPERAND: missing " + role + " expression");
        return parseExpression();
    }

    Ast.CompBody parseComprehensionBody() {
        boolean shortForm = startsListBang();
        boolean bare = shortForm || startsStdComp(BANG);
        if (!bare && !startsStdComp(LPAREN)) throw error(peek(), "expected comprehension with leading for");
        current += shortForm ? 2 : 4;
        if (bare && adjacent(previous(), peek()))
            throw error(peek(), "E_COMP_BOUNDARY: separate '!' from 'for'");
        List<Ast.CompQualifier> qualifiers = new ArrayList<>();
        // At this boundary only, ARROW belongs to the projection clause.
        // Inside compOperand it retains its ordinary zero-arity lambda meaning.
        while (!match(ARROW)) {
            if (match(FOR)) {
                Token binder = consume(IDENT, "expected comprehension binding");
                if (!matchContextualIdentifier("in")) throw error(peek(), "expected 'in' after binding");
                qualifiers.add(new Ast.CompFor(binder.lexeme(), compOperand("source")));
            } else if (matchWhenKeyword()) {
                qualifiers.add(new Ast.CompWhen(compOperand("guard")));
            } else {
                throw error(peek(), "E_COMP_CLAUSE: expected 'for', 'when' or '->' in comprehension");
            }
            consume(COMMA, "expected ',' after comprehension clause");
        }
        Ast.CompProjection projection = new Ast.CompProjection(compOperand("projection"));
        if (check(COMMA))
            throw error(peek(), "E_COMP_FINAL: projection must be the final clause");
        if (bare) {
            if (!check(SEMICOLON)) throw error(peek(), "expected ';' after comprehension projection");
        } else {
            consume(RPAREN, "expected ')' after comprehension projection");
        }
        return new Ast.CompBody(qualifiers, projection);
    }

    // Keep unqualified backends fail-closed until their visitors implement this node.
    private boolean listProfile;

    static Ast.Program parseListProgram(String source) {
        return parseStrictAtto(source, false, true).program();
    }

    private Ast.Expr parseComprehensionExpr() {
        Token start = peek();
        var form = startsListBang() ? Ast.ComprehensionForm.LIST_BANG
                : startsStdComp(BANG) ? Ast.ComprehensionForm.QUALIFIED_BANG
                : Ast.ComprehensionForm.QUALIFIED_CALL;
        var body = parseComprehensionBody();
        if (!listProfile) throw error(start, "E_STD_COMP_LOWERING: use the bounded list AOT compiler");
        return new Ast.ComprehensionExpr(form, body, start.line(), start.column());
    }

    private void parseQuantityDeclarations() {
        while (check(DEFINE) && checkNext(IDENT)
                && (tokens.get(current + 1).lexeme().equals("dimension")
                    || tokens.get(current + 1).lexeme().equals("unit"))) {
            advance();
            boolean dimension = advance().lexeme().equals("dimension");
            Token declaration = consume(IDENT, "E_UNIT_NAME: expected a quantity name");
            String name = declaration.lexeme();
            if (dimensions.size() + units.size() >= 128) {
                throw error(declaration, "E_UNIT_LIMIT: more than 128 quantity declarations");
            }
            if (dimensions.containsKey(name) || units.containsKey(name)) {
                throw error(declaration, "E_UNIT_DUPLICATE: quantity name is already declared");
            }
            if (dimension) {
                consume(SEMICOLON, "expected ';' after dimension declaration");
                dimensions.put(name, VerifiedQuantityUnit.base(name));
                continue;
            }
            consume(COLON, "expected ':' before a unit's dimension");
            Token dimensionName = consume(IDENT, "E_UNIT_NAME: expected the declared dimension");
            var base = dimensions.get(dimensionName.lexeme());
            if (base == null) throw error(dimensionName, "E_UNIT_NAME: unknown dimension");
            var unit = base;
            if (match(EQUAL)) {
                if (check(INT)) {
                    long factor = readQuantityFactor();
                    consume(STAR, "expected '*' after a unit scale factor");
                    unit = readQuantityUnit().scale(factor, false);
                } else {
                    unit = readQuantityUnit();
                    if (match(SLASH, STAR)) {
                        boolean divide = previous().type() == SLASH;
                        unit = unit.scale(readQuantityFactor(), divide);
                    }
                }
                if (!unit.sameDimension(base)) {
                    throw error(dimensionName, "E_UNIT_DIMENSION: derived unit has the wrong dimension");
                }
            } else if (!canonicalUnitDimensions.add(dimensionName.lexeme())) {
                throw error(dimensionName, "E_UNIT_DUPLICATE: dimension already has a canonical unit");
            }
            consume(SEMICOLON, "expected ';' after unit declaration");
            units.put(name, unit);
        }
    }

    private VerifiedQuantityUnit readQuantityUnit() {
        Token name = consume(IDENT, "E_UNIT_NAME: expected a unit name");
        var unit = units.get(name.lexeme());
        if (unit == null) throw error(name, "E_UNIT_NAME: unknown unit '" + name.lexeme() + "'");
        return unit;
    }

    private long readQuantityFactor() {
        Token factor = consume(INT, "E_UNIT_SCALE: expected a positive signed i64 factor");
        long value;
        try {
            value = parseSignedI64(factor);
        } catch (IllegalArgumentException malformed) {
            throw error(factor, "E_UNIT_SCALE: expected a positive signed i64 factor");
        }
        if (value <= 0) throw error(factor, "E_UNIT_SCALE: expected a positive signed i64 factor");
        return value;
    }

    private boolean hasQuantitySuffixInReturn() {
        if (dimensions.isEmpty()) return false;
        for (int i = current; i + 3 < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.type() == SEMICOLON || token.type() == LBRACE || token.type() == RBRACE
                    || token.type() == END || token.type() == RETURN) break;
            if ((token.type() == DOT || token.type() == DOUBLE_COLON)
                    && tokens.get(i + 1).type() == LT && tokens.get(i + 2).type() == IDENT
                    && tokens.get(i + 3).type() == GT) return true;
            if (token.type() == AS && units.containsKey(tokens.get(i + 1).lexeme())) return true;
            if (token.type() == INT && tokens.get(i + 1).type() == LT
                    && adjacent(token, tokens.get(i + 1))
                    && tokens.get(i + 2).type() == IDENT && tokens.get(i + 3).type() == GT) return true;
        }
        return false;
    }

    private static final Ast.TypeRef VERIFIED_CARRIER = Ast.TypeRef.simple("int");

    private static final Interval SIGNED_I32 = new Interval(Integer.MIN_VALUE, Integer.MAX_VALUE);

    private record RefinedQuantity(VerifiedQuantityUnit unit, Interval range, boolean i32) {
        private static final RefinedQuantity SCALAR =
                new RefinedQuantity(VerifiedQuantityUnit.SCALAR, Interval.anyI64(), false);
        private static final RefinedQuantity SCALAR_I32 =
                new RefinedQuantity(VerifiedQuantityUnit.SCALAR, SIGNED_I32, true);

        RefinedQuantity(VerifiedQuantityUnit unit, Interval range) {
            this(unit, range, false);
        }

        RefinedQuantity constrain(String operator, long bound) {
            return new RefinedQuantity(unit, range.constrain(operator, bound), i32);
        }

        void require(RefinedQuantity actual, String category, String operation) {
            if (unit.equals(VerifiedQuantityUnit.SCALAR) && !actual.unit.equals(unit)) {
                throw new IllegalArgumentException("E_UNIT_ERASURE: " + operation + " requires dimensionless scale one");
            }
            unit.requireCompatible(actual.unit);
            if (!actual.range.entails(range)) {
                throw new IllegalArgumentException(category + ": " + operation
                        + " requires " + range + " but only " + actual.range + " is proven");
            }
        }
    }

    private record VerifiedFunction(String loweredName, List<RefinedQuantity> parameters,
                                    RefinedQuantity result, List<Integer> upperParameters) { }

    private record QuantityTerm(Ast.Expr expression, RefinedQuantity type, int depth,
                                Set<String> upperBounds) {
        QuantityTerm(Ast.Expr expression, RefinedQuantity type, int depth) {
            this(expression, type, depth, Set.of());
        }
        VerifiedQuantityUnit unit() { return type.unit(); }
    }

    private boolean atRefinedQuantityAlias() {
        return check(TYPE) && current + 4 < tokens.size()
                && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 2).type() == EQUAL
                && isVerifiedCarrier(tokens.get(current + 3).lexeme())
                && tokens.get(current + 4).lexeme().equals("where");
    }

    private static boolean isVerifiedCarrier(String spelling) {
        return spelling.equals("int") || spelling.equals("i32");
    }

    private void parseRefinedQuantityAlias() {
        consume(TYPE, "expected 'type'");
        Token name = consume(IDENT, "expected refinement name");
        consume(EQUAL, "expected '=' before refinement carrier");
        Token carrier = consume(IDENT, "expected int or i32 refinement carrier");
        boolean i32 = carrier.lexeme().equals("i32");
        if (strictVerifiedI64 && i32) throw error(carrier, "E_VERIFY_UNSUPPORTED: i32 strict proof pending");
        consumeContextualIdentifier("where", "expected 'where' before refinement");
        VerifiedQuantityUnit unit = null;
        var range = i32 ? SIGNED_I32 : Interval.anyI64();
        do {
            if (isContextualIdentifier("units")) {
                if (unit != null) throw error(peek(), "E_UNIT_DUPLICATE: repeated unit clause");
                advance();
                consumeContextualIdentifier("in", "expected 'in' after units");
                unit = readQuantityUnit();
            } else {
                consume(SELF, "E_REFINEMENT_PREDICATE: expected self");
                String operator = readQuantityComparison();
                range = range.constrain(operator, readSignedQuantityInteger());
            }
            if (!isContextualIdentifier("and")) break;
            advance();
        } while (true);
        consume(SEMICOLON, "expected ';' after refinement");
        if (refinementAliases.size() >= 128) throw error(name, "E_REFINEMENT_LIMIT: too many aliases");
        if (isVerifiedCarrier(name.lexeme()) || refinementAliases.putIfAbsent(name.lexeme(),
                new RefinedQuantity(unit == null ? VerifiedQuantityUnit.SCALAR : unit, range, i32)) != null) {
            throw error(name, "E_REFINEMENT_DUPLICATE: duplicate refinement name");
        }
    }

    private String readQuantityComparison() {
        if (match(GT, GTE, LT, LTE, EQ)) return previous().lexeme();
        throw error(peek(), "E_REFINEMENT_PREDICATE: expected a signed interval comparison");
    }

    private long readSignedQuantityInteger() {
        boolean negative = match(MINUS);
        Token number = consume(INT, "expected an integer constant");
        return negative ? parseSignedI64(new Token(INT, "-" + number.lexeme(), number.line(), number.column()))
                : parseSignedI64(number);
    }

    private RefinedQuantity readRefinedType(Token name) {
        if (name.lexeme().equals("int")) return RefinedQuantity.SCALAR;
        if (name.lexeme().equals("i32")) {
            if (strictVerifiedI64) throw error(name, "E_VERIFY_UNSUPPORTED: i32 strict proof pending");
            return RefinedQuantity.SCALAR_I32;
        }
        var type = refinementAliases.get(name.lexeme());
        if (type == null) throw error(name, "E_REFINEMENT_NAME: unknown verified scalar type");
        return type;
    }

    private RefinedQuantity readVerifiedBound(RefinedQuantity type, String operator) {
        long value = readSignedQuantityInteger();
        Token number = previous();
        var unit = VerifiedQuantityUnit.SCALAR;
        if (check(LT) && adjacent(number, peek())) {
            advance();
            unit = readQuantityUnit();
            consume(GT, "expected '>' after contract unit");
        }
        type.unit().requireCompatible(unit);
        return type.constrain(operator, value);
    }

    private Token verifiedName(String description) {
        Token name = consume(IDENT, description);
        if (name.type() != IDENT || (strictVerifiedI64 && name.lexeme().startsWith(STRICT_CELL_PREFIX)))
            throw error(name, description);
        return name;
    }

    private List<Ast.Decl> parseVerifiedFunctions() {
        while (atRefinedQuantityAlias()) parseRefinedQuantityAlias();
        List<Ast.Decl> declarations = new ArrayList<>();
        verifiedCallable = true;
        boolean mainSeen = false;
        while (!check(EOF)) {
            if (verifiedFunctions.size() >= 64) throw error(peek(), "E_REFINEMENT_LIMIT: too many verified functions");
            if (mainSeen) throw error(peek(), "E_REFINEMENT_SCOPE: main must be the final verified function");
            boolean isPublic = match(PUB);
            if (!isPublic) match(PRIVATE);
            consume(FNC, "E_REFINEMENT_SCOPE: expected a verified function declaration");
            Token name = verifiedName("expected a function name");
            boolean isMain = name.lexeme().equals("main");
            if (isPublic != isMain) {
                throw error(name, "E_REFINEMENT_EXPORT: only the scalar main may be public");
            }
            if (verifiedFunctions.containsKey(name.lexeme())) {
                throw error(name, "E_REFINEMENT_DUPLICATE: duplicate verified function");
            }
            verifiedLocals.clear();
            verifiedUpperBounds.clear();
            strictMutable.clear();
            strictLoopExits.clear();
            strictArrays.clear();strictArrayCells=0;
            consume(LPAREN, "expected '('");
            List<Ast.Param> parameters = new ArrayList<>();
            if (!check(RPAREN)) {
                do {
                    if (parameters.size() >= 16) throw error(peek(), "E_REFINEMENT_LIMIT: too many parameters");
                    var type = readRefinedType(consume(IDENT, "expected a parameter type"));
                    Token param = verifiedName("expected a parameter name");
                    if (verifiedLocals.putIfAbsent(param.lexeme(), type) != null)
                        throw error(param, "E_REFINEMENT_DUPLICATE: duplicate parameter");
                    verifiedUpperBounds.put(param.lexeme(), Set.of(param.lexeme()));
                    parameters.add(new Ast.Param(VERIFIED_CARRIER, param.lexeme()));
                } while (match(COMMA));
            }
            consume(RPAREN, "expected ')'");
            consume(ARROW, "expected '->' before verified result");
            var result = readRefinedType(consume(IDENT, "expected a result type"));
            if (isMain && (!parameters.isEmpty() || !result.equals(RefinedQuantity.SCALAR))) {
                throw error(name, "E_REFINEMENT_EXPORT: main must have signature () -> int");
            }
            while (isContextualIdentifier("requires")) {
                if (isMain) throw error(peek(), "E_REFINEMENT_EXPORT: main cannot require caller facts");
                advance();
                Token param = verifiedName("expected a parameter name in requires");
                var type = verifiedLocals.get(param.lexeme());
                if (type == null) throw error(param, "E_REFINEMENT_NAME: requires must name a parameter");
                verifiedLocals.put(param.lexeme(), readVerifiedBound(type, readQuantityComparison()));
            }
            List<RefinedQuantity> required = parameters.stream()
                    .map(param -> verifiedLocals.get(param.name())).toList();
            final RefinedQuantity returnType = result;
            List<Integer> upperParameters = new ArrayList<>();
            while (isContextualIdentifier("ensures")) {
                advance();
                consumeContextualIdentifier("result", "E_REFINEMENT_PREDICATE: ensures must constrain result");
                String comparison = readQuantityComparison();
                if (comparison.equals("<=") && check(IDENT)) {
                    Token param = verifiedName("expected a parameter name in ensures");
                    int index = parameters.stream().map(Ast.Param::name).toList().indexOf(param.lexeme());
                    if (index < 0) throw error(param, "E_REFINEMENT_NAME: ensures must name a parameter");
                    result.unit().requireCompatible(required.get(index).unit());
                    upperParameters.add(index);
                } else {
                    result = readVerifiedBound(result, comparison);
                }
            }

            consume(LBRACE, "expected '{' after verified signature");
            List<Ast.Stmt> body = new ArrayList<>();
            while (!strictVerifiedI64 && match(VAL)) {
                if (body.size() >= 128) throw error(peek(), "E_REFINEMENT_LIMIT: too many immutable bindings");
                Token first = consume(IDENT, "expected a binding type or name");
                String localName;
                RefinedQuantity type;
                if (match(COLON)) {
                    localName = first.lexeme();
                    type = readRefinedType(consume(IDENT, "expected a binding type"));
                } else {
                    type = readRefinedType(first);
                    localName = verifiedName("expected a binding name").lexeme();
                }
                consume(EQUAL, "expected '=' before immutable initializer");
                var term = parseVerifiedExpression(0);
                type.require(term.type(), "E_REFINEMENT_BINDING", "binding " + localName);
                consume(SEMICOLON, "expected ';' after immutable binding");
                var localType = new RefinedQuantity(type.unit(), term.type().range(), type.i32());
                if (verifiedLocals.putIfAbsent(localName, localType) != null)
                    throw error(first, "E_REFINEMENT_DUPLICATE: duplicate verified binding");
                verifiedUpperBounds.put(localName, term.upperBounds());
                body.add(new Ast.BindingStmt(Ast.BindingKind.VAL, VERIFIED_CARRIER, localName, term.expression(), false));
            }
            if (strictVerifiedI64) {
                body.addAll(strictVerifiedReturns(returnType,result,name,upperParameters,parameters,required,0));
                if(!strictAlwaysReturns(body))throw error(peek(),"E_VERIFY_UNSUPPORTED: strict function must return on all paths");
            } else {
                consume(RETURN, "E_REFINEMENT_BODY: expected an explicit return after immutable bindings");
                var term = parseVerifiedExpression(0);
                returnType.require(term.type(), "E_REFINEMENT_RETURN", "return from " + name.lexeme());
                result.require(term.type(), "E_REFINEMENT_POSTCONDITION", "ensures of " + name.lexeme());
                for (int upper : upperParameters) {
                    String parameter = parameters.get(upper).name();
                    if (!term.upperBounds().contains(parameter) && !term.type().range().atMost(required.get(upper).range())) {
                        throw error(name, "E_REFINEMENT_POSTCONDITION: cannot prove result <= " + parameter);
                    }
                }
                consume(SEMICOLON, "expected ';' after return");
                body.add(new Ast.ReturnStmt(term.expression()));

            }
            consume(RBRACE, "expected '}' after verified return");

            String lowered = isMain ? "main" : "$verified$" + name.lexeme();
            declarations.add(new Ast.FunctionDecl(lowered, Ast.CallableKind.FNC,
                    isPublic ? Ast.Visibility.PUBLIC : Ast.Visibility.PRIVATE, false,
                    Ast.ActorKind.NONE, List.of(), parameters, VERIFIED_CARRIER, List.of(), body));
            verifiedFunctions.put(name.lexeme(), new VerifiedFunction(lowered, required, result, List.copyOf(upperParameters)));
            mainSeen = isMain;
        }
        if (!mainSeen) throw error(peek(), "E_REFINEMENT_EXPORT: verified source requires a public main");
        return declarations;
    }

    private record StrictEdges(Ast.Expr test, Map<String,RefinedQuantity> yes, Map<String,RefinedQuantity> no) {}
    private void restoreStrictFacts(Map<String,RefinedQuantity> facts) {
        verifiedLocals.clear(); verifiedLocals.putAll(facts);
    }
    private static Map<String,RefinedQuantity> joinStrictFacts(Map<String,RefinedQuantity> a,Map<String,RefinedQuantity> b) {
        Map<String,RefinedQuantity> out=new HashMap<>();
        a.forEach((k,v)->out.put(k,new RefinedQuantity(v.unit(),v.range().join(b.get(k).range()),v.i32())));
        return out;
    }
    private StrictEdges strictCondition(Map<String,RefinedQuantity> facts,int depth) {
        if(depth>16)throw error(peek(),"E_VERIFY_UNSUPPORTED: condition depth");
        var p=strictConjunction(facts,depth);
        while(matchAdjacentPair(PIPE)) {
            var q=strictConjunction(p.no(),depth);
            p=new StrictEdges(new Ast.BinaryExpr("||",p.test(),q.test()),joinStrictFacts(p.yes(),q.yes()),q.no());
        }
        return p;
    }
    private StrictEdges strictConjunction(Map<String,RefinedQuantity> facts,int depth) {
        var p=strictPredicate(facts,depth);
        while(matchAdjacentPair(AMP)) {
            var q=strictPredicate(p.yes(),depth);
            p=new StrictEdges(new Ast.BinaryExpr("&&",p.test(),q.test()),q.yes(),joinStrictFacts(p.no(),q.no()));
        }
        return p;
    }
    private StrictEdges strictPredicate(Map<String,RefinedQuantity> facts,int depth) {
        if(depth>16)throw error(peek(),"E_VERIFY_UNSUPPORTED: predicate depth");
        restoreStrictFacts(facts);
        if(match(BANG)) {
            var p=strictPredicate(facts,depth+1);
            return new StrictEdges(new Ast.UnaryExpr("!",p.test()),p.no(),p.yes());
        }
        if(match(LPAREN)) {
            var p=strictCondition(facts,depth+1);consume(RPAREN,"expected ')'");return p;
        }
        var left=parseVerifiedExpression(0);
        String op;
        if(match(EQ,EQUAL_EQUAL))op="==";
        else if(match(NEQ,BANG_EQUAL)||matchAdjacentBangEqKeyword())op="!=";
        else if(match(LT,LTE,GT,GTE))op=previous().lexeme();
        else throw error(peek(),"E_VERIFY_UNSUPPORTED: strict comparison required");
        var right=parseVerifiedExpression(0);
        left.unit().requireCompatible(right.unit());
        Map<String,RefinedQuantity> yes=new HashMap<>(facts),no=new HashMap<>(facts);
        String swapped=switch(op) {
            case "<" -> ">"; case "<=" -> ">="; case ">" -> "<"; case ">=" -> "<="; default -> op;
        };
        for(int side=0;side<2;side++) {
            var operand=side==0?left:right;
            var peer=(side==0?right:left).type().range();
            if(!(operand.expression() instanceof Ast.NameExpr read) || !facts.containsKey(read.name()))continue;
            var binding=facts.get(read.name());
            String cmp=side==0?op:swapped;
            String inverse=switch(cmp) {
                case "<" -> ">="; case "<=" -> ">"; case ">" -> "<="; case ">=" -> "<"; case "==" -> "!="; default -> "==";
            };
            java.util.function.Function<String,Interval> edge=test->{
                if(test.equals("=="))return binding.range().whenEqual(peer);
                if(test.equals("!=")&&peer.minimum()!=peer.maximum())return binding.range();
                return binding.range().restrict(test,test.startsWith("<")?peer.maximum():peer.minimum());
            };
            yes.put(read.name(),new RefinedQuantity(binding.unit(),edge.apply(cmp),binding.i32()));
            no.put(read.name(),new RefinedQuantity(binding.unit(),edge.apply(inverse),binding.i32()));
        }
        return new StrictEdges(new Ast.BinaryExpr(op.equals("==")?"eq":op.equals("!=")?"neq":op,left.expression(),right.expression()),yes,no);
    }
    /** {@code set name <-} starts at this token. */
    private boolean strictSetAt(int at) {
        return at>=0&&at+3<tokens.size()&&tokens.get(at).type()==IDENT&&tokens.get(at).lexeme().equals("set")
                &&tokens.get(at+1).type()==IDENT&&tokens.get(at+2).type()==LT&&tokens.get(at+3).type()==MINUS
                &&adjacent(tokens.get(at+2),tokens.get(at+3));
    }

    private List<Ast.Stmt> strictVerifiedReturns(RefinedQuantity declared,RefinedQuantity guaranteed,Token name,
            List<Integer> upperParameters,List<Ast.Param> parameters,List<RefinedQuantity> required,int depth) {
        if(depth>16)throw error(peek(),"E_VERIFY_UNSUPPORTED: strict return depth");
        if(check(RBRACE))return List.of();
        if(check(BREAK)||check(CONTINUE)){
            if(strictLoopExits.isEmpty())
                throw error(peek(),"E_VERIFY_UNSUPPORTED: loop exit outside strict while");
            boolean breaking=match(BREAK);
            if(!breaking)consume(CONTINUE,"expected continue");
            consume(SEMICOLON,"expected ';'");
            if(!check(RBRACE))throw error(peek(),"E_VERIFY_UNSUPPORTED: statement after unconditional loop exit");
            var loop=strictLoopExits.peek();
            if(breaking)loop.hasBreak=true;
            else for(var entry:loop.writes.entrySet())
                entry.getValue().require(verifiedLocals.get(entry.getKey()),"E_REFINEMENT_BINDING","continue backedge "+entry.getKey());
            return breaking?List.of(new Ast.BreakStmt()):List.of(new Ast.ContinueStmt());
        }
        if(match(VAL)) {
            Token first=consume(IDENT,"expected immutable binding type or name");
            String key;
            RefinedQuantity type=null;
            if(match(COLON)) {
                key=first.lexeme();type=readRefinedType(consume(IDENT,"expected binding type"));
            } else if(check(EQUAL)) {
                key=first.lexeme();
            } else {
                type=readRefinedType(first);key=verifiedName("expected immutable binding name").lexeme();
            }
            if(key.startsWith(STRICT_CELL_PREFIX)||strictArrays.containsKey(key))
                throw error(first,"E_VERIFY_UNSUPPORTED: reserved or reused array binding");
            if(check(SEMICOLON))throw error(peek(),"E_MISSING_INITIALIZER: explicit initializer required");
            consume(EQUAL,"expected '='");
            if(check(IDENT)&&peek().lexeme().equals("Array")){
                if(type!=null||verifiedLocals.containsKey(key))
                    throw error(first,"E_VERIFY_UNSUPPORTED: fixed array requires fresh inferred val");
                advance();consume(DOT,"expected '.'");
                if(!peek().lexeme().equals("of"))throw error(peek(),"E_VERIFY_UNSUPPORTED: expected Array.of");
                advance();
                consume(LPAREN,"expected '('");
                var cells=new ArrayList<QuantityTerm>();var statements=new ArrayList<Ast.Stmt>();
                do{
                    if(cells.size()>=16||strictArrayCells>=64)throw error(first,"E_UNIT_LIMIT: fixed array cell budget");
                    var cell=parseVerifiedExpression(0);
                    if(!cell.unit().equals(VerifiedQuantityUnit.SCALAR))throw error(first,"E_UNIT_DIMENSION: scalar array cell");
                    String generated=STRICT_CELL_PREFIX+(strictArrayCells++);
                    statements.add(new Ast.BindingStmt(Ast.BindingKind.VAL,VERIFIED_CARRIER,generated,cell.expression(),false));
                    cells.add(new QuantityTerm(new Ast.NameExpr(generated),cell.type(),0));
                }while(match(COMMA));
                consume(RPAREN,"expected ')'");consume(SEMICOLON,"expected ';'");
                var range=cells.get(0).type().range();
                for(var cell:cells)range=range.join(cell.type().range());
                verifiedLocals.put(key,new RefinedQuantity(VerifiedQuantityUnit.SCALAR,range,false));
                verifiedUpperBounds.put(key,Set.of());strictArrays.put(key,List.copyOf(cells));
                statements.addAll(strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1));
                return statements;
            }
            var value=parseVerifiedExpression(0);consume(SEMICOLON,"expected ';'");
            if(type!=null)type.require(value.type(),"E_REFINEMENT_BINDING","immutable binding "+key);
            var fact=type==null?value.type():new RefinedQuantity(type.unit(),value.type().range(),type.i32());
            if(verifiedLocals.putIfAbsent(key,fact)!=null)
                throw error(first,"E_REFINEMENT_DUPLICATE: duplicate binding");
            verifiedUpperBounds.put(key,value.upperBounds());
            var tail=new ArrayList<>(strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1));
            tail.add(0,new Ast.BindingStmt(Ast.BindingKind.VAL,VERIFIED_CARRIER,key,value.expression(),false));
            return tail;
        }
        if(match(LET)) {
            Token typeName=consume(IDENT,"expected mutable scalar type");
            var type=readRefinedType(typeName);
            Token local=verifiedName("expected mutable scalar name");
            if(check(SEMICOLON))throw error(peek(),"E_MISSING_INITIALIZER: explicit initializer required");
            consume(EQUAL,"expected '='");var value=parseVerifiedExpression(0);consume(SEMICOLON,"expected ';'");
            type.require(value.type(),"E_REFINEMENT_BINDING","mutable binding "+local.lexeme());
            var key=local.lexeme();
            if(strictArrays.containsKey(key))throw error(local,"E_VERIFY_UNSUPPORTED: reused array binding");
            if(verifiedLocals.putIfAbsent(key,new RefinedQuantity(type.unit(),value.type().range(),type.i32()))!=null)
                throw error(local,"E_REFINEMENT_DUPLICATE: duplicate binding");
            strictMutable.put(key,type);verifiedUpperBounds.put(key,value.upperBounds());
            var tail=new ArrayList<>(strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1));
            tail.add(0,new Ast.BindingStmt(Ast.BindingKind.LET,VERIFIED_CARRIER,key,value.expression(),false));
            return tail;
        }
        boolean arrow=strictSetAt(current);
        if(arrow||check(IDENT)&&checkNext(EQUAL)) {
            if(arrow)advance();
            Token local=verifiedName("expected mutable binding");String key=local.lexeme();
            var type=strictMutable.get(key);
            if(type==null)throw error(local,"E_VERIFY_UNSUPPORTED: assignment requires mutable binding");
            if(arrow){advance();advance();}else consume(EQUAL,"expected '='");
            var value=parseVerifiedExpression(0);consume(SEMICOLON,"expected ';'");
            type.require(value.type(),"E_REFINEMENT_BINDING","assignment "+key);
            verifiedLocals.put(key,new RefinedQuantity(type.unit(),value.type().range(),type.i32()));
            verifiedUpperBounds.put(key,value.upperBounds());
            var tail=new ArrayList<>(strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1));
            tail.add(0,new Ast.ExprStmt(new Ast.AssignExpr(new Ast.NameExpr(key),value.expression())));
            return tail;
        }
        if(match(WHILE)) {
            int brace=current;
            while(brace<tokens.size()&&tokens.get(brace).type()!=LBRACE&&tokens.get(brace).type()!=EOF)brace++;
            if(brace>=tokens.size()||tokens.get(brace).type()!=LBRACE)
                throw error(peek(),"E_VERIFY_UNSUPPORTED: loop block required");
            var savedMutable=new HashMap<>(strictMutable);
            var writes=new HashSet<String>();
            int nesting=1,k=brace+1;
            for(;k<tokens.size()&&nesting>0;k++){
                var tok=tokens.get(k);
                if(tok.type()==LBRACE)nesting++;
                else if(tok.type()==RBRACE)nesting--;
                else if(tok.type()==IDENT&&k+1<tokens.size()&&(tokens.get(k+1).type()==EQUAL||strictSetAt(k-1))
                        &&savedMutable.containsKey(tok.lexeme()))writes.add(tok.lexeme());
            }
            if(nesting!=0)throw error(peek(),"E_VERIFY_UNSUPPORTED: unterminated loop");
            var header=new HashMap<>(verifiedLocals);
            for(var key:writes){
                var invariant=savedMutable.get(key);
                invariant.require(header.get(key),"E_REFINEMENT_BINDING","loop entry "+key);
                header.put(key,invariant);verifiedUpperBounds.put(key,Set.of());
            }
            // Relations mentioning mutable identities must not survive their writes.
            verifiedUpperBounds.replaceAll((key,bounds)->{
                var remaining=new HashSet<>(bounds);remaining.removeAll(writes);return Set.copyOf(remaining);
            });
            var headerBounds=new HashMap<>(verifiedUpperBounds);
            var edges=strictCondition(header,0);
            consume(LBRACE,"expected '{'");restoreStrictFacts(edges.yes());
            var invariants=new HashMap<String,RefinedQuantity>();
            for(var key:writes)invariants.put(key,savedMutable.get(key));
            var loop=new StrictLoopExitContext(invariants);
            strictLoopExits.push(loop);
            List<Ast.Stmt> loopBody;
            try {
                loopBody=strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1);
            } finally { strictLoopExits.pop(); }
            consume(RBRACE,"expected '}'");
            if(!strictAlwaysStops(loopBody))for(var key:writes)
                savedMutable.get(key).require(verifiedLocals.get(key),"E_REFINEMENT_BINDING","loop backedge "+key);
            // A break edge may leave with the condition still true.
            restoreStrictFacts(loop.hasBreak?header:edges.no());
            verifiedUpperBounds.clear();verifiedUpperBounds.putAll(headerBounds);
            strictMutable.clear();strictMutable.putAll(savedMutable);
            var tail=new ArrayList<>(strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1));
            tail.add(0,new Ast.ForStmt(null,edges.test(),null,loopBody));
            return tail;
        }
        if(match(IF)) {
            var incoming=new HashMap<>(verifiedLocals);
            var p=strictCondition(incoming,0);
            var savedBounds=new HashMap<>(verifiedUpperBounds);
            var savedMutable=new HashMap<>(strictMutable);
            consume(LBRACE,"expected '{'");restoreStrictFacts(p.yes());
            var yes=strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1);
            consume(RBRACE,"expected '}'");
            var yesFacts=new HashMap<>(verifiedLocals);
            var yesBounds=new HashMap<>(verifiedUpperBounds);
            restoreStrictFacts(p.no());
            verifiedUpperBounds.clear();verifiedUpperBounds.putAll(savedBounds);
            strictMutable.clear();strictMutable.putAll(savedMutable);
            List<Ast.Stmt> no=List.of();
            if(match(ELSE)){
                consume(LBRACE,"expected '{'");
                no=strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1);
                consume(RBRACE,"expected '}'");
            }
            var noFacts=new HashMap<>(verifiedLocals);
            var noBounds=new HashMap<>(verifiedUpperBounds);
            boolean yr=strictAlwaysStops(yes),nr=strictAlwaysStops(no);
            var statements=new ArrayList<Ast.Stmt>();
            statements.add(new Ast.IfStmt(List.of(new Ast.IfBranch(p.test(),yes)),no));
            // Only bindings in the incoming lexical scope can reach the continuation.
            // Returning edges contribute no facts; intersect relational proofs otherwise.
            restoreStrictFacts(incoming);
            verifiedUpperBounds.clear();strictMutable.clear();strictMutable.putAll(savedMutable);
            for(var key:incoming.keySet()){
                var y=yesFacts.get(key);var n=noFacts.get(key);
                verifiedLocals.put(key,yr?n:nr?y:new RefinedQuantity(y.unit(),y.range().join(n.range()),y.i32()));
                var bounds=new HashSet<>(yr?noBounds.get(key):yesBounds.get(key));
                if(!yr&&!nr)bounds.retainAll(noBounds.get(key));
                verifiedUpperBounds.put(key,Set.copyOf(bounds));
            }
            if(!yr||!nr)statements.addAll(strictVerifiedReturns(declared,guaranteed,name,upperParameters,parameters,required,depth+1));
            return statements;
        }
        consume(RETURN,"E_VERIFY_UNSUPPORTED: strict returning conditionals only");
        var term=parseVerifiedExpression(0);
        declared.require(term.type(),"E_REFINEMENT_RETURN","return from "+name.lexeme());
        guaranteed.require(term.type(),"E_REFINEMENT_POSTCONDITION","ensures of "+name.lexeme());
        for(int upper:upperParameters) {
            String parameter=parameters.get(upper).name();
            if(!term.upperBounds().contains(parameter)&&!term.type().range().atMost(verifiedLocals.get(parameter).range()))
                throw error(name,"E_REFINEMENT_POSTCONDITION: cannot prove result <= "+parameter);
        }
        consume(SEMICOLON,"expected ';'");
        return List.of(new Ast.ReturnStmt(term.expression()));
    }

    private static boolean strictAlwaysStops(List<Ast.Stmt> body) {
        if(body.isEmpty())return false;
        var last=body.get(body.size()-1);
        if(last instanceof Ast.ReturnStmt||last instanceof Ast.BreakStmt||last instanceof Ast.ContinueStmt)return true;
        if(last instanceof Ast.IfStmt branch)
            return branch.branches().stream().allMatch(arm->strictAlwaysStops(arm.body()))
                && strictAlwaysStops(branch.elseBody());
        return false;
    }

    private static boolean strictAlwaysReturns(List<Ast.Stmt> body) {
        if(body.isEmpty())return false;
        var last=body.get(body.size()-1);
        if(last instanceof Ast.ReturnStmt)return true;
        if(last instanceof Ast.IfStmt branch)
            return branch.branches().stream().allMatch(arm->strictAlwaysReturns(arm.body()))
                && strictAlwaysReturns(branch.elseBody());
        return false;
    }

    private QuantityTerm verifiedReference(int depth) {
        Token name = verifiedName("expected an immutable value or a verified function name");
        if (!match(LPAREN)) {
            var type = verifiedLocals.get(name.lexeme());
            if (type == null) throw error(name, "E_REFINEMENT_NAME: unknown immutable value");
            var cells=strictArrays.get(name.lexeme());
            if(cells!=null){
                if(!match(LBRACKET))throw error(name,"E_VERIFY_UNSUPPORTED: array cannot escape or be used as scalar");
                var index=parseVerifiedExpression(depth+1);consume(RBRACKET,"expected ']'");
                if(!index.unit().equals(VerifiedQuantityUnit.SCALAR))throw error(name,"E_UNIT_DIMENSION: scalar index required");
                long lo=index.type().range().minimum(),hi=index.type().range().maximum();
                if(lo<0||hi>=cells.size())throw error(name,"E_VERIFY_UNPROVEN: index not proved within receiver bounds");
                if(!(index.expression() instanceof Ast.NameExpr||index.expression() instanceof Ast.LiteralExpr))
                    throw error(name,"E_VERIFY_UNSUPPORTED: fixed index requires local or literal");
                Ast.Expr value=cells.get((int)hi).expression();
                var range=cells.get((int)hi).type().range();
                for(long k=hi-1;k>=lo;k--){
                    var cell=cells.get((int)k);range=range.join(cell.type().range());
                    value=new Ast.ConditionalExpr(new Ast.BinaryExpr("==",index.expression(),new Ast.LiteralExpr(k)),cell.expression(),value);
                }
                return new QuantityTerm(value,new RefinedQuantity(VerifiedQuantityUnit.SCALAR,range,false),depth+1);
            }
            return new QuantityTerm(new Ast.NameExpr(name.lexeme()), type, 0, verifiedUpperBounds.get(name.lexeme()));
        }
        var function = verifiedFunctions.get(name.lexeme());
        if (function == null) throw error(name, "E_REFINEMENT_CALL: expected an earlier verified function");
        List<Ast.Expr> arguments = new ArrayList<>();
        Set<String> upperBounds = new HashSet<>();
        int height = 1;
        if (!check(RPAREN)) {
            do {
                int index = arguments.size();
                if (index >= function.parameters().size()) throw error(name, "E_REFINEMENT_CALL: incorrect arity");
                var argument = parseVerifiedExpression(depth + 1);
                function.parameters().get(index).require(argument.type(),
                        "E_REFINEMENT_PRECONDITION", "argument " + (index + 1) + " of " + name.lexeme());
                arguments.add(argument.expression());
                if (function.upperParameters().contains(index)) upperBounds.addAll(argument.upperBounds());
                height = Math.max(height, argument.depth() + 1);
            } while (match(COMMA));
        }
        consume(RPAREN, "expected ')' after verified arguments");
        if (arguments.size() != function.parameters().size()) throw error(name, "E_REFINEMENT_CALL: incorrect arity");
        if (height > MAX_UNARY_NESTING) throw error(name, "E_UNIT_LIMIT: quantity expression is too deep");
        return new QuantityTerm(new Ast.CallExpr(new Ast.NameExpr(function.loweredName()), arguments),
                function.result(), height, Set.copyOf(upperBounds));
    }

    private Ast.Expr parseQuantityReturn() {
        var term = parseVerifiedExpression(0);
        if (!term.unit().equals(VerifiedQuantityUnit.SCALAR)) {
            throw error(peek(), "E_UNIT_ERASURE: an unannotated int requires dimensionless scale one");
        }
        return term.expression();
    }

    private QuantityTerm attachVerifiedUnit(QuantityTerm term, Token name) {
        var unit = units.get(name.lexeme());
        if (unit == null) throw error(name, "E_UNIT_NAME: unknown unit");
        if (refinementAliases.containsKey(name.lexeme()) || Set.of("int", "i64", "i32").contains(name.lexeme()))
            throw error(name, "E_UNIT_NAME: ambiguous unit and type target");
        if (!term.unit().equals(VerifiedQuantityUnit.SCALAR))
            throw error(name, "E_UNIT_ATTACHMENT: unit attachment requires dimensionless scale one");
        if (term.depth() >= MAX_UNARY_NESTING)
            throw error(name, "E_UNIT_LIMIT: quantity expression is too deep");
        return new QuantityTerm(term.expression(),
                new RefinedQuantity(unit, term.type().range(), term.type().i32()), term.depth() + 1);
    }

    private QuantityTerm checkedVerifiedCast(QuantityTerm term, Token name, boolean legacyUnit) {
        if (legacyUnit && units.containsKey(name.lexeme())) return attachVerifiedUnit(term, name);
        var target = readRefinedType(name);
        if (target.unit().equals(VerifiedQuantityUnit.SCALAR) && !term.unit().equals(VerifiedQuantityUnit.SCALAR))
            throw error(name, "E_UNIT_ERASURE: scalar cast cannot erase units");
        target.unit().requireCompatible(term.unit());
        if (term.depth() >= MAX_UNARY_NESTING)
            throw error(name, "E_UNIT_LIMIT: quantity expression is too deep");
        if (strictVerifiedI64 && !term.type().range().entails(target.range()))
            throw error(name, "E_VERIFY_UNPROVEN: refinement cast may fail");
        var range = term.type().range().onNormalResultWithin(target.range());
        var checked = new Ast.RuntimeCallExpr(Ast.VerifiedI64.CHECK_REFINEMENT, List.of(
                term.expression(), new Ast.LiteralExpr(target.range().minimum()),
                new Ast.LiteralExpr(target.range().maximum())));
        return new QuantityTerm(checked, new RefinedQuantity(target.unit(), range, target.i32()),
                term.depth() + 1, term.upperBounds());
    }

    private QuantityTerm parseVerifiedExpression(int depth) {
        var term = parseQuantitySum(depth);
        while (match(AS)) {
            if (check(QUESTION)) throw error(peek(), "E_REFINEMENT_CAST: optional refinement casts are unsupported");
            term = checkedVerifiedCast(term, consume(IDENT, "expected verified scalar type after 'as'"), true);
        }
        return term;
    }

    private QuantityTerm parseQuantitySum(int depth) {
        var left = parseQuantityProduct(depth);
        while (match(PLUS, MINUS)) {
            Token op = previous();
            var right = parseQuantityProduct(depth);
            left.unit().requireCompatible(right.unit());
            left = quantityBinary(op.type() == PLUS ? Ast.VerifiedI64.ADD : Ast.VerifiedI64.SUBTRACT,
                    left, right, left.unit());
        }
        return left;
    }

    private QuantityTerm parseQuantityProduct(int depth) {
        var left = parseQuantityAtom(depth);
        while (match(STAR, SLASH)) {
            Token op = previous();
            var right = parseQuantityAtom(depth);
            boolean divide = op.type() == SLASH;
            // Quantities with units keep their own division; plain integers of any width do not.
            if (divide && left.unit().equals(VerifiedQuantityUnit.SCALAR)
                    && right.unit().equals(VerifiedQuantityUnit.SCALAR)) {
                throw error(op, "E_INT_DIVISION: '/' on two integers gives a double, which this profile does "
                        + "not have; whole-number division is Integer.div_trunc(a, b)");
            }
            left = quantityBinary(divide ? Ast.VerifiedI64.DIVIDE : Ast.VerifiedI64.MULTIPLY,
                    left, right, left.unit().combine(right.unit(), divide));
        }
        return left;
    }

    private QuantityTerm quantityBinary(String operator, QuantityTerm left,
                                        QuantityTerm right, VerifiedQuantityUnit unit) {
        int depth = Math.max(left.depth(), right.depth()) + 1;
        if (depth > MAX_UNARY_NESTING) throw error(peek(), "E_UNIT_LIMIT: quantity expression is too deep");
        var leftRange = left.type().range();
        var rightRange = right.type().range();
        if (strictVerifiedI64) {
            String proofOp = switch (operator) {
                case Ast.VerifiedI64.ADD -> "+";
                case Ast.VerifiedI64.SUBTRACT -> "-";
                case Ast.VerifiedI64.MULTIPLY -> "*";
                case Ast.VerifiedI64.DIVIDE -> "/";
                default -> throw error(peek(), "E_VERIFY_UNSUPPORTED: unknown strict arithmetic");
            };
            if (!leftRange.provesArithmetic(proofOp, rightRange))
                throw error(peek(), "E_VERIFY_UNPROVEN: signed arithmetic may overflow or divide by zero");
        }
        boolean i32 = left.type().i32() || right.type().i32();
        if (i32 && (!leftRange.entails(SIGNED_I32) || !rightRange.entails(SIGNED_I32))) {
            throw error(peek(), "E_I32_RANGE: checked i32 arithmetic requires both operands to fit i32");
        }
        var range = switch (operator) {
            case Ast.VerifiedI64.ADD -> leftRange.plusOnNormalResult(rightRange);
            case Ast.VerifiedI64.SUBTRACT -> leftRange.minusOnNormalResult(rightRange);
            case Ast.VerifiedI64.MULTIPLY -> leftRange.timesOnNormalResult(rightRange);
            case Ast.VerifiedI64.DIVIDE -> leftRange.divideOnNormalResult(rightRange);
            default -> throw new AssertionError("unexpected verified operator");
        };
        boolean boundedByLeft = switch (operator) {
            case Ast.VerifiedI64.ADD -> rightRange.nonpositive();
            case Ast.VerifiedI64.SUBTRACT -> rightRange.nonnegative();
            case Ast.VerifiedI64.DIVIDE -> leftRange.nonnegative() && rightRange.positive()
                    && right.unit().equals(VerifiedQuantityUnit.SCALAR);
            default -> false;
        };
        Ast.Expr value = new Ast.BinaryExpr(operator, left.expression(), right.expression());
        if (i32) {
            if (++depth > MAX_UNARY_NESTING) throw error(peek(), "E_UNIT_LIMIT: quantity expression is too deep");
            value = new Ast.UnaryExpr(Ast.VerifiedI64.CHECK_I32, value);
            range = range.onNormalResultWithin(SIGNED_I32);
        }
        return new QuantityTerm(value, new RefinedQuantity(unit, range, i32),
                depth, boundedByLeft ? left.upperBounds() : Set.of());
    }

    private QuantityTerm parseQuantityAtom(int depth) {
        var term = parseQuantityAtomBase(depth);
        while ((check(DOT) || check(DOUBLE_COLON)) && checkNext(LT)) {
            boolean unitOnly = advance().type() == DOT;
            consume(LT, "expected '<' after verified postfix");
            Token name = consume(IDENT, "expected verified postfix target");
            consume(GT, "expected '>' after verified postfix");
            term = unitOnly ? attachVerifiedUnit(term, name) : checkedVerifiedCast(term, name, true);
        }
        if (check(DOT) && checkNext(IDENT) && term.expression() instanceof Ast.LiteralExpr
                && !term.unit().equals(VerifiedQuantityUnit.SCALAR)) {
            advance();
            consumeContextualIdentifier("to_unit", "expected '.to_unit' after quantity literal");
            consume(LT, "expected '<' before conversion target");
            var target = readQuantityUnit();
            consume(GT, "expected '>' after conversion target");
            consume(LPAREN, "expected '(' after conversion type");
            consume(RPAREN, "expected ')' after conversion call");
            long value = term.unit().convertExact(term.type().range().minimum(), target);
            term = new QuantityTerm(new Ast.LiteralExpr(value),
                    new RefinedQuantity(target, Interval.exactly(value), term.type().i32()), term.depth());
        }
        return term;
    }

    private QuantityTerm parseQuantityAtomBase(int depth) {
        if (depth > MAX_UNARY_NESTING) throw error(peek(), "E_UNIT_LIMIT: quantity expression is too deep");
        if (match(LT)) {
            Token target = consume(IDENT, "expected prefix cast target");
            consume(GT, "expected '>' after prefix cast");
            return checkedVerifiedCast(parseQuantityAtom(depth + 1), target, false);
        }
        if (match(LPAREN)) {
            var term = parseVerifiedExpression(depth + 1);
            consume(RPAREN, "expected ')' after quantity expression");
            return term;
        }
        if (match(PLUS)) return parseQuantityAtom(depth + 1);
        if (match(MINUS)) {
            if (check(INT) && !peek().lexeme().endsWith("_") && !peek().lexeme().contains("__")
                    && peek().lexeme().replace("_", "").matches("0*9223372036854775808")) {
                return readQuantityLiteral(advance(), Long.MIN_VALUE);
            }
            var term = parseQuantityAtom(depth + 1);
            return quantityBinary(Ast.VerifiedI64.SUBTRACT,
                    new QuantityTerm(new Ast.LiteralExpr(0L), new RefinedQuantity(term.unit(), Interval.exactly(0)), 0), term, term.unit());
        }
        if (check(IDENT) && peek().lexeme().equals("Integer") && checkNext(DOT)) return quantityDivTrunc(depth);
        if (verifiedCallable && check(IDENT)) return verifiedReference(depth);
        Token number = consume(INT, "E_UNIT_EXPRESSION: expected an integer quantity expression");
        return readQuantityLiteral(number, parseSignedI64(number));
    }

    /** {@code Integer.div_trunc(a, b)} on two plain ints: whole-number division under the same proofs. */
    private QuantityTerm quantityDivTrunc(int depth) {
        Token site = advance();
        advance();
        consumeContextualIdentifier("div_trunc", "E_VERIFY_UNSUPPORTED: expected Integer.div_trunc");
        consume(LPAREN, "expected '(' after Integer.div_trunc");
        var left = parseVerifiedExpression(depth + 1);
        consume(COMMA, "expected ',' between Integer.div_trunc operands");
        var right = parseVerifiedExpression(depth + 1);
        consume(RPAREN, "expected ')' after Integer.div_trunc operands");
        if (left.type().i32() || right.type().i32() || !left.unit().equals(VerifiedQuantityUnit.SCALAR)
                || !right.unit().equals(VerifiedQuantityUnit.SCALAR)) {
            throw error(site, "E_VERIFY_UNSUPPORTED: Integer.div_trunc requires two plain int operands");
        }
        return quantityBinary(Ast.VerifiedI64.DIVIDE, left, right, left.unit());
    }

    private QuantityTerm readQuantityLiteral(Token number, long value) {
        var unit = VerifiedQuantityUnit.SCALAR;
        if (check(LT) && adjacent(number, peek())) {
            advance();
            unit = readQuantityUnit();
            consume(GT, "expected '>' after unit");
            if (check(DOT) && !checkNext(LT)) {
                advance();
                consumeContextualIdentifier("to_unit", "expected '.to_unit' after quantity literal");
                consume(LT, "expected '<' before conversion target");
                var target = readQuantityUnit();
                consume(GT, "expected '>' after conversion target");
                consume(LPAREN, "expected '(' after conversion type");
                consume(RPAREN, "expected ')' after conversion call");
                value = unit.convertExact(value, target);
                unit = target;
            }
        }
        return new QuantityTerm(new Ast.LiteralExpr(value), new RefinedQuantity(unit, Interval.exactly(value)), 0);
    }

    private Ast.Expr parsePrimary() {
        if (isContextualIdentifier("InvertedArray") && checkNext(LT)) {
            // InvertedArray<T>.with_capacity(n): a new array with room for n rows.
            Ast.TypeRef type = parseTypeRef();
            consume(DOT, "expected '.with_capacity(n)' after InvertedArray<T>");
            consumeContextualIdentifier("with_capacity", "expected 'with_capacity(n)' after InvertedArray<T>");
            consume(LPAREN, "expected '(' after with_capacity");
            Ast.Expr capacity = parseExpression();
            consume(RPAREN, "expected ')' after the capacity");
            return new Ast.CallExpr(new Ast.MemberExpr(new Ast.NewExpr(type, List.of()),
                    dev.oreslang.types.TypeChecker.WITH_CAPACITY), List.of(capacity));
        }
        if (startsStdComp(LPAREN)) return parseComprehensionExpr();
        Ast.TypeRef leadingResult = tryLeadingLambdaResult();
        if (leadingResult != null) return parsePipeLambda(false, false, leadingResult);
        if (check(LT) && !checkAdjacentPair(LT)) {
            // A parenthesized operand is not a leading lambda result clause.
            // Keep the complete operand in a distinct cast node.
            advance();
            Ast.TypeRef target = parseTypeRef();
            consume(GT, "expected '>' after conversion target");
            consume(LPAREN, "prefix conversion requires a parenthesized operand");
            Ast.Expr operand = parseExpression();
            consume(RPAREN, "expected ')' after conversion operand");
            return new Ast.CastExpr(operand, target, Ast.CastMode.STATIC_CALLABLE);
        }
        // Expression-start only: infix Entry/arm arrows are not lambda heads.
        if (check(ARROW)) return parseZeroArityArrow(false);
        if (check(LBRACE) && checkNext(ARROW)) {
            return new Ast.LambdaExpr(List.of(), null, parseBlock(true), false);
        }
        if (canonicalAttoSource && check(DOT) && checkNext(LPAREN)
                && adjacent(tokens.get(current), tokens.get(current + 1))) {
            advance();
            return parseDottedTuple();
        }
        // Canonical channel factories: Channel<T>.bounded(n) / Channel<T>.unbounded().
        if (check(IDENT) && peek().lexeme().equals("Channel") && checkNext(LT)) {
            int start = current;
            try {
                Ast.TypeRef channelType = parseTypeRef();
                if (match(DOT) && check(IDENT)
                        && (peek().lexeme().equals("bounded") || peek().lexeme().equals("unbounded"))
                        && checkNext(LPAREN)) {
                    boolean bounded = advance().lexeme().equals("bounded");
                    consume(LPAREN, "expected '(' after channel factory");
                    Ast.Expr capacity = bounded
                            ? parseExpression()
                            : new Ast.LiteralExpr((long) Integer.MAX_VALUE);
                    consume(RPAREN, bounded
                            ? "Channel<T>.bounded(capacity) takes one argument"
                            : "Channel<T>.unbounded() takes no arguments");
                    return new Ast.NewExpr(channelType, List.of(capacity));
                }
            } catch (IllegalArgumentException ignored) {
                // Not a channel factory; reparse as an ordinary expression.
            }
            current = start;
        }
        if (check(LOOP) && checkNext(LPAREN) && current + 2 < tokens.size()
                && tokens.get(current + 2).type() == VAL) return parseClosedRecur();
        // Canonical expression-position braces are a Record constructor,
        // never a statement block or a dynamic Map fallback.
        if (check(DOT) && checkNext(LBRACE)
                && adjacent(tokens.get(current), tokens.get(current + 1))) {
            advance();
            return parseAnonymousRecord(true);
        }
        // Ordinary source execution uses the compatibility parser, not strict
        // admission. Admit only unmistakable named brace expressions there;
        // leave unclassified braces and statement blocks on their old path.
        if (check(LBRACE) && (canonicalAttoSource || startsNamedBraceRecord()))
            return parseAnonymousRecord(false);
        // Closed single-break value expression, not a general loop CFG.
        // Preserve contextual loop(...) callable references and ordinary
        // statement loops; only expression-position loop followed by {
        // select this narrow scalar profile.
        if (check(LOOP) && checkNext(LBRACE)) {
            Token site = advance();
            consume(LBRACE, "expected '{' after value loop");
            consume(BREAK, "value loop requires exactly one valued break");
            if (check(SEMICOLON) || check(RBRACE)) {
                throw error(peek(), "E_BREAK_VALUE: value loop requires a break operand");
            }
            Ast.Expr value = parseExpression();
            if (!(value instanceof Ast.LiteralExpr || value instanceof Ast.UnaryExpr
                    || value instanceof Ast.BinaryExpr || value instanceof Ast.ConditionalExpr)) {
                throw error(site, "value-loop operand requires typed CFG lowering");
            }
            consume(SEMICOLON, "expected ';' after value break");
            consume(RBRACE, "expected '}' after single value break");
            if (check(LPAREN)) throw error(peek(), "calling a computed value loop");
            return value;
        }
        if (match(MATCH)) return parseValueMatch();
        if (match(TRY)) return parseTryValue();
        // Value-position if has no legacy statement ambiguity. Use the same
        // conditional-expression AST in numeric runtime and strict source lanes.
        if (match(IF, IFNOT, UNLESS)) return parseValueIf(previous().type());
        // Restricted scalar value switch shares checked lexical value joins.
        if (match(SWITCH)) return parseValueMatch(null, true);
        if (match(INT)) {
            Token number = previous();
            long value = parseSignedI64(number);
            // Duration literal `100ms` / `2s` / `1min`: integer milliseconds.
            if (check(IDENT) && adjacent(number, peek())) {
                String unit = peek().lexeme();
                long scale = switch (unit) { case "ms" -> 1L; case "s" -> 1000L; case "min" -> 60_000L; default -> 0L; };
                if (scale != 0) {
                    advance();
                    try {
                        return new Ast.LiteralExpr(Math.multiplyExact(value, scale));
                    } catch (ArithmeticException overflow) {
                        throw error(previous(), "duration literal overflows signed 64-bit milliseconds");
                    }
                }
            }
            return new Ast.LiteralExpr(value);
        }
        if (match(FLOAT)) return new Ast.LiteralExpr(Double.parseDouble(previous().lexeme().replace("_", "")));
        if (match(IMAG)) {
            String raw = previous().lexeme().substring(0, previous().lexeme().length() - 1).replace("_", "");
            return new Ast.LiteralExpr(new Ast.Imaginary(Double.parseDouble(raw)));
        }
        if (match(STRING)) return new Ast.LiteralExpr(previous().lexeme());
        if (match(TEMPLATE_LITERAL)) {
            if (strictStaticTemplateKeys) throw error(previous(),
                    "ATTO_STRICT_TEMPLATE_UNSUPPORTED: only static Record template labels are supported");
            String receiver = receiverName;
            return TemplateLiterals.lower(previous().lexeme(),
                    source -> parseInterpolatedExpression(source, receiver, modulePaths, moduleEnums));
        }
        if (match(SYMBOL_LITERAL)) return new Ast.LiteralExpr(dev.oreslang.runtime.OresSymbol.process(previous().lexeme()));
        if (match(TRUE)) return new Ast.LiteralExpr(Boolean.TRUE);
        if (match(FALSE)) return new Ast.LiteralExpr(Boolean.FALSE);
        if (match(NULL)) throw error(previous(), "standalone null values are forbidden; use Option<T>");
        if (!listPatternAliases.isEmpty() && check(IDENT) && listPatternAliases.containsKey(peek().lexeme())) {
            return listPatternAliases.get(advance().lexeme());
        }
        if (handleStateAlias != null && check(IDENT) && peek().lexeme().equals(handleStateAlias)) {
            advance();
            return new Ast.NameExpr("self");
        }
        if (insideStateContainer() && isContextualIdentifier("handle_state") && checkNext(LPAREN)) {
            return (Ast.Expr) parseHandleState(false);
        }
        if (match(SELF)) return new Ast.NameExpr("self");
        // 'actor' remains reserved, but in expression position it names the
        // actor-local runtime namespace (actor.gc and future local primitives).
        if (match(ACTOR)) return new Ast.NameExpr("actor");
        // loop/block are contextual statement keywords: parseStatement only
        // consumes them when followed by '{'. In every expression position they
        // remain valid references to same-named callables, including first-class
        // function values (not only direct calls).
        if (isContextualStatementCallableName(peek().type())) {
            return new Ast.NameExpr(advance().lexeme());
        }
        if (isReservedCallableName(peek().type())
                && reservedCallableNameFollowedByInvocation(current)) {
            return new Ast.NameExpr(advance().lexeme());
        }
        if (isContextualIdentifier("infer")
                && (checkNext(STRUCT)
                    || (checkNext(IDENT) && current + 1 < tokens.size()
                        && tokens.get(current + 1).lexeme().equals("record")))) {
            advance(); // contextual infer
            if (match(STRUCT)) {
                return parseObjectLiteral(Ast.ObjectKind.INFERRED_STRUCT, List.of());
            }
            consumeContextualIdentifier("record", "expected 'record' after infer");
            return parseObjectLiteral(Ast.ObjectKind.INFERRED_RECORD, List.of());
        }
        if (isContextualIdentifier("record") && checkNext(LBRACE)) {
            advance(); // contextual record
            return parseObjectLiteral(Ast.ObjectKind.RECORD, List.of());
        }
        if (isContextualIdentifier("tuple") && checkNext(LPAREN)) {
            advance();
            consume(LPAREN, "expected '(' after tuple");
            List<Ast.Expr> items = parseArgumentsUntil(RPAREN);
            consume(RPAREN, "expected ')' after explicit tuple");
            return new Ast.TupleExpr(items);
        }
        if (match(IDENT, SHARED, UNTRUSTED)) {
            return new Ast.NameExpr(previous().lexeme());
        }
        if (match(SPAWN)) {
            Ast.TypeRef type = parseTypeRef();
            consume(LPAREN, "expected '(' after actor type");
            List<Ast.Expr> args = parseArgumentsUntil(RPAREN);
            consume(RPAREN, "expected ')' after actor spawn arguments");
            if (isContextualIdentifier("with") && !checkNext(LBRACE)) {
                throw error(peek(), "E_SPAWN_OPTIONS_UNSUPPORTED: typed scheduling policy requires runtime admission");
            }
            List<Ast.Expr> operands = new ArrayList<>();
            operands.add(new Ast.NewExpr(type, args));
            Set<String> selected = new java.util.HashSet<>();
            Ast.LiteralExpr capacity = null;
            if (isContextualIdentifier("under")) {
                advance();
                selectWorkers(selected);
            }
            if (isContextualIdentifier("with") && checkNext(LBRACE)) {
                Token site = peek();
                var options = parseGroupedSpawnOptions(selected);
                List<Ast.ObjectField> fields = new ArrayList<>();
                for (var group : options.groups()) {
                    for (var entry : group.entries()) {
                        if (entry instanceof GroupedSpawnOptions.InitEntry<Ast.Expr> init) {
                            fields.add(new Ast.ObjectField(init.field(), init.expression(), false));
                            continue;
                        }
                        if (!(entry instanceof GroupedSpawnOptions.ResourceEntry<Ast.Expr> resource)
                                || resource.key() != GroupedSpawnOptions.ResourceKey.MAILBOX_CAPACITY)
                            throw error(site, "E_SPAWN_OPTIONS_UNSUPPORTED: unsupported schedule or resource request");
                        if (!(resource.expression() instanceof Ast.LiteralExpr literal)
                                || !(literal.value() instanceof Long n) || n < 1 || n > Integer.MAX_VALUE)
                            throw error(site, "E_SPAWN_OPTION_LIMIT: mailbox_capacity must be a positive int literal");
                        capacity = literal;
                    }
                }
                if (!fields.isEmpty()) {
                    if (!args.isEmpty()) throw error(site, "E_INIT_SCHEMA: positional and named startup data");
                    operands.add(new Ast.ObjectExpr(fields, Ast.ObjectKind.RECORD, List.of()));
                }
            }
            if (isContextualIdentifier("under") || isContextualIdentifier("with"))
                throw error(peek(), "E_SPAWN_OPTION_DUPLICATE: unexpected second spawn policy");
            if (!selected.isEmpty()) operands.add(new Ast.LiteralExpr("workers"));
            if (capacity != null) {
                if (selected.isEmpty())
                    throw error(previous(), "E_SUPERVISOR_REQUIRED: mailbox admission requires an explicit supervisor");
                operands.add(capacity);
            }
            return new Ast.RuntimeCallExpr("spawn", List.copyOf(operands));
        }
        if (match(NEW)) {
            Ast.TypeRef type = parseTypeRef();
            consume(LPAREN, "expected '(' after new type");
            List<Ast.Expr> args = parseCallArgumentsUntil(RPAREN);
            consume(RPAREN, "expected ')' after constructor arguments");
            if (type.name().equals("Proxy")) {
                // Compile-time-only, exact single-construction v1. In particular,
                // no runtime reflection, arbitrary expression inference, actor
                // reference transport or unqualified fallback is permitted.
                if (!type.arguments().isEmpty() || type.inferArguments()
                        || (args.size() != 1 && args.size() != 2)
                        || !(args.getFirst() instanceof Ast.NewExpr wrapped)
                        || !wrapped.type().arguments().isEmpty()
                        || wrapped.type().inferArguments()
                        || !wrapped.type().name().matches("[A-Za-z_][A-Za-z_0-9]*")) {
                    throw error(previous(), "AOT_PROXY_UNSUPPORTED: expected "
                            + "new Proxy(new LocalClass(...)) or "
                            + "new Proxy(new LocalClass(...), new LocalHooks(...)); "
                            + "runtime target inference is forbidden");
                }
                if (args.size() == 1) {
                    staticProxyTargets.add(wrapped.type().name());
                    return new Ast.NewExpr(
                            Ast.TypeRef.simple(wrapped.type().name() + "Proxy"),
                            List.of(wrapped));
                }
                if (!(args.get(1) instanceof Ast.NewExpr interceptor)
                        || !interceptor.type().arguments().isEmpty()
                        || interceptor.type().inferArguments()
                        || !interceptor.type().name().matches("[A-Za-z_][A-Za-z_0-9]*")) {
                    throw error(previous(), "AOT_PROXY_UNSUPPORTED: interceptors require "
                            + "a statically known new LocalHooks(...) constructor");
                }
                StaticProxySynthesis.InterceptorRequest request =
                        new StaticProxySynthesis.InterceptorRequest(
                                wrapped.type().name(), interceptor.type().name());
                if (!staticProxyInterceptors.contains(request)) {
                    staticProxyInterceptors.add(request);
                }
                return new Ast.NewExpr(
                        Ast.TypeRef.simple(request.generatedName()),
                        List.of(wrapped, interceptor));
            }
            if (PRELUDE_PRODUCTS.containsKey(type.name())) usedPreludeProducts.add(type.name());
            if (nominalStructs().contains(type.name())
                    || rootAggregateShapes.containsKey(type.name()) && rootAggregateShapes.get(type.name()).struct()) {
                throw error(previous(), "E_STRUCT: " + type.name() + " is a struct; build it with "
                        + type.name() + "{field: value}");
            }
            return new Ast.NewExpr(type, args);
        }
        if (match(OBJ)) {
            throw error(previous(),
                    "obj{...} has been removed; use infer struct{...} for a closed inferred struct "
                            + "or struct{field: Type,...}{...} for an explicit closed struct");
        }
        if (match(STRUCT)) {
            if (matchContextualKeyword("infer") || match(INFER)) {
                throw error(previous(), "inferred structs use 'infer struct{...}'");
            }
            if (check(LBRACE)) {
                // Preserve the explicit two-brace shape/initializer spelling.
                // In canonical source a single brace group constructs a closed
                // inferred struct, never a Record and never a statement block.
                if (canonicalAttoSource && !hasFollowingStructInitializer()) {
                    return parseObjectLiteral(Ast.ObjectKind.INFERRED_STRUCT, List.of());
                }
                return parseExplicitStructLiteral();
            }
            throw error(peek(), "struct expression requires 'infer struct{...}' or 'struct{field: Type,...}{...}'");
        }
        if (match(ARR)) {
            consume(LBRACKET, "expected '[' after arr");
            List<Ast.Expr> items = parseElements();
            consume(RBRACKET, "expected ']' after arr literal");
            // arr[...] is an explicit array constructor, unlike bare [...].
            // Do not permit contextual coercion to a finite Tuple type.
            return new Ast.ListExpr(items, true);
        }
        if (match(NLEX)) {
            if (check(PIPE)) return parsePipeLambda(true);
            if (check(FNC) && checkNext(LPAREN)) {
                advance(); // anonymous fnc expression shares the lambda AST
                return parseLambda(true, true);
            }
            if (check(LPAREN) && looksLikeLambda()) return parseLambda(true);
            throw error(previous(), "'nlex' in expression position must prefix a lambda");
        }
        if (check(FNC) && checkNext(LPAREN)) {
            advance(); // explicit anonymous fnc expression, not a declaration
            return parseLambda(false, true);
        }
        if (check(SUSPENDS) && checkNext(PIPE)) {
            // `susp |x| -> e` keeps its marker, so the checker can reject it in
            // every slot that excludes suspension (atto-spec EFFECT-001..005). The
            // bounded fused stream lowerer also reads this source provenance.
            advance();
            Ast.LambdaExpr plain = parsePipeLambda(false);
            return new Ast.LambdaExpr(plain.parameters(), plain.expressionBody(), plain.blockBody(),
                    plain.nonLexical(), plain.declaredReturnType(), true);
        }
        if (check(PIPE)) return parsePipeLambda(false);
        if (check(LPAREN) && looksLikeLambda()) return parseLambda(false);
        if (match(LPAREN)) {
            if (match(RPAREN)) return new Ast.TupleExpr(List.of()); // `()` is the empty tuple
            if (canonicalAttoSource) {
                if (check(COLON) && checkNext(RPAREN)) {
                    advance(); advance();
                    return new Ast.ObjectExpr(List.of(), Ast.ObjectKind.RECORD, List.of());
                }
                if (checkAdjacentPair(PIPE) && current + 2 < tokens.size()
                        && tokens.get(current + 2).type() == RPAREN) {
                    advance(); advance(); advance();
                    return new Ast.TupleExpr(List.of());
                }
                if (check(COLON) && checkNext(COMMA)) {
                    advance(); advance();
                    if (check(RPAREN)) throw error(peek(), "E_RECORD_FIELD: expected item after Record marker");
                    return parseParenthesizedRecord(true);
                }
                if (startsParenthesizedRecordItem() || (startsInlinePairRecordItem() && pairPrefixHasNamedRecordItem())) return parseParenthesizedRecord(false);
            }
            Ast.Expr first = parseBareInvocationRoot(true);
            if (match(COMMA)) {
                List<Ast.Expr> items = new ArrayList<>();
                items.add(first);
                if (canonicalAttoSource) {
                    while (!check(RPAREN)) {
                        if (startsParenthesizedRecordItem())
                            throw error(peek(), "E_LITERAL_KIND: mixed Record and Tuple items");
                        items.add(parseExpression());
                        if (items.size() > 4096)
                            throw error(peek(), "E_SOURCE_LIMIT: tuple exceeds 4096 items");
                        if (!match(COMMA)) break;
                    }
                } else {
                    // `(x,)` is the one-element tuple; one trailing comma is legal.
                    while (!check(RPAREN)) {
                        items.add(parseExpression());
                        if (!match(COMMA)) break;
                    }
                }
                consume(RPAREN, "expected ')' after tuple");
                return new Ast.TupleExpr(items);
            }
            consume(RPAREN, "expected ')' after expression");
            return first;
        }
        if (match(LBRACKET)) {
            List<Ast.Expr> items = parseElements();
            if (check(FOR)) {
                if (items.size() > 1)
                    throw error(peek(), "E_LIST_COMPREHENSION_MIXED: unexpected 'for' after list entries");
                throw error(peek(), "E_LIST_PROJECTION_FIRST: 'for' cannot follow a list element");
            }
            consume(RBRACKET, "expected ']'");
            return new Ast.ListExpr(items);
        }
        throw error(peek(), "expected expression");
    }

    /**
     * This guard never accepts map literals. It prevents a computed key on the
     * left of '=>' from being misdiagnosed as a unary/grouped expression.
     * Track nested delimiters so an inner expression's tokens cannot turn a
     * plain ~(expression) into a map literal.
     */
    private boolean tildeHasTopLevelMapSeparator() {
        if (!check(LPAREN)) return false;
        int parens = 0;
        int brackets = 0;
        int braces = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN) parens++;
            else if (type == RPAREN) {
                parens--;
                if (parens == 0) return false;
            } else if (type == LBRACKET) brackets++;
            else if (type == RBRACKET) brackets--;
            else if (type == LBRACE) braces++;
            else if (type == RBRACE) braces--;
            else if (type == FAT_ARROW && parens == 1 && brackets == 0 && braces == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * First runnable slice of the tilde aggregate contract. Reuse the
     * compiler's existing closed readonly record AST; do not create a
     * Java Map, dynamic object shape or unchecked runtime conversion.
     * Map literals have a separate typed guest runtime promotion gate.
     */
    /**
     * All entries are owned by one Map literal. The parser never inserts into
     * storage; type/ownership preflight and atomic commit occur before a guest
     * Map value becomes visible. Mixed record ':' syntax is not accepted.
     * The '=>' token is consumed outside parseExpression's pipeline grammar.
     */
    // Only the unqualified, non-shadowed inline factory spelling is admitted
    // here. Standalone Pair/Entry values and arbitrary constructor aliases
    // require the resolved-symbol typed aggregate implementation.
    private boolean inlineProductFactory(String name) {
        return !shadowedOfTypes.contains(name) && current + 3 < tokens.size()
                && check(IDENT) && peek().lexeme().equals(name)
                && tokens.get(current + 1).type() == DOT
                && tokens.get(current + 2).lexeme().equals("of")
                && tokens.get(current + 3).type() == LPAREN;
    }

    // The atomic token must not be classified as named arguments or Record fields.
    private boolean inlinePairLiteral() {
        return (check(IDENT) || check(STRING)) && checkNext(COLON_ASSIGN);
    }

    private Token readInlinePairLiteralKey() {
        Token key = advance();
        consume(COLON_ASSIGN, "expected ':=' after literal Pair key");
        return key;
    }

    private String readInlinePairString() {
        Token key = consume(STRING, "Pair.of requires a string literal key in this bounded factory profile");
        return key.lexeme();
    }

    private String readInlineRecordPairName() {
        return checkedInlineRecordPairName(readInlinePairString());
    }

    private String checkedInlineRecordPairName(String name) {
        // Use the same lexer as parameter declarations, and require exact
        // spelling, not merely one token after trivia/comment removal.
        List<Token> parts;
        try {
            parts = new Lexer(name).scan();
        } catch (IllegalArgumentException invalid) {
            throw error(previous(), "E_RECORD_LABEL: Record.of Pair key must be a valid static parameter identifier");
        }
        if (parts.size() != 2 || parts.getFirst().type() != IDENT
                || !parts.getFirst().lexeme().equals(name)
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw error(previous(), "E_RECORD_LABEL: Record.of Pair key must be a valid static parameter identifier");
        }
        return name;
    }

    private void openInlineProductFactory() {
        advance(); advance(); advance();
        consume(LPAREN, "expected '(' after inline product factory");
    }

    private Ast.MapLiteralExpr parseMapOfEntries(Ast.TypeRef mapType, boolean entryOnly) {
        List<Ast.MapLiteralEntry> entries = new ArrayList<>();
        Boolean alternatingMapForm = null;
        java.util.Map<String, Integer> constantStringKeyKinds = new java.util.HashMap<>();
        do {
            if (check(ELLIPSIS)) {
                throw error(peek(), "map spreads require explicit source-ownership "
                        + "and transactional batch proofs");
            }
            Ast.Expr key;
            Ast.Expr value;
            int itemKind = 0; // legacy arrow entry
            if (inlinePairLiteral()) {
                if (entryOnly) throw error(peek(), "Map.of_entries accepts Entry items only, not Pair");
                itemKind = 1;
                key = new Ast.LiteralExpr(readInlinePairLiteralKey().lexeme());
                if (inlinePairLiteral()) throw pairChain();
                value = parseExpression();
            } else if (inlineProductFactory("Pair") || inlineProductFactory("Entry")) {
                boolean pair = inlineProductFactory("Pair");
                if (entryOnly && pair)
                    throw error(peek(), "Map.of_entries accepts Entry items only, not Pair");
                itemKind = pair ? 1 : 2;
                openInlineProductFactory();
                // Dynamic Pair keys are admitted only with an explicit,
                // concrete string Map witness. The existing Map type gate
                // independently checks the key expression against that witness.
                // Contextual/union witnesses still use the literal-only path
                // until nominal Pair provenance survives into typed HIR.
                boolean explicitStringKey = mapType != null
                        && mapType.arguments().size() == 2
                        && java.util.Set.of("string", "String").contains(mapType.arguments().getFirst().name())
                        && mapType.arguments().getFirst().arguments().isEmpty()
                        && !mapType.arguments().getFirst().inferArguments();
                if (pair && !explicitStringKey) {
                    if (!check(STRING)) throw error(peek(), "Pair.of requires a string key");
                    key = parsePrimary();
                    if (!(key instanceof Ast.LiteralExpr))
                        throw error(previous(), "Pair.of requires a pure string literal key");
                } else {
                    key = parseExpression();
                    if (pair && key instanceof Ast.LiteralExpr literal
                            && !(literal.value() instanceof String))
                        throw error(previous(), "Pair.of requires a string key");
                }
                consume(COMMA, "product factory requires key and value");
                value = parseExpression();
                consume(RPAREN, "product factory requires exactly two arguments");
            } else {
                key = parseExpression();
                // `Map.of(k1, v1, k2, v2)` alternates keys and values; `k => v` pairs
                // them explicitly. One call uses one form.
                boolean alternatingEntry = !entryOnly && !check(FAT_ARROW) && check(COMMA);
                if (alternatingMapForm != null && alternatingMapForm != alternatingEntry) {
                    throw error(peek(), "Map.of cannot mix 'k => v' entries with alternating key, value arguments");
                }
                alternatingMapForm = alternatingEntry;
                if (alternatingEntry) consume(COMMA, "Map.of alternating form needs a value after each key");
                else consume(FAT_ARROW, "map literals require '=>' between key and value");
                value = parseExpression();
            }
            // Reject mixed-kind constant duplicates in the new factory syntax.
            // Preserve legacy homogeneous arrow duplicate detection at runtime.
            if (key instanceof Ast.LiteralExpr literal && literal.value() instanceof String stringKey) {
                Integer previousKind = constantStringKeyKinds.putIfAbsent(stringKey, itemKind);
                if (previousKind != null && (previousKind != 0 || itemKind != 0)) {
                    throw error(previous(), "duplicate constant key in Map.of");
                }
            }
            entries.add(new Ast.MapLiteralEntry(key, value));
            if (entries.size() > 4096) {
                throw error(peek(), "map literal exceeds 4096 entries");
            }
            if (!match(COMMA)) break;
        } while (!check(RPAREN));
        consume(RPAREN, "expected ')' to close map literal");
        return new Ast.MapLiteralExpr(mapType, entries);
    }

    private Ast.ObjectExpr parseRecordOfLiteral() {
        consume(LPAREN, "expected '(' after Record.of");
        List<Ast.ObjectField> fields = new ArrayList<>();
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        Boolean pairStyle = null;
        while (!check(RPAREN)) {
            if (match(ELLIPSIS)) {
                // The existing type/ownership checker rejects spreads until
                // their lifetime and partial-move proof is implemented.
                fields.add(Ast.ObjectField.spreading(parseExpression()));
            } else {
                // An immediate := item is Pair syntax, not a named call argument.
                // Reuse the canonical lexer token and the same key proof as Pair.of.
                boolean literalPair = inlinePairLiteral();
                boolean pair = literalPair || inlineProductFactory("Pair");
                if (pairStyle != null && pairStyle != pair)
                    throw error(peek(), "Record.of cannot mix named fields and Pair items in this profile");
                pairStyle = pair;
                String name;
                if (literalPair) {
                    Token key = advance();
                    consume(COLON_ASSIGN, "expected ':=' after inline Pair key");
                    name = checkedInlineRecordPairName(key.lexeme());
                    if (inlinePairLiteral()) throw pairChain();
                } else if (pair) {
                    openInlineProductFactory();
                    name = readInlineRecordPairName();
                    consume(COMMA, "Pair.of requires exactly two arguments");
                } else {
                    Token fieldToken = peek();
                    name = consumeStaticObjectKeyName("expected static Record.of field name");
                    // Canonical Record fields use the ordinary identifier domain,
                    // unlike generic object/Map keys. Keep legacy parsing intact.
                    if (canonicalAttoSource) {
                        if (fieldToken.type() == STRING) name = checkedQuotedRecordLabel(fieldToken);
                        else if (fieldToken.type() != IDENT)
                            throw error(fieldToken, "E_RECORD_LABEL: expected ordinary identifier");
                    }
                    if (check(FAT_ARROW)) {
                        throw error(peek(), "mixed record and map entries are forbidden: Record.of does not accept Entry arrows");
                    }
                    // Retain existing colon spelling for compatibility.
                    if (match(EQUAL)) {
                        if (fieldToken.type() != IDENT)
                            throw error(fieldToken, "Record.of equals field must be a parameter identifier");
                    } else consume(COLON, "Record.of requires '=' or legacy ':' after a field name");
                }
                if (!names.add(name)) {
                    throw error(previous(), "duplicate named field in Record.of: '" + name + "'");
                }
                Ast.Expr value = canonicalAttoSource ? parseRecordFieldValue() : parseExpression();
                if (literalPair && check(COLON_ASSIGN)) throw pairChain();
                if (pair && !literalPair) consume(RPAREN, "Pair.of requires exactly two arguments");
                fields.add(Ast.ObjectField.named(name, value));
            }
            if (!match(COMMA)) break;
            if (check(RPAREN)) break; // an optional trailing comma
        }
        consume(RPAREN, "expected ')' after Record.of literal");
        return new Ast.ObjectExpr(fields, Ast.ObjectKind.RECORD, List.of());
    }

    // Token-only classification, no speculative parsing or fallback on error.
    // The first balanced brace group is a type shape only when a second group
    // follows. Nested expressions and strings cannot counterfeit delimiters.
    private boolean hasFollowingStructInitializer() {
        int depth = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type kind = tokens.get(i).type();
            if (kind == EOF) break;
            if (kind == LBRACE) depth++;
            else if (kind == RBRACE && --depth == 0) {
                return i + 1 < tokens.size() && tokens.get(i + 1).type() == LBRACE;
            }
        }
        throw error(peek(), "expected '}' after struct");
    }

    private Ast.ObjectExpr parseExplicitStructLiteral() {
        consume(LBRACE, "expected '{' after struct");
        List<Ast.StructFieldSpec> declared = new ArrayList<>();
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        if (!check(RBRACE)) {
            do {
                String name = consumeStaticObjectKeyName("expected explicit struct field name");
                if (!names.add(name)) {
                    throw error(previous(), "duplicate explicit struct field '" + name + "'");
                }
                consume(COLON, "expected ':' after explicit struct field name");
                declared.add(new Ast.StructFieldSpec(name, parseTypeRef()));
            } while (match(COMMA));
        }
        consume(RBRACE, "expected '}' after explicit struct shape");
        if (!check(LBRACE)) {
            throw error(peek(), "explicit struct shape must be followed by an initializer: struct{field: Type}{field: value}");
        }
        return parseObjectLiteral(Ast.ObjectKind.EXPLICIT_STRUCT, declared);
    }

    private Ast.ObjectExpr parseObjectLiteral(
            Ast.ObjectKind kind,
            List<Ast.StructFieldSpec> declaredFields) {
        boolean plainRecord = kind == Ast.ObjectKind.RECORD;
        boolean inferredStruct = kind == Ast.ObjectKind.INFERRED_STRUCT;
        boolean inferredRecord = kind == Ast.ObjectKind.INFERRED_RECORD;
        boolean explicitStruct = kind == Ast.ObjectKind.EXPLICIT_STRUCT;
        consume(LBRACE, plainRecord
                ? "expected '{' after record"
                : inferredStruct ? "expected '{' after infer struct"
                : inferredRecord ? "expected '{' after infer record"
                : "expected '{' after explicit struct shape");
        List<Ast.ObjectField> fields = new ArrayList<>();
        if (!check(RBRACE)) {
            do {
                if (check(BACKTICK) || check(TEMPLATE_LITERAL)) {
                    throw error(peek(),
                            "struct fields must be statically named for AOT compilation; "
                                    + "computed/backtick field names are not supported");
                }
                if (match(ELLIPSIS)) {
                    // Preserve spread as a checked aggregate item, never a magic
                    // field name or a call-argument tuple expansion.
                    fields.add(Ast.ObjectField.spreading(parseExpression()));
                } else {
                    String name = consumeStaticObjectKeyName("expected struct field name");
                    consume(COLON, "expected ':' after struct field name");
                    fields.add(Ast.ObjectField.named(name, parseExpression()));
                }
            } while (match(COMMA) && !(explicitStruct && check(RBRACE)));
        }
        consume(RBRACE, explicitStruct
                ? "expected '}' after explicit struct initializer"
                : inferredRecord ? "expected '}' after infer record literal"
                : "expected '}' after infer struct literal");
        return new Ast.ObjectExpr(fields, kind, declaredFields);
    }

    private Ast.LambdaExpr parseLambda(boolean nonLexical) {
        return parseLambda(nonLexical, false);
    }

    private Ast.LambdaExpr parseLambda(boolean nonLexical, boolean explicitFnc) {
        // A colon-result parenthesized head requires an explicit fnc token.
        // Preserve historical unversioned arrow-only lambda compatibility;
        // versioned unmarked heads still require pipes.
        if (attoCallableVersion != null && !explicitFnc) {
            throw error(peek(), "E_LAMBDA_PIPES: Atto lambda expressions require |...| parameter delimiters");
        }
        consume(LPAREN, "expected '('");
        List<Ast.Param> params = withoutDefaults(parseParametersUntil(RPAREN), "a lambda");
        consume(RPAREN, "expected ')' after lambda parameters");
        if (explicitFnc && match(COLON)) {
            Ast.TypeRef result = parseTypeRef();
            consume(ARROW, "expected '->' after explicit fnc result type");
            if (check(LBRACE) || check(RETURN) || startsImperativeLambdaBody()) {
                throw error(peek(), "explicit colon-result fnc requires an expression body");
            }
            // Match the existing typed pipe lambda expression's checked return
            // representation, including ownership/effect checks downstream.
            Ast.Expr value = parseExpression();
            return new Ast.LambdaExpr(params, null, List.of(new Ast.ReturnStmt(value)),
                    nonLexical, parseTrailingValueArmResultType(result));
        }
        if (attoCallableVersion != null) {
            throw error(peek(), "E_RETURN_ANNOTATION: explicit fnc requires ': ReturnType -> expression'");
        }
        consume(ARROW, "expected '->' after lambda parameters");
        return parseLambdaBody(params, nonLexical);
    }

    private Ast.LambdaExpr parseZeroArityArrow(boolean inlinePipelineStage) {
        consume(ARROW, "expected '->'");
        return parseLambdaBody(List.of(), false, inlinePipelineStage);
    }

    private boolean startsImperativeLambdaBody() {
        return check(DO) && current + 1 < tokens.size()
                && switch (tokens.get(current + 1).type()) {
                    case MATCH, SWITCH, IF, IFNOT, UNLESS -> true;
                    default -> false;
                };
    }

    // Grouping wins when the following token can continue a value or
    // terminate the surrounding expression. Only a distinct body start
    // selects a parenthesized result annotation, without name lookup.
    private boolean groupedResultBeforeLambdaBody() {
        if (!check(LPAREN)) return false;
        int depth = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.type() == LPAREN) depth++;
            else if (token.type() == RPAREN && --depth == 0) {
                if (i + 1 >= tokens.size()) return false;
                Token next = tokens.get(i + 1);
                // Do not absorb a new statement after an implicit terminator.
                if (next.line() != token.line()) return false;
                if (next.type() == DO) {
                    return i + 2 < tokens.size()
                            && switch (tokens.get(i + 2).type()) {
                                case MATCH, SWITCH, IF, IFNOT, UNLESS -> true;
                                default -> false;
                            };
                }
                return switch (next.type()) {
                    case LBRACE, INT, FLOAT, IMAG, STRING, TEMPLATE_LITERAL,
                            SYMBOL_LITERAL, TRUE, FALSE, NULL, SELF, SUPER,
                            MATCH, SWITCH, IF, IFNOT, UNLESS, NEW, SPAWN,
                            AWAIT, TRAP, SELECT, INFER, STRUCT, ARR, OBJ -> true;
                    case IDENT -> !java.util.Set.of("on", "in", "over", "case",
                            "when", "ashr", "pipe", "rpipe", "with",
                            "and", "or", "xor", "eq", "neq").contains(next.lexeme());
                    default -> false;
                };
            }
        }
        return false;
    }

    private Ast.LambdaExpr parseAnnotatedLambdaBody(List<Ast.Param> params,
            boolean nonLexical, boolean inlinePipelineStage, Ast.TypeRef resultType) {
        if (check(LBRACE)) {
            List<Ast.Stmt> body = parseBlock();
            return new Ast.LambdaExpr(params, null, body, nonLexical,
                    parseTrailingValueArmResultType(resultType));
        }
        if (startsImperativeLambdaBody()) {
            localTypeScopes.push(new java.util.HashSet<>());
            boolean outerCommaBody = commaBodyMode;
            commaBodyMode = false;
            try {
                return new Ast.LambdaExpr(params, null, List.of(parseStatement()), nonLexical, resultType);
            } finally {
                commaBodyMode = outerCommaBody;
                localTypeScopes.pop();
            }
        }
        Ast.Expr value = inlinePipelineStage ? parseConditional() : parseExpression();
        return new Ast.LambdaExpr(params, value, null, nonLexical,
                parseTrailingValueArmResultType(resultType));
    }

    private Ast.LambdaExpr parsePipeLambda(boolean nonLexical) {
        return parsePipeLambda(nonLexical, false);
    }

    // A leading result clause commits only after the explicit pipe opener.
    // A failed type probe must leave ordinary expressions and comparisons intact.
    private Ast.TypeRef tryLeadingLambdaResult() {
        boolean angle = check(LT) && !checkAdjacentPair(LT);
        if (!angle && !(check(IDENT) || check(VOID) || check(LPAREN)
                || check(LBRACKET) || check(FNC))) return null;
        // Fast path: ordinary names and calls need no speculative type parse.
        if (!angle && check(IDENT) && !(checkNext(BULLET) || checkNext(LT)
                || checkNext(DOT) || checkNext(PIPE) || checkNext(QUESTION)
                || checkNext(LBRACKET))) return null;
        int start = current;
        boolean matched = false;
        try {
            if (angle) advance();
            Ast.TypeRef type = parseTypeRef();
            if (angle) {
                if (!match(GT)) return null;
            } else if (!match(BULLET)) return null;
            if (!check(PIPE)) return null;
            matched = true;
            return type;
        } catch (IllegalArgumentException notAType) {
            return null;
        } finally {
            if (!matched) current = start;
        }
    }

    private boolean startsLeadingResultLambda() {
        int mark = current;
        try { return tryLeadingLambdaResult() != null; }
        finally { current = mark; }
    }

    private Ast.LambdaExpr parsePipeLambda(boolean nonLexical, boolean inlinePipelineStage) {
        return parsePipeLambda(nonLexical, inlinePipelineStage, null);
    }

    // Distinguish a complete tuple pattern from an ordinary grouped parameter type.
    private boolean tuplePipePatternAhead() {
        if (!check(LPAREN)) return false;
        int depth = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type t = tokens.get(i).type();
            if (t == LPAREN) depth++;
            else if (t == RPAREN && --depth == 0)
                return i + 1 < tokens.size() && tokens.get(i + 1).type() == PIPE;
        }
        return false;
    }

    private Ast.LambdaExpr parseTuplePipePattern(boolean nonLexical) {
        String root = TUPLE_PIPE_PATTERN_ROOT + current;
        consume(LPAREN, "expected tuple pattern");
        List<Ast.DestructureBinding> bindings = new ArrayList<>();
        java.util.Set<String> names = new java.util.HashSet<>(java.util.Set.of("self", "arguments"));
        boolean comma = false;
        while (!check(RPAREN)) {
            if (bindings.size() >= 8) throw error(peek(), "E_TUPLE_PATTERN: scalar profile arity limit");
            String name = consume(IDENT, "expected flat tuple pattern binding").lexeme();
            if (match(COLON)) {
                if (name.equals("_")) throw error(previous(), "E_TUPLE_PATTERN: typed discard");
                Token type = consume(IDENT, "expected int leaf type");
                if (!type.lexeme().equals("int")) throw error(type, "E_TUPLE_PATTERN: scalar profile requires int");
            }
            if (!name.equals("_") && !names.add(name))
                throw error(previous(), "E_TUPLE_PATTERN: duplicate or reserved binding");
            bindings.add(name.equals("_") ? Ast.DestructureBinding.discard()
                    : new Ast.DestructureBinding(Ast.BindingKind.VAL, name, false, false));
            if (!match(COMMA)) break;
            comma = true;
        }
        consume(RPAREN, "expected closing tuple pattern");
        if (bindings.size() == 1 && !comma)
            throw error(previous(), "E_TUPLE_PATTERN: singleton requires trailing comma");
        consume(PIPE, "expected closing pattern pipe");
        consume(ARROW, "expected tuple pattern arrow");
        Ast.Expr value = parseConditional();
        return new Ast.LambdaExpr(List.of(new Ast.Param(Ast.TypeRef.inferred(),root,false,false)), null,
                List.of(new Ast.DestructureStmt(Ast.DestructureKind.SEQUENCE,bindings,new Ast.NameExpr(root)),
                        new Ast.ReturnStmt(value)),nonLexical);
    }

    private Ast.LambdaExpr parsePipeLambda(boolean nonLexical, boolean inlinePipelineStage,
            Ast.TypeRef leadingResult) {
        if (leadingResult == null && !nonLexical && checkAdjacentPair(PIPE) && current + 2 < tokens.size()
                && tokens.get(current + 2).type() == LBRACE) {
            advance();
            advance();
            return new Ast.LambdaExpr(List.of(), null, parseBlock(), false);
        }
        consume(PIPE, "expected '|'");
        if (canonicalAttoSource && inlinePipelineStage && leadingResult == null && tuplePipePatternAhead())
            return parseTuplePipePattern(nonLexical);
        List<Ast.Param> params = new ArrayList<>();
        if (!check(PIPE) || looksLikePipeCallableType()) {
            do {
                // Bare 'mut s' changes the local parameter binding, whereas
                // 'borrow mut s' is a fixed, exclusive mutable-borrow view.
                // Both shorthand forms need a contextual callable signature to
                // infer the referent type; typed forms remain unambiguous.
                if (match(MUT)) {
                    String name = consume(IDENT, "expected mutable lambda parameter name").lexeme();
                    if (!check(COMMA) && !check(PIPE)) {
                        throw error(peek(), "mutable shorthand must be '|mut name|' or '|mut name, ...|'");
                    }
                    params.add(new Ast.Param(Ast.TypeRef.inferred(), name, false, true));
                } else if (check(IDENT) && peek().lexeme().equals("borrow")
                        && checkNext(MUT)
                        && current + 3 < tokens.size()
                        && (tokens.get(current + 3).type() == COMMA
                            || (tokens.get(current + 3).type() == PIPE
                                && current + 4 < tokens.size()
                                && tokens.get(current + 4).type() == ARROW))) {
                    advance(); // contextual 'borrow'
                    advance(); // 'mut' belongs to the referent, not the binding
                    String name = consume(IDENT, "expected borrowed lambda parameter name").lexeme();
                    params.add(new Ast.Param(
                            Ast.TypeRef.borrowed(Ast.TypeRef.inferred(), true), name, false, false));
                } else if (check(IDENT) && (checkNext(COMMA) || isPipeParameterTerminator(current + 1))) {
                    String name = advance().lexeme();
                    if (name.equals("_")) name = "_$" + params.size(); // each `_` discards one argument
                    params.add(new Ast.Param(Ast.TypeRef.inferred(), name, false, false));
                } else if (check(IDENT) && checkNext(COLON)) {
                    String name = advance().lexeme();
                    consume(COLON, "expected ':' after lambda parameter name");
                    Ast.TypeRef type = enclosedType(this::parsePipeParameterType);
                    boolean mutable = match(MUT);
                    params.add(new Ast.Param(type, name, false, mutable));
                } else {
                    Ast.TypeRef type = enclosedType(this::parsePipeParameterType);
                    boolean mutable = match(MUT);
                    String name = consume(IDENT, "expected lambda parameter name").lexeme();
                    params.add(new Ast.Param(type, name, false, mutable));
                }
            } while (match(COMMA));
        }
        consume(PIPE, "expected closing '|' after lambda parameters");
        // '_' discards one argument slot; two underscores are independent,
        // never a duplicate lexical binding. Private '$' names cannot be
        // written by source users and preserve positional call ABI/arity.
        // Leave named parameters unchanged so existing duplicate rejection
        // and contextual type inference retain their behavior.
        for (int i = 0; i < params.size(); i++) {
            Ast.Param param = params.get(i);
            if (param.name().equals("_")) {
                params.set(i, new Ast.Param(param.type(),
                        "$ignored_lambda_" + i, param.structural(), param.mutable()));
            }
        }
        if (startsGroupedValueArmResult()) {
            if (leadingResult != null) throw error(peek(), "duplicate lambda result annotation");
            Ast.TypeRef declared = parseOptionalValueArmResultType();
            consume(ARROW, "lambdas use the slim arrow '->'");
            if (check(LT)) throw error(peek(), "duplicate lambda result annotation");
            return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, declared);
        }
        if (match(COLON, FAT_ARROW)) {
            if (leadingResult != null) throw error(previous(), "duplicate lambda result annotation");
            // Both prefix result annotations have identical semantics.
            // Preserve the established explicit braceless return path.
            Ast.TypeRef declared = parseTypeRef();
            consume(ARROW, "lambdas use the slim arrow '->'");
            if (check(LBRACE)) {
                return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, declared);
            }
            if (check(LT)) throw error(peek(), "duplicate lambda result annotation");
            match(RETURN); // `|n| : bool -> return n > 0;` is the same braceless return body
            Ast.Expr value = inlinePipelineStage ? parseConditional() : parseExpression();
            return new Ast.LambdaExpr(params, null,
                    List.of(new Ast.ReturnStmt(value)), nonLexical,
                    parseTrailingValueArmResultType(declared));
        }
        consume(ARROW, "lambdas use the slim arrow '->'");
        return parseLambdaBody(params, nonLexical, inlinePipelineStage, leadingResult);
    }

    private boolean startsDeferUnderscoreBlock() {
        return check(IDENT) && peek().lexeme().equals("_") && checkNext(ARROW)
                && current + 2 < tokens.size() && tokens.get(current + 2).type() == LBRACE;
    }

    private Ast.LambdaExpr parseDeferNullaryBlock() {
        boolean saved = deferRegistrationExpression;
        deferRegistrationExpression = false;
        try {
            return new Ast.LambdaExpr(List.of(), null, parseBlock(), false);
        } finally {
            deferRegistrationExpression = saved;
        }
    }

    private Ast.LambdaExpr parseLambdaBody(List<Ast.Param> params, boolean nonLexical) {
        return parseLambdaBody(params, nonLexical, false);
    }

    private Ast.LambdaExpr parseLambdaBody(
            List<Ast.Param> params, boolean nonLexical, boolean inlinePipelineStage) {
        return parseLambdaBody(params, nonLexical, inlinePipelineStage, null);
    }

    private Ast.LambdaExpr parseLambdaBody(
            List<Ast.Param> params, boolean nonLexical, boolean inlinePipelineStage,
            Ast.TypeRef leadingResult) {
        // In a defer factory the nested underscore callback is a nullary
        // lambda, never an ignored formal parameter. Reuse the ordinary AST
        // and let the existing checked factory admission enforce captures.
        if (deferRegistrationExpression && startsDeferUnderscoreBlock()) {
            advance(); advance();
            Ast.LambdaExpr callback = parseDeferNullaryBlock();
            return new Ast.LambdaExpr(params, callback, null, nonLexical, leadingResult);
        }
        // A complete leading lambda head in the body starts a distinct scope,
        // not a second annotation on the enclosing callable.
        if (startsLeadingResultLambda()) {
            return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, leadingResult);
        }
        if (match(LT)) {
            if (leadingResult != null) throw error(previous(), "duplicate lambda result annotation");
            Ast.TypeRef declared = parseTypeRef();
            consume(GT, "expected '>' after lambda result type");
            return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, declared);
        }
        if (groupedResultBeforeLambdaBody()) {
            if (leadingResult != null) throw error(peek(), "duplicate lambda result annotation");
            consume(LPAREN, "expected '(' before lambda result type");
            Ast.TypeRef declared = parseTypeRef();
            consume(RPAREN, "expected ')' after lambda result type");
            return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, declared);
        }
        if (startsImperativeLambdaBody()) {
            return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, leadingResult);
        }
        // Immediate '{' denotes an inferred block. Preserve expression-bodied
        // lambdas, while recognizing an explicitly typed *braced* block:
        //   || -> void { cleanup(); }
        //   |x: int| -> int { return x + 1; }
        if (check(LBRACE)) {
            return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, leadingResult);
        }
        // Speculate only on the return type plus a following block opener.
        // A failed type probe cannot consume an expression-bodied lambda.
        int start = current;
        Ast.TypeRef resultType = null;
        // `|x| -> task { ... }` returns a task handle; `task` is not a result type.
        boolean taskBody = check(IDENT) && peek().lexeme().equals("task") && checkNext(LBRACE);
        try {
            if (!taskBody) resultType = parseTypeRef();
        } catch (IllegalArgumentException ignored) {
            // Not a type header: parse the existing expression-body grammar.
        }
        if (resultType != null && check(LBRACE)) {
            if (leadingResult != null) throw error(peek(), "duplicate lambda result annotation");
            return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, resultType);
        }
        // Scalar type names are contextual IDENTs, so '|| -> int;' would
        // otherwise be accepted as an expression-bodied lambda returning an
        // identifier named 'int'. Refuse an unambiguous bare scalar type
        // followed by an expression terminator: typed lambdas need '{...}'.
        // Do not reject '|| -> int + 1' or any other legitimate expression.
        if (resultType != null
                && resultType.arguments().isEmpty()
                && !resultType.inferArguments()
                && isBareScalarReturnType(resultType.name())
                && (check(SEMICOLON) || check(COMMA) || check(RPAREN)
                    || check(RBRACE) || check(EOF))) {
            throw error(peek(), "explicit lambda result type requires a braced body");
        }
        current = start;
        // The lambda's body is an ordinary value expression. However when it
        // appears unparenthesized immediately after |>, a following top-level
        // |> belongs to the enclosing pipeline. Group (x |> inner) explicitly
        // to request a nested pipeline inside the lambda.
        return parseAnnotatedLambdaBody(params, nonLexical, inlinePipelineStage, leadingResult);
    }

    private static boolean isBareScalarReturnType(String name) {
        return switch (name) {
            case "int", "uint", "i8", "i16", "i32", "i64",
                    "u8", "u16", "u32", "u64",
                    "bool", "boolean", "string", "float",
                    "f32", "f64", "decimal", "bigint" -> true;
            default -> false;
        };
    }

    private boolean looksLikeLambda() {
        if (matchGuardStartToken >= 0 && current >= matchGuardStartToken) {
            // At the guard's own lexical depth a following '->' belongs to
            // the match arm. Preserve real nested lambdas in calls/groups:
            // their parentheses are at positive depth from the guard start.
            int depth = 0;
            for (int i = matchGuardStartToken; i < current; i++) {
                Token.Type type = tokens.get(i).type();
                if (type == LPAREN || type == LBRACKET || type == LBRACE) depth++;
                else if (type == RPAREN || type == RBRACKET || type == RBRACE) depth--;
            }
            if (depth == 0) return false;
        }
        // An arm's slim arrow may follow a parenthesized expression, e.g.
        // 'when await (nb readch gate) -> { ... }'. A closing ')' followed
        // by '->' is not sufficient evidence of a lambda declaration:
        // lambda parameters require declaration syntax, never these
        // expression-only prefix operators.
        if (current + 1 < tokens.size()) {
            Token.Type first = tokens.get(current + 1).type();
            if (first == NB || first == AWAIT || first == READCH
                    || first == WRITECH || first == RT || first == TRAP
                    || first == TRY || first == SELECT || first == BANG) {
                return false;
            }
        }
        int depth = 0;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LPAREN) depth++;
            else if (type == RPAREN) {
                depth--;
                if (depth == 0) return i + 1 < tokens.size() && tokens.get(i + 1).type() == ARROW;
            }
        }
        return false;
    }

    private List<Ast.Expr> parseCallArgumentsUntil(Token.Type terminator) {
        if (check(terminator)) return List.of();
        List<Ast.Expr> args = new ArrayList<>();
        java.util.Set<String> seenLabels = new java.util.LinkedHashSet<>();
        boolean namedStarted = false;
        do {
            if (check(terminator)) throw error(peek(), "empty call argument");
            if (match(ELLIPSIS)) {
                // A record may follow a label; the type checker refuses a tuple there.
                args.add(new Ast.SpreadExpr(parseExpression()));
                continue;
            }
            if (match(COLON)) {
                Token nameToken = consume(IDENT, "named argument shorthand requires an identifier");
                String name = nameToken.lexeme();
                if (!check(COMMA) && !check(terminator)) {
                    throw error(peek(), "named argument shorthand requires a single identifier");
                }
                // A Pair may contribute a different key; lexical duplicate
                // checks would be premature until the typed binder resolves it.
                namedStarted = true;
                args.add(new Ast.NamedArgExpr(name, new Ast.NameExpr(name), true));
                continue;
            }
            // `label: value` and `label = value` mean the same. A call argument never assigns.
            if (check(IDENT) && (checkNext(COLON) || checkNext(EQUAL))) {
                namedStarted = true;
                String name = advance().lexeme();
                advance(); // The lookahead proved the named argument separator.
                if (!seenLabels.add(name)) {
                    throw error(previous(), "duplicate named argument '" + name + "'");
                }
                args.add(new Ast.NamedArgExpr(name, parseCallArgumentValue(true)));
                continue;
            }
            if (namedStarted) {
                throw error(peek(), "positional arguments cannot follow named arguments");
            }
            args.add(parseCallArgumentValue(false));
        } while (match(COMMA));
        return List.copyOf(args);
    }

    // The formal determines loan strength. Bare mut belongs on declarations.
    private Ast.Expr parseCallArgumentValue(boolean named) {
        if (check(MUT)) {
            throw error(peek(), "E_CALLSITE_MUT_REQUIRES_BORROW: use borrow! at the call site and mut on the parameter");
        }
        return named && canonicalAttoSource ? parseRecordFieldValue() : parseExpression();
    }

    /** The elements of an array up to {@code ]}. The last one may have a comma after it. */
    private List<Ast.Expr> parseElements() {
        return parseArgumentsUntil(RBRACKET, true);
    }

    private List<Ast.Expr> parseArgumentsUntil(Token.Type terminator) {
        return parseArgumentsUntil(terminator, false);
    }

    private List<Ast.Expr> parseArgumentsUntil(Token.Type terminator, boolean trailingComma) {
        if (check(terminator)) return List.of();
        List<Ast.Expr> args = new ArrayList<>();
        do {
            if (trailingComma && !args.isEmpty() && check(terminator)) break;
            // `f(mut x)` requests an exclusive call loan, same as `f(borrow! mut x)`.
            if (check(MUT) && checkNext(IDENT)) {
                advance();
                args.add(new Ast.UnaryExpr("&mut", parseUnary()));
            } else {
                args.add(parseExpression());
            }
        } while (match(COMMA));
        return args;
    }

    private void consumeMemberTerminator(Token.Type structuralTerminator, String message) {
        if (match(SEMICOLON) || check(structuralTerminator)) return;
        throw error(peek(), message);
    }

    private void consumeClassFieldTerminator(String message) {
        if (match(SEMICOLON)) return;
        // An implicit separator is a newline, never adjacent tokens on the
        // same source line. In particular a modifier such as 'pub' must not
        // bypass the same-line guard that already applies to bare 'mtd'.
        // Preserve the historical terminal 'end' spelling for the class.
        if (!check(END) && current > 0 && previous().line() >= peek().line()) {
            throw error(peek(), message + " (use ';' or a new line between class members)");
        }
        if (check(AT) || check(END) || check(PUB) || check(PRIVATE)
                || check(STATIC) || check(ABSTRACT) || check(ASYNC) || check(SUSPENDS) || check(LBRACKET)
                || isBindingKind(peek().type())
                || (check(IDENT) && (checkNext(COLON) || checkNext(LPAREN)))
                || isNextContextualMemberLine()) return;
        throw error(peek(), message);
    }

    // A field without a semicolon can be followed by the new contextual
    // declaration spellings, but only on a *new* source line. Never treat
    // arbitrary same-line tokens as an implicit field terminator.
    private boolean isNextContextualMemberLine() {
        if (current == 0 || previous().line() >= peek().line()) return false;
        if (check(FNC)) return true;
        if (check(MUT)) return looksLikeTypeFirstClassField();
        if (!check(IDENT)) return false;
        String word = peek().lexeme();
        // Keep this boundary consistent with matchExplicitMethodMarker:
        // keyword-named methods (mtd select(), mtd do()) and symbol methods
        // may follow a semicolon-free field on a separate source line.
        Token.Type following = current + 1 < tokens.size()
                ? tokens.get(current + 1).type() : EOF;
        boolean markedMethod = word.equals("mtd")
                && (following == IDENT || following == LBRACKET
                    || isReservedCallableName(following)
                    || isContextualStatementCallableName(following)
                    || following == TRUE || following == FALSE);
        return markedMethod || (word.equals("final") && checkNext(CONST))
                || ((word.equals("suspend") || word.equals("method") || word.equals("mtd")
                        || word.equals("final") || word.equals("critical"))
                    && (checkNext(IDENT) || checkNext(MUT) || checkNext(FNC) || checkNext(LPAREN)))
                || looksLikeTypeFirstClassField();
    }

    private boolean hasAnnotation(List<Ast.Annotation> annotations, String name) {
        for (Ast.Annotation annotation : annotations) if (annotation.name().equals(name)) return true;
        return false;
    }

    private record CallableStructural(boolean enabled, List<Ast.Annotation> annotations) { }

    private boolean isCallableStructuralAnnotation(Ast.Annotation annotation) {
        return annotation.name().equals("structural") || annotation.name().equals("Structural");
    }

    private CallableStructural normalizeCallableStructural(
            List<Ast.Annotation> annotations,
            boolean modifierStructural) {
        boolean annotationStructural = false;
        List<Ast.Annotation> remaining = new ArrayList<>(annotations.size());
        for (Ast.Annotation annotation : annotations) {
            if (!isCallableStructuralAnnotation(annotation)) {
                remaining.add(annotation);
                continue;
            }
            if (!annotation.arguments().isEmpty()) {
                throw error(previous(), "@structural does not take arguments");
            }
            if (annotationStructural) {
                throw error(previous(), "duplicate @structural callable annotation");
            }
            annotationStructural = true;
        }
        if (modifierStructural && annotationStructural) {
            throw error(previous(), "duplicate structural callable modifier; use either 'structural' or '@structural', not both");
        }
        return new CallableStructural(modifierStructural || annotationStructural, List.copyOf(remaining));
    }

    /** Only recognized, zero-argument copy policies can annotate a class. */
    private void validateCopyPolicyClassAnnotations(List<Ast.Annotation> annotations) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Ast.Annotation annotation : annotations) {
            String name = annotation.name();
            // Checked class annotations: @Deprecated("why") warns at every
            // construction; @Serializable requires serializable field types.
            if (name.equals("Deprecated")) {
                if (annotation.arguments().size() > 1 || (annotation.arguments().size() == 1
                        && !annotation.arguments().getFirst().isStringLiteral()) || !seen.add(name)) {
                    throw error(previous(), "@Deprecated takes at most one string reason");
                }
                continue;
            }
            if (name.equals("Serializable")) {
                if (!annotation.arguments().isEmpty() || !seen.add(name)) {
                    throw error(previous(), "@Serializable takes no arguments");
                }
                continue;
            }
            if (!List.of("NoCopy", "WarnOnCopy", "Copyable").contains(name)) {
                throw error(previous(), "@" + name + " on class declarations would be silently discarded; unsupported annotation");
            }
            if (!annotation.arguments().isEmpty() || !seen.add(name)) {
                throw error(previous(), "E_COPY_ANNOTATION: invalid or duplicate @" + name + " on class declaration");
            }
        }
        if (seen.contains("NoCopy") && (seen.contains("Copyable") || seen.contains("WarnOnCopy"))) {
            throw error(previous(), "E_COPY_ANNOTATION: conflicting copy policies on class");
        }
    }

    /**
     * Fail closed until these declaration nodes preserve typed annotation metadata.
     * Silently dropping metadata can bypass compile-time macro, ABI and safety contracts.
     * Module, function, method and field annotations have AST storage and are unaffected.
     */
    private void rejectDiscardedDeclarationAnnotations(List<Ast.Annotation> annotations, String target) {
        if (!annotations.isEmpty()) {
            throw error(previous(), "@" + annotations.getFirst().name() + " on " + target
                    + " would be silently discarded; declaration annotation storage is not implemented");
        }
    }

    /** A return-type annotation must never survive on non-callable AST slots. */
    private void rejectNonCallableReturnAnnotation(List<Ast.Annotation> annotations, String target) {
        for (Ast.Annotation annotation : annotations) {
            if (annotation.name().equals("Ret")) {
                throw error(previous(), "@Ret is only valid on callable return signatures, not " + target);
            }
        }
    }

    private void rejectCallableStructuralAnnotation(List<Ast.Annotation> annotations, String target) {
        for (Ast.Annotation annotation : annotations) {
            if (isCallableStructuralAnnotation(annotation)) {
                throw error(previous(), "@structural is compile-time callable metadata and is not valid on " + target);
            }
        }
    }

    private void consumeExpressionStatementTerminator(Ast.Expr expression, String message) {
        // A lambda closed by its call's ')' cannot absorb the following block
        // delimiter: `return self.handle_state(critical-read |s| -> s.count) end`.
        boolean closedByCall = expression instanceof Ast.CallExpr call
                && !containsExpressionBodyLambda(call.callee())
                && isSafeStatementBoundary();
        if (!closedByCall && containsExpressionBodyLambda(expression)) {
            consume(SEMICOLON, "expression-bodied lambda statements require an explicit ';'");
            return;
        }
        consumeStatementTerminator(message);
    }

    private void consumeExpressionClassFieldTerminator(Ast.Expr expression, String message) {
        if (containsExpressionBodyLambda(expression)) {
            consume(SEMICOLON, "expression-bodied lambda statements require an explicit ';'");
            return;
        }
        consumeClassFieldTerminator(message);
    }

    private boolean containsExpressionBodyLambda(Ast.Expr expression) {
        if (expression == null) return false;
        if (expression instanceof Ast.LambdaExpr lambda) {
            return lambda.expressionBody() != null;
        }
        if (expression instanceof Ast.BinaryExpr binary) {
            return containsExpressionBodyLambda(binary.left()) || containsExpressionBodyLambda(binary.right());
        }
        if (expression instanceof Ast.TrapExpr trapped) {
            // A call-site trap must never hide an expression-bodied lambda
            // from the required explicit statement/class-field terminator.
            return containsExpressionBodyLambda(trapped.expression());
        }
        if (expression instanceof Ast.UnaryExpr unary) {
            return containsExpressionBodyLambda(unary.operand());
        }
        if (expression instanceof Ast.AssignExpr assign) {
            return containsExpressionBodyLambda(assign.target()) || containsExpressionBodyLambda(assign.value());
        }
        if (expression instanceof Ast.ConditionalExpr conditional) {
            return containsExpressionBodyLambda(conditional.condition())
                    || containsExpressionBodyLambda(conditional.whenTrue())
                    || containsExpressionBodyLambda(conditional.whenFalse());
        }
        if (expression instanceof Ast.TypeTestExpr typeTest) {
            return containsExpressionBodyLambda(typeTest.value());
        }
        if (expression instanceof Ast.PatternTestExpr patternTest) {
            return containsExpressionBodyLambda(patternTest.value());
        }
        if (expression instanceof Ast.CaptureExpr capture) {
            return containsExpressionBodyLambda(capture.value());
        }
        if (expression instanceof Ast.CastExpr cast) {
            return containsExpressionBodyLambda(cast.value());
        }
        if (expression instanceof Ast.SpreadExpr spread) {
            return containsExpressionBodyLambda(spread.expression());
        }
        if (expression instanceof Ast.NamedArgExpr named) {
            return containsExpressionBodyLambda(named.value());
        }
        if (expression instanceof Ast.CallExpr call) {
            if (containsExpressionBodyLambda(call.callee())) return true;
            return call.arguments().stream().anyMatch(this::containsExpressionBodyLambda);
        }
        if (expression instanceof Ast.RuntimeCallExpr runtime) {
            return runtime.arguments().stream().anyMatch(this::containsExpressionBodyLambda);
        }
        if (expression instanceof Ast.MemberExpr member) {
            return containsExpressionBodyLambda(member.receiver());
        }
        if (expression instanceof Ast.IndexExpr index) {
            return containsExpressionBodyLambda(index.receiver()) || containsExpressionBodyLambda(index.index());
        }
        if (expression instanceof Ast.NewExpr created) {
            return created.arguments().stream().anyMatch(this::containsExpressionBodyLambda);
        }
        if (expression instanceof Ast.AwaitExpr awaited) {
            return containsExpressionBodyLambda(awaited.expression());
        }
        if (expression instanceof Ast.ChannelOpExpr channel) {
            return containsExpressionBodyLambda(channel.channel())
                    || containsExpressionBodyLambda(channel.value());
        }
        if (expression instanceof Ast.DynamicSelectExpr select) {
            return containsExpressionBodyLambda(select.cases());
        }
        if (expression instanceof Ast.ListExpr list) {
            return list.elements().stream().anyMatch(this::containsExpressionBodyLambda);
        }
        if (expression instanceof Ast.TupleExpr tuple) {
            return tuple.elements().stream().anyMatch(this::containsExpressionBodyLambda);
        }
        if (expression instanceof Ast.ObjectExpr object) {
            for (Ast.ObjectField field : object.fields()) {
                if (containsExpressionBodyLambda(field.value())) return true;
            }
        }
        return false;
    }

    private void consumeStatementTerminator(String message) {
        if (commaBodyMode && match(COMMA)) return;
        if (match(SEMICOLON) || isSafeStatementBoundary() || isImplicitNewlineTerminator()) return;
        throw error(peek(), message);
    }

    private boolean isImplicitNewlineTerminator() {
        if (current == 0 || check(EOF)) return false;
        return previous().line() < peek().line();
    }

    private boolean isSafeStatementBoundary() {
        return check(RBRACE) || check(FI) || check(END) || check(ELSE) || check(ELSEIF)
                || check(CATCH) || check(FINALLY) || isBareDoneDelimiter() || check(EOF);
    }

    private Ast.BindingKind parseBindingKind() {
        if (match(CONST)) return Ast.BindingKind.CONST;
        if (match(VAL)) return Ast.BindingKind.VAL;
        if (match(LET)) return Ast.BindingKind.LET;
        throw error(peek(), "expected const, val, or let");
    }

    private boolean parseReferentMutability(Ast.BindingKind kind) {
        if (kind == Ast.BindingKind.VAL) {
            // `val` already means `const mut` (writable referent, fixed name),
            // so `val mut` is accepted as a redundant spelling with a warning.
            if (match(MUT)) {
                Token redundant = previous();
                warnings.add(new SyntaxWarning(redundant.line(), redundant.column(),
                        "redundant 'mut' after 'val'; 'val' already means 'const mut'"));
            }
            return true;
        }
        return match(MUT);
    }

    private Ast.BindingKind parseForOfBindingKind() {
        return parseBindingKind();
    }

    private void requireForOfBindingKind(Ast.BindingKind kind) {
        if (kind == null) throw error(peek(), "for-of binding kind is required");
    }

    private IllegalArgumentException forOfUndeclaredBindingError() {
        String subject = check(IDENT) ? " '" + peek().lexeme() + "'" : "";
        return error(peek(),
                "variable used before declared" + subject
                        + "; for-of bindings require an explicit const/val/let declaration");
    }

    private boolean isBindingKind(Token.Type type) { return type == CONST || type == VAL || type == LET; }

    private boolean matchContextualStructuralModifier() {
        if (!check(IDENT) || !peek().lexeme().equals("structural")) return false;
        // Preserve ordinary identifiers such as:
        //   structural(): int { ... }
        //   structural<T>(T value): T { ... }
        //   structural: int
        // The modifier spelling is only consumed when it is not already
        // syntactically the member/declaration name.
        if (checkNext(LPAREN) || checkNext(LT) || checkNext(COLON)) return false;
        advance();
        return true;
    }

    // 'suspend' is an alias of 'suspends' only in modifier position; preserve
    // instance methods actually named suspend(...).
    private boolean matchContextualSuspendModifier() {
        if (!isContextualIdentifier("suspend")) return false;
        if (!checkNext(IDENT) && !checkNext(FNC)) return false;
        advance();
        return true;
    }

    // Only 'mtd' is a contextual declaration marker. Neither 'mtd' nor
    // 'method' is a reserved callable name; method(...) remains legal.
    private boolean matchExplicitMethodMarker() {
        if (!isContextualIdentifier("mtd")) return false;
        // Permit the same callable names after a marker as bare methods, e.g.
        // mtd select(), mtd do(), mtd mtd(), and [Symbol.iterator]().
        // Otherwise adding an optional marker would change admissible names.
        Token.Type nextType = current + 1 < tokens.size()
                ? tokens.get(current + 1).type() : EOF;
        if (nextType != IDENT && nextType != LBRACKET && nextType != STATIC
                && !isReservedCallableName(nextType)
                && !isContextualStatementCallableName(nextType)
                && nextType != TRUE && nextType != FALSE
                && !startsReturnFirstHeadAfterMarker()) return false;
        advance();
        return true;
    }

    // 'mtd void <- name()' starts with a type keyword rather than a name.
    private boolean startsReturnFirstHeadAfterMarker() {
        int mark = current;
        try {
            advance();
            return looksLikeReturnFirstCallableHead();
        } finally {
            current = mark;
        }
    }

    private boolean isAdjacentCompoundKeyword(String first, String second) {
        if (current + 2 >= tokens.size()) return false;
        Token left = tokens.get(current);
        Token dash = tokens.get(current + 1);
        Token right = tokens.get(current + 2);
        return left.type() == IDENT && left.lexeme().equals(first)
                && dash.type() == MINUS && right.type() == IDENT
                && right.lexeme().equals(second)
                && adjacent(left, dash) && adjacent(dash, right);
    }

    private boolean matchContextualShared() {
        if (match(SHARED)) return true;
        if (check(IDENT) && peek().lexeme().equals("shared")) {
            advance();
            return true;
        }
        return false;
    }

    /**
     * Matches words that are keywords only in a specific grammar position.
     *
     * <p>{@code case} and {@code when} intentionally lex as IDENT so they remain
     * legal variable/parameter names. Grammar productions opt into their keyword
     * meaning explicitly at switch/select arms and match guards.</p>
     */
    private boolean matchContextualKeyword(String... keywords) {
        if (!check(IDENT)) return false;
        String lexeme = peek().lexeme();
        for (String keyword : keywords) {
            if (lexeme.equals(keyword)) {
                advance();
                return true;
            }
        }
        return false;
    }

    private static boolean isIdentifierLikeToken(Token.Type type) {
        return type == IDENT || type == SHARED || type == UNTRUSTED;
    }

    private boolean match(Token.Type... types) {
        for (Token.Type type : types) {
            if (check(type)) { advance(); return true; }
        }
        return false;
    }

    private boolean matchAdjacentBangEqKeyword() {
        if (current + 1 >= tokens.size()) return false;
        Token bang = tokens.get(current);
        Token eq = tokens.get(current + 1);
        if (bang.type() != BANG || eq.type() != EQ || !adjacent(bang, eq)) return false;
        advance();
        advance();
        return true;
    }

    private Token consume(Token.Type type, String message) {
        if (check(type)) return advance();
        throw error(peek(), message);
    }

    private boolean check(Token.Type type) {
        return type == IDENT
                ? isIdentifierLikeToken(peek().type())
                : peek().type() == type;
    }
    private boolean checkNext(Token.Type type) { return current + 1 < tokens.size() && tokens.get(current + 1).type() == type; }

    private boolean adjacent(Token left, Token right) {
        return left.line() == right.line() && right.column() == left.column() + left.sourceLength();
    }

    private boolean checkAdjacentPair(Token.Type type) {
        return current + 1 < tokens.size()
                && tokens.get(current).type() == type
                && tokens.get(current + 1).type() == type
                && adjacent(tokens.get(current), tokens.get(current + 1));
    }

    private boolean matchAdjacentPair(Token.Type type) {
        if (!checkAdjacentPair(type)) return false;
        advance();
        advance();
        return true;
    }

    private boolean matchAdjacentTriple(Token.Type type) {
        if (current + 2 >= tokens.size()) return false;
        Token first = tokens.get(current);
        Token second = tokens.get(current + 1);
        Token third = tokens.get(current + 2);
        if (first.type() != type || second.type() != type || third.type() != type
                || !adjacent(first, second) || !adjacent(second, third)) return false;
        advance();
        advance();
        advance();
        return true;
    }

    private boolean matchSingleOperator(Token.Type type) {
        if (!check(type) || checkAdjacentPair(type)) return false;
        advance();
        return true;
    }
    private boolean isLegacyFnSpelling() {
        return check(IDENT) && peek().lexeme().equals("fn");
    }

    private boolean checkNextLexeme(String lexeme) {
        return current + 1 < tokens.size() && tokens.get(current + 1).type() == IDENT
                && tokens.get(current + 1).lexeme().equals(lexeme);
    }
    /** Like {@link #checkNextLexeme}, for a word that is a keyword elsewhere. */
    private boolean nextLexemeIs(String lexeme) {
        return current + 1 < tokens.size() && tokens.get(current + 1).lexeme().equals(lexeme);
    }
    private Token advance() { if (!check(EOF)) current++; return previous(); }
    private Token peek() { return tokens.get(current); }
    private Token previous() { return tokens.get(current - 1); }

    private IllegalArgumentException error(Token token, String message) {
        return new IllegalArgumentException("Oreslang parse error at " + token.line() + ":" + token.column() + ": " + message);
    }

    private record Modifiers(Ast.Visibility visibility, boolean visibilitySeen, boolean async, boolean suspends, boolean generator, boolean generatorStarred, boolean structural, boolean nonLexical, boolean trapped, boolean isStatic, boolean isAbstract, boolean shared, boolean untrusted) { }

    // ---- restored from the #477 merge splice (they had landed after the class end) ----
    // Candidate recursive-product-v1: token-local Record dispatch. Do not use
    // expression assignment or expected types to classify a field.
    private boolean startsParenthesizedRecordItem() {
        return ((check(IDENT) || check(STRING)) && (checkNext(EQUAL) || checkNext(COLON)))
                || (check(COLON) && checkNext(IDENT));
    }

    private boolean startsInlinePairRecordItem() {
        return check(IDENT) && checkNext(COLON_ASSIGN);
    }

    private boolean pairPrefixHasNamedRecordItem() {
        int depth = 0;
        boolean start = true;
        for (int i = current; i < tokens.size(); i++) {
            Token.Type t = tokens.get(i).type();
            if (depth == 0 && start) {
                Token.Type next = i + 1 < tokens.size() ? tokens.get(i + 1).type() : EOF;
                if (((t == IDENT || t == STRING) && (next == EQUAL || next == COLON))
                        || (t == COLON && next == IDENT))
                    return true;
                start = false;
            }
            if (t == LPAREN || t == LBRACE || t == LBRACKET) depth++;
            else if (t == RPAREN || t == RBRACE || t == RBRACKET) {
                if (depth == 0) return false;
                depth--;
            } else if (t == EOF) return false;
            else if (t == COMMA && depth == 0) start = true;
        }
        return false;
    }

    private String checkedQuotedRecordLabel(Token label) {
        if (label.stringQuote() != '"')
            throw error(label, "E_RECORD_LABEL: expected ordinary double-quoted identifier label");
        return checkedNormalizedRecordLabel(label, label.lexeme());
    }

    private String checkedNormalizedRecordLabel(Token label, String key) {
        List<Token> decoded;
        try {
            decoded = new Lexer(key).scan();
        } catch (IllegalArgumentException invalid) {
            throw error(label, "E_RECORD_LABEL: invalid decoded identifier");
        }
        if (decoded.size() != 2 || decoded.getFirst().type() != IDENT
                || !decoded.getFirst().lexeme().equals(key)
                || key.codePoints().anyMatch(Character::isISOControl))
            throw error(label, "E_RECORD_LABEL: invalid decoded identifier");
        return key;
    }

    // Parser-only constexpr literal subset. Do not resolve lexical names in
    // the parser: that requires typed scope/initializer and effect analysis.
    private String literalRecordKey(Ast.Expr expr, Token at, int depth) {
        if (depth > 64) throw error(at, "E_RECORD_LABEL: computed key nesting limit");
        String key;
        if (expr instanceof Ast.LiteralExpr literal && literal.value() instanceof String text) {
            key = text;
        } else if (expr instanceof Ast.BinaryExpr binary && binary.operator().equals("+")) {
            key = literalRecordKey(binary.left(), at, depth + 1)
                    + literalRecordKey(binary.right(), at, depth + 1);
        } else {
            throw error(at, "E_RECORD_LABEL: computed key requires a proven constexpr string");
        }
        if (key.length() > 4096) throw error(at, "E_RECORD_LABEL: computed key length limit");
        return key;
    }

    private String explicitRecordKey(boolean normalized) {
        Token label = peek();
        String key;
        if (match(LBRACKET)) {
            key = literalRecordKey(parseRecordFieldValue(), label, 0);
            consume(RBRACKET, "expected ']' after computed Record key");
        } else if (match(TEMPLATE_LITERAL)) {
            key = literalRecordKey(TemplateLiterals.lowerStaticKey(label.lexeme()), label, 0);
        } else {
            key = consume(STRING, "expected static Record label").lexeme();
        }
        consume(EQUAL, "expected '=' after static Record label");
        return normalized ? checkedNormalizedRecordLabel(label, key) : key;
    }

    private Ast.Expr parseRecordFieldValue() {
        if (inlinePairLiteral()) {
            // `{ x: age := 41 }` stores a pair. After `x :=` a second one would be a chain.
            if (previous().type() == COLON_ASSIGN) throw pairChain();
            if (previous().type() == EQUAL || previous().type() == COLON) return parsePair();
        }
        // An ungrouped second '=' cannot be a hidden assignment expression.
        Ast.Expr value = parsePipeline();
        if (check(EQUAL))
            throw error(peek(), "E_RECORD_FIELD: assignment is not a Record field value");
        return value;
    }

    private Ast.ObjectExpr parseParenthesizedRecord(boolean marked) {
        List<Ast.ObjectField> fields = new ArrayList<>();
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        while (!check(RPAREN)) {
            boolean bareCapture = marked && check(IDENT) && (checkNext(COMMA) || checkNext(RPAREN));
            boolean explicitKey = marked && (check(LBRACKET) || check(TEMPLATE_LITERAL) || check(STRING));
            if (!bareCapture && !explicitKey && !startsParenthesizedRecordItem() && !startsInlinePairRecordItem())
                throw error(peek(), "E_LITERAL_KIND: mixed Record and Tuple items");
            Token label = peek();
            String name;
            Ast.Expr value;
            if (match(COLON)) {
                label = consume(IDENT, "expected identifier after Record capture ':'");
                name = label.lexeme();
                value = new Ast.NameExpr(name);
            } else if (bareCapture) {
                name = advance().lexeme();
                value = new Ast.NameExpr(name);
            } else if (explicitKey) {
                name = explicitRecordKey(true);
                value = parseRecordFieldValue();
            } else {
                advance();
                name = label.type() == STRING ? checkedQuotedRecordLabel(label) : label.lexeme();
                if (label.type() == STRING) {
                    if (!match(EQUAL, COLON))
                        throw error(peek(), "expected '=' or ':' after quoted Record field name");
                } else if (!match(EQUAL, COLON, COLON_ASSIGN)) {
                    throw error(peek(), "expected '=', ':' or ':=' after Record field name");
                }
                value = parseRecordFieldValue();
            }
            if (!names.add(name))
                throw error(label, "E_DUPLICATE: duplicate Record field '" + name + "'");
            fields.add(Ast.ObjectField.named(name, value));
            if (fields.size() > 4096)
                throw error(label, "E_SOURCE_LIMIT: Record exceeds 4096 fields");
            if (!match(COMMA)) break;
        }
        consume(RPAREN, "expected ')' after Record literal");
        return new Ast.ObjectExpr(fields, Ast.ObjectKind.RECORD, List.of());
    }

    // Bounded canonical Record slice. Inline identifier-key := entries are
    // consumed as named fields; standalone Pair expression ABI is separate.
    // Braced quoted-colon Map syntax and empty literal classification remain
    // separate, unsupported in this slice, rather than silently misclassified.
    private boolean startsNamedBraceRecord() {
        if (!check(LBRACE) || current + 2 >= tokens.size()) return false;
        Token.Type first = tokens.get(current + 1).type();
        Token.Type second = tokens.get(current + 2).type();
        return (first == COLON && second == IDENT)
                || (first == IDENT && (second == COLON || second == EQUAL));
    }

    /** {@code Enum.Case { field:}. Whether the name is an enum case is the type checker's question. */
    private boolean startsEnumPayload(Ast.MemberExpr member) {
        return namesVariant(member) && check(LBRACE) && current + 2 < tokens.size()
                && tokens.get(current + 1).type() == IDENT && tokens.get(current + 2).type() == COLON;
    }

    /** {@code Poll.Ready} or {@code lib.Poll.Ready}. */
    private static boolean namesVariant(Ast.Expr expression) {
        return expression instanceof Ast.MemberExpr member && Character.isUpperCase(member.member().charAt(0))
                && namesEnum(member.receiver());
    }

    private static boolean namesEnum(Ast.Expr expression) {
        return expression instanceof Ast.NameExpr owner && isCapitalized(owner.name())
                || expression instanceof Ast.MemberExpr imported && imported.receiver() instanceof Ast.NameExpr
                        && Character.isUpperCase(imported.member().charAt(0));
    }

    /** {@code <int>.Ready} directly after the name of an enum. */
    private boolean startsVariantTypeArguments(Ast.Expr owner) {
        if (!namesEnum(owner) || !check(LT) || !adjacent(previous(), peek())) return false;
        int depth = 0;
        for (int i = current; i + 2 < tokens.size() && i - current <= 256; i++) {
            Token.Type type = tokens.get(i).type();
            if (type == LT) depth++;
            else if (type == GT && --depth == 0) {
                return tokens.get(i + 1).type() == DOT && tokens.get(i + 2).type() == IDENT
                        && Character.isUpperCase(tokens.get(i + 2).lexeme().charAt(0));
            } else if (type == SEMICOLON || type == LPAREN || type == RBRACE || type == EOF) return false;
        }
        return false;
    }

    private Ast.ObjectExpr parseAnonymousRecord(boolean explicit) {
        consume(LBRACE, "expected '{' before Record");
        List<Ast.ObjectField> fields = new ArrayList<>();
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        if (checkAdjacentPair(PIPE) && current + 2 < tokens.size()
                && tokens.get(current + 2).type() == RBRACE) {
            advance(); advance(); advance();
            return new Ast.ObjectExpr(fields, Ast.ObjectKind.RECORD, List.of());
        }
        if (check(RBRACE)) {
            if (!explicit) throw error(peek(), "E_LITERAL_KIND: empty anonymous braces require explicit Record syntax");
            advance();
            return new Ast.ObjectExpr(fields, Ast.ObjectKind.RECORD, List.of());
        }
        do {
            Token label = peek();
            boolean pairEntry = false;
            if (match(ELLIPSIS)) {
                fields.add(Ast.ObjectField.spreading(parseRecordFieldValue()));
            } else {
                String name;
                if (match(COLON)) {
                    label = consume(IDENT, "expected identifier after Record capture ':'");
                    name = label.lexeme();
                    if (!names.add(name)) throw error(label, "E_DUPLICATE: duplicate Record field '" + name + "'");
                    fields.add(Ast.ObjectField.named(name, new Ast.NameExpr(name)));
                } else if (explicit && (check(STRING) || check(TEMPLATE_LITERAL) || check(LBRACKET))) {
                    name = explicitRecordKey(false);
                    if (name.isEmpty() || name.codePoints().anyMatch(Character::isISOControl))
                        throw error(label, "E_RECORD_LABEL: invalid explicit key");
                    if (!names.add(name)) throw error(label, "E_DUPLICATE: duplicate Record field '" + name + "'");
                    fields.add(Ast.ObjectField.named(name, parseRecordFieldValue()));
                } else {
                    if (!check(IDENT) && !check(STRING))
                        throw error(label, "E_LITERAL_KIND: expected named Record field or spread");
                    advance();
                    name = label.type() == STRING ? checkedQuotedRecordLabel(label) : label.lexeme();
                    if (label.type() == STRING) consume(EQUAL, "expected '=' after quoted Record field name");
                    else if (match(COLON_ASSIGN)) {
                        if (explicit) throw error(previous(), "E_LITERAL_KIND: reflective Pair storage requires checked lowering");
                        pairEntry = true;
                    }
                    else if (!match(EQUAL, COLON)) throw error(peek(), "expected '=', ':' or ':=' after Record field name");
                    if (!names.add(name)) throw error(label, "E_DUPLICATE: duplicate Record field '" + name + "'");
                    fields.add(Ast.ObjectField.named(name, parseRecordFieldValue()));
                }
            }
            if (fields.size() > 4096) throw error(label, "E_SOURCE_LIMIT: Record exceeds 4096 fields");
            if (!match(COMMA)) {
                // Lexer string/template tokens retain their start line. Refuse
                // inferred separation after decoded multiline tokens unless a
                // comma is explicit, rather than guessing an end line.
                Token last = previous();
                boolean multiline = (last.type() == STRING || last.type() == TEMPLATE_LITERAL)
                        && (last.lexeme().contains("\n") || last.lexeme().contains("\r"));
                if (pairEntry && !multiline && check(IDENT) && peek().line() > last.line()) continue;
                break;
            }
        } while (!check(RBRACE));
        consume(RBRACE, "expected '}' after Record literal (fields require commas)");
        return new Ast.ObjectExpr(fields, Ast.ObjectKind.RECORD, List.of());
    }

    /** Parse a standalone scheduling clause for compiler analysis only.
     * No task/spawn node is constructed; expression typing and lowering are separate. */
    public static PlacementSyntax<Ast.Expr> parsePlacementPreview(
            String source, PlacementSyntax.Target target) {
        Parser parser = new Parser(new Lexer(source).scan());
        PlacementSyntax<Ast.Expr> result = parser.parsePlacementClause(target);
        parser.consume(EOF, "expected end of placement clause");
        return result;
    }

    private PlacementSyntax<Ast.Expr> parsePlacementClause(PlacementSyntax.Target target) {
        if (!isContextualIdentifier("with"))
            throw error(peek(), "E_PLACEMENT_SYNTAX: expected with");
        advance();
        if (match(LBRACE)) {
            var builder = new PlacementSyntax.Builder<Ast.Expr>(target);
            if (!check(RBRACE)) {
                do {
                    if (check(RBRACE)) break; // optional trailing comma
                    Token key = consume(IDENT, "expected scheduling field");
                    PlacementSyntax.Field field;
                    try { field = builder.field(key.lexeme()); }
                    catch (IllegalArgumentException failure) { throw error(key, failure.getMessage()); }
                    consume(COLON, "expected ':' after scheduling field");
                    builder.add(field, parseExpression());
                } while (match(COMMA));
            }
            consume(RBRACE, "expected '}' after scheduling fields");
            return builder.finish();
        }
        if (match(LPAREN)) {
            Ast.Expr policy = parseExpression();
            consume(RPAREN, "expected ')' after scheduling policy");
            return PlacementSyntax.named(policy);
        }
        return PlacementSyntax.named(new Ast.NameExpr(
                consume(IDENT, "expected typed scheduling policy").lexeme()));
    }

    // Closed syntax-only shape: cannot enter executable Ast.Expr visitors.
    private void selectWorkers(Set<String> selected) {
        Token name = consume(IDENT, "E_SUPERVISOR_SELECTION: expected supervisor name");
        if (!name.lexeme().equals("workers"))
            throw error(name, "E_SUPERVISOR_SELECTION: unknown supervisor " + name.lexeme());
        if (!selected.add(name.lexeme()))
            throw error(name, "E_SPAWN_OPTION_DUPLICATE: duplicate supervisor selection");
    }

    private GroupedSpawnOptions<Ast.Expr> parseGroupedSpawnOptions(Set<String> selected) {
        advance();
        consume(LBRACE, "expected '{' after spawn with");
        List<GroupedSpawnOptions.Group<Ast.Expr>> sections = new ArrayList<>();
        var seenSections = java.util.EnumSet.noneOf(GroupedSpawnOptions.Section.class);
        while (!check(RBRACE) && !check(EOF)) {
            Token section = consume(IDENT, "expected spawn option section");
            if (section.lexeme().equals("supervisor")) {
                consume(EQUAL, "expected '=' after supervisor");
                selectWorkers(selected);
                consume(SEMICOLON, "expected ';' after supervisor selection");
                continue;
            }
            var kind = switch (section.lexeme()) {
                case "schedule" -> GroupedSpawnOptions.Section.SCHEDULE;
                case "resources" -> GroupedSpawnOptions.Section.RESOURCES;
                case "init" -> GroupedSpawnOptions.Section.INIT;
                default -> throw error(section, "E_SPAWN_OPTION_SECTION: unknown section " + section.lexeme());
            };
            if (!seenSections.add(kind))
                throw error(section, "E_SPAWN_OPTION_DUPLICATE: duplicate section " + section.lexeme());
            consume(LBRACE, "expected '{' after spawn option section");
            List<GroupedSpawnOptions.Entry<Ast.Expr>> entries = new ArrayList<>();
            java.util.Set<String> seenKeys = new java.util.HashSet<>();
            while (!check(RBRACE) && !check(EOF)) {
                if (entries.size() >= 256)
                    throw error(peek(), "E_SPAWN_OPTION_LIMIT: at most 256 entries per section in this parser profile");
                Token key = consume(IDENT, "expected spawn option key");
                String field = key.lexeme();
                if (!seenKeys.add(field))
                    throw error(key, "E_SPAWN_OPTION_DUPLICATE: duplicate key " + field);
                GroupedSpawnOptions.ScheduleKey scheduleKey = null;
                GroupedSpawnOptions.ResourceKey resourceKey = null;
                switch (kind) {
                    case SCHEDULE -> scheduleKey = switch (field) {
                        case "max_parallelism" -> GroupedSpawnOptions.ScheduleKey.MAX_PARALLELISM;
                        case "affinity" -> GroupedSpawnOptions.ScheduleKey.AFFINITY;
                        case "pool" -> GroupedSpawnOptions.ScheduleKey.POOL;
                        default -> throw error(key, "E_SPAWN_OPTION_KEY: unknown schedule key " + field);
                    };
                    case RESOURCES -> resourceKey = switch (field) {
                        case "heap_size" -> GroupedSpawnOptions.ResourceKey.HEAP_SIZE;
                        case "stack_size" -> GroupedSpawnOptions.ResourceKey.STACK_SIZE;
                        case "mailbox_capacity" -> GroupedSpawnOptions.ResourceKey.MAILBOX_CAPACITY;
                        default -> throw error(key, "E_SPAWN_OPTION_KEY: unknown resources key " + field);
                    };
                    case INIT -> { }
                }
                consume(EQUAL, "expected '=' after spawn option key");
                Ast.Expr value = parseExpression();
                entries.add(switch (kind) {
                    case SCHEDULE -> new GroupedSpawnOptions.ScheduleEntry<>(scheduleKey, value);
                    case RESOURCES -> new GroupedSpawnOptions.ResourceEntry<>(resourceKey, value);
                    case INIT -> new GroupedSpawnOptions.InitEntry<>(field, value);
                });
                consume(SEMICOLON, "expected ';' after spawn option value");
            }
            consume(RBRACE, "expected '}' after spawn option entries");
            sections.add(new GroupedSpawnOptions.Group<>(kind, entries));
        }
        consume(RBRACE, "expected '}' after grouped spawn options");
        return new GroupedSpawnOptions<>(sections);
    }

}
