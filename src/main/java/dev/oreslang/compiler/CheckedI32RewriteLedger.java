package dev.oreslang.compiler;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Identity-keyed admission across all analyzed contexts; denial is permanent. */
final class CheckedI32RewriteLedger<K> {
    private final IdentityHashMap<K, Boolean> decisions = new IdentityHashMap<>();
    record Bounds(long lo, long hi) {
        Bounds {
            if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi)
                throw new IllegalArgumentException("invalid i32 interval");
        }
    }
    void observe(K key, String op, Bounds a, Bounds b, Bounds c) {
        if (key == null) throw new IllegalArgumentException("missing expression identity");
        boolean proven = false;
        if (a != null && b != null && c != null) {
            if ("+".equals(op)) {
                proven = CheckedI32ReassociationValidator.validate(
                    new CheckedI32ReassociationValidator.Bounds(a.lo,a.hi),
                    new CheckedI32ReassociationValidator.Bounds(b.lo,b.hi),
                    new CheckedI32ReassociationValidator.Bounds(c.lo,c.hi),true)
                    == CheckedI32ReassociationValidator.Decision.PROVEN;
            } else if ("*".equals(op)) {
                proven = CheckedI32MultiplyRewriteValidator.validate(
                    new CheckedI32MultiplyRewriteValidator.Bounds(a.lo,a.hi),
                    new CheckedI32MultiplyRewriteValidator.Bounds(b.lo,b.hi),
                    new CheckedI32MultiplyRewriteValidator.Bounds(c.lo,c.hi),true)
                    == CheckedI32MultiplyRewriteValidator.Decision.PROVEN;
            }
        }
        decisions.merge(key,proven,(oldValue,newValue)->oldValue && newValue);
    }
    Set<K> snapshot() {
        Set<K> result=Collections.newSetFromMap(new IdentityHashMap<>());
        decisions.forEach((key,proven)->{if (proven) result.add(key);});
        return Collections.unmodifiableSet(result);
    }
}
