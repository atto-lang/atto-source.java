package dev.oreslang.compiler;
import java.util.*;
import java.nio.file.*;
import java.math.BigInteger;
import static dev.oreslang.compiler.LinkedScalarMir.*;
final class MirHarness {
 static Body b(int arity,Value result,Instruction... ins){return new Body(arity,List.of(ins),result);}
 static int controls;
 static void reject(Map<Integer,Body> m,int id,int arity,String reason){try{emitVerified(m,id,arity,true);throw new AssertionError("accepted "+reason);}catch(IllegalArgumentException e){if(!e.getMessage().contains(reason))throw e;controls++;}}
 record Vector(long a,long b,long c){String input(){return a+" "+b+" "+c+"\n";}long expected(){long p=BigInteger.valueOf(a).multiply(BigInteger.valueOf(b)).longValueExact();return BigInteger.valueOf(p).add(BigInteger.valueOf(c)).longValueExact();}}
 record Outcome(int status,String output){}
 static Outcome run(Path dir,List<String> args,String input)throws Exception{Path in=dir.resolve("input.txt"),out=dir.resolve("output.txt");Files.writeString(in,input);Process p=new ProcessBuilder(args).directory(dir.toFile()).redirectInput(in.toFile()).redirectErrorStream(true).redirectOutput(out.toFile()).start();if(!p.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)){p.destroyForcibly();throw new AssertionError("timeout");}return new Outcome(p.exitValue(),Files.readString(out));}
 static void check(Outcome actual,int code,String expected){if(actual.status!=code||!actual.output.equals(expected))throw new AssertionError(actual.toString());}
 public static void main(String[] args)throws Exception{
  reject(Map.of(0,b(0,new Parameter(0))),0,0,"undefined value");
  reject(Map.of(0,b(0,new Temporary(0))),0,0,"undefined value");
  reject(Map.of(0,b(0,new Temporary(0),new Arithmetic(Op.ADD,new Temporary(0),new Constant(1)))),0,0,"undefined value");
  reject(Map.of(0,b(1,new Parameter(-1))),0,1,"undefined value");
  reject(Map.of(0,b(0,new Temporary(0),new Call(1,List.of()))),0,0,"call ABI");
  reject(Map.of(0,b(0,new Temporary(0),new Call(1,List.of())),1,b(1,new Parameter(0))),0,0,"call ABI");
  reject(Map.of(0,b(0,new Temporary(0),new Call(0,List.of()))),0,0,"recursive calls");
  reject(Map.of(0,b(0,new Temporary(0),new Call(1,List.of())),1,b(0,new Temporary(0),new Call(0,List.of()))),0,0,"recursive calls");
  reject(Map.of(1,b(0,new Constant(1))),1,0,"function inventory");
  reject(Map.of(0,b(0,new Constant(1))),0,1,"entry inventory");
  reject(Map.of(0,b(0,new Temporary(0),new Arithmetic(null,new Constant(1),new Constant(2)))),0,0,"arithmetic opcode");
  var bodies=Map.of(0,b(2,new Temporary(0),new Arithmetic(Op.MUL,new Parameter(0),new Parameter(1))),1,b(3,new Temporary(1),new Call(0,List.of(new Parameter(0),new Parameter(1))),new Arithmetic(Op.ADD,new Temporary(0),new Parameter(2))),2,b(3,new Temporary(0),new Call(1,List.of(new Parameter(0),new Parameter(1),new Parameter(2)))));
  String c=emitVerified(bodies,2,3,true);if(!c.equals(emitVerified(new TreeMap<>(bodies),2,3,true)))throw new AssertionError("non-deterministic");
  System.out.println("MIR_NEGATIVE_CONTROLS_PASS "+controls+"/11");
  var accepted=new ArrayList<Vector>();var rejected=new ArrayList<Vector>();long[] bounds={Long.MIN_VALUE,Long.MIN_VALUE+1,-3037000500L,-3037000499L,-1,0,1,2,3037000499L,3037000500L,Long.MAX_VALUE-1,Long.MAX_VALUE};
  for(long a:bounds)for(long b:bounds)for(long d:bounds){var v=new Vector(a,b,d);try{v.expected();accepted.add(v);}catch(ArithmeticException e){rejected.add(v);}}
  var rng=new SplittableRandom(0x4174746fL);for(int i=0;i<4096;i++)accepted.add(new Vector(rng.nextLong(-1000000,1000001),rng.nextLong(-1000000,1000001),rng.nextLong(-1000000,1000001)));
  var in=new StringBuilder();var expected=new StringBuilder();for(var v:accepted){in.append(v.input());expected.append(v.expected()).append('\n');}
  String driver="""
#include <stdint.h>
#include <inttypes.h>
#include <stdio.h>
extern int64_t atto_guest(int64_t,int64_t,int64_t);
int main(void){int64_t a,b,c;int n;while((n=scanf("%" SCNd64 " %" SCNd64 " %" SCNd64,&a,&b,&c))==3)printf("%" PRId64 "\\n",atto_guest(a,b,c));return n==EOF?0:65;}
""";
  for(String cc:List.of("gcc","clang")){
   Path dir=Files.createTempDirectory(Path.of("."),cc).toAbsolutePath();Files.writeString(dir.resolve("guest.c"),c);Files.writeString(dir.resolve("driver.c"),driver);
   var flags=List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all");var build=new ArrayList<>(flags);build.addAll(List.of("-c","guest.c","-o","guest.o"));check(run(dir,build,""),0,"");var link=new ArrayList<>(flags);link.addAll(List.of("driver.c","guest.o","-o","guest"));check(run(dir,link,""),0,"");Files.delete(dir.resolve("guest.c"));Files.delete(dir.resolve("driver.c"));Files.delete(dir.resolve("guest.o"));check(run(dir,List.of("./guest"),in.toString()),0,expected.toString());for(var v:rejected)check(run(dir,List.of("./guest"),v.input()),70,"ORES_I64_OVERFLOW\n");System.out.printf("MIR_NATIVE_PASS %s accepted=%d rejected=%d total=%d%n",cc,accepted.size(),rejected.size(),accepted.size()+rejected.size());
  }
 }
}
