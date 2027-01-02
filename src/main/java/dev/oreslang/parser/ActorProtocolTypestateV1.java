package dev.oreslang.parser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bounded, source-token-based protocol grammar and typed declaration IR.
 * This is a compiler preflight, NOT actor execution or a minting API for real
 * protocol capabilities. No codegen path may erase this gate.
 */
public final class ActorProtocolTypestateV1 {
    private ActorProtocolTypestateV1() { }

    public static final int MAX_PROTOCOLS = 16;
    public static final int MAX_STATES = 64;
    public static final int MAX_TRANSITIONS = 256;

    public enum Mode { UNARY, STREAM }

    public record Transition(String from, String message, String parameterType,
                             String to, Mode mode, String responseType) { }

    public record Protocol(String name, String initial, List<String> states,
                           List<String> terminalStates, List<Transition> transitions) {
        public Protocol {
            states = List.copyOf(states);
            terminalStates = List.copyOf(terminalStates);
            transitions = List.copyOf(transitions);
        }
    }

    // Declaration-scoped unary graph. This is not package-resolved identity
    // or executable authority, and stream cardinality is never erased.
    public enum Direction {
        SEND, RECEIVE;
        Direction dual() { return this == SEND ? RECEIVE : SEND; }
    }
    public sealed interface SessionNode permits StateNode, PendingNode { }
    public record StateNode(String protocol, String state) implements SessionNode { }
    public record PendingNode(StateNode from, String request) implements SessionNode { }
    public record SessionEdge(SessionNode from, Direction direction, String message, SessionNode to) { }
    public record UnaryGraph(StateNode initial, Set<StateNode> terminals, Set<SessionEdge> edges) {
        public UnaryGraph {
            terminals = Set.copyOf(terminals);
            edges = Set.copyOf(edges);
        }
        public UnaryGraph dual() {
            var result = new LinkedHashSet<SessionEdge>();
            for (var e : edges)
                result.add(new SessionEdge(e.from(), e.direction().dual(), e.message(), e.to()));
            return new UnaryGraph(initial, terminals, result);
        }
    }

    /** Build static metadata from a checked source catalog; never mint handles. */
    public static UnaryGraph unaryGraph(Catalog catalog, String protocolName) {
        var p = catalog.protocols().stream().filter(x -> x.name().equals(protocolName))
                .findFirst().orElseThrow(() -> error("E_PROTOCOL_UNKNOWN", protocolName));
        if (p.states().size() > MAX_STATES || p.transitions().size() > MAX_TRANSITIONS)
            throw error("E_PROTOCOL_LIMIT", "graph exceeds budget");
        // Public record constructors are metadata conveniences, not validation.
        // Recheck the finite graph shape even for a caller-built catalog.
        var declared = new LinkedHashSet<>(p.states());
        var terminalSet = new LinkedHashSet<>(p.terminalStates());
        if (declared.size() != p.states().size() || terminalSet.size() != p.terminalStates().size()
                || terminalSet.isEmpty() || !declared.containsAll(terminalSet)
                || !declared.contains(p.initial()) || terminalSet.contains(p.initial()))
            throw error("E_PROTOCOL_UNKNOWN_STATE", "invalid initial, state or terminal inventory");
        var reachable = new LinkedHashSet<String>();
        reachable.add(p.initial());
        var canFinish = new LinkedHashSet<>(terminalSet);
        boolean changed;
        do {
            changed = false;
            for (var edge : p.transitions()) {
                if (reachable.contains(edge.from())) changed |= reachable.add(edge.to());
                if (canFinish.contains(edge.to())) changed |= canFinish.add(edge.from());
            }
        } while (changed);
        if (!reachable.equals(declared) || !canFinish.equals(declared))
            throw error("E_PROTOCOL_UNKNOWN_STATE", "graph contains unreachable or nonterminating states");
        var edges = new LinkedHashSet<SessionEdge>();
        var terminals = new LinkedHashSet<StateNode>();
        var responses = new java.util.HashMap<String, String>();
        var payloads = new java.util.HashMap<String, String>();
        var seen = new LinkedHashSet<java.util.List<String>>();
        for (String terminal : p.terminalStates()) terminals.add(new StateNode(p.name(), terminal));
        for (var t : p.transitions()) {
            if (t.mode() != Mode.UNARY)
                throw error("E_PROTOCOL_RESPONSE_MODE", "stream is not a unary reply");
            if (!p.states().contains(t.from()) || !p.states().contains(t.to()) || p.terminalStates().contains(t.from()))
                throw error("E_PROTOCOL_UNKNOWN_STATE", "invalid graph edge");
            if (!seen.add(List.of(t.from(), t.message())))
                throw error("E_PROTOCOL_DUPLICATE", "duplicate state/message");
            String old = responses.putIfAbsent(t.message(), t.responseType());
            if (old != null && !old.equals(t.responseType()))
                throw error("E_PROTOCOL_RESPONSE_TYPE", "inconsistent reply");
            if (payloads.containsKey(t.message()) &&
                    !java.util.Objects.equals(payloads.get(t.message()), t.parameterType()))
                throw error("E_PROTOCOL_MESSAGE_PAYLOAD", "inconsistent payload");
            payloads.put(t.message(), t.parameterType());
            var from = new StateNode(p.name(), t.from());
            var to = new StateNode(p.name(), t.to());
            var pending = new PendingNode(from, t.message());
            edges.add(new SessionEdge(from, Direction.SEND, t.message(), pending));
            edges.add(new SessionEdge(pending, Direction.RECEIVE, t.responseType(), to));
        }
        return new UnaryGraph(new StateNode(p.name(), p.initial()), terminals, edges);
    }

