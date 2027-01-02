package dev.oreslang.compiler;

import dev.oreslang.parser.ClosedStructLowering;
import java.nio.file.Files;
import java.nio.file.Path;

/** Compile numbered sources with the direct JAR backend's source emitter.
 * Only a package name is added to each class so all guests can coexist.
 * No expected results are visible to this process or the native executable.
 */
public final class StructImageInputs {
    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]);
        var out = Files.createDirectory(root.resolve("units"));
        var driver = new StringBuilder("""
            public final class StructSuite {
              public static void main(String[] args) {
                for (String name : args) {
                  switch (name) {
            """);
        int count = Integer.parseInt(args[1]);
        if (count < 1 || count > 2048) throw new IllegalArgumentException("suite size");
        for (int id = 0; id < count; id++) {
            String source = Files.readString(root.resolve(id + ".atto"));
            String generated;
            try {
                generated = StructAotCli.source(ClosedStructLowering.compile(source));
            } catch (IllegalArgumentException e) {
                if (e.getMessage() == null || !e.getMessage().matches("E_[A-Z_]+:.*")) throw e;
                System.out.println(id + " " + e.getMessage().split(":", 2)[0]);
                continue;
            }
            String pkg = "guest" + id;
            Files.writeString(Files.createDirectory(out.resolve(pkg)).resolve("AttoGuest.java"),
                    "package " + pkg + ";\n" + generated);
            driver.append("case \"").append(id).append("\" -> System.out.println(")
                  .append(pkg).append(".AttoGuest.run());\n");
            System.out.println(id + " OK");
        }
        driver.append("default -> throw new IllegalArgumentException(name);\n}\n}\n}\n}\n");
        Files.writeString(out.resolve("StructSuite.java"), driver);
    }
}
