package dev.oreslang.compiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static dev.oreslang.compiler.LinkedScalarMir.*;

final class MirBranchHarness {
    private static final Value ZERO=new Constant(0), ONE=new Constant(1);
    private static final Value P0=new Parameter(0), P1=new Parameter(1), T0=new Temporary(0), T1=new Temporary(1);
    private static final Region EMPTY=new Region(List.of(),ZERO);
    private static Body terminal(Compare cmp,Value l,Value r,Region yes,Region no) {
        return new Body(2,List.of(new Arithmetic(Op.ADD,P0,ZERO)),null,new Branch(cmp,l,r,yes,no));
    }
    private static void reject(Map<Integer,Body> bodies,int entry,int arity,String reason) {
        try { emitVerified(bodies,entry,arity,true);throw new AssertionError("accepted "+reason); }
        catch(IllegalArgumentException e) { if(!e.getMessage().contains(reason))throw e; }
    }
    private static boolean condition(Compare cmp,long a,long b) {
        int relation=Long.compare(a,b);
        return switch(cmp) {
            case EQ -> relation==0; case NE -> relation!=0; case LT -> relation<0;
            case LE -> relation<=0; case GT -> relation>0; case GE -> relation>=0;
        };
    }
    private record Outcome(int status,String output) {}
    private static Outcome run(Path dir,List<String> command,String input)throws Exception {
        Path in=dir.resolve("input.txt"),out=dir.resolve("output.txt");
        Files.writeString(in,input);
        Process p=new ProcessBuilder(command).directory(dir.toFile()).redirectInput(in.toFile())
                .redirectErrorStream(true).redirectOutput(out.toFile()).start();
        if(!p.waitFor(30,TimeUnit.SECONDS)){p.destroyForcibly();throw new AssertionError("timeout");}
        return new Outcome(p.exitValue(),Files.readString(out));
    }
    private static void expect(Outcome result,int status,String output) {
        if(result.status!=status||!result.output.equals(output))throw new AssertionError(result);
    }
    public static void main(String[] args)throws Exception {
        reject(Map.of(0,terminal(Compare.EQ,T1,P1,EMPTY,EMPTY)),0,2,"undefined value");
        reject(Map.of(0,terminal(Compare.EQ,T0,P1,new Region(List.of(),T1),EMPTY)),0,2,"undefined value");
        reject(Map.of(0,terminal(Compare.EQ,T0,P1,new Region(List.of(new Arithmetic(Op.ADD,T1,ONE)),T1),EMPTY)),0,2,"undefined value");
        reject(Map.of(0,terminal(Compare.EQ,T0,P1,EMPTY,new Region(List.of(new Call(0,List.of(P0,P1))),T1))),0,2,"recursive calls");
        reject(Map.of(0,terminal(Compare.EQ,T0,P1,EMPTY,new Region(List.of(new Call(1,List.of())),T1))),0,2,"call ABI");
        reject(Map.of(0,terminal(null,T0,P1,EMPTY,EMPTY)),0,2,"terminal branch shape");
        reject(Map.of(0,new Body(2,List.of(),ZERO,new Branch(Compare.EQ,P0,P1,EMPTY,EMPTY))),0,2,"terminal branch shape");
        var tooLarge=new ArrayList<Instruction>();for(int i=0;i<255;i++)tooLarge.add(new Arithmetic(Op.ADD,ZERO,ZERO));
        reject(Map.of(0,terminal(Compare.EQ,T0,P1,new Region(tooLarge,ZERO),EMPTY)),0,2,"function inventory");
        System.out.println("MIR_BRANCH_NEGATIVES_PASS 8/8");
        long[] bounds={Long.MIN_VALUE,Long.MIN_VALUE+1,-1,0,1,Long.MAX_VALUE-1,Long.MAX_VALUE};
        String driver="""
                #include <stdint.h>
                #include <inttypes.h>
                #include <stdio.h>
                extern int64_t atto_guest(int64_t,int64_t);
                int main(void){int64_t a,b;int n;while((n=scanf("%" SCNd64 " %" SCNd64,&a,&b))==2)printf("%" PRId64 "\\n",atto_guest(a,b));return n==EOF?0:65;}
                """;
        for(String cc:List.of("gcc","clang")) {
            int accepted=0,rejected=0,unselectedTrap=0;
            for(Compare cmp:Compare.values()) {
                var bodies=Map.of(0,new Body(1,List.of(new Arithmetic(Op.ADD,P0,ONE)),T0),
                        1,terminal(cmp,T0,P1,new Region(List.of(new Call(0,List.of(T0))),T1),
                                new Region(List.of(new Arithmetic(Op.SUB,P1,ONE)),T1)));
                if(!verify(bodies,1,2).equals(new Cost(6,2)))throw new AssertionError("max-path cost");
                String c=emitVerified(bodies,1,2,true);
                Path dir=Files.createTempDirectory(Path.of("."),cc).toAbsolutePath();
                Files.writeString(dir.resolve("guest.c"),c);Files.writeString(dir.resolve("driver.c"),driver);
                var flags=List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all");
                var build=new ArrayList<>(flags);build.addAll(List.of("-c","guest.c","-o","guest.o"));expect(run(dir,build,""),0,"");
                var link=new ArrayList<>(flags);link.addAll(List.of("driver.c","guest.o","-o","guest"));expect(run(dir,link,""),0,"");
                Files.delete(dir.resolve("guest.c"));Files.delete(dir.resolve("driver.c"));Files.delete(dir.resolve("guest.o"));
                var input=new StringBuilder();var expected=new StringBuilder();
                for(long a:bounds)for(long b:bounds) {
                    boolean yes=condition(cmp,a,b);String row=a+" "+b+"\n";long v;
                    try {v=yes?Math.addExact(a,1):Math.subtractExact(b,1);}
                    catch(ArithmeticException e){expect(run(dir,List.of("./guest"),row),70,"ORES_I64_OVERFLOW\n");rejected++;continue;}
                    try {if(yes)Math.subtractExact(b,1);else Math.addExact(a,1);}
                    catch(ArithmeticException e){unselectedTrap++;}
                    input.append(row);expected.append(v).append('\n');accepted++;
                }
                expect(run(dir,List.of("./guest"),input.toString()),0,expected.toString());
            }
            if(accepted+rejected!=294||unselectedTrap==0)throw new AssertionError("case inventory");
            System.out.printf("MIR_BRANCH_NATIVE_PASS %s accepted=%d rejected=%d unselected_trap=%d total=%d%n",cc,accepted,rejected,unselectedTrap,accepted+rejected);
        }
    }
}
