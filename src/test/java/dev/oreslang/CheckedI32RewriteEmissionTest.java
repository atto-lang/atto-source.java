package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32RewriteEmissionTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
        new RealtimePrimitiveCompiler.Budget(1000,8);

    private void qualify(String id,String guard,String expression,String emitted,
            int[] values,java.util.function.IntUnaryOperator expected) throws Exception {
        String source="pub fnc main(i32 x): i32 { const i32 low = -10; const i32 high = 10; "
                +"const i32 minus = -1; const i32 zero = 0; const i32 one = 1; const i32 two = 2; "
                +"const i32 three = 3; const i32 max = 2147483647; do if "+guard+" then return "
                +expression+"; else return zero; fi }";
        Path output=root.resolve(id);
        CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output);
        String java=Files.readString(output.resolve("RtPrimitiveModule.java"));
        assertTrue(java.contains("return "+emitted+";"),java);
        try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
            var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
            method.setAccessible(true);
            for(int x:values) assertEquals(expected.applyAsInt(x),method.invoke(null,x));
        }
    }

    @Test
    void provedAdditionAndMultiplicationActuallyEmitAndExecute() throws Exception {
        int[] inputs={Integer.MIN_VALUE,-11,-10,-1,0,1,10,11,Integer.MAX_VALUE};
        qualify("add","x >= low && x <= high","(x + two) + three","(x + (two + three))",
                inputs,x->x>=-10 && x<=10?Math.addExact(Math.addExact(x,2),3):0);
        qualify("mul","x >= low && x <= high","(x * two) * three","(x * (two * three))",
                inputs,x->x>=-10 && x<=10?Math.multiplyExact(Math.multiplyExact(x,2),3):0);
    }

    @Test
    void transformedIntermediateOverflowKeepsOriginal() throws Exception {
        int[] inputs={Integer.MIN_VALUE,-1,0,1,Integer.MAX_VALUE};
        qualify("add-veto","x eq minus","(x + one) + max","((x + one) + max)",
                inputs,x->x==-1?Integer.MAX_VALUE:0);
        qualify("mul-veto","x eq zero","(x * two) * max","((x * two) * max)",
                inputs,x->0);
    }
}
