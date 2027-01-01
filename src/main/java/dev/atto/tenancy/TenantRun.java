package dev.atto.tenancy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiles an {@code .atto} file and runs one of its actors in a tenant VM inside this process.
 * The Rust and .NET compilers have the same command, with the same arguments and the same output.
 */
public final class TenantRun {
    private static final String USAGE = """
            usage: TenantRun [options] FILE.atto MESSAGE... [-- OPTIONS FOR atto-lower-guest]

            Compiles FILE.atto, starts one of its actors in a tenant VM and sends it the messages in order. Prints one line for
            each answer and then how the tenant ended. Only for code that you have reviewed: untrusted tenants are not allowed yet.

              MESSAGE             an integer, or empty, or bytes:N for N zero bytes. JSON if the actor takes typed messages, and
                                  init:[...] for the actor's arguments, which come first
              --core FILE         libtenantvm, built from tools/tenant-vm in atto-source.llvm (required)
              --kind N            which actor, in source order from 0 (0); the program's main comes after its actors
              --deadline-ms N     CPU time for one message (1000)
              --lower-guest FILE  the build tool from atto-source.llvm, tools/tenant-vm/lower-guest (atto-lower-guest)

            Exit status: 0 every message was answered, 1 one was not, 2 wrong arguments, 3 the program was refused""";

    private String file;
    private Path core;
    private String lowerGuest = "atto-lower-guest";
    private int kind;
    private Duration deadline = Duration.ofSeconds(1);
    private final List<String> messages = new ArrayList<>();
    private List<String> lowerOptions = List.of();

    private TenantRun(String[] args) {
        for (int i = 0; i < args.length; ++i) {
            String argument = args[i];
            if (argument.equals("--")) {
                lowerOptions = List.of(args).subList(i + 1, args.length);
                break;
            }
            if (!argument.startsWith("--")) {
                if (file == null) file = argument;
                else messages.add(argument);
                continue;
            }
            if (++i == args.length) throw new IllegalArgumentException(argument + " needs a value");
            String value = args[i];
            switch (argument) {
                case "--core" -> core = Path.of(value).toAbsolutePath();
                case "--kind" -> kind = number(argument, value);
                case "--deadline-ms" -> deadline = Duration.ofMillis(number(argument, value));
                case "--lower-guest" -> lowerGuest = value;
                default -> throw new IllegalArgumentException("bad option: " + argument);
            }
        }
        if (file == null) throw new IllegalArgumentException("no file");
        if (core == null) throw new IllegalArgumentException("no --core");
    }

    private static int number(String name, String value) {
        try {
            int number = Integer.parseInt(value);
            if (number >= 0) return number;
        } catch (NumberFormatException notANumber) {
            // The same answer as for a negative one.
        }
        throw new IllegalArgumentException("bad number for " + name + ": " + value);
    }

    /** A message that the actor does not take. */
    private static final class WrongMessage extends RuntimeException {
        private static final long serialVersionUID = 1;

        WrongMessage(String reason) {
            super("not a message: " + reason);
        }
    }

    private byte[] message(ActorTypes types, String text) {
        if (text.equals("empty")) return new byte[0];
        try {
            if (text.startsWith("bytes:")) {
                int length = Integer.parseInt(text.substring(6));
                if (length >= 0 && length <= 65535) return new byte[length];
            } else if (types != null) {
                return text.startsWith("init:") ? types.arguments(kind, text.substring(5)) : types.message(kind, text);
            } else {
                return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(Long.parseLong(text)).array();
            }
        } catch (NumberFormatException notANumber) {
            // Reported below.
        } catch (ValueRefusedException refused) {
            throw new WrongMessage(text + "\n" + refused.getMessage());
        }
        throw new WrongMessage(text);
    }

