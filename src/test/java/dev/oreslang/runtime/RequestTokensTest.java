package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

final class RequestTokensTest {
    @Test
    void tokensAreDistinctRandomUuidsOnEveryThread() throws Exception {
        Set<String> seen = ConcurrentHashMap.newKeySet();
        Thread[] threads = new Thread[4];
        for (int t = 0; t < threads.length; t++) (threads[t] = new Thread(() -> {
            for (int i = 0; i < 1_000; i++) seen.add(RequestTokens.next());
        })).start();
        for (Thread thread : threads) thread.join();
        assertEquals(4_000, seen.size());
        for (String token : seen) {
            UUID parsed = UUID.fromString(token);
            assertEquals(token, parsed.toString());
            assertEquals(4, parsed.version());
            assertEquals(2, parsed.variant());
        }
    }

    @Test
    void plainPathSegmentsDecodeToThemselvesAndOthersStillDecode() {
        String plain = "a-b_c.~!$&'()*,;=:@";
        assertSame(plain, NativeHttp.decode(plain, false));
        assertEquals("a+b", NativeHttp.decode("a+b", false));
        assertEquals("a b", NativeHttp.decode("a+b", true));
        assertEquals("a/b", NativeHttp.decode("a%2Fb", false));
        assertEquals("\u00e9", NativeHttp.decode("%C3%A9", false));
        for (String bad : new String[] {"%", "%2", "%zz", "%C3", "a\\b", "%5C", "%00", "a\u007f"})
            assertThrows(IllegalArgumentException.class, () -> NativeHttp.decode(bad, false), bad);
        assertEquals(java.util.List.of("a", "", "b c"), NativeHttp.segments("/a//b%20c"));
    }
}
