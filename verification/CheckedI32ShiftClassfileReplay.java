package dev.oreslang.compiler;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;

/** Standalone full classfile audit replay; generated Java fixtures, not Atto guests. */
public final class CheckedI32ShiftClassfileReplay {
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    private static Path compile(Path root,String id,String methods) throws Exception {
        Path dir=Files.createDirectory(root.resolve(id));
        Path source=dir.resolve("RtPrimitiveModule.java");
        Files.writeString(source,"public final class RtPrimitiveModule { "+methods+" }");
        require(ToolProvider.getSystemJavaCompiler().run(null,null,null,"--release","8","-g:none","-proc:none","-d",dir.toString(),source.toString())==0);
        return dir;
    }
    private static void deny(byte[] bytes,boolean candidate) throws Exception {
        try {
            if(candidate) RealtimeClassfileAudit.auditCheckedStrengthReduction(bytes);
            else RealtimeClassfileAudit.audit(bytes);
        } catch(IllegalArgumentException expected) { return; }
        throw new AssertionError("unexpected admission");
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("checked-shift-classfiles-");
        try {
            StringBuilder methods=new StringBuilder();
            for(int k=1;k<=30;k++) methods.append("public static int s").append(k)
                    .append("(int x){return x << ").append(k).append(";}");
            Path dir=compile(root,"positive",methods.toString());
            byte[] bytes=Files.readAllBytes(dir.resolve("RtPrimitiveModule.class"));
            require(RealtimeClassfileAudit.auditCheckedStrengthReduction(bytes).verifiedMethods()==30);
            deny(bytes,false);
            long witnesses=0;
            try(var loader=new URLClassLoader(new java.net.URL[]{dir.toUri().toURL()})) {
                Class<?> type=Class.forName("RtPrimitiveModule",true,loader);
                for(int k=1;k<=30;k++) {
                    int factor=1<<k,lo=Integer.MIN_VALUE/factor,hi=Integer.MAX_VALUE/factor;
                    var method=type.getMethod("s"+k,int.class);
                    for(int x:new int[]{lo,hi,-1,0,1}) {
                        require(method.invoke(null,x).equals(Math.multiplyExact(x,factor)));
                        witnesses++;
                    }
                }
            }
            String[] bad={
                "public static int s(int x,int k){return x << k;}",
                "public static int s(int x){return x << 31;}",
                "public static int s(int x){return x << 0;}",
                "public static int s(int x){return x >> 1;}",
                "public static int s(int x,boolean b){return x << (b?1:2);}",
                "public static int s(int x){return x / 2;}",
                "public static int s(int x){return Math.abs(x) << 1;}"
            };
            for(int i=0;i<bad.length;i++) {
                Path b=compile(root,"negative-"+i,bad[i]);
                byte[] input=Files.readAllBytes(b.resolve("RtPrimitiveModule.class"));
                deny(input,true); deny(input,false);
            }
            Path legacy=compile(root,"legacy","public static int s(int x){return x * 2;}");
            byte[] original=Files.readAllBytes(legacy.resolve("RtPrimitiveModule.class"));
            require(RealtimeClassfileAudit.audit(original).equals(RealtimeClassfileAudit.auditCheckedStrengthReduction(original)));
            System.out.printf("CHECKED_I32_SHIFT_CLASSFILE_PASS methods=30 witnesses=%d candidate_denials=7 default_denials=8 legacy=1%n",witnesses);
        } finally {
            try(var paths=Files.walk(root)) {
                for(Path p:paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
