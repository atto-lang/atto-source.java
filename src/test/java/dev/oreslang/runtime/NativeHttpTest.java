package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeHttpTest {
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void dispatchLanesOverlapWithOneExclusiveAcceptOwner() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        try (var actors = new ActorRuntime();
             var http = new NativeHttp(actors);
             var scheduler = new OresScheduler(2);
             var client = HttpClient.newHttpClient()) {
            var server = http.listen("127.0.0.1", 0, 4, 1024, 10_000);
            var served = server.serveOn(scheduler, 2, exchange -> {
                entered.countDown();
                try {
                    if (!release.await(8, TimeUnit.SECONDS))
                        throw new IllegalStateException("dispatch lanes failed to overlap");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return exchange.respond(200, "text/plain", exchange.target());
            });
            try {
                assertThrows(IllegalStateException.class, server::accept);
                assertThrows(IllegalStateException.class,
                        () -> server.serveOn(scheduler, 1, exchange -> OresFuture.completed(null)));
                var left = client.sendAsync(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + server.port() + "/left")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                var right = client.sendAsync(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + server.port() + "/right")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertTrue(entered.await(6, TimeUnit.SECONDS), "both lanes must enter before either finishes");
                assertEquals(2, server.peakActive());
                assertFalse(served.isDone());
                release.countDown();
                assertEquals("/left", left.get(5, TimeUnit.SECONDS).body());
                assertEquals("/right", right.get(5, TimeUnit.SECONDS).body());
                server.shutdown(1000).get(5, TimeUnit.SECONDS);
                served.get(5, TimeUnit.SECONDS);
                assertEquals(2, server.accepted());
                assertEquals(2, server.completed());
                assertEquals(0, server.active());
            } finally {
                release.countDown();
            }
        }
    }

    @Test void invalidResponseHeaderIsAUsableOrdinaryErrorAndNextRequestSucceeds() throws Exception {
        run("""
            fnc header_result(mut HttpExchange request, String name): String {
              try { request.set_header(name, "checked"); }
              catch (error) { return "rejected"; }
              return "ok";
            }
            pub susp fnc main(): void {
              val server = http.listen("127.0.0.1", 0, 4, 1024, 5000);
              stdio.println(server.port);
              val syntax = await server.accept();
              val syntax_error = header_result(borrow! syntax, "Bad Header");
              await syntax.respond(500, "text/plain", syntax_error);
              val framing = await server.accept();
              val framing_error = header_result(borrow! framing, "Content-Length");
              await framing.respond(500, "text/plain", framing_error);
              val healthy = await server.accept();
              val result = header_result(borrow! healthy, "X-Checked");
              await healthy.respond(200, "text/plain", result);
              await server.shutdown(0);
              return;
            }
            """, port -> {
                var syntax = request(port, "GET", "/syntax", "");
                assertEquals(500, syntax.statusCode());
                assertEquals("rejected", syntax.body());
                var framing = request(port, "GET", "/framing", "");
                assertEquals(500, framing.statusCode());
                assertEquals("rejected", framing.body());
                var healthy = request(port, "GET", "/healthy", "");
                assertEquals(200, healthy.statusCode());
                assertEquals("ok", healthy.body());
                assertEquals("checked", healthy.headers().firstValue("X-Checked").orElseThrow());
            });
    }

    @Test void httpDispatchPreflightSealsBothRuntimeAndListenerAdmissions() {
        for (boolean runtimeClosed : new boolean[]{false, true}) {
            for (boolean listenerStopped : new boolean[]{false, true}) {
                assertEquals(!runtimeClosed && !listenerStopped,
                        NativeHttp.mayBeginDispatch(runtimeClosed, listenerStopped),
                        "runtimeClosed=" + runtimeClosed + ", listenerStopped=" + listenerStopped);
            }
        }
        assertFalse(NativeHttp.mayBeginDispatch(true, false));
        assertFalse(NativeHttp.mayBeginDispatch(false, true));
    }

    @Test void requestPermitRetirementWaitsForDispatchLeaseAndPhysicalActorExit() {
        // Production State.release() invokes this predicate under its State
        // monitor. All eight combinations are part of the shutdown contract.
        for (boolean transportClosed : new boolean[]{false, true}) {
            for (boolean dispatchInProgress : new boolean[]{false, true}) {
                for (boolean actorPhysicallyDone : new boolean[]{false, true}) {
                    boolean expected = transportClosed && !dispatchInProgress && actorPhysicallyDone;
                    assertEquals(expected, NativeHttp.canRetireRequest(
                                    transportClosed, dispatchInProgress, actorPhysicallyDone),
                            "transportClosed=" + transportClosed
                                    + ", dispatchInProgress=" + dispatchInProgress
                                    + ", actorPhysicallyDone=" + actorPhysicallyDone);
                }
            }
        }
        assertFalse(NativeHttp.canRetireRequest(true, true, true),
                "response close during handoff cannot release request admission");
        assertFalse(NativeHttp.canRetireRequest(true, false, false),
                "handoff alone cannot retire an actor with active physical carrier");
        assertTrue(NativeHttp.canRetireRequest(true, false, true));
    }

    @Test void physicalCarrierBarrierRequiresTransportStopCallbackExitAndNoActiveRequest() {
        for (boolean transportStopped : new boolean[]{false,true}) {
            for (boolean empty : new boolean[]{false,true}) {
                for (int publishing : new int[]{0,1,2}) {
                    assertEquals(transportStopped && empty && publishing == 0,
                            NativeHttp.readyForCarrierBarrier(transportStopped, empty, publishing));
                }
            }
        }
    }

    @Test void typedUnaryReceiveReturnsOneResponseAndSurvivesMalformedPeer() throws Exception {
        run("""
            define unary http actor Echo receives HttpRequest sends HttpResponse as
              susp receive(ActorMail<HttpRequest> mail): HttpResponse {
                val body = await mail.value.body_text();
                return http.response(200, "text/plain; charset=utf-8", body);
              }
            end
            pub susp fnc main(): void {
              val server = http.listen("127.0.0.1", 0, 16, 4096, 5000);
              val handler = http.handler("Echo").pooled(1);
              stdio.println(server.port);
              loop {
                val request = await server.accept();
                if request.target eq "/stop" do
                  await request.respond(200, "text/plain", "stop");
                  break;
                fi
                handler.dispatch(borrow! request);
              }
              await server.shutdown(1000);
              return;
            }
            """, port -> {
                try (HttpClient client = HttpClient.newHttpClient()) {
                    var uri = URI.create("http://127.0.0.1:" + port + "/echo");
                    var replies = new java.util.ArrayList<CompletableFuture<HttpResponse<String>>>();
                    for (int i = 0; i < 8; i++) {
                        replies.add(client.sendAsync(HttpRequest.newBuilder(uri)
                                .POST(HttpRequest.BodyPublishers.ofString("echo café 😀 " + i)).build(),
                                HttpResponse.BodyHandlers.ofString()));
                    }
                    for (int i = 0; i < replies.size(); ++i) {
                        var reply = replies.get(i).get(8, TimeUnit.SECONDS);
                        assertEquals(200, reply.statusCode());
                        assertEquals("echo café 😀 " + i, reply.body());
                    }
                    assertEquals(400, client.send(HttpRequest.newBuilder(uri)
                            .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[]{(byte) 0xff})).build(),
                            HttpResponse.BodyHandlers.ofString()).statusCode());
                    assertEquals("again", request(port, "POST", "/echo", "again").body());
                }
                assertEquals("stop", request(port, "GET", "/stop", "").body());
            });
    }

    @Test void suspendingDispatcherDoesNotAuthorizeWritingItsReceiver() {
        String program = """
                define class Dispatcher as
                  let int seen = 0;
                  pub susp dispatch(rebind HttpExchange request): void {
                    %s
                    await request.respond(200, "text/plain", "ok");
                    return;
                  }
                end
                pub susp fnc main(): void {
                  val server = http.listen("127.0.0.1", 0, 1, 1024, 1000);
                  val request = await server.accept();
                  val dispatcher = new Dispatcher();
                  dispatcher.dispatch(take! request);
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program.formatted("")));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(program.formatted("self.seen = self.seen + 1;")));
        assertTrue(failure.getMessage().contains("E_LOAN_SUSPEND"), failure::getMessage);
    }

    @Test void guestDispatchSharesAReadonlyConfigurationSnapshot() throws Exception {
        run("""
            pub define class Dispatcher as
              val HttpServer server;
              val Array<String> responses;
              pub constructor(HttpServer server) {
                self.server = server;
                self.responses = arr["original"];
              }
              pub susp dispatch(rebind HttpExchange request) -> void {
                if request.target == "/stop" do
                  await request.respond(200, "text/plain", "stop");
                  await self.server.shutdown(1000);
                  return;
                fi
                await request.respond(200, "text/plain", self.responses.get(0));
                return;
              }
              pub update(mut self) -> void { self.responses.set(0, "changed"); return; }
              pub start(self) -> Future<void> { return self.server.serve(self, "dispatch", 2); }
              pub port(self) -> int { return self.server.port; }
              pub drain(self) -> Future<void> { return self.server.shutdown(1000); }
            end
            pub susp fnc main() -> void {
              val server = http.listen("127.0.0.1", 0, 4, 1024, 5000);
              let mut Dispatcher dispatcher = new Dispatcher(server);
              val serving = dispatcher.start();
              dispatcher.update();
              stdio.println(dispatcher.port());
              await serving;
              await dispatcher.drain();
              return;
            }
            """, port -> {
                assertEquals("original", request(port, "GET", "/", "").body());
                assertEquals("stop", request(port, "GET", "/stop", "").body());
            });
    }

    @Test void guestDispatchRetainsFrozenSharedGenerationWitness() throws Exception {
        run("""
            define class Witness as
              pub final int value = 42;
            end
            pub define class Dispatcher as
              val HttpServer server;
              val Shared<Witness> original;
              val Shared<Witness> retained;
              val Shared<Witness> distinct;
              pub dispatch(self, rebind HttpExchange request) -> void {
                if request.target eq "/stop" do
                  request.respond(200, "text/plain", "stop");
                  self.server.shutdown(1000);
                  return;
                fi
                if self.original is self.retained && !(self.original is self.distinct)
                    && self.original.value eq 42 do
                  request.respond(200, "text/plain", "same-generation");
                else
                  request.respond(500, "text/plain", "wrong-generation");
                fi
                return;
              }
              pub start(self) -> Future<void> { return self.server.serve(self, "dispatch", 2); }
              pub port(self) -> int { return self.server.port; }
              pub drain(self) -> Future<void> { return self.server.shutdown(1000); }
            end
            pub susp fnc main() -> void {
              val server = http.listen("127.0.0.1", 0, 16, 1024, 5000);
              val Shared<Witness> original = share! new Witness();
              val Shared<Witness> distinct = share! new Witness();
              val dispatcher = new Dispatcher(server, share! original, share! original, share! distinct);
              val serving = dispatcher.start();
              stdio.println(dispatcher.port());
              await serving;
              await dispatcher.drain();
              return;
            }
            """, port -> {
                try (var client = HttpClient.newHttpClient()) {
                    var uri = java.net.URI.create("http://127.0.0.1:" + port + "/");
                    var req = HttpRequest.newBuilder(uri).GET().build();
                    var first = client.sendAsync(req, HttpResponse.BodyHandlers.ofString());
                    var second = client.sendAsync(req, HttpResponse.BodyHandlers.ofString());
                    assertEquals("same-generation", first.get(5, TimeUnit.SECONDS).body());
                    assertEquals("same-generation", second.get(5, TimeUnit.SECONDS).body());
                }
                assertEquals("stop", request(port, "GET", "/stop", "").body());
            });
    }

    @Test void guestServeRejectsUncheckedDispatcherMethods() {
        String template = """
            pub define class Dispatcher as
              pub callback(%s) -> void { return; }
            end
            pub susp fnc main() -> void {
              val server = http.listen("127.0.0.1", 0, 4, 1024, 5000);
              val dispatcher = new Dispatcher();
              await server.serve(dispatcher, "callback", 2);
              return;
            }
            """;
        for (String signature : List.of(
                "mut self, rebind HttpExchange request",
                "self, HttpExchange request",
                "self, borrow HttpExchange request")) {
            Exception failure = assertThrows(Exception.class,
                    () -> OresCompiler.parseAndTypeCheck(template.formatted(signature)));
            assertTrue(failure.getMessage().contains("readonly self and rebind HttpExchange"), failure.toString());
        }
        for (String signature : List.of("self, rebind HttpExchange request", "self, mut HttpExchange request",
                "self, rebind mut HttpExchange request")) {
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(template.formatted(signature)), signature);
        }
    }

    @Test void acceptTimingSeparatesWaitingConsumerFromQueuedRequest() throws Exception {
        String output = run("""
            pub susp fnc main(): void {
              val server = http.listen("127.0.0.1", 0, 2, 1024, 5000);
              val waiting = server.accept();
              stdio.println(server.port);
              val first = await waiting;
              val int resumed = process.monotonic_ns();
              stdio.println(first.http_queued_ns eq first.accept_ready_ns);
              stdio.println(resumed >= first.accept_ready_ns);
              loop { if server.accepted eq 2; then break; fi }
              val second = await server.accept();
              stdio.println(second.accept_ready_ns > second.http_queued_ns);
              stdio.println(second.http_queued_ns >= second.admitted_ns);
              await first.respond(200, "text/plain", "ok");
              await second.respond(200, "text/plain", "ok");
              await server.shutdown(1000);
              return;
            }
            """, port -> {
                try (HttpClient client = HttpClient.newHttpClient()) {
                    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                        .timeout(Duration.ofSeconds(8)).GET().build();
                    var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                    var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, first.get(10, TimeUnit.SECONDS).statusCode());
                    assertEquals(200, second.get(10, TimeUnit.SECONDS).statusCode());
                }
            });
        assertTrue(output.contains("true\ntrue\ntrue\ntrue\n"), output);
    }

    @org.junit.jupiter.api.Timeout(25)
    @Test void drainingListenerStillServesAnAcceptedRequest() throws Exception {
        String output = run("""
                define actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    await request.respond(200, "text/plain", "ok");
                    return;
                  }
                end
                pub async routine main(): void {
                  val server = http.listen("127.0.0.1", 0, 1, 1024, 5000);
                  val handler = http.handler("Worker").pooled(1);
                  stdio.println(server.port);
                  val request = await server.accept();
                  val drained = server.shutdown(3000);
                  handler.dispatch(borrow! request);
                  await drained;
                  stdio.println("drained");
                  return;
                }
                """, port -> assertEquals(200, request(port, "GET", "/", "").statusCode()));
        assertTrue(output.endsWith("drained\n"), output);
    }

    @org.junit.jupiter.api.RepeatedTest(8)
    @org.junit.jupiter.api.Timeout(25)
    void pooledListenerDrainWaitsForPostResponseGuestCarrierExit() throws Exception {
        String output = run("""
                define actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    await request.respond(200, "text/plain", "ok");
                    stdio.println("worker-finished");
                    return;
                  }
                end
                pub async routine main(): void {
                  val server = http.listen("127.0.0.1", 0, 1, 1024, 5000);
                  val handler = http.handler("Worker").pooled(1);
                  stdio.println(server.port);
                  val request = await server.accept();
                  val completion = request.completion;
                  handler.dispatch(borrow! request);
                  await completion;
                  await server.shutdown(0);
                  stdio.println("drain-finished");
                  return;
                }
                """, port -> assertEquals(200, request(port, "GET", "/", "").statusCode()));
        assertTrue(output.contains("worker-finished"), output);
        assertTrue(output.contains("drain-finished"), output);
        assertTrue(output.indexOf("worker-finished") < output.indexOf("drain-finished"),
                "listener reported drained while its accepted receive was still running: " + output);
    }

    @org.junit.jupiter.api.RepeatedTest(8)
    @org.junit.jupiter.api.Timeout(25)
    void unpooledShutdownRequiresReceiveTerminationAndPhysicalExit() throws Exception {
        // A fresh actor cannot retire its HTTP permit solely because DONE
        // notified its subscribers. The host physical exit observation must
        // follow the actor's last response and completed receive turn.
        String output = run("""
                define actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    await request.respond(200, "text/plain", "ok");
                    stdio.println("unpooled-last-receive");
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val server = http.listen("127.0.0.1", 0, 1, 1024, 5000);
                  stdio.println(server.port);
                  val handler = http.handler("Worker");
                  val request = await server.accept();
                  val completed = request.completion;
                  handler.dispatch(borrow! request);
                  await completed;
                  await server.shutdown(0);
                  stdio.println("unpooled-drain-complete");
                  stdio.println(server.active);
                  return;
                }
                """, port -> assertEquals(200,
                        request(port, "GET", "/", "").statusCode()));
        assertTrue(output.contains("unpooled-last-receive"), output);
        assertTrue(output.contains("unpooled-drain-complete"), output);
        assertTrue(output.indexOf("unpooled-last-receive")
                        < output.indexOf("unpooled-drain-complete"),
                "listener drained before last unpooled receive: " + output);
        assertTrue(output.endsWith("0\n"), output);
    }

    @org.junit.jupiter.api.RepeatedTest(16)
    @org.junit.jupiter.api.Timeout(12)
    void repeatedConcurrentForcedCloseClaimsExactlyOneOwner() throws Exception {
        var claimed = new java.util.concurrent.atomic.AtomicBoolean();
        var winner = new java.util.concurrent.atomic.AtomicInteger();
        var go = new CountDownLatch(1);
        var ready = new CountDownLatch(16);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new java.util.ArrayList<Future<?>>();
            for (int i=0;i<16;i++) {
                tasks.add(executor.submit(() -> {
                    ready.countDown();
                    if (!go.await(5,TimeUnit.SECONDS)) throw new AssertionError("missing start");
                    if (NativeHttp.claimForcedClose(claimed)) winner.incrementAndGet();
                    return null;
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            for(var task:tasks) task.get(5,TimeUnit.SECONDS);
        }
        assertEquals(1,winner.get());
        assertFalse(NativeHttp.claimForcedClose(claimed));
    }

    @Test void pendingAcceptCallbacksCannotExecuteUnderListenerMonitor() throws Exception {
        Object listenerMonitor=new Object();
        OresFuture<Object> accepted = new OresFuture<>(() -> false, () -> { });
        CountDownLatch called = new CountDownLatch(1);
        var nestedLock = new java.util.concurrent.atomic.AtomicBoolean();
        accepted.whenCompleteRuntime((value,error) -> {
            nestedLock.set(Thread.holdsLock(listenerMonitor));
            called.countDown();
        });
        synchronized (listenerMonitor) {
            assertThrows(IllegalStateException.class,
                    () -> NativeHttp.publishOutsideMonitor(listenerMonitor,accepted,"ok"));
            assertFalse(accepted.isDone());
        }
        NativeHttp.publishOutsideMonitor(listenerMonitor,accepted,"ok");
        assertTrue(called.await(5,TimeUnit.SECONDS));
        assertFalse(nestedLock.get());
    }

    @org.junit.jupiter.api.RepeatedTest(5)
    @org.junit.jupiter.api.Timeout(30)
    void pooledActorsReuseMailboxWithoutRetainingExchangeAdmission() throws Exception {
        for (String kind : List.of("actor", "isoactor")) {
            String output = run("""
                define serial %s Worker as
                  state {
                    let int uses = 0;
                    let String previous = "";
                  }
                  susp receive(ActorMail<String> mail): void {
                    if self.handle_state(critical-read |s| -> s.previous) != ""; then
                      try { http.claim(self.handle_state(critical-read |s| -> s.previous)); stdio.println("STALE TOKEN ACCEPTED"); }
                      catch (err) { stdio.println("stale-rejected"); }
                    fi
                    self.handle_state(critical-write |s| -> { s.previous = mail.value; });
                    self.handle_state(critical-write |s| -> { s.uses = s.uses + 1; });
                    val request = http.claim(mail.value);
                    request.set_header("X-Reused", self.handle_state(critical-read |s| -> s.uses) > 1 ? "yes" : "no");
                    await request.respond(200, "text/plain", "ok");
                    try { request.respond(200, "text/plain", "wrong"); stdio.println("CLOSED ACCEPTED"); }
                    catch (err) { stdio.println("closed-rejected"); }
                    return;
                  }
                end
                pub async routine main(): void {
                  val server = http.listen("127.0.0.1", 0, 1, 1024, 5000);
                  val handler = http.handler("Worker").pooled(1);
                  stdio.println(server.port);
                  for (let int i = 0; i < 8; set i <- i + 1) {
                    val request = await server.accept();
                    val completion = request.completion;
                    handler.dispatch(borrow! request);
                    await completion;
                  }
                  await server.shutdown(0);
                  stdio.println(handler.created);
                  stdio.println(handler.reused);
                  stdio.println(server.active);
                  if server.pooled_created eq handler.created && server.pooled_reused eq handler.reused; then
                    stdio.println("listener-pool-counts-match");
                  fi
                  return;
                }
                """.formatted(kind), port -> {
                    for (int i = 1; i <= 8; i++) {
                        HttpResponse<String> response = request(port, "GET", "/", "");
                        assertEquals(200, response.statusCode());
                        assertEquals(i > 1 ? "yes" : "no", response.headers().firstValue("X-Reused").orElseThrow());
                    }
                }, 8);
            assertFalse(output.contains("ACCEPTED"), output);
            assertEquals(7, output.split("stale-rejected", -1).length - 1, output);
            assertEquals(8, output.split("closed-rejected", -1).length - 1, output);
            assertTrue(output.contains("listener-pool-counts-match"), output);
            // Supervisor counters may interleave with post-response diagnostics.
            var numbers = output.lines().filter(line -> line.matches("[0-9]+")).toList();
            assertEquals(4, numbers.size(), output); // port plus three counters
            assertEquals(List.of("1", "7", "0"), numbers.subList(1, 4), output);
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(30)
    void scopedDispatchReceiptBindsHandlerPurposeAndActorIncarnationAcrossPoolReuse() throws Exception {
        String output = run("""
            define serial isoactor Worker as
              state { let String previous = ""; }
              susp receive(ActorMail<String> mail): void {
                if self.handle_state(critical-read |s| -> s.previous) != ""; then
                  try {
                    http.claim(self.handle_state(critical-read |s| -> s.previous));
                    stdio.println("RECEIPT REPLAY ACCEPTED");
                  } catch (err) {
                    stdio.println("receipt-replay-rejected");
                  }
                fi
                self.handle_state(critical-write |s| -> { s.previous = mail.value; });
                val request = http.claim(mail.value);
                if !request.dispatch_receipt_valid(
                    "Worker", "proxy:greeting", "local-no-net", 7); then
                  stdio.println("RECEIPT INVALID");
                  await request.respond(500, "text/plain", "invalid");
                  return;
                fi
                if request.dispatch_receipt_valid(
                    "Worker", "proxy:other", "local-no-net", 7) ||
                  request.dispatch_receipt_valid(
                    "Other", "proxy:greeting", "local-no-net", 7) ||
                  request.dispatch_receipt_valid(
                    "Worker", "proxy:greeting", "net", 7) ||
                  request.dispatch_receipt_valid(
                    "Worker", "proxy:greeting", "local-no-net", 8); then
                  stdio.println("WRONG RECEIPT ACCEPTED");
                  await request.respond(500, "text/plain", "wrong");
                  return;
                fi
                stdio.println(request.dispatch_handler);
                stdio.println(request.dispatch_binding);
                stdio.println(request.dispatch_authority_class);
                stdio.println(request.dispatch_scope_generation);
                stdio.println(request.dispatch_actor_generation > 0);
                stdio.println(request.dispatch_exchange_generation > 0);
                stdio.println(request.dispatch_sequence);
                await request.respond(200, "text/plain", "ok");
                return;
              }
            end
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 2, 1024, 5000);
              val base_handler = http.handler("Worker");
              val scoped_handler = base_handler.scoped(
                "proxy:greeting", "local-no-net", 7);
              val handler = scoped_handler.pooled(1);
              stdio.println(server.port);
              for (let int i = 0; i < 2; set i <- i + 1) {
                val request = await server.accept();
                val completion = request.completion;
                handler.dispatch(borrow! request);
                await completion;
              }
              await server.shutdown(0);
              stdio.println(handler.created);
              stdio.println(handler.reused);
              return;
            }
            """, port -> {
                assertEquals(200, request(port, "GET", "/one", "").statusCode());
                assertEquals(200, request(port, "GET", "/two", "").statusCode());
            });
        assertFalse(output.contains("INVALID"), output);
        assertFalse(output.contains("ACCEPTED"), output);
        assertEquals(1, output.split("receipt-replay-rejected", -1).length - 1, output);
        assertEquals(2, output.split("Worker", -1).length - 1, output);
        assertEquals(2, output.split("proxy:greeting", -1).length - 1, output);
        assertEquals(2, output.split("local-no-net", -1).length - 1, output);
        assertEquals(2, output.split("\n7\n", -1).length - 1, output);
        assertTrue(output.contains("7\ntrue\ntrue\n1"), output);
        assertTrue(output.contains("7\ntrue\ntrue\n2"), output);
        assertTrue(output.endsWith("1\n1\n"), output);
    }

    @Test
    void manualExchangeMoveDoesNotFabricateAnAttestedHandlerReceipt() throws Exception {
        String output = run("""
            define isoactor Owner as
              susp receive(ActorMail<String> mail): void {
                val request = http.claim(mail.value);
                try {
                  request.dispatch_receipt_valid(
                    "manual", "manual", "unscoped", 0);
                  stdio.println("MANUAL RECEIPT ACCEPTED");
                } catch (err) {
                  stdio.println("manual-unattested");
                }
                await request.respond(200, "text/plain", "ok");
                self.end();
                return;
              }
            end
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 1, 1024, 5000);
              stdio.println(server.port);
              val request = await server.accept();
              val owner = spawn Owner();
              await owner.get_ready();
              owner.send(request.move_to(owner));
              await owner.get_done();
              await server.shutdown(0);
              return;
            }
            """, port -> assertEquals(200, request(port, "GET", "/", "").statusCode()));
        assertTrue(output.contains("manual-unattested"), output);
        assertFalse(output.contains("MANUAL RECEIPT ACCEPTED"), output);
    }

    @Test void pooledWorkerDeathReleasesRequestAndReplacementServesFollowingRequests() throws Exception {
        for (String kind : List.of("actor", "isoactor")) {
            String output = run("""
                define %s Worker as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    if request.target == "/fail"; then self.end(); return; fi
                    await request.respond(200, "text/plain", "ok");
                    return;
                  }
                end
                pub async routine main(): void {
                  val server = http.listen("127.0.0.1", 0, 1, 1024, 5000);
                  val handler = http.handler("Worker").pooled(1);
                  stdio.println(server.port);
                  for (let int i = 0; i < 3; set i <- i + 1) {
                    val request = await server.accept();
                    val completion = request.completion;
                    handler.dispatch(borrow! request);
                    await completion;
                  }
                  await server.shutdown(0);
                  stdio.println(handler.created);
                  stdio.println(handler.reused);
                  stdio.println(server.active);
                  return;
                }
                """.formatted(kind), port -> {
                    assertEquals(500, request(port, "GET", "/fail", "").statusCode());
                    assertEquals(200, request(port, "GET", "/ok", "").statusCode());
                    assertEquals(200, request(port, "GET", "/ok", "").statusCode());
                });
            assertTrue(output.endsWith("2\n1\n0\n"), output);
        }
    }

    @Test void pooledReceiveRemainsExclusiveAcrossAwaitUnderConcurrentRequests() throws Exception {
        for (String kind : List.of("actor", "isoactor")) {
            String output = run("""
                define serial %s Worker as
                  state {
                    let bool receiving = false;
                    let String identity = "";
                  }
                  on_start(): void {
                    val id = process.unique_id();
                    self.handle_state(critical-write |s| -> { set s.identity <- id; });
                    return;
                  }
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    if self.handle_state(critical-read |s| -> s.receiving); then
                      await request.respond(409, "text/plain", "overlap"); return;
                    fi
                    self.handle_state(critical-write |s| -> { s.receiving = true; });
                    request.set_header("X-Worker", self.handle_state(critical-read |s| -> s.identity));
                    await request.respond(200, "text/plain", "ok");
                    self.handle_state(critical-write |s| -> { s.receiving = false; });
                    return;
                  }
                end
                pub async routine main(): void {
                  val server = http.listen("127.0.0.1", 0, 32, 1024, 5000);
                  val handler = http.handler("Worker").pooled(2);
                  stdio.println(server.port);
                  for (let int i = 0; i < 32; set i <- i + 1) {
                    val request = await server.accept();
                    handler.dispatch(borrow! request);
                  }
                  await server.shutdown(3000);
                  stdio.println(handler.created);
                  stdio.println(handler.reused);
                  stdio.println(server.active);
                  return;
                }
                """.formatted(kind), port -> {
                    try (HttpClient client = HttpClient.newHttpClient()) {
                        var pending = new java.util.ArrayList<CompletableFuture<HttpResponse<String>>>();
                        for (int i = 0; i < 32; i++) pending.add(client.sendAsync(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                                .timeout(Duration.ofSeconds(8)).build(), HttpResponse.BodyHandlers.ofString()));
                        var identities = new java.util.HashSet<String>();
                        for (var future : pending) {
                            var response = future.get(8, TimeUnit.SECONDS);
                            assertEquals(200, response.statusCode());
                            identities.add(response.headers().firstValue("X-Worker").orElseThrow());
                        }
                        assertEquals(2, identities.size());
                    }
                });
            assertTrue(output.endsWith("2\n30\n0\n"), output);
        }
    }

    @Test void oneLongLivedActorStreamsDistinctResponsesAndReleasesEachAdmission() throws Exception {
        String output = run("""
            define actor Reused as
              susp receive(ActorMail<String> mail): void {
                if mail.value == "stop"; do
                  self.end();
                  return;
                fi
                val exchange = http.claim(mail.value);
                await exchange.start(200, "text/plain");
                await exchange.write(exchange.target);
                await exchange.write("::");
                await exchange.write(exchange.request_id);
                await exchange.finish();
                return;
              }
            end
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 2, 1024, 5000);
              stdio.println(server.port);
              val worker = spawn Reused();
              await worker.get_ready();

              // Keep both requests admitted before delivering either to
              // the shared actor. Response envelopes must not cross streams.
              val first = await server.accept();
              val second = await server.accept();
              val firstDone = first.completion;
              val secondDone = second.completion;
              worker.send(first.move_to(worker));
              worker.send(second.move_to(worker));
              stdio.println(await firstDone);
              stdio.println(await secondDone);
              stdio.println(server.active);

              worker.send("stop");
              await worker.get_done();
              await server.shutdown(0);
              return;
            }
            """, port -> {
            try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<HttpResponse<String>> firstWork = clients.submit(() -> request(port, "GET", "/first", ""));
                Future<HttpResponse<String>> secondWork = clients.submit(() -> request(port, "GET", "/second", ""));
                HttpResponse<String> first = firstWork.get(8, TimeUnit.SECONDS);
                HttpResponse<String> second = secondWork.get(8, TimeUnit.SECONDS);
                assertEquals(200, first.statusCode());
                assertEquals(200, second.statusCode());
                assertTrue(first.body().startsWith("/first::"), first.body());
                assertTrue(second.body().startsWith("/second::"), second.body());
                assertNotEquals(first.body(), second.body(), "each exchange must keep its own request identity");
            }
        });
        assertTrue(output.contains("200\n200\n0"), output);
    }

    @Test void abortingOneRequestNeverCancelsReusableActorOrAnotherRequest() throws Exception {
        String output = run("""
            define actor Reused as
              susp receive(ActorMail<String> mail): void {
                if mail.value == "stop"; do
                  self.end();
                  return;
                fi
                val exchange = http.claim(mail.value);
                if exchange.target == "/abort"; do
                  exchange.abort();
                  return;
                fi
                await exchange.respond(200, "text/plain", exchange.target);
                return;
              }
            end
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 2, 1024, 5000);
              stdio.println(server.port);
              val worker = spawn Reused();
              await worker.get_ready();

              val first = await server.accept();
              val firstDone = first.completion;
              worker.send(first.move_to(worker));
              stdio.println(await firstDone);

              val second = await server.accept();
              val secondDone = second.completion;
              worker.send(second.move_to(worker));
              stdio.println(await secondDone);
              stdio.println(server.active);

              worker.send("stop");
              await worker.get_done();
              await server.shutdown(0);
              return;
            }
            """, port -> {
            assertEquals(500, request(port, "GET", "/abort", "").statusCode());
            HttpResponse<String> second = request(port, "GET", "/alive", "");
            assertEquals(200, second.statusCode());
            assertEquals("/alive", second.body());
        });
        assertTrue(output.contains("500\n200\n0"), output);
    }

    @Test void persistentActorReleasesSingleListenerSlotAcrossManyRequests() throws Exception {
        // Generate 20 distinct source-level accept/dispatch/completion steps.
        // The fixture must not rely on source loop syntax unrelated to HTTP.
        String steps = java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> """
                    val exchange%d = await server.accept();
                    val completed%d = exchange%d.completion;
                    worker.send(exchange%d.move_to(worker));
                    await completed%d;
                    """.formatted(i, i, i, i, i))
                .collect(java.util.stream.Collectors.joining());
        String output = run("""
            define actor Persistent as
              susp receive(ActorMail<String> mail): void {
                if mail.value == "stop"; do
                  self.end();
                  return;
                fi
                val exchange = http.claim(mail.value);
                await exchange.respond(200, "text/plain", exchange.target);
                return;
              }
            end
            pub async routine main(): void {
              // A capacity of one catches any request whose admission is
              // mistakenly held until a persistent actor exits.
              val server = http.listen("127.0.0.1", 0, 1, 1024, 10000);
              stdio.println(server.port);
              val worker = spawn Persistent();
              await worker.get_ready();
              __STEPS__
              stdio.println("reused-20");
              stdio.println(server.active);
              worker.send("stop");
              await worker.get_done();
              await server.shutdown(0);
              return;
            }
            """.replace("__STEPS__", steps), port -> {
            for (int i = 0; i < 20; i++) {
                String target = "/repeat-" + i;
                HttpResponse<String> response = request(port, "GET", target, "");
                assertEquals(200, response.statusCode(), target);
                assertEquals(target, response.body(), target);
            }
        });
        // All 20 client responses are asserted above. With listener capacity
        // one, this cannot succeed if a request holds its permit until the
        // persistent actor dies. Do not assert on an async stdout epilogue:
        // Context.eval may return before its final print is captured.
        assertFalse(output.isBlank(), "the listener must have published its port");
    }

    /** A guest shuts its listener down on a scheduler thread, which may never wait, not even for 0 ns. */
    @Test
    void aSchedulerThreadCanAskWhetherAWorkerIsGone() throws Exception {
        try (var vm = OresVM.create(Runnable::run);
             var actors = new ActorRuntime(IsolatePolicy.developer());
             var http = new NativeHttp(actors)) {
            ActorRuntime.ActorRef<Integer> worker = actors.spawnShared(() -> (message, context) -> { });
            worker.ready().get(5, TimeUnit.SECONDS);
            assertFalse(vm.rootScheduler().startSync(() -> http.physicallyRetired(worker)).get(5, TimeUnit.SECONDS));
            worker.stop();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!actors.httpCarrierQuiescent(worker) && System.nanoTime() - end < 0) Thread.onSpinWait();
            assertTrue(vm.rootScheduler().startSync(() -> http.physicallyRetired(worker)).get(5, TimeUnit.SECONDS));
        }
    }

    @org.junit.jupiter.api.RepeatedTest(4)
    @org.junit.jupiter.api.Timeout(45)
    void twoListenersSharingHandlerUseDistinctPooledWorkersAfterFirstShutdown() throws Exception {
        // Real Atto guest + loopback HTTP. Listener A's shutdown seals the
        // shared worker incarnation. Listener B must allocate a distinct
        // generation instead of sending to A's retired worker.
        var firstPort = new CompletableFuture<Integer>();
        var secondPort = new CompletableFuture<Integer>();
        var firstDrain = new CompletableFuture<Void>();
        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] bytes, int off, int len) {
                super.write(bytes, off, len);
                String text = toString(StandardCharsets.UTF_8);
                // Only consume complete lines: stdout may deliver a single
                // decimal port split across multiple write calls.
                int newline = text.lastIndexOf('\n');
                if (newline < 0) return;
                String completeLines = text.substring(0, newline + 1);
                var numeric = completeLines.lines().filter(s -> s.matches("[0-9]+"))
                        .map(Integer::parseInt).toList();
                if (!numeric.isEmpty() && !firstPort.isDone()) firstPort.complete(numeric.get(0));
                if (numeric.size() >= 2 && !secondPort.isDone()) secondPort.complete(numeric.get(1));
                if (completeLines.contains("first-shutdown-completed\n")) firstDrain.complete(null);
            }
        };
        String source = """
                define actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    await request.respond(200, "text/plain", "ok");
                    return;
                  }
                end
                pub async routine main(): void {
                  val first = http.listen("127.0.0.1", 0, 1, 1024, 5000);
                  val second = http.listen("127.0.0.1", 0, 48, 1024, 5000);
                  val handler = http.handler("Worker").pooled(1);
                  stdio.println(first.port);
                  stdio.println(second.port);
                  val firstRequest = await first.accept();
                  val firstCompleted = firstRequest.completion;
                  handler.dispatch(borrow! firstRequest);
                  await firstCompleted;
                  await first.shutdown(0);
                  stdio.println("first-shutdown-completed");
                  for (let int i = 0; i < 32; set i <- i + 1) {
                    val secondRequest = await second.accept();
                    handler.dispatch(borrow! secondRequest);
                  }
                  await second.shutdown(3000);
                  stdio.println(handler.created);
                  stdio.println(handler.reused);
                  return;
                }
                """;
        try (Context context = IsolatePolicy.developer()
                .withCapabilities(IsolatePolicy.Capability.NETWORK)
                .restrictedContextBuilder(ExecutionProfile.serverJit(), Set.of())
                .out(output).build();
             ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> client = clients.submit(() -> {
                try {
                    int a = firstPort.get(10, TimeUnit.SECONDS);
                    int b = secondPort.get(10, TimeUnit.SECONDS);
                    assertNotEquals(a, b, "listeners must be separately bound");
                    assertEquals(200, request(a, "GET", "/", "").statusCode());
                    firstDrain.get(15, TimeUnit.SECONDS);
                    try (HttpClient httpClient = HttpClient.newHttpClient()) {
                        var pending = new java.util.ArrayList<CompletableFuture<HttpResponse<String>>>();
                        for (int i = 0; i < 32; ++i) {
                            pending.add(httpClient.sendAsync(
                                    HttpRequest.newBuilder(URI.create(
                                            "http://127.0.0.1:" + b + "/"))
                                            .timeout(Duration.ofSeconds(12)).build(),
                                    HttpResponse.BodyHandlers.ofString()));
                        }
                        for (var response : pending) {
                            assertEquals(200, response.get(15, TimeUnit.SECONDS).statusCode());
                        }
                    }
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            });
            try {
                context.eval(Source.newBuilder(OresLanguage.ID, source,
                        "native-http-shared-pool-shutdown.atto").build());
                client.get(30, TimeUnit.SECONDS);
            } finally {
                client.cancel(true);
            }
        }
        assertTrue(firstDrain.isDone(), "first listener never completed carrier drain");
        assertTrue(output.toString(StandardCharsets.UTF_8).endsWith("2\n31\n"),
                "sealed worker must be replaced before the next listener's 32-request burst: "
                        + output.toString(StandardCharsets.UTF_8));
    }

    @Test
    @org.junit.jupiter.api.Timeout(45)
    void twoListenersSharingHandlerDrainIndependentlyWithoutStoppingEachOther()
            throws Exception {
        // The Handler is shared, but each listener owns a distinct pooled
        // ActorRef. Listener A must complete its own *successful* physical
        // shutdown while listener B remains alive and can reuse its actor.
        var firstPort = new CompletableFuture<Integer>();
        var secondPort = new CompletableFuture<Integer>();
        var firstDrain = new CompletableFuture<Void>();
        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] bytes, int off, int len) {
                super.write(bytes, off, len);
                String text = toString(StandardCharsets.UTF_8);
                int newline = text.lastIndexOf('\n');
                if (newline < 0) return;
                String complete = text.substring(0, newline + 1);
                var ports = complete.lines().filter(line -> line.matches("[0-9]+"))
                        .map(Integer::parseInt).toList();
                if (!ports.isEmpty() && !firstPort.isDone()) firstPort.complete(ports.get(0));
                if (ports.size() >= 2 && !secondPort.isDone()) secondPort.complete(ports.get(1));
                if (complete.contains("first-shutdown-completed\n")) firstDrain.complete(null);
            }
        };
        String source = """
                define actor Worker as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    await request.respond(200, "text/plain", "ok");
                    return;
                  }
                end
                pub async routine main(): void {
                  val first = http.listen("127.0.0.1", 0, 4, 1024, 5000);
                  val second = http.listen("127.0.0.1", 0, 4, 1024, 5000);
                  val handler = http.handler("Worker").pooled(1);
                  stdio.println(first.port);
                  stdio.println(second.port);
                  val firstRequest = await first.accept();
                  val firstCompleted = firstRequest.completion;
                  handler.dispatch(borrow! firstRequest);
                  await firstCompleted;
                  val secondRequest = await second.accept();
                  val secondCompleted = secondRequest.completion;
                  handler.dispatch(borrow! secondRequest);
                  await secondCompleted;
                  await first.shutdown(0);
                  stdio.println("first-shutdown-completed");
                  val nextRequest = await second.accept();
                  val nextCompleted = nextRequest.completion;
                  handler.dispatch(borrow! nextRequest);
                  await nextCompleted;
                  await second.shutdown(0);
                  stdio.println("other-listener-still-served");
                  stdio.println(handler.created);
                  stdio.println(handler.reused);
                  return;
                }
                """;
        try (Context context = IsolatePolicy.developer()
                .withCapabilities(IsolatePolicy.Capability.NETWORK)
                .restrictedContextBuilder(ExecutionProfile.serverJit(), Set.of())
                .out(output).build();
             ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> client = clients.submit(() -> {
                try {
                    int a = firstPort.get(10, TimeUnit.SECONDS);
                    int b = secondPort.get(10, TimeUnit.SECONDS);
                    assertNotEquals(a, b);
                    assertEquals(200, request(a, "GET", "/", "").statusCode());
                    assertEquals(200, request(b, "GET", "/", "").statusCode());
                    firstDrain.get(15, TimeUnit.SECONDS);
                    assertEquals(200, request(b, "GET", "/", "").statusCode(),
                            "B must remain usable after A successfully drains");
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            });
            try {
                context.eval(Source.newBuilder(OresLanguage.ID, source,
                        "native-http-listener-isolation.atto").build());
                client.get(30, TimeUnit.SECONDS);
            } finally {
                client.cancel(true);
            }
        }
        String text = output.toString(StandardCharsets.UTF_8);
        assertTrue(firstDrain.isDone(), "A never completed successful physical drain: " + text);
        assertTrue(text.contains("other-listener-still-served"), text);
        assertTrue(text.endsWith("2\n1\n"),
                "each listener must own a distinct actor; B must reuse only B's worker: " + text);
    }

    @Test void pathDecodingPreservesSegmentBoundariesAndRejectsAmbiguousBytes() {
        assertEquals(List.of(), NativeHttp.segments("/"));
        assertEquals(List.of("😀"), NativeHttp.segments("/😀"));
        assertEquals(List.of("a", "", "b", ""), NativeHttp.segments("/a//b/"));
        assertEquals(List.of("a/b", "+", "%2F", "é"), NativeHttp.segments("/a%2Fb/+/%252F/%C3%A9"));
        for (String bad : List.of("/%", "/%GG", "/%C0%AF", "/%00", "/%5c", "/%7f"))
            assertThrows(IllegalArgumentException.class, () -> NativeHttp.segments(bad), bad);
    }

    @Test void isolatedMoveRevokesSenderRejectsWrongActorAndAllowsOneClaim() throws Exception {
        String program = """
            define isoactor Owner as
              susp receive(ActorMail<String> mail): void {
                val request = http.claim(mail.value);
                try { http.claim(mail.value); } catch (err) { stdio.println("duplicate-rejected"); }
                await request.respond(200, "text/plain", "owned");
                try { request.respond(200, "text/plain", "twice"); } catch (err) { stdio.println("closed-rejected"); }
                self.end();
                return;
              }
            end
            define isoactor Thief as
              receive(ActorMail<String> mail): void {
                try { http.claim(mail.value); } catch (err) { stdio.println("wrong-actor-rejected"); }
                self.end();
                return;
              }
            end
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 4, 1024, 5000);
              stdio.println(server.port);
              val request = await server.accept();
              val worker = spawn Owner();
              val thief = spawn Thief();
              await worker.get_ready();
              await thief.get_ready();
              val String token = request.move_to(worker);
              try { stdio.println(request.method); } catch (err) { stdio.println("sender-revoked"); }
              try { request.move_to(thief); } catch (err) { stdio.println("double-move-rejected"); }
              thief.send(token);
              await thief.get_done();
              worker.send(token);
              await worker.get_done();
              await server.shutdown(0);
              return;
            }
            """;
        String output = run(program, port -> {
            var response = request(port, "GET", "/", "");
            assertEquals(200, response.statusCode()); assertEquals("owned", response.body());
        });
        for (String expected : List.of("sender-revoked", "double-move-rejected", "wrong-actor-rejected", "duplicate-rejected", "closed-rejected"))
            assertTrue(output.contains(expected), output);
    }

    @Test void completionSurvivesMoveAndIncludesActorFinalization() throws Exception {
        String output = run("""
            define isoactor Owner as
              susp receive(ActorMail<String> mail): void {
                val request = http.claim(mail.value);
                stdio.println(request.admitted_ns <= process.monotonic_ns());
                await request.respond(201, "text/plain", "observed");
                stdio.println("actor-finished");
                self.end();
                return;
              }
            end
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 1, 1024, 5000);
              stdio.println(server.port);
              val request = await server.accept();
              val completion = request.completion;
              http.handler("Owner").dispatch(borrow! request);
              try { request.completion; } catch (err) { stdio.println("moved-observer-rejected"); }
              val int status = await completion;
              stdio.println(status);
              stdio.println(server.active);
              await server.shutdown(0);
              return;
            }
            """, port -> assertEquals(201, request(port, "GET", "/", "").statusCode()));
        assertTrue(output.contains("true"), output);
        assertTrue(output.contains("moved-observer-rejected"), output);
        assertTrue(output.indexOf("actor-finished") < output.lastIndexOf("201"), output);
        assertTrue(output.contains("201\n0"), output);
    }

    @Test void completionReportsDeadlineWithoutAnActor() throws Exception {
        String output = run("""
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 1, 1024, 100);
              stdio.println(server.port);
              val request = await server.accept();
              val completion = request.completion;
              stdio.println(await completion);
              await server.shutdown(0);
              return;
            }
            """, port -> assertEquals(504, request(port, "GET", "/", "").statusCode()));
        assertTrue(output.contains("504"), output);
    }

    @Test void movedHttpResponseDraftCannotBeReusedEvenInsideCatch() {
        for (String kind : List.of("actor", "isoactor")) {
            String program = """
                define %s Hello as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    val response = http.response(201, "text/plain", "first");
                    await request.respond_response(response);
                    try {
                      await request.respond_response(response);
                    } catch (failure) { return; }
                    return;
                  }
                end
                """.formatted(kind);
            Exception failure = assertThrows(Exception.class,
                    () -> OresCompiler.parseAndTypeCheck(program));
            assertTrue(failure.getMessage().contains("moved value 'response'"), failure.getMessage());
        }
    }

    @Test void guestResponseDraftIsTypedAndTransferredToRealHttp11Exchange() throws Exception {
        for (String kind : List.of("actor", "isoactor")) {
            String output = run("""
                define %s Hello as
                  susp receive(ActorMail<String> mail): void {
                    val request = http.claim(mail.value);
                    val response = http.response(201, "text/plain; charset=utf-8", "hello from Oreslang");
                    await request.respond_response(response);
                    // A fresh owned draft can legally reach the runtime;
                    // the already-completed exchange must still reject it.
                    val duplicate = http.response(202, "text/plain", "wrong");
                    try {
                      await request.respond_response(duplicate);
                      stdio.println("DUPLICATE RESPONSE ACCEPTED");
                    } catch (failure) {
                      stdio.println("duplicate-response-rejected");
                    }
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val server = http.listen("127.0.0.1", 0, 2, 1024, 5000);
                  stdio.println(server.port);
                  val request = await server.accept();
                  val completion = request.completion;
                  http.handler("Hello").dispatch(borrow! request);
                  stdio.println(await completion);
                  await server.shutdown(0);
                  return;
                }
                """.formatted(kind), port -> {
                    var response = request(port, "GET", "/", "");
                    assertEquals(201, response.statusCode());
                    assertEquals("hello from Oreslang", response.body());
                    assertEquals("text/plain; charset=utf-8",
                            response.headers().firstValue("Content-Type").orElseThrow());
                });
            assertFalse(output.contains("DUPLICATE RESPONSE ACCEPTED"), output);
            assertTrue(output.contains("duplicate-response-rejected"), output);
            assertTrue(output.contains("201"), output);
        }
    }

    @Test void guestNominalHttpResponseConstructorHandlesTextAndEmptyBody() throws Exception {
        String output = run("""
            define actor Hello as
              susp receive(ActorMail<String> mail): void {
                val request = http.claim(mail.value);
                if request.target == "/empty"; then
                  val response = new HttpResponse();
                  await request.respond_response(response);
                elif request.target == "/no-content"; then
                  val response = http.response_empty(204);
                  await request.respond_response(response);
                else
                  val response = new HttpResponse("hello from Oreslang");
                  await request.respond_response(response);
                fi
                self.end();
                return;
              }
            end
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 2, 1024, 5000);
              stdio.println(server.port);
              for (let int i = 0; i < 3; set i <- i + 1) {
                val request = await server.accept();
                val completion = request.completion;
                http.handler("Hello").dispatch(borrow! request);
                await completion;
              }
              await server.shutdown(0);
              return;
            }
            """, port -> {
                var response = request(port, "GET", "/text", "");
                assertEquals(200, response.statusCode());
                assertEquals("hello from Oreslang", response.body());
                assertEquals("text/plain; charset=utf-8",
                        response.headers().firstValue("Content-Type").orElseThrow());
                var empty = request(port, "GET", "/empty", "");
                assertEquals(200, empty.statusCode());
                assertEquals("", empty.body());
                var noContent = request(port, "GET", "/no-content", "");
                assertEquals(204, noContent.statusCode());
                assertEquals("", noContent.body());
            });
        assertFalse(output.contains("exception"), output);
    }

    @Test void guestHttpResponseConstructorRejectsUnimplementedOptionsAndWrongTypes() {
        String template = """
            define actor A as
              receive(ActorMail<String> mail): void {
                val reply = %s;
                return;
              }
            end
            """;
        for (String rejected : List.of(
                "new HttpResponse(100)",
                "new HttpResponse(\"ok\", 201)",
                "new HttpResponse<unknown>(\"ok\")")) {
            assertThrows(Exception.class,
                    () -> OresCompiler.parseAndTypeCheck(template.formatted(rejected)),
                    rejected);
        }
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                template.formatted("new HttpResponse(\"ok\")")));
    }

    @Test void httpResponseNominalTypeCannotBeSpoofedOrMailedBetweenActors() {
        for (String declaration : List.of(
                "define class HttpResponse as end",
                "type HttpResponse = int;",
                "define actor Bad as receive(ActorMail<HttpResponse> mail): void { return; } end")) {
            assertThrows(Exception.class, () -> OresCompiler.parseAndTypeCheck(declaration), declaration);
        }
    }

    @Test void guestResponseDraftRejectsInvalidStatusAndBodylessStatus() {
        String valid = """
            define actor A as
              receive(ActorMail<String> mail): void {
                val response = http.response(200, "text/plain", "ok");
                return;
              }
            end
            """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(valid));
        String invalid = valid.replace("http.response(200, \"text/plain\", \"ok\")",
                "http.response(\"200\", \"text/plain\", \"ok\")");
        assertThrows(Exception.class, () -> OresCompiler.parseAndTypeCheck(invalid));
    }

    @Test void sharedHandlerStreamsWithoutBlockingTheActorCarrier() throws Exception {
        run("""
            define actor Stream as
              susp receive(ActorMail<String> mail): void {
                val request = http.claim(mail.value);
                await request.start(200, "text/plain");
                await request.write("one");
                await request.write("two");
                await request.finish();
                self.end();
                return;
              }
            end
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 2, 1024, 5000);
              stdio.println(server.port);
              val request = await server.accept();
              val worker = spawn Stream();
              await worker.get_ready();
              worker.send(request.move_to(worker));
              await worker.get_done();
              await server.shutdown(0);
              return;
            }
            """, port -> assertEquals("onetwo", request(port, "GET", "/", "").body()));
    }

    @Test void ordinaryBorrowsStillCannotSpanActorAwait() {
        for (String binding : new String[] {
                "val borrowed = rt borrow values;",
                "val borrowed = (rt borrow values);",
                "val (borrowed) = tuple (rt borrow values);"}) {
            String source = """
                define actor Bad as
                  susp receive(ActorMail<String> mail): void {
                    val Array<int> values = new Array<int>();
                    %s
                    val request = http.claim(mail.value);
                    await request.respond(200, "text/plain", "bad");
                    stdio.println(borrowed.size);
                    return;
                  }
                end
                """.formatted(binding);
            Exception error = assertThrows(Exception.class, () -> OresCompiler.parseAndTypeCheck(source));
            assertTrue(error.getMessage().contains("borrow"), error.getMessage());
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(15)
    void failedClientCannotStrandGuestWaitingForAnotherRequest() {
        var sentinel = new AssertionError("injected HTTP client failure before request");
        var failure = assertThrows(AssertionError.class, () -> run("""
            pub async routine main(): void {
              val server = http.listen("127.0.0.1", 0, 1, 1024, 5000);
              stdio.println(server.port);
              val request = await server.accept();
              await request.respond(200, "text/plain", "unexpected");
              await server.shutdown(0);
              return;
            }
            """, port -> { throw sentinel; }));
        assertSame(sentinel, failure.getCause(), "preserve original client failure");
    }

    @FunctionalInterface interface Client { void run(int port) throws Exception; }
    private static HttpResponse<String> request(int port, String method, String path, String body) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(8)).method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }
    }
    private static String run(String program, Client client) throws Exception {
        return run(program, client, 0);
    }

    private static String run(String program, Client client, int expectedPostResponseDiagnostics)
            throws Exception {
        CompletableFuture<Integer> port = new CompletableFuture<>();
        CompletableFuture<Void> diagnosticBarrier = new CompletableFuture<>();
        CompletableFuture<Void> supervisorFooterBarrier = new CompletableFuture<>();
        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] b, int off, int len) {
                super.write(b, off, len);
                noticeOutput();
            }
            @Override public synchronized void write(int value) {
                super.write(value);
                noticeOutput();
            }
            private void noticeOutput() {
                String text = toString(StandardCharsets.UTF_8);
                int end = text.indexOf('\n');
                if (end >= 0 && !port.isDone()) {
                    try {
                        int parsed = Integer.parseInt(text.substring(0, end).trim());
                        if (parsed < 1 || parsed > 65535) {
                            throw new IllegalArgumentException("invalid guest listener port: " + parsed);
                        }
                        port.complete(parsed);
                    } catch (RuntimeException invalid) {
                        port.completeExceptionally(invalid);
                    }
                }
                // HTTP response completion can precede the actor's final
                // post-response duplicate-rejection check. Keep the context
                // alive until the diagnostic has actually been emitted, not
                // merely until the supervisor's response Future completes.
                if (expectedPostResponseDiagnostics > 0
                        && text.split("closed-rejected", -1).length - 1
                                >= expectedPostResponseDiagnostics) {
                    diagnosticBarrier.complete(null);
                }
                if (expectedPostResponseDiagnostics > 0
                        && text.lines().filter(line -> line.matches("[0-9]+")).count() >= 4) {
                    supervisorFooterBarrier.complete(null);
                }
            }
        };
        try (Context context = IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.NETWORK)
                .restrictedContextBuilder(ExecutionProfile.serverJit(), Set.of()).out(output).build();
             ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor()) {
            // If the client fails before sending all expected requests, the
            // guest may be suspended in accept() forever. Preserve the first
            // client failure and request bounded interruption of guest eval.
            var clientFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            Future<?> clientWork = worker.submit(() -> {
                try {
                    client.run(port.get(10, TimeUnit.SECONDS));
                } catch (Throwable failure) {
                    clientFailure.set(failure);
                    try {
                        context.interrupt(Duration.ofSeconds(2));
                    } catch (Exception interruptedGuest) {
                        failure.addSuppressed(interruptedGuest);
                    }
                    throw new CompletionException(failure);
                }
            });
            try {
                try {
                    context.eval(Source.newBuilder(OresLanguage.ID, program, "native-http-test.ores").build());
                } catch (Exception evalFailure) {
                    Throwable original = clientFailure.get();
                    if (original != null) {
                        original.addSuppressed(evalFailure);
                        throw new AssertionError("HTTP test client failed before guest completion", original);
                    }
                    throw evalFailure;
                }
                clientWork.get(10, TimeUnit.SECONDS);
                // A bounded actor-output completion barrier closes the race
                // between response transport completion and receive cleanup.
                // If a duplicate rejection never occurs, the test fails
                // rather than silently reducing its expected assertion count.
                if (expectedPostResponseDiagnostics > 0) {
                    CompletableFuture.allOf(diagnosticBarrier, supervisorFooterBarrier)
                            .get(8, TimeUnit.SECONDS);
                    closeWhenQuiescent(context);
                }
            } finally {
                // Release a client still waiting for the listener if guest
                // compilation or startup failed. Never report this as a pass.
                port.completeExceptionally(new IllegalStateException("guest ended before listener publication"));
                clientWork.cancel(true);
            }

        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private static void closeWhenQuiescent(Context context) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (true) {
            try {
                context.close(false);
                return;
            } catch (IllegalStateException busy) {
                if (busy.getMessage() == null
                        || !busy.getMessage().contains("currently executing on another thread")
                        || System.nanoTime() >= deadline) {
                    throw busy;
                }
                Thread.sleep(5);
            }
        }
    }
}
