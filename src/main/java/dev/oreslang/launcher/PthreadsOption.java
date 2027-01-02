package dev.oreslang.launcher;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code --pthreads=N}: how many threads the compiler itself may use, 1 to 256,
 * with 4 as the default. The program it makes is the same for every N. It limits
 * Native Image; the other steps do their work on one thread. {@code --threads}
 * is something else: the threads of the program that runs.
 */
final class PthreadsOption {
    static final int DEFAULT = 4;
    static final int MAX = 256;
    private static final String NAME = "--pthreads";

    /** The limit, and the arguments without the option. */
    record Taken(int threads, String[] rest) { }

    private PthreadsOption() { }

    /** An option after {@code --} belongs to the program. */
    static Taken take(String[] args) {
        int threads = DEFAULT;
        boolean seen = false, open = true;
        List<String> rest = new ArrayList<>();
        for (String arg : args) {
            if (arg.equals("--")) open = false;
            if (!open || !(arg.equals(NAME) || arg.startsWith(NAME + "="))) {
                rest.add(arg);
                continue;
            }
            if (seen) throw new IllegalArgumentException("E_PTHREADS: --pthreads was given more than once");
            seen = true;
            String text = arg.substring(Math.min(arg.length(), NAME.length() + 1));
            threads = text.matches("[1-9][0-9]{0,2}") ? Integer.parseInt(text) : 0;
            if (threads < 1 || threads > MAX)
                throw new IllegalArgumentException("E_PTHREADS: expected --pthreads=N with N from 1 to " + MAX);
        }
        return new Taken(threads, rest.toArray(String[]::new));
    }
}
