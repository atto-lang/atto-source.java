package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import dev.oreslang.runtime.persistence.EventSourcedProgramV1;
import dev.oreslang.runtime.persistence.EventSourcedTypeV1;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.tools.ToolProvider;

/**
 * Compiles one event-sourced durable actor to a class file:
 *
 * <pre>
 * use namespace demo.bank;
 *
 * define durable actor NAME implements EventSourced&lt;STATE, COMMAND, EVENT&gt;, Publishes&lt;STATE, EVENT, EFFECT&gt; as
 *   state { let STATE FIELD = VALUE; }
 *   pure decide(STATE s, COMMAND c): Result&lt;Array&lt;EVENT&gt;, string&gt; { ... }
 *   pure apply_event(STATE s, EVENT e): STATE { ... }
 *   pure effects(STATE after, EVENT e): Array&lt;EFFECT&gt; { ... }
 * end
 * </pre>
 *
 * Publishes and effects are optional, and go together. STATE, COMMAND, EVENT and EFFECT
 * are int, bool, string, or a record or enum that the same file defines, with int, bool
 * and string fields.
 *
 * The namespace is stored with every actor. It is written in the file and not taken
 * from the folder, because moving the file would then lose the data.
 *
 * The ordinary checker types everything. The lowering then admits only
 * parameters, const locals, if, match on an enum, return, record and enum values,
 * field reads, checked int arithmetic, comparisons and boolean operators. It has
 * no calls, so no function can perform an effect. Everything else is
 * rejected; nothing falls back to an interpreter.
 */
public final class EventSourcedActorSourceV1 {
    public static final String CLASS_NAME = "AttoEventSourcedActorV1";
    /** Change this if the same generated code would ever compute a different state. */
    private static final String REPLAY_VERSION = "atto-replay-v2";
    private static final String INITIAL = "initial_state";
    private static final int MAX_SOURCE = 65536;
    private static final int MAX_NAME = 48;
    private static final int MAX_NAMESPACE = 128;
    private static final int MAX_EVENTS = 256; // Effects too.
    private static final int MAX_NESTING = 64;
    private static final EventSourcedTypeV1 INT = EventSourcedTypeV1.INT, BOOL = EventSourcedTypeV1.BOOL,
        STRING = EventSourcedTypeV1.STRING;

    private EventSourcedActorSourceV1() {}

