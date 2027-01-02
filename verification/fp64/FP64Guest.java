import dev.oreslang.fp64.BoundedFP64;
import java.nio.file.*;
import java.net.URLClassLoader;
import java.lang.reflect.InvocationTargetException;
import javax.tools.ToolProvider;

public final class FP64Guest {
    private static void guards() {
        String pre = "pub fnc main(): int { val Array<float> b = [0.5]; ";
        String post = " return 42; }";
        String code = BoundedFP64.compile(pre + "if b[0] eq 0.5 do return 7; fi" + post);
        for (String guard : new String[]{"do if b[0] eq 0.5 then return 7; fi",
                "if b[0] eq 0.5 { return 7; }", "if b[0] eq 0.5 then return 7; fi"}) {
            if (!code.equals(BoundedFP64.compile(pre + guard + post))) throw new AssertionError(guard);
        }
        for (String bad : new String[]{"do if b[0] eq 0.5 do return 7; fi",
                "if b[0] eq 0.5 { return 7; fi", "if b[0] eq 0.5 { return 7; } fi"}) {
            try {
                BoundedFP64.compile(pre + bad + post);
                throw new AssertionError(bad);
            } catch (IllegalArgumentException expected) {
                if (!expected.getMessage().startsWith("E_LAYOUT_SYNTAX ")) throw expected;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        guards();
        Path root = Path.of(args[0]);
        int count = 0, rejected = 0, probes = 0, calls = 0;
        for (String line : Files.readAllLines(root.resolve("cases.tsv"))) {
            String[] parts = line.split("\\t");
            Path input = root.resolve(parts[0]);
            String expected = parts[1];
            String code;
            try {
                code = BoundedFP64.compile(Files.readString(input));
            } catch (IllegalArgumentException ex) {
                if (!expected.startsWith("E_") || !ex.getMessage().startsWith(expected + " ")) {
                    System.err.println(input);
                    throw ex;
                }
                rejected++;
                continue;
            }
            if (expected.startsWith("E_")) throw new AssertionError("accepted " + input);
            Path dir = Files.createTempDirectory(root, "bytecode");
            Path file = Files.writeString(dir.resolve("Guest.java"),code);
            if (ToolProvider.getSystemJavaCompiler().run(null,null,null,"-proc:none",file.toString()) != 0)
                throw new AssertionError(input);
            try (var loader = new URLClassLoader(new java.net.URL[]{dir.toUri().toURL()},null)) {
                var cls = loader.loadClass("Guest");
                if (expected.equals("probe")) {
                    probes++;
                    var run = cls.getMethod("run",long.class);
                    for (int j=2;j<parts.length;j++) {
                        String[] pair=parts[j].split(":");
                        calls++;
                        long i=Long.parseLong(pair[0]);
                        try {
                            Object value=run.invoke(null,i);
                            if (!value.toString().equals(pair[1])) throw new AssertionError(line);
                        } catch (InvocationTargetException e) {
                            if (!pair[1].equals("bounds") || !(e.getCause() instanceof IndexOutOfBoundsException)
                                || !"E_LAYOUT_BOUNDS".equals(e.getCause().getMessage())) throw e;
                        }
                    }
                } else {
                    Object value=cls.getMethod("run").invoke(null);
                    if (!value.toString().equals(expected)) throw new AssertionError(input+" got "+value);
                }
            }
            count++;
        }
        if (count!=Integer.parseInt(args[1]) || rejected!=Integer.parseInt(args[2])) throw new AssertionError(count+"/"+rejected);
        if (probes != 18 || calls != 981) throw new AssertionError(probes+"/"+calls);
        System.out.println("FP64_JVM_PASS compiled="+count+" rejections="+rejected+" probes="+probes+" calls="+calls);
    }
}
