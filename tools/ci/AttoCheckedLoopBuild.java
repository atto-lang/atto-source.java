import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class AttoCheckedLoopBuild {
    private static final String GUEST="""
        pub fnc ascending(i32 x): i32 {
            const i32 limit = 128;
            const i32 step = 2;
            let i32 total = 0;
            for (let i32 i = 0; i < limit; set i <- i + step) {
                do if i < x then set total <- total + i; fi
            }
            return total;
        }
        pub fnc descending(i32 x): i32 {
            const i32 limit = -1;
            const i32 step = 2;
            let i32 total = 0;
            for (let i32 i = 63; i > limit; set i <- i - step) {
                set total <- total + i;
                do if i eq x then return total; fi
            }
            return total;
        }
        pub fnc main(i32 x): i32 {
            return ascending(x) + descending(x);
        }
        """;
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]);
        var budget=new RealtimePrimitiveCompiler.Budget(10000,8);
        var a=CheckedI32PrimitiveCompiler.compile(GUEST,"main",1,budget,root.resolve("first"));
        var b=CheckedI32PrimitiveCompiler.compile(GUEST,"main",1,budget,root.resolve("second"));
        if(a.classfileReport().verifiedMethods()!=3 || a.sourceReport().maxCallDepth()!=2
                || !a.bytecodeSha256().equals(b.bytecodeSha256())
                || !Arrays.equals(Files.readAllBytes(a.classFile()),Files.readAllBytes(b.classFile())))
            throw new AssertionError("guest method set, call depth or determinism");
        Path runtime=Files.createDirectories(root.resolve("runtime"));
        Files.copy(a.classFile(),runtime.resolve("RtPrimitiveModule.class"));
        Path denied=root.resolve("denied");
        try {
            CheckedI32PrimitiveCompiler.compile(GUEST.replace("limit = 128","limit = 129"),
                    "main",1,budget,denied);
            throw new AssertionError("65-trip loop admitted");
        } catch(IllegalArgumentException expected) {
            if(!expected.getMessage().startsWith("RT-CHECKED-I32-LOOP:") || Files.exists(denied))
                throw new AssertionError("wrong rejection boundary",expected);
        }
        System.out.println("CHECKED_LOOP_BUILD_PASS methods=3 depth=2 deterministic=true negative=1");
    }
}