    /** The constant is null unless the value is an int known at compile time. */
    private record Local(EventSourcedTypeV1 type, Long constant) {}
    private record Method(String name, int from, int to) {}
    /** The effect is null if the actor publishes nothing. The header ends where the namespace does. */
    private record Actor(String namespace, int header, boolean open, String name, String state, String command, String event,
                         String effect, String field, int from, int to, Method initial, List<Method> methods) {}

    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_EVENT_SOURCED_ACTOR: " + why);
    }

    /** Checks the source and writes the class file into a folder. */
    public static Path compile(String source, Path folder) throws IOException {
        String java = emitJava(source);
        var javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) throw deny("a full JDK with javac is required at build time");
        Files.createDirectories(folder);
        Path file = folder.resolve(CLASS_NAME + ".java");
        Files.writeString(file, java, StandardCharsets.UTF_8);
        String runtime;
        try {
            runtime = Path.of(EventSourcedProgramV1.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).toString();
        } catch (URISyntaxException error) { throw new IOException(error); }
        var diagnostics = new java.io.ByteArrayOutputStream();
        int exit = javac.run(null, diagnostics, diagnostics, "-g:none", "-proc:none",
            "-cp", runtime, "-d", folder.toString(), file.toString());
        if (exit != 0) throw deny("generated code failed verification: "
            + diagnostics.toString(StandardCharsets.UTF_8));
        return folder.resolve(CLASS_NAME + ".class");
    }

    /** Compiles an actor for the program that is running now. This needs a full JDK. */
    public static EventSourcedProgramV1 compile(String source) throws IOException {
        Path folder = Files.createTempDirectory("atto-actor-");
        try {
            byte[] code = Files.readAllBytes(compile(source, folder));
            return (EventSourcedProgramV1) new ClassLoader(EventSourcedActorSourceV1.class.getClassLoader()) {
                Class<?> define() { return defineClass(CLASS_NAME, code, 0, code.length); }
            }.define().getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException error) { throw new IllegalStateException(error); }
        finally {
            try (var files = Files.list(folder)) { for (Path file : files.toList()) Files.delete(file); }
            Files.delete(folder);
        }
    }

    /** Loads a class file that compile() wrote earlier. The folder must be trusted. */
    public static EventSourcedProgramV1 load(Path folder) throws ReflectiveOperationException, IOException {
        // The loader stays open because the program is used for the owner's lifetime.
        var loader = new URLClassLoader(new URL[] {folder.toUri().toURL()},
            EventSourcedActorSourceV1.class.getClassLoader());
        return (EventSourcedProgramV1) loader.loadClass(CLASS_NAME).getDeclaredConstructor().newInstance();
    }

    public static String emitJava(String source) { return analyze(source).java(); }

    private record Analysis(Actor actor, Map<String, EventSourcedTypeV1> types, String java) {}

    private static Analysis analyze(String source) {
        Objects.requireNonNull(source);
        if (source.length() > MAX_SOURCE) throw deny("source is larger than " + MAX_SOURCE + " characters");
        Actor actor = new Reader(source).actor();
        Map<String, EventSourcedTypeV1> types = new HashMap<>(Map.of("int", INT, "bool", BOOL, "string", STRING));
        Map<String, Ast.FunctionDecl> functions = new HashMap<>();
        for (Ast.Decl declaration : check(source, actor)) {
            if (declaration instanceof Ast.EnumDecl enumeration) define(types, enumeration.name(), enumType(enumeration));
            else if (declaration instanceof Ast.TypeAliasDecl alias && alias.genericParameters().isEmpty())
                define(types, alias.name(), EventSourcedTypeV1.parse("record\n" + fields(alias.name(), alias.target()) + "\n"));
            else if (declaration instanceof Ast.FunctionDecl function
                    && Set.of(INITIAL, "decide", "apply_event", "effects").contains(function.name())
                    && functions.put(function.name(), function) == null) continue;
            else throw deny("only records and enums can be defined next to the actor");
        }
        boolean publishes = actor.effect() != null;
        for (String name : List.of(actor.state(), actor.command(), actor.event(), publishes ? actor.effect() : "int"))
            if (!types.containsKey(name)) throw deny("define the type " + name + " as a record or enum in this file");
        Lowering initial = new Lowering(types, functions.get(INITIAL), actor.state(), List.of());
        Lowering decide = new Lowering(types, functions.get("decide"),
            new Ast.TypeRef("Result", List.of(array(actor.event()), Ast.TypeRef.simple("string")), false),
            List.of(actor.state(), actor.command()));
        Lowering apply = new Lowering(types, functions.get("apply_event"), actor.state(),
            List.of(actor.state(), actor.event()));
        String effects = publishes ? """
                public EventSourcedTypeV1 effectType() { return EventSourcedTypeV1.parse(%s); }
                public java.util.List<Object> effects(Object p0, Object p1) {
            %s    }
            """.formatted(quote(types.get(actor.effect()).text()), new Lowering(types, functions.get("effects"),
                array(actor.effect()), List.of(actor.state(), actor.event())).body()) : "";
        EventSourcedTypeV1 state = types.get(actor.state());
        String start = initial.body(), fold = apply.body();
        String rules = HexFormat.of().formatHex(EventSourcedTypeV1.sha256(
            REPLAY_VERSION + "\n" + state.text() + "\n" + types.get(actor.event()).text() + "\n" + start + "\n" + fold));
        return new Analysis(actor, types, """
            import dev.oreslang.runtime.persistence.EventSourcedProgramV1;
            import dev.oreslang.runtime.persistence.EventSourcedTypeV1;
            import dev.oreslang.runtime.persistence.EventSourcedValueV1;
            public final class %s implements EventSourcedProgramV1 {
                public String namespace() { return "%s"; }
                public String actorType() { return "%s"; }
                public EventSourcedTypeV1 stateType() { return EventSourcedTypeV1.parse(%s); }
                public EventSourcedTypeV1 commandType() { return EventSourcedTypeV1.parse(%s); }
                public EventSourcedTypeV1 eventType() { return EventSourcedTypeV1.parse(%s); }
                public byte[] replayRules() { return java.util.HexFormat.of().parseHex("%s"); }
                public Object initialState() {
            %s    }
                public Decision decide(Object p0, Object p1) {
            %s    }
                public Object applyEvent(Object p0, Object p1) {
            %s    }
            %s}
            """.formatted(CLASS_NAME, actor.namespace(), actor.name() + "." + actor.field(), quote(state.text()),
                quote(types.get(actor.command()).text()), quote(types.get(actor.event()).text()),
                rules, start, decide.body(), fold, effects));
    }

    /** The newest answers of callers(), because every step of a build parses the source again. */
    private static final Map<String, String> CALLERS = new java.util.LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 64; }
    };

    /** True if the file has an event-sourced actor, which is compiled by itself. */
    public static boolean has(String source) {
        if (!source.contains("EventSourced")) return false;
        List<Token> tokens = new Lexer(source).scan();
        for (int i = 0; i + 3 < tokens.size(); i++)
            if (word(tokens.get(i), "actor") && word(tokens.get(i + 2), "implements") && word(tokens.get(i + 3), "EventSourced")) return true;
        return false;
    }
    private static boolean word(Token token, String word) { return token.type() != Token.Type.STRING && token.lexeme().equals(word); }

    /**
     * What a file with an event-sourced actor offers to the files that import it: a class with
     * the same name, which names one actor, and makes commands for it and questions for its state
     * (atto-spec, architecture/actor-transactions-v1.md). The library file std.distributed.transaction
     * sends them. Any other source stays as it is. The rules are those of
     * event_sourced_calls.rs in atto-source.cranelift: change them together.
     */
    public static String callers(String source) {
        if (!has(source)) return source;
        synchronized (CALLERS) {
            String known = CALLERS.get(source);
            if (known == null) CALLERS.put(source, known = callers(source, analyze(source)));
            return known;
        }
    }

    private static String callers(String source, Analysis analysis) {
        Actor actor = analysis.actor();
        String name = actor.name(), command = actor.command(), visible = actor.open() ? "pub " : "";
        EventSourcedTypeV1 type = analysis.types().get(command);
        if (actor.effect() != null)
            throw new IllegalArgumentException("E_EVENT_SOURCED_CALL: " + name + " publishes messages, and only a host program can send those so far");
        if (type.isRecord())
            throw new IllegalArgumentException("E_EVENT_SOURCED_CALL: " + name + " takes the record " + command + "; a program can send only commands of an enum, int, bool or string");
        StringBuilder out = new StringBuilder("use namespace " + actor.namespace()
            + ";\nimport module transaction as atto_transaction from std.distributed.transaction;\n");
        StringBuilder arms = new StringBuilder();
        if (type.isEnum()) {
            if (actor.open() && !isPublic(source, "enum", command))
                throw new IllegalArgumentException("E_EVENT_SOURCED_CALL: " + name + " is public, so its commands must be too: define pub enum " + command);
            arms.append("    do match atto_command over\n");
            int cases = 0;
            for (EventSourcedTypeV1.Case one : type.cases()) {
                String number = "" + ++cases;
                arms.append("      on ").append(command).append('.').append(one.name()).append(braces(one.fields().stream().map(EventSourcedTypeV1.Field::name).toList()))
                    .append(" -> { ").append(made(number.length() + ":" + number, one.fields())).append(" }\n");
            }
            arms.append("    end\n");
            out.append(shown(visible, command, type));
        } else arms.append("    ").append(made("", List.of(new EventSourcedTypeV1.Field("atto_command", type)))).append('\n');
        String stored = name + "." + actor.field();
        String to = actor.namespace().length() + ":" + actor.namespace() + stored.length() + ":" + stored;
        StringBuilder state = new StringBuilder();
        state(source, actor, analysis.types().get(actor.state()), to, out, state);
        return out.append("""
            define %sclass %s as
              val String atto_key;
              pub static fnc ref_for(String key): %s { return new %s(key); }
              pub fnc command(%s atto_command): atto_transaction.ActorCommand {
                const atto_to = "%s" + atto_transaction.item(self.atto_key);
            %s  }
            %send
            """.formatted(visible, name, name, name, type.isEnum() ? command : shown(type), to, arms, state)).toString();
    }

    /**
     * Adds the type of the state for the importers, and the method that asks for it. It adds
     * nothing if the actor is public and its state is not.
     */
    private static void state(String source, Actor actor, EventSourcedTypeV1 type, String to, StringBuilder out, StringBuilder method) {
        String visible = actor.open() ? "pub " : "", name = type.cases().isEmpty() ? shown(type) : actor.state();
        StringBuilder made = new StringBuilder();
        if (type.cases().isEmpty()) made.append("  return ").append(read("atto_text", type)).append(";\n");
        else {
            if (actor.open() && !isPublic(source, type.isRecord() ? "record" : "enum", name)) return;
            made.append("  const atto_parts = atto_transaction.items(atto_text);\n");
            if (type.isRecord()) {
                // A class, because programs have no records. Nobody can change its fields.
                out.append("define ").append(visible).append("class ").append(name).append(" as\n");
                List<String> values = new ArrayList<>();
                for (EventSourcedTypeV1.Field field : type.cases().get(0).fields()) {
                    out.append("  pub val ").append(shown(field.type())).append(' ').append(field.name()).append(";\n");
                    values.add(read("atto_parts.get(" + values.size() + ")", field.type()));
                }
                out.append("end\n");
                made.append("  return new ").append(name).append('(').append(String.join(", ", values)).append(");\n");
            } else {
                out.append(shown(visible, name, type));
                int cases = 0;
                for (EventSourcedTypeV1.Case one : type.cases()) {
                    List<String> values = new ArrayList<>();
                    for (EventSourcedTypeV1.Field field : one.fields())
                        values.add(field.name() + ": " + read("atto_parts.get(" + (values.size() + 1) + ")", field.type()));
                    String value = name + "." + one.name() + braces(values) + ";";
                    // The runtime gives no other number.
                    made.append(++cases == type.cases().size() ? "  return " + value + "\n"
                        : "  if atto_parts.get(0) == \"" + cases + "\" do return " + value + " fi\n");
                }
            }
        }
        out.append("fnc atto_state(String atto_text): ").append(name).append(" {\n").append(made).append("}\n");
        method.append("""
              pub fnc state(): atto_transaction.ActorState<%s> {
                return new atto_transaction.ActorState<%s>("%s" + atto_transaction.item(self.atto_key), atto_state);
              }
            """.formatted(name, name, to));
    }

    private static String read(String text, EventSourcedTypeV1 type) {
        return type.equals(INT) ? "atto_transaction.number(" + text + ")" : type.equals(BOOL) ? text + " == \"true\"" : text;
    }

    /** Whether the file has "define pub KIND NAME" or "pub define KIND NAME". */
    private static boolean isPublic(String source, String kind, String name) {
        List<Token> tokens = new Lexer(source).scan();
        for (int i = 2; i + 1 < tokens.size(); i++)
            if (word(tokens.get(i), kind) && word(tokens.get(i + 1), name)
                    && (word(tokens.get(i - 1), "pub") && word(tokens.get(i - 2), "define") || word(tokens.get(i - 1), "define") && word(tokens.get(i - 2), "pub"))) return true;
        return false;
    }
    private static String braces(List<String> parts) { return parts.isEmpty() ? "" : " { " + String.join(", ", parts) + " }"; }
    private static String shown(String visible, String name, EventSourcedTypeV1 type) {
        return "define " + visible + "enum " + name + " { " + String.join(", ", type.cases().stream().map(one ->
            one.name() + braces(one.fields().stream().map(field -> field.name() + ": " + shown(field.type())).toList())).toList()) + " }\n";
    }
    private static String shown(EventSourcedTypeV1 type) { return type.equals(STRING) ? "String" : type.text(); }

    /** The command as text: the actor, the number of the case, and its fields in stored order, each with its length. */
    private static String made(String number, List<EventSourcedTypeV1.Field> fields) {
        StringBuilder text = new StringBuilder("return new atto_transaction.ActorCommand(atto_to + \"" + number + "\"");
        for (EventSourcedTypeV1.Field field : fields)
            text.append(" + atto_transaction.item(").append(field.type().equals(STRING) ? field.name() : "to_string(" + field.name() + ")").append(')');
        return text.append(");").toString();
    }

    private static Ast.TypeRef array(String element) {
        return new Ast.TypeRef("Array", List.of(Ast.TypeRef.simple(element)), false);
    }

    /**
     * Runs the ordinary checker on the whole file. The parser does not know this
     * actor form, so its bodies become free functions on their own lines. The
     * namespace is left out, because the checker needs no name for a single file.
     */
    private static List<Ast.Decl> check(String source, Actor actor) {
        StringBuilder plain = new StringBuilder();
        blank(plain, source, 0, actor.header());
        plain.append(source, actor.header(), actor.from());
        int at = actor.from();
        List<Method> parts = new ArrayList<>(List.of(actor.initial()));
        parts.addAll(actor.methods());
        for (Method part : parts) {
            blank(plain, source, at, part.from());
            String text = source.substring(part.from(), part.to());
            plain.append("fnc ").append(part == actor.initial()
                ? INITIAL + "(): " + actor.state() + " { return " + text + " }" : text);
            at = part.to();
        }
        blank(plain, source, at, actor.to());
        Ast.Program program = OresCompiler.parseAndTypeCheckStrictAtto(plain + source.substring(actor.to()));
        if (program.modules().size() != 1 || !program.imports().isEmpty())
            throw deny("the file cannot have imports or modules");
        return program.modules().get(0).declarations();
    }

    private static void blank(StringBuilder out, String source, int from, int to) {
        for (int i = from; i < to; i++) out.append(source.charAt(i) == '\n' ? '\n' : ' ');
    }

    private static void define(Map<String, EventSourcedTypeV1> types, String name, EventSourcedTypeV1 type) {
        if (types.put(name, type) != null) throw deny("the type " + name + " is defined twice");
    }

    private static EventSourcedTypeV1 enumType(Ast.EnumDecl enumeration) {
        if (!enumeration.genericParameters().isEmpty())
            throw deny("generic enum " + enumeration.name() + " is not supported in an event-sourced actor");
        StringBuilder text = new StringBuilder("enum\n");
        for (Ast.EnumCase one : enumeration.cases())
            text.append(one.name()).append('{')
                .append(one.payload() == null ? "" : fields(enumeration.name() + "." + one.name(), one.payload()))
                .append("}\n");
        return EventSourcedTypeV1.parse(text.toString());
    }

    private static String fields(String owner, Ast.TypeRef shape) {
        List<String> fields = new ArrayList<>();
        for (Ast.TypeRef field : shape.arguments()) {
            String type = field.arguments().size() == 1 ? field.arguments().get(0).name() : "";
            if (!shape.name().equals("$readonly_record$") || !field.name().startsWith("$field$")
                    || !field.arguments().equals(List.of(Ast.TypeRef.simple(type)))
                    || !Set.of("int", "bool", "string").contains(type))
                throw deny(owner + " can only have named int, bool and string fields");
            fields.add(field.name().substring("$field$".length()) + ":" + type);
        }
        if (fields.isEmpty()) throw deny(owner + " can only have named int, bool and string fields");
        // By name, so changing the order in the source does not change stored data.
        fields.sort(null);
        return String.join(",", fields);
    }

    private static String quote(String text) {
        StringBuilder quoted = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') quoted.append('\\').append(c);
            // Octal, because javac reads a Unicode escape for a line break as a real one.
            else if (c < 32) quoted.append("\\%03o".formatted((int) c));
            else if (c < 127) quoted.append(c);
            else quoted.append("\\u%04x".formatted((int) c));
        }
        return quoted.append('"').toString();
    }

    /** Reads the actor's outline. Bodies and other declarations are left to the ordinary parser. */
    private static final class Reader {
        private final String source;
        private final List<Token> tokens;
        private final int[] lineStarts;
        private int next;

        Reader(String source) {
            this.source = source;
            this.tokens = new Lexer(source).scan();
            List<Integer> starts = new ArrayList<>(List.of(0));
            for (int i = 0; i < source.length(); i++) if (source.charAt(i) == '\n') starts.add(i + 1);
            lineStarts = starts.stream().mapToInt(Integer::intValue).toArray();
        }

        private Token peek() { return tokens.get(Math.min(next, tokens.size() - 1)); }
        private int offset(Token token) { return lineStarts[token.line() - 1] + token.column() - 1; }
        private IllegalArgumentException unexpected(String wanted) {
            Token t = peek();
            return deny("at " + t.line() + ":" + t.column() + ": expected " + wanted);
        }
        private boolean at(String word) {
            Token t = peek();
            return t.type() != Token.Type.STRING && t.type() != Token.Type.TEMPLATE_LITERAL
                && t.type() != Token.Type.SYMBOL_LITERAL && t.lexeme().equals(word);
        }
        private boolean accept(String word) {
            if (!at(word)) return false;
            next++;
            return true;
        }
        private void expect(String... words) {
            for (String word : words) if (!accept(word)) throw unexpected("'" + word + "'");
        }
        private String name() {
            Token t = peek();
            if (t.type() != Token.Type.IDENT || !t.lexeme().matches("[A-Za-z_][A-Za-z0-9_]*")
                    || t.lexeme().length() > MAX_NAME)
                throw unexpected("a name of at most " + MAX_NAME + " characters");
            next++;
            return t.lexeme();
        }

        /** Moves to "define [pub] durable actor" outside any braces. */
        private boolean findActor() {
            int depth = 0;
            for (; peek().type() != Token.Type.EOF; next++) {
                if (peek().type() == Token.Type.LBRACE) depth++;
                if (peek().type() == Token.Type.RBRACE) depth--;
                if (depth != 0 || !at("define")) continue;
                int start = next++;
                accept("pub");
                boolean found = at("durable");
                next = start;
                if (found) return true;
            }
            return false;
        }

        private String namespace() {
            if (!accept("use") || !accept("namespace") || at(";"))
                throw deny("start the file with its namespace, such as 'use namespace demo.bank;'. It is stored with every actor");
            StringBuilder namespace = new StringBuilder(name());
            if (Set.of("atto", "core", "alloc", "std").contains(namespace.toString()))
                throw deny("the namespace " + namespace + " is reserved");
            while (accept(".")) namespace.append('.').append(name());
            if (namespace.length() > MAX_NAMESPACE) throw deny("a namespace has at most " + MAX_NAMESPACE + " bytes");
            expect(";");
            return namespace.toString();
        }

        Actor actor() {
            String namespace = namespace();
            int header = offset(tokens.get(next - 1)) + 1;
            if (!findActor()) throw deny("expected one 'define durable actor'");
            int from = offset(peek());
            expect("define");
            boolean open = accept("pub");
            expect("durable", "actor");
            String name = name();
            expect("implements", "EventSourced", "<");
            String state = name();
            expect(",");
            String command = name();
            expect(",");
            String event = name();
            expect(">");
            String effect = null;
            if (accept(",")) {
                expect("Publishes", "<", state, ",", event, ",");
                effect = name();
                expect(">");
            }
            expect("as", "state", "{", "let", state);
            String field = name();
            if (!accept("=")) expect(":");
            int start = offset(peek());
            for (int depth = 1; depth > 0; next++) {
                if (peek().type() == Token.Type.EOF) throw unexpected("'}'");
                if (peek().type() == Token.Type.LBRACE) depth++;
                if (peek().type() == Token.Type.RBRACE) depth--;
            }
            String value = source.substring(start, offset(tokens.get(next - 1))).stripTrailing();
            Method initial = new Method(INITIAL, start, start + value.length());
            if (!value.endsWith(";")) throw deny("the state value must end with ';'");
            List<Method> methods = new ArrayList<>();
            while (!at("end")) methods.add(method(methods));
            int to = offset(peek()) + "end".length();
            next++;
            List<String> defined = methods.stream().map(Method::name).toList();
            if (!defined.containsAll(List.of("decide", "apply_event"))) throw deny(name + " must define both decide and apply_event");
            if (effect != null && !defined.contains("effects")) throw deny(name + " must define effects, because it implements Publishes");
            if (effect == null && defined.contains("effects")) throw deny("effects needs 'Publishes<" + state + ", " + event + ", Effect>'");
            if (findActor()) throw unexpected("only one durable actor in the file");
            return new Actor(namespace, header, open, name, state, command, event, effect, field, from, to, initial, methods);
        }

        private Method method(List<Method> earlier) {
            accept("pure");
            int from = offset(peek());
            String name = at("decide") || at("apply_event") || at("effects") ? name() : "";
            if (name.isEmpty()) throw unexpected("decide, apply_event, effects or 'end'");
            if (earlier.stream().anyMatch(m -> m.name().equals(name))) throw deny("duplicate method " + name);
            while (!at("{")) {
                if (peek().type() == Token.Type.EOF || at("end")) throw unexpected("a method body in braces");
                next++;
            }
            int depth = 0;
            do {
                if (peek().type() == Token.Type.EOF) throw unexpected("'}'");
                if (peek().type() == Token.Type.LBRACE) depth++;
                if (peek().type() == Token.Type.RBRACE) depth--;
                next++;
            } while (depth > 0);
            return new Method(name, from, offset(tokens.get(next - 1)) + 1);
        }
    }

    /** Turns one checked function into Java that uses only immutable values. */
    private static final class Lowering {
        private final Map<String, EventSourcedTypeV1> types;
        private final Ast.FunctionDecl function;
        private final Ast.TypeRef result;
        private final StringBuilder out = new StringBuilder();
        private int nesting, matches;

        Lowering(Map<String, EventSourcedTypeV1> types, Ast.FunctionDecl function, String result, List<String> parameters) {
            this(types, function, Ast.TypeRef.simple(result), parameters);
        }

        Lowering(Map<String, EventSourcedTypeV1> types, Ast.FunctionDecl function, Ast.TypeRef result,
                 List<String> parameters) {
            this.types = types;
            this.function = function;
            this.result = result;
            boolean exact = !function.async() && !function.suspends() && !function.generator()
                && function.annotations().isEmpty() && function.genericParameters().isEmpty()
                && function.parameters().size() == parameters.size() && function.returnType().equals(result);
            for (int i = 0; exact && i < parameters.size(); i++) {
                Ast.Param parameter = function.parameters().get(i);
                exact = parameter.equals(new Ast.Param(Ast.TypeRef.simple(parameters.get(i)), parameter.name()));
            }
            if (!exact) throw refuse("expected (" + String.join(", ", parameters) + "): " + show(result));
        }

        private static String show(Ast.TypeRef type) {
            return type.name() + (type.arguments().isEmpty() ? "" : "<" + String.join(", ",
                type.arguments().stream().map(Lowering::show).toList()) + ">");
        }
        private IllegalArgumentException refuse(String why) { return deny(function.name() + ": " + why); }
        private static String local(String name) { return "v_" + name; }

        String body() {
            Map<String, Local> locals = new HashMap<>();
            for (int i = 0; i < function.parameters().size(); i++) {
                Ast.Param parameter = function.parameters().get(i);
                EventSourcedTypeV1 type = types.get(parameter.type().name());
                bind(parameter.name(), new Local(type, null), "(" + boxed(type) + ") p" + i, locals);
            }
            if (!block(function.body(), locals)) throw refuse("every path must return a value");
            return out.toString();
        }

        private static String java(EventSourcedTypeV1 type) {
            return type.equals(INT) ? "long" : type.equals(BOOL) ? "boolean" : boxed(type);
        }
        private static String boxed(EventSourcedTypeV1 type) {
            return type.equals(INT) ? "Long" : type.equals(BOOL) ? "Boolean" : type.equals(STRING) ? "String"
                : "EventSourcedValueV1";
        }

        private void bind(String name, Local value, String code, Map<String, Local> locals) {
            if (locals.put(name, value) != null || types.containsKey(name))
                throw refuse("local '" + name + "' hides another name");
            out.append("final ").append(java(value.type())).append(' ').append(local(name)).append(" = ")
                .append(code).append(";\n");
        }

        /** Returns true when the block always returns. */
        private boolean block(List<Ast.Stmt> statements, Map<String, Local> outer) {
            if (++nesting > MAX_NESTING) throw refuse("nested too deeply");
            Map<String, Local> locals = new HashMap<>(outer);
            boolean returned = false;
            for (Ast.Stmt statement : statements) {
                if (returned) throw refuse("code after a return can never run");
                returned = statement(statement, locals);
            }
            nesting--;
            return returned;
        }

        private boolean statement(Ast.Stmt statement, Map<String, Local> locals) {
            if (statement instanceof Ast.ReturnStmt returned) {
                if (returned.value() instanceof Ast.MatchExpr match) {
                    List<Ast.MatchArm> arms = new ArrayList<>();
                    for (Ast.MatchValueArm arm : match.arms()) {
                        List<Ast.Stmt> body = new ArrayList<>(arm.prefixStatements());
                        body.add(new Ast.ReturnStmt(arm.value()));
                        arms.add(new Ast.MatchArm(arm.pattern(), arm.guard(), body));
                    }
                    return match(match.subject(), arms, locals);
                }
                out.append("return ").append(switch (result.name()) {
                    case "Result" -> decision(returned.value(), locals);
                    case "Array" -> "java.util.List.of(" + list(returned.value(), result, locals) + ")";
                    default -> value(returned.value(), types.get(result.name()), locals);
                }).append(";\n");
                return true;
            }
            if (statement instanceof Ast.BindingStmt binding && binding.kind() == Ast.BindingKind.CONST
                    && binding.initializer() != null) {
                EventSourcedTypeV1 type = binding.declaredType() == null ? type(binding.initializer(), locals)
                    : binding.declaredType().equals(Ast.TypeRef.simple(binding.declaredType().name()))
                        ? types.get(binding.declaredType().name()) : null;
                if (type == null) throw refuse("local '" + binding.name() + "' has an unsupported type");
                bind(binding.name(), new Local(type, type.equals(INT) ? constant(binding.initializer(), locals) : null),
                    value(binding.initializer(), type, locals), locals);
                return false;
            }
            if (statement instanceof Ast.MatchStmt match) return match(match.subject(), match.arms(), locals);
            if (statement instanceof Ast.IfStmt choice) {
                boolean all = !choice.elseBody().isEmpty();
                String keyword = "if (";
                for (Ast.IfBranch branch : choice.branches()) {
                    out.append(keyword).append(value(branch.condition(), BOOL, locals)).append(") {\n");
                    all &= block(branch.body(), locals);
                    out.append("}");
                    keyword = " else if (";
                }
                if (!choice.elseBody().isEmpty()) {
                    out.append(" else {\n");
                    all &= block(choice.elseBody(), locals);
                    out.append("}");
                }
                out.append("\n");
                return all;
            }
            throw refuse("only const, if, match and return are supported, not " + statement.getClass().getSimpleName());
        }

        /** Every case must be covered once, so a case added later cannot be forgotten. */
        private boolean match(Ast.Expr matched, List<Ast.MatchArm> arms, Map<String, Local> locals) {
            EventSourcedTypeV1 type = type(matched, locals);
            if (!type.isEnum()) throw refuse("match needs an enum value");
            String subject = "m" + ++matches;
            out.append("final EventSourcedValueV1 ").append(subject).append(" = ").append(value(matched, type, locals))
                .append(";\n");
            Set<String> covered = new HashSet<>();
            boolean all = true, rest = false;
            for (Ast.MatchArm arm : arms) {
                if (arm.guard() != null) throw refuse("a match arm cannot have a guard");
                if (rest) throw refuse("a match arm after the default can never run");
                if (!covered.isEmpty()) out.append(" else ");
                Map<String, Local> inner = new HashMap<>(locals);
                if (arm.pattern() instanceof Ast.WildcardPattern) {
                    rest = true;
                    out.append("{\n");
                } else {
                    if (!(arm.pattern() instanceof Ast.ConstructorPattern pattern)) throw refuse("unsupported pattern");
                    EventSourcedTypeV1.Case one = type.named(
                        pattern.constructor().substring(pattern.constructor().lastIndexOf('.') + 1));
                    if (one == null || !covered.add(one.name()))
                        throw refuse("unknown or repeated case " + pattern.constructor());
                    out.append("if (").append(subject).append(".name().equals(").append(quote(one.name())).append(")) {\n");
                    for (Ast.Pattern argument : pattern.arguments()) {
                        if (!(argument instanceof Ast.RecordPattern fields)) throw refuse("unsupported pattern");
                        for (Ast.RecordFieldPattern field : fields.fields()) {
                            int index = one.field(field.name());
                            if (index < 0) throw refuse("case " + one.name() + " has no field " + field.name());
                            if (field.value() instanceof Ast.WildcardPattern) continue;
                            if (!(field.value() instanceof Ast.BindingPattern name)) throw refuse("unsupported pattern");
                            EventSourcedTypeV1 read = one.fields().get(index).type();
                            bind(name.name(), new Local(read, null), read(subject, read, index), inner);
                        }
                    }
                }
                all &= block(arm.body(), inner);
                out.append("}");
            }
            if (!rest) {
                if (covered.size() != type.cases().size()) throw refuse("match must cover every case");
                out.append(" else { throw new IllegalStateException(\"UNKNOWN_CASE\"); }");
            }
            out.append("\n");
            return all;
        }

        private static String read(String value, EventSourcedTypeV1 type, int index) {
            return value + "." + type.text() + "At(" + index + ")";
        }

        private String decision(Ast.Expr expression, Map<String, Local> locals) {
            if (expression instanceof Ast.CallExpr call && call.arguments().size() == 1
                    && call.callee() instanceof Ast.NameExpr callee) {
                Ast.Expr argument = call.arguments().get(0);
                if (callee.name().equals("Err")) return "Decision.err(" + value(argument, STRING, locals) + ")";
                if (callee.name().equals("Ok") && argument instanceof Ast.ListExpr)
                    return "Decision.ok(" + list(argument, result.arguments().get(0), locals) + ")";
            }
            throw refuse("return Ok([event, ...]) or Err(reason)");
        }
        private String list(Ast.Expr expression, Ast.TypeRef array, Map<String, Local> locals) {
            if (!(expression instanceof Ast.ListExpr list)) throw refuse("return [value, ...]");
            if (list.elements().size() > MAX_EVENTS) throw refuse("more than " + MAX_EVENTS + " values");
            List<String> values = new ArrayList<>();
            for (Ast.Expr value : list.elements()) values.add(value(value, types.get(array.arguments().get(0).name()), locals));
            return String.join(", ", values);
        }

        /** The case that Type.Case names, or null if the expression is something else. */
        private EventSourcedTypeV1.Case enumCase(Ast.Expr expression, Map<String, Local> locals) {
            if (!(expression instanceof Ast.MemberExpr member) || !(member.receiver() instanceof Ast.NameExpr owner)
                    || locals.containsKey(owner.name()) || !types.containsKey(owner.name())
                    || !types.get(owner.name()).isEnum()) return null;
            EventSourcedTypeV1.Case one = types.get(owner.name()).named(member.member());
            if (one == null) throw refuse(owner.name() + " has no case " + member.member());
            return one;
        }

        private EventSourcedTypeV1 type(Ast.Expr expression, Map<String, Local> locals) {
            if (expression instanceof Ast.LiteralExpr literal) {
                if (literal.value() instanceof Boolean) return BOOL;
                if (literal.value() instanceof Integer || literal.value() instanceof Long) return INT;
                if (literal.value() instanceof String) return STRING;
            }
            if (expression instanceof Ast.NameExpr name && locals.containsKey(name.name()))
                return locals.get(name.name()).type();
            if (expression instanceof Ast.UnaryExpr unary) return unary.operator().equals("!") ? BOOL : INT;
            if (expression instanceof Ast.BinaryExpr binary)
                return switch (binary.operator()) { case "+", "-", "*" -> INT; default -> BOOL; };
            Ast.Expr named = expression instanceof Ast.CallExpr call ? call.callee() : expression;
            if (enumCase(named, locals) != null)
                return types.get(((Ast.NameExpr) ((Ast.MemberExpr) named).receiver()).name());
            if (expression instanceof Ast.MemberExpr member) {
                EventSourcedTypeV1 record = type(member.receiver(), locals);
                int index = record.isRecord() ? record.cases().get(0).field(member.member()) : -1;
                if (index >= 0) return record.cases().get(0).fields().get(index).type();
            }
            if (expression instanceof Ast.ObjectExpr) throw refuse("declare the type of a local record");
            throw refuse("unsupported value " + expression.getClass().getSimpleName());
        }

        private String value(Ast.Expr expression, EventSourcedTypeV1 wanted, Map<String, Local> locals) {
            if (++nesting > MAX_NESTING) throw refuse("nested too deeply");
            String code;
            if (expression instanceof Ast.ObjectExpr object && wanted.isRecord())
                code = construct(wanted.cases().get(0), object, locals);
            else {
                if (!type(expression, locals).equals(wanted)) throw refuse("expected " + wanted.text().replace('\n', ' ').strip());
                code = operation(expression, wanted, locals);
            }
            if (wanted.equals(INT)) constant(expression, locals);
            nesting--;
            return code;
        }

        /** The order of the fields in the source has no effect, because values are pure. */
        private String construct(EventSourcedTypeV1.Case one, Ast.ObjectExpr object, Map<String, Local> locals) {
            if (object.kind() != Ast.ObjectKind.RECORD) throw refuse("unsupported record form");
            Map<String, Ast.Expr> given = new HashMap<>();
            for (Ast.ObjectField field : object.fields())
                if (field.spread() || one.field(field.name()) < 0 || given.put(field.name(), field.value()) != null)
                    throw refuse("unexpected field '" + field.name() + "'");
            StringBuilder code = new StringBuilder("new EventSourcedValueV1(").append(quote(one.name()));
            for (EventSourcedTypeV1.Field field : one.fields()) {
                if (!given.containsKey(field.name())) throw refuse("missing field '" + field.name() + "'");
                code.append(", ").append(value(given.get(field.name()), field.type(), locals));
            }
            return code.append(")").toString();
        }

        private String operation(Ast.Expr expression, EventSourcedTypeV1 wanted, Map<String, Local> locals) {
            if (expression instanceof Ast.LiteralExpr literal) {
                if (wanted.equals(STRING)) {
                    String text = (String) literal.value();
                    try { STRING.encode(text); }
                    catch (IllegalArgumentException error) { throw refuse("the string cannot be stored as UTF-8"); }
                    return quote(text);
                }
                return wanted.equals(BOOL) ? literal.value().toString() : ((Number) literal.value()).longValue() + "L";
            }
            if (expression instanceof Ast.NameExpr name) return local(name.name());
            if (expression instanceof Ast.CallExpr call) {
                EventSourcedTypeV1.Case one = enumCase(call.callee(), locals);
                if (call.arguments().size() != 1 || !(call.arguments().get(0) instanceof Ast.ObjectExpr object))
                    throw refuse("write " + one.name() + "({ field: value })");
                return construct(one, object, locals);
            }
            if (expression instanceof Ast.MemberExpr member) {
                EventSourcedTypeV1.Case one = enumCase(expression, locals);
                if (one != null) {
                    if (!one.fields().isEmpty()) throw refuse("case " + one.name() + " needs its fields");
                    return "new EventSourcedValueV1(" + quote(one.name()) + ")";
                }
                EventSourcedTypeV1 record = type(member.receiver(), locals);
                return read(value(member.receiver(), record, locals), wanted, record.cases().get(0).field(member.member()));
            }
            if (expression instanceof Ast.UnaryExpr unary) {
                String operand = value(unary.operand(), wanted, locals);
                return switch (unary.operator()) {
                    case "!" -> "(!" + operand + ")";
                    case "-" -> "Math.negateExact(" + operand + ")";
                    default -> throw refuse("operator '" + unary.operator() + "' is not supported");
                };
            }
            Ast.BinaryExpr binary = (Ast.BinaryExpr) expression;
            String operator = binary.valueOperator();
            EventSourcedTypeV1 operands = switch (operator) {
                case "+", "-", "*", "<", "<=", ">", ">=" -> INT;
                case "&&", "||" -> BOOL;
                case "eq", "neq" -> type(binary.left(), locals);
                default -> throw refuse("operator '" + operator + "' is not supported");
            };
            if (!operands.cases().isEmpty()) throw refuse("compare fields, not whole records or enums");
            String left = value(binary.left(), operands, locals), right = value(binary.right(), operands, locals);
            String equal = operands.equals(STRING) ? left + ".equals(" + right + ")" : "(" + left + " == " + right + ")";
            return switch (operator) {
                case "+" -> "Math.addExact(" + left + ", " + right + ")";
                case "-" -> "Math.subtractExact(" + left + ", " + right + ")";
                case "*" -> "Math.multiplyExact(" + left + ", " + right + ")";
                case "eq" -> equal;
                case "neq" -> "(!" + equal + ")";
                default -> "(" + left + " " + operator + " " + right + ")";
            };
        }

        /** Rejects a constant that overflows. Other overflow is found when the actor runs. */
        private Long constant(Ast.Expr expression, Map<String, Local> locals) {
            try {
                if (expression instanceof Ast.LiteralExpr literal && literal.value() instanceof Number number)
                    return number.longValue();
                if (expression instanceof Ast.NameExpr name) return locals.get(name.name()).constant();
                if (expression instanceof Ast.UnaryExpr unary && unary.operator().equals("-")) {
                    Long operand = constant(unary.operand(), locals);
                    return operand == null ? null : (Long) Math.negateExact(operand);
                }
                if (expression instanceof Ast.BinaryExpr binary && type(binary, locals).equals(INT)) {
                    Long left = constant(binary.left(), locals), right = constant(binary.right(), locals);
                    if (left == null || right == null) return null;
                    return switch (binary.operator()) {
                        case "+" -> Math.addExact(left, right);
                        case "-" -> Math.subtractExact(left, right);
                        default -> Math.multiplyExact(left, right);
                    };
                }
                return null;
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("E_CONST_OVERFLOW: " + function.name(), overflow);
            }
        }
    }
}
