package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class RecordArgumentOwnershipGuestTest {
    @TempDir Path root;
    private static final String SERVICE = """
            define pub module service as
              pub define class Part as
                pub val int code;
              end
              pub fnc combine(Part a, rebind Part b, Part c) -> int {
                return a.code + b.code + c.code;
              }
            end
            """;
    private static final String CALL = "service.combine(borrow! record.a, take! record.b, borrow! record.c)";
    private static final String SOURCE = """
            import module service from "./service.atto";
            define class Triple as
              pub val service.Part a;
              pub val service.Part b;
              pub val service.Part c;
            end
            fnc consume(rebind Triple record) -> int {
              val result = %s;
              return result;
            }
            pub fnc main() -> int {
              val item = new Triple(new service.Part(11), new service.Part(12), new service.Part(19));
              return consume(take! item);
            }
            """.formatted(CALL);

    @Test void qualifiedConsumingFormalPreservesTheOwnershipOfEachArgument() throws Exception {
        Files.writeString(root.resolve("service.atto"), SERVICE);
        for (String program : new String[] { SOURCE, SOURCE.replace("borrow! ", "") }) {
            Path entry = Files.writeString(root.resolve("main.atto"), program);
            LinkedProgramRunner.validate(entry, Map.of());
            var errors = new ByteArrayOutputStream();
            assertEquals(42, LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                    ExecutionProfile.serverJit(), new ByteArrayOutputStream(), errors).exitStatus(), errors.toString());
        }
    }

    @Test void noOverlapProjectionEscapeOrLaterRead() throws Exception {
        Files.writeString(root.resolve("service.atto"), SERVICE);
        for (String source : new String[] {
                SOURCE.replace("take! record.b", "take! record.a"),
                SOURCE.replace("borrow! record.c", "borrow! record.b"),
                SOURCE.replace("return result;", "return record.b.code;"),
                SOURCE.replace("return result;", "return " + CALL + ";"),
                SOURCE.replace("take! Triple", "borrow! Triple").replace("consume(take! item)", "consume(item)"),
                SOURCE.replace("val result =", "val loan = borrow! record; val result =")
                        .replace("return result;", "return loan.c.code;") }) {
            Path entry = Files.writeString(root.resolve("main.atto"), source);
            var failure = assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry, Map.of()), source);
            assertTrue(failure.getMessage().contains("ownership error"), failure::getMessage);
        }
    }
}
