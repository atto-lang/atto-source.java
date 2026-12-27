package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Statement and branch coverage for one checked program (atto.tool-hooks.v1,
 * mode {@code jit}): probes are lookups made by the evaluator, not generated code.
 *
 * <p>{@link AttoIndexFactsV1} issues every key during its own walk, so a site
 * here is the index site with the same key, and matches atto-source.rs
 * {@code --coverage=full}. Sites are found again at run time by AST object
 * identity: AST nodes are records, so {@code equals} would merge two
 * statements with the same text. Function bodies and branch arms are found by
 * the identity of their statement list.
 *
 * <p>Fails closed: a program containing anything the index walk does not
 * descend into is refused ({@code E_COVERAGE_UNSUPPORTED}), because its
 * statements would otherwise be missing from the map without notice.
 *
 * <p>A collector belongs to one program object, so two code units, or two
 * versions of one, never share counts. Counting is thread-safe.
 */
public final class AttoCoverageV1 {
    private record Site(String id, String kind, String symbol) {}

    private static final int MAX_SITES = 1_000_000;
    private static final long SATURATED = 0xffff_ffffL;
    private static final ThreadLocal<Session> SESSION = new ThreadLocal<>();

    private final Ast.Program program;
    private final String unit;
    private final String source;
    private final List<Site> sites = new ArrayList<>();
    private final Map<Object, Integer> statements = new IdentityHashMap<>();
    private final Map<List<Ast.Stmt>, Integer> bodies = new IdentityHashMap<>();
    private final Map<Ast.IfStmt, Integer> implicitElse = new IdentityHashMap<>();
    private AtomicLongArray hits;
    private String function;
    private int event;
    private volatile boolean attached;

    private AttoCoverageV1(Ast.Program program, String unit, String source) {
        this.program = program;
        this.unit = unit;
        this.source = source;
    }

    /** Plan every probe for {@code program}, or refuse it. */
    static AttoCoverageV1 plan(Ast.Program program, String unit, String source) {
        if (!AttoIndexFactsV1.validUnitPath(unit))
            throw new IllegalArgumentException("E_INDEX_UNIT_ID: expected canonical workspace-relative unit path");
        var coverage = new AttoCoverageV1(program, unit, source);
        AttoIndexFactsV1.walk(program, coverage);
        if (coverage.sites.isEmpty()) throw unsupported("no function body");
        coverage.hits = new AtomicLongArray(coverage.sites.size());
        return coverage;
    }

    static IllegalArgumentException unsupported(String reason) {
        return new IllegalArgumentException("E_COVERAGE_UNSUPPORTED: " + reason);
    }

    // ---- planning, called by the index walk in check order ----------------

    void function(String key, List<Ast.Stmt> body) {
        function = key;
        event = 0;
        body(new Site(unit + "::" + key, "function", key), body);
    }

    void statement(String key, Object node) {
        if (statements.putIfAbsent(node, add(new Site(unit + "::" + key, "region", function))) != null)
            throw unsupported("one statement object occurs twice");
    }

    void arm(String key, List<Ast.Stmt> body) {
        body(new Site(unit + "::" + key, "branch", function), body);
    }

    void implicitElse(Ast.IfStmt branch) {
        implicitElse.put(branch, add(new Site(unit + "::" + function + "/coverage/" + event, "branch", function)));
    }

    private void body(Site site, List<Ast.Stmt> body) {
        // Empty lists may be one shared object, so identity cannot tell them apart.
        if (body.isEmpty()) throw unsupported("empty body in " + site.symbol());
        if (bodies.putIfAbsent(body, add(site)) != null) throw unsupported("one body object occurs twice");
    }

    private int add(Site site) {
        if (sites.size() >= MAX_SITES) throw unsupported("too many sites");
        event++;
        sites.add(site);
        return sites.size() - 1;
    }

    // ---- attachment -------------------------------------------------------

    /**
     * One covered run. The host opens it on the thread that parses and runs
     * the program; other contexts and threads are unaffected.
     */
    public static final class Session implements AutoCloseable {
        private final String unit;
        private AttoCoverageV1 coverage;

        private Session(String unit) { this.unit = unit; }

        /** Null until the program was planned, so a refused program has no evidence. */
        public Output output(String testId, boolean passed) throws IOException {
            return coverage == null ? null : coverage.output(testId, passed);
        }

        @Override public void close() { SESSION.remove(); }
    }

    public static Session open(String unit) {
        if (SESSION.get() != null) throw new IllegalStateException("nested coverage sessions are not supported");
        Session session = new Session(unit);
        SESSION.set(session);
        return session;
    }

    /** Called by the runner for each checked unit just before the evaluator is created. */
    public static void prepare(Ast.Program program, String source) {
        Session session = SESSION.get();
        if (session == null) return;
        if (session.coverage != null) throw unsupported("more than one source unit");
        session.coverage = plan(program, session.unit, source);
    }

