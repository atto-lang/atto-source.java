package dev.oreslang.config;

import org.tomlj.Toml;
import org.tomlj.TomlArray;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Shared folder ownership. Dependency edges never give access to a sibling's private files. */
record PackageFolder(Path directory, List<String> files, Map<Path, String> roots, String fallback) {
    static PackageFolder read(Path folder) throws IOException {
        List<String> files = new ArrayList<>();
        if (present(folder, OresProjectConfig.ATTO_MANIFEST_NAME)) files.add(OresProjectConfig.ATTO_MANIFEST_NAME);
        for (String file : OresProjectConfig.PROGRAM_MANIFEST_NAMES) {
            if (present(folder, file)) files.add(file);
        }
        if (files.size() < 2) return null;
        if (files.containsAll(OresProjectConfig.APP_MANIFEST_NAMES)) {
            throw new IllegalArgumentException("E_FOLDER_KIND: .atto.toml and .atto.app.toml describe the same kind");
        }
        if (present(folder, OresProjectConfig.MANIFEST_NAME)) {
            throw new IllegalArgumentException("E_FOLDER_KIND: ambiguous " + OresProjectConfig.MANIFEST_NAME);
        }
        var inputs = new TreeMap<String, org.tomlj.TomlParseResult>();
        boolean modern = present(folder, PackageLock.FILE_NAME);
        var names = new HashSet<String>();
        var roots = new TreeMap<Path, String>();
        String project = null;
        String fallback = null;
        for (String file : files) {
            Path path = folder.resolve(file);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 256 * 1024) {
                throw new IllegalArgumentException("E_PACKAGE_MANIFEST: invalid " + path);
            }
            var toml = Toml.parse(path);
            if (toml.hasErrors()) throw new IllegalArgumentException("E_PACKAGE_MANIFEST: " + path);
            Object raw = toml.get("package.name");
            modern |= raw instanceof String n && n.startsWith("@");
            inputs.put(file, toml);
        }
        // Old, unqualified projects without a lock keep library-first discovery.
        if (!modern) return null;
        for (String file : files) {
            var toml = inputs.get(file);
            Object raw = toml.get("package.name");
            if (!(raw instanceof String name) || !name.startsWith("@")
                    || !PackageGraph.validName(name) || !names.add(name)) {
                throw new IllegalArgumentException("E_FOLDER_NAMES: expected distinct @org.project.package in " + files);
            }
            String prefix = name.substring(0, name.lastIndexOf('.'));
            if (project != null && !project.equals(prefix)) {
                throw new IllegalArgumentException("E_FOLDER_NAMES: different projects in " + files);
            }
            project = prefix;
            if (toml.contains("project.root") && !".".equals(toml.get("project.root"))) {
                throw new IllegalArgumentException("E_FOLDER_ROOTS: shared projects use the manifest directory");
            }
            if (toml.contains("source") && !toml.isTable("source")) {
                throw new IllegalArgumentException("E_FOLDER_ROOTS: source must be a table in " + file);
            }
            Object declared = toml.get("source.roots");
            if (declared == null && file.equals(OresProjectConfig.ATTO_MANIFEST_NAME)) {
                fallback = file;
                continue;
            }
            if (!(declared instanceof TomlArray paths) || paths.isEmpty()) {
                throw new IllegalArgumentException("E_FOLDER_ROOTS: missing roots in " + file);
            }
            for (int i = 0; i < paths.size(); i++) {
                if (!(paths.get(i) instanceof String rel) || !rel.matches("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*")) {
                    throw new IllegalArgumentException("E_FOLDER_ROOTS: invalid root in " + file);
                }
                Path root = folder;
                for (String part : rel.split("/")) {
                    root = root.resolve(part);
                    if (part.equals(".") || part.equals("..") || Files.isSymbolicLink(root)) {
                        throw new IllegalArgumentException("E_FOLDER_ROOTS: unsafe root " + rel);
                    }
                }
                for (Path other : roots.keySet()) {
                    if (root.startsWith(other) || other.startsWith(root)) {
                        throw new IllegalArgumentException("E_FOLDER_ROOTS: overlapping roots " + rel + " and " + other);
                    }
                }
                roots.put(root, file);
            }
        }
        return new PackageFolder(folder, List.copyOf(files), Map.copyOf(roots), fallback);
    }

    private static boolean present(Path directory, String name) {
        return !Files.notExists(directory.resolve(name), LinkOption.NOFOLLOW_LINKS);
    }

    String owner(Path source) {
        Path path = source.toAbsolutePath().normalize();
        if (!path.startsWith(directory)) return null;
        for (var root : roots.entrySet()) if (path.startsWith(root.getKey())) return root.getValue();
        return fallback;
    }

    String select(Path source) {
        Path normalized = source.toAbsolutePath().normalize();
        if (normalized.equals(directory)) {
            throw new IllegalArgumentException("E_FOLDER_FILE: choose a manifest or source from " + files);
        }
        if (directory.equals(normalized.getParent()) && files.contains(normalized.getFileName().toString())) {
            return normalized.getFileName().toString();
        }
        String file = owner(source);
        if (file == null) throw new IllegalArgumentException("E_FOLDER_FILE: no package owns " + source);
        return file;
    }

    void requireOwner(Path manifest, Path source) {
        if (!manifest.getFileName().toString().equals(select(source))) {
            throw new IllegalArgumentException("E_FOLDER_FILE: file import crosses package roots: " + source);
        }
    }
}
