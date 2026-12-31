package dev.oreslang.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** {@code atto.lock} v1 (atto-spec language/package-dependencies-v1.md, section 4). Never fetches. */
record PackageLock(String root, boolean offline, String usesDigest, Map<String, Entry> packages) {
    static final String FILE_NAME = ".atto.lock";
    static final int MAX_PACKAGES = 512;
    private static final int MAX_BYTES = 256 * 1024;
    private static final int MAX_TREE_FILES = 4096;
    private static final long MAX_TREE_BYTES = 256L * 1024 * 1024;
    private static final Pattern FOLDER = Pattern.compile("[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*");
    private static final Pattern HEAD = Pattern.compile(
            "# \\.atto\\.lock v1: generated from \\.zpkg\\.lock; do not edit by hand\n\\[lock]\nversion = \"([^\"\\\\\n]*)\"\n"
                    + "root = \"([^\"\\\\\n]*)\"\noffline = \"(true|false)\"\n"
                    + "(?:uses = \"\\.zpkg\\.lock\"\nuses_sha256 = \"([0-9a-f]{64})\"\n)?");
    private static final Pattern PACKAGE = Pattern.compile(
            "\n\\[\\[package]]\nname = \"([^\"\\\\\n]*)\"\nversion = \"([^\"\\\\\n]*)\"\n"
                    + "source = \"([^\"\\\\\n]*)\"\ntree_sha256 = \"([0-9a-f]{64})\"\ndeps = \"([^\"\\\\\n]*)\"\n");

    /** {@code vendor} is null for a package that was never vendored. */
    record Entry(String name, String version, String vendor, String treeSha256, List<String> deps) {
        String id() { return name + "@" + version; }
    }

    static PackageLock read(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_BYTES) {
            throw bad("must be a regular file of at most 256 KiB");
        }
        PackageLock lock = parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
        Path managerLock = file.resolveSibling(".zpkg.lock");
        boolean present = Files.exists(managerLock, LinkOption.NOFOLLOW_LINKS);
        if (lock.usesDigest() == null) {
            if (present) throw bad("does not reference the existing .zpkg.lock");
        } else if (!Files.isRegularFile(managerLock, LinkOption.NOFOLLOW_LINKS)
                || Files.size(managerLock) > MAX_BYTES
                || !lock.usesDigest().equals(sha256(Files.readAllBytes(managerLock)))) {
            throw bad(".zpkg.lock is missing or its digest changed");
        }
        return lock;
    }

    /** Only the canonical rendering matches, so there is one byte sequence per lock. */
    static PackageLock parse(String text) {
        Matcher head = HEAD.matcher(text);
        if (!head.lookingAt()) throw bad("is not in canonical form; regenerate it");
        if (!head.group(1).equals("1")) throw bad("has unsupported version '" + head.group(1) + "'");
        requireId(head.group(2));
        LinkedHashMap<String, Entry> packages = new LinkedHashMap<>();
        Matcher next = PACKAGE.matcher(text);
        int at = head.end();
        String previous = "";
        while (at < text.length()) {
            next.region(at, text.length());
            if (!next.lookingAt()) throw bad("is not in canonical form; regenerate it");
            at = next.end();
            String name = next.group(1);
            requireId(name + "@" + next.group(2));
            if (name.compareTo(previous) <= 0) throw bad("lists '" + name + "' twice or out of order");
            previous = name;
            List<String> deps = next.group(5).isEmpty() ? List.of() : List.of(next.group(5).split(",", -1));
            for (int i = 0; i < deps.size(); i++) {
                requireId(deps.get(i));
                if (i > 0 && deps.get(i).compareTo(deps.get(i - 1)) <= 0) {
                    throw bad("lists the deps of '" + name + "' twice or out of order");
                }
            }
            packages.put(name, new Entry(name, next.group(2), vendor(name, next.group(3)), next.group(4), deps));
            if (packages.size() > MAX_PACKAGES) throw bad("lists more than " + MAX_PACKAGES + " packages");
        }
        return new PackageLock(head.group(2), head.group(3).equals("true"), head.group(4), packages);
    }

    private static String vendor(String name, String source) {
        if (source.startsWith("vendor:")) {
            String folder = source.substring("vendor:".length());
            if (!FOLDER.matcher(folder).matches()
                    || List.of(folder.split("/")).stream().anyMatch(part -> part.equals(".") || part.equals(".."))) {
                throw bad("has an invalid vendor folder for '" + name + "'");
            }
            return folder;
        }
        if (source.matches("registry:[a-z0-9@_.-]+")) return null;
        throw bad("has an unknown source for '" + name + "'");
    }

    private static void requireId(String id) {
        int at = id.lastIndexOf('@');
        if (at <= 0 || !PackageGraph.validName(id.substring(0, at))
                || !PackageGraph.validVersion(id.substring(at + 1))) {
            throw bad("has an invalid package identity '" + id + "'");
        }
    }

    static IllegalArgumentException bad(String why) {
        return new IllegalArgumentException("E_PACKAGE_LOCK: " + FILE_NAME + " " + why);
    }

    /** SHA-256 of every file below {@code folder}, by relative path. */
    static TreeMap<String, String> fileDigests(Path folder) throws IOException {
        TreeMap<String, String> digests = new TreeMap<>();
        long[] total = {0};
        walk(folder, "", digests, total);
        return digests;
    }

    private static void walk(Path folder, String prefix, TreeMap<String, String> digests, long[] total)
            throws IOException {
        List<Path> entries = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(folder)) { stream.forEach(entries::add); }
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            String path = prefix + name;
            if (!name.matches("[A-Za-z0-9_.-]+") || path.length() > 255) {
                throw digest("file name '" + path + "' cannot be locked");
            }
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                walk(entry, path + "/", digests, total);
            } else if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                total[0] += Files.size(entry);
                if (digests.size() >= MAX_TREE_FILES || total[0] > MAX_TREE_BYTES) {
                    throw digest("package is too large to verify");
                }
                digests.put(path, sha256(Files.readAllBytes(entry)));
            } else {
                throw digest("'" + path + "' is a symlink or special file");
            }
        }
    }

    static String treeDigest(TreeMap<String, String> files) {
        MessageDigest tree = newSha256();
        tree.update("atto-dependency-tree-v1\0".getBytes(StandardCharsets.US_ASCII));
        tree.update(littleEndian(files.size()));
        files.forEach((path, digest) -> {
            byte[] name = path.getBytes(StandardCharsets.US_ASCII);
            tree.update(littleEndian(name.length));
            tree.update(name);
            tree.update(HexFormat.of().parseHex(digest));
        });
        return HexFormat.of().formatHex(tree.digest());
    }

    static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(newSha256().digest(bytes));
    }

    static IllegalArgumentException digest(String why) {
        return new IllegalArgumentException("E_PACKAGE_DIGEST: " + why);
    }

    private static byte[] littleEndian(long value) {
        byte[] bytes = new byte[8];
        for (int i = 0; i < 8; i++) bytes[i] = (byte) (value >>> (8 * i));
        return bytes;
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }
}
