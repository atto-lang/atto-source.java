package dev.oreslang.compiler;

import dev.oreslang.parser.ClosedStructLowering;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.jar.*;
import javax.tools.*;

/**
 * Direct JVM target for a closed, scalar-replaceable struct entry.
 * Build on a JDK. The emitted guest needs java.base alone.
 */
public final class StructAotCli {
    private StructAotCli() {}

    private static String source(ClosedStructLowering.Plan plan) {
        var out = new StringBuilder("""
            public final class AttoGuest {
              public static long run() {
            """);
        for (int i = 0; i < plan.steps().size(); i++) {
            var s = plan.steps().get(i);
            out.append("    long v").append(i).append(" = ");
            if (s.op().equals("literal")) out.append(s.literal()).append("L");
            else {
                // Do not let javac fold checked operations into wrapping constants.
                String op = switch (s.op()) {
                    case "+" -> "addExact";
                    case "-" -> "subtractExact";
                    case "*" -> "multiplyExact";
                    default -> throw new IllegalStateException("unknown scalar operation");
                };
                out.append("Math.").append(op).append("(v").append(s.left())
                        .append(", v").append(s.right()).append(")");
            }
            out.append(";\n");
        }
        out.append("    return v").append(plan.result()).append(";\n");
        return out.append("""
              }
              public static void main(String[] args) { System.out.println(run()); }
            }
            """).toString();
    }

    public static byte[] compile(String atto) throws IOException {
        String source = source(ClosedStructLowering.compile(atto));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IOException("a JDK is required to produce JVM bytecode");
        JavaFileObject input = new SimpleJavaFileObject(
                URI.create("string:///AttoGuest.java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignore) { return source; }
        };
        var bytecode = new ByteArrayOutputStream();
        try (var files = new ForwardingJavaFileManager<>(
                compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            @Override public JavaFileObject getJavaFileForOutput(Location location, String name,
                    JavaFileObject.Kind kind, FileObject sibling) throws IOException {
                if (!name.equals("AttoGuest") || kind != JavaFileObject.Kind.CLASS)
                    throw new IOException("unexpected generated class");
                return new SimpleJavaFileObject(URI.create("mem:///AttoGuest.class"), kind) {
                    @Override public OutputStream openOutputStream() { return bytecode; }
                };
            }
        }) {
            var options = List.of("-proc:none", "-g:none", "--limit-modules", "java.base");
            if (!compiler.getTask(null, files, null, options, null, List.of(input)).call()
                    || bytecode.size() == 0) throw new IOException("JVM class generation failed");
        }
        var result = new ByteArrayOutputStream();
        try (var jar = new JarOutputStream(result)) {
            entry(jar, "META-INF/MANIFEST.MF", ("Manifest-Version: 1.0\r\n"
                    + "Main-Class: AttoGuest\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            entry(jar, "AttoGuest.class", bytecode.toByteArray());
        }
        return result.toByteArray();
    }

    private static void entry(JarOutputStream jar, String name, byte[] data) throws IOException {
        var entry = new JarEntry(name);
        entry.setTimeLocal(java.time.LocalDateTime.of(2000, 1, 1, 0, 0));
        jar.putNextEntry(entry);
        jar.write(data);
        jar.closeEntry();
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 2) throw new IllegalArgumentException("StructAotCli INPUT.atto OUTPUT.jar");
        Path input = Path.of(args[0]);
        Path output = Path.of(args[1]).toAbsolutePath();
        byte[] bytes;
        try {
            bytes = compile(Files.readString(input));
        } catch (IllegalArgumentException invalid) {
            System.err.println(invalid.getMessage());
            System.exit(1);
            return;
        }
        // Publish only a complete artifact, never overwrite a prior file or link.
        Path tmp = Files.createTempFile(output.getParent(), ".struct-", ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.createLink(output, tmp);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
