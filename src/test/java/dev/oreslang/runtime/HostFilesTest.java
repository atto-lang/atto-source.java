package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which files a program reaches, and the order of its file operations. The programs are in tests/files_v1. */
final class HostFilesTest {
    private static final RuntimePermissions.Permission READ = RuntimePermissions.Permission.READ;

    @TempDir Path folder;

    @Test
    void onlyPlainPathsBeneathTheFolderAreFiles() {
        for (String path : List.of("a", "a/b.txt", "..a", "a..", "hé", "a b")) assertTrue(HostFiles.isPath(path), path);
        for (String path : List.of("", "/a", "-a", ".", "..", "a/..", "a/../b", "a//b", "a/", "./a", "a\\b", "a:b", "a\nb", "a\0")) {
            assertFalse(HostFiles.isPath(path), path);
        }
    }

    @Test
    void aDeniedPathErrsOnTheSideOfDenying() throws Exception {
        String root = folder.toRealPath().toString();
        Files.createDirectories(folder.resolve("data/secret"));
        var all = new RuntimePermissions.Builder().allowAll(READ).build();
        assertTrue(all.allowsFileBeneath(READ, root, "data/hé"));
        assertFalse(all.allowsFileBeneath(RuntimePermissions.Permission.WRITE, root, "data/x"));

        var some = new RuntimePermissions.Builder().allow(READ, root + "/data").deny(READ, root + "/data/secret").build();
        assertTrue(some.allowsFileBeneath(READ, root, "data/x"));
        assertTrue(some.allowsFileBeneath(READ, root, "data/secrets"));
        for (String path : List.of("x", "datas/x", "Data/x", "data/secret", "data/secret/key", "data/SECRET/key")) {
            assertFalse(some.allowsFileBeneath(READ, root, path), path);
        }
        boolean mac = System.getProperty("os.name").startsWith("Mac");
        assertEquals(!mac, some.allowsFileBeneath(READ, root, "data/hé"));
        assertFalse(all.withDenied(READ, "*").allowsFileBeneath(READ, root, "data/x"));
        assertFalse(all.withDenied(READ, root).allowsFileBeneath(READ, root, "data/x"));
        assertFalse(all.withDenied(READ, "/").allowsFileBeneath(READ, root, "data/x"));
    }

    @Test
    void filesAreHandledInTheOrderOfTheRequestsAndWithoutALimit() throws Exception {
        try (AsyncNativeIo io = new AsyncNativeIo(1)) {
            CountDownLatch begin = new CountDownLatch(1);
            List<Integer> order = new ArrayList<>();
            List<OresFuture<Integer>> all = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                int at = i;
                all.add(io.submitFile("test", () -> {
                    begin.await();
                    order.add(at);
                    return at;
                }));
            }
            begin.countDown();
            for (int i = 0; i < 500; i++) assertEquals(i, all.get(i).get(10, TimeUnit.SECONDS));
            for (int i = 0; i < 500; i++) assertEquals(i, order.get(i));
        }
    }

    @Test
    void aFutureWithoutItsWaiterIsAbandoned() {
        var future = new OresFuture<Integer>();
        assertFalse(future.abandoned());
        var first = future.whenCompleteRuntimeCancellable((value, failure) -> { });
        assertFalse(future.abandoned());
        first.detach();
        assertTrue(future.abandoned());
        future.whenCompleteRuntimeCancellable((value, failure) -> { });
        assertFalse(future.abandoned());
    }
}
