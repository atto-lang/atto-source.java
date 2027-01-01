package dev.oreslang.runtime;

import dev.oreslang.compiler.ActorImageCli;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Hot upgrade between directly compiled actor classes, over real HTTP and without an interpreter. */
final class CompiledActorUpgradeV1Test {
    @TempDir Path root;

    /** Replies with status 200 + count, so the surviving count is visible on the wire. */
    private static String counter(String state, String step, String version) {
        return """
                define actor Counter as
                  state { %s }
                  susp receive(ActorMail<String> mail): void using state.read, state.write {
                    val request = http.claim(mail.value);
                    val int count = self.handle_state(critical-write |s| -> {
                      set s.count <- s.count + %s;
                      return s.count;
                    });
                    request.set_header("X-Version", "%s");
                    val int status = 200 + count;
                    await request.respond(status, "text/plain", "ok");
                    return;
                  }
                end
                """.formatted(state, step, version);
    }

    private static final String V1_STATE = "let int count = 0; val String owner = \"first\";";
    private static final String V1 = counter(V1_STATE, "1", "v1");
    private static final String V2 = counter(V1_STATE + " let int step = 10;", "s.step", "v2");
    private static final String V3 = counter(V1_STATE + " let int step = 7;", "s.step", "v3");

    private static final java.time.Duration DRAIN = java.time.Duration.ofSeconds(5);
    private static final String STATUS_LINE = "val int status = 200 + count;";
    private static final String SLOW_V1 =
            V1.replace(STATUS_LINE, STATUS_LINE + "\n    val body = await request.body_text();");

