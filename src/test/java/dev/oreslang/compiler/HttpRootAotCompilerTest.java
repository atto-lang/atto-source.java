package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class HttpRootAotCompilerTest {
    @TempDir Path root;

    private static final String SOURCE = """
            define actor SharedEcho as
              susp receive(ActorMail<String> mail): void {
                val request = http.claim(mail.value);
                await sleep(1ms);
                val int admitted = request.admitted_ns;
                val int now = process.monotonic_ns();
                val incoming = request.header("X-Client-Test");
                request.set_header("X-Client-Echo", incoming);
                val timing = request.server_timing;
                val request_id = request.request_id;
                request.set_header("Server-Timing", timing);
                request.set_header("X-Request-Id", request_id);
                request.set_header("X-Actor-Mode", "shared");
                await request.respond(200, "text/plain", "shared");
                return;
              }
            end
            define isolated actor IsolatedEcho as
              susp receive(ActorMail<String> mail): void {
                val request = http.claim(mail.value);
                val body = await request.body_text();
                request.set_header("X-Actor-Mode", "isolated");
                await request.respond(201, "text/plain", body);
                self.end();
                return;
              }
            end
            pub susp fnc main(): void {
              val shared = http.handler("SharedEcho").pooled(2);
              val isolated = http.handler("IsolatedEcho");
              val server = http.listen("127.0.0.1", 0, 16, 1024, 10000);
              stdio.println(server.port);
              loop {
                val request = await server.accept();
                if request.target eq "/__stop" do
                  await request.respond(200, "text/plain", "stop");
                  break;
                elif request.target eq "/shared" do
                  shared.dispatch(borrow! request);
                else
                  isolated.dispatch(borrow! request);
                fi
              }
              await server.shutdown(1000);
              stdio.println(server.completed);
              stdio.println(server.active);
              return;
            }
            """;

    private Process launch(HttpRootAotCompiler.Generated generated, Path output, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-Djava.library.path=" + Path.of("target", "native").toAbsolutePath(),
                "-cp", output + java.io.File.pathSeparator + System.getProperty("java.class.path"),
                generated.binaryName()));
        command.addAll(List.of(arguments));
        return new ProcessBuilder(command).start();
    }

    @Test @Timeout(40)
    void compiledRootOwnsActualAcceptDispatchShutdownAndActorCode() throws Exception {
        Path entry = Files.writeString(root.resolve("main.atto"), SOURCE);
        Path output = root.resolve("compiled");
        var generated = HttpRootAotCompiler.compile(entry, Map.of(), output);
        assertEquals(2, generated.actorTypes());
        assertTrue(generated.labels() > 10);
        assertTrue(generated.javaSources().values().stream().anyMatch(code -> code.contains("http.actorSleep(1L)")));
        for (String java : generated.javaSources().values()) {
            assertFalse(java.contains("OresEvalRootNode"));
            assertFalse(java.contains("Parser"));
            assertFalse(java.contains("Ast."));
        }
        Process process = launch(generated, output, "--allow-net-listen=127.0.0.1:0");
        try (var stdout = new BufferedReader(new InputStreamReader(process.getInputStream()));
             var client = HttpClient.newHttpClient()) {
            String line = stdout.readLine();
            assertNotNull(line, () -> process.exitValue() + ": " + readError(process));
            int port = Integer.parseInt(line);
            String body = "λ🙂";
            for (int i = 0; i < 3; i++) {
                var shared = client.send(request(port, "/shared", ""), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, shared.statusCode());
                assertEquals("shared", shared.body());
                assertEquals("shared", shared.headers().firstValue("X-Actor-Mode").orElseThrow());
                assertTrue(shared.headers().firstValue("Server-Timing").orElseThrow().contains("move-to-claim;dur="));
                assertFalse(shared.headers().firstValue("X-Request-Id").orElseThrow().isBlank());
                assertEquals("client-value", shared.headers().firstValue("X-Client-Echo").orElseThrow());
                var isolated = client.send(request(port, "/isolated", body), HttpResponse.BodyHandlers.ofString());
                assertEquals(201, isolated.statusCode());
                assertEquals(body, isolated.body());
                assertEquals("isolated", isolated.headers().firstValue("X-Actor-Mode").orElseThrow());
            }
            var stop = client.send(request(port, "/__stop", ""), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, stop.statusCode());
            assertEquals("stop", stop.body());
            assertEquals("7", stdout.readLine());
            assertEquals("0", stdout.readLine());
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> readError(process));
            assertNull(stdout.readLine());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        Process denied = launch(generated, output);
        try {
            assertTrue(denied.waitFor(10, TimeUnit.SECONDS));
            assertNotEquals(0, denied.exitValue());
            assertEquals(0, denied.getInputStream().readAllBytes().length);
            assertTrue(readError(denied).contains("permission denied"));
        } finally {
            if (denied.isAlive()) denied.destroyForcibly();
        }
    }

    @Test @Timeout(90)
    void compiledDispatchFreezesConfigurationAndRoutesLinkedOutputAfterSuspension() throws Exception {
        Files.writeString(root.resolve("events.atto"), """
                define pub module events as
                  pub fnc notice(String label): void {
                    if process.unix_ms() > 0 do stdio.println(label); fi
                    return;
                  }
                end
                """);
        Path entry = Files.writeString(root.resolve("main.atto"), """
                use file namespace;
                import module events from "./events.atto";
                define actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val exchange = http.claim(mail.value);
                    await exchange.respond(201, "text/plain", "work");
                    events.notice("actor finished");
                    return;
                  }
                end
                pub define class Dispatcher as
                  val HttpServer server;
                  val HttpHandler worker;
                  let String reply = "original";
                  pub constructor(rebind HttpServer server, rebind HttpHandler worker) {
                    self.server = take! server;
                    self.worker = take! worker;
                  }
                  pub susp route(mut HttpExchange request): void {
                    val started = process.monotonic_ns();
                    if request.target eq "/stop" do
                      await request.respond(200, "text/plain", self.reply);
                      await self.server.shutdown(1000);
                      return;
                    fi
                    self.worker.dispatch(take! request);
                    if process.monotonic_ns() >= started do events.notice("sent"); fi
                    return;
                  }
                  pub start(): Future<void> { return self.server.serve(self, "route", 2); }
                  pub update(mut self)(): void { set self.reply <- "changed"; return; }
                  pub report(): void {
                    stdio.log("drained");
                    stdio.println(self.server.completed);
                    stdio.println(self.server.peak_active);
                    return;
                  }
                end
                pub susp fnc main(): void {
                  val server = http.listen("127.0.0.1", 0, 8, 1024, 10000);
                  val port = server.port;
                  val handler = http.handler("Worker").pooled(2);
                  val dispatcher = new Dispatcher(take! server, take! handler);
                  val serving = dispatcher.start();
                  dispatcher.update();
                  stdio.println(port);
                  await serving;
                  dispatcher.report();
                  return;
                }
                """);
        Path output = root.resolve("dispatch-classes");
        var generated = HttpRootAotCompiler.compile(entry, Map.of(), output);
        Process process = launch(generated, output, "--allow-net-listen=127.0.0.1:0");
        try (var stdout = new BufferedReader(new InputStreamReader(process.getInputStream()));
             var client = HttpClient.newHttpClient()) {
            String line = stdout.readLine();
            assertNotNull(line, () -> readError(process));
            int port = Integer.parseInt(line);
            var work = client.send(request(port, "/work", ""), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, work.statusCode());
            assertEquals("work", work.body());
            assertEquals(java.util.Set.of("actor finished", "sent"), java.util.Set.of(stdout.readLine(), stdout.readLine()));
            var stop = client.send(request(port, "/stop", ""), HttpResponse.BodyHandlers.ofString());
            assertEquals("original", stop.body());
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> readError(process));
            assertEquals("drained", stdout.readLine());
            assertEquals("2", stdout.readLine());
            assertTrue(Integer.parseInt(stdout.readLine()) >= 1);
            assertNull(stdout.readLine());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test @Timeout(40)
    void compiledUnaryPublishesOneResponseAfterActualSourceReturn() throws Exception {
        Path entry = Files.writeString(root.resolve("unary.atto"), """
                define unary http actor Echo receives HttpRequest sends HttpResponse as
                  susp receive(ActorMail<HttpRequest> mail): HttpResponse {
                    val body = await mail.value.body_text();
                    rt cooperate;
                    return http.response(202, "text/plain; charset=utf-8", body);
                  }
                end
                pub susp fnc main(): void {
                  val handler = http.handler("Echo").pooled(1);
                  val server = http.listen("127.0.0.1", 0, 16, 1024, 10000);
                  stdio.println(server.port);
                  loop {
                    val request = await server.accept();
                    if request.target eq "/__stop" do
                      await request.respond(200, "text/plain", "stop");
                      break;
                    fi
                    handler.dispatch(borrow! request);
                  }
                  await server.shutdown(1000);
                  stdio.println(server.completed);
                  stdio.println(server.active);
                  return;
                }
                """);
        Path output = root.resolve("unary-classes");
        var generated = HttpRootAotCompiler.compile(entry, Map.of(), output);
        assertEquals(1, generated.actorTypes());
        assertTrue(generated.javaSources().values().stream().anyMatch(code -> code.contains("http.claimUnary")));
        assertFalse(generated.javaSources().values().stream().anyMatch(code -> code.contains("http.claim(")));
        Process process = launch(generated, output, "--allow-net-listen=127.0.0.1:0");
        try (var stdout = new BufferedReader(new InputStreamReader(process.getInputStream()));
             var client = HttpClient.newHttpClient()) {
            int port = Integer.parseInt(stdout.readLine());
            var requests = new ArrayList<java.util.concurrent.CompletableFuture<HttpResponse<String>>>();
            for (int i = 0; i < 8; i++)
                requests.add(client.sendAsync(request(port, "/echo", "message " + i + " λ 😀"), HttpResponse.BodyHandlers.ofString()));
            for (int i = 0; i < requests.size(); i++) {
                var response = requests.get(i).get(10, TimeUnit.SECONDS);
                assertEquals(202, response.statusCode());
                assertEquals("message " + i + " λ 😀", response.body());
                assertEquals("text/plain; charset=utf-8", response.headers().firstValue("Content-Type").orElseThrow());
            }
            assertEquals("stop", client.send(request(port, "/__stop", ""), HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("9", stdout.readLine());
            assertEquals("0", stdout.readLine());
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> readError(process));
            assertNull(stdout.readLine());
            assertEquals("", readError(process));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test @Timeout(40)
    void actorsUseCurrentEqualityAssignmentAndOwnershipForms() throws Exception {
        Files.writeString(root.resolve("replies.atto"), """
                define pub module replies as
                  pub fnc reply(mut HttpExchange exchange, int status, String body): Future<void> {
                    return exchange.respond(status, "text/plain", body);
                  }
                end
                """);
        Path entry = Files.writeString(root.resolve("forms.atto"), """
                import module replies from "./replies.atto";
                define pub class Entry as
                  let int seen = 0;
                  val HttpHandler handler;
                  pub constructor() { self.handler = http.handler("Counter").pooled(1); }
                  pub send(mut HttpExchange exchange): void {
                    set self.seen <- self.seen + 1;
                    self.handler.dispatch(exchange);
                    return;
                  }
                  pub count(): int { return self.seen; }
                end
                define actor Counter as
                  state { let int count = 0; let int half = 0; }
                  susp receive(ActorMail<String> mail): void using state.write {
                    val half = self.handle_state(critical-write |s| -> {
                      set s.count <- s.count + 1;
                      if s.count != 1 do set s.half <- Integer.div_trunc(s.count, 2); fi
                      return s.half;
                    });
                    val request = http.claim(mail.value);
                    if half == 0 do
                      val Future<void> first = replies.reply(take! request, 200, "zero");
                      await first;
                    elif half != 1 do
                      val Future<void> later = replies.reply(take! request, 200, "more");
                      await later;
                    else
                      val Future<void> one = replies.reply(take! request, 200, "one");
                      await one;
                    fi
                    return;
                  }
                end
                pub susp fnc main(): void {
                  val entry = new Entry();
                  val server = http.listen("127.0.0.1", 0, 16, 1024, 10000);
                  stdio.println(server.port);
                  loop {
                    val request = await server.accept();
                    if request.target == "/__stop" do
                      await request.respond(200, "text/plain", "stop");
                      break;
                    fi
                    entry.send(take! request);
                  }
                  await server.shutdown(1000);
                  stdio.println(entry.count());
                  return;
                }
                """);
        Path output = root.resolve("forms-classes");
        var generated = HttpRootAotCompiler.compile(entry, Map.of(), output);
        Process process = launch(generated, output, "--allow-net-listen=127.0.0.1:0");
        try (var stdout = new BufferedReader(new InputStreamReader(process.getInputStream()));
             var client = HttpClient.newHttpClient()) {
            String line = stdout.readLine();
            assertNotNull(line, () -> readError(process));
            int port = Integer.parseInt(line);
            for (String expected : List.of("zero", "one", "one", "more"))
                assertEquals(expected, client.send(request(port, "/", ""), HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("stop", client.send(request(port, "/__stop", ""), HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("4", stdout.readLine());
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> readError(process));
            assertEquals("", readError(process));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test @Timeout(40)
    void compiledConditionalActorsRetireBranchLocalsAndStreamThroughLoop() throws Exception {
        Path entry = Files.writeString(root.resolve("conditional.atto"), """
                define isolated actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    if request.target eq "/binary" do
                      await request.start(200, "application/octet-stream");
                      loop {
                        val Array<int> chunk = await request.read_chunk(7);
                        if chunk.size eq 0 do break; fi
                        await request.write_bytes(chunk);
                      }
                      await request.finish();
                    elif request.target eq "/abort" do
                      request.abort();
                      self.end();
                      return;
                    elif request.target eq "/missing" do
                      val Option<int> missing = None;
                      missing.unwrap();
                    else
                      await request.respond(201, "text/plain", request.query("value"));
                    fi
                    self.end();
                    return;
                  }
                end
                define isolated actor BrokenStartup as
                  on_start(): void { panic new Error("startup refused"); }
                  receive(ActorMail<String> mail): void { self.end(); return; }
                end
                pub susp fnc main(): void {
                  val handler = http.handler("Worker");
                  val broken = http.handler("BrokenStartup");
                  val server = http.listen("127.0.0.1", 0, 16, 1024, 10000);
                  stdio.println(server.port);
                  loop {
                    val request = await server.accept();
                    if request.target eq "/__stop" do
                      await request.respond(200, "text/plain", "stop");
                      break;
                    elif request.target eq "/startup" do
                      broken.dispatch(borrow! request);
                    else
                      handler.dispatch(borrow! request);
                    fi
                  }
                  await server.shutdown(1000);
                  stdio.println(server.active);
                  return;
                }
                """);
        Path output = root.resolve("conditional-classes");
        var generated = HttpRootAotCompiler.compile(entry, Map.of(), output);
        assertTrue(generated.javaSources().values().stream().anyMatch(code -> code.contains(".readChunk(") && code.contains("pc = ")));
        Process process = launch(generated, output, "--allow-net-listen=127.0.0.1:0");
        try (var stdout = new BufferedReader(new InputStreamReader(process.getInputStream()));
             var client = HttpClient.newHttpClient()) {
            int port = Integer.parseInt(stdout.readLine());
            byte[] body = new byte[113];
            for (int i = 0; i < body.length; i++) body[i] = (byte) (i * 177);
            var binary = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/binary"))
                    .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var echoed = client.send(binary, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, echoed.statusCode());
            assertArrayEquals(body, echoed.body());
            var text = client.send(request(port, "/echo?value=source", ""), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, text.statusCode());
            assertEquals("source", text.body());
            assertEquals(500, client.send(request(port, "/abort", ""), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(500, client.send(request(port, "/missing", ""), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(500, client.send(request(port, "/startup", ""), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals("stop", client.send(request(port, "/__stop", ""), HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("0", stdout.readLine());
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> readError(process));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test
    void unsupportedNonparkingRootLoopHasNoArtifact() throws Exception {
        Path entry = Files.writeString(root.resolve("loop.atto"), """
                pub susp fnc main(): void {
                  loop { val int value = 1; }
                  return;
                }
                """);
        Path output = root.resolve("no-classes");
        assertThrows(RuntimeException.class, () -> HttpRootAotCompiler.compile(entry, Map.of(), output));
        assertFalse(Files.exists(output));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return exchange.respond(200, \"text/plain\", \"ok\");",
            "val Future<void> pending = exchange.respond(200, \"text/plain\", \"ok\"); return pending;",
            "return exchange.respond_bytes(200, \"application/octet-stream\", Array.of(42));",
            "val response = http.response(200, \"text/plain\", \"ok\"); return exchange.respond_response(response);",
            "if exchange.target eq \"/\" do return exchange.respond(201, \"text/plain\", \"yes\"); fi"
                    + " return exchange.respond(403, \"text/plain\", \"no\");",
    })
    void usingTheResponseKeepsTheExchange(String body) {
        for (String parameter : List.of("mut HttpExchange exchange", "rebind mut HttpExchange exchange")) {
            String source = "fnc reply(" + parameter + "): Future<void> { " + body + " }\n"
                    + "fnc pass(rebind mut HttpExchange request): Future<void> { return reply(take! request); }\n";
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
            var lent = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(source.replace("take! request", "borrow! request")));
            assertTrue(lent.getMessage().contains("E_OWNERSHIP"), lent::toString);
        }
    }

    @Test
    void borrowedResponseReceiptCannotEscapeOrBeRetained() {
        String[] rejected = {
                """
                fnc reply(borrow mut HttpExchange exchange): Future<void> {
                  return exchange.respond(200, "text/plain", "ok");
                }
                """,
                """
                fnc reply(mut HttpExchange exchange): void {
                  val callback = exchange.respond;
                  return;
                }
                """
        };
        for (String source : rejected) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(source));
            assertTrue(failure.getMessage().contains("E_BORROW"), failure::toString);
            assertTrue(failure.getMessage().contains("borrowed exchange"), failure::toString);
        }
        var readonly = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                fnc reply(rebind HttpExchange exchange): void {
                  val view = borrow! exchange;
                  view.respond(200, "text/plain", "wrong");
                  return;
                }
                """));
        assertTrue(readonly.getMessage().contains("E_MUTABILITY"), readonly::toString);
    }

    @Test
    void discardedBorrowedResponseAndIndependentOwnedReceiptRemainValid() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck("""
                define class Counter as pub let int value = 0; end
                fnc middleware(mut HttpExchange exchange): bool {
                  exchange.respond(403, "text/plain", "denied");
                  return false;
                }
                fnc middleware_bytes(mut HttpExchange exchange): void {
                  exchange.respond_bytes(403, "application/octet-stream", Array.of(42));
                  return;
                }
                fnc owned_reply(mut Counter count, mut HttpExchange exchange): Future<void> {
                  set count.value <- 42;
                  return exchange.respond(200, "text/plain", "ok");
                }
                fnc run(mut HttpExchange request): bool { return middleware(borrow! request); }
                """));
    }

    @Test
    void linkedBorrowedResponseFailsOwnershipBeforeHttpCodeGeneration() throws Exception {
        Files.writeString(root.resolve("reply.atto"), """
                define pub module reply as
                  pub fnc send(mut HttpExchange exchange): Future<void> {
                    return exchange.respond(200, "text/plain", "wrong");
                  }
                end
                """);
        Path entry = Files.writeString(root.resolve("borrowed.atto"),
                "import module reply from \"./reply.atto\";\n" + SOURCE.replace(
                        "await request.respond(200, \"text/plain\", \"shared\");",
                        "await reply.send(borrow! request);"));
        Path output = root.resolve("borrowed-classes");
        var failure = assertThrows(RuntimeException.class, () -> HttpRootAotCompiler.compile(entry, Map.of(), output));
        assertTrue(failure.getMessage().contains("E_OWNERSHIP"), failure::toString);
        assertFalse(Files.exists(output));
    }

    @Test
    void callersAreCheckedAgainWhenABodyStartsToKeepTheExchange() {
        String writes = "pub fnc reply(mut HttpExchange exchange): void { exchange.set_header(\"X-A\", \"b\"); return; }";
        String caller = "import fnc reply from \"./reply.atto\";\n"
                + "pub fnc run(rebind mut HttpExchange request): void { reply(take! request); return; }";
        var compiler = new IncrementalCompiler();
        compiler.compile(Map.of("reply.atto", writes, "main.atto", caller));
        var sameLoan = compiler.compile(Map.of("reply.atto", writes.replace("X-A", "X-C"), "main.atto", caller));
        assertTrue(sameLoan.rebuilt("reply.atto") && sameLoan.reused("main.atto"));
        var kept = compiler.compile(Map.of("reply.atto", writes.replace("exchange.set_header(\"X-A\", \"b\")",
                "val pending = exchange.respond(200, \"text/plain\", \"ok\")"), "main.atto", caller));
        assertTrue(kept.rebuilt("main.atto"));
    }

    private static HttpRequest request(int port, String path, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5)).header("X-Client-Test", "client-value");
        return (body.isEmpty() ? request.GET() : request.POST(HttpRequest.BodyPublishers.ofString(body))).build();
    }

    private static String readError(Process process) {
        try { return new String(process.getErrorStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
        catch (java.io.IOException failure) { return failure.toString(); }
    }
}
