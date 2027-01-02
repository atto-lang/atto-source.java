package dev.oreslang.config;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The requirements of atto-spec conformance/toolchain-requirements-v1.json, copied unchanged.
 * The form is checked, and the versions are not compared: {@code attoc} is another compiler.
 */
final class ToolchainTableTest {
    private static final List<String> MANIFESTS =
            List.of(".atto.pkg.toml", ".atto.toml", ".atto.app.toml", ".atto.cli.toml", ".atto.daemon.toml");
    @TempDir Path temp;

    /** The strings of one list: the texts of its objects, or its own items. */
    private static List<String> texts(String list) throws IOException {
        List<String> found = new ArrayList<>();
        try (var in = ToolchainTableTest.class.getResourceAsStream("/imports/toolchain-requirements-v1.json");
             JsonParser json = new JsonFactory().createParser(in)) {
            json.nextToken();
            while (json.nextToken() != JsonToken.END_OBJECT) {
                boolean wanted = json.currentName().equals(list);
                json.nextToken();
                if (!wanted) { json.skipChildren(); continue; }
                while (json.nextToken() != JsonToken.END_ARRAY) {
                    if (json.currentToken() == JsonToken.VALUE_STRING) { found.add(json.getText()); continue; }
                    while (json.nextToken() != JsonToken.END_OBJECT) {
                        String field = json.currentName();
                        json.nextToken();
                        if (field.equals("text")) found.add(json.getText()); else json.skipChildren();
                    }
                }
            }
        }
        return found;
    }

    private void load(String manifest, String table) throws IOException {
        Path file = temp.resolve(manifest);
        Files.writeString(file, table + "\n[package]\nname = \"@acme.demo.app\"\nversion = \"1.0.0\"\n");
        try {
            PackageGraph.load(OresProjectConfig.load(file, Map.of()));
        } finally {
            Files.delete(file);
        }
    }

    private void refused(String manifest, String table, String why) {
        var failure = assertThrows(IllegalArgumentException.class, () -> load(manifest, table), manifest + "\n" + table);
        assertTrue(failure.getMessage().startsWith("E_PACKAGE_MANIFEST: ")
                && failure.getMessage().contains(manifest + ": " + why), failure.getMessage());
    }

    @Test
    void requirementsOfTheSpecificationAreAccepted() throws Exception {
        List<String> texts = texts("requirements");
        assertEquals(24, texts.size());
        for (String text : texts) load(".atto.pkg.toml", "[toolchain]\nattoc = \"" + text + "\"\natto = '" + text + "'\n");
        for (String manifest : MANIFESTS) {
            load(manifest, "[toolchain]\nattoc = \"^9\"\n");
            load(manifest, "[toolchain]\n");
        }
        assertTrue(ToolchainTable.requirement("1" + ",1".repeat(31)));
    }

    @Test
    void otherTextsAreRefused() throws Exception {
        List<String> texts = texts("invalidRequirements");
        assertEquals(33, texts.size());
        for (String text : texts) {
            refused(".atto.pkg.toml", "[toolchain]\natto = \"" + text + "\"\n", "[toolchain].atto needs a version requirement");
        }
        assertTrue(!ToolchainTable.requirement("1" + ",1".repeat(32)));
        assertTrue(!ToolchainTable.requirement("1.2.3-" + "a.".repeat(100_000)));
        assertTrue(!ToolchainTable.requirement("^" + " ".repeat(200_000) + "x1"));
    }

    @Test
    void otherTablesAreRefusedInEveryManifest() {
        for (String manifest : MANIFESTS) {
            refused(manifest, "[toolchain]\nnode = \"24\"\n", "unknown [toolchain] key 'node'");
            refused(manifest, "[toolchain]\nAttoc = \"^0.2\"\n", "unknown [toolchain] key 'Attoc'");
            refused(manifest, "[toolchain]\nattoc = 2\n", "[toolchain].attoc needs a version requirement");
            refused(manifest, "[toolchain]\nattoc = [\"^0.2\"]\n", "[toolchain].attoc needs a version requirement");
            refused(manifest, "[toolchain]\natto = { version = \"^0.2\" }\n", "[toolchain].atto needs a version requirement");
            refused(manifest, "toolchain = \"^0.2\"\n", "[toolchain] must be a table");
            refused(manifest, "[[toolchain]]\nattoc = \"^0.2\"\n", "[toolchain] must be a table");
        }
    }

    @Test
    void theTableOfADependencyIsCheckedToo() throws Exception {
        Path app = Files.createDirectories(temp.resolve("app"));
        Path library = Files.createDirectories(temp.resolve("library")).resolve(".atto.pkg.toml");
        Path manifest = app.resolve(".atto.app.toml");
        Files.writeString(manifest, "[package]\nname = \"@acme.demo.app\"\nversion = \"1.0.0\"\n"
                + "[dependencies]\n\"@acme.demo.library\" = { path = \"../library\" }\n");
        String name = "[package]\nname = \"@acme.demo.library\"\nversion = \"1.0.0\"\n";
        Files.writeString(library, name + "[toolchain]\nattoc = \"^9\"\n");
        assertDoesNotThrow(() -> PackageGraph.load(OresProjectConfig.load(manifest, Map.of())));
        Files.writeString(library, name + "[toolchain]\nattoc = \"newest\"\n");
        var failure = assertThrows(IllegalArgumentException.class,
                () -> PackageGraph.load(OresProjectConfig.load(manifest, Map.of())));
        assertTrue(failure.getMessage().contains("library/.atto.pkg.toml: [toolchain].attoc"), failure.getMessage());
    }
}
