package dev.oreslang.compiler;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * atto.tool-hooks.v1 capability manifest for this backend
 * ({@code --instrument-capabilities}).
 *
 * <p>Contract: atto-common-source docs/TOOL_HOOKS_V1.md and
 * contracts/v1/tool-hooks-v1.json; checked by tools/atto-hooks-conform.
 *
 * <p>Every status below is what {@link AttoIndexFactsV1} actually emits today,
 * not what the runtime could support (invariant I8: never approximate):
 * <ul>
 *   <li>Index facts carry compiler-issued keys for top-level non-actor
 *       {@code fnc} declarations (functions, statement sites, guards, calls),
 *       but they are position-free ({@code precision: none}). So those hooks
 *       are {@code partial} for index: the keys are exact, but location queries
 *       cannot use them.</li>
 *   <li>No actor or effect records are emitted, so actor.* hooks are unsupported.</li>
 *   <li>There is no coverage, profiler, debugger or tracer instrumentation.
 *       {@code TraceInstrumentationControlV1} is a policy switch with no
 *       emitted probes.</li>
 * </ul>
 */
public final class AttoToolHooksCapabilitiesV1 {
    private AttoToolHooksCapabilitiesV1() {}

    /** Hooks whose index keys are exact but position-free. */
    private static final String[] INDEX_PARTIAL = {"fn.enter", "stmt", "branch.arm", "call"};

    private static final String[] ALL_HOOKS = {
        "fn.enter", "fn.exit.normal", "fn.exit.throw", "fn.exit.raise", "fn.exit.panic", "fn.exit.cancel",
        "stmt", "branch.arm", "branch.else_implicit", "call", "alloc", "free",
        "actor.spawn", "actor.send", "actor.receive", "actor.exit", "actor.restart",
        "task.suspend", "task.resume",
        "error.throw", "error.raise", "error.catch", "error.recover",
        "cleanup.defer", "cleanup.finally",
        "boundary.http", "boundary.tcp", "boundary.file", "boundary.db",
    };

    public static String manifest(String compilerVersion) {
        Map<String, String> hooks = new LinkedHashMap<>();
        for (String h : ALL_HOOKS) hooks.put(h, "\"unsupported\"");
        for (String h : INDEX_PARTIAL)
            hooks.put(h, "{\"index\": \"partial\", \"*\": \"unsupported\"}");
        StringBuilder b = new StringBuilder();
        b.append("{\n");
        b.append("  \"schema\": \"atto.tool-hooks.capabilities.v1\",\n");
        b.append("  \"backend\": \"atto-source.java\",\n");
        b.append("  \"compiler_version\": \"").append(compilerVersion).append("\",\n");
        b.append("  \"contract\": \"atto.tool-hooks.v1\",\n");
        b.append("  \"scope\": \"Truffle host; index facts cover top-level non-actor fnc only and are position-free (precision none); no coverage, profiler, debugger or tracer probes are emitted\",\n");
        b.append("  \"flags\": {\"index\": \"--index-facts-v1 SOURCE.atto UNIT\"},\n");
        b.append("  \"tools\": {\n");
        b.append("    \"index\": {\"modes\": [\"aot\"], \"level\": \"L1\"},\n");
        b.append("    \"coverage\": {\"modes\": [], \"level\": \"L0\"},\n");
        b.append("    \"profiler\": {\"modes\": [], \"level\": \"L0\"},\n");
        b.append("    \"debugger\": {\"modes\": [], \"level\": \"L0\"},\n");
        b.append("    \"tracer\": {\"modes\": [], \"level\": \"L0\"}\n");
        b.append("  },\n");
        b.append("  \"hooks\": {\n");
        int i = 0;
        for (var e : hooks.entrySet()) {
            b.append("    \"").append(e.getKey()).append("\": ").append(e.getValue());
            b.append(++i < hooks.size() ? ",\n" : "\n");
        }
        b.append("  }\n}\n");
        return b.toString();
    }
}
