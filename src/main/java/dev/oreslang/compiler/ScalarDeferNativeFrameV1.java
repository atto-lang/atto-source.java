package dev.oreslang.compiler;

/**
 * Restricted native C lowering of compiler-verified scalar defer plans.
 * Guest capture payloads occupy an aligned automatic C object, not a heap
 * closure. The trusted host callback receives each scalar by value and
 * returns an ordinary status; arbitrary guest effects, panic, cancellation,
 * suspension, host longjmp, and general runtime execution are not admitted.
 */
public final class ScalarDeferNativeFrameV1 {
    private ScalarDeferNativeFrameV1() {}

    /** Source must pass the real parser, type and ownership checks and CFG layout. */
    public static String emit(String source, int stackBudget) {
        return emitChecked(OresCompiler.elaborateScalarDeferFrameV1(source, stackBudget));
    }

    private static String literal(long value) {
        if (value == Long.MIN_VALUE) return "INT64_MIN";
        return value < 0 ? "(-INT64_C(" + (-value) + "))" : "INT64_C(" + value + ")";
    }

    // No public entry point accepts a caller-manufactured plan. Recheck the
    // restricted layout at this backend boundary even for compiler-owned input.
    private static String emitChecked(ScalarDeferFrameAdmissionV1.Plan plan) {
        int count = plan.captures().size();
        if (count < 1 || count > AggregateCfgLifetimeAdmission.MAX_OWNERS
                || plan.stackBytes() != count * Long.BYTES
                || plan.cleanupOrder().size() != count)
            throw invalid();
        for (int i = 0; i < count; i++) {
            var slot = plan.captures().get(i);
            if (slot.owner() != i || slot.offset() != i * Long.BYTES
                    || slot.bytes() != Long.BYTES || slot.alignment() != Long.BYTES
                    || plan.cleanupOrder().get(i) != count - 1 - i)
                throw invalid();
        }
        // No capture address crosses this function boundary. Volatile accesses
        // keep the automatic capture object observable to the C abstract machine.
        var c = new StringBuilder("""
                #include <stdint.h>
                #include <stddef.h>
                _Static_assert(sizeof(int64_t) == 8, "requires 8-byte cells");
                int atto_defer_guest(int64_t *out, int (*cleanup)(int64_t)) {
                  if (out == NULL || cleanup == NULL) return -1;
                """);
        c.append("  _Alignas(8) volatile int64_t captures[").append(count).append("];\n");
        for (var slot : plan.captures()) {
            c.append("  captures[").append(slot.offset()/Long.BYTES).append("] = ")
                    .append(literal(slot.value())).append(";\n");
        }
        c.append("  const int64_t pending_return = ").append(literal(plan.returnValue())).append(";\n");
        c.append("  int status = 0;\n  int next_status;\n");
        for (int owner : plan.cleanupOrder()) {
            int cell = plan.captures().get(owner).offset()/Long.BYTES;
            c.append("  next_status = cleanup(captures[").append(cell).append("]);\n");
            c.append("  captures[").append(cell).append("] = INT64_C(0);\n");
            c.append("  if (status == 0 && next_status != 0) status = next_status;\n");
        }
        return c.append("  if (status == 0) *out = pending_return;\n  return status;\n}\n").toString();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("E_SCALAR_DEFER_NATIVE_FRAME_V1: unsupported verified layout");
    }
}
