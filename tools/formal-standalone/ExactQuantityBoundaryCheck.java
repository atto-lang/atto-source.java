package dev.oreslang.parser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.math.BigInteger;
/** Component-only checks; no source-language or guest admission. */
public final class ExactQuantityBoundaryCheck {
    private static VerifiedQuantityUnit scale(String steps) {
        var s = VerifiedQuantityUnit.base("Time");
        if (!steps.equals("1")) for (String step : steps.split(","))
            s = s.scale(Long.parseLong(step.substring(1)), step.charAt(0) == '/');
        return s;
    }
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        var ids = new HashSet<String>();
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            if (line.startsWith("#")) continue;
            String[] row = line.split("\\t", -1);
            require(row.length == 6 && ids.add(row[0]), "bad row");
            String result, value = "-";
            try {
                long v = scale(row[2]).convertExact(Long.parseLong(row[1]), scale(row[3]));
                result = "value"; value = Long.toString(v);
            } catch (IllegalArgumentException error) {
                String m = error.getMessage();
                if (m.startsWith("E_UNIT_LIMIT:")) result = "limit";
                else if (m.startsWith("E_UNIT_INEXACT:")) result = "inexact";
                else if (m.startsWith("E_UNIT_RANGE:")) result = "range";
                else throw error;
            }
            require(result.equals(row[4]) && value.equals(row[5]), row[0] + ": " + result + " " + value);
        }
        require(ids.size() == 28, "incomplete corpus");
        for (int invalid : new int[]{0,65,-65,Integer.MIN_VALUE}) {
            try {
                new VerifiedQuantityUnit(Map.of("Time",invalid),BigInteger.ONE,BigInteger.ONE);
                throw new AssertionError("invalid exponent admitted");
            } catch (IllegalArgumentException expected) {
                require(expected.getMessage().startsWith("E_UNIT_LIMIT:"), "wrong exponent error");
            }
        }
        var time=VerifiedQuantityUnit.base("Time");
        require(time.combine(time,true).equals(VerifiedQuantityUnit.SCALAR),"dimension cancellation");
        try {time.convertExact(1,VerifiedQuantityUnit.base("Length"));throw new AssertionError("dimension mismatch admitted");}
        catch(IllegalArgumentException e){require(e.getMessage().startsWith("E_UNIT_DIMENSION:"),"wrong dimension error");}
        System.out.println("JAVA_EXACT_QUANTITY_COMPONENT_PASS 28 shared cases plus structural checks");
    }
}
