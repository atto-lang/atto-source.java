package dev.oreslang.parser;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.ArrayList;

/** Host association tests; the parser integration is tested separately. */
public final class SourceSnapshotOffsetsCheck {
    private record Site(int value) {}
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("unbound or invalid site admitted");
    }
    public static void main(String[] args) {
        String source = "x".repeat(64);
        var snapshots = new ArrayList<SourceSnapshotOffsets<Site>>();
        var originals = new ArrayList<List<Site>>();
        for (int i = 0; i < 64; i++) {
            var builder = new IdentityHashMap<Site, Integer>();
            var sites = new ArrayList<Site>();
            for (int j = 0; j < 16; j++) {
                var site = new Site(1); // Every site compares equal by value.
                sites.add(site); builder.put(site, (i+j)%65);
            }
            snapshots.add(new SourceSnapshotOffsets<>(source, builder));
            originals.add(List.copyOf(sites));
            builder.clear(); // Immutable snapshot must survive builder mutation.
        }
        int admitted=0, foreign=0, forged=0;
        for (int i=0;i<64;i++) {
            var snapshot=snapshots.get(i);
            require(snapshot.source()==source);
            for (int j=0;j<16;j++) {
                require(snapshot.offsetOf(originals.get(i).get(j))==(i+j)%65); admitted++;
                reject(()->snapshot.offsetOf(new Site(1))); forged++;
                for (int k=0;k<64;k++) if(k!=i) {
                    Site other=originals.get(k).get(j);
                    reject(()->snapshot.offsetOf(other)); foreign++;
                }
            }
            reject(()->snapshot.offsetOf(null));
        }
        var bad = new IdentityHashMap<Site,Integer>();
        bad.put(new Site(1),-1); reject(()->new SourceSnapshotOffsets<>(source,bad));
        bad.clear(); bad.put(new Site(1),65); reject(()->new SourceSnapshotOffsets<>(source,bad));
        bad.clear(); bad.put(null,0); reject(()->new SourceSnapshotOffsets<>(source,bad));
        bad.clear(); bad.put(new Site(1),null); reject(()->new SourceSnapshotOffsets<>(source,bad));
        bad.clear(); reject(()->new SourceSnapshotOffsets<Site>(null,bad));
        reject(()->new SourceSnapshotOffsets<Site>("x".repeat(SourceSnapshotOffsets.MAX_SOURCE_UNITS+1),bad));
        for(int i=0;i<=SourceSnapshotOffsets.MAX_SITES;i++) bad.put(new Site(i),0);
        reject(()->new SourceSnapshotOffsets<>(source,bad));
        System.out.printf("%d enrolled lookups, %d foreign-site rejections, %d equal-value forgery rejections, 64 null lookups and 7 invalid construction controls passed%n", admitted,foreign,forged);
    }
}
