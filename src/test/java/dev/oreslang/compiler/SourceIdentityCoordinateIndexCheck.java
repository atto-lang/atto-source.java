package dev.oreslang.compiler;

import java.util.Random;

/** Differential host test against the existing scanning coordinate reference. */
public final class SourceIdentityCoordinateIndexCheck {
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid input admitted");
    }
    public static void main(String[] args) {
        String[] tokens = {"a", "é", "\u0301", "\ud83d\ude00", "\n", "\r\n"};
        int good = 0, bad = 0;
        for (int n = 0; n < 7776; n++) {
            var source = new StringBuilder(); int v = n;
            for (int i = 0; i < 5; i++) { source.append(tokens[v % 6]); v /= 6; }
            String text = source.toString();
            var index = new SourceIdentityCoordinateIndex(text);
            for (int i = 0; i <= text.length(); i++) {
                final int offset = i;
                SourceIdentityCoordinates.Position expected;
                try { expected = SourceIdentityCoordinates.at(text, offset); }
                catch (IllegalArgumentException e) { reject(() -> index.at(offset)); bad++; continue; }
                require(index.at(offset).equals(expected)); good++;
            }
        }
        for (String text : new String[]{null, "\r", "a\ud800", "\udc00", "a\r\rb"})
            reject(() -> new SourceIdentityCoordinateIndex(text));
        var empty = new SourceIdentityCoordinateIndex("");
        require(empty.at(0).equals(new SourceIdentityCoordinates.Position(1, 1)));
        reject(() -> empty.at(-1)); reject(() -> empty.at(1));
        reject(() -> new SourceIdentityCoordinateIndex("x".repeat(SourceIdentityCoordinateIndex.MAX_SOURCE_UNITS + 1)));
        String large = "a\ud83d\ude00\r\n".repeat(200_000);
        var index = new SourceIdentityCoordinateIndex(large);
        Random random = new Random(20261204L);
        for (int i = 0; i < 100_000; i++) {
            int row = random.nextInt(200_000);
            require(index.at(row * 5 + 3).equals(new SourceIdentityCoordinates.Position(row + 1L, 3)));
        }
        require(index.at(large.length()).equals(new SourceIdentityCoordinates.Position(200_001, 1)));
        System.out.printf("7776 snapshots; %d valid offsets; %d rejected interiors; 8 invalid controls; 100000 large-snapshot queries; 2 boundary assertions%n", good, bad);
    }
}
