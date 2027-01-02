import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Run with the built runtime on the classpath. No test framework required. */
public final class PrivateCopyTopology {
    private static Object copy(Object source) throws Exception {
        Method method = Class.forName("dev.oreslang.runtime.ActorRuntime")
                .getDeclaredMethod("isolateCopy", Object.class);
        method.setAccessible(true);
        try {
            return method.invoke(null, source);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof IllegalArgumentException bad) throw bad;
            throw e;
        }
    }

    private static void reject(Object source, String reason) throws Exception {
        try {
            copy(source);
            throw new AssertionError("expected " + reason);
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains(reason)) throw expected;
        }
    }

    private static Object wrap(Object child, int levels) {
        while (levels-- > 0) child = List.of(child);
        return child;
    }

    public static void main(String[] args) throws Exception {
        var child = new ArrayList<>(List.of(7));
        var equal = new ArrayList<>(child);
        var source = List.of(child, child, equal, Map.of("child", child),
                new Object[]{child}, Set.of(child));
        var first = (List<?>) copy(source);
        var second = (List<?>) copy(source);
        for (var result : List.of(first, second)) {
            Object saved = result.get(0);
            if (saved == child || saved != result.get(1) || saved == result.get(2)
                    || saved != ((Map<?, ?>) result.get(3)).get("child")
                    || saved != ((List<?>) result.get(4)).get(0)
                    || saved != ((Set<?>) result.get(5)).iterator().next()) {
                throw new AssertionError("copy changed alias topology");
            }
        }
        child.clear();
        if (first.get(0) == second.get(0) || !first.get(0).equals(List.of(7))
                || !second.get(0).equals(List.of(7))) throw new AssertionError("storage retained");

        var loop = new ArrayList<Object>();
        loop.add(loop);
        reject(loop, "cyclic");
        var leaf = List.of(1);
        copy(List.of(leaf, wrap(leaf, 254)));
        reject(List.of(leaf, wrap(leaf, 255)), "maximum nesting depth");
        // A nested memo hit must contribute to the parent's cached height too.
        var parent = List.of(leaf);
        reject(List.of(leaf, parent, wrap(parent, 254)), "maximum nesting depth");
        var many = new ArrayList<Object>(Collections.nCopies(49_999, leaf));
        many.add(1); // root + 49,999 * 2 + 1 = 100,000
        copy(many);
        many.add(2);
        reject(many, "maximum node count");
        System.out.println("Private copy topology and expanded bounds passed");
    }
}
