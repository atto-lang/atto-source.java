package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.PackageLayout;
import dev.oreslang.config.OresProjectConfig;
import dev.oreslang.config.OresProjectConfig.PackageKind;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * atto-spec language/package-manifests-and-namespace-scopes-v3.md: three
 * package manifest kinds, namespace scopes that live inside one package, and
 * namespace-level incremental invalidation with an early interface cutoff.
 */
final class PackageManifestKindsAndScopesV3Test {
    private static final PackageLayout SHOP = new PackageLayout(Map.of("src", "shop"));
    @TempDir Path temp;

    private static String fn(String header, String name) {
        return (header == null ? "" : header + "\n") + "pub fnc " + name + "(): int { return 1; }\n";
    }

    // ---- headers ----------------------------------------------------------

    @Test void headerModesParseToParserOwnedMarkers() {
        assertEquals(Parser.ROOT_NAMESPACE_MARKER, Parser.parse(fn("use default namespace;", "a")).namespace());
        assertEquals(Parser.FILE_NAMESPACE_MARKER, Parser.parse(fn("use file namespace;", "a")).namespace());
        assertEquals(Parser.FOLDER_NAMESPACE_MARKER, Parser.parse(fn("use folder namespace;", "a")).namespace());
        assertEquals(Parser.DERIVED_NAMESPACE_PREFIX + "2",
                Parser.parse(fn("use default namespace(2);", "a")).namespace());
        assertEquals("x.y.z", Parser.parse(fn("use namespace x.y.z;", "a")).namespace());
        assertNull(Parser.parse(fn(null, "a")).namespace());
        // file/folder stay contextual words, not new keywords.
        assertDoesNotThrow(() -> Parser.parse("pub fnc file(int folder): int { return folder; }\n"));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(fn("use folder namespace x;", "a")));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(fn("use default namespace();", "a")));
    }

    @Test void omittedFileAndOutsidePackageDefaultAreTheSameFileScope() {
        var build = new IncrementalCompiler().compile(Map.of(
                "src/a.atto", fn(null, "a"),
                "src/b.atto", fn("use file namespace;", "b"),
                "tools/c.atto", fn("use default namespace;", "c")), Map.of(), SHOP);
        assertEquals("file:src/a.atto", build.units().get("src/a.atto").scope());
        assertEquals("file:src/b.atto", build.units().get("src/b.atto").scope());
        assertEquals("file:tools/c.atto", build.units().get("tools/c.atto").scope());
        assertNull(build.units().get("src/a.atto").namespace());
        assertNull(build.units().get("src/b.atto").namespace());
    }

    @Test void folderScopesUseTheExactPackageRelativeFolder() {
        var build = new IncrementalCompiler().compile(Map.of(
                "src/net/a.atto", fn("use folder namespace;", "a"),
                "src/net/b.atto", fn("use folder namespace;", "b"),
                "src/net/http/c.atto", fn("use folder namespace;", "c"),
                "src/db/net/d.atto", fn("use folder namespace;", "d"),
                "src/e.atto", fn("use folder namespace;", "e"),
                "src/net/n.atto", fn("use namespace net;", "n")), Map.of(), SHOP);
        assertEquals("folder:net", build.units().get("src/net/a.atto").scope());
        assertEquals("folder:net", build.units().get("src/net/b.atto").scope());
        assertEquals("folder:net/http", build.units().get("src/net/http/c.atto").scope(), "no recursion");
        assertEquals("folder:db/net", build.units().get("src/db/net/d.atto").scope(), "full path, not leaf");
        assertEquals("folder:", build.units().get("src/e.atto").scope(), "package-root folder key");
        assertEquals("net", build.units().get("src/net/n.atto").scope(), "named and folder keys never merge");
        assertEquals(Set.of("pkg:shop#folder:net", "pkg:shop#folder:net/http", "pkg:shop#folder:db/net",
                        "pkg:shop#folder:", "pkg:shop#net"),
                build.namespaceInterfaces().keySet());
    }

    @Test void defaultNamespaceIsThePackageRootNamedScope() {
        var build = new IncrementalCompiler().compile(Map.of(
                "src/a.atto", fn("use default namespace;", "a"),
                "src/deep/b.atto", fn("use default namespace;", "b"),
                "src/c.atto", fn("use namespace shop;", "c"),
                "lib/d.atto", fn("use default namespace;", "d")), Map.of(),
                new PackageLayout(Map.of("src", "shop", "lib", "util")));
        assertEquals("shop", build.units().get("src/a.atto").namespace());
        assertEquals("shop", build.units().get("src/deep/b.atto").namespace(), "root scope is not per folder");
        assertEquals("shop", build.units().get("src/c.atto").scope(), "the root scope is the package-named scope");
        assertEquals("util", build.units().get("lib/d.atto").namespace());
        // Same-named namespaces in different packages are different scopes.
        assertTrue(build.namespaceInterfaces().containsKey("pkg:shop#shop"));
        assertTrue(build.namespaceInterfaces().containsKey("pkg:util#util"));
    }

    // ---- incremental ------------------------------------------------------

    @Test void sharedScopePeersRecheckOnInterfaceOrMembershipChangeOnly() {
        var compiler = new IncrementalCompiler();
        Map<String, String> sources = new LinkedHashMap<>(Map.of(
                "src/m/a.atto", fn("use namespace m;", "a"),
                "src/m/b.atto", fn("use namespace m;", "b"),
                "src/m/f.atto", fn(null, "f")));
        compiler.compile(sources, Map.of(), SHOP);

        sources.put("src/m/a.atto", "use namespace m;\npub fnc a(): int { return 2; }\n");
        var body = compiler.compile(sources, Map.of(), SHOP);
        assertEquals(Set.of("src/m/a.atto"), body.rebuiltUnits(), "body edits stay in the file");

        sources.put("src/m/a.atto", "use namespace m;\npub fnc a(): int { return 2; }\npub fnc a2(): int { return 3; }\n");
        var widened = compiler.compile(sources, Map.of(), SHOP);
        assertEquals(Set.of("src/m/a.atto", "src/m/b.atto"), widened.rebuiltUnits(),
                "a named-scope interface change re-checks the whole scope, not file-local siblings");

        sources.put("src/m/c.atto", fn("use namespace m;", "c"));
        var joined = compiler.compile(sources, Map.of(), SHOP);
        assertEquals(Set.of("src/m/a.atto", "src/m/b.atto", "src/m/c.atto"), joined.rebuiltUnits(),
                "a new member changes the scope");

        assertTrue(compiler.compile(sources, Map.of(), SHOP).rebuiltUnits().isEmpty());
    }

    @Test void changingHeaderModeRekeysTheUnit() {
        var compiler = new IncrementalCompiler();
        Map<String, String> sources = new LinkedHashMap<>(Map.of(
                "src/p.atto", "define module p as\n  pub fnc one(): int { return 1; }\nend\n",
                "src/q.atto", "import module p from \"./p.atto\";\npub fnc q(): int { return p.one(); }\n"));
        compiler.compile(sources, Map.of(), SHOP);
        sources.put("src/p.atto", "use folder namespace;\n" + sources.get("src/p.atto"));
        var moved = compiler.compile(sources, Map.of(), SHOP);
        assertEquals("folder:", moved.units().get("src/p.atto").scope());
        assertTrue(moved.rebuilt("src/p.atto"));
        assertTrue(moved.rebuilt("src/q.atto"), "importers see the re-keyed owner");
    }

    private static Map<String, String> chain(String providerExtra, String middleSurface) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("src/p.atto", "define module p as\n  pub fnc one(): int { return 1; }\n" + providerExtra + "end\n");
        sources.put("src/d.atto", "import module p from \"./p.atto\";\ndefine module d as\n"
                + "  pub fnc two(): int { return p.one() + 1; }\n" + middleSurface + "end\n");
        sources.put("src/c.atto", "import module d from \"./d.atto\";\npub fnc three(): int { return d.two() + 1; }\n");
        return sources;
    }

    @Test void portableDependentsCutOffInterfacePropagation() {
        var compiler = new IncrementalCompiler();
        compiler.compile(chain("", ""), Map.of(), SHOP);
        var widened = compiler.compile(chain("  pub fnc extra(): int { return 9; }\n", ""), Map.of(), SHOP);
        assertTrue(widened.rebuilt("src/p.atto"));
        assertTrue(widened.rebuilt("src/d.atto"), "direct importers re-check");
        assertTrue(widened.reused("src/c.atto"),
                "d's public surface is explicit and portable, so c cannot observe p's change");
    }

    @Test void nonPortableDependentsKeepTheConservativeClosure() {
        String nominal = "  pub define class Box as\n  end\n";
        var compiler = new IncrementalCompiler();
        compiler.compile(chain("", nominal), Map.of(), SHOP);
        var widened = compiler.compile(chain("  pub fnc extra(): int { return 9; }\n", nominal), Map.of(), SHOP);
        assertTrue(widened.rebuilt("src/d.atto"));
        assertTrue(widened.rebuilt("src/c.atto"), "a public nominal surface may expose the provider");
    }

    // ---- manifests --------------------------------------------------------

    private Path pkg(String dir, String manifest, String body) throws Exception {
        Path root = Files.createDirectories(temp.resolve(dir));
        Files.writeString(root.resolve(manifest), body);
        return root;
    }

    @Test void manifestFileNamesDeclareThePackageKind() throws Exception {
        Path app = pkg("app", ".atto.toml", "[package]\nname = \"shop-app\"\n");
        Path lib = pkg("lib", ".atto.pkg.toml", "[package]\nname = \"shop-lib\"\n");
        Path cli = pkg("cli", ".atto.cli.toml", "[package]\nname = \"shopctl\"\n[cli]\nname = \"shopctl\"\n");
        Path legacy = pkg("legacy", ".oreslangc.cfg.toml", "schema_version = \"1\"\n");
        assertEquals(PackageKind.APP, OresProjectConfig.discover(app, Map.of()).packageKind());
        assertEquals(PackageKind.LIBRARY, OresProjectConfig.discover(lib, Map.of()).packageKind());
        assertEquals(PackageKind.CLI, OresProjectConfig.discover(cli, Map.of()).packageKind());
        assertEquals(PackageKind.LEGACY, OresProjectConfig.discover(legacy, Map.of()).packageKind());
        assertTrue(PackageKind.LIBRARY.importable());
        assertFalse(PackageKind.APP.importable());
        assertFalse(PackageKind.CLI.importable());
        assertTrue(PackageKind.CLI.runnable());
        assertFalse(PackageKind.LIBRARY.runnable());
    }

    @Test void manifestsFailClosed() throws Exception {
        Path both = pkg("both", ".atto.toml", "[package]\nname = \"both\"\n");
        Files.writeString(both.resolve(".atto.cli.toml"), "[package]\nname = \"both\"\n");
        var ambiguous = assertThrows(IllegalArgumentException.class, () -> OresProjectConfig.discover(both, Map.of()));
        assertTrue(ambiguous.getMessage().contains(".atto.toml and .atto.cli.toml"), ambiguous.getMessage());

        Path liar = pkg("liar", ".atto.pkg.toml", "[package]\nname = \"liar\"\nkind = \"app\"\n");
        assertThrows(IllegalArgumentException.class, () -> OresProjectConfig.discover(liar, Map.of()));
        Path agrees = pkg("agrees", ".atto.pkg.toml", "[package]\nname = \"agrees\"\nkind = \"library\"\n");
        assertEquals(PackageKind.LIBRARY, OresProjectConfig.discover(agrees, Map.of()).packageKind());

        Path stray = pkg("stray", ".atto.toml", "[package]\nname = \"stray\"\n[cli]\nname = \"x\"\n");
        assertThrows(IllegalArgumentException.class, () -> OresProjectConfig.discover(stray, Map.of()));
        Path badCli = pkg("badcli", ".atto.cli.toml", "[package]\nname = \"badcli\"\n[cli]\nname = \"Bad Name\"\n");
        assertThrows(IllegalArgumentException.class, () -> OresProjectConfig.discover(badCli, Map.of()));
        Path nameless = pkg("nameless", ".atto.cli.toml", "[cli]\nname = \"x\"\n");
        assertThrows(IllegalArgumentException.class, () -> OresProjectConfig.discover(nameless, Map.of()));
    }

    @Test void layoutDiscoveryFindsNearestManifestAndNestedPackages() throws Exception {
        pkg("ws/app", ".atto.toml", "[package]\nname = \"shop-app\"\n");
        pkg("ws/app/vendor/json", ".atto.pkg.toml", "[package]\nname = \"json\"\n");
        pkg("ws/tools", ".atto.cli.toml", "[package]\nname = \"shopctl\"\n");
        Path ws = temp.resolve("ws");
        var layout = PackageLayout.discover(ws, List.of(
                "app/src/main.atto", "app/vendor/json/parse.atto", "tools/cmd.atto", "loose/x.atto"));
        assertEquals("pkg:shop_app", layout.packageId("app/src/main.atto"));
        assertEquals("pkg:json", layout.packageId("app/vendor/json/parse.atto"),
                "a nested manifest starts a new package; namespaces never span it");
        assertEquals("pkg:shopctl", layout.packageId("tools/cmd.atto"));
        assertEquals("file:loose/x.atto", layout.packageId("loose/x.atto"));
        assertEquals("shop_app", layout.effectiveNamespace("app/src/main.atto", Parser.ROOT_NAMESPACE_MARKER));
        assertEquals(new PackageLayout.ScopeKey("pkg:shop_app", PackageLayout.ScopeKind.FOLDER, "src"),
                layout.scopeOf("app/src/main.atto", Parser.FOLDER_NAMESPACE_MARKER));
    }
}
