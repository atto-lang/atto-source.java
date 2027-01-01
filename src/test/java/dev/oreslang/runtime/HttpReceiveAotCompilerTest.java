package dev.oreslang.runtime;

import dev.oreslang.compiler.HttpReceiveAotCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class HttpReceiveAotCompilerTest {
    @TempDir Path root;

    private Path write(String name, String source) throws Exception {
        return Files.writeString(root.resolve(name), source);
    }

    @Test @Timeout(30)
    void generatedSharedAndIsolatedReceivesRunImportedHelpersOverRealHttp() throws Exception {
        write("wire.atto", """
                define pub module wire as
                  pub fnc send(mut HttpExchange exchange, int status, String body): Future<void> {
                    return exchange.respond(status, "text/plain; charset=utf-8", body);
                  }
                end
                """);
        write("view.atto", """
                define pub module view as
                  pub define class Message as
                    let String body;
                    pub constructor(String text) { self.body = text; }
                    pub content(): String { return self.body; }
                  end
                  pub fnc build(String text): Message { return new Message(text); }
                end
                """);
        write("reply.atto", """
                import module wire from "./wire.atto";
                import module view from "./view.atto";
                define pub module reply as
                  pub fnc text(mut HttpExchange exchange, int status, String body): Future<void> {
                    return wire.send(take! exchange, status, body);
                  }
                  pub fnc rendered(mut HttpExchange exchange, int status, view.Message message): Future<void> {
                    exchange.set_header("X-Compiled-View", "yes");
                    return exchange.respond(status, "text/plain; charset=utf-8", message.content());
                  }
                end
                """);
        Path entry = write("main.atto", """
                import module reply from "./reply.atto";
                import module view from "./view.atto";
                define actor Greeting as
                  susp checkpoint(): int { rt cooperate; return 1; }
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    request.set_header("X-Worker", "shared");
                    val int checked = self.checkpoint();
                    if checked eq 1 do
                      request.set_header("X-Checkpoint", "yes");
                    else
                      request.set_header("X-Checkpoint", "no");
                    fi
                    val Future<void> response = reply.text(take! request, 201, "hello \\nworld");
                    await response;
                    self.end();
                    return;
                  }
                end
                define isolated actor Echo as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    val body = await request.body_text();
                    request.set_header("X-Worker", "isolated");
                    val message = view.build(body);
                    val Future<void> response = reply.rendered(take! request, 202, message);
                    await response;
                    self.end();
                    return;
                  }
                end
                """);
        Path shared = root.resolve("shared"), isolated = root.resolve("isolated");
        var a = HttpReceiveAotCompiler.compile(entry, "Greeting", Map.of(), shared);
        var b = HttpReceiveAotCompiler.compile(entry, "Echo", Map.of(), isolated);
        assertNotEquals(a.binaryName(), b.binaryName());
        assertEquals(2, a.suspensionCount());
        assertEquals(2, b.suspensionCount());
        assertEquals(2, a.helperCount());
        assertEquals(2, b.helperCount());
        assertEquals(3, a.sourceDigests().size());
        assertTrue(a.linkedJavaSources().isEmpty());
        assertEquals(1, b.linkedJavaSources().size());
        // Neither artifact has any runtime source executor dependency. Both
        // binary names can coexist in the same linked class path.
        for (var generated : new HttpReceiveAotCompiler.Generated[]{a, b}) {
            assertFalse(generated.javaSource().contains("OresEvalRootNode"));
            assertFalse(generated.javaSource().contains("Parser"));
            assertFalse(generated.javaSource().contains("Ast."));
        }
        try (var loader = new URLClassLoader(new URL[]{shared.toUri().toURL(), isolated.toUri().toURL()}, getClass().getClassLoader());
             var store = new SharedCodeImageStore(); var runtime = new ActorRuntime();
             var http = new NativeHttp(runtime); var client = HttpClient.newHttpClient()) {
            var server = http.listen("127.0.0.1", 0, 16, 1024, 10000);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/"))
                    .POST(HttpRequest.BodyPublishers.ofString("λ 🙂")).build();
            for (var generated : new HttpReceiveAotCompiler.Generated[]{a, b}) {
                boolean echo = generated == b;
                var image = generated.publishImage(store, generated.binaryName());
                var code = (ActorRuntime.ActorCodeExecutor) loader.loadClass(generated.binaryName())
                        .getConstructor(SharedCodeImageStore.CodeImage.class, NativeHttp.class).newInstance(image, http);
                var handler = http.handler(code, generated.actorName(), echo ? ActorRuntime.ActorKind.PRIVATE : ActorRuntime.ActorKind.SHARED);
                for (int i = 0; i < 3; i++) {
                    var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                    handler.dispatch((NativeHttp.Exchange) server.accept().get(5, TimeUnit.SECONDS));
                    var result = pending.get(5, TimeUnit.SECONDS);
                    assertEquals(echo ? 202 : 201, result.statusCode());
                    assertEquals(echo ? "λ 🙂" : "hello \nworld", result.body());
                    assertEquals(echo ? "isolated" : "shared", result.headers().firstValue("X-Worker").orElseThrow());
                    if (!echo) assertEquals("yes", result.headers().firstValue("X-Checkpoint").orElseThrow());
                    else assertEquals("yes", result.headers().firstValue("X-Compiled-View").orElseThrow());
                }
            }
            server.shutdown(1000).get(5, TimeUnit.SECONDS);
            assertEquals(6, server.completed());
            assertEquals(0, server.active());
        }
    }

    @Test
    void unsupportedOperationRejectsBeforeClassfilePublication() throws Exception {
        Path entry = write("unsupported.atto", """
                define actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    val location = request.dispatch_handler;
                    await request.respond(200, "text/plain", location);
                    return;
                  }
                end
                """);
        // The source is supported by the production checker. Static codegen
        // must still refuse its unimplemented projection before publication.
        LinkedProgramRunner.validate(entry, Map.of());
        Path output = root.resolve("missing");
        var error = assertThrows(IllegalArgumentException.class,
                () -> HttpReceiveAotCompiler.compile(entry, "Worker", Map.of(), output));
        assertTrue(error.getMessage().startsWith("ATTO_HTTP_RECEIVE_AOT:"), error::toString);
        assertFalse(Files.exists(output));
    }
}
