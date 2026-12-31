package dev.oreslang;

import dev.oreslang.parser.ActorProtocolTypestateV1;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** Source grammar/type-contract tests; no claim of protocol guest execution. */
final class ActorProtocolTypestateV1Test {
    private static final String SOURCE = """
            define protocol ConnectionProtocol as
              initial Disconnected
              state Disconnected as
                on Connect(Config) -> Connected replies ConnectedAck
                on Close -> Closed replies ClosedAck
              end
              state Connected as
                on Query(Sql) -> Connected replies QueryReply
                on Subscribe(Topic) -> Connected streams DataEvent
                on Close -> Closed replies ClosedAck
              end
              terminal state Closed
            end
            define class Config as end
            define class Sql as end
            define class Topic as end
            define class ConnectedAck as end
            define class ClosedAck as end
            define class QueryReply as end
            define class DataEvent as end
            define class Connect implements UnaryRequest<ConnectedAck> as end
            define class Close implements UnaryRequest<ClosedAck> as end
            define class Query implements UnaryRequest<QueryReply> as end
            define class Subscribe implements StreamRequest<DataEvent> as end
            define actor Connection implements ConnectionProtocol as
              receive(ActorMail<String> mail): void { return; }
            end
            """;

    @Test void parserBuildsTypedUnaryAndStreamDeclarationMetadata() {
        var c = ActorProtocolTypestateV1.parseSource(SOURCE);
        assertEquals(1, c.protocols().size());
        assertEquals("Disconnected", c.protocols().getFirst().initial());
        assertEquals(5, c.protocols().getFirst().transitions().size());
        assertEquals(List.of(new ActorProtocolTypestateV1.ActorBinding("Connection", "ConnectionProtocol")),
                c.actorBindings());
        assertEquals(ActorProtocolTypestateV1.Mode.UNARY,
                c.checkSend("ConnectionProtocol", List.of("Disconnected"), "Connect").mode());
        assertEquals(ActorProtocolTypestateV1.Mode.STREAM,
                c.checkSend("ConnectionProtocol", List.of("Connected"), "Subscribe").mode());
        assertEquals("DataEvent",
                c.checkSend("ConnectionProtocol", List.of("Connected"), "Subscribe").responseType());
        assertTrue(c.checkSend("ConnectionProtocol", List.of("Connected"), "Subscribe").consumesAuthority());
    }

