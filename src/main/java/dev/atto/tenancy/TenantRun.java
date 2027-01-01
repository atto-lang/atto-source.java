package dev.atto.tenancy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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

            Files, for an actor that asks for them by messages. It can reach none, unless these allow it:
              --files N           this kind of actor reads and writes the files. The messages can give it to others, as
                                  {"ActorRef": 0}. Each message is then sent after all work of the one before it is done
              --files-root FOLDER all paths are relative to it, and cannot leave it (.)
              --allow-read[=PATH], --allow-write[=PATH]   this folder or file, or everything
              --deny-read[=PATH], --deny-write[=PATH]     wins over what is allowed

            Web servers, in the same way:
              --http N            this kind of actor calls them. It is {"ActorRef": 0}, or 1 if there is --files as well
              --allow-net[=LIST]  as in example.com,*.example.org:443, or every public server. Those of this machine or a
                                  private network have to be allowed by address as well, or as localhost
              --deny-net[=LIST]   wins over what is allowed
              --ca-file FILE      the certificates to trust, in place of the system's

            Exit status: 0 every message was answered, 1 one was not, 2 wrong arguments, 3 the program was refused""";

    private static final List<String> FILES = List.of("--allow-read", "--allow-write", "--deny-read", "--deny-write");
    private static final List<String> NET = List.of("--allow-net", "--deny-net");

    private String file;
    private Path core;
    private String lowerGuest = "atto-lower-guest";
    private int kind;
    private Duration deadline = Duration.ofSeconds(1);
    private final List<String> messages = new ArrayList<>();
    private List<String> lowerOptions = List.of();
    private Integer files;
    private Path filesRoot;
    private Integer http;
    private Path caFile;
    private final Map<String, String> permissions = new HashMap<>();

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
            if (permission(argument)) continue;
            if (++i == args.length) throw new IllegalArgumentException(argument + " needs a value");
            String value = args[i];
            switch (argument) {
                case "--core" -> core = Path.of(value).toAbsolutePath();
                case "--kind" -> kind = number(argument, value);
                case "--deadline-ms" -> deadline = Duration.ofMillis(number(argument, value));
                case "--lower-guest" -> lowerGuest = value;
                case "--files" -> files = number(argument, value);
                case "--files-root" -> filesRoot = Path.of(value);
                case "--http" -> http = number(argument, value);
                case "--ca-file" -> caFile = Path.of(value);
                default -> throw new IllegalArgumentException("bad option: " + argument);
            }
        }
        if (file == null) throw new IllegalArgumentException("no file");
        if (core == null) throw new IllegalArgumentException("no --core");
        if (files == null && (filesRoot != null || FILES.stream().anyMatch(permissions::containsKey)))
            throw new IllegalArgumentException("permissions for files need --files");
        if (http == null && (caFile != null || NET.stream().anyMatch(permissions::containsKey)))
            throw new IllegalArgumentException("permissions for web servers need --http");
    }

    /** Whether it is one. */
    private boolean permission(String argument) {
        int equals = argument.indexOf('=');
        String name = equals < 0 ? argument : argument.substring(0, equals);
        if (!FILES.contains(name) && !NET.contains(name)) return false;
        String scope = equals < 0 ? "*" : argument.substring(equals + 1);
        if (scope.isEmpty()) throw new IllegalArgumentException(name + "= is empty");
        if (permissions.put(name, scope) != null) throw new IllegalArgumentException(name + " can be given only once");
        return true;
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

    /** A message that the actor does not take, or a grant that is not valid. */
    private static final class WrongArguments extends RuntimeException {
        private static final long serialVersionUID = 1;

        WrongArguments(String reason) {
            super(reason);
        }
    }

    /** Null without {@code --http}. */
    private TenantHttp newHttp(TenantVmHost host) {
        if (http == null) return null;
        try {
            return new TenantHttp(host, 1, caFile);
        } catch (ValueRefusedException refused) {
            throw new WrongArguments(refused.getMessage());
        }
    }

    /** Null without {@code --http}. */
    private TenantActor openHttp(TenantHttp caller, TenantVm vm, ActorTypes types) throws IOException {
        if (caller == null) return null;
        if (types == null) throw new IOException("--http needs an actor with typed messages");
        try {
            return caller.open(vm, http, types, new HttpGrant(new HttpScopes(permissions.get("--allow-net"), permissions.get("--deny-net"))));
        } catch (ValueRefusedException refused) {
            throw new WrongArguments(refused.getMessage());
        }
    }

    /** Null without {@code --files}. */
    private TenantActor openFiles(TenantFiles service, TenantVm vm, ActorTypes types) throws IOException {
        if (files == null) return null;
        if (types == null) throw new IOException("--files needs an actor with typed messages");
        try {
            Path root = (filesRoot == null ? Path.of("") : filesRoot).toRealPath();
            return service.open(vm, files, types, new FileGrant(root, new FileScopes(permissions.get("--allow-read"),
                    permissions.get("--allow-write"), permissions.get("--deny-read"), permissions.get("--deny-write"))));
        } catch (NoSuchFileException missing) {
            throw new WrongArguments("no folder " + filesRoot);
        } catch (ValueRefusedException refused) {
            throw new WrongArguments(refused.getMessage());
        }
    }

    private byte[] message(ActorTypes types, String text, List<TenantActor> actors) {
        if (text.equals("empty")) return new byte[0];
        try {
            if (text.startsWith("bytes:")) {
                int length = Integer.parseInt(text.substring(6));
                if (length >= 0 && length <= 65535) return new byte[length];
            } else if (types != null) {
                return text.startsWith("init:") ? types.arguments(kind, text.substring(5), actors) : types.message(kind, text, actors);
            } else {
                return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(Long.parseLong(text)).array();
            }
        } catch (NumberFormatException notANumber) {
            // Reported below.
        } catch (ValueRefusedException refused) {
            throw new WrongArguments("not a message: " + text + "\n" + refused.getMessage());
        }
        throw new WrongArguments("not a message: " + text);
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
                    TenantActor actor = vm.spawn(kind);
                    TenantFiles service = new TenantFiles(host, 1);
                    TenantActor openedFiles = openFiles(service, vm, types);
                    TenantHttp caller = newHttp(host);
                    TenantActor openedHttp = openHttp(caller, vm, types)) {
                boolean answered = true;
                List<TenantActor> actors = Stream.of(openedFiles, openedHttp).filter(Objects::nonNull).toList();
                for (byte[] message : messages.stream().map(text -> message(types, text, actors)).toList()) {
                    TenantActor.Turn turn = actor.callAsync(message).join();
                    answered &= turn.status() == TenantVmStatus.OK;
                    System.out.println(describe(types, turn));
                    if (!actors.isEmpty() && !vm.waitIdle(Duration.ofSeconds(30))) {
                        System.err.println("its work is not done after 30 seconds");
                        answered = false;
                    }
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
        } catch (WrongArguments wrong) {
            System.err.println(wrong.getMessage() + "\n" + USAGE);
            status = 2;
        } catch (IOException | InterruptedException | RuntimeException refused) {
            System.err.println("REFUSED: " + refused.getMessage());
            status = 3;
        }
        System.exit(status);
    }
}
