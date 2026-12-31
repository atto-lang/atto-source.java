// Java 21 build tool. Pipe one binary RIR2 region into stdin, redirect stdout to Rir2.java.
// Only compile output on success. No parsing or code generation occurs in Rir2.
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class Rir2Emitter {
    private static final int LIMIT = 11 + 6 * 256;
    private Rir2Emitter() {}

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("invalid RIR2");
    }

    private static int decimal(byte[] src, int pos) {
        int a = src[pos] - '0', b = src[pos + 1] - '0';
        require(a >= 0 && a <= 9 && b >= 0 && b <= 9);
        return 10 * a + b;
    }

    private static void method(StringBuilder out, byte[] src, int slots, boolean inverse) {
        out.append("    public static void ").append(inverse ? "inverse" : "forward")
           .append("(long[] r) {\n        check(r);\n");
        for (int k = 11; k < src.length; k += 6) {
            int pos = inverse ? src.length - 6 - (k - 11) : k;
            int d = decimal(src, pos + 1), s = decimal(src, pos + 3);
            require(d != s && d < slots && s < slots && src[pos + 5] == '\n');
            String left = "r[" + d + "]", right = "r[" + s + "]";
            if (src[pos] == 'w') {
                out.append("        { long t = ").append(left).append("; ").append(left)
                   .append(" = ").append(right).append("; ").append(right).append(" = t; }\n");
            } else {
                char op = switch (src[pos]) {
                    case 'a' -> inverse ? '-' : '+';
                    case 's' -> inverse ? '+' : '-';
                    case 'x' -> '^';
                    default -> throw new IllegalArgumentException("invalid RIR2");
                };
                out.append("        ").append(left).append(" = (").append(left)
                   .append(' ').append(op).append(' ').append(right).append(") & MASK;\n");
            }
        }
        out.append("    }\n");
    }

    static String emit(byte[] src) {
        require(src.length >= 17 && src.length <= LIMIT && (src.length - 11) % 6 == 0);
        require(src[0] == 'R' && src[1] == 'I' && src[2] == 'R' && src[3] == '2'
                && src[4] == ' ' && src[7] == ' ' && src[10] == '\n');
        int width = decimal(src, 5), slots = decimal(src, 8);
        require((width == 8 || width == 16 || width == 32 || width == 64)
                && slots >= 2 && slots <= 16);
        long mask = -1L >>> (64 - width);
        StringBuilder out = new StringBuilder();
        out.append("public final class Rir2 {\n    private Rir2() {}\n")
           .append("    private static final long MASK = ").append(mask).append("L;\n")
           .append("    private static void check(long[] r) {\n")
           .append("        if (r == null || r.length != ").append(slots)
           .append(") throw new IllegalArgumentException();\n");
        if (width != 64) {
            for (int i = 0; i < slots; i++)
                out.append("        if ((r[").append(i)
                   .append("] & ~MASK) != 0) throw new IllegalArgumentException();\n");
        }
        out.append("    }\n");
        method(out, src, slots, false);
        method(out, src, slots, true);
        return out.append("}\n").toString();
    }

    public static void main(String[] args) throws IOException {
        require(args.length == 0);
        byte[] input = System.in.readNBytes(LIMIT + 1);
        byte[] output = emit(input).getBytes(StandardCharsets.US_ASCII);
        System.out.write(output);
        if (System.out.checkError()) throw new IOException("RIR2 output failed");
    }
}
