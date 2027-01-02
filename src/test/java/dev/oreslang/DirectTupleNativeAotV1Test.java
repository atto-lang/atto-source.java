package dev.oreslang;

import dev.oreslang.compiler.DirectTupleNativeAotV1;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

final class DirectTupleNativeAotV1Test {
    private static final boolean MAC=System.getProperty("os.name").startsWith("Mac");
    @TempDir Path dir;
    private static final String PREFIX =
        "pub fnc foo(int v, Tuple[int,int,int] g): int { return v*1000+g[0]*100+g[1]*10+g[2]; } ";
    private void run(List<String> command) throws Exception {
        Process p=new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String output=new String(p.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0,p.waitFor(),command+"\n"+output);
    }
    private void nativeCase(String source,long expected,int status) throws Exception {
        nativeC(DirectTupleNativeAotV1.emitC(source),expected,status);
    }
    private void nativeC(String c,long expected,int status) throws Exception {
        Files.writeString(dir.resolve("guest.c"),c);
        Files.writeString(dir.resolve("host.c"),"""
            #include <stdint.h>
            #include <stdlib.h>
            #include <stddef.h>
            #include <assert.h>
            extern int atto_entry(int64_t *);
            static volatile unsigned n;
            extern void allocator_control(void);
            #ifndef __APPLE__ /* the macOS linker has no --wrap */
            void *__real_malloc(size_t);
            void *__real_calloc(size_t,size_t);
            void *__real_realloc(void*,size_t);
            void *__real_aligned_alloc(size_t,size_t);
            void __real_free(void*);
            void *__wrap_malloc(size_t s){++n;return __real_malloc(s);}
            void *__wrap_calloc(size_t a,size_t b){++n;return __real_calloc(a,b);}
            void *__wrap_realloc(void*p,size_t s){++n;return __real_realloc(p,s);}
            void *__wrap_aligned_alloc(size_t a,size_t b){++n;return __real_aligned_alloc(a,b);}
            void __wrap_free(void*p){++n;__real_free(p);}
            #endif
            int main(void){
                for(unsigned i=0;i<100;i++){
                    int64_t out=123456;
                    assert(atto_entry(&out)==%d);
                    assert(out==%d);
                }
                assert(atto_entry(NULL)==3);
                assert(n==0);
                // Exercise linker interception through an independent
                // translation unit so the optimizer cannot infer allocator
                // identity before --wrap rewrites the relocations.
                allocator_control();
                #ifndef __APPLE__
                assert(n==7);
                #endif
                return 0;
            }
            """.formatted(status,status==0?expected:123456));
        Files.writeString(dir.resolve("control.c"),"""
            #include <stdlib.h>
            #include <assert.h>
            void allocator_control(void) {
                void *a=malloc(16); assert(a!=NULL);
                void *b=realloc(a,32); assert(b!=NULL); free(b);
                void *c=calloc(2,16); assert(c!=NULL); free(c);
                void *d=aligned_alloc(16,32); assert(d!=NULL); free(d);
            }
            """);
        run(List.of("cc","-O0","-std=c11","-Wall","-Wextra","-Werror","-fno-builtin","-c","control.c","-o","control.o"));
        for(String opt:List.of("-O0","-O2")){
            run(List.of("cc",opt,"-std=c11","-Wall","-Wextra","-Werror","-fno-builtin","-fstack-protector-strong","-c","guest.c","-o","guest.o"));
            Process nm=new ProcessBuilder("nm","-u","guest.o").directory(dir.toFile()).redirectErrorStream(true).start();
            String external=new String(nm.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0,nm.waitFor());
            // Do not disable stack hardening to obtain an empty symbol table.
            // Its failure-only handler is distinct from allocation or guest
            // runtime dependencies; deny every other undefined symbol.
            assertTrue(external.lines().filter(l->!l.isBlank())
                .map(String::strip)
                // macOS nm -u omits the kind, and Mach-O adds an underscore.
                .map(l->MAC?l.replaceFirst("^_","U "):l)
                .allMatch(l->l.equals("U __stack_chk_fail")
                    // arm64 reads the canary through a global symbol.
                    ||l.equals("U __stack_chk_guard")),external);
            var link=new java.util.ArrayList<>(List.of("cc",opt,"-std=c11","-Wall","-Wextra","-Werror","-fno-builtin","host.c","guest.o","control.o"));
            // The symbol check above already proves the guest cannot allocate;
            // counting intercepted calls is a second proof where ld supports it.
            if(!MAC)link.addAll(List.of("-Wl,--wrap=malloc","-Wl,--wrap=calloc","-Wl,--wrap=realloc","-Wl,--wrap=aligned_alloc","-Wl,--wrap=free"));
            link.addAll(List.of("-o","guest"));
            run(link);
            run(List.of("./guest"));
        }
    }
    @Test void actualNativeTupleCalls() throws Exception {
        for(String args:List.of("5,.(1,2,3)","v=5,g=.(1,2,3)","g=.(1,2,3),v=5","5,g=.(1,2,3)"))
            nativeCase(PREFIX+"pub fnc main(): int { return foo("+args+"); }",5123,0);
        nativeCase("pub fnc foo(Tuple[int,Tuple[bool,int]] a,Tuple[] z):int {return a[0]+a[1][1];} pub fnc main():int {return foo(z=.(),a=.(20,.(true,22)));}",42,0);
        nativeCase("pub fnc foo(Tuple[int] a,int b):int {return a[0]+b;} pub fnc id(int x):int {return x;} pub fnc main():int {return foo(b=id(20),a=.(id(22)));}",42,0);
    }
    @Test void firstFailingOperandWinsBeforeAbiPlacement() throws Exception {
        String prefix="pub fnc sink(int a,Tuple[int] b):int {return a+b[0];} pub fnc divide(int x):int {return Integer.div_trunc(1, x);} pub fnc overflow(int x):int {return x+1;} ";
        nativeCase(prefix+"pub fnc main():int {return sink(b=.(divide(0)),a=overflow(9223372036854775807));}",0,2);
        nativeCase(prefix+"pub fnc main():int {return sink(a=overflow(9223372036854775807),b=.(divide(0)));}",0,1);
    }

