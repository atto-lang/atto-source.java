import dev.oreslang.runtime.ontology.FiniteOntologyIr;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.HexFormat;

public class FiniteOntologyIrTest {
  public static void main(String[] args) throws Exception {
    var in = new BufferedReader(new InputStreamReader(System.in));
    int count = 0;
    for (String line; (line = in.readLine()) != null; ) {
      String[] row = line.split("\t", -1);
      if (row.length != 3) throw new AssertionError("bad fixture row");
      var actual = FiniteOntologyIr.check(HexFormat.of().parseHex(row[2]));
      if (!actual.name().equals(row[0])) throw new AssertionError(row[1] + ": " + actual);
      count++;
    }
    if (count < 20) throw new AssertionError("empty fixture set");
    System.out.println("JVM finite ontology IR checks: " + count);
  }
}
