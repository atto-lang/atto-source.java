package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AttoMQ's 2026-11-02 exact-run guest diagnostic was
 * "unknown class transport_contract.Request", after --check succeeded.
 * These are real linked .atto guest tests, not host source-shape assertions.
 * Leave the positive module-qualified regression red until the source runtime
 * implements its documented public class/namespace semantics.
 */
final class AttoImportedModuleClassGuestTest {
    @TempDir Path temp;

    private String run(Path entry) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(
                entry,
                IsolatePolicy.developer(),
                ExecutionProfile.serverJit(),
                Set.of(),
                Map.of(),
                out,
                err);
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void canonicalAttoPublicFileRootClassImportsAndRuns() throws Exception {
        Files.writeString(temp.resolve("request.atto"), """
                pub define class Request as
                  pub val int value;
                  pub constructor(int value) { self.value = value; }
                end
                """);
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, """
                import class Request from "./request.atto";
                pub fnc main(): void {
                  val Request request = new Request(7);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertEquals("7", run(entry));
    }

    @Test
    void canonicalAttoPublicClassInsideImportedModuleResolvesAtExecution() throws Exception {
        Files.writeString(temp.resolve("transport_contract.atto"), """
                define module transport_contract as
                  pub define class Request as
                    pub val int value;
                    pub constructor(int value) { self.value = value; }
                  end
                end
                """);
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, """
                import module transport_contract from "./transport_contract.atto";
                pub fnc main(): void {
                  val transport_contract.Request request = new transport_contract.Request(9);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertEquals("9", run(entry));

        // The import resolver must preserve a validated module alias in the
        // ownership/type metadata; neither the original module name nor a
        // local Request class is an acceptable implicit fallback.
        Path aliased = temp.resolve("aliased-main.atto");
        Files.writeString(aliased, """
                import module transport_contract as tc from "./transport_contract.atto";
                pub fnc main(): void {
                  val tc.Request request = new tc.Request(11);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertEquals("11", run(aliased));
    }

    @Test
    void qualifiedConstructorCannotBindToUnrelatedLocalHomonym() throws Exception {
        Files.writeString(temp.resolve("transport_contract.atto"), """
                define module transport_contract as
                  pub define class Request as
                    pub val int value;
                    pub constructor(int value) { self.value = value; }
                  end
                end
                """);
        Path entry = temp.resolve("homonym.atto");
        Files.writeString(entry, """
                import module transport_contract from "./transport_contract.atto";
                define class Request as
                  pub val int value;
                  constructor(int value) { self.value = 999; }
                end
                pub fnc main(): void {
                  val transport_contract.Request request = new transport_contract.Request(42);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertEquals("42", run(entry));
    }

    @Test
    void privateClassInImportedModuleIsNotConstructible() throws Exception {
        Files.writeString(temp.resolve("transport_contract.atto"), """
                define module transport_contract as
                  define class Hidden as
                    constructor() { return; }
                  end
                  pub define class Visible as
                    pub val int value;
                    pub constructor(int value) { self.value = value; }
                  end
                end
                """);
        Path publicClass = temp.resolve("visible.atto");
        Files.writeString(publicClass, """
                import module transport_contract from "./transport_contract.atto";
                pub fnc main(): void {
                  val transport_contract.Visible item = new transport_contract.Visible(5);
                  stdio.stdout.write(item.value);
                  return;
                }
                """);
        assertEquals("5", run(publicClass));

        Path entry = temp.resolve("private.atto");
        Files.writeString(entry, """
                import module transport_contract from "./transport_contract.atto";
                pub fnc main(): void {
                  val hidden = new transport_contract.Hidden();
                  return;
                }
                """);
        assertThrows(
                RuntimeException.class, () -> run(entry));

        // A public class does not imply public access to its private fields.
        // Keep this inside the existing negative JUnit case so the pinned
        // eight-test receipt contract continues to match its method roster.
        Files.writeString(temp.resolve("field_contract.atto"), """
                define module field_contract as
                  pub define class Request as
                    pub val int value;
                    val int secret;
                    pub constructor(int secret) {
                      self.value = secret;
                      self.secret = secret;
                    }
                  end
                end
                """);
        Path publicField = temp.resolve("public-field.atto");
        Files.writeString(publicField, """
                import module field_contract from "./field_contract.atto";
                pub fnc main(): void {
                  val field_contract.Request request = new field_contract.Request(7);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertEquals("7", run(publicField));

        Path privateField = temp.resolve("private-field.atto");
        Files.writeString(privateField, """
                import module field_contract from "./field_contract.atto";
                pub fnc main(): void {
                  val field_contract.Request request = new field_contract.Request(7);
                  stdio.stdout.write(request.secret);
                  return;
                }
                """);
        assertThrows(
                RuntimeException.class, () -> run(privateField));
    }

    @Test
    void unknownModuleAliasNeverResolvesLocalClass() throws Exception {
        Files.writeString(temp.resolve("transport_contract.atto"), """
                define module transport_contract as
                  pub define class Request as
                    pub val int value;
                    pub constructor(int value) { self.value = value; }
                  end
                end
                """);
        Path known = temp.resolve("known-owner.atto");
        Files.writeString(known, """
                import module transport_contract from "./transport_contract.atto";
                pub fnc main(): void {
                  val transport_contract.Request request = new transport_contract.Request(9);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertEquals("9", run(known));

        Path entry = temp.resolve("unknown-owner.atto");
        Files.writeString(entry, """
                import module transport_contract from "./transport_contract.atto";
                define class Request as
                  val int value;
                end
                pub fnc main(): void {
                  val request = new unrelated.Request(9);
                  return;
                }
                """);
        assertThrows(
                RuntimeException.class, () -> run(entry));

        // Aliasing a module must not also expose its unaliased namespace.
        Path leakedAlias = temp.resolve("leaked-alias.atto");
        Files.writeString(leakedAlias, """
                import module transport_contract as tc from "./transport_contract.atto";
                pub fnc main(): void {
                  val transport_contract.Request request = new transport_contract.Request(9);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertThrows(
                RuntimeException.class, () -> run(leakedAlias));

        // A correctly resolved source file does not authorize a different
        // module name. Prove that source is valid first to isolate the denial.
        Files.writeString(temp.resolve("sibling_contract.atto"), """
                define module sibling_contract as
                  pub define class Request as
                    pub val int value;
                    pub constructor(int value) { self.value = value; }
                  end
                end
                """);
        Path sibling = temp.resolve("sibling.atto");
        Files.writeString(sibling, """
                import module sibling_contract from "./sibling_contract.atto";
                pub fnc main(): void {
                  val sibling_contract.Request request = new sibling_contract.Request(13);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertEquals("13", run(sibling));
        Path wrongModule = temp.resolve("wrong-module.atto");
        Files.writeString(wrongModule, """
                import module transport_contract from "./sibling_contract.atto";
                pub fnc main(): void {
                  val transport_contract.Request request = new transport_contract.Request(13);
                  stdio.stdout.write(request.value);
                  return;
                }
                """);
        assertThrows(
                RuntimeException.class, () -> run(wrongModule));
    }

    @Test
    void importedReadParametersPreserveOwnerAndInvalidateStaleCalls() throws Exception {
        String provider = """
                define pub module cells as
                  pub define class Item as
                    pub let int value = 21;
                    pub static fnc inspect(Item item): int { return item.value; }
                  end
                end
                """;
        String consumer = """
                import module cells as api from "./cells.atto";
                pub routine main(): void {
                  val item = new api.Item();
                  val a = api.Item.inspect(item);
                  val b = api.Item.inspect(item);
                  stdio.stdout.write(a + b);
                  return;
                }
                """;
        Files.writeString(temp.resolve("cells.atto"), provider);
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, consumer);
        assertEquals("42", run(entry));

        var compiler = new IncrementalCompiler();
        var fixture = Map.of("cells.atto", provider, "main.atto", consumer);
        compiler.compile(fixture);
        // Changing the body alone must never upgrade the incoming read permission.
        String invalid = provider.replace("return item.value;", "val owned = take! item; return owned.value;");
        var invalidBody = assertThrows(IllegalArgumentException.class,
                () -> compiler.compile(Map.of("cells.atto", invalid, "main.atto", consumer)));
        assertTrue(invalidBody.getMessage().contains("E_BORROW"), invalidBody::getMessage);
        // Declaring consumption changes the exported ownership contract.
        String consuming = invalid.replace("inspect(Item item)", "inspect(rebind Item item)");
        var problem = assertThrows(IllegalArgumentException.class,
                () -> compiler.compile(Map.of("cells.atto", consuming, "main.atto", consumer)));
        assertTrue(problem.getMessage().contains("must give it up with take!"), problem::getMessage);
        compiler.compile(fixture);
    }

    @Test
    void importedArrayReaderAllowsRepeatUseButNeverReborrowsForAWriter() throws Exception {
        String provider = """
                define pub module records as
                  fnc head(Array<int> items): int { return items.get_copy(0).unwrap(); }
                  pub define class Reader as
                    pub first(Array<int> items): int { return head(borrow! items); }
                  end
                end
                """;
        String consumer = """
                import module records from "./records.atto";
                pub routine main(): void {
                  val r = new records.Reader();
                  val items = Array.of(21);
                  val a = r.first(items);
                  val b = r.first(items);
                  stdio.stdout.write(a + b);
                  return;
                }
                """;
        Files.writeString(temp.resolve("records.atto"), provider);
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, consumer);
        assertEquals("42", run(entry));
        String writer = provider.replace("head(Array", "head(mut Array");
        var problem = assertThrows(IllegalArgumentException.class,
                () -> new IncrementalCompiler().compile(
                        Map.of("records.atto", writer, "main.atto", consumer)));
        assertTrue(problem.getMessage().contains("E_BORROW"), problem::getMessage);
    }

    @Test
    void intrinsicStringChainsAndArrayReadsKeepTheirCopyProof() throws Exception {
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, """
                pub routine main(): void {
                  val digits = Array.of("0", "1");
                  let String line = "AB";
                  set line <- line.replace_literal("A", "4").replace_literal("B", "2");
                  set line <- line + digits.get(1);
                  stdio.stdout.write(line);
                  return;
                }
                """);
        assertEquals("421", run(entry));
    }
}
