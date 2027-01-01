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
 *   <li>{@link AttoCoverageV1} counts function entry, statements, branch arms and
 *       the missing else, in programs made only of what the index walk
 *       descends into. It refuses every program that throws, catches or
 *       defers, so coverage is L1. There are two separate profiles with the same
 *       site plan: the evaluator ({@code jit}) and directly compiled class files
 *       ({@code aot}). Evidence from one says nothing about the other.</li>
 *   <li>There is no profiler, debugger or tracer instrumentation.
 *       {@code TraceInstrumentationControlV1} is a policy switch with no
 *       emitted probes.</li>
 * </ul>
 */
public final class AttoToolHooksCapabilitiesV1 {
    private AttoToolHooksCapabilitiesV1() {}

    /** Hooks whose index keys are exact but position-free. */
    private static final String[] INDEX_PARTIAL = {"call"};

    /** Hooks that are also counted by {@link AttoCoverageV1}. */
    private static final String[] COVERAGE = {"fn.enter", "stmt", "branch.arm"};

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
        for (String h : COVERAGE)
            hooks.put(h, "{\"index\": \"partial\", \"coverage\": \"supported\", \"*\": \"unsupported\"}");
        hooks.put("branch.else_implicit", "{\"coverage\": \"supported\", \"*\": \"unsupported\"}");
        StringBuilder b = new StringBuilder();
        b.append("{\n");
        b.append("  \"schema\": \"atto.tool-hooks.capabilities.v1\",\n");
        b.append("  \"backend\": \"atto-source.java\",\n");
        b.append("  \"compiler_version\": \"").append(compilerVersion).append("\",\n");
        b.append("  \"contract\": \"atto.tool-hooks.v1\",\n");
        b.append("  \"scope\": \"Truffle host; index facts cover top-level non-actor fnc only and are position-free (precision none); coverage runs a single closed source of top-level fnc bodies using bindings, assignment, return, direct calls, stdio, if, while, for and loop, and refuses anything else with E_COVERAGE_UNSUPPORTED; coverage mode jit is the evaluator and mode aot is the class files of StaticNominalAotCli, two separate profiles, each L1; no profiler, debugger or tracer probes are emitted\",\n");
        b.append("  \"flags\": {\"index\": \"--index-facts-v1 SOURCE.atto UNIT\", \"coverage\": \"--coverage-map=FILE --coverage-run=FILE --coverage-unit=UNIT --coverage-test-id=ID SOURCE.atto\", \"coverage_aot\": \"StaticNominalAotCli --coverage-map=MAP.json --coverage-unit=UNIT SOURCE.atto CLASS_DIRECTORY\"},\n");
        b.append("  \"tools\": {\n");
        b.append("    \"index\": {\"modes\": [\"aot\"], \"level\": \"L1\"},\n");
        b.append("    \"coverage\": {\"modes\": [\"aot\", \"jit\"], \"level\": \"L1\"},\n");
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
