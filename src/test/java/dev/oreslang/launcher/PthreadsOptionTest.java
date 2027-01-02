package dev.oreslang.launcher;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class PthreadsOptionTest {
    @Test
    void readsAndRemovesTheOption() {
        assertEquals(4, PthreadsOption.take(new String[] {"a.atto"}).threads());
        for (int threads : new int[] {1, 2, 5, 256}) {
            String option = "--pthreads=" + threads;
            for (String[] args : new String[][] {{option, "a.atto"}, {"a.atto", option}}) {
                var taken = PthreadsOption.take(args);
                assertEquals(threads, taken.threads());
                assertArrayEquals(new String[] {"a.atto"}, taken.rest());
            }
        }
    }

    @Test
    void leavesTheArgumentsOfTheProgramAndTheThreadsOfTheProgram() {
        String[] args = {"--threads=8", "a.atto", "--", "--pthreads=x"};
        var taken = PthreadsOption.take(args);
        assertEquals(4, taken.threads());
        assertArrayEquals(args, taken.rest());
    }

    @Test
    void refusesBadCounts() {
        for (String text : new String[] {"", "0", "257", "-1", "+5", "05", " 5", "5.0", "four", "99999999999999999999"})
            assertThrows(IllegalArgumentException.class, () -> PthreadsOption.take(new String[] {"--pthreads=" + text}), text);
        assertThrows(IllegalArgumentException.class, () -> PthreadsOption.take(new String[] {"--pthreads", "5"}));
        assertThrows(IllegalArgumentException.class,
                () -> PthreadsOption.take(new String[] {"--pthreads=2", "--pthreads=2"}));
    }
}
