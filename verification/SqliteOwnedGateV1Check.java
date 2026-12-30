package dev.oreslang.runtime;

import static dev.oreslang.runtime.SqliteOwnedGateV1.Status.*;
import dev.oreslang.runtime.SqliteOwnedGateV1.Owner;
import dev.oreslang.runtime.SqliteOwnedGateV1.Status;
import dev.oreslang.runtime.SqliteOwnedGateV1.Ticket;

/** Finite serial trace oracle against the actual Java host gate. */
public final class SqliteOwnedGateV1Check {
    private static int traces, assertions;
    private static void same(Status got, Status expected) {
        assertions++;
        if (got != expected) throw new AssertionError("expected " + expected + " got " + got);
    }
    private static void run(int code) {
        Owner owner = new Owner(1, 2, 3), foreign = new Owner(1, 2, 3);
        int[] effects = {0};
        var gate = new SqliteOwnedGateV1<>(owner, effects);
        var other = new SqliteOwnedGateV1<>(owner, new int[1]);
        Ticket alien = other.begin(owner).value(), current = null, saved = null;
        boolean retired = false, flight = false, cancelled = false;
        int expectedEffects = 0;
        for (int i = 0; i < 5; i++, code /= 8) {
            int a = code % 8;
            switch (a) {
                case 0 -> {
                    var result = gate.begin(owner);
                    same(result.status(), retired ? RETIRED : flight ? BUSY : OK);
                    if (!retired && !flight) { saved = current; current = result.value(); flight = true; cancelled = false; }
                }
                case 1 -> {
                    same(gate.cancel(owner, current), retired ? RETIRED : flight ? OK : STALE);
                    if (!retired && flight) cancelled = true;
                }
                case 2 -> {
                    same(gate.finish(owner, current, v -> ++v[0]).status(), retired ? RETIRED : !flight ? STALE : cancelled ? CANCELLED : OK);
                    if (!retired && flight) { if (!cancelled) expectedEffects++; flight = false; }
                }
                case 3 -> same(gate.finish(owner, saved, v -> ++v[0]).status(), retired ? RETIRED : STALE);
                case 4 -> same(gate.finish(owner, alien, v -> ++v[0]).status(), retired ? RETIRED : STALE);
                case 5 -> same(gate.begin(foreign).status(), FOREIGN);
                case 6 -> { same(gate.retire(owner).status(), retired ? RETIRED : OK); retired = true; flight = false; }
                case 7 -> same(gate.withStore(owner, v -> v[0]).status(), retired ? RETIRED : OK);
                default -> throw new AssertionError();
            }
            assertions++;
            if (effects[0] != expectedEffects) throw new AssertionError("unexpected ACK side effect");
        }
        traces++;
    }
    public static void main(String[] args) {
        for (int code = 0; code < 32768; code++) run(code);
        Owner owner = new Owner(1, 1, 1);
        var gate = new SqliteOwnedGateV1<>(owner, new int[1]);
        same(gate.withStore(owner, v -> gate.begin(owner).status()).value(), BUSY);
        var ticket = gate.begin(owner).value();
        same(gate.cancel(owner, ticket), OK);
        same(gate.begin(owner).status(), BUSY);
        same(gate.finish(owner, ticket, v -> { throw new AssertionError("cancelled ACK"); }).status(), CANCELLED);
        same(gate.begin(owner).status(), OK);
        System.out.println("PASS Java SQLite host gate: " + traces + " traces, " + assertions + " assertions");
    }
}