    /** {@code GuestError} for {@code GUEST_ERROR}, as the other compilers print it. */
    private static String name(Enum<?> value) {
        return Pattern.compile("([A-Z])([A-Z]*)_?").matcher(value.name()).replaceAll(word -> word.group(1) + word.group(2).toLowerCase(Locale.ROOT));
    }

    private String describe(ActorTypes types, TenantActor.Turn turn) {
        if (turn.status() != TenantVmStatus.OK) return name(turn.status());
        if (types != null) {
            if (turn.reply().length == 0) return "empty";
            try {
                return types.reply(kind, turn.reply());
            } catch (ValueRefusedException refused) {
                return turn.reply().length + " bytes: " + refused.getMessage();
            }
        }
        if (turn.reply().length != 8) return turn.reply().length + " bytes";
        return Long.toString(ByteBuffer.wrap(turn.reply()).order(ByteOrder.LITTLE_ENDIAN).getLong());
    }

    /** Builds the guest into the folder and returns its manifest. */
    private String build(Path folder) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(lowerGuest, file, "--out", folder.toString()));
        command.addAll(lowerOptions);
        Process tool = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        tool.getOutputStream().close();
        if (tool.waitFor() != 0) throw new IOException(file + " was not built");
        return Files.readString(folder.resolve("manifest.json"));
    }

    private static String field(String manifest, String name) throws IOException {
        // The tool writes both values itself, and neither can hold a quote or an escape.
        Matcher found = Pattern.compile("\"" + name + "\": \"([^\"]+)\"").matcher(manifest);
        if (!found.find()) throw new IOException("the manifest has no " + name);
        return found.group(1);
    }

    /** Null if the actors take plain integers. */
    private static ActorTypes types(TenantVmHost host, Path folder, String sha256) throws IOException {
        Path actors = folder.resolve("actors.json");
        if (!Files.exists(actors)) return null;
        try {
            return host.readActorTypes(Files.readString(actors), sha256);
        } catch (ValueRefusedException refused) {
            throw new IOException("actors.json: " + refused.getMessage(), refused);
        }
    }

    /** Returns whether every message was answered. */
    private boolean run() throws IOException, InterruptedException {
        Path folder = Files.createTempDirectory("atto-tenant-run-"); // only this user can enter it
        try {
            String manifest = build(folder);
            try (TenantVmHost host = new TenantVmHost(core, 1, 1);
                    TenantGuest guest = host.loadGuest(folder.resolve(field(manifest, "library")), field(manifest, "sha256"), GuestTrust.REVIEWED);
                    ActorTypes types = types(host, folder, field(manifest, "sha256"));
                    TenantVm vm = host.open("run", guest, deadline);
                    TenantActor actor = vm.spawn(kind)) {
                boolean answered = true;
                for (byte[] message : messages.stream().map(text -> message(types, text)).toList()) {
                    TenantActor.Turn turn = actor.callAsync(message).join();
                    answered &= turn.status() == TenantVmStatus.OK;
                    System.out.println(describe(types, turn));
                }
                vm.beginShutdown();
                TenantVmEnd end = vm.waitClosed();
                System.out.println("end: " + name(end));
                return answered && end == TenantVmEnd.NONE;
            }
        } finally {
            try (var files = Files.list(folder)) {
                for (Path built : files.toList()) Files.delete(built);
            }
            Files.delete(folder);
        }
    }

    public static void main(String[] args) {
        TenantRun run;
        try {
            run = new TenantRun(args);
        } catch (IllegalArgumentException wrong) {
            System.err.println(wrong.getMessage() + "\n" + USAGE);
            System.exit(2);
            return;
        }
        int status;
        try {
            status = run.run() ? 0 : 1;
        } catch (WrongMessage wrong) {
            System.err.println(wrong.getMessage() + "\n" + USAGE);
            status = 2;
        } catch (IOException | InterruptedException | RuntimeException refused) {
            System.err.println("REFUSED: " + refused.getMessage());
            status = 3;
        }
        System.exit(status);
    }
}
