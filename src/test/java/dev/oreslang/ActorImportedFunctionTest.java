package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** An actor calls an imported function by its plain name, as other code does; {@code imports::} stays possible. */
@Timeout(60)
final class ActorImportedFunctionTest {
    private static final String LIBRARY = """
            pub define class Parcel as
              pub let int weight;
              pub constructor(int weight) { self.weight = weight; }
            end
            fnc same(int a): int { return a; }
            pub fnc twice(int a): int { return same(a) * 2; }
            pub fnc own(int a): int { return 1000; }
            pub fnc local(int a): int { return 2000; }
            pub fnc handle_state(int a): int { return 3000; }
            pub fnc fails(int a): int { panic new Error("no"); }
            pub susp fnc later(int a): int { await sleep(1ms); return a + 7; }
            pub fnc weigh(rebind Parcel p): int { return p.weight; }
            pub fnc look(Parcel p): int { return p.weight; }
            """;

    @TempDir Path folder;

    private String run(String kind, String imported, String receive, String body) throws Exception {
        Files.writeString(folder.resolve("lib.atto"), LIBRARY);
        Path main = Files.writeString(folder.resolve("main.atto"), """
                import class Parcel from "./lib.atto";
                import fnc %s from "./lib.atto";
                fnc local(int a): int { return a + 30; }
                define %s actor A as
                  own(int a): int { return a + 1; }
                  %s(ActorMail<Parcel> mail): void { %s }
                end
                pub susp fnc main(): int {
                  val a = await spawn A();
                  a.send(new Parcel(4));
                  stop! a;
                  await a.get_done();
                  stdio.println("end");
                  return 0;
                }
                """.formatted(imported, kind, receive, body));
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.runWithExitStatus(main, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                out, new ByteArrayOutputStream());
        return String.join(" ", out.toString(StandardCharsets.UTF_8).lines().toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ''       | twice          | receive      | twice(mail.value.weight)          | 8 end
            serial   | twice          | receive      | twice(mail.value.weight)          | 8 end
            isolated | twice          | receive      | twice(mail.value.weight)          | 8 end
            ''       | twice          | receive      | imports::twice(mail.value.weight) | 8 end
            ''       | twice as dbl   | receive      | dbl(mail.value.weight)            | 8 end
            ''       | later          | susp receive | await later(mail.value.weight)    | 11 end
            ''       | own            | receive      | own(mail.value.weight)            | 5 end
            ''       | local          | receive      | local(mail.value.weight)          | 34 end
            ''       | weigh          | receive      | weigh(take! mail.value)           | 4 end
            ''       | look           | receive      | look(mail.value)                  | 4 end
            ''       | fails          | receive      | fails(mail.value.weight)          | end
            """)
    void calls(String kind, String imported, String receive, String call, String said) throws Exception {
        assertEquals(said, run(kind, imported, receive, "stdio.println(to_string(" + call + "));"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ''        | twice        | val int n = twice(1, 2);                                           | no matching arity
            ''        | later        | val int n = later(1);                                              | requires an async or suspends caller
            ''        | handle_state | val int n = handle_state(1);                                       | use imports::handle_state
            ''        | weigh        | val a = weigh(take! mail.value); val b = weigh(take! mail.value);  | E_MOVED
            ''        | weigh        | val a = weigh(take! mail.value); val b = mail.value.weight;        | E_MOVED
            """)
    void refuses(String kind, String imported, String body, String reason) {
        String said = assertThrows(Throwable.class, () -> run(kind, imported, "receive", body)).toString();
        assertTrue(said.contains(reason), said);
    }

    /** Nothing says what an imported function does, so an untrusted actor may not call it. */
    @ParameterizedTest
    @CsvSource({"twice(mail.value)", "1 + twice(2)"})
    void anUntrustedActorCannot(String call) throws Exception {
        Files.writeString(folder.resolve("lib.atto"), LIBRARY);
        Path main = Files.writeString(folder.resolve("main.atto"), """
                import fnc twice from "./lib.atto";
                define untrusted actor A as
                  receive(ActorMail<int> mail): void { val int n = %s; }
                end
                pub susp fnc main(): int { return 0; }
                """.formatted(call));
        String said = assertThrows(Throwable.class, () -> LinkedProgramRunner.runWithExitStatus(main,
                IsolatePolicy.developer(), ExecutionProfile.serverJit(), new ByteArrayOutputStream(),
                new ByteArrayOutputStream())).toString();
        assertTrue(said.contains("imported code without explicit effect metadata: twice"), said);
    }
}
