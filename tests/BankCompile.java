import dev.oreslang.compiler.DurableCounterSourceV1;
import java.nio.file.Files;
import java.nio.file.Path;

// Test driver for the restricted Counter frontend. Compile before starting TCP.
final class BankCompile {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        for (String field : new String[]{"count", "balance"}) {
            String invalid = Files.readString(dir.resolve(field + ".invalid.atto"));
            try {
                DurableCounterSourceV1.emitJava(invalid);
                throw new AssertionError("unsupported debit admitted");
            } catch (IllegalArgumentException expected) {
                if (!expected.getMessage().contains("E_DURABLE_COUNTER_ACTOR_ABI")) throw expected;
            }
            String source = Files.readString(dir.resolve(field + ".atto"));
            Path target = Files.createDirectory(dir.resolve(field));
            Files.writeString(target.resolve("AttoDurableCounterV1.java"),
                    DurableCounterSourceV1.emitJava(source));
        }
    }
}
