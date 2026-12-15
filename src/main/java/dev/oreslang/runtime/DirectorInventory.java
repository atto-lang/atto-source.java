package dev.oreslang.runtime;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Host-mounted, read-only Director inventory for linked source actors. */
public final class DirectorInventory {
    public static final String PATH_PREFIX = "/__atto/control/v2/groups/";
    private static final String SNAPSHOT_SUFFIX = "/supervisor-snapshot";
    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    private static final JsonFactory JSON = new JsonFactory();
    static final int MAX_CHILDREN = 256;

    private DirectorInventory() { }

    public static UUID processGeneration(ActorRuntime runtime) {
        return runtime.directorInventoryBoot();
    }

    /**
     * Mount at PATH_PREFIX in a trusted host HTTP server. Each group is bound
     * to one exact Director parent for this runtime lifetime. The mount does
     * not start a listener or grant a guest access to the operator credentials.
     */
    public static HttpHandler handler(ActorRuntime runtime, UUID processId, String bearerToken,
                                      Map<String, ActorRuntime.ActorRef<?>> groups) {
        UUID boot = processGeneration(runtime);
        if (Objects.requireNonNull(processId).equals(new UUID(0, 0))
                || bearerToken == null || bearerToken.length() < 32 || bearerToken.length() > 4096
                || !bearerToken.chars().allMatch(c -> c >= 33 && c <= 126)
                || groups.isEmpty() || groups.size() > 128) {
            throw new IllegalArgumentException("invalid Director inventory configuration");
        }
        var bindings = Map.copyOf(groups);
        if (!bindings.keySet().stream().allMatch(DirectorInventory::validGroup)) {
            throw new IllegalArgumentException("invalid Director group name");
        }
        byte[] credential = bearerToken.getBytes(StandardCharsets.US_ASCII);
        return exchange -> {
            try (exchange) {
                handle(exchange, runtime, processId, boot, credential, bindings);
            }
        };
    }

    private static boolean validGroup(String name) {
        return GROUP.matcher(name).matches() && !name.equals(".") && !name.equals("..");
    }

