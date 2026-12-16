package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;

/** Pure projection of already evaluated scalar slots; never evaluates an expression. */
final class ScalarWrapperSlots {
    private ScalarWrapperSlots() {}
    static <T> List<T> project(List<T> actuals, List<Integer> projection) {
        if (actuals.size() > 8 || projection.size() > 8)
            throw new IllegalArgumentException("wrapper slot budget");
        var result = new ArrayList<T>(projection.size());
        for (int slot : projection) {
            if (slot < 0 || slot >= actuals.size())
                throw new IllegalArgumentException("wrapper slot range");
            result.add(actuals.get(slot));
        }
        return List.copyOf(result);
    }
}