    public record ActorBinding(String actor, String protocol) { }

    private static final Set<Token.Type> HEADER_ENDS =
            Set.of(Token.Type.AS, Token.Type.LBRACE, Token.Type.SEMICOLON, Token.Type.DEFINE);

    /** Compiler-resolved nominal marker; never inferred from a response method. */
    public record NominalMessage(Mode mode, String responseType) { }

    /** A typed, purely static send obligation. It conveys NO runtime authority. */
    public record CheckedSend(Mode mode, String payloadType, String responseType,
                              List<String> nextStates, boolean consumesAuthority) {
        public CheckedSend { nextStates = List.copyOf(nextStates); }
        /** Older source-only callers did not carry the payload identity. */
        public CheckedSend(Mode mode, String responseType,
                           List<String> nextStates, boolean consumesAuthority) {
            this(mode, null, responseType, nextStates, consumesAuthority);
        }
    }

    public record Catalog(List<Protocol> protocols, List<ActorBinding> actorBindings) {
        public Catalog {
            protocols = List.copyOf(protocols);
            actorBindings = List.copyOf(actorBindings);
        }

        /** A separate nominal resolver must prove UnaryRequest<R> or StreamRequest<T>.
         * Supplying class names or assigning a return type is not such proof. */
        public void verifyResolvedMessages(Map<String, NominalMessage> resolved) {
            if (resolved == null) throw error("E_PROTOCOL_UNVERIFIED_MESSAGE", "missing nominal resolution");
            for (Protocol protocol : protocols) {
                for (Transition transition : protocol.transitions()) {
                    NominalMessage message = resolved.get(transition.message());
                    if (message == null)
                        throw error("E_PROTOCOL_UNVERIFIED_MESSAGE", transition.message());
                    if (message.mode() != transition.mode())
                        throw error("E_PROTOCOL_RESPONSE_MODE", transition.message());
                    if (!transition.responseType().equals(message.responseType()))
                        throw error("E_PROTOCOL_RESPONSE_TYPE", transition.message());
                }
            }
        }

        public CheckedSend checkSend(String protocolName, List<String> possibleStates,
                                     String message) {
            Protocol protocol = protocols.stream().filter(p -> p.name().equals(protocolName))
                    .findFirst().orElseThrow(() -> error("E_PROTOCOL_UNKNOWN", protocolName));
            if (possibleStates == null || possibleStates.isEmpty() || possibleStates.size() > MAX_STATES)
                throw error("E_PROTOCOL_UNPROVEN_STATE", "state set is empty or over budget");
            LinkedHashSet<String> next = new LinkedHashSet<>();
            Mode mode = null;
            String response = null;
            String payload = null;
            boolean first = true;
            for (String state : possibleStates) {
                if (!protocol.states().contains(state))
                    throw error("E_PROTOCOL_UNPROVEN_STATE", "unknown state " + state);
                Transition selected = null;
                for (Transition candidate : protocol.transitions()) {
                    if (candidate.from().equals(state) && candidate.message().equals(message)) {
                        selected = candidate;
                        break;
                    }
                }
                if (selected == null)
                    throw error("E_PROTOCOL_ILLEGAL_MESSAGE_STATE", message + " in " + state);
                if (mode != null && mode != selected.mode())
                    throw error("E_PROTOCOL_RESPONSE_MODE", "mixed unary/stream response cardinality");
                if (response != null && !response.equals(selected.responseType()))
                    throw error("E_PROTOCOL_RESPONSE_TYPE", "mixed reply/item types across possible states");
                if (!first && !java.util.Objects.equals(payload, selected.parameterType()))
                    throw error("E_PROTOCOL_MESSAGE_PAYLOAD",
                            "mixed request payload types across possible states");
                first = false;
                mode = selected.mode();
                response = selected.responseType();
                payload = selected.parameterType();
                next.add(selected.to());
            }
            List<String> sorted = new ArrayList<>(next);
            Collections.sort(sorted);
            return new CheckedSend(mode, payload, response, sorted, true);
        }
    }

