package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class BorrowedArrayIterationTest {
    @TempDir Path root;

    private Path source(String body) throws Exception {
        Files.writeString(root.resolve("width.atto"), """
                define pub module width as
                  pub fnc read(int value) -> int { return value; }
                end
                """);
        return Files.writeString(root.resolve("main.atto"), """
                import module width from "./width.atto";
                define class Row as pub let int value; end
                fnc consume(rebind Row row) -> int { return row.value; }
                fnc total(Array<Row> rows) -> int {
                  let int amount = 0;
                  for (const row of rows) { %s }
                  return amount;
                }
                pub fnc main() -> int {
                  val rows = new Array<Row>();
                  rows.add(new Row(19));
                  rows.add(new Row(23));
                  return total(borrow! rows);
                }
                """.formatted(body));
    }

    @Test void readScalarFromElementAndLinkedScalarFunction() throws Exception {
        Path entry = source("set amount <- amount + width.read(row.value);");
        LinkedProgramRunner.validate(entry, Map.of());
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(),
                Set.of(), Map.of(), new ByteArrayOutputStream(), new ByteArrayOutputStream()).exitStatus());
    }

    @Test void noWriteOrTransferFromBorrowedElement() throws Exception {
        for (String body : new String[]{"set row.value <- 4;", "return consume(take! row);"}) {
            Path entry = source(body);
            Exception failure = assertThrows(Exception.class, () -> LinkedProgramRunner.validate(entry, Map.of()));
            assertTrue(failure.toString().matches("(?s).*(E_MUTABILITY|E_BORROW|E_MOVE|E_LIFETIME|read.only|borrowed).*"),
                    failure::toString);
        }
    }
}