    /**
     * Headers only, so a SLOW_V1 actor suspends inside the request until the body arrives.
     * A raw socket, because HttpClient buffers a streamed body before sending.
     */
    private static void sendHeaders(java.net.Socket slow) throws Exception {
        slow.setSoTimeout(5000);
        slow.getOutputStream().write("POST / HTTP/1.1\r\nHost: test\r\nContent-Length: 4\r\nConnection: close\r\n\r\n"
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        slow.getOutputStream().flush();
    }

    private static String finish(java.net.Socket slow) throws Exception {
        slow.getOutputStream().write("body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        slow.getOutputStream().flush();
        return new String(slow.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private final class Host implements AutoCloseable {
        final SharedCodeImageStore store = new SharedCodeImageStore();
        final ActorRuntime runtime;
        final NativeHttp http;
        final HttpClient client = HttpClient.newHttpClient();
        final NativeHttp.Server server;
        final List<URLClassLoader> loaders = new ArrayList<>();
        int builds;

        Host() { this(IsolatePolicy.developer()); }

        Host(IsolatePolicy ceiling) { this(new ActorRuntime(ceiling)); }

        Host(ActorRuntime actors) {
            runtime = actors;
            http = new NativeHttp(runtime);
            server = http.listen("127.0.0.1", 0, 16, 1024, 10000);
        }

        ActorRuntime.ActorCodeExecutor compile(String source, String actor) throws Exception {
            Path entry = root.resolve("unit" + builds + ".atto"), out = root.resolve("classes" + builds++);
            Files.writeString(entry, source);
            var generated = HttpReceiveAotCompiler.compile(entry, actor, Map.of(), out);
            assertFalse(generated.javaSource().contains("dev.oreslang.nodes"));
            var loader = new URLClassLoader(new URL[]{out.toUri().toURL()}, getClass().getClassLoader());
            loaders.add(loader);
            return (ActorRuntime.ActorCodeExecutor) loader.loadClass(generated.binaryName())
                    .getMethod("install", SharedCodeImageStore.class, NativeHttp.class).invoke(null, store, http);
        }

        /** Compile to an image file and load it back, as an operator would. */
        ActorImageV1.Loaded load(String source, String actor) throws Exception {
            Path image = root.resolve("image" + builds);
            return ActorImageV1.load(image, image(source, actor, image), store, http);
        }

        String image(String source, String actor, Path image) throws Exception {
            Path entry = root.resolve("image-unit" + builds++ + ".atto");
            Files.writeString(entry, source);
            return ActorImageCli.build(entry, actor, Map.of(), image);
        }

        java.util.concurrent.CompletableFuture<HttpResponse<String>> start(
                ActorRuntime.ActorRef<Object> actor, String type, boolean unary) throws Exception {
            var pending = client.sendAsync(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/")).build(),
                    HttpResponse.BodyHandlers.ofString());
            deliver(actor, type, unary);
            return pending;
        }

        /** Accept the next request and hand it to {@code actor}. */
        void deliver(ActorRuntime.ActorRef<Object> actor, String type, boolean unary) throws Exception {
            var exchange = (NativeHttp.Exchange) server.accept().get(5, TimeUnit.SECONDS);
            actor.send(exchange.moveTo(actor, type, type, "local-default", 0, 1, false, false, unary));
        }

        HttpResponse<String> call(ActorRuntime.ActorRef<Object> actor, String type, boolean unary) throws Exception {
            return start(actor, type, unary).get(5, TimeUnit.SECONDS);
        }

        void expect(ActorRuntime.ActorRef<Object> actor, int status, String version) throws Exception {
            var response = call(actor, "Counter", false);
            assertEquals(status, response.statusCode());
            assertEquals(version, response.headers().firstValue("X-Version").orElseThrow());
        }

        ActorUpgrade.Result upgrade(ActorRuntime.ActorRef<Object> actor, ActorRuntime.ActorCodeExecutor next)
                throws Exception {
            return runtime.upgrade(actor, ActorUpgrade.source_checkpoint(next)).get(5, TimeUnit.SECONDS);
        }

        /** One request through the pool, as "status version". */
        String answer(NativeHttp.Handler pool) throws Exception { return answer(server, pool); }

        String answer(NativeHttp.Server listener, NativeHttp.Handler pool) throws Exception {
            var pending = client.sendAsync(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + listener.port() + "/")).build(), HttpResponse.BodyHandlers.ofString());
            pool.dispatch((NativeHttp.Exchange) listener.accept().get(5, TimeUnit.SECONDS));
            var response = pending.get(5, TimeUnit.SECONDS);
            return response.statusCode() + " " + response.headers().firstValue("X-Version").orElse("none");
        }

        @Override public void close() throws Exception {
            http.close();
            client.close();
            runtime.close();
            store.close();
            for (var loader : loaders) loader.close();
        }
    }

    @Test @Timeout(60)
    void runningActorKeepsItsStateAcrossCodeAndSchemaChanges() throws Exception {
        try (var host = new Host()) {
            var v1 = host.compile(V1, "Counter");
            var v2 = host.compile(V2, "Counter");
            var v3 = host.compile(V3, "Counter");
            var actor = host.runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, v1, "Counter");
            host.expect(actor, 201, "v1");
            host.expect(actor, 202, "v1");

            // New field: count and owner carry over, step starts at its literal 10.
            assertEquals(ActorUpgrade.Outcome.COMMITTED, host.upgrade(actor, v2).outcome());
            host.expect(actor, 212, "v2");

            // Same fields, new code: step stays 10. A new literal must not overwrite live state.
            assertEquals(ActorUpgrade.Outcome.COMMITTED, host.upgrade(actor, v3).outcome());
            host.expect(actor, 222, "v3");

            // Same fields again, so going back to v2 is also a plain restore.
            assertEquals(ActorUpgrade.Outcome.COMMITTED, host.upgrade(actor, v2).outcome());
            host.expect(actor, 232, "v2");

            // v1 has no step field, so returning to it would drop live state.
            var refused = assertThrows(IllegalArgumentException.class, () -> host.upgrade(actor, v1));
            assertTrue(refused.getMessage().contains("removed field step"), refused::getMessage);
            host.expect(actor, 242, "v2");
        }
    }

    @Test @Timeout(60)
    void incompatibleVersionsAreRefusedAndTheOldOneKeepsRunning() throws Exception {
        try (var host = new Host()) {
            var v1 = host.compile(V1, "Counter");
            var retyped = host.compile(V1.replace("val String owner = \"first\"", "val int owner = 1"), "Counter");
            var serial = host.compile(V1.replace("define actor", "define serial actor"), "Counter");
            var actor = host.runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, v1, "Counter");
            host.expect(actor, 201, "v1");
            for (var bad : Map.of(retyped, "field owner retyped", serial, "CONTROL contract").entrySet()) {
                var refused = assertThrows(IllegalArgumentException.class, () -> host.upgrade(actor, bad.getKey()));
                assertTrue(refused.getMessage().contains(bad.getValue()), refused::getMessage);
            }
            host.expect(actor, 202, "v1");
        }
    }

