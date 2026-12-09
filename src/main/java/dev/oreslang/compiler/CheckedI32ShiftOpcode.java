package dev.oreslang.compiler;

/** Narrow bytecode shape check, not a proof of source arithmetic or JVM stack typing. */
final class CheckedI32ShiftOpcode {
    private CheckedI32ShiftOpcode() {}
    static boolean admitted(byte[] code, int previous, int pc, boolean branchTarget) {
        if (code == null || branchTarget || previous < 0 || pc <= previous
                || pc >= code.length || (code[pc] & 255) != 0x78) return false;
        int op = code[previous] & 255;
        // Canonical javac encoding for positive constant shift counts 1..30.
        if (pc - previous == 1) return op >= 0x04 && op <= 0x08;
        return pc - previous == 2 && op == 0x10
                && code[previous+1] >= 6 && code[previous+1] <= 30;
    }
}
