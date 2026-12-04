package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static dev.oreslang.compiler.ScalarBlockMir.*;

final class ScalarBlockStackCHarness {
    static Value r(int i){return new Ref(i);}
    static Value k(long n){return new Literal(n);}
    static Arithmetic add(Value a,Value b){return new Arithmetic(Op.ADD,a,b);}
    static Arithmetic sub(Value a,Value b){return new Arithmetic(Op.SUB,a,b);}
    static Arithmetic mul(Value a,Value b){return new Arithmetic(Op.MUL,a,b);}
    static long val(Value v,List<Long> values){return v instanceof Literal l?l.value():values.get(((Ref)v).index());}
    record Outcome(int status,long value){}
    static Outcome reference(List<Block> blocks,List<Long> parameters) {
        int id=0;List<Long> incoming=parameters;
        try {
            while(true){
                Block b=blocks.get(id);var values=new ArrayList<>(incoming);
                for(var a:b.instructions()){
                    long x=val(a.left(),values),y=val(a.right(),values);
                    values.add(switch(a.op()){case ADD->Math.addExact(x,y);case SUB->Math.subtractExact(x,y);case MUL->Math.multiplyExact(x,y);});
                }
                if(b.terminal() instanceof Return ret)return new Outcome(0,val(ret.value(),values));
                Edge edge;
                if(b.terminal() instanceof Jump j)edge=j.edge();
                else {
                    Branch br=(Branch)b.terminal();
                    long x=val(br.left(),values),y=val(br.right(),values);
                    boolean yes=switch(br.compare()){case EQ->x==y;case NE->x!=y;case LT->x<y;case LE->x<=y;case GT->x>y;case GE->x>=y;};
                    edge=yes?br.yes():br.no();
                }
                var next=new ArrayList<Long>();for(Value v:edge.arguments())next.add(val(v,values));incoming=next;id=edge.target();
            }
        }catch(ArithmeticException ex){return new Outcome(70,99);}
    }
    static String literal(long v){return v==Long.MIN_VALUE?"INT64_MIN":v<0?"(-INT64_C("+(-v)+"))":"INT64_C("+v+")";}
    static String process(Path dir,List<String> cmd)throws Exception{
        Path log=dir.resolve("log.txt");var p=new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if(!p.waitFor(30,TimeUnit.SECONDS)){p.destroyForcibly();throw new AssertionError("timeout");}
        String output=Files.readString(log);if(p.exitValue()!=0)throw new AssertionError(cmd+" "+output);return output;
    }
    static int run(String cc,List<Block> blocks,int arity,List<List<Long>> vectors)throws Exception{
        String c=ScalarBlockStackC.emit(blocks,arity);
        if(!c.equals(ScalarBlockStackC.emit(blocks,arity)))throw new AssertionError("nondeterministic");
        if(c.contains("malloc(")||c.contains("calloc(")||c.contains("realloc("))throw new AssertionError("unexpected allocation call");
        var driver=new StringBuilder(c).append("#include <inttypes.h>\n#include <stdio.h>\nint main(void) {\n int64_t out; int status;\n");
        var expected=new StringBuilder();
        for(var args:vectors){
            var outcome=reference(blocks,args);
            driver.append(" out=99; status=atto_block_guest(&out");
            for(long n:args)driver.append(",").append(literal(n));
            driver.append("); printf(\"%d:%\" PRId64 \"\\n\",status,out);\n");
            expected.append(outcome.status()).append(":").append(outcome.value()).append("\n");
        }
        driver.append(" return 0; }\n");
        Path dir=Files.createTempDirectory("atto-block-stack");
        try{
            Files.writeString(dir.resolve("guest.c"),driver.toString());
            process(dir,List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","-o","guest"));
            String result=process(dir,List.of("./guest"));
            if(!expected.toString().equals(result))throw new AssertionError(cc+" native mismatch");
        }finally{
            try(var paths=Files.list(dir)){for(var p:paths.toList())Files.delete(p);}Files.delete(dir);
        }
        return vectors.size();
    }
    public static void main(String[] args)throws Exception{
        var boundary=List.of(Long.MIN_VALUE,Long.MIN_VALUE+1,-1L,0L,1L,Long.MAX_VALUE-1,Long.MAX_VALUE);
        var pairs=new ArrayList<List<Long>>();for(long a:boundary)for(long b:boundary)pairs.add(List.of(a,b));
        int total=0;
        for(String cc:List.of("gcc","clang")){
            int count=0;
            for(Compare op:Compare.values()){
                // Swap parameters on one edge; duplicate on the other. Both
                // selected edge values must be read before overwriting cells.
                var entry=new Block(2,List.of(),new Branch(op,r(0),r(1),new Edge(1,List.of(r(1),r(0))),new Edge(2,List.of(r(0),r(0)))));
                var yes=new Block(2,List.of(sub(r(0),r(1))),new Return(r(2)));
                var no=new Block(2,List.of(add(r(0),r(1))),new Return(r(2)));
                count+=run(cc,List.of(entry,yes,no),2,pairs);
            }
            // Even a dead result traps. The output remains untouched.
            count+=run(cc,List.of(new Block(2,List.of(mul(r(0),r(1))),new Return(k(17)))),2,pairs);
            count+=run(cc,List.of(new Block(0,List.of(),new Return(k(5)))),0,List.of(List.of()));
            total+=count;System.out.printf("SCALAR_BLOCK_STACK_NATIVE_PASS %s outcomes=%d%n",cc,count);
        }
        if(total!=688)throw new AssertionError("inventory "+total);
    }
}