    /** The open session's collector if it was planned for exactly this program object, else null. */
    public static AttoCoverageV1 attachTo(Ast.Program program) {
        Session session = SESSION.get();
        if (session == null || session.coverage == null || session.coverage.program != program) return null;
        if (session.coverage.attached) throw new IllegalStateException("coverage is already attached to an evaluator");
        session.coverage.attached = true;
        return session.coverage;
    }

    // ---- probes, called by the evaluator on entry -------------------------

    public void enterStatement(Object node) { hit(statements.get(node)); }

    public void enterBody(List<Ast.Stmt> body) { hit(bodies.get(body)); }

    /** No arm of {@code branch} matched and it has no else. */
    public void enterElse(Ast.IfStmt branch) { hit(implicitElse.get(branch)); }

    private void hit(Integer site) {
        if (site != null) hits.incrementAndGet(site);
    }

    // ---- output: atto-coverage.rs map and run, version 1 ------------------

    /** Map and run documents. {@code passed}: the program ended without an uncaught failure. */
    public record Output(String map, String run) {}

    private Output output(String testId, boolean passed) throws IOException {
        if (!attached) throw new IllegalStateException("E_COVERAGE_NOT_ATTACHED: the evaluator did not run the planned program");
        if (testId.isEmpty() || testId.length() > 200 || testId.chars().anyMatch(c -> c < 0x20 || c > 0x7e || c == '"' || c == '\\'))
            throw new IllegalArgumentException("E_COVERAGE_TEST_ID: expected 1 to 200 printable ASCII characters without quotes or backslashes");
        Integer[] order = new Integer[sites.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, Comparator.comparing(i -> sites.get(i).id()));
        String sourceHash = sha256(source.getBytes(StandardCharsets.UTF_8));
        // The guest is interpreted from its source, so the source, unit and
        // compiler are the whole artifact.
        String artifact = sha256(("atto-java-guest-v1\0" + unit + "\0" + sourceHash).getBytes(StandardCharsets.UTF_8));
        // Compact and in field order: atto-coverage identifies a map by the
        // SHA-256 of exactly these bytes.
        StringBuilder map = new StringBuilder("{\"version\":1,\"build\":{\"source_tree\":\"sha256:").append(sourceHash)
            .append("\",\"artifact_sha256\":\"").append(artifact)
            .append("\",\"compiler_sha256\":\"").append(compilerDigest())
            .append("\",\"config_sha256\":\"").append(sha256("atto-java-coverage-v1 full".getBytes(StandardCharsets.UTF_8)))
            .append("\",\"backend\":\"atto-source.java\",\"target\":\"truffle-host\"},\"sites\":[");
        StringBuilder counts = new StringBuilder("[");
        // The largest count is reserved for "lost", which a complete run may not claim.
        boolean complete = true;
        for (int i = 0; i < order.length; i++) {
            Site s = sites.get(order[i]);
            if (i > 0) { map.append(','); counts.append(','); }
            // Java AST nodes carry no position: 0:0 means unknown.
            map.append("{\"semantic_id\":").append(json(s.id())).append(",\"kind\":\"").append(s.kind())
                .append("\",\"symbol\":").append(json(s.symbol())).append(",\"file\":").append(json(unit))
                .append(",\"line\":0,\"column\":0}");
            long count = Math.min(hits.get(order[i]), SATURATED);
            complete &= count < SATURATED;
            counts.append(count);
        }
        map.append("]}");
        String mapId = sha256(map.toString().getBytes(StandardCharsets.UTF_8));
        String run = "{\"version\":1,\"run_id\":\"" + testId + "@" + java.util.UUID.randomUUID() + "\",\"map_id\":\"" + mapId
            + "\",\"test_id\":\"" + testId + "\",\"complete\":" + complete + ",\"passed\":" + passed
            + ",\"lost_events\":0,\"hits\":" + counts + "]}\n";
        return new Output(map.toString(), run);
    }

    // Unit paths and keys never contain control characters.
    private static String json(String s) { return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""; }

    private static String sha256(byte[] bytes) { return HexFormat.of().formatHex(digest().digest(bytes)); }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Digest of the jar, or of every class file, that this compiler runs from. */
    private static String compilerDigest() throws IOException {
        var location = AttoCoverageV1.class.getProtectionDomain().getCodeSource();
        if (location == null) throw new IOException("E_COVERAGE_COMPILER_ID: compiler code location is unknown");
        final Path root;
        try { root = Path.of(location.getLocation().toURI()); }
        catch (URISyntaxException e) { throw new IOException("E_COVERAGE_COMPILER_ID: compiler code location is invalid", e); }
        MessageDigest digest = digest();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                digest.update(root.relativize(file).toString().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(Files.readAllBytes(file));
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
