package dev.oreslang.runtime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * One directly compiled actor in one file, which a running program can load to
 * upgrade its actors (atto-spec 27 §3.0). The file holds class files compiled
 * ahead of time; it never holds source or an AST.
 *
 * <p>{@link #load} accepts only the bytes whose SHA-256 the operator names. The
 * digest proves which image it is, not that it is safe: an image is trusted
 * code and runs with the authority of the program. Tenant code must not be
 * loaded this way.</p>
 */
public final class ActorImageV1 {
    private static final byte[] MAGIC = "ATTOIMG1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final int MAX_BYTES = 16 << 20;
    private static final int MAX_CLASSES = 4096;
    /** Compiled guest classes only, so an image cannot stand in for a runtime class. */
    private static final String GUEST = "dev.oreslang.generated.";

    /** A loaded actor. Pass {@code code} to an actor or worker-pool upgrade. */
    public record Loaded(String sha256, String actorType, ActorRuntime.ActorCodeExecutor code) { }

    private ActorImageV1() { }

    /** Pack every class file under {@code classes} into the new file {@code output}. Returns its SHA-256. */
    public static String write(Path classes, String binaryName, String actorType, Path output) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        try (var walk = Files.walk(classes)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                String name = classes.relativize(file).toString().replace(java.io.File.separatorChar, '.');
                if (!name.endsWith(".class")) continue;
                files.put(name.substring(0, name.length() - ".class".length()), Files.readAllBytes(file));
            }
        }
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.write(MAGIC);
        out.writeUTF(actorType);
        out.writeUTF(binaryName);
        out.writeInt(files.size());
        for (var file : files.entrySet()) {
            out.writeUTF(file.getKey());
            out.writeInt(file.getValue().length);
            out.write(file.getValue());
        }
        byte[] image = bytes.toByteArray();
        if (image.length > MAX_BYTES) throw refused("larger than " + MAX_BYTES + " bytes");
        parse(image);
        Files.write(output, image, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        return sha256(image);
    }

    /**
     * Load the image, or refuse it before any actor changes. Its classes are
     * collected once no actor, pool or caller refers to the code any more.
     */
    public static Loaded load(Path file, String expectedSha256, SharedCodeImageStore store, NativeHttp http)
            throws IOException {
        return load(file, expectedSha256, store, NativeHttp.class, http);
    }

    /** The same for an ordinary actor, whose code is a {@link CompiledActorCode}. */
    static Loaded load(Path file, String expectedSha256, SharedCodeImageStore store, CompiledActorGuest host)
            throws IOException {
        return load(file, expectedSha256, store, CompiledActorGuest.class, host);
    }

    private static <H> Loaded load(Path file, String expectedSha256, SharedCodeImageStore store, Class<H> hostType, H host)
            throws IOException {
        byte[] bytes;
        try (var in = Files.newInputStream(file)) {
            bytes = in.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw refused("larger than " + MAX_BYTES + " bytes");
        // Everything below uses these bytes, so the file may change without effect.
        String actual = sha256(bytes);
        if (!actual.equals(expectedSha256)) throw refused("SHA-256 is " + actual + ", expected " + expectedSha256);
        Image image = parse(bytes);
        var loader = new Loader(image.classes());
        try {
            for (var unit : image.classes().entrySet()) checkLinks(unit.getKey(), unit.getValue(), loader);
            // Initialization also verifies the bytecode, which must not wait for the first message.
            for (String name : image.classes().keySet()) Class.forName(name, true, loader);
            var code = (ActorRuntime.ActorCodeExecutor) loader.loadClass(image.binaryName())
                    .getMethod("install", SharedCodeImageStore.class, hostType).invoke(null, store, host);
            code.upgradeIdentity(image.actorType());
            return new Loaded(actual, image.actorType(), code);
        } catch (NoSuchMethodException otherKind) {
            throw refused(hostType == NativeHttp.class ? "this actor does not handle HTTP requests" : "this actor handles HTTP requests");
        } catch (InvocationTargetException failure) {
            throw refused("cannot be installed: " + failure.getCause());
        } catch (ReflectiveOperationException | LinkageError | ClassCastException | SecurityException failure) {
            throw refused("does not fit this program: " + failure);
        }
    }

    private record Image(String actorType, String binaryName, Map<String, byte[]> classes) { }

    private static Image parse(byte[] bytes) {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (!java.util.Arrays.equals(in.readNBytes(MAGIC.length), MAGIC)) throw refused("not an actor image");
            String actorType = in.readUTF(), binaryName = in.readUTF();
            int count = in.readInt();
            if (count < 1 || count > MAX_CLASSES) throw refused("class count " + count);
            Map<String, byte[]> classes = new TreeMap<>();
            for (int i = 0; i < count; i++) {
                String name = in.readUTF();
                int size = in.readInt();
                if (!name.startsWith(GUEST)) throw refused("class " + name + " is outside " + GUEST + "*");
                if (size < 0 || size > in.available()) throw refused("truncated class " + name);
                if (classes.put(name, in.readNBytes(size)) != null) throw refused("duplicate class " + name);
            }
            if (in.available() != 0) throw refused("trailing bytes");
            if (!classes.containsKey(binaryName)) throw refused("missing class " + binaryName);
            return new Image(actorType, binaryName, classes);
        } catch (IOException truncated) {
            throw refused("truncated");
        }
    }

    /**
     * Refuse an image compiled against another runtime. The JVM would find a
     * missing method only when the actor first calls it.
     */
    private static void checkLinks(String name, byte[] classFile, Loader loader)
            throws IOException, ReflectiveOperationException {
        var in = new DataInputStream(new ByteArrayInputStream(classFile));
        in.skipNBytes(8);
        int size = in.readUnsignedShort();
        String[] text = new String[size];
        int[] first = new int[size], second = new int[size], tag = new int[size];
        for (int i = 1; i < size; i++) {
            tag[i] = in.readUnsignedByte();
            switch (tag[i]) {
                case 1 -> text[i] = in.readUTF();
                case 7, 8, 16, 19, 20 -> first[i] = in.readUnsignedShort();
                case 9, 10, 11, 12, 17, 18 -> {
                    first[i] = in.readUnsignedShort();
                    second[i] = in.readUnsignedShort();
                }
                case 3, 4 -> in.skipNBytes(4);
                case 5, 6 -> { in.skipNBytes(8); i++; }
                case 15 -> in.skipNBytes(3);
                default -> throw refused("unreadable class " + name);
            }
        }
        for (int i = 1; i < size; i++) {
            if (tag[i] < 9 || tag[i] > 11) continue;
            String owner = text[first[first[i]]].replace('/', '.');
            // The JDK's own classes and arrays are the platform's to check.
            if (!owner.startsWith("dev.")) continue;
            if (owner.startsWith(GUEST) && !loader.classes.containsKey(owner))
                throw refused("missing class " + owner);
            Class<?> type = Class.forName(owner, false, loader);
            String member = text[first[second[i]]], descriptor = text[second[second[i]]];
            boolean found = tag[i] == 9 ? hasField(type, member, descriptor, loader)
                    : hasMethod(type, member, MethodType.fromMethodDescriptorString(descriptor, loader));
            if (!found) throw refused("this program has no " + owner + "." + member + descriptor);
        }
    }

    private static boolean hasField(Class<?> type, String name, String descriptor, Loader loader) {
        Class<?> expected = MethodType.fromMethodDescriptorString("()" + descriptor, loader).returnType();
        for (Class<?> at = type; at != null; at = at.getSuperclass()) {
            for (var field : at.getDeclaredFields())
                if (field.getName().equals(name) && field.getType() == expected) return true;
        }
        return false;
    }

    private static boolean hasMethod(Class<?> type, String name, MethodType signature) {
        if (name.equals("<init>")) {
            for (Constructor<?> constructor : type.getDeclaredConstructors())
                if (sameParameters(constructor, signature)) return true;
            return false;
        }
        for (Class<?> at = type; at != null; at = at.getSuperclass()) {
            for (Method method : at.getDeclaredMethods())
                if (matches(method, name, signature)) return true;
        }
        for (Method method : type.getMethods())
            if (matches(method, name, signature)) return true;
        // An interface also answers to Object's methods.
        return type.isInterface() && hasMethod(Object.class, name, signature);
    }

    private static boolean matches(Method method, String name, MethodType signature) {
        return method.getName().equals(name) && method.getReturnType() == signature.returnType()
                && sameParameters(method, signature);
    }

    private static boolean sameParameters(Executable member, MethodType signature) {
        return java.util.Arrays.equals(member.getParameterTypes(), signature.parameterArray());
    }

    /** Resolves the image's own classes itself, so two versions of one helper class can be live at once. */
    private static final class Loader extends ClassLoader {
        private final Map<String, byte[]> classes;

        Loader(Map<String, byte[]> classes) {
            super("atto-actor-image", ActorImageV1.class.getClassLoader());
            this.classes = classes;
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            byte[] bytes = classes.get(name);
            if (bytes == null) return super.loadClass(name, resolve);
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
            }
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static IllegalArgumentException refused(String detail) {
        return new IllegalArgumentException("ATTO_ACTOR_IMAGE: " + detail);
    }
}
