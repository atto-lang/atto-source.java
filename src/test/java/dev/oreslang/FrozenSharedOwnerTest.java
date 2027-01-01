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


    // A Shared<T> parameter without an ownership word is a read loan (atto-spec
    // language/checked-handle-call-loans-v1.md), the same as borrow! Shared<T>.
    private static final String READERS = TYPES + """
            fnc read(Shared<Witness> owner): int { return owner.value; }
            fnc twice(Shared<Witness> owner): int { return read(owner) + read(borrow! owner); }
            fnc same(Shared<Witness> left, Shared<Witness> right): bool { return left is right; }
            fnc retain(Shared<Witness> owner): Shared<Witness> { return share! owner; }
            fnc store(rebind Shared<Witness> owner): Holder { return new Holder(take! owner); }
            define class Token as
              val Shared<Witness> witness;
              pub matches_owner(Shared<Witness> expected): bool { return self.witness is expected; }
              pub matches_token(Token other): bool { return other.matches_owner(self.witness); }
            end
            """;

    @Test void plainParameterReadsAndTheCallerKeepsTheOwner() throws Exception {
        assertEquals("84 42 true", run(READERS, """
                val Shared<Witness> owner = share! new Witness();
                stdio.stdout.write(twice(owner));
                stdio.stdout.write(" ");
                stdio.stdout.write(read(borrow! owner));
                stdio.stdout.write(" ");
                stdio.stdout.write(same(owner, owner));
                """));
    }

    @Test void plainParameterAcceptsAFieldOfTheReceiver() throws Exception {
        assertEquals("true true false", run(READERS, """
                val Shared<Witness> owner = share! new Witness();
                val Token first = new Token(share! owner);
                val Token second = new Token(share! owner);
                val Token other = new Token(share! new Witness());
                stdio.stdout.write(first.matches_owner(owner));
                stdio.stdout.write(" ");
                stdio.stdout.write(first.matches_token(second));
                stdio.stdout.write(" ");
                stdio.stdout.write(first.matches_token(other));
                """));
    }

    private void rejectsProgram(String types, String body, String diagnostic) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> run(types, body));
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test void plainParameterCannotLeaveOrReadAMovedOwner() {
        rejectsProgram(READERS, """
                val Shared<Witness> owner = share! new Witness();
                val Holder holder = store(take! owner);
                stdio.stdout.write(read(owner));
                """, "E_MOVED");
        rejectsProgram(READERS + "fnc write(Shared<Witness> owner): void { owner.value = 1; return; }\n", """
                val Shared<Witness> owner = share! new Witness();
                write(owner);
                """, "E_SHARED_MUTATION");
    }

    @Test void parameterThatKeepsTheValueStillTakesTheOwner() {
        // Each body keeps its argument, so a call by name moves it as before.
        for (String keep : new String[] {
                "fnc keep(Shared<Witness> owner): Holder { return new Holder(owner); }\n",
                "fnc keep(Shared<Witness> owner): Holder { return store(take! owner); }\n",
                "fnc last(Shared<Witness> owner): Holder { return new Holder(owner); }\n"
                        + "fnc keep(Shared<Witness> owner): Holder { return last(owner); }\n"}) {
            rejectsProgram(READERS + keep, """
                    val Shared<Witness> owner = share! new Witness();
                    val Holder holder = keep(owner);
                    stdio.stdout.write(owner.value);
                    """, "E_MOVED");
        }
    }

    @Test void closureKeepsTheParameterItCaptures() throws Exception {
        assertEquals("42", run(READERS + "fnc later(Shared<Witness> owner): (fnc() => int) { return || -> owner.value; }\n", """
                val Shared<Witness> owner = share! new Witness();
                let read = later(share! owner);
                stdio.stdout.write(read());
                """));
    }
}
