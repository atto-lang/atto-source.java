// Build fixtures in separate packages so all profiles fit in one javac invocation.
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public final class Rir2TestBuild {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        StringBuilder calls = new StringBuilder("public final class Profiles {\n"
                + "  public static void main(String[] args) {\n");
        for (int width : new int[]{8, 16, 32, 64}) {
            for (int count = 2; count <= 16; count++) {
                String name = "w" + width + "n" + count;
                Path dir = Files.createDirectory(root.resolve(name));
                int last = count - 1;
                String rows = String.format(Locale.ROOT, "RIR2 %02d %02d\na00%02d\ns%02d00\nx00%02d\nw%02d00\n",
                        width, count, last, last, last, last);
                String body = Rir2Emitter.emit(rows.getBytes(StandardCharsets.US_ASCII));
                Files.writeString(dir.resolve("Rir2.java"), "package " + name + ";\n" + body);
                calls.append("    Rir2Test.run(").append(width).append(", ").append(count)
                     .append(", ").append(name).append(".Rir2::forward, ").append(name)
                     .append(".Rir2::inverse);\n");
            }
        }
        Files.writeString(root.resolve("Profiles.java"), calls.append("  }\n}\n"));
        for (String bad : new String[]{"", "RIR2 08 02\n", "RIR2 08 02\na0001\n\0",
                "RIR2 08 02\na0001\r\n", "RIR2 08 02\nz0001\n", "RIR2 08 02\na0000\n",
                "RIR2 08 02\na0002\n", "RIR2 08 17\na0001\n", "RIR2 07 02\na0001\n",
                "RIR2 08 02\n" + "x0001\n".repeat(257)}) {
            try {
                Rir2Emitter.emit(bad.getBytes(StandardCharsets.US_ASCII));
                throw new AssertionError("accepted malformed source");
            } catch (IllegalArgumentException expected) { }
        }
        String max = "RIR2 64 16\n" + "w0015\n".repeat(256);
        Files.writeString(root.resolve("Rir2.java"), Rir2Emitter.emit(max.getBytes(StandardCharsets.US_ASCII)));
    }
}
