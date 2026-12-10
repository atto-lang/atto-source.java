import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Exact operand matrix shared with LLVM and Cranelift. No compiler claim in inventory mode. */
public final class AttoDynamicMulNative {
    private static final String ENTRY = "src/main.atto";
    private static final long[] EDGES = {Long.MIN_VALUE, Long.MIN_VALUE+1,
        -3037000500L, -3037000499L, -2, -1, 0, 1, 2,
        3037000499L, 3037000500L, Long.MAX_VALUE-1, Long.MAX_VALUE};
    private record Vector(long a,long b,Long expected) {
        String input() { return a+" "+b+"\n"; }
    }
    private record Outcome(int status,String output) {}
    private static List<Vector> vectors() {
        var rows = new ArrayList<Vector>();
        for (long a:EDGES) for (long b:EDGES) {
            Long expected;
            try { expected=BigInteger.valueOf(a).multiply(BigInteger.valueOf(b)).longValueExact(); }
            catch (ArithmeticException e) { expected=null; }
            rows.add(new Vector(a,b,expected));
        }
        return rows;
    }
    private static void require(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static Outcome run(Path dir,List<String> command,String input) throws Exception {
        Path in=dir.resolve("input.txt"),out=dir.resolve("output.txt");
        Files.writeString(in,input);
        var p=new ProcessBuilder(command).directory(dir.toFile())
            .redirectInput(in.toFile()).redirectErrorStream(true).redirectOutput(out.toFile()).start();
        if (!p.waitFor(30,TimeUnit.SECONDS)) {
            p.destroyForcibly(); p.waitFor(5,TimeUnit.SECONDS); throw new AssertionError("timeout: "+command);
        }
        return new Outcome(p.exitValue(),Files.readString(out));
    }
    public static void main(String[] args) throws Exception {
        var rows=vectors();
        long values=rows.stream().filter(v->v.expected()!=null).count();
        require(rows.size()==169 && values==99 && rows.stream().distinct().count()==169,"matrix drift");
        if (args.length==1 && args[0].equals("--inventory")) {
            System.out.println("DYNAMIC_MUL_INVENTORY values=99 overflows=70 compiler=NOT_EXECUTED");
            return;
        }
        require(args.length==2,"expected isolated output directory and driver path");
        Path root=Path.of(args[0]).toAbsolutePath();
        Path driver=Path.of(args[1]).toAbsolutePath();
        Files.createDirectory(root);
        // Reflection permits standalone inventory checks without a compiler classpath.
        // Native qualification must load the actual source-built production emitter.
        var emit=Class.forName("dev.oreslang.compiler.LinkedScalarGuestC")
            .getMethod("emitFunction",Map.class,String.class,String.class,int.class);
        String[] programs={"pub fnc evaluate(int a,int b):int { return a*b; }",
            "fnc multiply(int a,int b):int { return a*b; } pub fnc evaluate(int a,int b):int { return multiply(a,b); }"};
        StringBuilder input=new StringBuilder(),expected=new StringBuilder();
        for (var row:rows) if (row.expected()!=null) {
            input.append(row.input()); expected.append(row.expected()).append('\n');
        }
        for (int variant=0;variant<programs.length;variant++) {
            var sources=Map.of(ENTRY,programs[variant]);
            String c=(String)emit.invoke(null,sources,ENTRY,"evaluate",2);
            require(!c.isBlank() && !c.contains("int main(") && c.equals(emit.invoke(null,sources,ENTRY,"evaluate",2)),"invalid or nondeterministic emitted C");
            for (String cc:List.of("gcc","clang")) for (String opt:List.of("-O0","-O2")) {
                Path dir=Files.createDirectory(root.resolve("v"+variant+"-"+cc+opt));
                Files.writeString(dir.resolve("guest.c"),c);
                Files.copy(driver,dir.resolve("driver.c"));
                var build=run(dir,List.of(cc,opt,"-std=c11","-Wall","-Wextra","-Werror","-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all","guest.c","driver.c","-o","guest"),"");
                require(build.status()==0,build.output());
                var good=run(dir,List.of("./guest"),input.toString());
                require(good.status()==0 && good.output().equals(expected.toString()),"full-width value mismatch: "+good);
                for (var row:rows) if (row.expected()==null) {
                    var bad=run(dir,List.of("./guest"),row.input());
                    require(bad.status()==70 && bad.output().equals("ORES_I64_OVERFLOW\n"),"wrong overflow: "+row+" "+bad);
                }
                System.out.printf("DYNAMIC_MUL_NATIVE_PASS variant=%d cc=%s opt=%s values=99 overflows=70%n",variant,cc,opt);
            }
        }
        System.out.println("DYNAMIC_MUL_NATIVE_TOTAL cases=1352 variants=2 toolchains=2 optimization_modes=2");
    }
}
