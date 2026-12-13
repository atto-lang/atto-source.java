package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/** Real guest target; never substitute host-only enum tests for execution. */
@Timeout(20)
final class NominalEnumActorGuestTest {
    private static final String PROGRAM = """
                define enum Work as
                    Ready = 1
                    Run: int = 2
                end

                define actor Worker receives Work as
                    receive(ActorMail<Work> mail): void {
                        match mail.value over
                            on Work.Ready -> { self.send(0); }
                            on Work.Run(number) -> { self.send(number); }
                        end
                        self.end();
                        return;
                    }
                end

                define isoactor IsolatedWorker receives Work as
                    receive(ActorMail<Work> mail): void {
                        match mail.value over
                            on Work.Ready -> { self.send(0); }
                            on Work.Run(number) -> { self.send(number); }
                        end
                        self.end();
                        return;
                    }
                end

                pub async routine main(): void {
                    val shared = spawn Worker();
                    val isolated = spawn IsolatedWorker();
                    await shared.get_ready();
                    await isolated.get_ready();
                    shared.send(Work.Run(41));
                    isolated.send(Work.Ready());
                    val first = (await shared.outputs.next()).value.unwrap();
                    val second = (await isolated.outputs.next()).value.unwrap();
                    await shared.get_done();
                    await isolated.get_done();
                    stdio.stdout.write(first.value);
                    stdio.stdout.write("|");
                    stdio.stdout.write(second.value);
                    return;
                }
                """;
    @Test void scalarEnumMessagesReachPrivateAndSharedActorHandlers() throws Exception {
        run(PROGRAM, "41|0");
    }

    @Test void bothActorDomainsExecuteBothVariantsAndSignedBoundaries() throws Exception {
        for (long value : new long[]{0L, -1L, 42L, Long.MAX_VALUE}) {
            String source = PROGRAM.replace("shared.send(Work.Run(41));", "shared.send(Work.Ready());")
                    .replace("isolated.send(Work.Ready());", "isolated.send(Work.Run(" + value + "));");
            run(source, "0|" + value);
        }
        run(PROGRAM.replace("Work.Run(41)", "Work.Run(-42)"), "-42|0");
    }

    @Test void incompatibleNominalContractsRejectBeforeExecution() {
        for (String source : new String[]{
                PROGRAM.replace("ActorMail<Work> mail", "ActorMail<int> mail"),
                PROGRAM.replace("Work.Run(41)", "Work.Run(true)"),
                PROGRAM.replace("shared.send(Work.Run(41));", "shared.send(41);")}) {
            assertThrows(RuntimeException.class, () -> TypeChecker.check(Parser.parse(source)), source);
        }
    }

    private static void run(String program, String expected) throws Exception {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(program)));
        var output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "nominal-enum-mail.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral());
        }
        assertEquals(expected, output.toString(StandardCharsets.UTF_8));
    }
}
