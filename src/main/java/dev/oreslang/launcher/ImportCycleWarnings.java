package dev.oreslang.launcher;

import java.util.*;
import java.util.function.Function;

/** Consume the validated import SCCs, never an inferred actor message graph. */
final class ImportCycleWarnings {
    private ImportCycleWarnings() {}

    static List<String> forGraph(List<List<String>> groups,
                                 Function<String, Set<String>> dependencies) {
        var warnings = new ArrayList<String>();
        for (var group : groups) {
            if (group.isEmpty()) continue;
            var members = new TreeSet<>(group);
            String start = members.first();
            if (members.size() == 1 && !dependencies.apply(start).contains(start)) continue;
            var queue = new ArrayDeque<String>();
            var parent = new HashMap<String, String>();
            queue.add(start);
            parent.put(start, start);
            search: while (!queue.isEmpty()) {
                String u = queue.remove();
                for (var v : new TreeSet<>(dependencies.apply(u))) {
                    if (!members.contains(v)) continue;
                    if (v.equals(start)) {
                        var path = new ArrayDeque<String>();
                        path.add(start);
                        for (String p = u; !p.equals(start); p = parent.get(p)) path.addFirst(p);
                        path.addFirst(start);
                        warnings.add("warning[W-CIRCULAR-IMPORT] " +
                                String.join(" -> ", path).replaceAll("[\\p{Cc}\\p{Zl}\\p{Zp}]", "?"));
                        break search;
                    }
                    if (parent.putIfAbsent(v, u) == null) queue.add(v);
                }
            }
        }
        Collections.sort(warnings);
        return List.copyOf(warnings);
    }
}
