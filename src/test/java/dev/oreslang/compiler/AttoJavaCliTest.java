package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The lines by which {@code atto-deploy} compares two versions of a program. */
final class AttoJavaCliTest {
    private static final String PROGRAM = """
            define actor Log as
              receive(ActorMail<String> mail): void { stdio.println(mail.value); }
            end
            define actor Cart as
              state { let int total = 0; }
              init(ActorRef<Log> log): void using state.write {
                self.handle_state(critical-write |s| -> { set s.total <- 1; });
                log.send("new");
              }
              receive(ActorMail<int> mail): void using state.write {
                val int n = mail.value;
                self.handle_state(critical-write |s| -> { set s.total <- s.total + n; });
              }
            end
            define actor Shop as
              receive(ActorMail<bool> mail): void {
                val log = spawn Log();
                val cart = spawn Cart(log);
                if mail.value do cart.send(1); fi
              }
            end
            pub fnc main(): int {
              val shop = spawn Shop();
              shop.send(true);
              return 0;
            }
            """;

    @TempDir Path root;

    private List<String> lines(String program) throws Exception {
        Path file = Files.writeString(root.resolve("p" + System.nanoTime() + ".atto"), program);
        return AttoJavaCli.run(new String[] {"print-actor-code-v1", file.toString()}, Map.of()).lines().toList();
    }

    private static String code(List<String> lines, String start) {
        return lines.stream().filter(line -> line.startsWith(start + "\t")).findFirst().orElseThrow().substring(start.length() + 1);
    }

    @Test void itSaysWhoSendsWhatToWhom() throws Exception {
        List<String> lines = lines(PROGRAM);
        assertTrue(lines.stream().limit(4).allMatch(line -> line.matches("(main|actor\t(Shop|Cart|Log))\t[0-9a-f]{64}")), lines::toString);
        assertEquals(List.of("takes\tShop\tbool", "takes\tLog\tString", "takes\tCart\tint",
                "sends\t-\tShop\tbool", "starts\t-\tShop",
                "sends\tShop\tCart\tint", "starts\tShop\tCart", "starts\tShop\tLog",
                "sends\tCart\tLog\tString"), lines.subList(4, lines.size()));
    }

    @Test void onlyTheChangedPartGetsAnotherDigest() throws Exception {
        List<String> old = lines(PROGRAM);
        assertEquals(old, lines(PROGRAM));
        List<String> cart = lines(PROGRAM.replace("s.total + n", "s.total + n + 1"));
        assertNotEquals(code(old, "actor\tCart"), code(cart, "actor\tCart"));
        for (String same : List.of("main", "actor\tShop", "actor\tLog")) assertEquals(code(old, same), code(cart, same), same);
        List<String> main = lines(PROGRAM.replace("return 0;", "return 7;"));
        assertNotEquals(code(old, "main"), code(main, "main"));
        for (String same : List.of("actor\tShop", "actor\tCart", "actor\tLog")) assertEquals(code(old, same), code(main, same), same);
    }

    @Test void aClassOfTheFileCountsForTheActorsThatUseIt() throws Exception {
        String program = PROGRAM.replace("val int n = mail.value;", "val int n = new Price().total(mail.value);") + """
                define class Price as
                  pub let int base = 5;
                  pub total(int n): int { return self.base * n; }
                end
                """;
        List<String> old = lines(program);
        for (String changed : List.of(program.replace("base = 5", "base = 6"), program.replace("self.base * n", "self.base + n"))) {
            List<String> next = lines(changed);
            assertNotEquals(code(old, "actor\tCart"), code(next, "actor\tCart"));
            for (String same : List.of("main", "actor\tShop", "actor\tLog")) assertEquals(code(old, same), code(next, same), same);
        }
    }

    @Test void itRefusesWhatItDoesNotKnow() {
        assertThrows(IllegalArgumentException.class, () -> AttoJavaCli.run(new String[] {"build"}, Map.of()));
    }

    @Test void theRuntimeIsPrinted() throws Exception {
        assertEquals(dev.oreslang.runtime.deploy.AttoRuntimeCodeV1.sha256() + "\n", AttoJavaCli.run(new String[] {"print-runtime-code-v1"}, Map.of()));
    }
}
