package dev.oreslang.runtime;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("removal")
final class ActorMemorySliceFailureFoldTest {
    private static final Method FOLD = lookup();

    private static Method lookup() {
        try {
            Method method = ActorRuntime.ActorMemorySlice.class.getDeclaredMethod(
                    "recordTeardownFailure", Throwable.class, Throwable.class);
            if (!method.trySetAccessible()) throw new AssertionError("failure fold inaccessible");
            return method;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Throwable fold(Throwable previous, Throwable next) throws Exception {
        return (Throwable) FOLD.invoke(null, previous, next);
    }

    private static Throwable failure(int kind) {
        return switch (kind) {
            case 0 -> new RuntimeException("ordinary");
            case 1 -> new AssertionError("assertion");
            case 2 -> new LinkageError("linkage");
            case 3 -> new InternalError("synthetic VM error");
            case 4 -> new ThreadDeath();
            case 5 -> new Exception("checked");
            default -> throw new AssertionError("unknown kind");
        };
    }

    // Memory-slice policy only: VM errors and ThreadDeath outrank other
    // throwables. Group teardown has a distinct, fail-fast fatal policy.
    private static int severity(int kind) {
        return kind == 3 || kind == 4 ? 1 : 0;
    }

    @Test
    void actualFoldMatchesIndependentOracleForAllHistoriesThroughLengthFive() throws Exception {
        int histories = 0;
        int prefixes = 0;
        int suppressionChecks = 0;
        for (int length = 1, count = 6; length <= 5; length++, count *= 6) {
            for (int code = 0; code < count; code++) {
                int encoded = code;
                int best = -1;
                Throwable expected = null;
                Throwable actual = null;
                List<Throwable> seen = new ArrayList<>();
                List<List<Throwable>> edges = new ArrayList<>();
                int primary = -1;
                for (int step = 0; step < length; step++) {
                    int kind = encoded % 6;
                    encoded /= 6;
                    Throwable next = failure(kind);
                    seen.add(next);
                    edges.add(new ArrayList<>());
                    if (severity(kind) > best) {
                        if (primary >= 0) edges.get(step).add(seen.get(primary));
                        primary = step;
                        best = severity(kind);
                        expected = next;
                    } else {
                        edges.get(primary).add(next);
                    }
                    actual = fold(actual, next);
                    assertSame(expected, actual, "length=" + length + " code=" + code + " step=" + step);
                    prefixes++;
                    for (int node = 0; node <= step; node++) {
                        Throwable[] suppressed = seen.get(node).getSuppressed();
                        List<Throwable> expectedEdges = edges.get(node);
                        assertEquals(expectedEdges.size(), suppressed.length);
                        for (int edge = 0; edge < suppressed.length; edge++) {
                            assertSame(expectedEdges.get(edge), suppressed[edge]);
                        }
                        suppressionChecks++;
                    }
                }
                histories++;
            }
        }
        assertEquals(9330, histories);
        assertEquals(44790, prefixes);
        assertEquals(131010, suppressionChecks);
    }

    @Test
    void repeatedSameThrowableDoesNotSuppressItself() throws Exception {
        for (int kind = 0; kind < 6; kind++) {
            Throwable same = failure(kind);
            assertSame(same, fold(same, same));
            assertEquals(0, same.getSuppressed().length);
        }
    }

    @Test
    void severityPromotionPreservesPriorFailureAndEqualSeverityKeepsFirst() throws Exception {
        Throwable first = failure(0);
        Throwable second = failure(2);
        Throwable fatal = failure(3);
        Throwable laterFatal = failure(4);
        assertSame(first, fold(first, second));
        assertArrayEquals(new Throwable[]{second}, first.getSuppressed());
        assertSame(fatal, fold(first, fatal));
        assertSame(fatal, fold(fatal, laterFatal));
        assertArrayEquals(new Throwable[]{first, laterFatal}, fatal.getSuppressed());
    }
}