    private static void handle(HttpExchange exchange, ActorRuntime runtime, UUID processId,
                               UUID boot, byte[] token,
                               Map<String, ActorRuntime.ActorRef<?>> groups) throws IOException {
        List<String> authorization = exchange.getRequestHeaders().get("Authorization");
        String value = authorization != null && authorization.size() == 1 ? authorization.getFirst() : "";
        if (value.length() != token.length + 7 || !value.startsWith("Bearer ")
                || !MessageDigest.isEqual(token, value.substring(7).getBytes(StandardCharsets.UTF_8))) {
            sendError(exchange, Rejected.UNAUTHORIZED);
            return;
        }
        if (!exchange.getRequestMethod().equals("GET")) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendError(exchange, Rejected.METHOD);
            return;
        }
        String path = exchange.getRequestURI().getRawPath();
        if (!path.startsWith(PATH_PREFIX) || !path.endsWith(SNAPSHOT_SUFFIX)
                || path.length() <= PATH_PREFIX.length() + SNAPSHOT_SUFFIX.length()) {
            sendError(exchange, Rejected.UNKNOWN_CHILD);
            return;
        }
        String group = path.substring(PATH_PREFIX.length(), path.length() - SNAPSHOT_SUFFIX.length());
        try {
            if (!validGroup(group)) throw Rejected.INVALID.failure();
            Query query = Query.parse(exchange.getRequestURI().getRawQuery());
            if (!query.boot().equals(boot)) throw Rejected.STALE_BOOT.failure();
            ActorRuntime.ActorRef<?> supervisor = groups.get(group);
            if (supervisor == null) throw Rejected.UNKNOWN_CHILD.failure();
            Snapshot snapshot = runtime.directorInventory(supervisor,
                    new ActorRuntime.ActorId(query.actor()), query.generation());
            send(exchange, 200, snapshotBody(processId, boot, group, supervisor, query, snapshot));
        } catch (InventoryException denied) {
            sendError(exchange, denied.reason);
        }
    }

    private record Query(UUID boot, UUID actor, long generation) {
        static Query parse(String raw) {
            if (raw == null || raw.length() > 256) throw Rejected.INVALID.failure();
            Map<String, String> fields = new HashMap<>();
            for (String pair : raw.split("&", -1)) {
                int split = pair.indexOf('=');
                if (split < 1 || fields.putIfAbsent(pair.substring(0, split),
                        pair.substring(split + 1)) != null) throw Rejected.INVALID.failure();
            }
            if (!fields.keySet().equals(java.util.Set.of("process_generation", "actor_id", "actor_generation"))) {
                throw Rejected.INVALID.failure();
            }
            try {
                String encodedGeneration = fields.get("actor_generation");
                if (!encodedGeneration.matches("[1-9][0-9]{0,18}")) throw Rejected.INVALID.failure();
                long generation = Long.parseLong(encodedGeneration);
                if (generation == Long.MAX_VALUE) throw Rejected.INVALID.failure();
                return new Query(uuid(fields.get("process_generation")), uuid(fields.get("actor_id")), generation);
            } catch (IllegalArgumentException invalid) {
                throw Rejected.INVALID.failure();
            }
        }

        private static UUID uuid(String value) {
            UUID parsed = UUID.fromString(value);
            if (!parsed.toString().equalsIgnoreCase(value) || parsed.equals(new UUID(0, 0))) {
                throw Rejected.INVALID.failure();
            }
            return parsed;
        }
    }

    record Snapshot(long codeRevision, Image image, SupervisorStrategy.Inventory supervision) { }

    record Image(ActorRuntime.SourceUpgradeIdentity source, String capabilities) {
        static Image describe(ActorRuntime.SourceUpgradeIdentity source, IsolatePolicy policy) {
            if (source == null) throw Rejected.UNAVAILABLE.failure();
            for (String hash : List.of(source.codeSha256(), source.stateSchemaSha256(),
                    source.messageAbiSha256(), source.controlContractSha256())) {
                if (!DIGEST.matcher(hash).matches() || hash.equals("0".repeat(64))) {
                    throw Rejected.UNAVAILABLE.failure();
                }
            }
            return new Image(source, capabilitySha256(policy));
        }
    }

    /** Fingerprint of the actor's effective isolate capabilities and resource limits. */
    public static String capabilitySha256(IsolatePolicy policy) {
        String capabilities = policy.capabilities().stream().map(Enum::name).sorted()
                .collect(Collectors.joining(","));
        String description = "atto-java-isolate-policy-v1\n" + capabilities + "\n"
                + policy.maxHeapBytes() + "\n" + policy.maxMailboxMessages() + "\n"
                + policy.maxWallTime() + "\n" + policy.adversarial() + "\n";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(description.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static byte[] snapshotBody(UUID processId, UUID boot, String group,
                                       ActorRuntime.ActorRef<?> supervisor, Query query,
                                       Snapshot snapshot) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (JsonGenerator json = JSON.createGenerator(output)) {
            json.writeStartObject();
            json.writeNumberField("api_version", 2);
            json.writeObjectFieldStart("snapshot");
            json.writeStringField("process_id", processId.toString());
            json.writeStringField("process_generation", boot.toString());
            json.writeStringField("group", group);
            json.writeNumberField("group_generation", supervisor.generation());
            json.writeNumberField("code_revision", snapshot.codeRevision());
            json.writeNumberField("epoch", snapshot.codeRevision());
            writeActor(json, "current_child", query.actor(), query.generation());
            json.writeObjectFieldStart("current");
            Image image = snapshot.image();
            json.writeStringField("artifact_sha256", image.source().codeSha256());
            json.writeStringField("state_schema_sha256", image.source().stateSchemaSha256());
            json.writeStringField("message_abi_sha256", image.source().messageAbiSha256());
            json.writeStringField("control_abi_sha256", image.source().controlContractSha256());
            json.writeStringField("capability_sha256", image.capabilities());
            json.writeEndObject();
            writeActor(json, "supervisor", supervisor.id().value(), supervisor.generation());
            json.writeNumberField("supervision_epoch", snapshot.supervision().epoch());
            json.writeStringField("restart_strategy", snapshot.supervision().mode().name().toLowerCase(Locale.ROOT));
            json.writeArrayFieldStart("children");
            for (SupervisorStrategy.ObservedChild entry : snapshot.supervision().children()) {
                json.writeStartObject();
                writeActor(json, "child", entry.ref().id().value(), entry.ref().generation());
                json.writeStringField("kind", entry.supervisor() ? "supervisor" : "actor");
                json.writeEndObject();
            }
            json.writeEndArray();
            json.writeEndObject();
            json.writeEndObject();
        }
        if (output.size() > 64 * 1024) throw Rejected.UNAVAILABLE.failure();
        return output.toByteArray();
    }

    private static void writeActor(JsonGenerator json, String field, UUID id, long generation) throws IOException {
        json.writeObjectFieldStart(field);
        json.writeStringField("id", id.toString());
        json.writeNumberField("generation", generation);
        json.writeEndObject();
    }

    enum Rejected {
        UNAUTHORIZED(401, "unauthorized", "runtime inventory authentication required"),
        METHOD(405, "method_not_allowed", "GET required"),
        INVALID(400, "invalid_request", "invalid group or actor identity"),
        STALE_BOOT(409, "stale_process_generation", "runtime process boot changed"),
        STALE_ACTOR(409, "stale_actor_generation", "target actor incarnation changed"),
        UNKNOWN_CHILD(404, "unknown_supervised_child", "actor is absent from this group"),
        UNAVAILABLE(503, "inventory_unavailable", "coherent Director inventory is unavailable");

        private final int status;
        private final String code;
        private final String message;

        Rejected(int status, String code, String message) {
            this.status = status;
            this.code = code;
            this.message = message;
        }

        InventoryException failure() { return new InventoryException(this); }
    }

    static final class InventoryException extends RuntimeException {
        private final Rejected reason;
        InventoryException(Rejected reason) {
            super(reason.message, null, false, false);
            this.reason = reason;
        }
    }

    private static void sendError(HttpExchange exchange, Rejected error) throws IOException {
        // All fields are fixed protocol literals.
        byte[] body = ("{\"code\":\"" + error.code + "\",\"message\":\"" + error.message
                + "\",\"retryable\":" + (error.status >= 500) + "}").getBytes(StandardCharsets.UTF_8);
        send(exchange, error.status, body);
    }

    private static void send(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
