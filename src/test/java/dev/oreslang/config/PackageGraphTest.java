package dev.oreslang.config;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the shared cases of atto-spec conformance/package-dependencies-v1.json
 * (copied unchanged from 28c49c9fc6e1747328ee598f09dc59751d966e7e) against the real graph.
 * The explicit profile preserves every original case still present in the
 * current spec and adds the canonical package naming cases. Future registry,
 * ranges, named sources and override cases await their own implementation.
 */
final class PackageGraphTest {
    private static final Set<String> GRAPH_PROFILE = Set.of(
            "no-dependencies", "path", "path-inside", "path-dot-slash",
            "path-with-version", "transitive", "diamond", "locked",
            "locked-table", "locked-through-path", "locked-transitive", "range",
            "version-leading-zero", "version-two-parts", "unknown-key", "empty-value",
            "name-upper-case", "name-two-parts", "path-absolute", "path-backslash",
            "path-variable", "path-letter-case", "path-missing", "path-missing-unused",
            "wrong-name", "wrong-version", "self", "cycle",
            "two-folders", "path-and-version", "two-versions", "lock-missing",
            "lock-other-root", "lock-entry-missing", "lock-other-version", "lock-unused-entry",
            "lock-registry-not-vendored", "lock-deps-differ", "lock-vendor-leaves-root", "locked-package-with-path",
            "lock-digest", "lock-wrong-identity", "dependency-lock-ignored", "name-with-hyphens",
            "name-with-slashes", "name-one-part", "name-four-parts");
    private static final Set<String> IMPORT_PROFILE = Set.of(
            "exact", "dotted", "dotted-unique-last-component", "dotted-ambiguous-last-component",
            "plain-never-matches-last-component", "default", "subpath", "missing-subpath",
            "subpath-is-not-a-file", "missing-namespace", "letter-case", "package-name-is-not-a-selector",
            "no-default", "default-with-subpath", "undeclared", "transitive",
            "own-package", "slash-name", "longer-name");
    @TempDir Path temp;
    private int next;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) { return (Map<String, Object>) value; }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) { return (List<Object>) value; }

    private static Map<String, Object> cases() throws IOException {
        try (var in = PackageGraphTest.class.getResourceAsStream("/imports/package-dependencies-v1.json");
             JsonParser json = new JsonFactory().createParser(in)) {
            json.nextToken();
            return map(value(json));
        }
    }

    private static Object value(JsonParser json) throws IOException {
        return switch (json.currentToken()) {
            case START_OBJECT -> {
                Map<String, Object> object = new LinkedHashMap<>();
                while (json.nextToken() != JsonToken.END_OBJECT) {
                    String key = json.currentName();
                    json.nextToken();
                    object.put(key, value(json));
                }
                yield object;
            }
            case START_ARRAY -> {
                List<Object> array = new ArrayList<>();
                while (json.nextToken() != JsonToken.END_ARRAY) array.add(value(json));
                yield array;
            }
            case VALUE_TRUE, VALUE_FALSE -> json.getBooleanValue();
            default -> json.getText();
        };
    }

    private static String quoted(Object text) { return '"' + text.toString().replace("\\", "\\\\") + '"'; }

    private static String manifest(Map<String, Object> found) {
        StringBuilder toml = new StringBuilder("[package]\nname = " + quoted(found.get("name"))
                + "\nversion = " + quoted(found.get("version")) + "\n\n[dependencies]\n");
        map(found.get("dependencies")).forEach((name, wanted) -> toml.append(quoted(name)).append(" = ")
                .append(wanted instanceof String version ? quoted(version) : "{ " + String.join(", ",
                        map(wanted).entrySet().stream().map(e -> e.getKey() + " = " + quoted(e.getValue())).toList()) + " }")
                .append('\n'));
        toml.append("\n[namespaces]\n");
        map(found.get("namespaces")).forEach((name, path) ->
                toml.append(quoted(name)).append(" = ").append(quoted(path)).append('\n'));
        return toml.toString();
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private static PackageGraph load(Path app) throws IOException {
        return PackageGraph.load(OresProjectConfig.load(app.resolve(OresProjectConfig.ATTO_MANIFEST_NAME), Map.of()));
    }

    private static String lock(Path app, Map<String, Object> lock) throws IOException {
        StringBuilder text = new StringBuilder("# .atto.lock v1: generated from .zpkg.lock; do not edit by hand\n[lock]\nversion = \"1\"\n"
                + "root = \"" + lock.get("root") + "\"\noffline = \"true\"\n");
        for (Object each : list(lock.get("packages"))) {
            Map<String, Object> entry = map(each);
            String source = entry.get("source").toString();
            Path folder = app.resolve(source.substring(source.indexOf(':') + 1)).normalize();
            String digest = source.startsWith("vendor:") && Files.isDirectory(folder)
                    && !Boolean.FALSE.equals(entry.get("digestMatches"))
                    ? PackageLock.treeDigest(PackageLock.fileDigests(folder)) : "0".repeat(64);
            text.append("\n[[package]]\nname = \"").append(entry.get("name")).append("\"\nversion = \"")
                    .append(entry.get("version")).append("\"\nsource = \"").append(source)
                    .append("\"\ntree_sha256 = \"").append(digest).append("\"\ndeps = \"")
                    .append(String.join(",", list(entry.get("deps")).stream().map(Object::toString).toList()))
                    .append("\"\n");
        }
        return text.toString();
    }

    @TestFactory
    Stream<DynamicTest> sharedGraphCases() throws IOException {
        return list(cases().get("graphs")).stream().map(PackageGraphTest::map)
                .filter(c -> GRAPH_PROFILE.contains(c.get("id"))).map(c ->
                DynamicTest.dynamicTest(c.get("id").toString(), () -> {
                    Path base = temp.toRealPath().resolve("case" + next++);
                    for (var each : map(c.get("packages")).entrySet()) {
                        write(base.resolve(each.getKey()).resolve(".atto.pkg.toml"), manifest(map(each.getValue())));
                        write(base.resolve(each.getKey()).resolve("src/http.atto"),
                                "use namespace http;\npub fnc one(): int { return 1; }\n");
                    }
                    Path app = base.resolve("app");
                    if (c.get("lock") != null) write(app.resolve(".atto.lock"), lock(app, map(c.get("lock"))));
                    if (c.get("locks") != null) write(base.resolve("baz/.atto.lock"), "ignored\n");
                    if (c.get("error") == null) {
                        assertEquals(c.get("graph"), load(app).order());
                    } else {
                        var failure = assertThrows(IllegalArgumentException.class, () -> load(app));
                        assertTrue(failure.getMessage().startsWith(c.get("error") + ": "), failure.getMessage());
                    }
                }));
    }

    @TestFactory
    Stream<DynamicTest> sharedImportCases() throws IOException {
        Map<String, Object> table = map(cases().get("importTable"));
        return list(cases().get("imports")).stream().map(PackageGraphTest::map)
                .filter(c -> IMPORT_PROFILE.contains(c.get("id"))).map(c ->
                DynamicTest.dynamicTest(c.get("id").toString(), () -> {
                    Path base = temp.toRealPath().resolve("import" + next++);
                    Map<String, Object> namespaces = map(c.getOrDefault("namespaces", table.get("namespaces")));
                    StringBuilder dep = new StringBuilder("[package]\nname = \"@acme.bar.baz\"\nversion = \"1.0.0\"\n[namespaces]\n");
                    namespaces.forEach((name, path) -> dep.append(quoted(name)).append(" = ").append(quoted(path)).append('\n'));
                    if (c.get("namespaces") == null) {
                        dep.append("[exports]\n");
                        map(table.get("exports")).forEach((path, name) ->
                                dep.append(quoted(path)).append(" = ").append(quoted(name)).append('\n'));
                    }
                    write(base.resolve("baz/.atto.pkg.toml"), dep.toString());
                    for (var each : namespaces.entrySet()) {
                        write(base.resolve("baz").resolve(each.getValue().toString()),
                                (each.getKey().equals("default") ? "" : "use namespace " + each.getKey() + ";\n")
                                        + "pub fnc one(): int { return 1; }\n");
                    }
                    write(base.resolve("baz/src/extra.atto"), "pub fnc one(): int { return 1; }\n");
                    write(base.resolve("app/.atto.pkg.toml"), "[package]\nname = \"@acme.bar.app\"\nversion = \"1.0.0\"\n"
                            + "[dependencies]\n\"@acme.bar.baz\" = { path = \"../baz\" }\n");
                    PackageGraph graph = load(base.resolve("app"));
                    String source = c.get("source").toString();
                    String selector = c.get("selector").toString();
                    if (c.get("error") == null) {
                        assertEquals(base.resolve("baz").resolve(c.get("file").toString()),
                                graph.select(graph.root(), source, selector).file());
                    } else {
                        var failure = assertThrows(IllegalArgumentException.class,
                                () -> graph.select(graph.root(), source, selector));
                        assertTrue(failure.getMessage().startsWith(c.get("error") + ": "), failure.getMessage());
                    }
                }));
    }

    @Test
    void treeDigestMatchesTheSharedVector() throws IOException {
        Map<String, Object> vector = map(cases().get("treeDigest"));
        TreeMap<String, String> files = new TreeMap<>();
        map(vector.get("files")).forEach((path, text) ->
                files.put(path, PackageLock.sha256(text.toString().getBytes(StandardCharsets.UTF_8))));
        assertEquals(vector.get("sha256"), PackageLock.treeDigest(files));
    }

    @Test
    void onlyCanonicalLocksParse() {
        String entry = "\n[[package]]\nname = \"%s\"\nversion = \"1.0.0\"\nsource = \"vendor:v/%s\"\ntree_sha256 = \""
                + "0".repeat(64) + "\"\ndeps = \"%s\"\n";
        String head = "# .atto.lock v1: generated from .zpkg.lock; do not edit by hand\n[lock]\nversion = \"1\"\n"
                + "root = \"app@1.0.0\"\noffline = \"true\"\n";
        String good = head + entry.formatted("a", "a", "b@1.0.0,c@1.0.0") + entry.formatted("b", "b", "");
        assertEquals(List.of("b@1.0.0", "c@1.0.0"), PackageLock.parse(good).packages().get("a").deps());
        for (String bad : List.of("", head.replace("\"1\"", "\"2\""), good.replace("\n", "\r\n"), good + "\n",
                good + "# note\n", good.replace("b@1.0.0,c@1.0.0", "c@1.0.0,b@1.0.0"),
                good.replace("b@1.0.0,c@1.0.0", "b@1.0.0,b@1.0.0"), good.replace("app@1.0.0", "app"),
                good.replace("vendor:v/b", "vendor:v/../b"), good.replace("vendor:v/b", "https://example.invalid/b"),
                head + entry.formatted("b", "b", "") + entry.formatted("a", "a", ""),
                head + entry.formatted("a", "a", "") + entry.formatted("a", "a", ""))) {
            var failure = assertThrows(IllegalArgumentException.class, () -> PackageLock.parse(bad), bad);
            assertTrue(failure.getMessage().startsWith("E_PACKAGE_LOCK: "), failure.getMessage());
        }
    }
}