    @Test void boundedStatementsAndShortCircuitNative() throws Exception {
        nativeCase("pub fnc main(): int { if true neq false { return 42; } return 0; }",42,0);
        nativeCase("pub fnc main(): int { let n: int = 40; if n < 0 { return 1; } return n + 2; }",42,0);
        nativeCase("fnc div(int x): int { return Integer.div_trunc(1, x); } pub fnc main(): int { if false && div(0) eq 1 { return 1; } if true || div(0) eq 1 { return 42; } return 2; }",42,0);
        nativeCase("fnc div(int x): int { return Integer.div_trunc(1, x); } pub fnc main(): int { if true && div(0) eq 1 { return 1; } return 42; }",0,2);
        nativeCase("fnc f(int x): int { if x > 0 { let n: int = x+2; return n; } return 1; } pub fnc main(): int { return f(40); }",42,0);
        nativeCase("fnc f(int x): int { if !(x > 0) { return 42; } return 1; } pub fnc main(): int { return f(0); }",42,0);
        nativeCase("pub fnc main(): int { let n: int = 9223372036854775807; if n > 0 { return n+1; } return 0; }",0,1);
    }

    @Test void boundedStatementsRejectUnsupportedMutation() {
        for (String source : List.of(
                "pub fnc main():int { let mut int n = 0; set n <- 1; return n; }",
                "pub fnc main():int { let n: int = 0; set n <- 1; return n; }",
                "pub fnc main():int { if true { return 1; } }"))
            assertThrows(IllegalArgumentException.class, () -> DirectTupleNativeAotV1.emitC(source), source);
    }

    @Test void registeredSpinModulesExecuteStandalone() throws Exception {
        for (String name:List.of("alloc-budget-growth-v2","alloc-budget-growth-monotonic-v6",
                "html-text-width-v1","escape-reserve-composition-v7")) {
            String source=Files.readString(Path.of("tests","fixtures",name+".atto"));
            nativeC(DirectTupleNativeAotV1.emitRegisteredSpinC(source),0,0);
        }
    }
    @Test void registeredSpinModulesRejectUnknownOrShadowedTargets() {
        for (String source:List.of(
                "import module bogus from \"atto.alloc/bogus\"; pub fnc main():int {return 0;}",
                "import module growth from \"atto.alloc/budget_growth_v2\"; pub fnc main():int {return 0;}",
                "import module budget_growth_v2 from \"atto.alloc/budget_growth_v2\"; pub fnc main():int {return budget_growth_v2.missing();}",
                "import module budget_growth_v2 from \"atto.alloc/budget_growth_v2\"; pub fnc main():int {return budget_growth_v2.plan(0);}",
                "import module budget_growth_v2 from \"atto.alloc/budget_growth_v2\"; pub fnc main():int {let int budget_growth_v2 = 0; return budget_growth_v2.plan(0,0,0,0,0);}"))
            assertThrows(IllegalArgumentException.class,()->DirectTupleNativeAotV1.emitRegisteredSpinC(source),source);
    }
    @Test void failClosedBeforeEmittingSource() {
        for(String source:List.of(
            PREFIX+"pub fnc main():int {return foo(g=.(1,2),v=5);}",
            PREFIX+"pub fnc main():int {return foo(g=(:),v=5);}",
            "pub fnc main():int {stdio.println(42); return 42;}",
            "pub fnc main():int {return main();}"))
            assertThrows(IllegalArgumentException.class,()->DirectTupleNativeAotV1.emitC(source),source);
    }
}
