package dev.oreslang.compiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Actual experimental C emitters; no host simulation substituted for execution. */
final class ScalarBlockParallelCopyHarness {
    private static long arg(int row,int i){return (row-1L)*13+3L*i+1;}
    private static List<Block> graph(int n,int[] refs,boolean branch) {
        int m=refs.length;
        var args=new ArrayList<Value>();
        for(int r:refs)args.add(r==n?new Literal(7):new Ref(r));
        var ops=new ArrayList<Arithmetic>();
        Value acc=new Literal(17);
        for(int i=0;i<m;i++){
            ops.add(new Arithmetic(Op.MUL,new Ref(i),new Literal(i+1L)));
            ops.add(new Arithmetic(Op.ADD,acc,new Ref(m+ops.size()-1)));
            acc=new Ref(m+ops.size()-1);
        }
        if(!branch)return List.of(new Block(n,List.of(),new Jump(new Edge(1,args))),new Block(m,ops,new Return(acc)));
        var alternate=new ArrayList<Value>(args);
        java.util.Collections.reverse(alternate);
        return List.of(new Block(n,List.of(),new Branch(Compare.LT,new Ref(0),new Literal(0),new Edge(1,args),new Edge(1,alternate))),new Block(m,ops,new Return(acc)));
    }
    private static long oracle(int n,int[] refs,int row,boolean branch){
        long answer=17;
        for(int i=0;i<refs.length;i++){
            int r=refs[branch&&arg(row,0)>=0?refs.length-1-i:i];
            answer=Math.addExact(answer,Math.multiplyExact(r==n?7:arg(row,r),i+1L));
        }
        return answer;
    }
    private static void runBatch(int n,int m,int first,int limit,boolean branch)throws Exception{
        StringBuilder c=new StringBuilder(),driver=new StringBuilder("int main(void){int64_t result;\n");
        for(int x=first;x<limit;x++){
            int q=x;int[] refs=new int[m];
            for(int i=0;i<m;i++){refs[i]=q%(n+1);q/=n+1;}
            var g=graph(n,refs,branch);
            String staged=ScalarBlockStackC.emit(g,n),optimized=ScalarBlockStackC.emitParallel(g,n);
            if(!optimized.equals(ScalarBlockStackC.emitParallel(g,n)))throw new AssertionError("nondeterministic schedule");
            if(m>0&&!optimized.contains("int64_t scratch[1];"))throw new AssertionError("scratch bound");
            if(m==0&&optimized.contains("scratch["))throw new AssertionError("zero arity scratch");
            c.append(staged.replace("atto_block_guest","staged_"+x));
            c.append(optimized.replace("atto_block_guest","parallel_"+x));
            for(int row=0;row<3;row++){
                var actual=new ArrayList<String>();
                for(int i=0;i<n;i++)actual.add(Long.toString(arg(row,i)));
                String suffix=actual.isEmpty()?"":", "+String.join(", ",actual);
                long expected=oracle(n,refs,row,branch);
                for(String prefix:List.of("staged_","parallel_"))
                    driver.append("result=123; if(").append(prefix).append(x).append("(&result").append(suffix)
                          .append(")!=0 || result!=(").append(expected).append("))return 1;\n");
            }
        }
        driver.append("return 0;}\n");
        Path dir=Files.createTempDirectory(Path.of("."),"parallel-copy").toAbsolutePath();
        try{
            Files.writeString(dir.resolve("guest.c"),c.append(driver).toString());
            for(String cc:List.of("gcc","clang"))for(String opt:List.of("-O0","-O2")){
                ScalarBlockCHarness.expect(ScalarBlockCHarness.run(dir,List.of(cc,"-std=c11",opt,"-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest"),""),0,"");
                ScalarBlockCHarness.expect(ScalarBlockCHarness.run(dir,List.of("./guest"),""),0,"");
            }
        }finally{
            try(var files=Files.list(dir)){for(Path p:files.toList())Files.delete(p);}
            Files.delete(dir);
        }
    }
    private static String clit(long v){
        if(v==Long.MIN_VALUE)return "INT64_MIN";
        return v<0?"(-INT64_C("+(-v)+"))":"INT64_C("+v+")";
    }
    private static void boundary()throws Exception{
        StringBuilder c=new StringBuilder(),driver=new StringBuilder("int main(void){int64_t result;\n");
        long[] bounds={Long.MIN_VALUE,Long.MIN_VALUE+1,-2,-1,0,1,2,Long.MAX_VALUE-1,Long.MAX_VALUE};
        int rows=0;
        for(Compare cmp:Compare.values()){
            var g=ScalarBlockCHarness.diamond(cmp);
            String id=cmp.name().toLowerCase(java.util.Locale.ROOT);
            c.append(ScalarBlockStackC.emit(g,2).replace("atto_block_guest","staged_"+id));
            c.append(ScalarBlockStackC.emitParallel(g,2).replace("atto_block_guest","parallel_"+id));
            for(long a:bounds)for(long b:bounds){
                int status=0;long expected=123456;
                try{expected=ScalarBlockCHarness.oracle(ScalarBlockCHarness.choose(cmp,a,b),a,b);}
                catch(ArithmeticException ex){status=70;}
                for(String prefix:List.of("staged_","parallel_"))
                    driver.append("result=123456; if(").append(prefix).append(id).append("(&result,")
                          .append(clit(a)).append(",").append(clit(b)).append(")!=").append(status)
                          .append(" || result!=").append(clit(expected)).append(")return 1;\n");
                rows++;
            }
        }
        driver.append("return 0;}\n");
        Path dir=Files.createTempDirectory(Path.of("."),"parallel-boundary").toAbsolutePath();
        try{
            Files.writeString(dir.resolve("guest.c"),c.append(driver).toString());
            for(String cc:List.of("gcc","clang"))for(String opt:List.of("-O0","-O2")){
                ScalarBlockCHarness.expect(ScalarBlockCHarness.run(dir,List.of(cc,"-std=c11",opt,"-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest"),""),0,"");
                ScalarBlockCHarness.expect(ScalarBlockCHarness.run(dir,List.of("./guest"),""),0,"");
            }
        }finally{
            try(var files=Files.list(dir)){for(Path p:files.toList())Files.delete(p);}
            Files.delete(dir);
        }
        if(rows!=486)throw new AssertionError("boundary inventory");
        System.out.println("JAVA_PARALLEL_COPY_BOUNDARY_PASS rows=486 emitter_outcomes=3888");
    }
    private static int encode(int n,int... refs){
        int code=0;
        for(int i=refs.length-1;i>=0;i--)code=code*(n+1)+refs[i];
        return code;
    }
    public static void main(String[] ignored)throws Exception{
        int graphs=0;
        for(int n=0;n<=4;n++)for(int m=0;m<=4;m++){
            // Every square map, all other arities up to three, plus wider/narrower extremes.
            if(n!=m&&Math.max(n,m)>3&&Math.min(n,m)>1)continue;
            int total=1;for(int i=0;i<m;i++)total*=n+1;
            for(int first=0;first<total;first+=80)runBatch(n,m,first,Math.min(total,first+80),false);
            graphs+=total;
        }
        runBatch(3,3,0,64,true);graphs+=64;
        for(int x:new int[]{encode(8,1,2,3,4,5,6,7,0),encode(8,1,0,3,2,5,4,7,6),encode(8,7,7,7,8,0,1,2,3)}){runBatch(8,8,x,x+1,true);graphs++;}
        boundary();
        System.out.println("JAVA_PARALLEL_COPY_NATIVE_PASS graphs="+graphs+" rows="+(graphs*3)+" emitter_outcomes="+(graphs*3*2*4));
    }
}