    private static IllegalArgumentException error(String code, String why) {
        return new IllegalArgumentException(code + ": " + why);
    }

    private static boolean word(Token t, String value) {
        return t.type() == Token.Type.IDENT && t.lexeme().equals(value);
    }

    /** Detect contextual 'define protocol', without globally reserving protocol. */
    public static boolean containsProtocol(List<Token> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).type() == Token.Type.DEFINE && word(tokens.get(i + 1), "protocol"))
                return true;
        }
        return false;
    }

    public static Catalog parseSource(String source) {
        return parseTokens(new Lexer(source).scan());
    }

    public static Catalog parseTokens(List<Token> tokens) {
        if (tokens == null) throw error("E_PROTOCOL_SYNTAX", "missing tokens");
        List<Protocol> protocols = new ArrayList<>();
        Set<String> protocolNames = new LinkedHashSet<>();
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).type() != Token.Type.DEFINE || !word(tokens.get(i + 1), "protocol"))
                continue;
            if (protocols.size() == MAX_PROTOCOLS)
                throw error("E_PROTOCOL_LIMIT", "too many protocol declarations");
            Cursor cursor = new Cursor(tokens, i + 2);
            Protocol parsed = parseProtocol(cursor);
            if (!protocolNames.add(parsed.name()))
                throw error("E_PROTOCOL_DUPLICATE", "duplicate protocol " + parsed.name());
            protocols.add(parsed);
            i = cursor.index - 1;
        }
        List<ActorBinding> bindings = new ArrayList<>();
        Set<String> actorNames = new LinkedHashSet<>();
        // Source-local bindings are discovered only for declarations that name
        // one of the statically parsed protocols. Other ordinary interfaces
        // remain owned by the existing class/interface type checker.
        for (int i = 0; i + 2 < tokens.size(); i++) {
            // Words such as `pub` may stand between `define` and `actor`.
            if (tokens.get(i).type() != Token.Type.ACTOR) continue;
            Token actor = tokens.get(i + 1);
            if (actor.type() != Token.Type.IDENT) continue;
            int limit = Math.min(tokens.size(), i + 65);
            for (int j = i + 2; j < limit && !HEADER_ENDS.contains(tokens.get(j).type()); j++) {
                if (tokens.get(j).type() != Token.Type.IMPLEMENTS || j + 1 >= limit) continue;
                Token target = tokens.get(j + 1);
                if (target.type() != Token.Type.IDENT || !protocolNames.contains(target.lexeme())) continue;
                if (!actorNames.add(actor.lexeme()))
                    throw error("E_PROTOCOL_DUPLICATE", "duplicate actor binding " + actor.lexeme());
                bindings.add(new ActorBinding(actor.lexeme(), target.lexeme()));
            }
        }
        return new Catalog(protocols, bindings);
    }

    /**
     * Remove only a contiguous top-level protocol prelude from the token stream
     * before asking the real Parser to construct class/interface AST nodes.
     * Nested declarations, trailing protocols, and re-entrant syntax MUST NOT
     * be silently stripped from a callable or actor body.
     */
    public static List<Token> withoutProtocolPrelude(List<Token> tokens) {
        if (tokens == null || tokens.isEmpty())
            throw error("E_PROTOCOL_SYNTAX", "missing token stream");
        int prefix = 0;
        if (tokens.get(0).type() == Token.Type.NAMESPACE
                || tokens.size() > 1 && word(tokens.get(0), "use")
                    && tokens.get(1).type() == Token.Type.NAMESPACE) {
            prefix = tokens.get(0).type() == Token.Type.NAMESPACE ? 1 : 2;
            if (prefix + 2 >= tokens.size() || tokens.get(prefix).type() != Token.Type.IDENT
                    || tokens.get(prefix + 1).type() != Token.Type.SEMICOLON)
                throw error("E_PROTOCOL_SCOPE", "invalid namespace header before protocols");
            prefix += 2;
        }
        int i = prefix;
        boolean removed = false;
        while (i + 1 < tokens.size() && tokens.get(i).type() == Token.Type.DEFINE
                && word(tokens.get(i + 1), "protocol")) {
            Cursor cursor = new Cursor(tokens, i + 2);
            parseProtocol(cursor);
            removed = true;
            i = cursor.index;
        }
        if (!removed)
            throw error("E_PROTOCOL_SCOPE", "protocol declarations must start at file root");
        for (int j = i; j + 1 < tokens.size(); j++) {
            if (tokens.get(j).type() == Token.Type.DEFINE
                    && word(tokens.get(j + 1), "protocol"))
                throw error("E_PROTOCOL_SCOPE",
                        "protocol declarations must precede executable declarations");
        }
        List<Token> clean = new ArrayList<>(tokens.size() - (i - prefix));
        clean.addAll(tokens.subList(0, prefix));
        clean.addAll(tokens.subList(i, tokens.size()));
        return List.copyOf(clean);
    }

    /** The tokens without any protocol declaration. */
    static List<Token> withoutProtocols(List<Token> tokens) {
        List<Token> clean = new ArrayList<>(tokens.size());
        for (int i = 0; i < tokens.size(); i++) {
            if (i + 1 < tokens.size() && tokens.get(i).type() == Token.Type.DEFINE && word(tokens.get(i + 1), "protocol")) {
                Cursor cursor = new Cursor(tokens, i + 2);
                parseProtocol(cursor);
                i = cursor.index - 1;
            } else clean.add(tokens.get(i));
        }
        return clean;
    }

    private static final class Cursor {
        final List<Token> tokens;
        int index;
        Cursor(List<Token> tokens, int index) { this.tokens = tokens; this.index = index; }
        Token peek() {
            if (index >= tokens.size())
                throw error("E_PROTOCOL_SYNTAX", "unexpected end of protocol");
            return tokens.get(index);
        }
        boolean take(Token.Type type) {
            if (peek().type() == type) { index++; return true; }
            return false;
        }
        boolean takeWord(String value) {
            if (word(peek(), value)) { index++; return true; }
            return false;
        }
        void require(Token.Type type, String context) {
            if (!take(type)) throw error("E_PROTOCOL_SYNTAX", "expected " + context + " at "
                    + peek().line() + ":" + peek().column());
        }
        void requireWord(String value) {
            if (!takeWord(value)) throw error("E_PROTOCOL_SYNTAX", "expected '" + value + "'");
        }
        String ident() {
            Token t = peek();
            if (t.type() != Token.Type.IDENT || !t.lexeme().matches("[A-Za-z_][A-Za-z_0-9]{0,79}"))
                throw error("E_PROTOCOL_SYNTAX", "expected bounded nominal identifier");
            index++;
            return t.lexeme();
        }
    }

    private static Protocol parseProtocol(Cursor c) {
        String name = c.ident();
        Set<String> sends = new LinkedHashSet<>();
        Set<String> receives = new LinkedHashSet<>();
        boolean hasHeader = false;
        while (word(c.peek(), "sends") || word(c.peek(), "receives")) {
            boolean outgoing = c.takeWord("sends");
            if (!outgoing) c.requireWord("receives");
            hasHeader = true;
            Set<String> inventory = outgoing ? sends : receives;
            do {
                String message = c.ident();
                if (message.equals("sends") || message.equals("receives"))
                    throw error("E_PROTOCOL_SYNTAX", "expected message name after direction");
                if (!inventory.add(message))
                    throw error("E_PROTOCOL_DUPLICATE", "duplicate header message " + message);
                if (sends.size() + receives.size() > 2 * MAX_TRANSITIONS)
                    throw error("E_PROTOCOL_LIMIT", "header inventory exceeds budget");
            } while (c.take(Token.Type.COMMA));
            c.take(Token.Type.SEMICOLON);
        }
        c.require(Token.Type.AS, "'as' after protocol name");
        c.requireWord("initial");
        String initial = c.ident();
        List<String> states = new ArrayList<>();
        List<String> terminal = new ArrayList<>();
        List<Transition> transitions = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        while (!c.take(Token.Type.END)) {
            if (states.size() >= MAX_STATES)
                throw error("E_PROTOCOL_LIMIT", "state count exceeds " + MAX_STATES);
            if (c.takeWord("terminal")) {
                c.requireWord("state");
                String state = c.ident();
                if (!seen.add(state)) throw error("E_PROTOCOL_DUPLICATE", "duplicate state " + state);
                states.add(state);
                terminal.add(state);
                continue;
            }
            // define introduces a file declaration, not a protocol-local state.
            c.requireWord("state");
            String state = c.ident();
            if (!seen.add(state)) throw error("E_PROTOCOL_DUPLICATE", "duplicate state " + state);
            states.add(state);
            c.require(Token.Type.AS, "'as' after state");
            if (c.takeWord("terminal")) {
                c.take(Token.Type.SEMICOLON);
                if (!c.take(Token.Type.END))
                    throw error("E_PROTOCOL_TERMINAL", "terminal marker must be the sole state item");
                terminal.add(state);
                continue;
            }
            while (!c.take(Token.Type.END)) {
                if (c.takeWord("terminal"))
                    throw error("E_PROTOCOL_TERMINAL", "terminal marker must be the sole item of a state");
                c.requireWord("on");
                if (transitions.size() >= MAX_TRANSITIONS)
                    throw error("E_PROTOCOL_LIMIT", "transition count exceeds " + MAX_TRANSITIONS);
                String message = c.ident();
                String parameterType = null;
                if (c.take(Token.Type.LPAREN)) {
                    if (!c.take(Token.Type.RPAREN)) {
                        parameterType = c.ident();
                        c.require(Token.Type.RPAREN, "')' after payload type");
                    }
                }
                c.require(Token.Type.ARROW, "'->' after message");
                String successor = c.ident();
                Mode mode;
                if (c.takeWord("replies")) mode = Mode.UNARY;
                else if (c.takeWord("streams")) mode = Mode.STREAM;
                else throw error("E_PROTOCOL_RESPONSE_MODE", "expected replies or streams cardinality");
                String responseType = c.ident();
                transitions.add(new Transition(state, message, parameterType, successor, mode, responseType));
            }
        }
        if (states.isEmpty() || terminal.isEmpty() || transitions.isEmpty())
            throw error("E_PROTOCOL_INCOMPLETE", "protocol requires states, a terminal and transitions");
        if (!seen.contains(initial) || terminal.contains(initial))
            throw error("E_PROTOCOL_INITIAL", "initial state is unknown or terminal");
        Set<String> keys = new LinkedHashSet<>();
        for (Transition t : transitions) {
            if (!seen.contains(t.to()))
                throw error("E_PROTOCOL_UNKNOWN_STATE", "unknown successor " + t.to());
            if (!keys.add(t.from() + "\u0000" + t.message()))
                throw error("E_PROTOCOL_DUPLICATE", "duplicate state/message transition");
            if (terminal.contains(t.from()))
                throw error("E_PROTOCOL_TERMINAL", "terminal state has outgoing message");
        }
        Set<String> reachable = new LinkedHashSet<>();
        reachable.add(initial);
        boolean changed;
        do {
            changed = false;
            for (Transition t : transitions)
                if (reachable.contains(t.from())) changed |= reachable.add(t.to());
        } while (changed);
        if (reachable.size() != states.size())
            throw error("E_PROTOCOL_UNREACHABLE", "unreachable state");
        Set<String> canTerminate = new LinkedHashSet<>(terminal);
        do {
            changed = false;
            for (Transition t : transitions)
                if (canTerminate.contains(t.to())) changed |= canTerminate.add(t.from());
        } while (changed);
        if (canTerminate.size() != states.size())
            throw error("E_PROTOCOL_UNTERMINATED", "state has no path to terminal");
        if (hasHeader) {
            Set<String> graphSends = new LinkedHashSet<>();
            Set<String> graphReceives = new LinkedHashSet<>();
            for (Transition t : transitions) {
                graphSends.add(t.message());
                graphReceives.add(t.responseType());
            }
            if (!sends.equals(graphSends) || !receives.equals(graphReceives))
                throw error("E_PROTOCOL_HEADER_MISMATCH", "client inventory must match transition graph");
        }
        return new Protocol(name, initial, states, terminal, transitions);
    }
}
