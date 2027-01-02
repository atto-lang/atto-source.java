import dev.oreslang.runtime.ontology.FiniteOntologyCertificate;
import static dev.oreslang.runtime.ontology.FiniteOntologyIr.Status;
import java.nio.charset.StandardCharsets;
import java.util.List;
public final class TraceWorkWitness {
  public static void main(String[] args) {
    byte[] p="ATTO-ONTOLOGY-FINITE/1\nC|a|X\nR|b\nR|p|X\nF|p|a\nQ|a|b|p,a\nQ|b|b|p,?x\n".getBytes(StandardCharsets.US_ASCII);
    byte[] t1="ATTO-ONTOLOGY-TRACE/1\nP|a\n".getBytes(StandardCharsets.US_ASCII),t2="ATTO-ONTOLOGY-TRACE/1\nP|b|a\n".getBytes(StandardCharsets.US_ASCII);
    var a=FiniteOntologyCertificate.verify(p,t1,2,12);var b=FiniteOntologyCertificate.verify(p,t2,2,13);var cut=FiniteOntologyCertificate.verify(p,t2,2,12);
    if(a.status()!=Status.COMPLETE||b.status()!=Status.COMPLETE||!a.facts().equals(List.of(List.of("b"),List.of("p","a")))||!a.facts().equals(b.facts())||a.work()!=12||b.work()!=13||cut.status()!=Status.INDETERMINATE||!cut.facts().isEmpty()||cut.work()!=0)throw new AssertionError("trace work witness");
    System.out.println("JAVA_TRACE_WORK_WITNESS_PASS work=12,13 cutoff=12");
  }
}
