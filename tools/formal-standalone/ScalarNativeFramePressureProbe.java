package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Bounded actual emitter pressure case, not a general ABI stack certificate. */
final class ScalarNativeFramePressureProbe {
    public static void main(String[] args) throws Exception {
        var ops = new ArrayList<Arithmetic>();
        // Preserve 128 independent results until the reduction starts.
        for (int i=1;i<=128;i++) ops.add(new Arithmetic(Op.ADD,new Ref(0),new Literal(i)));
        Value sum = new Ref(1);
        for (int i=2;i<=128;i++) {
            ops.add(new Arithmetic(Op.ADD,sum,new Ref(i)));
            sum = new Ref(ops.size());
        }
        var blocks=List.of(new Block(1,ops,new Return(sum)));
        var plan=ScalarBlockStackPlan.plan(blocks,1);
        if (plan.totalCellBytes()!=1024 || ops.size()!=255) throw new AssertionError("pressure inventory");
        Files.writeString(Path.of(args[0]).resolve("pressure.c"),ScalarBlockStackC.emit(blocks,1));
        System.out.println("SCALAR_FRAME_PRESSURE_SOURCE operations=255 logical_bytes=1024");
    }
}
