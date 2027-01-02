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
 * current spec and adds the canonical package naming, range and override cases. Future
 * registry and named source cases await their own implementation.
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
            "cycle-through-root", "cycles-that-share-a-package", "cycle-not-listed", "cycle-locked",
            "two-folders", "path-and-version", "two-versions", "lock-missing",
            "lock-other-root", "lock-entry-missing", "lock-other-version", "lock-unused-entry",
            "lock-registry-not-vendored", "lock-deps-differ", "lock-vendor-leaves-root", "locked-package-with-path",
            "lock-digest", "lock-wrong-identity", "dependency-lock-ignored", "name-with-hyphens",
            "name-with-slashes", "name-one-part", "name-four-parts", "app-caret", "app-caret-exact-low", "app-tilde", "app-pair",
            "app-caret-zero-minor", "app-caret-too-new", "app-caret-next-major", "app-tilde-next-minor",
            "app-pair-limit", "app-caret-zero-minor-limit", "app-caret-zero-patch-limit", "pkg-range",
            "cli-range", "cli-exact", "app-star", "app-latest",
            "app-two-numbers", "app-x", "app-pair-reversed", "app-dependency-has-range",
            "override", "override-missing", "disagree", "disagree-with-override",
            "override-range", "override-unused", "override-in-pkg");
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
        return toml.append("\n[namespaces]\n").append(strings(map(found.get("namespaces")))).toString();
    }

    private static String strings(Map<String, Object> table) {
        StringBuilder toml = new StringBuilder();
        table.forEach((name, value) -> toml.append(quoted(name)).append(" = ").append(quoted(value)).append('\n'));
        return toml.toString();
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private static PackageGraph load(Path app) throws IOException {
        return PackageGraph.load(OresProjectConfig.load(app.resolve(OresProjectConfig.manifestIn(app).orElseThrow()), Map.of()));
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
                        boolean root = each.getKey().equals("app");
                        String file = root ? c.getOrDefault("manifest", ".atto.pkg.toml").toString() : ".atto.pkg.toml";
                        String overrides = root && c.get("overrides") != null
                                ? "\n[overrides]\n" + strings(map(c.get("overrides"))) : "";
                        write(base.resolve(each.getKey()).resolve(file), manifest(map(each.getValue())) + overrides);
                        write(base.resolve(each.getKey()).resolve("src/http.atto"),
                                "use namespace http;\npub fnc one(): int { return 1; }\n");
                    }
                    Path app = base.resolve("app");
                    if (c.get("lock") != null) write(app.resolve(".atto.lock"), lock(app, map(c.get("lock"))));
                    if (c.get("locks") != null) write(base.resolve("baz/.atto.lock"), "ignored\n");
                    if (c.get("error") == null) {
                        PackageGraph graph = load(app);
                        assertEquals(c.get("graph"), graph.order());
                        assertEquals(c.getOrDefault("cycles", List.of()), graph.cycles());
                        assertEquals(graph.cycles().size(), graph.warnings().size());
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
    void lockedDepsMayStartWithEachOther() throws IOException {
        // '-' and digits sort before '@', so the lock's order of these ids is not name order.
        List<String> names = List.of("@acme.net.http", "@acme.net.http-x", "@acme.net.http2");
        List<String> ids = List.of("@acme.net.http-x@1.0.0", "@acme.net.http2@1.0.0", "@acme.net.http@1.0.0");
        Path app = temp.toRealPath().resolve("prefix");
        StringBuilder wanted = new StringBuilder();
        for (String name : names) {
            write(app.resolve("vendor").resolve(name.substring(10)).resolve(".atto.pkg.toml"),
                    "[package]\nname = " + quoted(name) + "\nversion = \"1.0.0\"\n");
            wanted.append(quoted(name)).append(" = \"1.0.0\"\n");
        }
        write(app.resolve("vendor/client/.atto.pkg.toml"),
                "[package]\nname = \"@acme.net.client\"\nversion = \"1.0.0\"\n[dependencies]\n" + wanted);
        write(app.resolve(".atto.pkg.toml"), "[package]\nname = \"@acme.net.app\"\nversion = \"1.0.0\"\n"
                + "[dependencies]\n\"@acme.net.client\" = \"1.0.0\"\n");
        List<Object> packages = new ArrayList<>();
        packages.add(Map.of("name", "@acme.net.client", "version", "1.0.0", "source", "vendor:vendor/client", "deps", ids));
        for (String name : names) {
            packages.add(Map.of("name", name, "version", "1.0.0", "source", "vendor:vendor/" + name.substring(10),
                    "deps", List.of()));
        }
        write(app.resolve(".atto.lock"), lock(app, Map.of("root", "@acme.net.app@1.0.0", "packages", packages)));
        var order = new ArrayList<>(names);
        order.addAll(List.of("@acme.net.client", "@acme.net.app"));
        assertEquals(order, load(app).order());
    }

    @Test
    void programManifestsOwnTheirFolder() throws IOException {
        Path base = temp.toRealPath().resolve("programs");
        write(base.resolve("lib/.atto.pkg.toml"), "[package]\nname = \"@acme.bar.lib\"\nversion = \"1.0.0\"\n");
        for (String file : List.of(".atto.toml", ".atto.app.toml", ".atto.cli.toml", ".atto.daemon.toml")) {
            Path folder = base.resolve(file.substring(1));
            write(folder.resolve(file), "[package]\nname = \"@acme.bar.app\"\nversion = \"1.0.0\"\n"
                    + "[dependencies]\n\"@acme.bar.lib\" = { path = \"../lib\" }\n[entrypoints]\nmain = \"src/main.atto\"\n");
            write(folder.resolve("src/main.atto"), "");
            var config = OresProjectConfig.discover(folder.resolve("src/main.atto"), Map.of());
            assertEquals(folder.resolve(file), config.manifestPath().orElseThrow());
            assertEquals(folder.resolve("src/main.atto"), config.mainEntrypoint().orElseThrow());
            assertEquals(List.of("@acme.bar.lib", "@acme.bar.app"), PackageGraph.load(config).order());
            // A relative import may not reach a program that lives below another package.
            Path outer = base.resolve("outer-" + folder.getFileName());
            write(outer.resolve(".atto.pkg.toml"), "[package]\nname = \"outer\"\n");
            write(outer.resolve("inner").resolve(file), "[package]\nname = \"inner\"\n");
            write(outer.resolve("inner/x.atto"), "");
            var importer = OresProjectConfig.discover(outer, Map.of());
            assertThrows(IllegalArgumentException.class,
                    () -> importer.resolveImport(outer.resolve("main.atto"), "./inner/x.atto"));
            // Programs cannot be dependencies.
            write(outer.resolve(".atto.pkg.toml"), "[package]\nname = \"outer\"\nversion = \"1.0.0\"\n"
                    + "[dependencies]\ninner = { path = \"inner\" }\n");
            var failure = assertThrows(IllegalArgumentException.class, () -> load(outer));
            assertTrue(failure.getMessage().startsWith("E_PACKAGE_MISSING: "), failure.getMessage());
        }
    }

    @Test
    void onlyLibrariesCanBeReachedAgainInACycle() throws IOException {
        Path base = temp.toRealPath().resolve("kinds");
        write(base.resolve("lib/.atto.pkg.toml"), "[package]\nname = \"lib\"\nversion = \"1.0.0\"\n"
                + "[dependencies]\nroot = { path = \"../root\" }\n");
        String root = "[package]\nname = \"root\"\nversion = \"1.0.0\"\nkind = \"%s\"\n"
                + "[dependencies]\nlib = { path = \"../lib\" }\n";
        write(base.resolve("root/.atto.pkg.toml"), root.formatted("library"));
        assertEquals(List.of(List.of("root", "lib", "root")), load(base.resolve("root")).cycles());
        write(base.resolve("root/.atto.pkg.toml"), root.formatted("app"));
        for (String start : List.of("root", "lib")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> load(base.resolve(start)));
            assertTrue(failure.getMessage().startsWith("E_PACKAGE_MISSING: "), failure.getMessage());
        }
    }

    @Test
    void severalManifestsInOneFolder() throws IOException {
        Path folder = temp.toRealPath().resolve("several");
        write(folder.resolve(".atto.toml"), "[package]\nname = \"app\"\n");
        for (String second : List.of(".atto.app.toml", ".atto.cli.toml", OresProjectConfig.MANIFEST_NAME)) {
            write(folder.resolve(second), "schema_version = \"1\"\n");
            var failure = assertThrows(IllegalArgumentException.class, () -> OresProjectConfig.discover(folder, Map.of()));
            assertTrue(failure.getMessage().contains(second), failure.getMessage());
            Files.delete(folder.resolve(second));
        }
        // The library keeps the folder, as before programs had manifests.
        write(folder.resolve(".atto.pkg.toml"), "[package]\nname = \"lib\"\n");
        assertEquals(folder.resolve(".atto.pkg.toml"),
                OresProjectConfig.discover(folder, Map.of()).manifestPath().orElseThrow());
    }

    @Test
    void kindMatchesTheFileName() throws IOException {
        Path folder = temp.toRealPath().resolve("kind");
        write(folder.resolve(".atto.cli.toml"), "[package]\nname = \"tool\"\nkind = \"cli\"\n");
        assertEquals(List.of("tool"), load(folder).order());
        write(folder.resolve(".atto.cli.toml"), "[package]\nname = \"tool\"\nkind = \"app\"\n");
        var failure = assertThrows(IllegalArgumentException.class, () -> load(folder));
        assertTrue(failure.getMessage().startsWith("E_PACKAGE_MANIFEST: kind/.atto.cli.toml"), failure.getMessage());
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

    private static final String SHARED_IDS = "@acme.net.cli@1.0.0,@acme.net.lib@1.0.0";

    private Path sharedFolder() throws IOException {
        Path dir = temp.toRealPath().resolve("shared");
        write(dir.resolve(".atto.pkg.toml"), """
                [package]
                name = "@acme.net.lib"
                version = "1.0.0"
                [namespaces]
                api = "src/api.atto"
                [dependencies]
                "@acme.net.low" = "1.0.0"
                """);
        write(dir.resolve(".atto.cli.toml"), """
                [package]
                name = "@acme.net.cli"
                version = "1.0.0"
                [source]
                roots = ["cmd"]
                [dependencies]
                "@acme.net.lib" = {path=".", version="1.0.0"}
                """);
        write(dir.resolve("src/api.atto"), "namespace api;\n");
        write(dir.resolve("src/private.atto"), "");
        // The same namespace in a sibling is distinct.
        write(dir.resolve("cmd/main.atto"), "namespace api;\n");
        write(dir.resolve("vendor/low/.atto.pkg.toml"),
                "[package]\nname=\"@acme.net.low\"\nversion=\"1.0.0\"\n");
        var entry = Map.of("name", "@acme.net.low", "version", "1.0.0",
                "source", "vendor:vendor/low", "deps", List.of());
        String manager = "opaque resolver lock\n";
        write(dir.resolve(".zpkg.lock"), manager);
        String header = "offline = \"true\"\n";
        write(dir.resolve(".atto.lock"), lock(dir, Map.of("root", SHARED_IDS, "packages", List.of(entry)))
                .replace(header, header + "uses = \".zpkg.lock\"\nuses_sha256 = \""
                        + PackageLock.sha256(manager.getBytes(StandardCharsets.UTF_8)) + "\"\n"));
        return dir;
    }

    @Test
    void folderSelectsOneRootButVerifiesTheWholeLock() throws IOException {
        Path dir = sharedFolder();
        Path main = dir.resolve("cmd/main.atto");
        var config = OresProjectConfig.discover(main, Map.of());
        var graph = PackageGraph.load(config);
        assertEquals("@acme.net.cli", graph.root().name());
        assertEquals(List.of("@acme.net.low", "@acme.net.lib", "@acme.net.cli"), graph.order());
        assertEquals(dir.resolve("src/api.atto"), graph.select(graph.root(), "@acme.net.lib", "api").file());
        assertThrows(IllegalArgumentException.class, () -> graph.select(graph.root(), "@acme.net.low", "default"));
        assertEquals("@acme.net.lib", PackageGraph.load(OresProjectConfig.discover(
                dir.resolve("src/api.atto"), Map.of())).root().name());
        assertThrows(IllegalArgumentException.class, () -> OresProjectConfig.discover(dir, Map.of()));

        // Remove the sibling edge. The library still owns the vendor entry.
        Path cli = dir.resolve(".atto.cli.toml");
        write(cli, Files.readString(cli).split("\\[dependencies]")[0]);
        var separate = PackageGraph.load(OresProjectConfig.discover(main, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> separate.select(separate.root(), "@acme.net.lib", "api"));
        write(dir.resolve("vendor/low/extra.atto"), "changed");
        assertThrows(IllegalArgumentException.class, () -> PackageGraph.load(config));
    }

    @Test
    void sharedPackagesKeepTheirPrivateFiles() throws IOException {
        Path dir = sharedFolder();
        Path main = dir.resolve("cmd/main.atto");
        var config = OresProjectConfig.discover(main, Map.of());
        write(dir.resolve("cmd/own.atto"), "");
        assertEquals(dir.resolve("cmd/own.atto"), config.resolveImport(main, "./own.atto").orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> config.resolveImport(main, "../src/private.atto"));
        assertThrows(IllegalArgumentException.class, () -> config.resolveImport(main, "+/src/private.atto"));
        Files.createSymbolicLink(dir.resolve("cmd/alias"), dir.resolve("src"));
        assertThrows(IllegalArgumentException.class, () -> config.resolveImport(main, "./alias/private.atto"));
        write(dir.resolve("cmd/inner/.atto.pkg.toml"), "[package]\nname=\"nested\"\n");
        write(dir.resolve("cmd/inner/private.atto"), "");
        assertThrows(IllegalArgumentException.class, () -> config.resolveImport(main, "./inner/private.atto"));
    }

    @Test
    void rootListIsCanonicalAndComplete() throws IOException {
        Path dir = sharedFolder();
        Path lock = dir.resolve(".atto.lock");
        String original = Files.readString(lock);
        for (String bad : List.of("@acme.net.lib@1.0.0,@acme.net.cli@1.0.0", SHARED_IDS + ",",
                SHARED_IDS + ",@acme.net.lib@2.0.0", SHARED_IDS + ",@acme.net.lib@1.0.0")) {
            assertThrows(IllegalArgumentException.class, () -> PackageLock.parse(original.replace(SHARED_IDS, bad)));
        }
        write(lock, original.replace(SHARED_IDS, "@acme.net.lib@1.0.0"));
        assertThrows(IllegalArgumentException.class, () -> load(dir));
        write(lock, original);
        write(dir.resolve(".zpkg.lock"), "changed");
        assertThrows(IllegalArgumentException.class, () -> load(dir));
    }

    @Test
    void sharedRootsRejectOverlapsGapsAndAmbiguousIdentities() throws IOException {
        Path dir = sharedFolder();
        Path lib = dir.resolve(".atto.pkg.toml");
        String original = Files.readString(lib);
        for (String bad : List.of("cmd", "cmd/tools", "../outside", "./src", "src//path")) {
            write(lib, original + "[source]\nroots=[\"" + bad + "\"]\n");
            assertThrows(IllegalArgumentException.class, () -> load(dir), bad);
        }
        write(lib, original + "[source]\nroots=[\"src\"]\n");
        assertThrows(IllegalArgumentException.class, () -> OresProjectConfig.discover(dir.resolve("other.atto"), Map.of()));
        for (String name : List.of("@acme.net.cli", "@acme.other.lib", "lib")) {
            write(lib, original.replace("@acme.net.lib", name));
            assertThrows(IllegalArgumentException.class, () -> load(dir));
        }
    }

    @Test
    void programsCannotBeImportedOrSetConflictingOverrides() throws IOException {
        Path dir = sharedFolder();
        Path cli = dir.resolve(".atto.cli.toml");
        String original = Files.readString(cli);
        Path lib = dir.resolve(".atto.pkg.toml");
        String library = Files.readString(lib);
        write(lib, library + "\"@acme.net.cli\" = {path=\".\"}\n");
        var error = assertThrows(IllegalArgumentException.class, () -> load(dir));
        assertTrue(error.getMessage().contains("only a library"), error.getMessage());
        write(lib, library);
        write(cli, original + "[overrides]\n\"@acme.net.low\"=\"1.0.0\"\n");
        write(dir.resolve(".atto.daemon.toml"), """
                [package]
                name = "@acme.net.daemon"
                version = "1.0.0"
                [source]
                roots = ["daemon"]
                [overrides]
                "@acme.net.low" = "2.0.0"
                """);
        var conflict = assertThrows(IllegalArgumentException.class, () -> load(dir));
        assertTrue(conflict.getMessage().contains("conflicting overrides"), conflict.getMessage());
    }

    private record Linked(Path app, Path home, Path target, Path link, String lock) {
        PackageGraph graph() throws IOException {
            return PackageGraph.load(OresProjectConfig.load(app.resolve(".atto.toml"),
                    Map.of("ATTO_HOME", home.toString())));
        }

        void fails(String code) {
            var error = assertThrows(IllegalArgumentException.class, this::graph);
            assertTrue(error.getMessage().startsWith(code), error.getMessage());
        }
    }

    private Linked linked() throws IOException {
        Path base = temp.toRealPath();
        Path app = base.resolve("app");
        Path target = base.resolve("store/content");
        Path home = base.resolve("atto");
        String relative = "acme/net/http/1.4.2";
        Path link = home.resolve("deps").resolve(relative);
        write(app.resolve(".atto.toml"), """
                [package]
                name = "@acme.demo.app"
                version = "1.0.0"
                [dependencies]
                "@acme.net.http" = "1.4.2"
                """);
        write(target.resolve(".atto.pkg.toml"), """
                [package]
                name = "@acme.net.http"
                version = "1.4.2"
                [namespaces]
                default = "lib.atto"
                """);
        write(target.resolve("lib.atto"), "pub fnc answer(): int { return 42; }\n");
        Files.createDirectories(link.getParent());
        var entry = Map.of("name", "@acme.net.http", "version", "1.4.2",
                "source", "vendor:../store/content", "deps", List.of());
        String text = lock(app, Map.of("root", "@acme.demo.app@1.0.0", "packages", List.of(entry)))
                .replace("vendor:../store/content", "deps:" + relative);
        write(app.resolve(".atto.lock"), text);
        return new Linked(app, home, target, link, text);
    }

    @Test
    void readOnlyDependencyFolderUsesOnlyTheNamedLink() throws IOException {
        Linked fixture = linked();
        Path link = fixture.link();
        Files.createSymbolicLink(link.resolveSibling("1.4.3"), fixture.target());
        fixture.fails("E_PACKAGE_MISSING");
        Files.createDirectory(link);
        fixture.fails("E_PACKAGE_MISSING");
        Files.delete(link);
        Files.createSymbolicLink(link, fixture.target());
        var graph = fixture.graph();
        var selected = graph.select(graph.root(), "@acme.net.http", "default");
        assertEquals(fixture.target().resolve("lib.atto"), selected.file());
        assertThrows(IllegalArgumentException.class, () -> graph.select(graph.root(), "@acme.net.other", "default"));
        String hash = PackageLock.treeDigest(PackageLock.fileDigests(fixture.target()));
        String suffixed = "1.4.2+" + hash.substring(0, 12);
        Files.move(link, link.resolveSibling(suffixed));
        write(fixture.app().resolve(".atto.lock"), fixture.lock().replace("/http/1.4.2", "/http/" + suffixed));
        assertEquals(graph.order(), fixture.graph().order());
        write(fixture.target().resolve(".atto.pkg.toml"), "bad toml [");
        fixture.fails("E_PACKAGE_DIGEST");
    }

    @Test
    void dependencyPathsAreBoundToNameVersionAndDigest() throws IOException {
        Linked fixture = linked();
        for (String path : List.of("../http", "/tmp/http", "acme/net/other/1.4.2", "acme/net/http/1.4.3",
                "acme/net/http/1.4.2+wrong", "acme/net/http/1.4.2+000000000000", "acme//net/http/1.4.2")) {
            String text = fixture.lock().replace("acme/net/http/1.4.2", path);
            var ex = assertThrows(IllegalArgumentException.class, () -> PackageLock.parse(text));
            assertTrue(ex.getMessage().contains("E_PACKAGE_LOCK"), path);
        }
        var relative = OresProjectConfig.load(fixture.app().resolve(".atto.toml"), Map.of("ATTO_HOME", "../local"));
        var ex = assertThrows(IllegalArgumentException.class, () -> PackageGraph.load(relative));
        assertTrue(ex.getMessage().contains("ATTO_HOME"), ex.getMessage());
    }

    @Test
    void dependencyFolderRejectsParentAndInteriorLinks() throws IOException {
        Linked fixture = linked();
        Files.createSymbolicLink(fixture.link(), fixture.target());
        Path internal = fixture.target().resolve("linked.atto");
        Files.createSymbolicLink(internal, fixture.target().resolve("lib.atto"));
        fixture.fails("E_PACKAGE_DIGEST");
        Files.delete(internal);
        Path parent = fixture.link().getParent();
        Path moved = Files.move(parent, parent.resolveSibling("displaced"));
        Files.createSymbolicLink(parent, moved);
        fixture.fails("E_PACKAGE_MISSING");
    }
}
