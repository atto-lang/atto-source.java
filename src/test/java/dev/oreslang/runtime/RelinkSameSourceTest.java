package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;

import static org.junit.jupiter.api.Assertions.*;

/** A host may evaluate a unit again with the same text, also after a garbage collection. */
final class RelinkSameSourceTest {
    private static final String TEXT = "define fnc main(): int { return 7; }\n";

    private static WeakReference<Source> eval(Context context, String text) {
        Source source = Source.newBuilder(OresLanguage.ID, text, "unit.atto").buildLiteral();
        context.eval(source);
        return new WeakReference<>(source);
    }

    @Test void theSameTextLinksAgainAfterAGarbageCollection() throws Exception {
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build()) {
            for (int again = 0; again < 3; again++) {
                WeakReference<Source> source = eval(context, TEXT);
                for (int i = 0; i < 100 && source.get() != null; i++) {
                    System.gc();
                    Thread.sleep(10);
                }
                assertNull(source.get(), "the host's source was collected");
            }
        }
    }

    @Test void anotherTextUnderTheSameNameIsStillRefused() {
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build()) {
            eval(context, TEXT);
            var refused = assertThrows(PolyglotException.class, () -> eval(context, TEXT.replace('7', '8')));
            assertTrue(refused.getMessage().contains("already-linked code unit 'unit.atto'"), refused.getMessage());
            eval(context, TEXT);
        }
    }
}
