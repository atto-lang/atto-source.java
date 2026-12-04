package dev.oreslang.compiler;

import java.util.IdentityHashMap;
import java.util.List;
import static dev.oreslang.compiler.SourceIdentityMacroValues.Binding;

/** Immutable enrollment of already authenticated compiler-owned scalar declarations. */
final class SourceIdentityScalarBindings<D> {
    record Entry<D>(D declaration, Binding binding) {}
    private final IdentityHashMap<D, Binding> bindings = new IdentityHashMap<>();

    SourceIdentityScalarBindings(List<Entry<D>> entries) {
        if (entries == null || entries.size() > 64) throw invalid();
        for (var entry : entries) {
            if (entry == null || entry.declaration() == null || entry.binding() == null) throw invalid();
            switch (entry.binding()) {
                case FILE_NAME, FILE_PATH, LINE, COLUMN -> { }
                default -> throw invalid();
            }
            if (bindings.putIfAbsent(entry.declaration(), entry.binding()) != null) throw invalid();
        }
    }

    Binding lookup(D declaration) { return bindings.get(declaration); }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid compiler-owned scalar macro enrollment");
    }
}
