package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compiled guest acceptance through the explicit cross-file callable boundary.
 * Output alone does not prove iterative frame lowering or native execution.
 */
final class ActorScalarIterativeLanguageTest {
    @TempDir Path temp;

    private static String fixture(String name) throws Exception {
        try (InputStream source = ActorScalarIterativeLanguageTest.class.getResourceAsStream("/actor-stack/" + name)) {
            assertNotNull(source, "missing .atto compiler fixture " + name);
            return new String(source.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String run(String name, String entry) throws Exception {
        String code = fixture(name);
        int actor = code.indexOf("define actor ");
        assertTrue(actor > 0, "fixture must contain helper declarations followed by a source actor");
        String helpers = code.substring(0, actor).replaceFirst("(?m)^fnc " + entry + "[(]", "pub fnc " + entry + "(");
        assertTrue(helpers.contains("pub fnc " + entry + "("), "missing exported entry");
        Path root = Files.createDirectory(temp.resolve("linked"));
        Files.writeString(root.resolve("scalar-helpers.atto"), helpers);
        Path main = root.resolve("main.atto");
        Files.writeString(main, "import fnc " + entry + " from \"./scalar-helpers.atto\";\n\n" + code.substring(actor));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        LinkedProgramRunner.run(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), output, new ByteArrayOutputStream());
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void canonicalEightNonTailCallsReturnFromActorOwnedActivationPCs() throws Exception {
        assertEquals("8", run("non-tail-actor-frame.atto", "depth_sum"));
    }

    @Test
    void canonicalHundredThousandTailCallsUseConstantActorSpace() throws Exception {
        assertEquals("100000", run("proper-tail-actor-frame.atto", "tail_count"));
    }

    @Test
    void nonTailActorQuotaFailureDoesNotKillSiblingActor() throws Exception {
        assertEquals("starting|alive", run("sibling-after-budget-failure.atto", "blow_stack"));
    }

    @Test
    void scalarFunctionCallsReturnThroughDifferentCalleeAndCallerPCs() throws Exception {
        assertEquals("46", run("iterative-multi-fnc-returns.atto", "combine"));
    }

    @Test
    void canonicalMutualTailCallsDoNotRecursivelyEnterJvmEvaluator() throws Exception {
        assertEquals("0", run("iterative-mutual-tail.atto", "left"));
    }

    @Test
    void sameFileImplicitCallableRemainsRejected() throws Exception {
        String name = "non-tail-actor-frame.atto";
        Source source = Source.newBuilder(OresLanguage.ID, fixture(name), name)
                .mimeType(OresLanguage.MIME_TYPE).build();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        RuntimeException failure = assertThrows(RuntimeException.class, () -> {
            try (Context context = IsolatePolicy.developer()
                    .restrictedContextBuilder(ExecutionProfile.serverJit()).out(output).build()) {
                context.eval(source);
            }
        });
        assertTrue(String.valueOf(failure.getMessage()).contains("cannot implicitly access file/module callable"),
                () -> "expected explicit callable boundary, got: " + failure);
        assertNotEquals("8", output.toString(StandardCharsets.UTF_8));
    }
}
