package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static dev.oreslang.compiler.ScalarBlockMir.*;

final class ScalarBlockCHarness {
    static final Value X=new Ref(0),Y=new Ref(1),Z=new Ref(2),ONE=new Literal(1);
    static Edge e(int target,Value... values){return new Edge(target,List.of(values));}
    static List<Block> diamond(Compare compare) {
        return List.of(new Block(2,List.of(),new Branch(compare,X,Y,e(1,Y,X),e(2,X,Y))),
                new Block(2,List.of(new Arithmetic(Op.ADD,Y,ONE)),new Jump(e(3,Z,X))),
                new Block(2,List.of(new Arithmetic(Op.SUB,Y,ONE)),new Jump(e(3,Z,X))),
                new Block(2,List.of(new Arithmetic(Op.SUB,X,Y)),new Return(Z)));
    }
    static boolean choose(Compare cmp,long a,long b){int c=Long.compare(a,b);return switch(cmp){case EQ->c==0;case NE->c!=0;case LT->c<0;case LE->c<=0;case GT->c>0;case GE->c>=0;};}
    static long oracle(boolean yes,long a,long b){return yes?Math.subtractExact(Math.addExact(a,1),b):Math.subtractExact(Math.subtractExact(b,1),a);}
    record Outcome(int code,String text){}
    static Outcome run(Path dir,List<String> cmd,String input)throws Exception{
        Path in=dir.resolve("in"),out=dir.resolve("out");Files.writeString(in,input);
        Process p=new ProcessBuilder(cmd).directory(dir.toFile()).redirectInput(in.toFile()).redirectErrorStream(true).redirectOutput(out.toFile()).start();
        if(!p.waitFor(30,TimeUnit.SECONDS)){p.destroyForcibly();throw new AssertionError("timeout");}
        return new Outcome(p.exitValue(),Files.readString(out));
    }
    static void expect(Outcome o,int code,String text){if(o.code!=code||!o.text.equals(text))throw new AssertionError(o);}
    static final String DRIVER="""
        #include <stdint.h>
        #include <inttypes.h>
        #include <stdio.h>
        extern int64_t atto_guest(int64_t,int64_t);
        int main(void){int64_t a,b;int n;while((n=scanf("%" SCNd64 " %" SCNd64,&a,&b))==2)printf("%" PRId64 "\\n",atto_guest(a,b));return n==EOF?0:65;}
        """;
    static void reject(List<Block> b,String why){try{ScalarBlockC.emit(b,2);throw new AssertionError("accepted "+why);}catch(IllegalArgumentException e){if(!e.getMessage().contains(why))throw e;}}
    public static void main(String[] args)throws Exception{
        reject(List.of(new Block(2,List.of(),new Jump(e(0,X,Y)))),"forward edge");
        reject(List.of(new Block(2,List.of(),new Jump(e(1,Y))),new Block(2,List.of(),new Return(X))),"edge arity");
        reject(List.of(new Block(2,List.of(),new Jump(e(1,X,Y))),new Block(2,List.of(),new Return(Z))),"undefined local value");
        reject(List.of(new Block(2,List.of(),new Return(X)),new Block(2,List.of(),new Return(Y))),"unreachable block");
        reject(List.of(new Block(2,List.of(),null)),"missing terminator");
        System.out.println("BLOCK_C_REJECT_PASS 5/5");
        long[] bounds={Long.MIN_VALUE,Long.MIN_VALUE+1,-2,-1,0,1,2,Long.MAX_VALUE-1,Long.MAX_VALUE};
        for(String cc:List.of("gcc","clang")){
            int accepted=0,rejected=0,avoided=0;
            for(Compare cmp:Compare.values()){
                var blocks=diamond(cmp);String c=ScalarBlockC.emit(blocks,2);
                if(!c.equals(ScalarBlockC.emit(new ArrayList<>(blocks),2)))throw new AssertionError("non-determinism");
                Path dir=Files.createTempDirectory(Path.of("."),cc).toAbsolutePath();
                Files.writeString(dir.resolve("guest.c"),c);Files.writeString(dir.resolve("driver.c"),DRIVER);
                var flags=List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all");
                var build=new ArrayList<>(flags);build.addAll(List.of("-c","guest.c","-o","guest.o"));expect(run(dir,build,""),0,"");
                var link=new ArrayList<>(flags);link.addAll(List.of("driver.c","guest.o","-o","guest"));expect(run(dir,link,""),0,"");
                Files.delete(dir.resolve("guest.c"));Files.delete(dir.resolve("driver.c"));Files.delete(dir.resolve("guest.o"));
                StringBuilder input=new StringBuilder(),expected=new StringBuilder();
                for(long a:bounds)for(long b:bounds){boolean yes=choose(cmp,a,b);String row=a+" "+b+"\n";long result;
                    try{result=oracle(yes,a,b);}catch(ArithmeticException e){expect(run(dir,List.of("./guest"),row),70,"ORES_I64_OVERFLOW\n");rejected++;continue;}
                    try{oracle(!yes,a,b);}catch(ArithmeticException e){avoided++;}
                    input.append(row);expected.append(result).append('\n');accepted++;
                }
                expect(run(dir,List.of("./guest"),input.toString()),0,expected.toString());
            }
            if(accepted+rejected!=486||avoided==0)throw new AssertionError("inventory");
            System.out.printf("BLOCK_C_NATIVE_PASS %s accepted=%d rejected=%d avoided=%d total=%d%n",cc,accepted,rejected,avoided,accepted+rejected);
        }
    }
}
