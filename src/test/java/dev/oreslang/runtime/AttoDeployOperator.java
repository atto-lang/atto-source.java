package dev.oreslang.runtime;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Operates one target of a control socket: with the real atto-deploy if
 * ATTO_DEPLOY names it, else with the same requests.
 */
record AttoDeployOperator(Path socket, String cohort) {
    String ask(String... fields) {
        try (SocketChannel connection = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            connection.connect(UnixDomainSocketAddress.of(socket));
            ByteBuffer request = ByteBuffer.wrap(("atto-deploy-control/1\t" + String.join("\t", fields) + "\n").getBytes(StandardCharsets.UTF_8));
            while (request.hasRemaining()) connection.write(request);
            String reply = new String(Channels.newInputStream(connection).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(reply.endsWith("end\n"), reply);
            return reply;
        } catch (IOException gone) {
            throw new AssertionError(gone);
        }
    }

    String field(String key) {
        return ask("inspect").lines().filter(line -> line.startsWith(key + "\t")).reduce((first, last) -> last)
                .map(line -> line.substring(key.length() + 1)).orElse("");
    }

    /** The same of this cohort only, where the process has several. */
    String own(String key) {
        String all = ask("inspect");
        int start = all.indexOf("\ncohort\t" + cohort + "\n");
        assertTrue(start >= 0, all);
        int end = all.indexOf("\ncohort\t", start + 1);
        return (end < 0 ? all.substring(start) : all.substring(start, end)).lines().filter(line -> line.startsWith(key + "\t")).findFirst()
                .map(line -> line.substring(key.length() + 1)).orElse("");
    }

    /** One command of atto-deploy. It must exit with {@code code}. */
    String operate(int code, String verb, String... options) throws Exception {
        int actual;
        String text;
        String command = System.getenv("ATTO_DEPLOY");
        if (command != null && !command.isEmpty()) {
            List<String> line = new ArrayList<>(List.of(command, verb, "--socket", socket.toString(), "--cohort", cohort));
            line.addAll(List.of(options));
            Process run = new ProcessBuilder(line).redirectErrorStream(true).start();
            text = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            actual = run.waitFor();
        } else {
            Map<String, String> option = IntStream.range(0, options.length / 2).boxed().collect(Collectors.toMap(i -> options[2 * i], i -> options[2 * i + 1]));
            boolean cancels = verb.equals("rollback") && Set.of("running", "rolling-back").contains(own("canary"));
            List<String> rest = switch (verb) {
                case "stage" -> {
                    List<String> stage = new ArrayList<>(List.of(option.get("--sha256"), option.get("--image")));
                    if (option.containsKey("--key-argument")) stage.add("argument:" + position(option.get("--key-argument")));
                    if (option.containsKey("--drain-policy")) stage.add("drain:" + option.get("--drain-policy"));
                    if (option.containsKey("--signature")) stage.add("signature:" + option.get("--signature"));
                    yield stage;
                }
                case "traffic" -> List.of(option.get("--percent") + "00");
                case "rollback" -> List.of(option.getOrDefault("--lose-changes", "0"));
                case "canary" -> List.of(Arrays.stream(option.get("--steps").split(",")).map(step -> step + "00").collect(Collectors.joining(",")),
                        option.get("--samples") + "," + option.get("--step-timeout") + "000,0");
                default -> List.of();
            };
            text = cancels ? cancel() : raw(switch (verb) {
                case "rollback" -> option.containsKey("--lose-changes") ? "restore" : "traffic";
                case "canary" -> "canary-start";
                default -> verb;
            }, rest);
            actual = text.startsWith("atto-deploy-control/1\t0\t") ? 0 : 1;
            if (verb.equals("canary") && actual == 0) {
                while (Set.of("running", "rolling-back").contains(text = own("canary"))) Thread.sleep(20);
                actual = text.equals("promoted") ? 0 : 1;
            }
        }
        assertEquals(code, actual, verb + " " + String.join(" ", options) + "\n" + text);
        return text;
    }

    /** Of the start argument with this name. */
    private int position(String argument) {
        List<String> names = Arrays.stream(own("arguments").split(",")).map(each -> each.substring(0, each.indexOf(':'))).toList();
        return names.contains(argument) ? names.indexOf(argument) + 1 : Integer.parseInt(argument);
    }

    String cancel() {
        String[] id = issue();
        return ask("canary-cancel", cohort, id[0], id[1]);
    }

    private String[] issue() {
        String operation = ask("issue", cohort).lines().filter(line -> line.startsWith("operation\t")).findFirst().orElseThrow();
        return operation.substring("operation\t".length()).split(":");
    }

    /** One numbered request at the current epoch. */
    String raw(String verb, List<String> rest) {
        String[] id = issue();
        List<String> request = new ArrayList<>(List.of(verb, cohort, id[0], id[1], own("epoch")));
        request.addAll(rest);
        return ask(request.toArray(String[]::new));
    }
}
