package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.AnnotationExpander;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ActorTransportConcurrencyContractTest {
    private static Ast.ClassDecl actor(String declaration) {
        Ast.Program parsed = Parser.parse(declaration);
        return (Ast.ClassDecl) parsed.modules().getFirst().declarations().getFirst();
    }

    @Test void unaryHttpReceiveHasTypedTransportOnlyContract() {
        String example = """
                define unary http actor Echo receives HttpRequest sends HttpResponse as
                  susp receive(ActorMail<HttpRequest> mail): HttpResponse {
                    val text = await mail.value.body_text();
                    return http.response(200, "text/plain", text);
                  }
                end
                """;
        assertTrue(actor(example).actorConcurrency().unaryHttp());
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(example)));
        for (String invalid : new String[]{
                example.replace("receives HttpRequest", "receives String"),
                example.replace("sends HttpResponse", "sends String"),
                example.replace("ActorMail<HttpRequest>", "ActorMail<String>"),
                example.replace("return http.response(200, \"text/plain\", text);", "return;"),
                example + "pub fnc main(): void { val ref = spawn Echo(); return; }",
                example.replace("return http.response(200, \"text/plain\", text);", "self.send(text); return http.response(200, \"text/plain\", text);")
        }) {
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(invalid)), invalid);
        }
    }

    @Test void serialQualifierIsNotEquivalentToExplicitOneOneCapacity() {
        Ast.ClassDecl alias = actor("""
                define serial http actor CriticalSectionActor as
                end
                """);
        Ast.ClassDecl explicit = actor("""
                define http actor CriticalSectionActor as
                  int request_concurrency = 1;
                  int message_concurrency = 1;
                end
                """);
        assertEquals(Ast.ActorKind.SHARED, alias.actorKind());
        assertEquals(Ast.ActorTransport.HTTP, alias.actorConcurrency().transport());
        assertEquals(new Ast.ActorConcurrency(Ast.ActorTransport.HTTP, 1, 1),
                explicit.actorConcurrency());
        assertTrue(alias.actorConcurrency().serialReceive());
        assertFalse(explicit.actorConcurrency().serialReceive());
        assertNotEquals(alias.actorConcurrency(), explicit.actorConcurrency(),
                "serial is a receive-admission policy, not an alias for 1/1 capacity");
        assertNotEquals(alias, explicit);
        // Configuration is not actor-owned mutable state.
        assertTrue(alias.fields().isEmpty());
        assertTrue(explicit.fields().isEmpty());
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define serial http actor CriticalSectionActor as
                  receive(ActorMail<int> mail): void { return; }
                end
                """)));
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define http actor CriticalSectionActor as
                  int request_concurrency = 1;
                  int message_concurrency = 1;
                  receive(ActorMail<int> mail): void { return; }
                end
                """)));
    }

    @Test void serialMarkerSurvivesAnnotationExpansionAndIsDistinctInSameFile() {
        Ast.Program parsed = Parser.parse("""
                define actor Concurrent as
                  receive(ActorMail<int> mail): void { return; }
                  status(): int { return 7; }
                end
                define serial actor Serial as
                  receive(ActorMail<int> mail): void { return; }
                  status(): int { return 9; }
                end
                """);
        Ast.Program expanded = AnnotationExpander.expand(parsed);
        Ast.ClassDecl concurrent = (Ast.ClassDecl) expanded.modules().getFirst().declarations().get(0);
        Ast.ClassDecl serial = (Ast.ClassDecl) expanded.modules().getFirst().declarations().get(1);
        assertFalse(concurrent.actorConcurrency().serialReceive());
        assertTrue(serial.actorConcurrency().serialReceive());
        assertEquals(concurrent.actorConcurrency().requestConcurrency(), 1);
        assertEquals(serial.actorConcurrency().requestConcurrency(), 1);
        assertEquals(concurrent.actorConcurrency().messageConcurrency(), 1);
        assertEquals(serial.actorConcurrency().messageConcurrency(), 1);
    }

    @Test void annotationExpansionPreservesTransportPolicyBeforeSafetyChecking() {
        String source = """
                define http actor ConcurrentEndpoint as
                  int request_concurrency = 3;
                  int message_concurrency = 4;
                end
                """;
        Ast.Program parsed = Parser.parse(source);
        Ast.Program expanded = AnnotationExpander.expand(parsed);
        Ast.ClassDecl before = (Ast.ClassDecl) parsed.modules().getFirst().declarations().getFirst();
        Ast.ClassDecl after = (Ast.ClassDecl) expanded.modules().getFirst().declarations().getFirst();
        assertEquals(before.actorConcurrency(), after.actorConcurrency(),
                "AST transforms must not silently fall back to generic serial actor policy");
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed));
    }

    @Test void tcpAndWebsocketConfigurationsAreDistinctAndLocal() {
        assertEquals(Ast.ActorTransport.TCP,
                actor("define tcp actor Socket as end").actorConcurrency().transport());
        assertEquals(Ast.ActorTransport.WEBSOCKET,
                actor("define websocket actor Socket as end").actorConcurrency().transport());
        assertEquals(Ast.ActorTransport.WEBSOCKET,
                actor("define ws actor Socket as end").actorConcurrency().transport());
        assertEquals(Ast.ActorTransport.GENERIC,
                actor("define actor Socket as end").actorConcurrency().transport());
    }

    @Test void parallelConfigurationParsesButCannotEscapeSingleWriterRuntimeGate() {
        String source = """
                define http actor HighThroughput as
                  int request_concurrency = 3;
                  int message_concurrency = 4;
                  receive(ActorMail<String> mail): void { return; }
                end
                """;
        Ast.ActorConcurrency config = actor(source).actorConcurrency();
        assertEquals(3, config.requestConcurrency());
        assertEquals(4, config.messageConcurrency());
        IllegalArgumentException denied = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(denied.getMessage().contains("Refusing unsafe configuration"),
                denied::getMessage);
    }

    @Test void transportActorsCannotBeSpawnedThroughGenericMailboxDispatch() {
        String source = """
                define serial http actor HttpHandler as
                  receive(ActorMail<String> mail): void { return; }
                end
                pub routine main(): void {
                  val server = spawn HttpHandler();
                  return;
                }
                """;
        IllegalArgumentException denied = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(denied.getMessage().contains("request-dispatch adapter"),
                denied::getMessage);
    }

    @Test void theOldCamelCaseSpellingsNameTheirReplacement() {
        for (String[] names : new String[][]{{"requestConcurrency", "request_concurrency"},
                {"messageConcurrency", "message_concurrency"}}) {
            var refused = assertThrows(RuntimeException.class, () -> Parser.parse(
                    "define http actor Server as int " + names[0] + " = 3; end"));
            assertTrue(refused.getMessage().contains(names[0] + " is now spelled " + names[1]), refused.getMessage());
        }
    }

    @Test void invalidConfigurationsAndKeywordMisuseAreRejectedEarly() {
        String[] invalid = {
            "define serial http actor Server as int request_concurrency = 2; end",
            "define http actor Server as int request_concurrency = 0; end",
            "define http actor Server as int message_concurrency = 0; end",
            "define http actor Server as int request_concurrency = 1; int request_concurrency = 1; end",
            "define http actor Server as int message_concurrency = 1; int message_concurrency = 1; end",
            "define http actor Server as int request_concurrency = 1 + 1; end",
            "define http actor Server as int message_concurrency = -1; end",
            "define http actor Server as int request_concurrency = 2147483648; end",
            "define http tcp actor Server as end",
            "define serial serial http actor Server as end",
            "define serial class Server as end",
            "define actor Server as int request_concurrency = 1; end"
        };
        for (String invalidSource : invalid) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(invalidSource),
                    invalidSource);
        }
    }

    @Test void nonActorNamesRemainValidAndActorConcurrenciesDoNotLeakToFields() {
        assertDoesNotThrow(() -> Parser.parse("""
                pub routine main(): void {
                    val int serial = 1;
                    val int http = 2;
                    val int tcp = 3;
                    return;
                }
                """));
    }

    @Test void nestedActorConfigurationCannotWidenInheritedPolicy() {
        String source = """
                define http actor Base as
                  receive(ActorMail<int> mail): void { return; }
                end
                define websocket actor Child extends Base as
                  receive(ActorMail<int> mail): void { return; }
                end
                """;
        IllegalArgumentException denied = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(denied.getMessage().contains("transport and concurrency policy"),
                denied::getMessage);
    }

    @Test void actorMetadataIsAvailableWithinModules() {
        Ast.Program parsed = Parser.parse("""
                define module sample as
                  define serial http actor Endpoint as
                    int request_concurrency = 1;
                    int message_concurrency = 1;
                  end
                end
                """);
        Ast.ClassDecl endpoint = (Ast.ClassDecl) parsed.modules().getFirst().declarations().getFirst();
        assertEquals(Ast.ActorConcurrency.serial(Ast.ActorTransport.HTTP), endpoint.actorConcurrency());
    }
}
