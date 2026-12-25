import dev.oreslang.runtime.ontology.FiniteOntologyInference;
import dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class FiniteOntologyWorkTest {
    public static void main(String[] args) throws IOException {
        int count = 0;
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        String line;
        var ids = new HashSet<String>();
        while ((line = reader.readLine()) != null) {
            String[] fields = line.split("\t", -1);
            if (fields.length != 5 || !ids.add(fields[0])) throw new AssertionError("fixture shape");
            long work = Long.parseLong(fields[1]);
            int facts = Integer.parseInt(fields[2]);
            byte[] wire = HexFormat.of().parseHex(fields[3]);
            var got = FiniteOntologyInference.evaluate(wire, 4096, 1000000);
            var exact = FiniteOntologyInference.evaluate(wire, facts, work);
            var cut = FiniteOntologyInference.evaluate(wire, 4096, work-1);
            String actual = String.join(";", got.facts().stream().map(x -> String.join(",", x)).sorted().toList());
            if (got.status() != Status.COMPLETE || got.work() != work || got.facts().size() != facts
                    || !actual.equals(fields[4]) || !got.equals(exact)
                    || cut.status() != Status.INDETERMINATE || !cut.facts().isEmpty() || cut.work() != 0)
                throw new AssertionError(fields[0]);
            ++count;
        }
        if (count != 1541) throw new AssertionError("fixture count: " + count);
        System.out.println("Portable logical work: " + count + " comparisons and " + (2*count) + " budget controls");
    }
}
