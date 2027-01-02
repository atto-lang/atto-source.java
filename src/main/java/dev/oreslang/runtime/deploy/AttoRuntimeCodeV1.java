package dev.oreslang.runtime.deploy;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * A SHA-256 of class files: of a program, or of the Atto runtime that it has.
 * It covers their names and bytes, and not the JVM.
 */
public final class AttoRuntimeCodeV1 {
    private static final class Runtime { // read once, when the first endpoint opens
        static final String SHA256 = read();

        private static String read() {
            try { return ofRuntime(); }
            catch (IOException | RuntimeException unreadable) { return null; } // also: not a jar
        }
    }

    private AttoRuntimeCodeV1() { }

    /** The runtime of this process, or null where it has no class files, as in a native image. {@code inspect} shows it. */
    public static String sha256() { return Runtime.SHA256; }

    /** The runtime next to this class. */
    public static String ofRuntime() throws IOException { return of(AttoRuntimeCodeV1.class, "dev/oreslang/runtime/"); }

    /** The class files from the same folder or jar as {@code member} whose names start with {@code prefix}. */
    public static String of(Class<?> member, String prefix) throws IOException {
        var source = member.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) throw new IOException("no class files for " + member.getName());
        Path files;
        try { files = Path.of(source.getLocation().toURI()); }
        catch (URISyntaxException | RuntimeException unusable) { throw new IOException("cannot read the class files of " + member.getName(), unusable); }
        if (Files.isDirectory(files)) return digest(files, prefix);
        try (var jar = FileSystems.newFileSystem(files)) { return digest(jar.getPath("/"), prefix); }
    }

    private static String digest(Path root, String prefix) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        Map<String, Path> classes = new TreeMap<>();
        Path start = root.resolve(prefix);
        if (!Files.isDirectory(start)) throw new IOException("no folder " + start);
        try (var walk = Files.walk(start)) {
            for (Path file : walk.filter(file -> file.toString().endsWith(".class")).toList())
                classes.put(root.relativize(file).toString().replace(File.separatorChar, '/'), file);
        }
        for (var file : classes.entrySet()) {
            byte[] bytes = Files.readAllBytes(file.getValue());
            digest.update((file.getKey() + "\n" + bytes.length + "\n").getBytes(StandardCharsets.UTF_8));
            digest.update(bytes);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
