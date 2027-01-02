package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import dev.oreslang.runtime.RuntimePermissions.Permission;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/** {@code define const string host = std.env.read_env("HOST");}: read when the program starts, and never an error. */
class EnvironmentConstantTest {
    private static final RuntimePermissions NONE = RuntimePermissions.denyAll();
    private static final RuntimePermissions ALL = NONE.allowAll(Permission.ENV);

    @TempDir Path temp;

    private String run(Map<String, String> environment, RuntimePermissions permissions, String source) throws Exception {
        Path entry = Files.writeString(temp.resolve("main.atto"), source);
        var policy = permissions == NONE ? IsolatePolicy.developer()
                : IsolatePolicy.developer().withCapabilities(IsolatePolicy.Capability.ENVIRONMENT);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, policy, permissions, PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(),
                Set.of(), environment, out, err);
        return (out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8)).strip();
    }

    @Test void aVariableIsAConstantOfTheProgram() throws Exception {
        String source = """
                define const string key = "APP_HOST";
                define const string host = std.env.read_env("APP_HOST");
                define pub const string again as os.read_env(key);
                define const untyped = std.env.read_env("APP_" + "HOST");
                define const string empty = os.read_env("APP_EMPTY");
                define const string missing = os.read_env("APP_MISSING");
                define const string nameless = os.read_env("");
                define const string odd = os.read_env("no name");
                define module settings as
                  define pub const string host as std.env.read_env("APP_HOST");
                  pub fnc url(String path): String { return "https://" + host + path; }
                end
                define class Server as
                  pub val String name = host;
                  pub same(): bool { return self.name == again; }
                end
                pub fnc main(): void {
                  val String local = host;
                  val Server server = new Server();
                  stdio.println(local);
                  stdio.println(host == again && host == untyped && server.same());
                  stdio.println(empty.length + missing.length + nameless.length + odd.length);
                  stdio.println(settings.url("/v1"));
                  stdio.println(settings.host.length);
                }
                """;
        assertEquals("api.example\ntrue\n0\nhttps://api.example/v1\n11",
                run(Map.of("APP_HOST", "api.example", "APP_EMPTY", ""), ALL, source));
        // The same source gives other constants in another environment.
        assertEquals("b\ntrue\n0\nhttps://b/v1\n1", run(Map.of("APP_HOST", "b"), ALL, source));
    }

    @Test void withoutPermissionItIsEmpty() throws Exception {
        String source = "define const string name = std.env.read_env(\"APP_NAME\");"
                + " pub fnc main(): void { stdio.println(\"[\" + name + \"]\"); }";
        Map<String, String> environment = Map.of("APP_NAME", "hidden", "OTHER", "x");
        assertEquals("[]", run(environment, NONE, source));
        assertEquals("[]", run(environment, NONE.withAllowed(Permission.ENV, "OTHER"), source));
        assertEquals("[]", run(environment, ALL.withDenied(Permission.ENV, "APP_NAME"), source));
        assertEquals("[hidden]", run(environment, NONE.withAllowed(Permission.ENV, "APP_NAME"), source));
    }

    @Test void tasksActorsAndOtherFilesSeeTheSameValue() throws Exception {
        Files.writeString(temp.resolve("settings.atto"), "define pub const string host = std.env.read_env(\"APP_HOST\");");
        assertEquals("api\nactor api", run(Map.of("APP_HOST", "api"), ALL, """
                import const host as h from "./settings.atto";
                define actor Greeter as
                  receive(ActorMail<int> mail): void { stdio.println("actor " + h); }
                end
                pub susp fnc main(): void {
                  val waited = task<String> { return h; };
                  stdio.println(await waited);
                  val greeter = spawn Greeter();
                  greeter.send(1);
                }
                """));
    }
}