    @Test void stateUnionsRequireTheSameResponseCardinalityAndPayload() {
        var c = ActorProtocolTypestateV1.parseSource(SOURCE);
        assertEquals(List.of("Closed"), c.checkSend("ConnectionProtocol",
                List.of("Disconnected", "Connected"), "Close").nextStates());
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                c.checkSend("ConnectionProtocol", List.of("Disconnected", "Connected"), "Query"))
                .getMessage().contains("E_PROTOCOL_ILLEGAL_MESSAGE_STATE"));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                c.checkSend("ConnectionProtocol", List.of("Disconnected"), "Subscribe"))
                .getMessage().contains("E_PROTOCOL_ILLEGAL_MESSAGE_STATE"));
        String changed = SOURCE.replaceFirst("on Close -> Closed replies ClosedAck",
                "on Close -> Closed streams ClosedAck");
        var mixed = ActorProtocolTypestateV1.parseSource(changed);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> mixed.checkSend(
                "ConnectionProtocol", List.of("Disconnected", "Connected"), "Close"))
                .getMessage().contains("E_PROTOCOL_RESPONSE_MODE"));
    }

    @Test void stateUnionRejectsMixedRequestPayloadTypes() {
        String altered = SOURCE.replaceFirst("on Close -> Closed replies ClosedAck",
                "on Close(Topic) -> Closed replies ClosedAck");
        var catalog = ActorProtocolTypestateV1.parseSource(altered);
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                catalog.checkSend("ConnectionProtocol", List.of("Disconnected", "Connected"), "Close"))
                .getMessage().contains("E_PROTOCOL_MESSAGE_PAYLOAD"));
    }

    @Test void malformedProtocolsFailClosedWithSpecificErrors() {
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(SOURCE.replace("-> Connected replies QueryReply", "-> Missing replies QueryReply")))
                .getMessage().contains("E_PROTOCOL_UNKNOWN_STATE"));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(SOURCE.replace("on Subscribe(Topic) -> Connected streams DataEvent",
                        "on Query(Sql) -> Connected streams DataEvent")))
                .getMessage().contains("E_PROTOCOL_DUPLICATE"));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(SOURCE.replace("streams DataEvent", "yields DataEvent")))
                .getMessage().contains("E_PROTOCOL_RESPONSE_MODE"));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(SOURCE.replace("terminal state Closed", "terminal state Disconnected")))
                .getMessage().contains("E_PROTOCOL_DUPLICATE"));
    }

    @Test void nominalMessageModesMustMatchProtocolTransitions() {
        var c = ActorProtocolTypestateV1.parseSource(SOURCE);
        var nominal = Map.of(
                "Connect", new ActorProtocolTypestateV1.NominalMessage(
                        ActorProtocolTypestateV1.Mode.UNARY, "ConnectedAck"),
                "Close", new ActorProtocolTypestateV1.NominalMessage(
                        ActorProtocolTypestateV1.Mode.UNARY, "ClosedAck"),
                "Query", new ActorProtocolTypestateV1.NominalMessage(
                        ActorProtocolTypestateV1.Mode.UNARY, "QueryReply"),
                "Subscribe", new ActorProtocolTypestateV1.NominalMessage(
                        ActorProtocolTypestateV1.Mode.STREAM, "DataEvent"));
        assertDoesNotThrow(() -> c.verifyResolvedMessages(nominal));
        var missing = new java.util.HashMap<>(nominal);
        missing.remove("Subscribe");
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                c.verifyResolvedMessages(missing)).getMessage().contains("E_PROTOCOL_UNVERIFIED_MESSAGE"));
        var wrongMode = new java.util.HashMap<>(nominal);
        wrongMode.put("Subscribe", new ActorProtocolTypestateV1.NominalMessage(
                ActorProtocolTypestateV1.Mode.UNARY, "DataEvent"));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                c.verifyResolvedMessages(wrongMode)).getMessage().contains("E_PROTOCOL_RESPONSE_MODE"));
        var wrongType = new java.util.HashMap<>(nominal);
        wrongType.put("Subscribe", new ActorProtocolTypestateV1.NominalMessage(
                ActorProtocolTypestateV1.Mode.STREAM, "WrongEvent"));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                c.verifyResolvedMessages(wrongType)).getMessage().contains("E_PROTOCOL_RESPONSE_TYPE"));
    }

    @Test void parserRecognizesButDoesNotExecuteProtocolDeclarations() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> Parser.parse(SOURCE));
        assertTrue(ex.getMessage().contains("E_UNSUPPORTED_PROTOCOL_LOWERING"));
    }
    private static String explicitSource() {
        return SOURCE.replace("define protocol ConnectionProtocol as",
                "define protocol ConnectionProtocol sends Connect, Close, Query, Subscribe receives ConnectedAck, ClosedAck, QueryReply, DataEvent as")
                .replace("terminal state Closed", "state Closed as terminal end");
    }

    @Test void explicitStatesAndInventoryNormalizeToLegacyCatalog() {
        String source = explicitSource();
        assertEquals(ActorProtocolTypestateV1.parseSource(SOURCE),
                ActorProtocolTypestateV1.parseSource(source));
        var ex = assertThrows(IllegalArgumentException.class, () -> Parser.parse(source));
        assertTrue(ex.getMessage().contains("E_UNSUPPORTED_PROTOCOL_LOWERING"), ex.getMessage());
    }

    @Test void explicitStateInventoryAndTerminalNegatives() {
        String source = explicitSource();
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(source.replace("state Disconnected as", "define state Disconnected as")))
                .getMessage().contains("E_PROTOCOL_SYNTAX"));
        for (String bad : List.of(
                source.replace("sends Connect, Close", "sends Connect"),
                source.replace("receives ConnectedAck, ClosedAck", "receives WrongAck, ClosedAck"))) {
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> ActorProtocolTypestateV1.parseSource(bad))
                    .getMessage().contains("E_PROTOCOL_HEADER_MISMATCH"));
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(source.replace("sends Connect, Close", "sends Connect, Connect, Close")))
                .getMessage().contains("E_PROTOCOL_DUPLICATE"));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(source.replace("terminal end", "terminal on Close -> Closed replies ClosedAck end")))
                .getMessage().contains("E_PROTOCOL_TERMINAL"));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(source.replace("Subscribe receives", "Subscribe, receives")))
                .getMessage().contains("E_PROTOCOL_SYNTAX"));
    }

    // Exact bytes from atto-platform-conformance#1851, pinned 3e532309.
    // Declaration/graph parity only; the full source's affine flow and guest
    // lowering are intentionally outside this test's claim.
    private static String canonicalFixture(String name) throws java.io.IOException {
        try (var in = ActorProtocolTypestateV1Test.class.getResourceAsStream(
                "/actor-protocol-typestate-v1/" + name + ".atto")) {
            assertNotNull(in, "missing canonical fixture " + name);
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test void canonicalFileSessionDeclarationParity() throws java.io.IOException {
        var explicit = ActorProtocolTypestateV1.parseSource(canonicalFixture("file-session-static-valid"));
        var legacy = ActorProtocolTypestateV1.parseSource(canonicalFixture("file-session-legacy-equivalent"));
        assertEquals(explicit, legacy);
        assertEquals("Unopened", explicit.protocols().getFirst().initial());
        assertEquals(List.of("Opened"), explicit.checkSend("FileSession", List.of("Unopened"), "OpenFile").nextStates());
        assertEquals(List.of("Opened"), explicit.checkSend("FileSession", List.of("Opened"), "ReadFile").nextStates());
        assertEquals(List.of("Closed"), explicit.checkSend("FileSession", List.of("Opened"), "CloseFile").nextStates());
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                explicit.checkSend("FileSession", List.of("Unopened"), "ReadFile"))
                .getMessage().contains("E_PROTOCOL_ILLEGAL_MESSAGE_STATE"));
    }

    @Test void canonicalFileSessionDeclarationNegatives() throws java.io.IOException {
        for (var entry : Map.of(
                "file-session-header-mismatch", "E_PROTOCOL_HEADER_MISMATCH",
                "file-session-terminal-outgoing", "E_PROTOCOL_TERMINAL",
                "file-session-foreign-target", "E_PROTOCOL_UNKNOWN_STATE").entrySet()) {
            var source = canonicalFixture(entry.getKey());
            var error = assertThrows(IllegalArgumentException.class,
                    () -> ActorProtocolTypestateV1.parseSource(source), entry.getKey());
            assertTrue(error.getMessage().contains(entry.getValue()), error.getMessage());
        }
    }

    @Test void sharedFileSessionDeclarationAndScopedTransitions() throws java.io.IOException {
        var source = canonicalFixture("file-session-static-valid");
        var catalog = ActorProtocolTypestateV1.parseSource(source);
        assertEquals(catalog, ActorProtocolTypestateV1.parseSource(
                canonicalFixture("file-session-legacy-equivalent")));
        var open = catalog.checkSend("FileSession", List.of("Unopened"), "OpenFile");
        assertEquals(List.of("Opened"), open.nextStates());
        assertEquals("OpenResult", open.responseType());
        var read = catalog.checkSend("FileSession", open.nextStates(), "ReadFile");
        assertEquals(open.nextStates(), read.nextStates());
        var closed = catalog.checkSend("FileSession", read.nextStates(), "CloseFile");
        assertEquals(List.of("Closed"), closed.nextStates());
        for (var state : List.of("Unopened", "Closed")) {
            assertTrue(assertThrows(IllegalArgumentException.class, () ->
                    catalog.checkSend("FileSession", List.of(state), "ReadFile"))
                    .getMessage().contains("E_PROTOCOL_ILLEGAL_MESSAGE_STATE"));
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.parseSource(source.replace("state Unopened as", "define state Unopened as")))
                .getMessage().contains("E_PROTOCOL_SYNTAX"));
    }

    @Test void sharedFileSessionDeclarationNegatives() throws java.io.IOException {
        for (var entry : Map.of(
                "file-session-header-mismatch", "E_PROTOCOL_HEADER_MISMATCH",
                "file-session-foreign-target", "E_PROTOCOL_UNKNOWN_STATE",
                "file-session-terminal-outgoing", "E_PROTOCOL_TERMINAL").entrySet()) {
            String source = canonicalFixture(entry.getKey());
            var ex = assertThrows(IllegalArgumentException.class,
                    () -> ActorProtocolTypestateV1.parseSource(source));
            assertTrue(ex.getMessage().contains(entry.getValue()), ex.getMessage());
        }
    }
    private static String encodeNode(ActorProtocolTypestateV1.SessionNode node) {
        if (node instanceof ActorProtocolTypestateV1.StateNode s)
            return "state:" + s.protocol() + ":" + s.state();
        var p = (ActorProtocolTypestateV1.PendingNode) node;
        return "pending:" + p.from().protocol() + ":" + p.from().state() + ":" + p.request();
    }

    @Test void compilerDerivedUnaryGraphMatchesSharedRoleVectors() throws java.io.IOException {
        var catalog = ActorProtocolTypestateV1.parseSource(canonicalFixture("file-session-static-valid"));
        var client = ActorProtocolTypestateV1.unaryGraph(catalog, "FileSession");
        var server = client.dual();
        assertEquals(client, server.dual());
        assertEquals(6, client.edges().size());
        assertEquals(client, ActorProtocolTypestateV1.unaryGraph(
                ActorProtocolTypestateV1.parseSource(canonicalFixture("file-session-legacy-equivalent")), "FileSession"));
        var rows = new java.util.ArrayList<String>();
        for (var role : Map.of("client", client, "server", server).entrySet()) {
            for (var e : role.getValue().edges()) {
                rows.add(String.join("\t", role.getKey(), encodeNode(e.from()),
                        e.direction().name().toLowerCase(java.util.Locale.ROOT),
                        e.message(), encodeNode(e.to())));
            }
        }
        java.util.Collections.sort(rows);
        assertEquals(12, rows.size());
        try (var in = ActorProtocolTypestateV1Test.class.getResourceAsStream(
                "/actor-protocol-typestate-v1/file-session-unary-graph-v1.tsv")) {
            assertNotNull(in);
            assertEquals(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8),
                    String.join("\n", rows) + "\n");
        }
        var other = ActorProtocolTypestateV1.unaryGraph(ActorProtocolTypestateV1.parseSource(
                canonicalFixture("file-session-static-valid").replace("FileSession", "OtherSession")), "OtherSession");
        assertNotEquals(client.initial(), other.initial());
        assertTrue(java.util.Collections.disjoint(client.edges(), other.edges()));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.unaryGraph(ActorProtocolTypestateV1.parseSource(SOURCE),
                        "ConnectionProtocol")).getMessage().contains("E_PROTOCOL_RESPONSE_MODE"));
    }

    @Test void unaryGraphRejectsCallerBuiltUnreachableMetadata() throws java.io.IOException {
        var catalog = ActorProtocolTypestateV1.parseSource(canonicalFixture("file-session-static-valid"));
        var p = catalog.protocols().getFirst();
        var states = new java.util.ArrayList<>(p.states());
        states.add("Foreign");
        var invalid = new ActorProtocolTypestateV1.Protocol(p.name(), p.initial(), states,
                p.terminalStates(), p.transitions());
        var synthetic = new ActorProtocolTypestateV1.Catalog(List.of(invalid), catalog.actorBindings());
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                ActorProtocolTypestateV1.unaryGraph(synthetic, "FileSession"))
                .getMessage().contains("E_PROTOCOL_UNKNOWN_STATE"));
    }
    @Test void unaryClientNeverEmitsAndTracksEveryObligation() throws java.io.IOException {
        String source = canonicalFixture("file-session-static-valid");
        for (var mutation : List.of(
                List.of("return 0;", "return 0;", "RUNTIME_UNSUPPORTED"),
                List.of("opened_result: OpenResult", "opened_result: ReadResult", "REPLY_MISMATCH"),
                List.of("await opening?", "await opening", "REPLY_REQUIRED"),
                List.of("closed.complete_protocol();", "", "TERMINAL_INCOMPLETE"),
                List.of("return 0;", "closed.complete_protocol(); return 0;", "AFFINE_HANDLE"),
                List.of("return 0;", "spawn FileServer(); return 0;", "CFG_UNSUPPORTED"),
                List.of("return 0;", "val extra = await spawn FileServer(); return 0;", "TERMINAL_INCOMPLETE"))) {
            assertTrue(source.contains(mutation.get(0)));
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse(source.replace(mutation.get(0), mutation.get(1))));
            assertTrue(failure.getMessage().startsWith("E_PROTOCOL_" + mutation.get(2)), failure.getMessage());
        }
    }
}
