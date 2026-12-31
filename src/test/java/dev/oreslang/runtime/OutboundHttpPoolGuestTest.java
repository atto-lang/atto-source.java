package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Real loopback sockets: the origin records which connection carried each request. */
@Timeout(120)
final class OutboundHttpPoolGuestTest {
    @TempDir Path root;

    /** Answers by path; each entry of {@code hits} is "connection path". */
    private static final class Origin implements AutoCloseable {
        final ServerSocket server = open();
        final List<String> hits = new CopyOnWriteArrayList<>();
        final AtomicInteger accepted = new AtomicInteger();

        Origin() {
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try {
                        Socket socket = server.accept();
                        int id = accepted.incrementAndGet();
                        Thread.ofVirtual().start(() -> serve(socket, id));
                    } catch (Exception closed) {
                        return;
                    }
                }
            });
        }

        private static ServerSocket open() {
            try {
                return new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        private void serve(Socket socket, int id) {
            try (socket) {
                BufferedReader in = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), StandardCharsets.ISO_8859_1));
                while (true) {
                    String line = in.readLine();
                    if (line == null) return;
                    String path = line.split(" ")[1];
                    for (String header; !(header = in.readLine()).isEmpty(); ) {
                        if (header.equalsIgnoreCase("connection: close")) hits.add("close " + path);
                    }
                    hits.add(id + " " + path);
                    String reply = switch (path) {
                        case "/closing" -> "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nok";
                        case "/chunked" -> "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n";
                        case "/extra" -> "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok-and-more";
                        case "/twice" -> "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\nok";
                        case "/old" -> "HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\nok";
                        default -> "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok";
                    };
                    if (path.equals("/slow")) Thread.sleep(400);
                    socket.getOutputStream().write(reply.getBytes(StandardCharsets.ISO_8859_1));
                }
            } catch (Exception gone) {
                // The guest closed this connection.
            }
        }

        String url() { return "http://127.0.0.1:" + server.getLocalPort(); }

        @Override public void close() throws Exception { server.close(); }
    }

    private static final String FETCH = """
            import namespace http as client from std.http;
            susp fnc fetch(String url): int {
              val opened = trap! await client.request("GET", url,
                Array.of(Tuple.of("Accept", "text/plain"), Tuple.of("X-Test", "1")));
              if opened.is_err() do return 0 - 1; fi
              val response = (take! opened).unwrap();
              val body = response.take_body();
              let int total = 0;
              loop {
                val pulled = trap! await body.read_chunk(8192);
                if pulled.is_err() do set total <- 0 - 2; break; fi
                val chunk = (take! pulled).unwrap();
                if chunk.size == 0 do break; fi
                set total <- total + chunk.size;
              }
              await body.close();
              await response.close();
              return total;
            }
            """;

    private String run(String main, String... grants) throws Exception {
        Path source = root.resolve("pool.atto");
        Files.writeString(source, FETCH + main);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RuntimePermissions permissions = RuntimePermissions.denyAll();
        for (String grant : grants) permissions = permissions.withAllowed(
                RuntimePermissions.Permission.NET, grant);
        LinkedProgramRunner.run(source,
                IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.NETWORK),
                permissions, PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(),
                Set.of(), System.getenv(), output, new ByteArrayOutputStream());
        return output.toString(StandardCharsets.UTF_8).replace("\r", "");
    }

    private static String main(Origin origin, String pool, String... paths) {
        StringBuilder body = new StringBuilder("pub susp fnc main(): void {\n");
        if (pool != null) body.append("  val made = client.configure_pool(\"").append(origin.url())
                .append("\", ").append(pool).append(");\n  stdio.println(made.is_ok());\n");
        int at = 0;
        for (String path : paths) {
            body.append("  val r").append(at).append(" = await fetch(\"").append(origin.url())
                    .append(path).append("\");\n  stdio.println(r").append(at++).append(");\n");
        }
        return body.append("}\n").toString();
    }

    private static String grant(Origin origin) { return "127.0.0.1:" + origin.server.getLocalPort(); }

    @Test
    void cleanResponsesReuseOneConnection() throws Exception {
        try (Origin origin = new Origin()) {
            assertEquals("true\n2\n2\n2\n", run(main(origin, "8, 32, 5000, 60000, 60000",
                    "/a", "/chunked", "/b"), grant(origin)));
            assertEquals(List.of("1 /a", "1 /chunked", "1 /b"), origin.hits);
        }
    }

    @Test
    void anUnconfiguredOriginStillClosesEachConnection() throws Exception {
        try (Origin origin = new Origin()) {
            assertEquals("2\n2\n", run(main(origin, null, "/a", "/b"), grant(origin)));
            assertEquals(List.of("close /a", "1 /a", "close /b", "2 /b"), origin.hits);
        }
    }

    @Test
    void connectionsThatEndUncleanAreNeverReused() throws Exception {
        try (Origin origin = new Origin()) {
            assertEquals("true\n2\n2\n2\n2\n-1\n2\n", run(main(origin, "8, 32, 5000, 60000, 60000",
                    "/closing", "/extra", "/old", "/a", "/twice", "/b"), grant(origin)));
            assertEquals(List.of("1 /closing", "2 /extra", "3 /old", "4 /a", "4 /twice", "5 /b"),
                    origin.hits);
        }
    }

    @Test
    void anExpiredIdleConnectionIsNotReused() throws Exception {
        try (Origin origin = new Origin()) {
            String program = main(origin, "8, 32, 1, 60000, 60000", "/a", "/b")
                    .replace("  val r1", "  await process.sleep_async(200);\n  val r1");
            assertEquals("true\n2\n2\n", run(program, grant(origin)));
            assertEquals(List.of("1 /a", "2 /b"), origin.hits);
        }
    }

    @Test
    void theRequestTimeoutIsAnOrdinaryFailure() throws Exception {
        try (Origin origin = new Origin()) {
            assertEquals("true\n-1\n", run(main(origin, "1, 0, 5000, 60000, 50", "/slow"), grant(origin)));
        }
    }

    @Test
    void aDeniedOriginFailsBeforeAnySocket() throws Exception {
        try (Origin origin = new Origin()) {
            assertEquals("true\n-1\n", run(main(origin, "8, 32, 5000, 60000, 10000", "/a"), "127.0.0.1:1"));
            assertEquals(0, origin.accepted.get());
        }
    }

    @Test
    void configurationRejectsBadBoundsDuplicatesAndLateCalls() throws Exception {
        try (Origin origin = new Origin()) {
            String url = origin.url();
            String[] calls = {
                    "\"" + url + "\", 0, 32, 5000, 60000, 10000", "\"" + url + "\", 65, 32, 5000, 60000, 10000",
                    "\"" + url + "\", 8, 129, 5000, 60000, 10000", "\"" + url + "\", 8, 32, 0, 60000, 10000",
                    "\"" + url + "\", 8, 32, 5000, 4999, 10000", "\"" + url + "\", 8, 32, 5000, 60000, 0",
                    "\"" + url + "/path\", 8, 32, 5000, 60000, 10000",
                    "\"http://example.com:80\", 8, 32, 5000, 60000, 10000",
                    "\"" + url + "\", 8, 32, 5000, 60000, 10000", "\"" + url + "\", 8, 32, 5000, 60000, 10000"};
            StringBuilder program = new StringBuilder("pub susp fnc main(): void {\n");
            for (int i = 0; i < calls.length; i++) {
                program.append("  val c").append(i).append(" = client.configure_pool(").append(calls[i])
                        .append(");\n  stdio.println(c").append(i).append(".is_ok());\n");
            }
            program.append("  val r = await fetch(\"").append(url).append("/a\");\n  stdio.println(r);\n")
                    .append("  val late = client.configure_pool(\"http://127.0.0.1:1\", 8, 32, 5000, 60000, 10000);\n")
                    .append("  stdio.println(late.is_ok());\n}\n");
            assertEquals("false\n".repeat(8) + "true\nfalse\n2\nfalse\n", run(program.toString(), grant(origin)));
        }
    }

    @Test
    void theAliasCannotAlsoNameAValue() {
        String message = assertThrows(RuntimeException.class, () -> run("""
                pub susp fnc main(): void {
                  val client = 1;
                  stdio.println(client);
                }
                """)).toString();
        assertTrue(message.contains("already names the imported namespace 'http'"), message);
    }
}
