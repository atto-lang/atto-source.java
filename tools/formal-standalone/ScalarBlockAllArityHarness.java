package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Concrete differential: disjoint-slot and reused-stack emitters, independent oracle. */
final class ScalarBlockAllArityHarness {
    private static long arg(int row, int i) { return (row - 2L) * 11 + 3L * i; }
    private static long literal(int i) { return 2L - 5L * i; }
    private static boolean ref(int n, int i, int mode) {
        return n > 0 && (mode != 2 || i % 3 != 0);
    }
    private static int source(int n, int i, int mode) {
        return mode == 1 ? 0 : (n - 1 - i % n);
    }
    private static List<Block> graph(int n, int m, int mode) {
        var args = new ArrayList<Value>();
        for (int i = 0; i < m; i++)
            args.add(ref(n,i,mode) ? new Ref(source(n,i,mode)) : new Literal(literal(i)));
        var ops = new ArrayList<Arithmetic>();
        Value acc = new Literal(17);
        for (int i = 0; i < m; i++) {
            ops.add(new Arithmetic(Op.MUL,new Ref(i),new Literal(i+1L)));
            ops.add(new Arithmetic(Op.ADD,acc,new Ref(m+ops.size()-1)));
            acc = new Ref(m+ops.size()-1);
        }
        return List.of(new Block(n,List.of(),new Jump(new Edge(1,args))),
                new Block(m,ops,new Return(acc)));
    }
    private static long oracle(int n, int m, int mode, int row) {
        long answer = 17;
        for (int i = 0; i < m; i++) {
            long v;
            if (n == 0 || (mode == 2 && i % 3 == 0)) v = 2L - 5L*i;
            else if (mode == 1) v = arg(row,0);
            else v = arg(row,n-1-i%n);
            answer = Math.addExact(answer,Math.multiplyExact(v,i+1L));
        }
        return answer;
    }
    public static void main(String[] ignored) throws Exception {
        StringBuilder c = new StringBuilder();
        StringBuilder driver = new StringBuilder("int main(void) { int64_t result;\n");
        int graphs=0, rows=0;
        for (int n=0;n<=8;n++) for(int m=0;m<=8;m++) for(int mode=0;mode<3;mode++) {
            int id=graphs++;
            var g=graph(n,m,mode);
            c.append(ScalarBlockC.emit(g,n).replace("atto_guest","plain_"+id)
                    .replace("atto_overflow","overflow_"+id));
            c.append(ScalarBlockStackC.emit(g,n).replace("atto_block_guest","stack_"+id));
            for(int row=0;row<5;row++){
                var args=new ArrayList<String>();
                for(int i=0;i<n;i++) args.add(Long.toString(arg(row,i)));
                String suffix=args.isEmpty()?"":", "+String.join(", ",args);
                long expect=oracle(n,m,mode,row);
                driver.append("  result = INT64_C(123456);\n")
                    .append("  if (plain_").append(id).append("(").append(String.join(", ",args))
                    .append(") != (").append(expect).append(")) return 1;\n")
                    .append("  if (stack_").append(id).append("(&result").append(suffix)
                    .append(") != 0 || result != (").append(expect).append(")) return 2;\n");
                rows++;
            }
        }
        driver.append("  return 0; }\n");
        if(graphs!=243 || rows!=1215) throw new AssertionError("inventory");
        Path dir=Files.createTempDirectory(Path.of("."),"all-arity").toAbsolutePath();
        Files.writeString(dir.resolve("guest.c"),c.append(driver).toString());
        for(String cc:List.of("gcc","clang")){
            var build=List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic",
                "-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest");
            ScalarBlockCHarness.expect(ScalarBlockCHarness.run(dir,build,""),0,"");
            ScalarBlockCHarness.expect(ScalarBlockCHarness.run(dir,List.of("./guest"),""),0,"");
            System.out.printf("BLOCK_ALL_ARITY_PASS %s graphs=%d rows=%d emitter_outcomes=%d%n",cc,graphs,rows,2*rows);
        }
    }
}
