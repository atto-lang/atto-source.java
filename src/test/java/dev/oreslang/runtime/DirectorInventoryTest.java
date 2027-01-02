package dev.oreslang.runtime;

import com.sun.net.httpserver.HttpServer;
import dev.oreslang.OresLanguage;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class DirectorInventoryTest {
    private static final String TOKEN = "director-inventory-test-runtime-credential";
    private static final IsolatePolicy POLICY = IsolatePolicy.developer();
    private static final ActorRuntime.ActorKind SHARED = ActorRuntime.ActorKind.SHARED;

    @Test
    void linkedActorPreviewTracksUpgradeAndRejectsReplacedIncarnation() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).build();
        try (AutoCloseable quiescent = () -> closeWhenQuiescent(context)) {
            context.eval(counterSource("director-counter-v1.atto", 1));
            context.eval(counterSource("director-counter-v2.atto", 10));
            context.enter();
            OresContext language;
            try { language = OresContext.get(null); }
            finally { context.leave(); }
            var v1 = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("director-counter-v1.atto");
            var v2 = (ActorRuntime.ActorCodeExecutor) language.linkedCodeUnit("director-counter-v2.atto");
            assertNotNull(v1);
            assertNotNull(v2);
            ActorRuntime runtime = language.actors();
            var children = new SupervisorStrategy.Children();
            var nested = SupervisorStrategy.<Object>supervisor(
                    SupervisorStrategy.Mode.ONE_FOR_ONE, 3, Duration.ofMinutes(1),
                    List.of(idle("nested-worker")), new SupervisorStrategy.Children());
            var root = runtime.spawnShared(POLICY, SupervisorStrategy.<Object>supervisor(
                    SupervisorStrategy.Mode.REST_FOR_ONE, 3, Duration.ofMinutes(1),
                    List.of(idle("earlier-sibling"),
                            SupervisorStrategy.ChildSpec.source("counter", SHARED, POLICY,
                                    SupervisorStrategy.Restart.PERMANENT, v1, "Counter"),
                            new SupervisorStrategy.ChildSpec<>("subtree", SHARED, POLICY,
                                    SupervisorStrategy.Restart.PERMANENT, nested)),
                    children));
            root.ready().get(5, TimeUnit.SECONDS);
            var counter = children.current("counter", Object.class).orElseThrow();
            var earlier = children.current("earlier-sibling").orElseThrow();
            var subtree = children.current("subtree").orElseThrow();
            assertEquals(2L, send(counter, 2L));

            UUID process = UUID.randomUUID();
            UUID boot = DirectorInventory.processGeneration(runtime);
            HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8);
            http.createContext(DirectorInventory.PATH_PREFIX,
                    DirectorInventory.handler(runtime, process, TOKEN, Map.of("payments", root)));
            http.start();
            try (HttpClient client = HttpClient.newHttpClient()) {
                String url = "http://localhost:" + http.getAddress().getPort()
                        + DirectorInventory.PATH_PREFIX + "payments/supervisor-snapshot";
                assertEquals(401, request(client, url, boot, counter, null).statusCode());
                assertEquals(409, request(client, url, UUID.randomUUID(), counter, TOKEN).statusCode());
                var before = request(client, url, boot, counter, TOKEN);
                assertEquals(200, before.statusCode(), before.body());
                assertTrue(before.body().contains(v1.upgradeIdentity("Counter").codeSha256()));
                assertTrue(before.body().contains(DirectorInventory.capabilitySha256(POLICY)));
                assertTrue(before.body().contains("\"supervision_epoch\":1"));
                assertTrue(before.body().contains("\"restart_strategy\":\"rest_for_one\""));
                String order = before.body().substring(before.body().indexOf("\"children\""));
                assertTrue(order.indexOf(earlier.id().value().toString())
                        < order.indexOf(counter.id().value().toString()));
                assertTrue(order.indexOf(counter.id().value().toString())
                        < order.indexOf(subtree.id().value().toString()));
                assertTrue(order.endsWith("\"kind\":\"supervisor\"}]}}"));

                assertEquals(ActorUpgrade.Outcome.COMMITTED,
                        counter.upgrade(ActorUpgrade.source_checkpoint(v2)).get(5, TimeUnit.SECONDS).outcome());
                assertEquals(32L, send(counter, 3L));
                var upgraded = request(client, url, boot, counter, TOKEN);
                assertEquals(200, upgraded.statusCode(), upgraded.body());
                assertTrue(upgraded.body().contains("\"code_revision\":2"));
                assertTrue(upgraded.body().contains(v2.upgradeIdentity("Counter").codeSha256()));

                assertEquals(ActorUpgrade.Outcome.COMMITTED,
                        counter.upgrade(ActorUpgrade.source_checkpoint(v1)).get(5, TimeUnit.SECONDS).outcome());
                assertEquals(33L, send(counter, 1L), "rollback preserves acknowledged writes");
                assertEquals(ActorUpgrade.Outcome.COMMITTED,
                        counter.upgrade(ActorUpgrade.source_checkpoint(v2)).get(5, TimeUnit.SECONDS).outcome());
                counter.send(0L); // The guest fails during the upgraded receive turn.
                ActorRuntime.ActorRef<Object> replacement = awaitReplacement(children, counter, subtree);
                assertTrue(counter.failure().isPresent());
                var old = request(client, url, boot, counter, TOKEN);
                assertEquals(404, old.statusCode(), old.body());
                assertTrue(old.body().contains("unknown_supervised_child"));
                var after = awaitInventory(client, url, boot, replacement);
                assertEquals(200, after.statusCode(), after.body());
                assertTrue(after.body().contains("\"supervision_epoch\":2"));
                assertTrue(after.body().contains(v2.upgradeIdentity("Counter").codeSha256()));
                assertSame(earlier, children.current("earlier-sibling").orElseThrow());
                assertEquals(30L, send(replacement, 3L));
            } finally {
                http.stop(0);
            }
            // The last reply arrives mid-turn, and a context cannot close while a turn runs in it.
            root.cancel();
            assertTrue(root.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    /** An output arrives before the receive that sent it has returned. */
    private static void closeWhenQuiescent(Context context) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try {
                context.close(false);
                return;
            } catch (IllegalStateException busy) {
                if (busy.getMessage() == null || !busy.getMessage().contains("currently executing on another thread")
                        || System.nanoTime() >= deadline) throw busy;
                Thread.sleep(5);
            }
        }
    }

    private static SupervisorStrategy.ChildSpec<Object> idle(String name) {
        return new SupervisorStrategy.ChildSpec<>(name, SHARED, POLICY,
                SupervisorStrategy.Restart.PERMANENT, context -> (message, actor) -> { });
    }

    static Source counterSource(String name, int multiplier) {
        return Source.newBuilder(OresLanguage.ID, """
                define serial actor Counter as
                  state { let int total; }
                  on_start(): void { self.handle_state(critical-write |s| -> { s.total = 0; }); return; }
                  receive(ActorMail<int> mail): void {
                    if mail.value == 0; do
                      self.handle_state(critical-write |s| -> { s.total = Integer.div_trunc(s.total, mail.value); });
                    fi
                    self.handle_state(critical-write |s| -> { s.total = s.total + mail.value * %d; });
                    self.send(self.handle_state(critical-read |s| -> s.total));
                    return;
                  }
                end
                pub routine main(): void { return; }
                """.formatted(multiplier), name).buildLiteral();
    }

    private static Object send(ActorRuntime.ActorRef<Object> actor, long input) throws Exception {
        actor.send(input);
        return actor.outputs().next().get(5, TimeUnit.SECONDS).value().value();
    }

    private static HttpResponse<String> request(HttpClient client, String base, UUID boot,
                                                 ActorRuntime.ActorRef<?> target, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "?process_generation=" + boot
                + "&actor_id=" + target.id().value() + "&actor_generation=" + target.generation()))
                .timeout(Duration.ofSeconds(5));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static ActorRuntime.ActorRef<Object> awaitReplacement(
            SupervisorStrategy.Children children, ActorRuntime.ActorRef<?> old,
            ActorRuntime.ActorRef<?> oldSubtree) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var replacement = children.current("counter", Object.class).orElse(null);
            var subtree = children.current("subtree").orElse(null);
            if (replacement != null && replacement != old && subtree != null && subtree != oldSubtree) {
                replacement.ready().get(5, TimeUnit.SECONDS);
                subtree.ready().get(5, TimeUnit.SECONDS);
                return replacement;
            }
            Thread.sleep(2);
        }
        throw new AssertionError("Director did not replace the affected subtree");
    }

    private static HttpResponse<String> awaitInventory(HttpClient client, String url, UUID boot,
                                                        ActorRuntime.ActorRef<?> actor) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        HttpResponse<String> response;
        do {
            response = request(client, url, boot, actor, TOKEN);
            if (response.statusCode() != 503) return response;
            Thread.sleep(2);
        } while (System.nanoTime() < deadline);
        return response;
    }
}
