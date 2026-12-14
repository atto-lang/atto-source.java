package dev.oreslang.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class Handle32ReleaseOwnershipProbe {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void status(ActorSlabHeap.Status got, ActorSlabHeap.Status expected) {
        require(got == expected, "expected " + expected + ", got " + got);
    }
    public static void main(String[] args) throws Exception {
        var OK = ActorSlabHeap.Status.OK;
        var INVALID_REF = ActorSlabHeap.Status.INVALID_REF;
        var STALE_HANDLE = ActorSlabHeap.Status.STALE_HANDLE;
        int scenarios = 0;
        long reserve = 1 << 20, charge = reserve / 4096 * 48;
        try (var raw = new ActorSlabHeap(reserve, reserve, 4096, 0, 0, 0)) {
            require(raw.ownershipMetadataBytes() == 0 && raw.ownershipMetadataReservationBytes() == 0, "offset-only sidecar absent");
        }
        boolean denied = false;
        try (var unexpected = new ActorSlabHeap(reserve, reserve, 4096, 4, 2, charge - 1)) {
            throw new AssertionError("underfunded sidecar admitted: " + unexpected.ownershipMetadataBytes());
        } catch (IllegalArgumentException expected) { denied = true; }
        require(denied, "underfunded sidecar refused");
        var mixed = new ActorSlabHeap(reserve, reserve, 4096, 4, 2, charge);
        try {
            require(mixed.ownershipMetadataReservationBytes() == charge, "reservation exact");
            require(mixed.ownershipMetadataBytes() == 48, "initial sidecar payload");
            int handle = mixed.allocateHandle(8192, 8).word();
            require(handle != 0 && mixed.ownershipMetadataBytes() > 48 && mixed.ownershipMetadataBytes() <= charge, "grown sidecar accounted");
            status(mixed.freeHandle(handle), OK);
        } finally { mixed.close(); }
        require(mixed.ownershipMetadataBytes() == 0 && mixed.ownershipMetadataReservationBytes() == 0, "retired sidecar dropped");
        System.out.println("OWNERSHIP_METADATA_BUDGET_PASS");
        try (var fixed = new ActorSlabHeap(reserve, reserve, 4096, 4, 2, charge, true);
             var raw = new ActorSlabHeap(reserve, reserve, 4096, 0, 0, 0, true)) {
            require(fixed.ownershipMetadataBytes() == charge, "fixed sidecar upfront");
            require(raw.ownershipMetadataBytes() == 0, "fixed raw-only has no sidecar");
            int[] handles = new int[4];
            for (int i = 0; i < handles.length; i++) {
                handles[i] = fixed.allocateHandle(8192 * (i + 1), 8).word();
                require(handles[i] != 0 && fixed.ownershipMetadataBytes() == charge, "fixed growth");
            }
            for (int handle : handles) status(fixed.freeHandle(handle), OK);
            require(fixed.ownershipMetadataBytes() == charge, "fixed reuse");
        }
        boolean fixedDenied = false;
        try (var unexpected = new ActorSlabHeap(reserve, reserve, 4096, 4, 2, charge - 1, true)) {
            throw new AssertionError("fixed cap bypass " + unexpected.ownershipMetadataBytes());
        } catch (IllegalArgumentException expected) { fixedDenied = true; }
        require(fixedDenied, "fixed cap-1 denied");
        System.out.println("FIXED_OWNERSHIP_METADATA_PASS");
        var oldHeap = new ActorSlabHeap(reserve,reserve,4096,1,2);
        try (var other = new ActorSlabHeap(reserve,reserve,4096,1,2);
             var restarted = new ActorSlabHeap(reserve,reserve,4096,1,2)) {
            var x = oldHeap.allocateScopedHandle(16,8).handle();
            var y = other.allocateScopedHandle(16,8).handle();
            require(x.word() == y.word(), "equal bits across heaps");
            status(other.resolveScopedHandle(x).status(), INVALID_REF);
            status(other.freeScopedHandle(x), INVALID_REF);
            status(other.resolveScopedHandle(null).status(), INVALID_REF);
            status(other.resolveScopedHandle(y).status(), OK);
            status(oldHeap.freeScopedHandle(x), OK);
            var z = oldHeap.allocateScopedHandle(16,8).handle();
            status(oldHeap.freeScopedHandle(x), STALE_HANDLE);
            status(oldHeap.resolveScopedHandle(z).status(), OK);
            oldHeap.close();
            status(oldHeap.resolveScopedHandle(z).status(), ActorSlabHeap.Status.RETIRED);
            var fresh = restarted.allocateScopedHandle(16,8).handle();
            require(fresh.word() == x.word(), "restart reuses bits");
            status(restarted.freeScopedHandle(x), INVALID_REF);
            status(restarted.resolveScopedHandle(fresh).status(), OK);
        } finally { oldHeap.close(); }
        System.out.println("SCOPED_HEAP_AUTHORITY_PASS");
        for (int size : new int[] {16, 40, 2048, 3000, 8192}) {
            for (int capacity : new int[] {1, 2, 4}) {
                try (var h = new ActorSlabHeap(1 << 20, 1 << 20, 4096, capacity, 2)) {
                    int handle = h.allocateHandle(size, 8).word();
                    int raw = h.resolveHandle(handle).word();
                    require(handle != 0 && raw != 0, "valid handle");
                    byte[] marker = {42};
                    status(h.write(raw, marker, 1), OK);
                    long objects = h.liveObjects(), pages = h.livePages(), committed = h.committedBytes();
                    status(h.free(raw), INVALID_REF);
                    require(h.liveObjects() == objects && h.livePages() == pages
                            && h.committedBytes() == committed, "denial must preserve accounting");
                    status(h.resolveHandle(handle).status(), OK);
                    byte[] got = new byte[1];
                    status(h.read(raw, got, 1), OK);
                    require(got[0] == 42, "denial must preserve bytes");
                    int ordinary = h.allocate(size, 8).word();
                    require(ordinary != 0 && ordinary != raw, "distinct live allocation");
                    status(h.free(ordinary), OK);
                    status(h.freeHandle(handle), OK);
                    status(h.resolveHandle(handle).status(), STALE_HANDLE);
                    int replacement = h.allocate(size, 8).word();
                    require(replacement != 0, "raw reuse admitted");
                    status(h.freeHandle(handle), STALE_HANDLE);
                    status(h.read(replacement, got, 1), OK);
                    require(got[0] == 0, "replacement zeroed and still live");
                    status(h.free(replacement), OK);
                    require(h.liveObjects() == 0, "no leaked allocations");
                    scenarios++;
                }
            }
        }
        System.out.println("HANDLE_RELEASE_OWNERSHIP_SCENARIOS=" + scenarios);
        for (int v : new int[] {1, 3}) {
            String name = "contracts/actor-slab-heap/v" + v + "/actor_slab_heap_golden_v" + v + ".txt";
            String[] expected = Files.readString(Path.of(name)).trim().split("\\s+");
            List<Integer> actual = v == 1 ? ActorSlabHeap.goldenScriptV1() : ActorSlabHeap.goldenScriptV2();
            require(expected.length == actual.size(), "golden v" + v + " length");
            int differences = 0;
            for (int i = 0; i < expected.length; i++)
                if (Long.parseLong(expected[i]) != Integer.toUnsignedLong(actual.get(i))) differences++;
            System.out.println("GOLDEN_V" + v + "_DIFFERENCES=" + differences);
            require(differences == 0, "shared golden fixture must be reconciled explicitly");
        }
    }
}
