package dev.oreslang.launcher;

import dev.oreslang.compiler.SelectArmsGuestV1;
import dev.oreslang.compiler.SelectArmsV1;
import dev.oreslang.runtime.BoundedSourceReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/** Build-time only. The runnable jar contains just the directly compiled guest. */
public final class SelectArmsJarV1 {
    private SelectArmsJarV1() {}

    static final String USAGE = "--select-arms-v1 input.atto -o output.jar";
    private static final String ENTRY = "AttoGuest";

    /** Standalone JDK entry point, usable without the legacy polyglot launcher. */
    public static void main(String[] args) throws IOException {
        int status = run(args);
        if (status < 0) System.err.println("usage: " + USAGE);
        if (status != 0) System.exit(status < 0 ? 2 : status);
    }

    static int run(String[] args) throws IOException {
        if (args.length != 4 || !args[0].equals("--select-arms-v1") ||
                !args[1].endsWith(".atto") || !args[2].equals("-o") ||
                !args[3].endsWith(".jar")) return -1;
        Path input = Path.of(args[1]);
        if (!Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS)) return -1;
        try {
            build(input, Path.of(args[3]));
            return 0;
        } catch (SelectArmsV1.Rejection rejection) {
            System.err.println(rejection.getMessage());
            return 1;
        }
    }

    static void build(Path source, Path destination) throws IOException {
        String java = SelectArmsGuestV1.emitJava(BoundedSourceReader.readUtf8(source));
        byte[] guest = compile(java);
        var bytes = new ByteArrayOutputStream();
        try (var jar = new JarOutputStream(bytes)) {
            entry(jar, "META-INF/MANIFEST.MF", ("Manifest-Version: 1.0\r\nMain-Class: "
                    + ENTRY + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            entry(jar, ENTRY + ".class", guest);
        }
        // Only open the output after all checks, compilation and packaging succeed.
        Files.write(destination, bytes.toByteArray(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    private static void entry(JarOutputStream jar, String name, byte[] bytes) throws IOException {
        var entry = new JarEntry(name);
        entry.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
        jar.putNextEntry(entry);
        jar.write(bytes);
        jar.closeEntry();
    }

    private static byte[] compile(String source) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IOException("building a select jar requires a full JDK");
        var input = new SimpleJavaFileObject(URI.create("string:///" + ENTRY + ".java"),
                JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(boolean ignore) { return source; }
        };
        var bytes = new ByteArrayOutputStream();
        var diagnostics = new StringWriter();
        var manager = compiler.getStandardFileManager(null, Locale.ROOT, StandardCharsets.UTF_8);
        try (var files = new ForwardingJavaFileManager<>(manager) {
            @Override public JavaFileObject getJavaFileForOutput(Location location, String name,
                    JavaFileObject.Kind kind, FileObject sibling) throws IOException {
                if (!ENTRY.equals(name) || kind != JavaFileObject.Kind.CLASS || bytes.size() != 0)
                    throw new IOException("unexpected compiler output " + name);
                return new SimpleJavaFileObject(URI.create("memory:///" + ENTRY + ".class"), kind) {
                    @Override public OutputStream openOutputStream() { return bytes; }
                };
            }
        }) {
            var options = List.of("-proc:none", "-g:none", "-Xlint:all", "-Werror",
                    "--limit-modules", "java.base");
            if (!compiler.getTask(diagnostics, files, null, options, null, List.of(input)).call()
                    || bytes.size() == 0)
                throw new IOException("direct select compilation failed: " + diagnostics);
        }
        return bytes.toByteArray();
    }
}
