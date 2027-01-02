package dev.oreslang.parser;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import static dev.oreslang.parser.Token.Type.*;
import static dev.oreslang.parser.ActorProtocolTypestateV1.*;

/** Diagnostic-only client analysis. Never constructs guest authority or an AST. */
final class UnarySessionPreflight {
    private final List<Token> tokens;
    private final HashSet<String> used = new HashSet<>();
    private int i;

    private UnarySessionPreflight(List<Token> tokens) { this.tokens = tokens; }

    static Catalog declarations(List<Token> tokens) {
        try {
            return ActorProtocolTypestateV1.parseTokens(tokens);
        } catch (IllegalArgumentException ex) {
            // Keep the declaration API's finer categories for tooling.
            String message = ex.getMessage();
            if (message != null && tokens.stream().anyMatch(t -> t.type() == SPAWN)) {
                String code = message.substring(0, Math.max(0, message.indexOf(':')));
                if (java.util.Set.of("E_PROTOCOL_TERMINAL", "E_PROTOCOL_UNKNOWN_STATE", "E_PROTOCOL_UNREACHABLE", "E_PROTOCOL_INCOMPLETE",
                        "E_PROTOCOL_UNTERMINATED", "E_PROTOCOL_INITIAL", "E_PROTOCOL_DUPLICATE").contains(code))
                    throw new IllegalArgumentException("E_PROTOCOL_STATE" + message.substring(code.length()));
                if (code.equals("E_PROTOCOL_LIMIT"))
                    throw new IllegalArgumentException("E_PROTOCOL_BUDGET" + message.substring(code.length()));
            }
            throw ex;
        }
    }

    static void check(Catalog catalog, List<Token> body) {
        // Rich nominal actor bodies still go through the ordinary resolver.
        if (catalog.protocols().size() != 1 || catalog.actorBindings().size() != 1
                || body.size() < 10 || body.get(0).type() != DEFINE || body.get(1).type() != ACTOR
                || body.get(3).type() != IMPLEMENTS || body.get(5).type() != AS
                || body.get(6).type() != END || body.get(7).type() != PUB
                || body.get(8).type() != FNC || !body.get(9).lexeme().equals("main")) return;
        new UnarySessionPreflight(body).client(catalog);
    }

    private IllegalArgumentException error(String kind) {
        return new IllegalArgumentException("E_PROTOCOL_" + kind + " at client token " + i);
    }

    private boolean take(Token.Type type) {
        if (i >= tokens.size() || tokens.get(i).type() != type) return false;
        i++;
        return true;
    }

    private void need(Token.Type... types) {
        for (var type : types) if (!take(type)) throw error("CFG_UNSUPPORTED");
    }

    private String name() {
        need(IDENT);
        return tokens.get(i - 1).lexeme();
    }

    private void word(String expected) {
        if (!name().equals(expected)) throw error("CFG_UNSUPPORTED");
    }

    private void fresh(String id) {
        if (id.equals("_") || !used.add(id)) throw error("AFFINE_HANDLE");
        if (used.size() > 4096) throw error("BUDGET");
    }

    private void client(Catalog catalog) {
        var protocol = catalog.protocols().getFirst();
        var actor = catalog.actorBindings().getFirst().actor();
        need(DEFINE, ACTOR); word(actor); need(IMPLEMENTS); word(protocol.name());
        need(AS, END, PUB, FNC); word("main"); need(LPAREN, RPAREN);
        if (!take(COLON)) need(ARROW);
        word("int"); need(LBRACE);
        var live = new HashMap<String, String>();
        var pending = new HashMap<String, CheckedSend>();
        while (!take(RETURN)) {
            if (!take(VAL)) {
                String owner = name();
                if (!used.contains(owner)) throw error("CFG_UNSUPPORTED");
                need(DOT); word("complete_protocol"); need(LPAREN, RPAREN, SEMICOLON);
                var state = live.remove(owner);
                if (state == null) throw error("AFFINE_HANDLE");
                if (!protocol.terminalStates().contains(state)) throw error("TERMINAL_INCOMPLETE");
                continue;
            }
            if (take(LPAREN)) {
                String reply = take(FIRST) ? "first" : name();
                if (!reply.equals("_")) fresh(reply);
                String annotation = take(COLON) ? name() : null;
                need(COMMA);
                String next = name();
                fresh(next);
                need(RPAREN, EQUAL, AWAIT);
                var send = pending.remove(name());
                if (send == null || !take(QUESTION)) throw error("REPLY_REQUIRED");
                need(SEMICOLON);
                if (annotation != null && !annotation.equals(send.responseType())) throw error("REPLY_MISMATCH");
                live.put(next, send.nextStates().getFirst());
                continue;
            }
            String binding = name();
            fresh(binding);
            need(EQUAL);
            if (take(AWAIT)) {
                need(SPAWN); word(actor); need(LPAREN, RPAREN, SEMICOLON);
                live.put(binding, protocol.initial());
                continue;
            }
            String owner = name();
            need(DOT); word("call"); need(LPAREN);
            String message = name();
            need(LPAREN, RPAREN, RPAREN, SEMICOLON);
            var state = live.remove(owner);
            if (state == null) throw error("AFFINE_HANDLE");
            var send = catalog.checkSend(protocol.name(), List.of(state), message);
            if (send.mode() != Mode.UNARY || send.payloadType() != null) throw error("CFG_UNSUPPORTED");
            pending.put(binding, send);
        }
        if (!pending.isEmpty()) throw error("REPLY_REQUIRED");
        if (!live.isEmpty()) throw error("TERMINAL_INCOMPLETE");
        need(INT, SEMICOLON, RBRACE, EOF);
        throw error("RUNTIME_UNSUPPORTED");
    }
}
