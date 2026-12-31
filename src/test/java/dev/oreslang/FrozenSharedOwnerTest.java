package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class FrozenSharedOwnerTest {
    @TempDir Path temp;
    private static final String TYPES = """
            define class Witness as
              pub final int value = 42;
            end
            define class MutableWitness as
              pub let int value = 42;
            end
            define class Holder as
              val Shared<Witness> witness;
              pub retain() -> Shared<Witness> {
                return share! self.witness;
              }
            end
            """;

    private String run(String body) throws Exception {
        return run(TYPES, body);
    }

    private String run(String types, String body) throws Exception {
        Path source = temp.resolve("main.atto");
        Files.writeString(source, types + "pub routine main(): void {\n" + body + "\n}\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(source, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test void conversionAndExplicitRetainPreserveIdentity() throws Exception {
        assertEquals("42", run("""
                val Witness unique = new Witness();
                val Shared<Witness> first = share! unique;
                val Holder holder = new Holder(share! first);
                val Shared<Witness> second = holder.retain();
                val Shared<Witness> different = share! new Witness();
                if first is second && !(first is different) do
                  stdio.stdout.write(second.value);
                fi
                """));
    }

    private void rejects(String body, String diagnostic) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> run(body));
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test void uniqueOwnerIsConsumed() {
        rejects("""
                val Witness unique = new Witness();
                val Shared<Witness> first = share! unique;
                stdio.stdout.write(unique.value);
                """, "E_MOVED");
    }

    @Test void frozenFieldsCannotBeAssigned() {
        rejects("""
                val mut Shared<Witness> owner = share! new Witness();
                owner.value = 42;
                """, "E_SHARED_MUTATION");
    }

    @Test void mutablePayloadAndBorrowedUniqueOwnerCannotFreeze() {
        rejects("""
                val MutableWitness original = new MutableWitness();
                val handle = share! original;
                """, "E_SHARE_ALIAS");
        rejects("""
                val Witness original = new Witness();
                val Witness view = borrow! original;
                val handle = share! original;
                stdio.stdout.write(view.value);
                """, "E_BORROW");
    }

    @Test void sharedHandleCannotBecomeMutable() {
        rejects("""
                val Shared<Witness> handle = share! new Witness();
                val loan = borrow! mut handle;
                stdio.stdout.write(loan.value);
                """, "E_SHARED_MUTATION");
    }
    @Test void mutableProjectionCannotProduceFrozenHandleLoan() {
        String publicFields = TYPES.replace("val Shared<Witness> witness;", "pub val Shared<Witness> witness;");
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> run(publicFields, """
                val Holder holder = new Holder(share! new Witness());
                val loan = borrow! mut holder.witness;
                stdio.stdout.write(loan.value);
                """));
        assertTrue(failure.getMessage().contains("E_SHARED_MUTATION"), failure::getMessage);
    }

}
