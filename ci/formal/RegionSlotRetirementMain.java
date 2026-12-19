package dev.oreslang.runtime;

/** Final-generation retirement must reclaim the payload without reissuing authority. */
public final class RegionSlotRetirementMain {
    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
    private static void denied(Runnable action) {
        try { action.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("expected denial");
    }
    public static void main(String[] args) throws Exception {
        var generationField = ReusableLongStateRegion.class.getDeclaredField("generations");
        generationField.setAccessible(true);
        var valuesField = ReusableLongStateRegion.class.getDeclaredField("values");
        valuesField.setAccessible(true);
        final int maxGeneration = 0xFF_FFFF;
        for (int round = 0; round < 256; ++round) {
            try (var region = new ReusableLongStateRegion(2)) {
                var generations = (int[]) generationField.get(region);
                var values = (long[]) valuesField.get(region);
                generations[0] = maxGeneration - 1; // Isolated boundary setup before first issue.
                long before = region.insert(11);
                long peer = region.insert(22);
                region.remove(before);
                long last = region.insert(33);
                check(last != before && region.read(last) == 33, "final generation");
                region.remove(last);
                check(region.size() == 1 && values[0] == 0, "retired slot was not scrubbed");
                denied(() -> region.read(before));
                denied(() -> region.read(last));
                denied(() -> region.remove(last));
                denied(() -> region.insert(44));
                check(region.read(peer) == 22, "peer affected by retirement");
                region.remove(peer);
                for (int i = 0; i < 64; ++i) {
                    long fresh = region.insert(i);
                    check((fresh & 0xFFFFL) == 1 && region.read(fresh) == i, "retired slot reused");
                    region.remove(fresh);
                }
                check(region.size() == 0 && values[0] == 0, "retired payload accounting");
            }
        }
        System.out.println("REGION_SLOT_RETIREMENT_PASS cases=256 peer_reuses=16384");
    }
}