    @Test @Timeout(60)
    void repeatedUpgradesFreeTheStateTheyReplace() throws Exception {
        try (var host = new Host()) {
            var v2 = host.compile(V2, "Counter");
            var v3 = host.compile(V3, "Counter");
            var actor = host.runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, v2, "Counter");
            host.expect(actor, 210, "v2");
            long before = host.runtime.actorMemoryBytes();
            assertTrue(before > 0, "the actor's fields are charged to its heap");
            for (int i = 0; i < 20; i++) {
                assertEquals(ActorUpgrade.Outcome.COMMITTED, host.upgrade(actor, i % 2 == 0 ? v3 : v2).outcome());
            }
            // Not equal: the finished request may still have been charged to "before".
            assertTrue(host.runtime.actorMemoryBytes() <= before);
            host.expect(actor, 220, "v2");
        }
    }

    /** The new state is built next to the old one, so running out of memory must leave the old one alone. */
    @Test @Timeout(60)
    void stateThatDoesNotFitLeavesTheOldVersionRunning() throws Exception {
        var base = IsolatePolicy.developer();
        var small = new IsolatePolicy(base.capabilities(), 16 * 1024 * 1024, base.maxMailboxMessages(),
                base.maxWallTime(), base.adversarial());
        try (var host = new Host(small)) {
            var v1 = host.compile(V1, "Counter");
            var large = host.compile(counter(V1_STATE + " let String note = \"" + "x".repeat(60_000) + "\";",
                    "1", "large"), "Counter");
            var actor = host.runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, v1, "Counter");
            host.expect(actor, 201, "v1");

            // Another actor takes all but 40 KB of the program's memory.
            var filled = new java.util.concurrent.CompletableFuture<ActorNativeArena.Region>();
            int rest = Math.toIntExact(small.maxHeapBytes() - host.runtime.actorMemoryBytes()) - 40 * 1024;
            host.runtime.<String>spawn(ActorRuntime.ActorKind.SHARED, small,
                    () -> (message, context) -> filled.complete(context.heap().region(rest))).send("fill");
            assertNotNull(filled.get(5, TimeUnit.SECONDS));

            long before = host.runtime.actorMemoryBytes();
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, host.upgrade(actor, large).outcome());
            // Not equal: the finished request may still have been charged to "before".
            assertTrue(host.runtime.actorMemoryBytes() <= before);
            host.expect(actor, 202, "v1");
        }
    }

    @Test @Timeout(30)
    void requestInProgressFinishesOnTheOldVersionBeforeTheSwitch() throws Exception {
        try (var host = new Host(); var slow = new java.net.Socket("127.0.0.1", host.server.port())) {
            var v1 = host.compile(SLOW_V1, "Counter");
            var v2 = host.compile(V2, "Counter");
            var actor = host.runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, v1, "Counter");
            sendHeaders(slow);
            host.deliver(actor, "Counter", false);
            // Mail still queued would move to v2, so wait until v1 has really started.
            while (host.http.unclaimedTransfers() > 0) Thread.onSpinWait();
            var upgrade = host.runtime.upgrade(actor, ActorUpgrade.source_checkpoint(v2));
            var next = host.start(actor, "Counter", false);
            assertThrows(java.util.concurrent.TimeoutException.class, () -> next.get(300, TimeUnit.MILLISECONDS));
            assertFalse(upgrade.isDone(), "the switch must wait for the request in progress");
            String reply = finish(slow);
            assertTrue(reply.startsWith("HTTP/1.1 201") && reply.toLowerCase().contains("x-version: v1"), reply);
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade.get(5, TimeUnit.SECONDS).outcome());
            assertEquals(211, next.get(5, TimeUnit.SECONDS).statusCode());
            assertEquals("v2", next.get().headers().firstValue("X-Version").orElseThrow());
        }
    }

    @Test @Timeout(60)
    void statelessTypedHttpActorSwitchesCode() throws Exception {
        String source = """
                define unary http actor Hello receives HttpRequest sends HttpResponse as
                  susp receive(ActorMail<HttpRequest> mail): HttpResponse {
                    return http.response(200, "text/plain", "one");
                  }
                end
                """;
        try (var host = new Host()) {
            var one = host.compile(source, "Hello");
            var two = host.compile(source.replace("one", "two"), "Hello");
            var actor = host.runtime.spawnHttpCodeActor(ActorRuntime.ActorKind.SHARED, one, "Hello");
            assertEquals("one", host.call(actor, "Hello", true).body());
            assertEquals(ActorUpgrade.Outcome.COMMITTED, host.upgrade(actor, two).outcome());
            assertEquals("two", host.call(actor, "Hello", true).body());
        }
    }

    @Test
    void identitiesMatchTheOtherBackends() throws Exception {
        try (var host = new Host()) {
            var code = host.compile(V2, "Counter");
            String state = "atto.actor.state.v1|Counter|0:count:int:mut|1:owner:String:let|2:step:int:mut|";
            assertEquals(state, code.upgradeIdentity("Counter").stateDescriptor());
            assertEquals(ActorRuntime.CrossBackendImageIds.of(state,
                    "atto.actor.protocol.v1|Counter|on_message(String)->void",
                    "atto.actor.control.v1|parent=runtime-root|child=Counter"
                            + "|emits=ready,stopped,panic|accepts=init,stop|restart=new-incarnation"),
                    code.crossBackendImageIds("Counter"));
            assertThrows(SecurityException.class, () -> code.upgradeIdentity("Other"));
        }
    }

    @Test @Timeout(60)
    void poolKeepsEachWorkersStateAndStartsNewWorkersOnTheNewCode() throws Exception {
        try (var host = new Host()) {
            var v1 = host.compile(V1, "Counter");
            var v2 = host.compile(V2, "Counter");
            var serial = host.compile(V2.replace("define actor", "define serial actor"), "Counter");
            var pool = host.http.handler(v1, "Counter", ActorRuntime.ActorKind.SHARED).pooled(3);
            assertEquals("201 v1", host.answer(pool));
            assertEquals("201 v1", host.answer(pool));
            var refused = assertThrows(IllegalArgumentException.class, () -> pool.upgrade(serial, DRAIN));
            assertTrue(refused.getMessage().contains("CONTROL contract"), refused::getMessage);

            assertEquals(new NativeHttp.PoolUpgrade(2, null), pool.upgrade(v2, DRAIN).get(10, TimeUnit.SECONDS));
            // The third slot was empty, so its first worker starts on v2 with fresh state.
            assertEquals("210 v2", host.answer(pool));
            assertEquals("211 v2", host.answer(pool));
            assertEquals("211 v2", host.answer(pool));
            assertEquals(3, pool.created(), "no worker was replaced");
        }
    }

    @Test @Timeout(60)
    void busyPoolWorkerHoldsUpOnlyItselfAndCanBeRetried() throws Exception {
        try (var host = new Host(); var slow = new java.net.Socket("127.0.0.1", host.server.port())) {
            var v1 = host.compile(SLOW_V1, "Counter");
            var v2 = host.compile(V2, "Counter");
            var pool = host.http.handler(v1, "Counter", ActorRuntime.ActorKind.SHARED).pooled(2);
            assertEquals("201 v1", host.answer(pool));
            sendHeaders(slow);
            pool.dispatch((NativeHttp.Exchange) host.server.accept().get(5, TimeUnit.SECONDS));
            while (host.http.unclaimedTransfers() > 0) Thread.onSpinWait();

            // Worker 1 switches. Worker 2 is still reading its request body, so it rolls back.
            var partial = pool.upgrade(v2, java.time.Duration.ofMillis(300)).get(5, TimeUnit.SECONDS);
            assertEquals(1, partial.upgraded());
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_DRAIN_TIMEOUT, partial.failure().outcome());

            var retry = pool.upgrade(v2, java.time.Duration.ofSeconds(10));
            assertThrows(IllegalStateException.class, () -> pool.upgrade(v2, DRAIN), "one upgrade at a time");
            assertEquals("211 v2", host.answer(pool));
            assertEquals("221 v2", host.answer(pool));
            assertEquals("231 v2", host.answer(pool));
            assertFalse(retry.isDone(), "worker 2 is still finishing its request");
            String reply = finish(slow);
            assertTrue(reply.startsWith("HTTP/1.1 201") && reply.toLowerCase().contains("x-version: v1"), reply);
            assertEquals(new NativeHttp.PoolUpgrade(1, null), retry.get(10, TimeUnit.SECONDS));
            assertEquals(java.util.Set.of("211 v2", "241 v2"),
                    java.util.Set.of(host.answer(pool), host.answer(pool)));
        }
    }

    /** A cancelled worker needs one more turn to unwind its request; closing must not drop that turn. */
    @Test @Timeout(60)
    void runtimeCloseLetsACancelledWorkerUnwindItsRequest() throws Exception {
        var oneLane = new ActorRuntime.DispatcherConfig(1, 1, 64);
        try (var host = new Host(new ActorRuntime(IsolatePolicy.developer(), oneLane));
             var slow = new java.net.Socket("127.0.0.1", host.server.port())) {
            var entered = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var busy = host.runtime.<String>spawnShared(() -> (message, context) -> {
                entered.countDown();
                release.await();
            });
            busy.ready().get(5, TimeUnit.SECONDS);
            var pool = host.http.handler(host.compile(SLOW_V1, "Counter"), "Counter",
                    ActorRuntime.ActorKind.SHARED).pooled(1);
            sendHeaders(slow);
            pool.dispatch((NativeHttp.Exchange) host.server.accept().get(5, TimeUnit.SECONDS));
            while (host.http.unclaimedTransfers() > 0) Thread.onSpinWait();
            busy.send("hold the only lane");
            // The lane is free again only once the worker waits for its request body.
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            host.http.close(); // cancels the worker; its unwind turn is now queued behind busy
            try (var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()) {
                timer.schedule(release::countDown, 50, TimeUnit.MILLISECONDS);
                host.runtime.close();
            }
        }
    }

    /** Each listener has its own workers; one upgrade covers all of them. */
    @Test @Timeout(60)
    void poolUpgradeReachesTheWorkersOfEveryListener() throws Exception {
        try (var host = new Host()) {
            var v1 = host.compile(V1, "Counter");
            var v2 = host.compile(V2, "Counter");
            var second = host.http.listen("127.0.0.1", 0, 4, 1024, 10000);
            var pool = host.http.handler(v1, "Counter", ActorRuntime.ActorKind.SHARED).pooled(1);
            assertEquals("201 v1", host.answer(pool));
            assertEquals("202 v1", host.answer(pool));
            assertEquals("201 v1", host.answer(second, pool));
            assertEquals(new NativeHttp.PoolUpgrade(2, null), pool.upgrade(v2, DRAIN).get(10, TimeUnit.SECONDS));
            assertEquals("212 v2", host.answer(pool));
            assertEquals("211 v2", host.answer(second, pool));
            assertEquals(2, pool.created(), "no worker was replaced");
        }
    }

    /** A worker its listener is stopping must neither fail the upgrade nor hang the shutdown. */
    @Test @Timeout(60)
    void listenerCanShutDownWhileItsWorkerIsSwitching() throws Exception {
        try (var host = new Host()) {
            var v1 = host.compile(SLOW_V1, "Counter");
            var v2 = host.compile(V2, "Counter");
            var second = host.http.listen("127.0.0.1", 0, 4, 1024, 10000);
            var pool = host.http.handler(v1, "Counter", ActorRuntime.ActorKind.SHARED).pooled(1);
            assertEquals("201 v1", host.answer(pool));
            try (var slow = new java.net.Socket("127.0.0.1", second.port())) {
                sendHeaders(slow);
                pool.dispatch((NativeHttp.Exchange) second.accept().get(5, TimeUnit.SECONDS));
                while (host.http.unclaimedTransfers() > 0) Thread.onSpinWait();
                var upgrade = pool.upgrade(v2, java.time.Duration.ofSeconds(10));
                var stopped = second.shutdown(5000);
                assertFalse(stopped.isDone(), "the shutdown waits for the request in progress");
                String reply = finish(slow);
                assertTrue(reply.startsWith("HTTP/1.1 201"), reply);
                stopped.get(10, TimeUnit.SECONDS);
                var result = upgrade.get(10, TimeUnit.SECONDS);
                assertNull(result.failure(), () -> "" + result.failure());
                assertTrue(result.upgraded() >= 1, "the other listener's worker switched");
            }
            assertEquals("211 v2", host.answer(pool));
        }
    }

    @Test @Timeout(60)
    void imageLoadsIntoARunningProgramAndItsClassesAreFreedAfterwards() throws Exception {
        try (var host = new Host()) {
            var first = host.compile(V1, "Counter");
            var actor = host.runtime.spawnCodeActor(ActorRuntime.ActorKind.SHARED, first, "Counter");
            var pool = host.http.handler(first, "Counter", ActorRuntime.ActorKind.SHARED).pooled(1);
            host.expect(actor, 201, "v1");
            assertEquals("201 v1", host.answer(pool));

            var second = switchTo(host, actor, pool, V2);
            host.expect(actor, 211, "v2");
            assertEquals("211 v2", host.answer(pool));

            switchTo(host, actor, pool, V3);
            host.expect(actor, 221, "v3");
            assertEquals("221 v3", host.answer(pool));
            for (int i = 0; second.get() != null && i < 100; i++) {
                System.gc();
                Thread.sleep(50);
            }
            assertNull(second.get(), "the replaced image is still reachable");
            host.expect(actor, 231, "v3");
        }
    }

    private java.lang.ref.WeakReference<ClassLoader> switchTo(Host host, ActorRuntime.ActorRef<Object> actor,
            NativeHttp.Handler pool, String source) throws Exception {
        var image = host.load(source, "Counter");
        assertEquals("Counter", image.actorType());
        assertEquals(ActorUpgrade.Outcome.COMMITTED, host.upgrade(actor, image.code()).outcome());
        assertEquals(new NativeHttp.PoolUpgrade(1, null), pool.upgrade(image.code(), DRAIN).get(10, TimeUnit.SECONDS));
        return new java.lang.ref.WeakReference<>(image.code().getClass().getClassLoader());
    }

    @Test @Timeout(60)
    void unexpectedImagesAreRefused() throws Exception {
        try (var host = new Host()) {
            Path file = root.resolve("good");
            String digest = host.image(V2, "Counter", file);
            byte[] good = Files.readAllBytes(file);
            assertEquals("Counter", ActorImageV1.load(file, digest, host.store, host.http).actorType());
            assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> host.image(V2, "Counter", file));

            // The operator named other bytes.
            refused(host, V1.getBytes(), digest, "SHA-256 is");
            refused(host, good, null, "SHA-256 is");
            // The right digest of a file that is not a usable image.
            refused(host, V1.getBytes(), "not an actor image");
            refused(host, java.util.Arrays.copyOf(good, good.length - 1), "truncated");
            refused(host, java.util.Arrays.copyOf(good, good.length + 1), "trailing bytes");
            refused(host, patch(good, "Counter", "Counted"), "does not fit this program");
            refused(host, patch(good, "ATTOIMG1", "ATTOIMG2"), "not an actor image");
            // Compiled against a runtime with another method.
            refused(host, patch(good, "publishCompiled", "publishCompiles"),
                    "this program has no dev.oreslang.runtime.SharedCodeImageStore.publishCompiles");

            Path outside = root.resolve("outside");
            Files.createDirectories(outside.resolve("dev/oreslang/runtime"));
            Files.write(outside.resolve("dev/oreslang/runtime/NativeHttp.class"), new byte[8]);
            var error = assertThrows(IllegalArgumentException.class, () -> ActorImageV1.write(outside,
                    "dev.oreslang.runtime.NativeHttp", "Counter", root.resolve("outside.image")));
            assertTrue(error.getMessage().contains("is outside"), error::getMessage);
        }
    }

    private void refused(Host host, byte[] image, String message) throws Exception {
        refused(host, image, java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(image)), message);
    }

    private void refused(Host host, byte[] image, String digest, String message) throws Exception {
        Path file = root.resolve("refused" + host.builds++);
        Files.write(file, image);
        var error = assertThrows(IllegalArgumentException.class,
                () -> ActorImageV1.load(file, digest, host.store, host.http));
        assertTrue(error.getMessage().contains(message), error::getMessage);
    }

    /** Replace the first occurrence, keeping every length. */
    private static byte[] patch(byte[] bytes, String from, String to) {
        assertEquals(from.length(), to.length());
        var latin = java.nio.charset.StandardCharsets.ISO_8859_1;
        String text = new String(bytes, latin);
        int at = text.indexOf(from);
        assertTrue(at >= 0, from);
        return (text.substring(0, at) + to + text.substring(at + from.length())).getBytes(latin);
    }
}
