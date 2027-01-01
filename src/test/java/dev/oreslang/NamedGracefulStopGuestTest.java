package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class NamedGracefulStopGuestTest {
    @Test @Timeout(20)
    void stopBangDrainsAcceptedMessagesBeforeTeardownAndDone(@TempDir Path dir) throws Exception {
        var entry = dir.resolve("main.atto");
        Files.writeString(entry, """
                define serial actor Worker as
                  receive(ActorMail<int> mail): void {
                    stdio.stdout.write(mail.value);
                  }
                  tear_down(): void { stdio.stdout.write("closed"); }
                end
                pub async routine main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send(4);
                  worker.send(2);
                  stop! worker;
                  stop! worker;
                  await worker.get_done();
                  stdio.stdout.write("done");
                }
                """);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        assertEquals("42closeddone", out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }
}
