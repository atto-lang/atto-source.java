package dev.oreslang;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class VisionScalarGuestTest {
    private static final String HELPERS = """
        fnc budget(int u,int n,int b): int {
            if b < 1 then return 0; fi
            if b > 2147483647 then return 0; fi
            if u < 0 then return 0; fi
            if u > b then return 0; fi
            if n < 1 then return 0; fi
            if n <= b-u then return 1; fi
            return 0;
        }
        fnc overlap(int a,int b,int i,int t): int {
            if a < 1 then return 0; fi
            if a > 4194304 then return 0; fi
            if b < 1 then return 0; fi
            if b > 4194304 then return 0; fi
            if i < 0 then return 0; fi
            if i > a then return 0; fi
            if i > b then return 0; fi
            if t < 0 then return 0; fi
            if t > 100 then return 0; fi
            if i*100 > (a+b-i)*t then return 1; fi
            return 0;
        }
        """;
    private static BigInteger z(long v) { return BigInteger.valueOf(v); }
    private static boolean budget(long u,long n,long b) {
        return b>0 && b<=2147483647L && u>=0 && n>0 && z(u).add(z(n)).compareTo(z(b))<=0;
    }
    private static boolean overlap(long a,long b,long i,long t) {
        return a>0 && a<=4194304 && b>0 && b<=4194304 && i>=0 && i<=a && i<=b && t>=0 && t<=100
            && z(i).multiply(z(100)).compareTo(z(a).add(z(b)).subtract(z(i)).multiply(z(t)))>0;
    }
    private static void execute(List<String> cases, long expected) {
        var source=HELPERS+"pub fnc main(): int {\n"+String.join("\n",cases)+"\nreturn 0;\n}";
        try(var context=Context.newBuilder("ores").allowAllAccess(false).build()) {
            assertEquals(expected,context.eval("ores",source).asLong(),source);
        }
    }
    @Test void actualGuestArithmetic() {
        List<String> cases=new ArrayList<>();
        long[] bounds={-1,0,1,2,50,100,101,4194304,4194305,2147483647L,2147483648L};
        for(long b:bounds) for(long u:new long[]{-1,0,b-1,b,b+1}) for(long n:new long[]{0,1,b,b+1})
            cases.add("if budget("+u+","+n+","+b+") neq "+(budget(u,n,b)?1:0)+" then return 17; fi");
        for(long a:new long[]{1,2,4194304,4194305}) for(long b:new long[]{1,2,4194304})
            for(long i:new long[]{-1,0,1,a,b}) for(long t:new long[]{0,50,100,101})
                cases.add("if overlap("+a+","+b+","+i+","+t+") neq "+(overlap(a,b,i,t)?1:0)+" then return 17; fi");
        assertEquals(460,cases.size());
        execute(List.of("if budget(0,1,1) neq 0 then return 17; fi"),17);
        for(int i=0;i<cases.size();i+=8) execute(cases.subList(i,Math.min(i+8,cases.size())),0);
        System.out.println("JAVA_VISION_SCALAR_PASS cases=460 wrong_oracle=1");
    }
}
